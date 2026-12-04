package uk.org.openseizuredetector.service

import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Build
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log

/**
 * Produces the watch's local alerts:
 *  - WARNING: repeating vibration
 *  - ALARM: repeating vibration plus an audible beep (if the watch has a speaker;
 *    otherwise a harsher vibration pattern)
 *  - phone link lost / phone FAULT: a single short pulse ([pulse])
 *
 * Vibration uses USAGE_ALARM so it still fires when the watch is in
 * do-not-disturb / bedtime mode.
 */
class Alerter(private val context: Context) {

    private enum class Mode { OFF, WARNING, ALARM_SOUND, ALARM_VIBRATE }

    private val tag = "Alerter"
    private val vibrator: Vibrator =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(VibratorManager::class.java).defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }

    // Pre-API-33 equivalent of VibrationAttributes.USAGE_ALARM (bypasses DND the same way)
    private val alarmAudioAttrs: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ALARM)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()
    private val handler = Handler(Looper.getMainLooper())
    private val hasSpeaker =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_AUDIO_OUTPUT)

    // The beep is re-armed with postDelayed() on the main looper, which does not run
    // while the CPU is suspended, so without this the audible alarm could stop once
    // the screen times out. Not reference-counted: every acquire(timeout) restarts the
    // timeout, so the lock is held while beeping and lapses by itself if the beep loop
    // ever stops without stopBeep().
    private val beepWakeLock: PowerManager.WakeLock =
        (context.getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OSD:alarmBeep")
            .apply { setReferenceCounted(false) }

    // Held only around a single link-loss / fault pulse, with a timeout.
    private val pulseWakeLock: PowerManager.WakeLock =
        (context.getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OSD:linkPulse")
            .apply { setReferenceCounted(false) }

    private var toneGenerator: ToneGenerator? = null
    private var mode = Mode.OFF

    private val beepRunnable = object : Runnable {
        override fun run() {
            beepWakeLock.acquire(BEEP_WAKELOCK_TIMEOUT_MS)
            try {
                toneGenerator?.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, BEEP_DURATION_MS)
            } catch (e: Exception) {
                Log.e(tag, "Error playing beep tone", e)
            }
            handler.postDelayed(this, BEEP_INTERVAL_MS)
        }
    }

    fun startWarning() {
        if (mode == Mode.WARNING) return
        Log.i(tag, "startWarning()")
        stopBeep()
        vibrate(longArrayOf(0, 800, 400))
        mode = Mode.WARNING
    }

    fun startAlarm(vibrateOnly: Boolean) {
        val nextMode = if (hasSpeaker && !vibrateOnly) Mode.ALARM_SOUND else Mode.ALARM_VIBRATE
        if (mode == nextMode) return
        Log.i(tag, "startAlarm() - hasSpeaker=$hasSpeaker vibrateOnly=$vibrateOnly")
        stopBeep()
        if (nextMode == Mode.ALARM_SOUND) {
            vibrate(longArrayOf(0, 800, 400))
            startBeep()
        } else {
            // Reuse the existing no-speaker alarm pattern for vibration-only mode.
            vibrate(longArrayOf(0, 1200, 300))
        }
        mode = nextMode
    }

    /**
     * One short vibration pulse for link loss / phone fault. Same alarm-usage vibration
     * path as the alarms (gets through DND / bedtime), no sound. Skipped while a warning or
     * alarm is vibrating, since that already has the wearer's attention and vibrate()
     * would cancel its repeating pattern.
     *
     * May be called from an AlarmManager wake-up with the screen off: the short timed
     * wakelock keeps the CPU up for the pulse itself, and then lapses by itself.
     */
    fun pulse(durationMs: Long) {
        if (mode != Mode.OFF) {
            Log.i(tag, "pulse() skipped - mode=$mode")
            return
        }
        Log.i(tag, "pulse(${durationMs}ms)")
        pulseWakeLock.acquire(durationMs + PULSE_WAKELOCK_MARGIN_MS)
        vibrate(longArrayOf(0, durationMs), repeat = -1)
    }

    fun stopAll() {
        if (mode == Mode.OFF) return
        Log.i(tag, "stopAll()")
        vibrator.cancel()
        stopBeep()
        mode = Mode.OFF
    }

    fun release() {
        stopAll()
    }

    /** [repeat] is the waveform repeat index: 0 repeats the whole pattern, -1 plays it once. */
    private fun vibrate(pattern: LongArray, repeat: Int = 0) {
        vibrator.cancel()
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ->
                vibrator.vibrate(
                    VibrationEffect.createWaveform(pattern, repeat),
                    VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM)
                )

            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O ->
                @Suppress("DEPRECATION")
                vibrator.vibrate(VibrationEffect.createWaveform(pattern, repeat), alarmAudioAttrs)

            else ->
                @Suppress("DEPRECATION")
                vibrator.vibrate(pattern, repeat, alarmAudioAttrs)
        }
    }

    private fun startBeep() {
        if (toneGenerator == null) {
            try {
                toneGenerator = ToneGenerator(AudioManager.STREAM_ALARM, 100)
            } catch (e: Exception) {
                Log.e(tag, "Cannot create ToneGenerator - beep unavailable", e)
                return
            }
        }
        beepWakeLock.acquire(BEEP_WAKELOCK_TIMEOUT_MS)
        handler.post(beepRunnable)
    }

    private fun stopBeep() {
        handler.removeCallbacks(beepRunnable)
        if (beepWakeLock.isHeld) beepWakeLock.release()
        toneGenerator?.let {
            try {
                it.stopTone()
                it.release()
            } catch (e: Exception) {
                Log.e(tag, "Error releasing ToneGenerator", e)
            }
        }
        toneGenerator = null
    }

    companion object {
        private const val BEEP_DURATION_MS = 800
        private const val BEEP_INTERVAL_MS = 1500L

        // Comfortably longer than one beep interval, so the lock never lapses between beeps
        private const val BEEP_WAKELOCK_TIMEOUT_MS = BEEP_INTERVAL_MS + 1000L

        private const val PULSE_WAKELOCK_MARGIN_MS = 500L
    }
}
