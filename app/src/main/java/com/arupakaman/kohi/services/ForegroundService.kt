package com.arupakaman.kohi.services

import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.arupakaman.kohi.R
import com.arupakaman.kohi.broadcastReceivers.launchAsync
import com.arupakaman.kohi.kohiApp
import com.arupakaman.kohi.utils.inAppLanguage
import com.arupakaman.kohi.utils.toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Keeps the display on for as long as it runs. Use [KohiController] to start and stop it.
 *
 * With both "Stop on lock" and "Restore on unlock" on, locking the device only pauses it: the user's
 * timeout is put back, but the service stays, because only a running app is told about the unlock.
 */
class ForegroundService : Service() {

    companion object {
        /** Continue after the process was killed, which may have been while paused. */
        const val ACTION_RESUME = "resume_action"
        private const val ACTION_STOP = "stop_action"
        private const val NOTIFICATION_ID = 101
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val phoneStateReceiver = PhoneStateReceiver()
    private var wakeLock: PowerManager.WakeLock? = null

    // Handles a quick lock and unlock one after the other.
    private val pauseMutex = Mutex()
    private var isPaused = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startInForeground()
        kohiApp.controller.onServiceCreated()

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_BATTERY_LOW)
        }
        // Exported because the unlock is announced by SystemUI, which counts as another app. Only the
        // system may send these actions, so other apps cannot fake them.
        ContextCompat.registerReceiver(this, phoneStateReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            kohiApp.controller.turnOff()
            return START_NOT_STICKY
        }
        // The system passes no intent when it restarts the service.
        val mayStayPaused = intent == null || intent.action == ACTION_RESUME
        serviceScope.launch {
            pauseMutex.withLock {
                if (mayStayPaused && kohiApp.store.state.first().wasOnAtLock && isLocked()) pause() else keepDisplayOn()
            }
        }
        return START_STICKY
    }

    private suspend fun keepDisplayOn() {
        if (isPaused) {
            isPaused = false
            kohiApp.controller.setIsOn(true)
            updateNotification()
        }
        if (!kohiApp.controller.disableTimeout()) acquireWakeLock()
    }

    private suspend fun pause() {
        isPaused = true
        releaseWakeLock()
        updateNotification()
        kohiApp.controller.pause()
    }

    private fun isLocked(): Boolean =
        !(getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive ||
            (getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked

    override fun onDestroy() {
        serviceScope.cancel()
        unregisterReceiver(phoneStateReceiver)
        releaseWakeLock()
        kohiApp.controller.onServiceDestroyed()
        super.onDestroy()
    }

    /** Fallback for when Kohi may not change the screen timeout. */
    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLock() {
        if (wakeLock != null) return
        @Suppress("DEPRECATION")
        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK, "Kohi::ForegroundService")
            .apply { acquire() }
    }

    private fun releaseWakeLock() {
        wakeLock?.release()
        wakeLock = null
    }

    private fun startInForeground() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                getString(R.string.notification_channel_name),
                getString(R.string.app_name),
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                setShowBadge(true)
                enableVibration(false)
                enableLights(false)
                setSound(null, null)
            }
            notificationManager.createNotificationChannel(channel)
        }

        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else 0
        ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), serviceType)
    }

    private fun updateNotification() = notificationManager.notify(NOTIFICATION_ID, buildNotification())

    private val notificationManager get() = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private fun buildNotification(): Notification {
        val strings = inAppLanguage()
        val title = strings.getString(if (isPaused) R.string.title_restore_on_unlock else R.string.msg_keeping_display_on)
        val builder = NotificationCompat.Builder(this, getString(R.string.notification_channel_name))
            .setContentTitle(title)
            .setTicker(title)
            .setSmallIcon(R.drawable.ic_kohi_outline)
            .setOngoing(true)
            .setShowWhen(true)
            .setWhen(System.currentTimeMillis())
            .setColor(ContextCompat.getColor(this, R.color.colorCoffee))
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
        val lockScreenVersion = builder.build()

        val stopIntent = Intent(this, ForegroundService::class.java).setAction(ACTION_STOP)
        val pendingStopIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(this, 0, stopIntent, PendingIntent.FLAG_IMMUTABLE)
        } else {
            PendingIntent.getService(this, 0, stopIntent, PendingIntent.FLAG_IMMUTABLE)
        }
        return builder
            .setContentText(strings.getString(R.string.msg_tap_to_turn_off))
            .setContentIntent(pendingStopIntent)
            .setPublicVersion(lockScreenVersion)
            .build()
    }

    private inner class PhoneStateReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // In the service's scope, so nothing changes the timeout once the service is gone.
            launchAsync(context) { serviceScope.launch { onPhoneStateChanged(intent.action) }.join() }
        }
    }

    private suspend fun onPhoneStateChanged(action: String?) = pauseMutex.withLock {
        val settings = kohiApp.store.settings.first()
        when (action) {
            Intent.ACTION_SCREEN_OFF -> when {
                isPaused || !settings.stopOnLock -> Unit
                settings.restoreOnUnlock -> pause()
                else -> kohiApp.controller.turnOff()
            }
            Intent.ACTION_USER_PRESENT -> restoreAfterUnlock()
            // The display can come back on before the lock sets in, and then there is no unlock.
            Intent.ACTION_SCREEN_ON -> if (!isLocked()) restoreAfterUnlock()
            Intent.ACTION_BATTERY_LOW -> if (settings.stopOnLowBattery) kohiApp.controller.turnOff()
        }
    }

    private suspend fun restoreAfterUnlock() {
        if (!isPaused) return
        keepDisplayOn()
        toast(inAppLanguage().getString(R.string.msg_kohi_started))
    }

}
