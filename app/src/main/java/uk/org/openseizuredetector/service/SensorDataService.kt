package uk.org.openseizuredetector.service

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.BatteryManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import uk.org.openseizuredetector.R
import uk.org.openseizuredetector.presentation.MainActivity
import java.nio.charset.StandardCharsets
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Foreground service that:
 *  - samples the accelerometer at 25Hz, converts to milli-g (1000 = 1g, the unit the
 *    phone-side OSD and ML algorithms expect) and sends 1-second batches to the phone
 *  - samples heart rate and sends it every few seconds
 *  - sends watch settings (battery, version, sample rate) periodically
 *  - receives the detection state back from the phone and drives local alerting
 *    (vibration on WARNING, vibration + beep on ALARM)
 *  - watches the phone link: a short pulse when no /osd/alarm_state has arrived for a
 *    while (phone dead or its app killed), and one pulse when the phone enters FAULT.
 *    The decisions are in [LinkAlertPolicy]; this class only feeds and executes them.
 *  - lets the user ask the phone to pause alarms or dismiss a false alarm
 */
class SensorDataService : Service(), SensorEventListener, MessageClient.OnMessageReceivedListener {

    private val tag = "SensorDataService"

    private lateinit var sensorManager: SensorManager
    private var hrSensor: Sensor? = null
    private var accelSensor: Sensor? = null
    private lateinit var alerter: Alerter
    private val messageClient by lazy { Wearable.getMessageClient(this) }
    private val nodeClient by lazy { Wearable.getNodeClient(this) }

    private val notificationManager by lazy {
        getSystemService(NOTIFICATION_SERVICE) as NotificationManager
    }

    private val handler = Handler(Looper.getMainLooper())

    // WakeLock to keep CPU awake briefly during periodic sends (when display is off)
    private lateinit var wakeLock: PowerManager.WakeLock

    // Accelerometer batching - buffer 5 seconds at 25Hz.
    // Storing raw FloatArray (x,y,z) for future 3D data transmission
    private val accelBuffer = ArrayList<FloatArray>(BATCH_SIZE)

    // Latest heart rate reading (sent on a timer, not on change, so the phone's
    // "HR frozen" fault check sees a regular stream)
    private var latestHr = -1

    // Per-message sequence numbers used by phone-side timing diagnostics.
    private var accelSeq = 0L
    private var hrSeq = 0L
    private var settingsSeq = 0L

    // Cache of connected node IDs so we don't look them up for every message
    private var cachedNodeIds: List<String> = emptyList()
    private var nodeCacheTimeMillis = 0L

    // Alerting suppression: the effective mute deadline from linkPolicy, i.e. the phone's
    // muted_until_ms, or a local mute the phone has not confirmed (see LinkAlertPolicy).
    // These deadlines and timestamps are SystemClock.elapsedRealtime() values, so that a
    // wall-clock step neither stretches a mute nor hides a link loss.
    private var pausedUntilElapsed = 0L
    private var pauseIsWatchOnly = false
    private var dismissGraceUntilElapsed = 0L
    private var lastAlarmStateElapsed = 0L
    private var lastAlarmLatencyMs = -1L
    private var lastAlarmStateSeq = -1L

    // Alarm state currently shown as a notification (UNKNOWN = none showing)
    private var shownAlarmNotificationState = AlarmStates.UNKNOWN

    // True once sensors and periodic ticks have been started in this service instance
    private var monitoringStarted = false

    // Phone link-loss / fault alerting
    private lateinit var linkPolicy: LinkAlertPolicy
    private val prefs by lazy { getSharedPreferences(PREFS_NAME, MODE_PRIVATE) }
    private var vibrateOnLinkLoss = true
    private val alarmManager by lazy { getSystemService(ALARM_SERVICE) as AlarmManager }
    private lateinit var linkCheckIntent: PendingIntent

    // Elapsed-realtime trigger time of the pending link-check alarm, 0 if none
    private var scheduledLinkCheckAtElapsed = 0L
    private var loggedInexactAlarms = false

    /**
     * Fired by AlarmManager so link-loss pulses still happen when the CPU is suspended:
     * the main-looper tick (postDelayed) does not advance while the CPU sleeps, and
     * nothing else wakes it once the phone has stopped sending. AlarmManager holds a
     * wakelock for the duration of onReceive(); Alerter.pulse() holds its own short one.
     */
    private val linkCheckReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != ACTION_LINK_CHECK) return
            Log.d(tag, "link check alarm")
            scheduledLinkCheckAtElapsed = 0
            refreshLinkState()
        }
    }

    private val _uiState = MutableStateFlow(WatchUiState())
    val uiState: StateFlow<WatchUiState> = _uiState.asStateFlow()

    private val binder = LocalBinder()

    inner class LocalBinder : Binder() {
        fun getService(): SensorDataService = this@SensorDataService
    }

    override fun onBind(intent: Intent?): IBinder {
        Log.d(tag, "Service bound")
        return binder
    }

    override fun onCreate() {
        super.onCreate()
        Log.d(tag, "SensorDataService created")

        val attributionContext = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            createAttributionContext("health_monitoring")
        } else {
            this
        }
        sensorManager = attributionContext.getSystemService(SENSOR_SERVICE) as SensorManager
        hrSensor = sensorManager.getDefaultSensor(Sensor.TYPE_HEART_RATE)
        accelSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        alerter = Alerter(this)
        linkPolicy = LinkAlertPolicy(
            elapsed = SystemClock::elapsedRealtime,
            wall = System::currentTimeMillis,
            lastFaultPulseAtElapsed = readLastFaultPulseAt(),
        )
        vibrateOnLinkLoss = readVibrateOnLinkLoss()
        _uiState.update { it.copy(vibrateOnLinkLoss = vibrateOnLinkLoss) }

        // An alarm notification left over from a previous process (e.g. killed during a
        // WARNING/ALARM) is not tracked by shownAlarmNotificationState, so
        // cancelAlarmNotification() would never clear it. Nothing is alarming yet.
        notificationManager.cancel(ALARM_NOTIFICATION_ID)

        // Initialize WakeLock for keeping CPU awake during periodic sends
        val powerManager = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SensorDataService:periodicSend")

        createNotificationChannel()
        startForeground(NOTIFICATION_ID, createNotification())

        messageClient.addListener(this)

        linkCheckIntent = PendingIntent.getBroadcast(
            this, LINK_CHECK_REQUEST_CODE,
            Intent(ACTION_LINK_CHECK).setPackage(packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        ContextCompat.registerReceiver(
            this, linkCheckReceiver, IntentFilter(ACTION_LINK_CHECK),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.d(tag, "SensorDataService started, action=${intent?.action}")
        // Actions triggered from the alarm notification buttons
        when (intent?.action) {
            ACTION_DISMISS_ALARM -> dismissAlarm()
            ACTION_PAUSE_ALARMS -> requestPauseAlarms(PAUSE_10_MIN_SECONDS)
        }
        // A notification action can be the intent that creates this service (for example
        // after the process was killed), so it must not skip starting the monitoring.
        // On API 34+ this start path needs the HIGH_SAMPLING_RATE_SENSORS declaration in
        // AndroidManifest.xml: without it, onCreate() -> startForeground(type health)
        // throws SecurityException when no body-sensor permission is granted.
        if (intent?.action != null && monitoringStarted) return START_STICKY

        if (ENABLE_CONTINUOUS_WAKELOCK_TEST && !wakeLock.isHeld) {
            wakeLock.acquire()
            Log.w(tag, "TEMP WAKELOCK TEST: continuous wakelock ACQUIRED")
        }

        startSensors()
        handler.removeCallbacks(periodicTickRunnable)
        handler.removeCallbacks(settingsRunnable)
        handler.post(periodicTickRunnable)
        // First settings send after a short delay to allow initial node connection
        handler.postDelayed(settingsRunnable, 2000L)
        monitoringStarted = true
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        Log.d(tag, "SensorDataService destroyed")
        sensorManager.unregisterListener(this)
        messageClient.removeListener(this)
        handler.removeCallbacksAndMessages(null)
        alarmManager.cancel(linkCheckIntent)
        unregisterReceiver(linkCheckReceiver)
        if (wakeLock.isHeld) {
            wakeLock.release()
            Log.w(tag, "TEMP WAKELOCK TEST: wakelock RELEASED in onDestroy")
        }
        alerter.release()
        // Don't leave an ongoing "SEIZURE ALARM" notification behind once nothing drives it
        notificationManager.cancel(ALARM_NOTIFICATION_ID)
    }

    // ---------------------------------------------------------------- sensors

    private fun startSensors() {
        hrSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
        }
        accelSensor?.let {
            // Request 1 second of hardware batching (1,000,000 microseconds)
            // to allow CPU to sleep between batches.
            sensorManager.registerListener(this, it, ACCEL_SAMPLE_PERIOD_US, 1_000_000)
            //sensorManager.registerListener(this, it, ACCEL_SAMPLE_PERIOD_US, 0)
        }
    }

    override fun onSensorChanged(event: SensorEvent?) {
        when (event?.sensor?.type) {
            Sensor.TYPE_HEART_RATE -> {
                val hr = event.values[0].toInt()
                // Log.d(tag, "onSensorChanged: HR=$hr")
                if (hr > 0) {
                    latestHr = hr
                    _uiState.update { it.copy(heartRate = hr) }
                }
            }

            Sensor.TYPE_ACCELEROMETER -> {
                // Store raw values to buffer. Intensive calculations (magnitude, rounding)
                // and transmission are moved to sendBatchedAccelData to reduce CPU wake time.
                accelBuffer.add(event.values.clone())

                if (accelBuffer.size >= BATCH_SIZE) {
                   // Log.d(tag, "onSensorChanged: Sending Data...")
                   sendBatchedAccelData()
                }
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        // Not used
    }

    // ------------------------------------------------------------- messaging

    override fun onMessageReceived(messageEvent: MessageEvent) {
        Log.d(tag, "onMessageReceived: ${messageEvent.path}")
        when (messageEvent.path) {
            MessagePaths.ALARM_STATE -> handleAlarmState(messageEvent.data)
            MessagePaths.REQUEST_SETTINGS -> sendSettings()
        }
    }

    private fun handleAlarmState(data: ByteArray) {
        try {
            val json = JSONObject(String(data, StandardCharsets.UTF_8))
            val state = json.optInt("alarm_state", AlarmStates.UNKNOWN)
            val phrase = json.optString("alarm_phrase", "")
            val now = System.currentTimeMillis()
            val accelSeq = json.optLong("accel_seq", -1L)
            val accelSentMs = json.optLong("accel_sent_ms", -1L)
            val phoneReceivedMs = json.optLong("phone_received_ms", -1L)
            val phoneSentMs = json.optLong("phone_sent_ms", -1L)
            val mutedUntilMs = json.optLong("muted_until_ms", 0L)
            val audibleAlarmEnabled = json.optBoolean("audible_alarm_enabled", true)
            val vibrateOnlyAlerts = json.optBoolean("vibrate_only_alerts", false)
            val audibleWarningEnabled = json.optBoolean("audible_warning_enabled", true)
            val roundTripMs = if (accelSentMs > 0) now - accelSentMs else -1L
            val phoneProcessingMs = if (phoneReceivedMs > 0 && phoneSentMs > 0) {
                phoneSentMs - phoneReceivedMs
            } else {
                -1L
            }
            Log.d(tag, "handleAlarmState: state=$state phrase=$phrase")

            lastAlarmStateElapsed = SystemClock.elapsedRealtime()
            if (roundTripMs >= 0) {
                lastAlarmLatencyMs = roundTripMs
                lastAlarmStateSeq = accelSeq
                logAlarmLatency(accelSeq, roundTripMs, phoneProcessingMs)
            }
            // muted_until_ms is the phone's wall clock: converted to elapsed time, once, here
            linkPolicy.onAlarmState(state, mutedUntilMs)
            pausedUntilElapsed = linkPolicy.mutedUntilElapsed()
            pauseIsWatchOnly = linkPolicy.muteIsWatchOnly()
            // A fresh OK/MUTE from the phone means the dismiss has been processed
            if (state == AlarmStates.OK || state == AlarmStates.MUTE) {
                dismissGraceUntilElapsed = 0
            }
            _uiState.update {
                it.copy(
                    alarmState = state,
                    alarmPhrase = phrase,
                    phoneConnected = true,
                    pausedUntilElapsedMs = pausedUntilElapsed,
                    pauseIsWatchOnly = pauseIsWatchOnly,
                    audibleAlarmEnabled = audibleAlarmEnabled,
                    vibrateOnlyAlerts = vibrateOnlyAlerts,
                    audibleWarningEnabled = audibleWarningEnabled,
                    lastAlarmLatencyMs = lastAlarmLatencyMs,
                    lastAlarmStateAgeMs = 0,
                    lastAlarmStateAtElapsedMs = lastAlarmStateElapsed,
                    lastAlarmStateSeq = lastAlarmStateSeq,
                )
            }
            updateAlerting()
            // Ends any link loss; gives the fault pulse once a FAULT/NETFAULT is confirmed
            checkLink()
        } catch (e: Exception) {
            Log.e(tag, "Error parsing alarm state", e)
        }
    }

    private fun sendBatchedAccelData() {
        if (accelBuffer.isEmpty()) return
        val sentMs = System.currentTimeMillis()
        val seq = ++accelSeq
        Log.d(tag, "sendBatchedAccelData: seq=$seq sending ${accelBuffer.size} samples at $sentMs")
        try {
            val jsonArray = JSONArray()

            // Calculate magnitudes for current phone app compatibility
            // This is done once per batch (1Hz) instead of 25Hz.
            accelBuffer.forEach { values ->
                val x = values[0]
                val y = values[1]
                val z = values[2]

                // Convert m/s^2 to milli-g (1000 = 1g)
                val magnitudeMg = sqrt((x * x + y * y + z * z).toDouble()) *
                        1000.0 / SensorManager.GRAVITY_EARTH

                // Round to 0.1 milli-g to keep the JSON payload small
                jsonArray.put((magnitudeMg * 10).roundToInt() / 10.0)
            }

            accelBuffer.clear()
            val json = JSONObject()
                .put("samples", jsonArray)
                .put("seq", seq)
                .put("sent_ms", sentMs)
            Log.i(
                tag,
                "txTiming path=${MessagePaths.ACCEL_DATA} seq=$seq sentMs=$sentMs samples=${jsonArray.length()}"
            )
            // Log.d(tag, "sendBatchedAccelData: sending ${json.toString()} ")
            sendMessage(MessagePaths.ACCEL_DATA, json.toString().toByteArray(StandardCharsets.UTF_8))
        } catch (e: Exception) {
            Log.e(tag, "Error creating or sending batched accel data", e)
        }
    }

    private fun sendHrData() {
        if (latestHr <= 0) return
        val sentMs = System.currentTimeMillis()
        val seq = ++hrSeq
        try {
            val json = JSONObject()
                .put("hr", latestHr)
                .put("seq", seq)
                .put("sent_ms", sentMs)
            Log.i(tag, "txTiming path=${MessagePaths.HR_DATA} seq=$seq sentMs=$sentMs hr=$latestHr")
            // Log.d(tag, "sendHrData: sending ${json.toString()}")
            sendMessage(MessagePaths.HR_DATA, json.toString().toByteArray(StandardCharsets.UTF_8))
        } catch (e: Exception) {
            Log.e(tag, "Error creating or sending HR data", e)
        }
    }

    private fun sendSettings() {
        val sentMs = System.currentTimeMillis()
        val seq = ++settingsSeq
        try {
            val json = JSONObject()
            json.put("version", packageManager.getPackageInfo(packageName, 0).versionName)
            json.put("name", getString(R.string.app_name))
            json.put("sample_freq", SAMPLE_FREQ_HZ)
            json.put("seq", seq)
            json.put("sent_ms", sentMs)
            val battery = readBatteryPc()
            if (battery >= 0) {
                json.put("battery", battery)
                _uiState.update { it.copy(batteryPc = battery) }
            }
            Log.i(tag, "txTiming path=${MessagePaths.SETTINGS} seq=$seq sentMs=$sentMs battery=$battery")
            sendMessage(MessagePaths.SETTINGS, json.toString().toByteArray(StandardCharsets.UTF_8))
        } catch (e: Exception) {
            Log.e(tag, "Error creating or sending settings", e)
        }
    }

    private fun sendUserAction(json: JSONObject) {
        sendMessage(MessagePaths.USER_ACTION, json.toString().toByteArray(StandardCharsets.UTF_8))
    }

    /**
     * Send a message to all connected nodes, using a short-lived cache of node IDs
     * so we don't do a node lookup for every one of the ~1/sec data messages.
     */
    private fun sendMessage(path: String, data: ByteArray) {
        val now = System.currentTimeMillis()
        Log.d(tag, "sendMessage: path=$path, time=$now, cacheValid=${cachedNodeIds.isNotEmpty() && now - nodeCacheTimeMillis < NODE_CACHE_MS}")
        
        if (cachedNodeIds.isNotEmpty() && now - nodeCacheTimeMillis < NODE_CACHE_MS) {
            Log.d(tag, "sendMessage: using cached nodes (${cachedNodeIds.size} nodes)")
            cachedNodeIds.forEach { nodeId -> sendToNode(nodeId, path, data) }
            return
        }
        
        Log.d(tag, "sendMessage: cache expired or empty, doing node lookup")
        nodeClient.connectedNodes.addOnSuccessListener { nodes ->
            cachedNodeIds = nodes.map { it.id }
            nodeCacheTimeMillis = System.currentTimeMillis()
            if (nodes.isEmpty()) {
                Log.w(tag, "sendMessage: no connected nodes for $path")
                return@addOnSuccessListener
            }
            Log.d(tag, "sendMessage: found ${nodes.size} connected nodes, sending $path")
            nodes.forEach { node -> sendToNode(node.id, path, data) }
        }.addOnFailureListener { e ->
            Log.e(tag, "Error getting connected nodes", e)
            cachedNodeIds = emptyList()
        }
    }

    private fun sendToNode(nodeId: String, path: String, data: ByteArray) {
        messageClient.sendMessage(nodeId, path, data)
            .addOnFailureListener { e ->
                Log.e(tag, "Error sending $path to $nodeId", e)
                cachedNodeIds = emptyList()
            }
    }

    private fun logAlarmLatency(seq: Long, roundTripMs: Long, phoneProcessingMs: Long) {
        val message = "alarmLatency seq=$seq roundTripMs=$roundTripMs phoneProcessingMs=$phoneProcessingMs"
        when {
            roundTripMs >= LATENCY_CRITICAL_MS -> Log.e(tag, "timingCritical $message")
            roundTripMs >= LATENCY_WARN_MS -> Log.w(tag, "timingWarn $message")
            else -> Log.i(tag, "timingOk $message")
        }
    }

    // ------------------------------------------------------------ user actions

    /**
     * Pause all alarms, including link-loss and fault pulses; sensor data keeps streaming.
     * The phone is asked to pause too, and the watch starts its own mute timer at once,
     * since the phone may not receive or confirm the request (link lost or about to be).
     * See LinkAlertPolicy for when the phone's muted_until_ms takes over again.
     */
    fun requestPauseAlarms(seconds: Long) {
        Log.i(tag, "requestPauseAlarms(seconds=$seconds)")
        linkPolicy.onPauseRequested(seconds * 1000L)
        applyMute()
        sendUserAction(JSONObject().put("action", "mute").put("seconds", seconds))
    }

    /** Cancel the current alarm pause, on the watch and on the phone. */
    fun cancelPause() {
        Log.i(tag, "cancelPause()")
        linkPolicy.onPauseCancelled()
        applyMute()
        sendUserAction(JSONObject().put("action", "unmute"))
        // A link-loss pulse held back by the mute is due now
        checkLink()
    }

    /** "Vibrate when phone link lost" setting, persisted in SharedPreferences. */
    fun setVibrateOnLinkLoss(enabled: Boolean) {
        Log.i(tag, "setVibrateOnLinkLoss($enabled)")
        vibrateOnLinkLoss = enabled
        prefs.edit { putBoolean(PREF_VIBRATE_ON_LINK_LOSS, enabled) }
        _uiState.update { it.copy(vibrateOnLinkLoss = enabled) }
        checkLink()
    }

    // No component is directBootAware, so credential-encrypted prefs are always available here.
    private fun readVibrateOnLinkLoss(): Boolean = prefs.getBoolean(PREF_VIBRATE_ON_LINK_LOSS, true)

    /**
     * Last fault-pulse time from a previous process, so a crash/restart loop cannot repeat
     * the fault pulse. Elapsed time restarts at boot: see restoredLastFaultPulseAt().
     */
    private fun readLastFaultPulseAt(): Long = restoredLastFaultPulseAt(
        storedAtElapsed = if (prefs.contains(PREF_LAST_FAULT_PULSE_ELAPSED)) {
            prefs.getLong(PREF_LAST_FAULT_PULSE_ELAPSED, 0L)
        } else {
            null
        },
        storedBootCount = if (prefs.contains(PREF_LAST_FAULT_PULSE_BOOT_COUNT)) {
            prefs.getInt(PREF_LAST_FAULT_PULSE_BOOT_COUNT, -1)
        } else {
            null
        },
        currentBootCount = readBootCount(),
        nowElapsed = SystemClock.elapsedRealtime(),
    )

    private fun saveLastFaultPulseAt(atElapsed: Long) {
        val bootCount = readBootCount()
        prefs.edit {
            putLong(PREF_LAST_FAULT_PULSE_ELAPSED, atElapsed)
            if (bootCount != null) {
                putInt(PREF_LAST_FAULT_PULSE_BOOT_COUNT, bootCount)
            } else {
                remove(PREF_LAST_FAULT_PULSE_BOOT_COUNT)
            }
        }
    }

    /**
     * Settings.Global.BOOT_COUNT (public, API 24+, @Readable without a target-SDK limit),
     * or null if it cannot be read. Guarded anyway: a restricted Settings.Global read
     * (reduce_motion inside Wear Compose 1.2.1 at targetSdk 36, PR #8) crashed this app.
     */
    private fun readBootCount(): Int? = try {
        Settings.Global.getInt(contentResolver, Settings.Global.BOOT_COUNT)
    } catch (e: Settings.SettingNotFoundException) {
        Log.w(tag, "BOOT_COUNT not set", e)
        null
    } catch (e: RuntimeException) {
        // SecurityException or a provider failure: fall back to the elapsed-time test
        Log.w(tag, "Cannot read BOOT_COUNT", e)
        null
    }

    private fun applyMute() {
        pausedUntilElapsed = linkPolicy.mutedUntilElapsed()
        pauseIsWatchOnly = linkPolicy.muteIsWatchOnly()
        _uiState.update {
            it.copy(pausedUntilElapsedMs = pausedUntilElapsed, pauseIsWatchOnly = pauseIsWatchOnly)
        }
        updateAlerting()
    }

    /**
     * Dismiss a false alarm: silence the watch's own alerts for DISMISS_GRACE_MS, or until
     * the phone answers with OK or MUTE, and send the phone an "accept".
     *
     * The phone does not mute anything for an accept: SdServer.acceptAlarm() (Android_Pebble_SD)
     * clears its standing (latched) alarm flags, and it neither cancels nor restarts a pending
     * SMS countdown.  Once no countdown is pending, the accept ends the SMS episode, so an alarm
     * that still stands sends a fresh SMS / phone call alarm.  Use Mute (requestPauseAlarms())
     * to stop the phone's alarms, SMS and calls.
     */
    fun dismissAlarm() {
        Log.i(tag, "dismissAlarm()")
        // Keep local alerts quiet until the phone confirms with a fresh OK/MUTE state
        dismissGraceUntilElapsed = SystemClock.elapsedRealtime() + DISMISS_GRACE_MS
        updateAlerting()
        sendUserAction(JSONObject().put("action", "accept"))
    }

    // --------------------------------------------------------------- alerting

    private fun updateAlerting() {
        val now = SystemClock.elapsedRealtime()
        val state = _uiState.value
        val suppressed = now < pausedUntilElapsed ||
                now < dismissGraceUntilElapsed ||
                !state.phoneConnected
        when {
            suppressed -> {
                alerter.stopAll()
                cancelAlarmNotification()
            }

            state.alarmState in AlarmStates.ALARMING && state.audibleAlarmEnabled -> {
                alerter.startAlarm(state.vibrateOnlyAlerts)
                showAlarmNotification(state)
            }

            state.alarmState == AlarmStates.WARNING && state.audibleWarningEnabled -> {
                alerter.startWarning()
                showAlarmNotification(state)
            }

            else -> {
                alerter.stopAll()
                cancelAlarmNotification()
            }
        }
    }

    /**
     * Post a full-screen, high-priority notification so the alarm surfaces even when
     * the screen is off or another app is in the foreground.  The full-screen intent
     * opens MainActivity (which has the big dismiss button); the notification itself
     * carries Dismiss and Pause actions for one-tap handling.
     */
    private fun showAlarmNotification(state: WatchUiState) {
        if (shownAlarmNotificationState == state.alarmState) return
        shownAlarmNotificationState = state.alarmState

        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val fullScreenIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            flags
        )
        val dismissIntent = PendingIntent.getService(
            this, 1,
            Intent(this, SensorDataService::class.java).setAction(ACTION_DISMISS_ALARM),
            flags
        )
        val pauseIntent = PendingIntent.getService(
            this, 2,
            Intent(this, SensorDataService::class.java).setAction(ACTION_PAUSE_ALARMS),
            flags
        )

        val title = if (state.alarmState in AlarmStates.ALARMING) "SEIZURE ALARM" else "Seizure warning"
        val notification = NotificationCompat.Builder(this, ALARM_CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(state.alarmPhrase.ifBlank { AlarmStates.name(state.alarmState) })
            .setSmallIcon(R.drawable.ic_notification)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setOngoing(true)
            .setContentIntent(fullScreenIntent)
            .setFullScreenIntent(fullScreenIntent, true)
            .addAction(0, "Dismiss", dismissIntent)
            .addAction(0, "Mute 10m", pauseIntent)
            .build()
        notificationManager.notify(ALARM_NOTIFICATION_ID, notification)
    }

    private fun cancelAlarmNotification() {
        if (shownAlarmNotificationState == AlarmStates.UNKNOWN) return
        shownAlarmNotificationState = AlarmStates.UNKNOWN
        notificationManager.cancel(ALARM_NOTIFICATION_ID)
    }

    // ------------------------------------------------------------ phone link

    /** Refresh the age shown in the UI, then re-evaluate the link (tick and alarm paths). */
    private fun refreshLinkState() {
        val alarmStateAgeMs = if (lastAlarmStateElapsed > 0) {
            SystemClock.elapsedRealtime() - lastAlarmStateElapsed
        } else {
            -1L
        }
        _uiState.update { it.copy(lastAlarmStateAgeMs = alarmStateAgeMs) }
        checkLink()
    }

    private fun checkLink() {
        val decision = linkPolicy.evaluate(isCharging(), vibrateOnLinkLoss)
        if (decision.phoneConnected != _uiState.value.phoneConnected) {
            Log.i(tag, "phoneConnected -> ${decision.phoneConnected} (silence ${decision.silenceMs} ms)")
            _uiState.update { it.copy(phoneConnected = decision.phoneConnected) }
            updateAlerting()
        }
        if (decision.mutedUntilElapsedMs != pausedUntilElapsed ||
            decision.muteIsWatchOnly != pauseIsWatchOnly
        ) {
            // The effective mute changed (e.g. a local mute expired): a running phone
            // ALARM/WARNING must resume now, not with the next /osd/alarm_state
            pausedUntilElapsed = decision.mutedUntilElapsedMs
            pauseIsWatchOnly = decision.muteIsWatchOnly
            _uiState.update {
                it.copy(pausedUntilElapsedMs = pausedUntilElapsed, pauseIsWatchOnly = pauseIsWatchOnly)
            }
            updateAlerting()
        }
        when (decision.action) {
            LinkAlertAction.LINK_LOSS_PULSE -> {
                Log.w(tag, "phone link lost for ${decision.silenceMs} ms: pulse")
                alerter.pulse(LinkAlertPolicy.PULSE_DURATION_MS)
            }

            LinkAlertAction.FAULT_PULSE -> {
                Log.w(tag, "phone fault confirmed: pulse")
                alerter.pulse(LinkAlertPolicy.PULSE_DURATION_MS)
                saveLastFaultPulseAt(linkPolicy.lastFaultPulseAtElapsed)
            }

            LinkAlertAction.NONE -> Unit
        }
        scheduleLinkCheck(decision.nextEvaluationAtElapsedMs)
    }

    /**
     * Keep the single wake-up alarm at [atElapsed] (elapsed realtime), moving it whenever the
     * policy's next evaluation time changes (see linkCheckTriggerAt). While the phone is
     * connected each message pushes it back, which costs one binder call and no wake-up;
     * when the link drops it fires when the first pulse is due. The same PendingIntent
     * replaces the pending alarm, so alarms never stack.
     *
     * setExactAndAllowWhileIdle (API 23+) fires in Doze too, subject to the platform's
     * allow-while-idle rate limits. On API 31+ it needs SCHEDULE_EXACT_ALARM: pre-granted
     * on API 31-33 (the user can revoke it); on API 34+ denied by default for new installs
     * of apps targeting 33+ (kept on upgrade from an earlier Android version, denied after
     * backup/restore). Without it we fall back to the inexact setAndAllowWhileIdle, which
     * may fire many minutes late in Doze. canScheduleExactAlarms() is checked on every call.
     */
    private fun scheduleLinkCheck(atElapsed: Long) {
        val now = SystemClock.elapsedRealtime()
        val triggerAt = linkCheckTriggerAt(
            scheduledLinkCheckAtElapsed, atElapsed, now, MIN_LINK_CHECK_DELAY_MS
        ) ?: return
        val type = AlarmManager.ELAPSED_REALTIME_WAKEUP
        try {
            if (canScheduleExactAlarms()) {
                alarmManager.setExactAndAllowWhileIdle(type, triggerAt, linkCheckIntent)
            } else {
                if (!loggedInexactAlarms) {
                    Log.w(tag, "Exact alarms not permitted: link-loss pulses may be late in Doze")
                    loggedInexactAlarms = true
                }
                alarmManager.setAndAllowWhileIdle(type, triggerAt, linkCheckIntent)
            }
        } catch (e: SecurityException) {
            Log.e(tag, "Cannot schedule exact link check, using inexact", e)
            alarmManager.setAndAllowWhileIdle(type, triggerAt, linkCheckIntent)
        }
        scheduledLinkCheckAtElapsed = triggerAt
    }

    private fun canScheduleExactAlarms(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            alarmManager.canScheduleExactAlarms()
        } else {
            true
        }

    // -------------------------------------------------------------- periodics

    /** 5s tick: send HR, check phone connection freshness, refresh alerting. */
    private val periodicTickRunnable = object : Runnable {
        override fun run() {
            val currentTimeMs = System.currentTimeMillis()
            Log.d(tag, "periodicTickRunnable: tick at $currentTimeMs (display off detection)")
            
            try {
                // Use short per-tick wakelock only when continuous test mode is disabled.
                if (!ENABLE_CONTINUOUS_WAKELOCK_TEST && !wakeLock.isHeld) {
                    wakeLock.acquire(5000)  // 5-second timeout
                    Log.d(tag, "periodicTickRunnable: WakeLock acquired")
                }
                
                sendHrData()
                refreshLinkState()
            } finally {
                // Always reschedule, even if there's an exception
                handler.postDelayed(this, PERIODIC_TICK_MS)
                
                // Release WakeLock after a brief delay to allow batched accel data sends
                if (!ENABLE_CONTINUOUS_WAKELOCK_TEST && wakeLock.isHeld) {
                    wakeLock.release()
                    Log.d(tag, "periodicTickRunnable: WakeLock released")
                }
            }
        }
    }

    /**
     * 60s tick: send settings. The phone clears its "have settings" flag every
     * 60s, so it needs them at least that often.
     */
    private val settingsRunnable = object : Runnable {
        override fun run() {
            sendSettings()
            handler.postDelayed(this, SETTINGS_INTERVAL_MS)
        }
    }

    // ------------------------------------------------------------------ misc

    /** Plugged in (AC, USB, wireless or dock): the watch is off the wrist. */
    private fun isCharging(): Boolean {
        val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: return false
        return intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
    }

    private fun readBatteryPc(): Int {
        val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: return -1
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        return if (level >= 0 && scale > 0) level * 100 / scale else -1
    }

    private fun createNotificationChannel() {
        // Channels only exist from API 26; NotificationCompat ignores the channel id below that
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_description)
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        notificationManager.createNotificationChannel(channel)

        // Alarm channel: high importance so it pops up, but silent - the Alerter
        // owns vibration and sound, and channel effects would fight with it.
        val alarmChannel = NotificationChannel(
            ALARM_CHANNEL_ID,
            getString(R.string.alarm_channel_name),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = getString(R.string.alarm_channel_description)
            setSound(null, null)
            enableVibration(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        notificationManager.createNotificationChannel(alarmChannel)
    }

    private fun createNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_text))
            .setSmallIcon(R.drawable.ic_notification)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    companion object {
        private const val NOTIFICATION_ID = 1
        private const val CHANNEL_ID = "sensor_data_service_channel"
        private const val ALARM_NOTIFICATION_ID = 2
        private const val ALARM_CHANNEL_ID = "seizure_alarm_channel"

        const val ACTION_DISMISS_ALARM = "uk.org.openseizuredetector.action.DISMISS_ALARM"
        const val ACTION_PAUSE_ALARMS = "uk.org.openseizuredetector.action.PAUSE_ALARMS"
        private const val ACTION_LINK_CHECK = "uk.org.openseizuredetector.action.LINK_CHECK"
        private const val LINK_CHECK_REQUEST_CODE = 3
        private const val MIN_LINK_CHECK_DELAY_MS = 1_000L

        private const val PREFS_NAME = "osd_watch_prefs"
        private const val PREF_VIBRATE_ON_LINK_LOSS = "vibrate_on_link_loss"
        private const val PREF_LAST_FAULT_PULSE_ELAPSED = "last_fault_pulse_elapsed"
        private const val PREF_LAST_FAULT_PULSE_BOOT_COUNT = "last_fault_pulse_boot_count"

        private const val SAMPLE_FREQ_HZ = 25
        private const val ACCEL_SAMPLE_PERIOD_US = 1_000_000 / SAMPLE_FREQ_HZ
        private const val BATCH_SIZE = 5 * SAMPLE_FREQ_HZ // 5 seconds of samples

        private const val PERIODIC_TICK_MS = 5_000L
        private const val SETTINGS_INTERVAL_MS = 60_000L
        private const val NODE_CACHE_MS = 30_000L
        private const val LATENCY_WARN_MS = 30_000L
        private const val LATENCY_CRITICAL_MS = 120_000L

        const val PAUSE_10_MIN_SECONDS = 10 * 60L
        const val PAUSE_30_MIN_SECONDS = 30 * 60L
        private const val DISMISS_GRACE_MS = 60_000L

        // Diagnostic override only. The foreground service keeps monitoring alive;
        // this should normally stay false so the CPU can sleep between batches.
        private const val ENABLE_CONTINUOUS_WAKELOCK_TEST = false
    }
}
