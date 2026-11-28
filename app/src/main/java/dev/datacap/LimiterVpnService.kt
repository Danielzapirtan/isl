package dev.datacap

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import hev.htproxy.TProxyService
import java.io.File
import java.io.IOException
import kotlin.concurrent.thread

class LimiterVpnService : VpnService() {
    @Volatile
    private var tunnel: ParcelFileDescriptor? = null
    private var socksServer: LocalSocksServer? = null
    private var downloadRateLimiter: DownloadRateLimiter? = null
    private var uploadRateLimiter: DownloadRateLimiter? = null
    private var monitorThread: Thread? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopTunnel()
            ACTION_UPDATE_LIMIT -> {
                val downloadLimit = intent.getLongExtra(EXTRA_DOWNLOAD_LIMIT_BPS, 0L)
                val uploadLimit = intent.getLongExtra(EXTRA_UPLOAD_LIMIT_BPS, 0L)
                if (downloadLimit > 0L && uploadLimit > 0L) {
                    val downloadLimiter = downloadRateLimiter
                    val uploadLimiter = uploadRateLimiter
                    if (downloadLimiter == null || uploadLimiter == null) {
                        startTunnel(downloadLimit, uploadLimit)
                    } else {
                        downloadLimiter.setLimitBps(downloadLimit)
                        uploadLimiter.setLimitBps(uploadLimit)
                        updateNotification(downloadLimit, uploadLimit)
                    }
                } else {
                    stopWithError("Download and upload limits must be greater than zero.")
                }
            }
            ACTION_START -> {
                val downloadLimit = intent.getLongExtra(EXTRA_DOWNLOAD_LIMIT_BPS, 0L)
                val uploadLimit = intent.getLongExtra(EXTRA_UPLOAD_LIMIT_BPS, 0L)
                if (downloadLimit > 0L && uploadLimit > 0L) {
                    startTunnel(downloadLimit, uploadLimit)
                } else {
                    stopWithError("Invalid download or upload limit.")
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onRevoke() {
        stopTunnel()
        super.onRevoke()
    }

    override fun onDestroy() {
        stopTunnel()
        super.onDestroy()
    }

    private fun startTunnel(downloadLimitBps: Long, uploadLimitBps: Long) {
        if (tunnel != null) {
            downloadRateLimiter?.setLimitBps(downloadLimitBps)
            uploadRateLimiter?.setLimitBps(uploadLimitBps)
            updateNotification(downloadLimitBps, uploadLimitBps)
            return
        }
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification(downloadLimitBps, uploadLimitBps))

        try {
            val downloadLimiter = DownloadRateLimiter(downloadLimitBps)
            val uploadLimiter = DownloadRateLimiter(uploadLimitBps)
            val proxy = LocalSocksServer(downloadLimiter, uploadLimiter)
            downloadRateLimiter = downloadLimiter
            uploadRateLimiter = uploadLimiter
            socksServer = proxy
            proxy.start()

            val config = """
                tunnel:
                  name: datacap
                  mtu: 1500
                  ipv4: 198.18.0.1
                  ipv6: 'fc00::1'
                  icmp: 'off'
                socks5:
                  address: 127.0.0.1
                  port: 10808
                  udp: 'udp'
                mapdns:
                  address: 198.18.0.2
                  port: 53
                  network: 198.18.0.0
                  netmask: 255.254.0.0
                  cache-size: 10000
                misc:
                  log-level: error
            """.trimIndent()
            val configFile = File(cacheDir, "hev-tunnel.yml").apply { writeText(config) }

            val builder = Builder()
                .setSession("DataCap")
                .setBlocking(false)
                .setMtu(1500)
                .addAddress("198.18.0.1", 15)
                .addAddress("fc00::1", 126)
                .addRoute("0.0.0.0", 0)
                .addRoute("::", 0)
                .addDnsServer("198.18.0.2")

            try {
                // This package's sockets must bypass the VPN; the native tunnel and
                // local SOCKS proxy both run under this UID.
                builder.addDisallowedApplication(packageName)
            } catch (error: android.content.pm.PackageManager.NameNotFoundException) {
                throw IOException("Could not exclude the app's own upstream sockets", error)
            }

            val descriptor = builder.establish() ?: throw IOException("Android did not establish the VPN")
            tunnel = descriptor
            if (!TProxyService.TProxyStartService(configFile.absolutePath, descriptor.fd)) {
                throw IOException("The userspace tunnel failed to start")
            }

            setRunning(this, true)
            updateNotification(downloadLimitBps, uploadLimitBps)
            monitorTunnel()
        } catch (error: Exception) {
            Log.e(TAG, "Failed to start VPN", error)
            stopWithError(error.message ?: "Could not start the VPN.")
        }
    }

    private fun monitorTunnel() {
        monitorThread?.interrupt()
        monitorThread = thread(name = "datacap-tunnel-monitor") {
            while (!Thread.currentThread().isInterrupted && tunnel != null) {
                try {
                    Thread.sleep(MONITOR_INTERVAL_MILLIS)
                } catch (_: InterruptedException) {
                    return@thread
                }
                if (!TProxyService.TProxyIsRunning()) {
                    Log.e(TAG, "The userspace tunnel stopped unexpectedly")
                    stopWithError("The VPN tunnel stopped unexpectedly.")
                    return@thread
                }
            }
        }
    }

    private fun stopWithError(message: String) {
        stopTunnel()
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(0L, 0L, message))
        stopSelf()
    }

    private fun stopTunnel() {
        monitorThread?.interrupt()
        monitorThread = null

        if (TProxyService.TProxyIsRunning()) {
            TProxyService.TProxyStopService()
        }
        socksServer?.close()
        socksServer = null
        try {
            tunnel?.close()
        } catch (error: IOException) {
            Log.w(TAG, "Failed to close VPN descriptor", error)
        }
        tunnel = null
        downloadRateLimiter = null
        uploadRateLimiter = null
        setRunning(this, false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun updateNotification(downloadLimitBps: Long, uploadLimitBps: Long) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(downloadLimitBps, uploadLimitBps))
    }

    private fun buildNotification(
        downloadLimitBps: Long,
        uploadLimitBps: Long,
        message: String? = null,
    ): Notification {
        val stopIntent = PendingIntent.getService(
            this,
            0,
            Intent(this, LimiterVpnService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("DataCap")
            .setContentText(
                message ?: "Download: ${downloadLimitBps} bps, upload: ${uploadLimitBps} bps",
            )
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(message == null)
            .addAction(
                Notification.Action.Builder(null, "Stop", stopIntent).build(),
            )
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "DataCap VPN",
                NotificationManager.IMPORTANCE_LOW,
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    companion object {
        const val ACTION_START = "dev.datacap.START"
        const val ACTION_STOP = "dev.datacap.STOP"
        const val ACTION_UPDATE_LIMIT = "dev.datacap.UPDATE_LIMIT"
        const val EXTRA_DOWNLOAD_LIMIT_BPS = "download_limit_bps"
        const val EXTRA_UPLOAD_LIMIT_BPS = "upload_limit_bps"

        private const val TAG = "DataCap"
        private const val CHANNEL_ID = "datacap_vpn"
        private const val NOTIFICATION_ID = 1
        private const val MONITOR_INTERVAL_MILLIS = 1_000L
        private const val PREFS = "datacap_service"
        private const val PREF_RUNNING = "running"

        fun isRunning(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(PREF_RUNNING, false)

        private fun setRunning(context: Context, running: Boolean) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(PREF_RUNNING, running)
                .apply()
        }
    }
}
