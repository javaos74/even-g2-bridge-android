package com.charles.g2bridge.core

import android.content.Context
import android.content.pm.PackageManager
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * 모듈 레지스트리와 공통 진입점. 앱의 Application.onCreate()에서 install()을 한 번 호출한다.
 *
 * 모듈 상태 판단 순서: 꺼짐(사용자) → 서비스 정지 → 권한 없음 → 코어가 기록한 시작 실패 → 모듈 자체 상태
 */
object Bridge {
    const val PORT = 8765
    const val APP_ID = "g2-bridge"

    val events = EventBus()

    @Volatile var modules: List<BridgeModule> = emptyList()
        private set
    @Volatile var version: String = "0"
        private set

    /** 코어가 모듈을 시작하지 못한 이유 (포그라운드 타입 거부, 예외 등) */
    private val startErrors = ConcurrentHashMap<String, String>()

    fun install(modules: List<BridgeModule>, version: String) {
        val dup = modules.groupBy { it.id }.filter { it.value.size > 1 }.keys
        require(dup.isEmpty()) { "모듈 id 중복: $dup" }
        require(modules.all { it.id.matches(Regex("[a-z][a-z0-9_]*")) }) { "모듈 id는 영문 소문자로 시작하는 [a-z0-9_]만 허용" }
        this.modules = modules
        this.version = version
    }

    fun module(id: String): BridgeModule? = modules.firstOrNull { it.id == id }

    fun isEnabled(context: Context, id: String) = Prefs.isEnabled(context, id)

    /** 모듈 켜기: 설정을 저장하고 서비스에 알린다 (서비스가 꺼져 있으면 함께 시작) */
    fun enable(context: Context, id: String) {
        Prefs.setEnabled(context, id, true)
        BridgeService.moduleOn(context, id)
    }

    fun disable(context: Context, id: String) {
        Prefs.setEnabled(context, id, false)
        clearStartError(id)
        if (BridgeService.isRunning) BridgeService.moduleOff(context, id)
    }

    fun missingPermissions(context: Context, m: BridgeModule): List<String> =
        m.permissions.filter { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }

    fun status(context: Context, m: BridgeModule): ModuleStatus {
        if (!isEnabled(context, m.id)) return ModuleStatus(ModuleStatus.State.STOPPED, "꺼짐")
        if (!BridgeService.isRunning) return ModuleStatus(ModuleStatus.State.STOPPED, "브릿지 서비스 정지됨")
        val missing = missingPermissions(context, m)
        if (missing.isNotEmpty()) return ModuleStatus.error("권한 필요: ${missing.joinToString { it.substringAfterLast('.') }}")
        startErrors[m.id]?.let { return ModuleStatus.error(it) }
        if (!BridgeService.isModuleRunning(m.id)) return ModuleStatus(ModuleStatus.State.STOPPED, "시작 대기")
        return m.status()
    }

    internal fun setStartError(id: String, msg: String) {
        startErrors[id] = msg
    }

    internal fun clearStartError(id: String) {
        startErrors.remove(id)
    }

    fun moduleInfo(context: Context, m: BridgeModule): JSONObject {
        val s = status(context, m)
        val perms = JSONObject()
        m.permissions.forEach { perms.put(it.substringAfterLast('.'), context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED) }
        val info = JSONObject()
            .put("title", m.title)
            .put("enabled", isEnabled(context, m.id))
            .put("state", s.state.label)
            .put("permissions", perms)
        if (s.message.isNotEmpty()) info.put("message", s.message)
        if (BridgeService.isModuleRunning(m.id)) {
            val extra = try { m.health() } catch (e: Exception) { JSONObject().put("healthError", e.message) }
            extra.keys().forEach { k -> if (!info.has(k)) info.put(k, extra.get(k)) }
        }
        return info
    }
}
