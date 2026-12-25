package com.charles.g2bridge.core

import android.app.Activity
import android.view.View
import org.json.JSONObject

/**
 * 브릿지 기능 모듈. 새 휴대폰 기능(전화, 음악, 카메라, 위치 …)은 이 인터페이스를 구현하고
 * 앱의 G2BridgeApp에서 Bridge.install()에 넘기면 된다.
 *
 * - HTTP:  /v1/<id>/<path>        (routes)
 * - 동작:  POST /v1/actions/<id>.<name>, WS {"op":"call","action":"<id>.<name>"}  (actions, 향후 MCP 도구로도 노출)
 * - 이벤트: WS 토픽 "<id>.<이름>"     (BridgeContext.events.publish)
 *
 * start()/stop()은 메인 스레드에서, 라우트와 동작 핸들러는 서버 작업 스레드에서 호출된다.
 */
interface BridgeModule {
    /** URL과 토픽에 쓰는 짧은 영문 id. 예: "camera" */
    val id: String
    /** 브릿지 앱 화면에 보이는 이름 */
    val title: String
    val description: String

    /** 이 모듈이 동작하는 데 필요한 런타임 권한 (브릿지 앱이 켤 때 요청한다) */
    val permissions: List<String> get() = emptyList()

    /**
     * 이 모듈이 실행 중일 때 포그라운드 서비스에 더할 타입 (예: ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA).
     * 0이 아니면 앱 화면이 보일 때만 켤 수 있다 (Android 14+ while-in-use 정책).
     * 앱 매니페스트의 BridgeService foregroundServiceType에도 같은 타입이 있어야 한다.
     */
    val foregroundServiceType: Int get() = 0

    fun start(ctx: BridgeContext)
    fun stop()

    /** 모듈 자체 상태. 꺼져 있거나 권한이 없는 경우는 코어가 따로 처리한다 */
    fun status(): ModuleStatus

    /** /health 의 modules.<id> 에 합쳐질 상세 정보 */
    fun health(): JSONObject = JSONObject()

    fun routes(): List<Route> = emptyList()

    fun actions(): List<Action> = emptyList()

    /** WS 구독 직후 보낼 현재 값 (예: media.state). 없으면 null */
    fun snapshot(topic: String): JSONObject? = null

    /** 브릿지 앱 화면의 모듈 카드 아래에 붙일 화면 (예: 카메라 미리보기). 없으면 null */
    fun createPanel(activity: Activity): ModulePanel? = null
}

interface ModulePanel {
    val view: View
    /** 브릿지 앱 화면이 보이는 동안 주기적으로 호출된다 (메인 스레드) */
    fun refresh()
}

data class ModuleStatus(val state: State, val message: String = "") {
    enum class State(val label: String) {
        STOPPED("stopped"), STARTING("starting"), RUNNING("running"), ERROR("error")
    }

    companion object {
        val STOPPED = ModuleStatus(State.STOPPED)
        val STARTING = ModuleStatus(State.STARTING)
        val RUNNING = ModuleStatus(State.RUNNING)
        fun error(message: String) = ModuleStatus(State.ERROR, message)
    }
}

/** 모듈 HTTP 라우트. path는 모듈 기준 (예: "/frame" → /v1/camera/frame) */
class Route(val method: String, val path: String, val handler: (Request) -> Reply) {
    companion object {
        fun get(path: String, handler: (Request) -> Reply) = Route("GET", path, handler)
        fun post(path: String, handler: (Request) -> Reply) = Route("POST", path, handler)
    }
}

/**
 * 이름이 붙은 동작. HTTP·WebSocket·(향후) MCP에서 같은 핸들러를 쓴다.
 * inputSchema는 JSON Schema(object). MCP 도구 정의에 그대로 들어간다.
 */
class Action(
    val name: String,
    val description: String,
    val inputSchema: JSONObject = JSONObject().put("type", "object"),
    val handler: (JSONObject) -> JSONObject,
)

class Request(
    val method: String,
    /** 모듈 기준 경로 (예: "/frame") */
    val path: String,
    val query: Map<String, String>,
    /** 소문자 헤더 이름 */
    val headers: Map<String, String>,
    val body: String?,
) {
    fun string(name: String): String? = query[name]
    fun int(name: String): Int? = query[name]?.toIntOrNull()
    fun long(name: String): Long? = query[name]?.toLongOrNull()

    /** 본문 JSON. 비어 있으면 빈 객체 */
    fun json(): JSONObject = try {
        if (body.isNullOrBlank()) JSONObject() else JSONObject(body)
    } catch (e: Exception) {
        throw BridgeError.badRequest("본문이 올바른 JSON이 아닙니다")
    }
}

sealed class Reply {
    abstract val status: Int
    abstract val headers: Map<String, String>

    class Json(
        val body: JSONObject,
        override val status: Int = 200,
        override val headers: Map<String, String> = emptyMap(),
    ) : Reply()

    class Bytes(
        val bytes: ByteArray,
        val mime: String,
        override val status: Int = 200,
        /** 여기 넣은 헤더는 CORS Expose-Headers에 자동으로 추가된다 */
        override val headers: Map<String, String> = emptyMap(),
    ) : Reply()

    companion object {
        fun ok(body: JSONObject = JSONObject().put("ok", true)) = Json(body)
    }
}

/**
 * 모듈이 던지면 코어가 {"error":{"code","message","module"}} 형식으로 응답한다.
 * code는 앱에서 분기할 수 있도록 고정된 영문 값을 쓴다.
 */
class BridgeError(val code: String, val httpStatus: Int, message: String) : Exception(message) {
    companion object {
        fun badRequest(msg: String) = BridgeError("BAD_REQUEST", 400, msg)
        fun unauthorized(msg: String = "브릿지 토큰이 올바르지 않습니다") = BridgeError("UNAUTHORIZED", 401, msg)
        fun notFound(msg: String = "없는 경로입니다") = BridgeError("NOT_FOUND", 404, msg)
        fun methodNotAllowed() = BridgeError("METHOD_NOT_ALLOWED", 405, "허용되지 않는 메서드입니다")
        fun conflict(msg: String) = BridgeError("CONFLICT", 409, msg)
        fun permissionDenied(msg: String) = BridgeError("PERMISSION_DENIED", 403, msg)
        fun moduleDisabled(id: String) = BridgeError("MODULE_DISABLED", 503, "브릿지 앱에서 '$id' 기능을 켜세요")
        fun unavailable(msg: String) = BridgeError("UNAVAILABLE", 503, msg)
    }
}
