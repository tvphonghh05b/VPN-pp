package com.vnjp.bypassvpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import hev.htproxy.TProxyService
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.Libv2ray
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

class BypassVpnService : VpnService() {

    companion object {
        const val ACTION_START = "com.vnjp.bypassvpn.START"
        const val ACTION_STOP = "com.vnjp.bypassvpn.STOP"
        const val EXTRA_CONFIG = "extra_config"
        const val EXTRA_LABEL = "extra_label"

        private const val CHANNEL_ID = "vnjp_vpn_channel"
        private const val NOTIF_ID = 1001

        @Volatile
        var isRunning: Boolean = false

        @Volatile
        var currentLabel: String = ""

        @Volatile
        var stateListener: ((Boolean, String) -> Unit)? = null

        @Volatile
        var statsListener: ((Long, Long, Long, Long) -> Unit)? = null
    }

    private val worker = Executors.newSingleThreadExecutor()
    private val statsScheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    private var statsTask: ScheduledFuture<*>? = null

    private var vpnInterface: ParcelFileDescriptor? = null
    private var coreController: CoreController? = null

    private var lastTxBytes = 0L
    private var lastRxBytes = 0L

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                worker.execute { stopTunnel() }
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val configJson = intent.getStringExtra(EXTRA_CONFIG) ?: return START_NOT_STICKY
                val label = intent.getStringExtra(EXTRA_LABEL) ?: "VN-JP VPN"
                startForegroundCompat("Đang kết nối: $label")
                worker.execute { startTunnel(configJson, label) }
                return START_STICKY
            }
        }
        return START_NOT_STICKY
    }

    private fun startTunnel(configJson: String, label: String) {
        stopTunnelInternal()
        try {
            Libv2ray.initCoreEnv(filesDir.absolutePath, "")
            val callback = object : CoreCallbackHandler {
                override fun startup(): Long = 0L
                override fun shutdown(): Long = 0L
                override fun onEmitStatus(l: Long, s: String?): Long = 0L
            }
            val controller = Libv2ray.newCoreController(callback)
            controller.startLoop(configJson, 0)
            coreController = controller

            val builder = Builder()
                .setSession("VN-JP Bypass VPN")
                .setMtu(8500)
                .addAddress("10.10.10.2", 30)
                .addRoute("0.0.0.0", 0)
                .addAddress("fc00::2", 128)
                .addRoute("::", 0)
                .addDnsServer("198.18.0.2")
                .addDisallowedApplication(packageName)

            val pfd = builder.establish() ?: throw IllegalStateException("Hệ thống không cấp giao diện TUN.")
            vpnInterface = pfd

            // Tinh chỉnh timeout UDP (60s) và max-session-count để tránh cạn File Descriptor khi chạy lâu
            val tunConfig = File(filesDir, "hev_tunnel.yml")
            tunConfig.writeText(
                """
                tunnel:
                  mtu: 8500
                  ipv4: 10.10.10.2
                  ipv6: 'fc00::2'
                socks5:
                  port: ${NodeEngine.SOCKS_PORT}
                  address: 127.0.0.1
                  udp: 'udp'
                mapdns:
                  address: 198.18.0.2
                  port: 53
                  network: 240.0.0.0
                  netmask: 240.0.0.0
                  cache-size: 10000
                misc:
                  task-stack-size: 81920
                  max-session-count: 1000
                  connect-timeout: 5000
                  tcp-read-write-timeout: 300000
                  udp-new-timeout: 10000
                  udp-read-write-timeout: 60000
                  log-level: warn
                """.trimIndent()
            )

            val started = TProxyService.TProxyStartService(tunConfig.absolutePath, pfd.fd)
            if (!started) {
                throw IllegalStateException("Không khởi chạy được hev-socks5-tunnel.")
            }

            isRunning = true
            currentLabel = label
            lastTxBytes = 0L
            lastRxBytes = 0L
            startStatsLoop()
            updateNotification("Đang hoạt động: $label")
            stateListener?.invoke(true, "ĐÃ KẾT NỐI VPN -> $label")
        } catch (e: Exception) {
            stopTunnelInternal()
            isRunning = false
            currentLabel = ""
            stateListener?.invoke(false, "Lỗi khởi chạy VPN: ${e.message}")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun startStatsLoop() {
        statsTask?.cancel(true)
        statsTask = statsScheduler.scheduleAtFixedRate({
            if (!isRunning) return@scheduleAtFixedRate
            runCatching {
                val stats = TProxyService.TProxyGetStats()
                if (stats != null && stats.size >= 4) {
                    val txBytes = stats[1]
                    val rxBytes = stats[3]
                    val txRate = ((txBytes - lastTxBytes).coerceAtLeast(0L)) / 2L
                    val rxRate = ((rxBytes - lastRxBytes).coerceAtLeast(0L)) / 2L
                    lastTxBytes = txBytes
                    lastRxBytes = rxBytes
                    statsListener?.invoke(txRate, rxRate, txBytes, rxBytes)
                }
            }
        }, 2, 2, TimeUnit.SECONDS)
    }

    private fun stopTunnelInternal() {
        statsTask?.cancel(true)
        statsTask = null
        runCatching {
            if (TProxyService.TProxyIsRunning()) {
                TProxyService.TProxyStopService()
            }
        }
        runCatching { coreController?.stopLoop() }
        coreController = null
        runCatching { vpnInterface?.close() }
        vpnInterface = null
    }

    private fun stopTunnel() {
        stopTunnelInternal()
        isRunning = false
        currentLabel = ""
        statsListener?.invoke(0L, 0L, 0L, 0L)
        stateListener?.invoke(false, "Đã ngắt kết nối VPN.")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onRevoke() {
        worker.execute { stopTunnel() }
        super.onRevoke()
    }

    override fun onDestroy() {
        stopTunnelInternal()
        isRunning = false
        statsScheduler.shutdownNow()
        worker.shutdownNow()
        super.onDestroy()
    }

    private fun ensureChannel() {
        val mgr = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "VN-JP Bypass VPN",
            NotificationManager.IMPORTANCE_LOW
        )
        mgr.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        ensureChannel()
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, BypassVpnService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("VN-JP Bypass VPN")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Ngắt VPN", stopIntent)
            .setOngoing(true)
            .build()
    }

    private fun startForegroundCompat(text: String) {
        val notif = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun updateNotification(text: String) {
        val mgr = getSystemService(NotificationManager::class.java)
        mgr.notify(NOTIF_ID, buildNotification(text))
    }
}
