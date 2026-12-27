package uk.org.openseizuredetector.presentation

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.util.Log
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import uk.org.openseizuredetector.service.SensorDataService

class MainActivity : ComponentActivity() {

    private val tag = "MainActivity"

    private var boundService by mutableStateOf<SensorDataService?>(null)
    private var isBound = false

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            Log.d(tag, "Service connected")
            boundService = (service as SensorDataService.LocalBinder).getService()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.d(tag, "Service disconnected")
            boundService = null
        }
    }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { permissions ->
            if (permissions.all { it.value }) {
                startAndBindService()
            } else {
                Log.w(tag, "Required permissions not granted: $permissions")
                // Start anyway - accelerometer streaming needs no runtime permission,
                // only heart rate / notifications are degraded.
                startAndBindService()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        setTheme(android.R.style.Theme_DeviceDefault)

        // Allow the alarm notification's full-screen intent to bring this activity
        // up over the watch face / lock screen with the display on
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                        WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }

        val permissions = requiredPermissions()
        if (permissions.all {
                ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
            }) {
            startAndBindService()
        } else {
            permissionLauncher.launch(permissions)
        }

        setContent {
            OsdApp(service = boundService)
        }
    }

    override fun onStart() {
        super.onStart()
        // No BIND_AUTO_CREATE: the service is only created by startAndBindService(),
        // after the permission request has been answered, so monitoring does not start
        // while the permission dialog is still open. The binding connects as soon as
        // the service is started. This is defence in depth only: what prevents the
        // API 34+ startForeground(type health) SecurityException is the
        // HIGH_SAMPLING_RATE_SENSORS declaration in AndroidManifest.xml, which also
        // covers the boot, sticky-restart and notification-action start paths.
        bindService(
            Intent(this, SensorDataService::class.java),
            serviceConnection,
            0
        )
        isBound = true
    }

    override fun onStop() {
        super.onStop()
        if (isBound) {
            unbindService(serviceConnection)
            isBound = false
            boundService = null
        }
    }

    private fun startAndBindService() {
        Log.d(tag, "Starting SensorDataService")
        ContextCompat.startForegroundService(this, Intent(this, SensorDataService::class.java))
    }

    /**
     * Only request permissions that exist on this API level: checkSelfPermission()
     * reports unknown permissions as denied, which would re-prompt on every launch.
     */
    private fun requiredPermissions(): Array<String> = buildList {
        // API 36 replaces BODY_SENSORS with the granular health permission
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            add("android.permission.health.READ_HEART_RATE")
        } else {
            add(Manifest.permission.BODY_SENSORS)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
    }.toTypedArray()
}
