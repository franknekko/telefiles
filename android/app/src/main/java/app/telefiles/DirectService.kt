package app.telefiles

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Keeps the direct connection to your other devices alive while Telefiles is in the background (a quiet, lasting notification):
 * without it Android freezes the app after a short while and nothing can come in directly. While the phone is in a WLAN it also keeps
 * the WLAN and the processor awake, so the connection holds with the screen off.
 */
class DirectService : Service() {
    companion object {
        private const val CH = "direct"
        private const val ID = 7120
        private val prefs get() = Repo.app.getSharedPreferences("telefiles", Context.MODE_PRIVATE)
        /** The setting: stay connected in the background (on by default). */
        val keepOn get() = prefs.getBoolean("direct_bg", true)
        fun setKeep(ctx: Context, on: Boolean) { prefs.edit().putBoolean("direct_bg", on).apply(); update(ctx) }
        /** Started or stopped to match the settings. */
        fun update(ctx: Context) {
            val want = Direct.enabled && keepOn
            val i = Intent(ctx, DirectService::class.java)
            if (want) runCatching { androidx.core.content.ContextCompat.startForegroundService(ctx, i) }.onFailure { Repo.dlLog("Direkt: Hintergrund-Dienst nicht gestartet (${it.message})") }
            else runCatching { ctx.stopService(i) }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null
    private var wake: android.os.PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel(CH, tr("Direkt-Verbindung"), NotificationManager.IMPORTANCE_MIN).apply {
            description = tr("Hält die Verbindung zu deinen anderen Geräten, damit Dateien auch im Hintergrund direkt ankommen.")
            setShowBadge(false)
        })
        val n = note()
        if (Build.VERSION.SDK_INT >= 34) startForeground(ID, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE) else startForeground(ID, n)
        Direct.start()
        // the notification says whether a device is connected; the locks are only held while in a WLAN (no use elsewhere)
        scope.launch {
            var last = ""
            while (true) {
                val text = text()
                if (text != last) { last = text; runCatching { nm.notify(ID, note()) } }
                locks(Repo.onWifi())
                delay(3000)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!(Direct.enabled && keepOn)) { stopSelf(); return START_NOT_STICKY }
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        locks(false)
        super.onDestroy()
    }

    private fun text(): String = if (Direct.peers > 0) tr("Verbunden mit {0}", Direct.peerNames().ifEmpty { tr("{0} Gerät(en)", Direct.peers) }) else tr("Sucht deine Geräte im WLAN …")

    private fun note() = NotificationCompat.Builder(this, CH)
        .setContentTitle(tr("Direkt-Verbindung"))
        .setContentText(text())
        .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
        .setOngoing(true).setSilent(true).setShowWhen(false)
        .setPriority(NotificationCompat.PRIORITY_MIN)
        .setContentIntent(PendingIntent.getActivity(this, 0, packageManager.getLaunchIntentForPackage(packageName), PendingIntent.FLAG_IMMUTABLE))
        .build()

    @Suppress("DEPRECATION")
    private fun locks(on: Boolean) {
        if (on) {
            if (wifiLock == null) wifiLock = (applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager)
                .createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "telefiles:direct").apply { setReferenceCounted(false); acquire() }
            if (wake == null) wake = (getSystemService(Context.POWER_SERVICE) as android.os.PowerManager)
                .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "telefiles:direct").apply { setReferenceCounted(false); acquire() }
        } else {
            wifiLock?.let { runCatching { it.release() } }; wifiLock = null
            wake?.let { runCatching { it.release() } }; wake = null
        }
    }
}
