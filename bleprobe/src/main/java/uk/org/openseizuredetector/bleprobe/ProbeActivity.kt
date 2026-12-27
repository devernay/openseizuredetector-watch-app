package uk.org.openseizuredetector.bleprobe

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import android.view.WindowManager
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt

/**
 * OSD BLE probe.
 *
 * 1. Reports device, Bluetooth-peripheral and sensor capabilities.
 * 2. Measures the real accelerometer delivery rate when 25 Hz is requested.
 * 3. Runs a GATT server implementing the OSD phone app's BLE2 protocol
 *    (Android_Pebble_SD doc/BLE_Datasource_Specification.md), advertising service 0x85E9,
 *    so the stock OSD phone app ("BLE2" data source) can connect and analyse live data.
 *
 * Everything is shown on screen and logged under tag "OsdBleProbe" (adb logcat -s OsdBleProbe).
 */
// Permissions are requested in onCreate. The BLE steps only run once the Bluetooth
// permissions are granted (see start()), and HR registration is wrapped in safe {}.
@Suppress("MissingPermission")
class ProbeActivity : Activity(), SensorEventListener {

    private val tag = "OsdBleProbe"
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var textView: TextView
    private lateinit var scrollView: ScrollView
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private lateinit var sensorManager: SensorManager
    private var accel: Sensor? = null
    private var hrSensor: Sensor? = null

    private var btManager: BluetoothManager? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var gattServer: BluetoothGattServer? = null
    private val pendingServices = ArrayDeque<BluetoothGattService>()

    private lateinit var accDataChar: BluetoothGattCharacteristic
    private lateinit var battChar: BluetoothGattCharacteristic
    private lateinit var hrChar: BluetoothGattCharacteristic

    // Per-connection state (the phone app connects one central at a time)
    private var device: BluetoothDevice? = null
    private var mtu = 23
    private var accNotifyEnabled = false
    private var hrNotifyEnabled = false
    private var accFmtRead = false
    private var notificationInFlight = false
    private var advertisingRestarts = 0

    // Rate measurement
    private var rateWindowStartNs = 0L
    private var rateCount = 0
    private var lastTsNs = 0L
    private var maxGapMs = 0.0
    private var rateReports = 0

    // Outgoing x,y,z int16 milli-g triplets waiting for a notification slot
    private val accQueue = ArrayDeque<ShortArray>()
    private var framesSent = 0L
    private var lastHr = 0
    private var statusWrites = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        textView = TextView(this).apply {
            textSize = 11f
            setPadding(24, 32, 24, 64)
        }
        scrollView = ScrollView(this).apply { addView(textView) }
        setContentView(scrollView)

        sensorManager = getSystemService(SENSOR_SERVICE) as SensorManager
        accel = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        hrSensor = sensorManager.getDefaultSensor(Sensor.TYPE_HEART_RATE)

        val missing = requiredPermissions().filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) start() else requestPermissions(missing.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        perms.forEachIndexed { i, p ->
            log("permission $p: ${if (results.getOrNull(i) == PackageManager.PERMISSION_GRANTED) "granted" else "DENIED"}")
        }
        start()
    }

    private fun bluetoothPermissions(): List<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            emptyList() // install-time BLUETOOTH / BLUETOOTH_ADMIN before API 31
        }

    private fun requiredPermissions(): List<String> = buildList {
        addAll(bluetoothPermissions())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            add("android.permission.health.READ_HEART_RATE")
        } else {
            add(Manifest.permission.BODY_SENSORS)
        }
    }

    private fun start() {
        reportDevice()
        reportSensors()
        startSensors()
        // On API 31+ openGattServer(), startAdvertising() and getBondState() throw
        // SecurityException without these, which would crash the probe and lose the log.
        val missingBt = bluetoothPermissions().filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missingBt.isNotEmpty()) {
            log("RESULT: Bluetooth permission denied ($missingBt) - BLE peripheral test skipped; grant it in Settings and restart the probe")
            return
        }
        startBle()
    }

    override fun onDestroy() {
        super.onDestroy()
        sensorManager.unregisterListener(this)
        try {
            advertiser?.stopAdvertising(advertiseCallback)
            gattServer?.close()
        } catch (e: Exception) {
            Log.w(tag, "BLE shutdown", e)
        }
        handler.removeCallbacksAndMessages(null)
    }

    // ------------------------------------------------------------------ reports

    private fun reportDevice() {
        log("== Device")
        log("model=${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})")
        log("android=${Build.VERSION.RELEASE} sdk=${Build.VERSION.SDK_INT} build=${Build.DISPLAY}")
        val gmsVersion = try {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo("com.google.android.gms", 0).versionName
        } catch (e: PackageManager.NameNotFoundException) {
            "not installed"
        }
        log("google play services=$gmsVersion")
    }

    private fun reportSensors() {
        log("== Sensors")
        for (s in listOfNotNull(accel, hrSensor)) {
            log(
                "${typeName(s.type)}: '${s.name}' vendor=${s.vendor} v${s.version}" +
                        " range=${s.maximumRange} res=${s.resolution} power=${s.power}mA" +
                        " minDelay=${s.minDelay}us maxDelay=${s.maxDelay}us" +
                        " fifoMax=${s.fifoMaxEventCount} wakeUp=${s.isWakeUpSensor}"
            )
        }
        if (accel == null) log("NO ACCELEROMETER")
        if (hrSensor == null) log("no heart-rate sensor (TYPE_HEART_RATE)")
    }

    private fun typeName(type: Int) = when (type) {
        Sensor.TYPE_ACCELEROMETER -> "accelerometer"
        Sensor.TYPE_HEART_RATE -> "heart-rate"
        else -> "type$type"
    }

    // ------------------------------------------------------------------ sensors

    private fun startSensors() {
        accel?.let {
            // Same request as the watch app: 25 Hz, 1 s hardware batching
            val ok = sensorManager.registerListener(this, it, ACC_PERIOD_US, 1_000_000)
            log("accelerometer registered at 25 Hz: $ok")
        }
        hrSensor?.let {
            // Without the body-sensor permission this may fail or throw; log it either way
            val ok = safe { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) }
            log("heart-rate registered: ${ok ?: "SecurityException (permission denied)"}")
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> onAccel(event)
            Sensor.TYPE_HEART_RATE -> {
                val hr = event.values[0].roundToInt()
                if (hr > 0 && hr != lastHr) {
                    lastHr = hr
                    log("HR=$hr (accuracy=${event.accuracy})")
                }
                if (hr > 0) notifyHr(hr)
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun onAccel(event: SensorEvent) {
        val ts = event.timestamp
        if (rateWindowStartNs == 0L) rateWindowStartNs = ts
        if (lastTsNs != 0L) maxGapMs = maxOf(maxGapMs, (ts - lastTsNs) / 1e6)
        lastTsNs = ts
        rateCount++
        val elapsedS = (ts - rateWindowStartNs) / 1e9
        if (elapsedS >= RATE_WINDOW_S && rateReports < MAX_RATE_REPORTS) {
            rateReports++
            log(
                "accel rate: ${"%.2f".format(Locale.US, rateCount / elapsedS)} Hz over " +
                        "${"%.1f".format(Locale.US, elapsedS)} s (requested 25), max gap " +
                        "${maxGapMs.roundToInt()} ms; ${"%.1f".format(Locale.US, 125 / (rateCount / elapsedS))} s per 125 samples"
            )
            rateWindowStartNs = ts
            rateCount = 0
            maxGapMs = 0.0
        }

        // milli-g, 1000 = 1 g, the unit the BLE2 3D format specifies
        val scale = 1000.0 / SensorManager.GRAVITY_EARTH
        val frame = ShortArray(3) { i ->
            (event.values[i] * scale).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        if (device != null && accNotifyEnabled) {
            accQueue.addLast(frame)
            while (accQueue.size > MAX_QUEUED_FRAMES) accQueue.removeFirst()
            pumpAccNotifications()
        }
    }

    // ------------------------------------------------------------------ BLE

    private fun startBle() {
        log("== Bluetooth LE peripheral")
        btManager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager?
        val adapter: BluetoothAdapter? = btManager?.adapter
        if (adapter == null) {
            log("RESULT: no Bluetooth adapter")
            return
        }
        log("adapter enabled=${adapter.isEnabled} name='${safe { adapter.name }}'")
        log("le supported=${packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)}")
        log("isMultipleAdvertisementSupported=${adapter.isMultipleAdvertisementSupported}")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            log(
                "le2M=${adapter.isLe2MPhySupported} coded=${adapter.isLeCodedPhySupported}" +
                        " extendedAdv=${adapter.isLeExtendedAdvertisingSupported}"
            )
        }
        if (!adapter.isEnabled) {
            log("RESULT: Bluetooth is off - turn it on and restart the probe")
            return
        }
        advertiser = adapter.bluetoothLeAdvertiser
        if (advertiser == null) {
            log("RESULT: getBluetoothLeAdvertiser() == null -> NO peripheral mode, BLE2 transport impossible")
            return
        }
        gattServer = btManager?.openGattServer(this, gattCallback)
        if (gattServer == null) {
            log("RESULT: openGattServer() failed")
            return
        }
        buildServices()
        addNextService()
    }

    private fun buildServices() {
        val read = BluetoothGattCharacteristic.PROPERTY_READ
        val notify = BluetoothGattCharacteristic.PROPERTY_NOTIFY
        val pRead = BluetoothGattCharacteristic.PERMISSION_READ

        val osd = BluetoothGattService(SERV_OSD, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        accDataChar = BluetoothGattCharacteristic(CHAR_OSD_ACC_DATA, read or notify, pRead).also { it.addDescriptor(cccd()) }
        battChar = BluetoothGattCharacteristic(CHAR_OSD_BATT_DATA, read or notify, pRead).also { it.addDescriptor(cccd()) }
        osd.addCharacteristic(accDataChar)
        osd.addCharacteristic(battChar)
        osd.addCharacteristic(BluetoothGattCharacteristic(CHAR_OSD_WATCH_ID, read, pRead))
        osd.addCharacteristic(BluetoothGattCharacteristic(CHAR_OSD_WATCH_FW, read, pRead))
        osd.addCharacteristic(BluetoothGattCharacteristic(CHAR_OSD_ACC_FMT, read, pRead))
        osd.addCharacteristic(
            BluetoothGattCharacteristic(
                CHAR_OSD_STATUS,
                BluetoothGattCharacteristic.PROPERTY_WRITE,
                BluetoothGattCharacteristic.PERMISSION_WRITE
            )
        )
        pendingServices.addLast(osd)

        if (hrSensor != null) {
            val hrs = BluetoothGattService(SERV_HEART_RATE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
            hrChar = BluetoothGattCharacteristic(CHAR_HR_MEASUREMENT, notify, pRead).also { it.addDescriptor(cccd()) }
            hrs.addCharacteristic(hrChar)
            pendingServices.addLast(hrs)
        }
    }

    private fun cccd() = BluetoothGattDescriptor(
        CCCD, BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
    )

    /** Android only allows one addService() in flight; continue from onServiceAdded(). */
    private fun addNextService() {
        val next = pendingServices.removeFirstOrNull()
        if (next == null) {
            startAdvertising()
            return
        }
        if (gattServer?.addService(next) != true) log("addService(${next.uuid}) returned false")
    }

    private fun startAdvertising() {
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .setConnectable(true)
            .setTimeout(0)
            .build()
        // 0x85E9 is a 16-bit UUID on the Bluetooth base, so it fits the 31-byte advert easily
        val data = AdvertiseData.Builder()
            .addServiceUuid(ParcelUuid(SERV_OSD))
            .setIncludeDeviceName(false)
            .build()
        val scanResponse = AdvertiseData.Builder().setIncludeDeviceName(true).build()
        advertiser?.startAdvertising(settings, data, scanResponse, advertiseCallback)
        // Some stacks (e.g. the emulator) never call back; make that an explicit result
        handler.postDelayed(advertiseTimeout, ADVERTISE_TIMEOUT_MS)
    }

    private val advertiseTimeout = Runnable {
        log("RESULT: no advertising callback after ${ADVERTISE_TIMEOUT_MS / 1000} s -> treat peripheral mode as UNSUPPORTED")
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            handler.removeCallbacks(advertiseTimeout)
            if (advertisingRestarts == 0) {
                log("RESULT: advertising OSD service 0x85E9 OK - select this watch in the OSD phone app (BLE2)")
            } else {
                log("advertising restarted after disconnect #$advertisingRestarts: OK - the watch is reconnectable")
            }
        }

        override fun onStartFailure(errorCode: Int) {
            handler.removeCallbacks(advertiseTimeout)
            val reason = when (errorCode) {
                ADVERTISE_FAILED_DATA_TOO_LARGE -> "DATA_TOO_LARGE"
                ADVERTISE_FAILED_TOO_MANY_ADVERTISERS -> "TOO_MANY_ADVERTISERS"
                ADVERTISE_FAILED_ALREADY_STARTED -> "ALREADY_STARTED"
                ADVERTISE_FAILED_INTERNAL_ERROR -> "INTERNAL_ERROR"
                ADVERTISE_FAILED_FEATURE_UNSUPPORTED -> "FEATURE_UNSUPPORTED"
                else -> "code $errorCode"
            }
            log("RESULT: advertising FAILED: $reason")
        }
    }

    private val gattCallback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            ui {
                log("service ${service.uuid.toString().substring(4, 8)} added, status=$status")
                addNextService()
            }
        }

        override fun onConnectionStateChange(dev: BluetoothDevice, status: Int, newState: Int) {
            ui {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    log("CONNECTED: ${dev.address} '${safe { dev.name }}' bond=${safe { dev.bondState }}")
                    device = dev
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    log("disconnected: ${dev.address} status=$status (frames sent=$framesSent, status writes=$statusWrites)")
                    if (dev == device) {
                        resetConnection()
                        restartAdvertising()
                    }
                }
            }
        }

        override fun onMtuChanged(dev: BluetoothDevice, newMtu: Int) {
            ui {
                mtu = newMtu
                log("MTU=$newMtu -> ${framesPerNotification()} frames per notification")
            }
        }

        override fun onCharacteristicReadRequest(
            dev: BluetoothDevice, requestId: Int, offset: Int, characteristic: BluetoothGattCharacteristic
        ) {
            val value: ByteArray = when (characteristic.uuid) {
                CHAR_OSD_ACC_FMT -> {
                    ui {
                        if (!accFmtRead) log("phone read ACC_FMT -> 3 (3D); starting acceleration notifications")
                        accFmtRead = true
                    }
                    byteArrayOf(ACC_FMT_3D)
                }
                CHAR_OSD_WATCH_ID -> "WearOS-${Build.MODEL}".toByteArray()
                CHAR_OSD_WATCH_FW -> "bleprobe-0.1 sdk${Build.VERSION.SDK_INT}".toByteArray()
                CHAR_OSD_BATT_DATA -> byteArrayOf(batteryPc().toByte())
                else -> ByteArray(0)
            }
            val slice = if (offset < value.size) value.copyOfRange(offset, value.size) else ByteArray(0)
            gattServer?.sendResponse(dev, requestId, BluetoothGatt.GATT_SUCCESS, offset, slice)
        }

        override fun onCharacteristicWriteRequest(
            dev: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?
        ) {
            if (characteristic.uuid == CHAR_OSD_STATUS && value != null && value.isNotEmpty()) {
                val state = value[0].toInt()
                ui {
                    statusWrites++
                    // Log the first few and every change; the phone writes after each 5 s window
                    log("phone STATUS write #$statusWrites: alarmState=$state")
                }
            }
            if (responseNeeded) {
                gattServer?.sendResponse(dev, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
            }
        }

        override fun onDescriptorWriteRequest(
            dev: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?
        ) {
            val enabled = value != null && value.isNotEmpty() && (value[0].toInt() and 0x01) != 0
            ui {
                when (descriptor.characteristic.uuid) {
                    CHAR_OSD_ACC_DATA -> {
                        accNotifyEnabled = enabled
                        log("phone subscribed to ACC_DATA: $enabled")
                    }
                    CHAR_HR_MEASUREMENT -> {
                        hrNotifyEnabled = enabled
                        log("phone subscribed to HR: $enabled")
                    }
                    CHAR_OSD_BATT_DATA -> log("phone subscribed to battery: $enabled")
                }
            }
            if (responseNeeded) {
                gattServer?.sendResponse(dev, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
            }
        }

        override fun onDescriptorReadRequest(
            dev: BluetoothDevice, requestId: Int, offset: Int, descriptor: BluetoothGattDescriptor
        ) {
            gattServer?.sendResponse(
                dev, requestId, BluetoothGatt.GATT_SUCCESS, offset,
                BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
            )
        }

        override fun onNotificationSent(dev: BluetoothDevice, status: Int) {
            ui {
                notificationInFlight = false
                if (status != BluetoothGatt.GATT_SUCCESS) log("notification status=$status")
                pumpAccNotifications()
            }
        }
    }

    private fun resetConnection() {
        device = null
        mtu = 23
        accNotifyEnabled = false
        hrNotifyEnabled = false
        accFmtRead = false
        notificationInFlight = false
        accQueue.clear()
    }

    /**
     * Android stacks commonly stop a connectable legacy advertisement when a central
     * connects. Restart it after a disconnect, so a failed reconnect can only mean the
     * phone could not find this address (README step 4), not that nothing is advertising.
     */
    private fun restartAdvertising() {
        val adv = advertiser ?: return
        advertisingRestarts++
        try {
            adv.stopAdvertising(advertiseCallback)
        } catch (e: Exception) {
            log("stopAdvertising before restart: $e")
        }
        startAdvertising()
    }

    private fun framesPerNotification() = Ble2Packing.framesPerNotification(mtu)

    /**
     * Send whole x,y,z frames only, one notification in flight at a time, and nothing until
     * the phone has read ACC_FMT: SdDataSourceBLE2 subscribes before reading the format and
     * would otherwise parse early packets with its 8-bit default.
     */
    private fun pumpAccNotifications() {
        val dev = device ?: return
        if (!accNotifyEnabled || !accFmtRead || notificationInFlight) return
        val n = framesPerNotification()
        if (accQueue.size < n) return
        // Only dequeue once notify() has accepted the packet; otherwise retry the same
        // frames on the next sensor event or onNotificationSent().
        val bytes = Ble2Packing.pack(accQueue.take(n))
        notificationInFlight = notify(dev, accDataChar, bytes)
        if (notificationInFlight) {
            repeat(n) { accQueue.removeFirst() }
            framesSent += n
        }
    }

    private fun notifyHr(hr: Int) {
        val dev = device ?: return
        if (!hrNotifyEnabled || notificationInFlight) return
        // Flags 0x00: uint8 heart-rate value
        notificationInFlight = notify(dev, hrChar, byteArrayOf(0, hr.coerceIn(0, 255).toByte()))
    }

    private fun notify(dev: BluetoothDevice, ch: BluetoothGattCharacteristic, value: ByteArray): Boolean {
        val server = gattServer ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            server.notifyCharacteristicChanged(dev, ch, false, value) == android.bluetooth.BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            ch.value = value
            @Suppress("DEPRECATION")
            server.notifyCharacteristicChanged(dev, ch, false)
        }
    }

    // ------------------------------------------------------------------ misc

    private fun batteryPc(): Int {
        val i: Intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return 0
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        return if (level >= 0 && scale > 0) level * 100 / scale else 0
    }

    private inline fun <T> safe(block: () -> T): T? = try {
        block()
    } catch (e: SecurityException) {
        null
    }

    private fun ui(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else handler.post(block)
    }

    private fun log(msg: String) {
        Log.i(tag, msg)
        ui {
            textView.append("${timeFmt.format(Date())} $msg\n")
            scrollView.post { scrollView.fullScroll(ScrollView.FOCUS_DOWN) }
        }
    }

    companion object {
        private const val ACC_PERIOD_US = 1_000_000 / 25
        private const val RATE_WINDOW_S = 10.0
        private const val MAX_RATE_REPORTS = 6
        private const val MAX_QUEUED_FRAMES = 250 // 10 s at 25 Hz
        private const val ACC_FMT_3D: Byte = 3
        private const val ADVERTISE_TIMEOUT_MS = 10_000L

        // From Android_Pebble_SD SdDataSourceBLE2.java
        private fun uuid16(short: String) = UUID.fromString("0000$short-0000-1000-8000-00805f9b34fb")
        val SERV_OSD: UUID = uuid16("85e9")
        val CHAR_OSD_ACC_DATA: UUID = UUID.fromString("000085e9-0001-1000-8000-00805f9b34fb")
        val CHAR_OSD_BATT_DATA: UUID = UUID.fromString("000085e9-0002-1000-8000-00805f9b34fb")
        val CHAR_OSD_WATCH_ID: UUID = UUID.fromString("000085e9-0003-1000-8000-00805f9b34fb")
        val CHAR_OSD_WATCH_FW: UUID = UUID.fromString("000085e9-0004-1000-8000-00805f9b34fb")
        val CHAR_OSD_ACC_FMT: UUID = UUID.fromString("000085e9-0005-1000-8000-00805f9b34fb")
        val CHAR_OSD_STATUS: UUID = UUID.fromString("000085e9-0006-1000-8000-00805f9b34fb")
        val SERV_HEART_RATE: UUID = uuid16("180d")
        val CHAR_HR_MEASUREMENT: UUID = uuid16("2a37")
        val CCCD: UUID = uuid16("2902")
    }
}
