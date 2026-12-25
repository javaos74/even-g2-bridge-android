package com.charles.g2bridge.core

import android.content.Context
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 127.0.0.1 전용 HTTP + WebSocket 서버 (같은 포트, 모든 모듈 공용).
 *
 *   GET  /health                       브릿지·모듈 상태 (토큰 불필요)
 *   GET  /v1/actions                   모든 모듈의 동작 목록 (이름, 설명, inputSchema)
 *   POST /v1/actions/<모듈>.<동작>      동작 실행. 본문 = 인자 JSON
 *   *    /v1/<모듈>/<경로>              모듈 라우트
 *   WS   /ws?token=                    토픽 구독 + 동작 호출 (아래 프로토콜)
 *
 * WebSocket 프로토콜 (모두 JSON 텍스트):
 *   → {"op":"sub","topics":["camera.*"],"id":1}      ← {"op":"result","id":1,"ok":true}  (+ 각 토픽 snapshot 이벤트)
 *   → {"op":"unsub","topics":["camera.*"]}
 *   → {"op":"call","id":2,"action":"camera.setZoom","params":{"linear":0.3}}
 *                                                     ← {"op":"result","id":2,"ok":true,"data":{...}}
 *   → {"op":"ping","id":3}                           ← {"op":"result","id":3,"ok":true}
 *   ← {"op":"hello","app","version","modules":[...]} (연결 직후)
 *   ← {"op":"event","topic":"media.state","data":{...}}
 *
 * 인증: HTTP는 x-bridge-token 헤더(또는 token 파라미터), WebSocket은 브라우저가 헤더를 못 붙이므로 token 파라미터.
 * 오류: {"error":{"code":"MODULE_DISABLED","message":"...","module":"camera"}}
 */
class BridgeServer(
    private val context: Context,
    port: Int,
) : NanoWSD("127.0.0.1", port) {

    private val sockets: MutableSet<Client> = Collections.synchronizedSet(mutableSetOf())
    /** 소켓 쓰기는 전용 스레드 하나에서 (순서 보장, 메인 스레드 금지) */
    private val sender = Executors.newSingleThreadScheduledExecutor()
    /** WS 동작 호출 실행 (카메라 인코딩처럼 오래 걸릴 수 있어 읽기 스레드와 분리) */
    private val workers = Executors.newCachedThreadPool()
    private val eventListener = EventBus.Listener { topic, data -> sender.execute { dispatch(topic, data) } }

    val clientCount: Int get() = sockets.size

    override fun start(timeout: Int, daemon: Boolean) {
        super.start(timeout, daemon)
        Bridge.events.subscribe(eventListener)
        // 소켓 읽기 타임아웃 안에 pong이 오도록 주기적으로 ping
        sender.scheduleWithFixedDelay({ pingAll() }, PING_SEC, PING_SEC, TimeUnit.SECONDS)
    }

    override fun stop() {
        Bridge.events.unsubscribe(eventListener)
        synchronized(sockets) { sockets.toList() }.forEach {
            try { it.close(WebSocketFrame.CloseCode.GoingAway, "bridge stopped", false) } catch (_: Exception) {}
        }
        sender.shutdownNow()
        workers.shutdownNow()
        super.stop()
    }

    // ───────────────────────── HTTP ─────────────────────────

    override fun serve(session: IHTTPSession): Response {
        if (isWebsocketRequested(session)) {
            if (session.uri != "/ws") return toResponse(session, errorReply(BridgeError.notFound(), null))
            if (!authorized(session)) return toResponse(session, errorReply(BridgeError.unauthorized(), null))
            return super.serve(session)
        }
        val t0 = System.nanoTime()
        val reply = try {
            route(session)
        } catch (e: BridgeError) {
            errorReply(e, moduleOf(session.uri))
        } catch (e: Exception) {
            Log.e(TAG, "request failed ${session.uri}", e)
            errorReply(BridgeError("INTERNAL", 500, e.message ?: "내부 오류"), moduleOf(session.uri))
        }
        Log.i(TAG, "${session.method} ${session.uri} -> ${reply.status} ${(System.nanoTime() - t0) / 1_000_000}ms")
        return toResponse(session, reply)
    }

    override fun openWebSocket(handshake: IHTTPSession): WebSocket = Client(handshake)

    private fun route(session: IHTTPSession): Reply {
        if (session.method == Method.OPTIONS) return Reply.Json(JSONObject(), 204)
        val uri = session.uri.trimEnd('/').ifEmpty { "/" }
        if (uri == "/health") return Reply.Json(health())
        if (!authorized(session)) throw BridgeError.unauthorized()

        val parts = uri.removePrefix("/").split('/', limit = 3) // ["v1", 모듈 또는 "actions", 나머지]
        if (parts.size < 2 || parts[0] != "v1") throw BridgeError.notFound()

        if (parts[1] == "actions") {
            if (parts.size == 2) {
                if (session.method != Method.GET) throw BridgeError.methodNotAllowed()
                return Reply.Json(JSONObject().put("actions", listActions()))
            }
            if (session.method != Method.POST) throw BridgeError.methodNotAllowed()
            val body = readBody(session)
            val params = try {
                if (body.isNullOrBlank()) JSONObject() else JSONObject(body)
            } catch (e: Exception) {
                throw BridgeError.badRequest("본문이 올바른 JSON이 아닙니다")
            }
            return Reply.Json(JSONObject().put("ok", true).put("data", invoke(parts[2], params)))
        }

        val module = runningModule(parts[1])
        val path = "/" + (parts.getOrNull(2) ?: "")
        val method = session.method.name
        val candidates = module.routes().filter { it.path == path }
        if (candidates.isEmpty()) throw BridgeError.notFound()
        val r = candidates.firstOrNull { it.method == method } ?: throw BridgeError.methodNotAllowed()
        val headers = session.headers.mapKeys { it.key.lowercase() }
        val query = session.parameters.mapValues { it.value.firstOrNull() ?: "" }.filterKeys { it != "token" }
        val body = if (session.method == Method.POST || session.method == Method.PUT) readBody(session) else null
        return r.handler(Request(method, path, query, headers, body))
    }

    /** 켜져 있고 실행 중인 모듈. 아니면 이유를 담은 BridgeError */
    private fun runningModule(id: String): BridgeModule {
        val m = Bridge.module(id) ?: throw BridgeError.notFound("없는 모듈입니다: $id")
        if (!Bridge.isEnabled(context, id)) throw BridgeError.moduleDisabled(id)
        val missing = Bridge.missingPermissions(context, m)
        if (missing.isNotEmpty()) {
            throw BridgeError.permissionDenied("브릿지 앱에서 권한을 허용하세요: ${missing.joinToString { it.substringAfterLast('.') }}")
        }
        if (!BridgeService.isModuleRunning(id)) {
            throw BridgeError.unavailable("'$id' 기능이 실행 중이 아닙니다 (${Bridge.status(context, m).message})")
        }
        return m
    }

    private fun invoke(fullName: String, params: JSONObject): JSONObject {
        val id = fullName.substringBefore('.', "")
        val name = fullName.substringAfter('.', "")
        if (id.isEmpty() || name.isEmpty()) throw BridgeError.badRequest("동작 이름은 <모듈>.<동작> 형식입니다")
        val m = runningModule(id)
        val action = m.actions().firstOrNull { it.name == name } ?: throw BridgeError.notFound("없는 동작입니다: $fullName")
        return action.handler(params)
    }

    private fun listActions(): JSONArray {
        val arr = JSONArray()
        for (m in Bridge.modules) for (a in m.actions()) {
            arr.put(
                JSONObject()
                    .put("name", "${m.id}.${a.name}")
                    .put("description", a.description)
                    .put("inputSchema", a.inputSchema)
                    .put("available", BridgeService.isModuleRunning(m.id)),
            )
        }
        return arr
    }

    private fun health(): JSONObject {
        val mods = JSONObject()
        for (m in Bridge.modules) mods.put(m.id, Bridge.moduleInfo(context, m))
        return JSONObject()
            .put("ok", true)
            .put("app", Bridge.APP_ID)
            .put("version", Bridge.version)
            .put("api", 1)
            .put("wsClients", clientCount)
            .put("modules", mods)
    }

    /**
     * 본문을 UTF-8로 직접 읽는다.
     * NanoHTTPD parseBody()는 Content-Type에 charset이 없으면 US-ASCII로 디코딩해 한글이 깨진다.
     * JSON은 UTF-8이 기본(RFC 8259)이므로 charset과 관계없이 UTF-8로 읽는다.
     */
    private fun readBody(session: IHTTPSession): String? {
        val length = session.headers["content-length"]?.trim()?.toLongOrNull() ?: return null
        if (length <= 0) return ""
        if (length > MAX_BODY_BYTES) throw BridgeError("BAD_REQUEST", 413, "요청 본문이 너무 큽니다")
        val buf = ByteArray(length.toInt())
        var read = 0
        val input = session.inputStream
        while (read < buf.size) {
            val n = input.read(buf, read, buf.size - read)
            if (n < 0) break
            read += n
        }
        return String(buf, 0, read, Charsets.UTF_8)
    }

    private fun authorized(session: IHTTPSession): Boolean {
        val given = session.headers["x-bridge-token"] ?: session.parameters["token"]?.firstOrNull() ?: ""
        val expected = Prefs.token(context)
        return expected.isNotEmpty() && MessageDigest.isEqual(given.toByteArray(), expected.toByteArray())
    }

    private fun moduleOf(uri: String): String? =
        uri.removePrefix("/").split('/').let { if (it.size >= 2 && it[0] == "v1" && it[1] != "actions") it[1] else null }

    private fun errorReply(e: BridgeError, module: String?): Reply.Json {
        val err = JSONObject().put("code", e.code).put("message", e.message ?: e.code)
        if (module != null) err.put("module", module)
        return Reply.Json(JSONObject().put("error", err), e.httpStatus)
    }

    private fun toResponse(session: IHTTPSession, reply: Reply): Response {
        val status = HttpStatus(reply.status)
        val res = when (reply) {
            is Reply.Json ->
                if (reply.status == 204) newFixedLengthResponse(status, MIME_PLAINTEXT, "")
                else newFixedLengthResponse(status, "application/json; charset=utf-8", reply.body.toString())
            is Reply.Bytes ->
                newFixedLengthResponse(status, reply.mime, ByteArrayInputStream(reply.bytes), reply.bytes.size.toLong())
        }
        res.addHeader("Cache-Control", "no-store")
        reply.headers.forEach { (k, v) -> res.addHeader(k, v) }
        addCors(session, res, reply.headers.keys)
        return res
    }

    private fun addCors(session: IHTTPSession, res: Response, exposed: Collection<String>) {
        res.addHeader("Access-Control-Allow-Origin", session.headers["origin"] ?: "*")
        res.addHeader("Vary", "Origin")
        res.addHeader("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
        res.addHeader("Access-Control-Allow-Headers", "x-bridge-token, content-type")
        if (exposed.isNotEmpty()) res.addHeader("Access-Control-Expose-Headers", exposed.joinToString(", "))
        res.addHeader("Access-Control-Max-Age", "86400")
        // Chromium Private Network Access: 다른 출처에서 127.0.0.1로의 요청 허용
        if (session.headers.containsKey("access-control-request-private-network")) {
            res.addHeader("Access-Control-Allow-Private-Network", "true")
        }
    }

    private class HttpStatus(private val code: Int) : NanoHTTPD.Response.IStatus {
        override fun getRequestStatus() = code
        override fun getDescription() = "$code ${REASONS[code] ?: "Status"}"

        companion object {
            private val REASONS = mapOf(
                200 to "OK", 204 to "No Content", 400 to "Bad Request", 401 to "Unauthorized",
                403 to "Forbidden", 404 to "Not Found", 405 to "Method Not Allowed", 409 to "Conflict",
                500 to "Internal Server Error", 503 to "Service Unavailable",
            )
        }
    }

    // ───────────────────────── WebSocket ─────────────────────────

    private fun dispatch(topic: String, data: JSONObject) {
        val msg = JSONObject().put("op", "event").put("topic", topic).put("data", data).toString()
        for (c in synchronized(sockets) { sockets.toList() }) if (c.wants(topic)) c.sendSafe(msg)
    }

    private fun pingAll() {
        for (c in synchronized(sockets) { sockets.toList() }) {
            try { c.ping(PING_PAYLOAD) } catch (e: IOException) { sockets.remove(c) }
        }
    }

    private inner class Client(handshake: IHTTPSession) : WebSocket(handshake) {
        private val topics: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())

        fun wants(topic: String): Boolean = synchronized(topics) {
            topics.any { it == "*" || it == topic || (it.endsWith(".*") && topic.startsWith(it.dropLast(1))) }
        }

        override fun onOpen() {
            sockets.add(this)
            Log.i(TAG, "ws open (${sockets.size})")
            val hello = JSONObject()
                .put("op", "hello")
                .put("app", Bridge.APP_ID)
                .put("version", Bridge.version)
                .put("modules", JSONArray(Bridge.modules.filter { BridgeService.isModuleRunning(it.id) }.map { it.id }))
            sender.execute { sendSafe(hello.toString()) }
        }

        override fun onClose(code: WebSocketFrame.CloseCode?, reason: String?, initiatedByRemote: Boolean) {
            sockets.remove(this)
            Log.i(TAG, "ws close $code $reason (${sockets.size})")
        }

        override fun onMessage(message: WebSocketFrame) {
            val o = try { JSONObject(message.textPayload ?: return) } catch (_: Exception) { return }
            val id = o.opt("id")
            when (o.optString("op")) {
                "ping" -> reply(id, null)
                "sub" -> {
                    val list = strings(o.optJSONArray("topics"))
                    topics.addAll(list)
                    reply(id, null)
                    workers.execute { sendSnapshots(list) }
                }
                "unsub" -> {
                    topics.removeAll(strings(o.optJSONArray("topics")).toSet())
                    reply(id, null)
                }
                "call" -> workers.execute {
                    try {
                        val data = invoke(o.optString("action"), o.optJSONObject("params") ?: JSONObject())
                        reply(id, data)
                    } catch (e: BridgeError) {
                        replyError(id, e)
                    } catch (e: Exception) {
                        Log.e(TAG, "ws call failed", e)
                        replyError(id, BridgeError("INTERNAL", 500, e.message ?: "내부 오류"))
                    }
                }
                else -> replyError(id, BridgeError.badRequest("알 수 없는 op: ${o.optString("op")}"))
            }
        }

        /** 구독한 토픽의 현재 값을 바로 보낸다 ("media.*" 같은 패턴은 모듈이 아는 토픽만) */
        private fun sendSnapshots(list: List<String>) {
            for (t in list) {
                if (t.endsWith("*")) continue
                val m = Bridge.module(t.substringBefore('.')) ?: continue
                if (!BridgeService.isModuleRunning(m.id)) continue
                val snap = try { m.snapshot(t) } catch (_: Exception) { null } ?: continue
                val msg = JSONObject().put("op", "event").put("topic", t).put("data", snap).toString()
                sender.execute { sendSafe(msg) }
            }
        }

        private fun reply(id: Any?, data: JSONObject?) {
            val r = JSONObject().put("op", "result").put("ok", true)
            if (id != null) r.put("id", id)
            if (data != null) r.put("data", data)
            sender.execute { sendSafe(r.toString()) }
        }

        private fun replyError(id: Any?, e: BridgeError) {
            val r = JSONObject().put("op", "result").put("ok", false)
                .put("error", JSONObject().put("code", e.code).put("message", e.message))
            if (id != null) r.put("id", id)
            sender.execute { sendSafe(r.toString()) }
        }

        override fun onPong(pong: WebSocketFrame?) {}

        override fun onException(exception: IOException?) {
            sockets.remove(this)
            Log.w(TAG, "ws error: ${exception?.message}")
        }

        fun sendSafe(text: String) {
            try {
                if (isOpen) send(text)
            } catch (e: IOException) {
                sockets.remove(this)
            }
        }
    }

    private fun strings(arr: JSONArray?): List<String> =
        if (arr == null) emptyList() else (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotEmpty() }

    companion object {
        private const val TAG = "BridgeServer"
        private const val MAX_BODY_BYTES = 1_000_000L
        private const val PING_SEC = 20L
        private val PING_PAYLOAD = "p".toByteArray()
        /** 소켓 읽기 타임아웃. 롱폴링 대기(최대 25초)와 ping 주기(20초)보다 길어야 한다 */
        const val SOCKET_TIMEOUT_MS = 60_000
    }
}
