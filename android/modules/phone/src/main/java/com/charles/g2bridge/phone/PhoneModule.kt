package com.charles.g2bridge.phone

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import android.telecom.TelecomManager
import android.telephony.SmsManager
import android.util.Log
import com.charles.g2bridge.core.Action
import com.charles.g2bridge.core.BridgeContext
import com.charles.g2bridge.core.BridgeError
import com.charles.g2bridge.core.BridgeModule
import com.charles.g2bridge.core.ModuleStatus
import com.charles.g2bridge.core.Reply
import com.charles.g2bridge.core.Request
import com.charles.g2bridge.core.Route
import org.json.JSONObject
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 전화 모듈: 주소록 검색, 문자 검색, 전화 걸기, 문자 보내기. (Termux MCP 서버 대체)
 *
 *   GET  /v1/phone/contacts?q=홍길동&limit=10&initials=auto
 *                                                       {query, count, contacts:[{name, phones:[{label, number}], match}]}
 *        초성 검색: "ㅎㄱㄷ", "홍ㄱㄷ"은 항상. initials=auto(기본)는 이름 일치가 없을 때 초성만 같은 이름도 ("구원" → 고운),
 *        always는 항상 함께, never는 쓰지 않음. match = "name" | "initials"
 *   GET  /v1/phone/sms?query=&phoneNumber=&type=all&limit=20&scanLimit=500
 *                                                       {count, messages:[{number, received, body, box}]}
 *   POST /v1/phone/call/preview {phoneNumber}           {status:"confirmation_required", phoneNumber, confirmId, expiresInMs}
 *   POST /v1/phone/call/dial    {confirmId}             {status:"dialed", phoneNumber}
 *   POST /v1/phone/sms/preview  {to, message}           {status:"confirmation_required", to, message, parts, confirmId, expiresInMs}
 *   POST /v1/phone/sms/send     {confirmId}             {status:"sent"|"queued", to, parts}
 *
 * 전화·문자는 되돌릴 수 없으므로 브릿지가 2단계를 강제한다: preview가 돌려준 confirmId로만 실행할 수 있고,
 * confirmId는 한 번만 쓸 수 있으며 일정 시간이 지나면 만료된다. 실행 내용(번호, 본문)은 preview 때 확정된다.
 */
class PhoneModule : BridgeModule {

    override val id = "phone"
    override val title = "전화·문자"
    override val description = "주소록·문자 검색, 전화 걸기, 문자 보내기를 전화서비스 앱에 제공합니다. 발신·발송은 안경에서 확인한 뒤에만 실행됩니다."
    override val permissions = listOf(
        Manifest.permission.READ_CONTACTS,
        Manifest.permission.READ_SMS,
        Manifest.permission.SEND_SMS,
        Manifest.permission.CALL_PHONE,
    )

    @Volatile private var app: Context? = null
    private val pending = ConcurrentHashMap<String, Pending>()
    private val rnd = SecureRandom()
    private val sentSeq = AtomicInteger()

    private class Pending(val kind: String, val data: JSONObject, val expiresAt: Long)

    /** 주소록이 바뀌면 연락처 캐시를 비운다 */
    private val contactsObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            Contacts.invalidate()
        }
    }

    override fun start(ctx: BridgeContext) {
        app = ctx.app
        Contacts.invalidate()
        ctx.app.contentResolver.registerContentObserver(ContactsContract.Contacts.CONTENT_URI, true, contactsObserver)
        // 첫 검색이 느리지 않도록 미리 읽어 둔다 (권한이 없으면 조용히 건너뜀)
        Thread {
            try { Contacts.warmUp(ctx.app) } catch (e: Exception) { Log.w(TAG, "contacts warm-up failed: ${e.message}") }
        }.apply { name = "phone-contacts-warmup"; isDaemon = true }.start()
    }

    override fun stop() {
        app?.contentResolver?.unregisterContentObserver(contactsObserver)
        app = null
        pending.clear()
        Contacts.invalidate()
    }

    override fun status(): ModuleStatus = if (app != null) ModuleStatus.RUNNING else ModuleStatus.STOPPED

    override fun health(): JSONObject = JSONObject().put("pendingConfirmations", pending.size)

    private fun context(): Context = app ?: throw BridgeError.unavailable("전화 기능이 꺼져 있습니다")

    // ───────────────────────── 라우트 / 동작 ─────────────────────────

    override fun routes() = listOf(
        Route.get("/contacts") { r -> Reply.Json(findContact(r.string("q") ?: r.string("name"), r.int("limit"), r.string("initials"))) },
        Route.get("/sms") { r ->
            Reply.Json(searchSms(r.string("query"), r.string("phoneNumber"), r.string("type"), r.int("limit"), r.int("scanLimit")))
        },
        Route.post("/call/preview") { r -> Reply.Json(previewCall(r.json())) },
        Route.post("/call/dial") { r -> Reply.Json(dial(r.json())) },
        Route.post("/sms/preview") { r -> Reply.Json(previewSms(r.json())) },
        Route.post("/sms/send") { r -> Reply.Json(sendSms(r.json())) },
    )

    override fun actions() = listOf(
        Action(
            "findContact", "이름 또는 초성(예: ㅎㄱㄷ)으로 주소록에서 연락처와 전화번호를 찾습니다. 이름 일치가 없으면 초성이 같은 이름을 돌려줍니다",
            schema("""{"name":{"type":"string","minLength":1},"limit":{"type":"integer","minimum":1,"maximum":50},"initials":{"type":"string","enum":["auto","always","never"]}}""", "name"),
        ) { p -> findContact(p.optString("name"), p.optInt("limit", 10), p.optString("initials")) },
        Action(
            "searchSms", "본문/번호 키워드 또는 전화번호로 문자를 검색합니다 (최신순)",
            schema("""{"query":{"type":"string"},"phoneNumber":{"type":"string"},"type":{"type":"string","enum":["inbox","sent","all"]},"limit":{"type":"integer","minimum":1,"maximum":100}}"""),
        ) { p -> searchSms(p.optString("query"), p.optString("phoneNumber"), p.optString("type"), p.optInt("limit", 20), null) },
        Action(
            "previewCall", "전화 걸기 1단계: 번호를 정리하고 confirmId를 발급합니다 (발신하지 않음)",
            schema("""{"phoneNumber":{"type":"string","minLength":3}}""", "phoneNumber"),
        ) { p -> previewCall(p) },
        Action(
            "dial", "전화 걸기 2단계: 사용자가 승인한 previewCall의 confirmId로 발신합니다",
            schema("""{"confirmId":{"type":"string"}}""", "confirmId"),
        ) { p -> dial(p) },
        Action(
            "previewSms", "문자 보내기 1단계: 받는 번호와 본문을 확정하고 confirmId를 발급합니다 (보내지 않음)",
            schema("""{"to":{"type":"string","minLength":3},"message":{"type":"string","minLength":1,"maxLength":1000}}""", "to", "message"),
        ) { p -> previewSms(p) },
        Action(
            "sendSms", "문자 보내기 2단계: 사용자가 승인한 previewSms의 confirmId로 발송합니다",
            schema("""{"confirmId":{"type":"string"}}""", "confirmId"),
        ) { p -> sendSms(p) },
    )

    // ───────────────────────── 조회 ─────────────────────────

    private fun findContact(name: String?, limit: Int?, initials: String?): JSONObject {
        val q = name?.trim().orEmpty()
        if (q.isEmpty()) throw BridgeError.badRequest("검색할 이름(q)이 필요합니다")
        val mode = when (initials) {
            "always" -> Contacts.InitialsMode.ALWAYS
            "never" -> Contacts.InitialsMode.NEVER
            else -> Contacts.InitialsMode.AUTO
        }
        val contacts = Contacts.find(context(), q, (limit ?: 10).coerceIn(1, 50), mode)
        return JSONObject().put("query", q).put("count", contacts.length()).put("contacts", contacts)
    }

    private fun searchSms(query: String?, phoneNumber: String?, type: String?, limit: Int?, scanLimit: Int?): JSONObject {
        val t = type?.takeIf { it in setOf("inbox", "sent", "all") } ?: "all"
        val messages = SmsStore.search(
            context(), query, phoneNumber, t,
            (limit ?: 20).coerceIn(1, 100),
            (scanLimit ?: 500).coerceIn(20, 5000),
        )
        return JSONObject()
            .put("query", query?.takeIf { it.isNotBlank() } ?: JSONObject.NULL)
            .put("phoneNumber", phoneNumber?.takeIf { it.isNotBlank() } ?: JSONObject.NULL)
            .put("count", messages.length())
            .put("messages", messages)
    }

    // ───────────────────────── 전화 ─────────────────────────

    private fun previewCall(p: JSONObject): JSONObject {
        val number = validNumber(p.optString("phoneNumber"), "발신할 전화번호")
        val confirmId = issue("call", JSONObject().put("phoneNumber", number))
        return JSONObject()
            .put("status", "confirmation_required")
            .put("phoneNumber", number)
            .put("confirmId", confirmId)
            .put("expiresInMs", CONFIRM_TTL_MS)
    }

    private fun dial(p: JSONObject): JSONObject {
        val data = take(p.optString("confirmId"), "call")
        val number = data.getString("phoneNumber")
        val ctx = context()
        try {
            // TelecomManager.placeCall은 Activity를 띄우지 않으므로 화면이 꺼져 있거나
            // 브릿지가 백그라운드여도 발신된다 (ACTION_CALL startActivity는 Android 10+에서 막힘)
            ctx.getSystemService(TelecomManager::class.java).placeCall(Uri.fromParts("tel", number, null), Bundle())
        } catch (e: SecurityException) {
            throw BridgeError.permissionDenied("전화 걸기 권한이 없습니다. 브릿지 앱에서 허용하세요")
        }
        Log.i(TAG, "call placed")
        return JSONObject().put("status", "dialed").put("phoneNumber", number)
    }

    // ───────────────────────── 문자 ─────────────────────────

    private fun previewSms(p: JSONObject): JSONObject {
        val to = validNumber(p.optString("to"), "받는 전화번호")
        val message = p.optString("message")
        if (message.isBlank()) throw BridgeError.badRequest("문자 본문이 비어 있습니다")
        if (message.length > 1000) throw BridgeError.badRequest("문자 본문은 1000자 이하여야 합니다")
        val parts = smsManager(context()).divideMessage(message).size
        val confirmId = issue("sms", JSONObject().put("to", to).put("message", message))
        return JSONObject()
            .put("status", "confirmation_required")
            .put("to", to)
            .put("message", message)
            .put("parts", parts)
            .put("confirmId", confirmId)
            .put("expiresInMs", CONFIRM_TTL_MS)
    }

    private fun sendSms(p: JSONObject): JSONObject {
        val data = take(p.optString("confirmId"), "sms")
        val to = data.getString("to")
        val message = data.getString("message")
        val ctx = context()
        val sm = smsManager(ctx)
        val parts = sm.divideMessage(message)

        // 통신사 전송 결과(sentIntent)를 잠깐 기다려 실제 성공/실패를 알려 준다
        val action = "${ctx.packageName}.SMS_SENT.${sentSeq.incrementAndGet()}"
        val latch = CountDownLatch(parts.size)
        val failures = mutableListOf<Int>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                if (resultCode != Activity.RESULT_OK) synchronized(failures) { failures += resultCode }
                latch.countDown()
            }
        }
        if (Build.VERSION.SDK_INT >= 33) {
            ctx.registerReceiver(receiver, IntentFilter(action), Context.RECEIVER_NOT_EXPORTED)
        } else {
            ctx.registerReceiver(receiver, IntentFilter(action))
        }
        try {
            val sentIntents = ArrayList(parts.indices.map { i ->
                PendingIntent.getBroadcast(
                    ctx, i, Intent(action).setPackage(ctx.packageName),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT,
                )
            })
            try {
                // 기본 문자 앱이 아니어도 시스템이 보낸 문자함에 기록한다
                sm.sendMultipartTextMessage(to, null, parts, sentIntents, null)
            } catch (e: SecurityException) {
                throw BridgeError.permissionDenied("문자 보내기 권한이 없습니다. 브릿지 앱에서 허용하세요")
            }
            val done = latch.await(SEND_WAIT_MS, TimeUnit.MILLISECONDS)
            synchronized(failures) {
                if (failures.isNotEmpty()) {
                    throw BridgeError("SEND_FAILED", 502, "문자 발송 실패 (코드 ${failures.joinToString()})")
                }
            }
            Log.i(TAG, "sms sent (${parts.size} parts, confirmed=$done)")
            return JSONObject()
                .put("status", if (done) "sent" else "queued")
                .put("to", to)
                .put("parts", parts.size)
                .put("detail", if (done) "문자를 보냈습니다" else "발송을 요청했습니다 (전송 결과 대기 시간 초과)")
        } finally {
            try { ctx.unregisterReceiver(receiver) } catch (_: Exception) {}
        }
    }

    @Suppress("DEPRECATION")
    private fun smsManager(ctx: Context): SmsManager =
        if (Build.VERSION.SDK_INT >= 31) ctx.getSystemService(SmsManager::class.java) else SmsManager.getDefault()

    // ───────────────────────── 확인 ID ─────────────────────────

    private fun issue(kind: String, data: JSONObject): String {
        val now = System.currentTimeMillis()
        pending.entries.removeIf { it.value.expiresAt < now }
        val id = (1..16).map { ID_CHARS[rnd.nextInt(ID_CHARS.length)] }.joinToString("")
        pending[id] = Pending(kind, data, now + CONFIRM_TTL_MS)
        return id
    }

    /** 한 번만 쓸 수 있다 (꺼내면서 지움) */
    private fun take(confirmId: String, kind: String): JSONObject {
        if (confirmId.isBlank()) throw BridgeError.badRequest("confirmId가 필요합니다. 먼저 preview를 호출하세요")
        val p = pending.remove(confirmId) ?: throw BridgeError.conflict("확인 정보가 없거나 이미 사용되었습니다. 다시 확인하세요")
        if (p.kind != kind) throw BridgeError.conflict("다른 동작의 확인 정보입니다")
        if (p.expiresAt < System.currentTimeMillis()) throw BridgeError.conflict("확인 시간이 지났습니다. 다시 확인하세요")
        return p.data
    }

    private fun validNumber(raw: String, what: String): String {
        val n = PhoneNumbers.clean(raw)
        if (PhoneNumbers.digits(n).length < 3) throw BridgeError.badRequest("유효한 $what 가 아닙니다")
        return n
    }

    private fun schema(props: String, vararg required: String): JSONObject {
        val s = JSONObject().put("type", "object").put("properties", JSONObject(props))
        if (required.isNotEmpty()) s.put("required", org.json.JSONArray(required.toList()))
        return s
    }

    companion object {
        private const val TAG = "PhoneModule"
        /** 안경에서 내용을 읽고 고르는 시간을 넉넉히 */
        const val CONFIRM_TTL_MS = 5 * 60_000L
        private const val SEND_WAIT_MS = 10_000L
        private const val ID_CHARS = "abcdefghijkmnpqrstuvwxyz23456789"
    }
}
