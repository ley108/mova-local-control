package com.mova.local

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import kotlin.concurrent.thread

/**
 * 把局域网控制服务放进前台 Service。
 *
 * 关键理由：Android 会杀后台，但前台服务在息屏、切 App 之后仍然活着。
 * 用户要的是「HA 挂了还有一条路」，这条路必须能在锁屏状态下应答，
 * 所以它不能只是 Activity 里的一个线程。
 */
class CloudService : Service() {

    companion object {
        const val ACTION_START = "com.mova.local.action.START"
        const val ACTION_STOP = "com.mova.local.action.STOP"
        private const val CHANNEL_ID = "mova_local_server"
        private const val NOTIF_ID = 41
        private const val TAG = "CloudService"

        @Volatile
        var running = false
            private set

        /** 最近一次启动失败的原因，界面用它给出准确提示 */
        @Volatile
        var lastError: String = ""
            private set

        fun start(ctx: Context) {
            val i = Intent(ctx, CloudService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i)
            else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            val i = Intent(ctx, CloudService::class.java).setAction(ACTION_STOP)
            ctx.startService(i)
        }
    }

    private var server: CloudServer? = null
    private var cloud: MovaCloud? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            shutdown()
            stopSelf()
            return START_NOT_STICKY
        }
        startServer()
        return START_STICKY
    }

    private fun startServer() {
        val prefs = getSharedPreferences("mova", Context.MODE_PRIVATE)
        val user = prefs.getString("cloud_user", "") ?: ""
        val pass = prefs.getString("cloud_pass", "") ?: ""
        val did = prefs.getString("cloud_did", "") ?: ""
        val port = prefs.getInt("srv_port", 8088)
        val token = prefs.getString("srv_token", "") ?: ""

        if (user.isBlank() || pass.isBlank() || did.isBlank()) {
            lastError = "还没填 MOVA 账号"
            stopSelf()
            return
        }

        startForegroundCompat(port)

        if (server == null) {
            val c = MovaCloud(user, pass, did)
            cloud = c
            val link = CloudLink(c, emptyList())
            val s = CloudServer(port, token, link) { line -> Log.i(TAG, line) }
            server = s
            // 先把 hostTag / 机型取到手，指令网关的域名前缀就靠它
            thread(isDaemon = true) {
                try {
                    c.deviceInfo()
                    lastError = ""
                    Log.i(TAG, "云端就绪 model=${c.model} gateway=${c.hostTag}")
                } catch (e: Exception) {
                    lastError = e.message ?: "云端登录失败"
                    Log.w(TAG, "云端登录失败：${e.message}")
                }
            }
            s.start()
        }
        running = true
    }

    private fun shutdown() {
        server?.stop()
        server = null
        cloud = null
        running = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_REMOVE)
        else @Suppress("DEPRECATION") stopForeground(true)
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- 通知

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val mgr = getSystemService(NotificationManager::class.java)
        if (mgr.getNotificationChannel(CHANNEL_ID) != null) return
        val ch = NotificationChannel(
            CHANNEL_ID, "本地控制服务", NotificationManager.IMPORTANCE_LOW
        )
        ch.description = "保持局域网控制接口在线"
        ch.setShowBadge(false)
        mgr.createNotificationChannel(ch)
    }

    private fun startForegroundCompat(port: Int) {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            Notification.Builder(this, CHANNEL_ID)
        else @Suppress("DEPRECATION") Notification.Builder(this)

        val n = builder
            .setContentTitle("MOVA 本地控制服务")
            .setContentText("端口 $port · 局域网内可直连控制")
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentIntent(open)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }
}
