package com.ezhou.adbconnect.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import com.ezhou.adbconnect.MetricEvent
import com.ezhou.adbconnect.Metrics
import com.ezhou.adbconnect.clearStagedUpdateIfInstalled
import com.ezhou.adbconnect.commitStagedUpdate
import com.ezhou.adbconnect.installStatusIntent
import com.ezhou.adbconnect.service.AdbControlService
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

private const val TAG = "MainActivity"
private const val SESSION_RESULT_ACTION = "com.ezhou.adbconnect.SESSION_RESULT"

class MainActivity : ComponentActivity() {

    // The in-app fallback for a pushed-update notification that was dismissed or blocked. Being
    // foreground, this activity may launch the system confirm screen directly, which the background
    // InstallResultReceiver cannot.
    private val sessionResult = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION ->
                    IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
                        ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        ?.let { startActivity(it) }
                PackageInstaller.STATUS_SUCCESS -> Unit
                else -> Metrics.record(applicationContext, MetricEvent.INSTALL_FAILED)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        // The recents thumbnail can be captured before the token is masked again on the way out.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            setRecentsScreenshotEnabled(false)
        }

        // The whole point of this app is that the service is already running before wireless
        // debugging drops -- start it here so a plain launch from the launcher is enough, without
        // relying on the user to separately know the service needs kicking off.
        ContextCompat.startForegroundService(this, Intent(this, AdbControlService::class.java))

        ContextCompat.registerReceiver(
            this,
            sessionResult,
            IntentFilter(SESSION_RESULT_ACTION),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )

        lifecycleScope.launch(Dispatchers.IO) { clearStagedUpdateIfInstalled(applicationContext) }

        if (savedInstanceState == null) {
            Metrics.record(applicationContext, MetricEvent.APP_OPEN)
        }

        setContent {
            AdbConnectTheme {
                Surface(color = MaterialTheme.colorScheme.background) {
                    AdbConnectScreen(onInstallUpdate = ::installStagedUpdate)
                }
            }
        }
    }

    override fun onDestroy() {
        unregisterReceiver(sessionResult)
        super.onDestroy()
    }

    private fun installStagedUpdate() {
        val status = installStatusIntent(this, Intent(SESSION_RESULT_ACTION).setPackage(packageName))
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                commitStagedUpdate(applicationContext, status.intentSender)
            } catch (e: IOException) {
                Log.w(TAG, "could not hand the staged update to the installer", e)
                Metrics.record(applicationContext, MetricEvent.INSTALL_FAILED)
            }
        }
    }
}
