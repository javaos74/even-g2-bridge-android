package com.charles.g2bridge.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.lifecycle.LifecycleService

/**
 * 브릿지 포그라운드 서비스. 로컬 서버 하나를 띄우고, 켜진 모듈을 시작/정지한다.
 *
 * 포그라운드 서비스 타입은 기본 타입(Android 14+ specialUse)에 실행 중인 모듈의 타입(예: camera)을 더해서
 * 모듈이 켜지고 꺼질 때마다 startForeground()를 다시 호출해 바꾼다.
 * camera 같은 while-in-use 타입은 앱 화면이 보일 때만 더할 수 있으므로, 실패하면 그 모듈만 오류로 두고
 * 나머지 모듈과 서버는 계속 동작한다.
 */
class BridgeService : LifecycleService() {

    private var server: BridgeServer? = null
    // 서버 스레드가 isModuleRunning()으로 읽으므로 동시성 안전한 맵
    private val running = java.util.concurrent.ConcurrentHashMap<String, BridgeModule>()
    private lateinit var ctx: BridgeContext
    private var foreground = false
    private var currentType = -1

    override fun onCreate() {
        super.onCreate()
        ctx = BridgeContext(applicationContext, this, Bridge.events)
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        // startForegroundService() 뒤에는 어떤 경우든 몇 초 안에 startForeground()를 불러야 한다
        if (!ensureForeground()) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (server == null && !startServer()) {
            stopSelf()
            return START_NOT_STICKY
        }
        val id = intent?.getStringExtra(EXTRA_MODULE)
        when (intent?.action) {
            ACTION_MODULE_ON -> id?.let { startModule(it) }
            ACTION_MODULE_OFF -> id?.let { stopModule(it) }
            // 처음 시작 또는 시스템 재시작(START_STICKY, intent == null): 켜 둔 모듈을 모두 시작
            else -> Bridge.modules.filter { Prefs.isEnabled(this, it.id) }.forEach { startModule(it.id) }
        }
        updateNotification()
        return START_STICKY
    }

    private fun startServer(): Boolean = try {
        server = BridgeServer(applicationContext, Bridge.PORT).also {
            it.start(BridgeServer.SOCKET_TIMEOUT_MS, false)
        }
        Log.i(TAG, "server on 127.0.0.1:${Bridge.PORT}")
        serverError = ""
        true
    } catch (e: Exception) {
        serverError = "서버 시작 실패 (포트 ${Bridge.PORT}): ${e.message}. 이전 브릿지 앱이 실행 중이면 정지하세요"
        Log.e(TAG, serverError, e)
        false
    }

    private fun startModule(id: String) {
        val m = Bridge.module(id) ?: return
        if (running.containsKey(id)) return
        Bridge.clearStartError(id)
        if (Bridge.missingPermissions(this, m).isNotEmpty()) return // 상태는 Bridge.status()가 "권한 필요"로 보여 준다
        if (m.foregroundServiceType != 0 && !applyForegroundType(baseType() or runningTypes() or m.foregroundServiceType)) {
            Bridge.setStartError(id, "브릿지 앱 화면에서 켜야 합니다 (Android 포그라운드 정책)")
            return
        }
        running[id] = m
        try {
            m.start(ctx)
            Log.i(TAG, "module $id started")
        } catch (e: Exception) {
            Log.e(TAG, "module $id start failed", e)
            running.remove(id)
            Bridge.setStartError(id, "시작 실패: ${e.message}")
            applyForegroundType(baseType() or runningTypes())
        }
    }

    private fun stopModule(id: String) {
        val m = running.remove(id) ?: return
        try { m.stop() } catch (e: Exception) { Log.w(TAG, "module $id stop failed", e) }
        Log.i(TAG, "module $id stopped")
        applyForegroundType(baseType() or runningTypes())
    }

    private fun ensureForeground(): Boolean {
        if (foreground) return true
        if (applyForegroundType(baseType())) return true
        serverError = "포그라운드 서비스를 시작할 수 없습니다. 브릿지 앱 화면에서 시작하세요"
        return false
    }

    private fun applyForegroundType(type: Int): Boolean {
        if (foreground && type == currentType) return true
        return try {
            startForeground(NOTIFICATION_ID, buildNotification(), type)
            foreground = true
            currentType = type
            true
        } catch (e: Exception) {
            Log.w(TAG, "startForeground(type=$type) failed: ${e.message}")
            false
        }
    }

    private fun runningTypes(): Int = running.values.fold(0) { acc, m -> acc or m.foregroundServiceType }

    private fun baseType(): Int =
        if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0

    private fun updateNotification() {
        if (!foreground) return
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification())
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        running.keys.toList().forEach { id ->
            val m = running.remove(id)
            try { m?.stop() } catch (e: Exception) { Log.w(TAG, "module $id stop failed", e) }
        }
        server?.stop()
        server = null
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "G2 브릿지", NotificationManager.IMPORTANCE_LOW))
        val launch = packageManager.getLaunchIntentForPackage(packageName)
        val open = PendingIntent.getActivity(this, 0, launch ?: Intent(), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(
            this, 1, Intent(this, BridgeService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        val names = running.values.joinToString(", ") { it.title }.ifEmpty { "켜진 기능 없음" }
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("G2 브릿지 실행 중")
            .setContentText("127.0.0.1:${Bridge.PORT} · $names")
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "정지", stop).build())
            .build()
    }

    companion object {
        private const val TAG = "BridgeService"
        private const val CHANNEL_ID = "bridge"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_STOP = "com.charles.g2bridge.STOP"
        private const val ACTION_MODULE_ON = "com.charles.g2bridge.MODULE_ON"
        private const val ACTION_MODULE_OFF = "com.charles.g2bridge.MODULE_OFF"
        private const val EXTRA_MODULE = "module"

        @Volatile private var instance: BridgeService? = null

        /** 서버나 포그라운드 시작에 실패한 이유 (화면 표시용) */
        @Volatile var serverError: String = ""
            private set

        val isRunning: Boolean get() = instance?.server != null

        fun isModuleRunning(id: String): Boolean = instance?.running?.containsKey(id) == true

        val wsClients: Int get() = instance?.server?.clientCount ?: 0

        /** 서비스 시작 + 켜 둔 모듈 모두 시작 */
        fun start(context: Context) {
            context.startForegroundService(Intent(context, BridgeService::class.java))
        }

        fun stop(context: Context) {
            if (instance != null) context.startService(Intent(context, BridgeService::class.java).setAction(ACTION_STOP))
        }

        internal fun moduleOn(context: Context, id: String) {
            context.startForegroundService(
                Intent(context, BridgeService::class.java).setAction(ACTION_MODULE_ON).putExtra(EXTRA_MODULE, id),
            )
        }

        internal fun moduleOff(context: Context, id: String) {
            context.startService(
                Intent(context, BridgeService::class.java).setAction(ACTION_MODULE_OFF).putExtra(EXTRA_MODULE, id),
            )
        }
    }
}
