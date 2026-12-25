package com.charles.g2bridge.phone

import android.content.Context
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.Telephony
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 전화번호 정리 */
internal object PhoneNumbers {
    /** 숫자와 + 만 남긴다 (서버 기존 normalizePhone과 같음) */
    fun clean(raw: String): String = raw.trim().replace(Regex("[^\\d+]"), "")

    fun digits(raw: String): String = raw.replace(Regex("\\D"), "")

    /** 비교용 국내 형식 숫자: +82 10… / 82 10… → 010… */
    fun national(raw: String): String {
        val d = digits(raw)
        return if (d.startsWith("82") && d.length >= 11) "0" + d.substring(2) else d
    }

    /** 두 번호가 같은 번호로 볼 만한지 (한쪽이 다른 쪽을 포함) */
    fun same(a: String, b: String): Boolean {
        val x = national(a)
        val y = national(b)
        if (x.length < 3 || y.length < 3) return false
        return x.contains(y) || y.contains(x)
    }
}

/**
 * 주소록 조회 (ContactsContract).
 *
 * 일치 방식 (공백 무시):
 *  - name:     이름에 검색어가 그대로 들어 있음. 초성으로 쓴 글자는 그 자리 글자의 초성과 비교 ("홍ㄱㄷ", "ㅎㄱㄷ" → 홍길동)
 *  - initials: 검색어의 각 글자 초성이 이름의 연속된 글자 초성과 같음 ("구원" → 고운, 김영 …).
 *              음성인식이 이름을 잘못 들은 경우를 위한 것이라 initials=auto(기본)에서는 name 결과가 없을 때만 쓴다.
 * 정렬: 이름이 검색어와 같음 → 검색어로 시작 → 포함, 같은 순위에서는 이름순.
 */
internal object Contacts {

    enum class InitialsMode { AUTO, ALWAYS, NEVER }

    private class Entry(val id: Long, val name: String, val phones: MutableList<JSONObject> = mutableListOf(), val seen: MutableSet<String> = mutableSetOf()) {
        /** 비교용 이름 (공백 제거·소문자) */
        val key: String = Hangul.compact(name)
    }

    /**
     * 연락처 전체 메모리 캐시. 수천 명이면 읽는 데 2초쯤 걸리므로(Fold7 3,700명/번호 8,800개 기준)
     * 한 번 읽어 두고, 주소록이 바뀌면(ContentObserver) invalidate()로 비운다.
     */
    @Volatile private var cache: List<Entry>? = null
    private val lock = Any()

    fun invalidate() {
        cache = null
    }

    /** 캐시를 미리 채운다 (모듈 시작 직후 백그라운드에서) */
    fun warmUp(context: Context) {
        entries(context)
    }

    private fun entries(context: Context): List<Entry> {
        cache?.let { return it }
        synchronized(lock) {
            cache?.let { return it }
            return loadAll(context).toList().also { cache = it }
        }
    }

    private class Hit(val entry: Entry, val match: String, val rank: Int)

    fun find(context: Context, name: String, limit: Int, mode: InitialsMode = InitialsMode.AUTO): JSONArray {
        val q = Hangul.compact(name)
        if (q.isEmpty()) return JSONArray()
        val entries = entries(context)

        val byName = entries.mapNotNull { e -> Hangul.rank(e.key, q, loose = false)?.let { Hit(e, "name", it) } }
        val useInitials = when (mode) {
            InitialsMode.NEVER -> false
            InitialsMode.ALWAYS -> true
            InitialsMode.AUTO -> byName.isEmpty()
        }
        val nameIds = byName.map { it.entry.id }.toSet()
        val byInitials = if (!useInitials) emptyList() else entries
            .filter { it.id !in nameIds }
            .mapNotNull { e -> Hangul.rank(e.key, q, loose = true)?.let { Hit(e, "initials", it) } }

        val order = compareBy<Hit>({ it.rank }, { it.entry.name })
        val hits = byName.sortedWith(order) + byInitials.sortedWith(order)
        val arr = JSONArray()
        for (h in hits.take(limit)) {
            arr.put(
                JSONObject()
                    .put("name", h.entry.name)
                    .put("phones", JSONArray(h.entry.phones))
                    .put("match", h.match),
            )
        }
        return arr
    }

    /** 전화번호가 있는 연락처 전체 (연락처별로 번호를 묶고 형식만 다른 중복 번호는 하나로) */
    private fun loadAll(context: Context): Collection<Entry> {
        val out = LinkedHashMap<Long, Entry>()
        context.contentResolver.query(
            Phone.CONTENT_URI,
            arrayOf(Phone.CONTACT_ID, Phone.DISPLAY_NAME, Phone.NUMBER, Phone.TYPE, Phone.LABEL),
            null, null, null,
        )?.use { c ->
            while (c.moveToNext()) {
                val number = PhoneNumbers.clean(c.getString(2) ?: "")
                if (PhoneNumbers.digits(number).length < 3) continue
                val id = c.getLong(0)
                val e = out.getOrPut(id) { Entry(id, (c.getString(1) ?: "").trim()) }
                if (!e.seen.add(PhoneNumbers.national(number))) continue
                e.phones += JSONObject().put("label", labelOf(c.getInt(3), c.getString(4))).put("number", number)
            }
        }
        return out.values
    }

    /** 앱(korean.ts phoneLabel)이 한국어로 바꾸는 영문 키. 사용자 지정 라벨은 그대로 */
    private fun labelOf(type: Int, custom: String?): String = when (type) {
        Phone.TYPE_MOBILE -> "mobile"
        Phone.TYPE_HOME -> "home"
        Phone.TYPE_WORK, Phone.TYPE_WORK_MOBILE -> "work"
        Phone.TYPE_MAIN -> "main"
        Phone.TYPE_FAX_WORK -> "fax_work"
        Phone.TYPE_FAX_HOME -> "fax_home"
        Phone.TYPE_CUSTOM -> custom?.takeIf { it.isNotBlank() } ?: "other"
        else -> "other"
    }
}

/** 문자 조회 (Telephony.Sms). 응답 형식은 기존 Termux 서버와 같다: {number, received, body, box} */
internal object SmsStore {

    private class Row(val date: Long, val json: JSONObject)

    /**
     * query: 본문/번호에 포함된 글자 (DB에서 전체 기간 검색)
     * phoneNumber: 이 번호와 주고받은 문자 (국내/국제 형식 차이 무시)
     * scanLimit: 문자함마다 최신순으로 살펴볼 최대 행 수
     */
    fun search(
        context: Context,
        query: String?,
        phoneNumber: String?,
        type: String,
        limit: Int,
        scanLimit: Int,
    ): JSONArray {
        val boxes = when (type) {
            "inbox" -> listOf("inbox")
            "sent" -> listOf("sent")
            else -> listOf("inbox", "sent")
        }
        val q = query?.trim().orEmpty()
        val target = phoneNumber?.trim().orEmpty()
        val rows = mutableListOf<Row>()
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

        for (box in boxes) {
            val uri = if (box == "sent") Telephony.Sms.Sent.CONTENT_URI else Telephony.Sms.Inbox.CONTENT_URI
            val (sel, args) = if (q.isEmpty()) null to null else
                "(${Telephony.Sms.BODY} LIKE ? ESCAPE '\\' OR ${Telephony.Sms.ADDRESS} LIKE ? ESCAPE '\\')" to
                    arrayOf("%${likeEscape(q)}%", "%${likeEscape(q)}%")
            context.contentResolver.query(
                uri,
                arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE),
                sel, args,
                "${Telephony.Sms.DATE} DESC",
            )?.use { c ->
                var scanned = 0
                var kept = 0
                while (c.moveToNext() && scanned < scanLimit && kept < limit) {
                    scanned++
                    val address = c.getString(0) ?: ""
                    if (target.isNotEmpty() && !PhoneNumbers.same(address, target)) continue
                    val date = c.getLong(2)
                    rows += Row(
                        date,
                        JSONObject()
                            .put("number", address)
                            .put("received", fmt.format(Date(date)))
                            .put("body", c.getString(1) ?: "")
                            .put("box", box),
                    )
                    kept++
                }
            }
        }
        // 받은/보낸 문자를 합쳐 최신순
        return JSONArray(rows.sortedByDescending { it.date }.take(limit).map { it.json })
    }
}

/** 한글 초성 비교 */
internal object Hangul {
    private const val BASE = 0xAC00
    private const val LAST = 0xD7A3
    /** 초성 19자 (호환용 자모) */
    private const val CHOSEONG = "ㄱㄲㄴㄷㄸㄹㅁㅂㅃㅅㅆㅇㅈㅉㅊㅋㅌㅍㅎ"

    /** 공백을 없애고 소문자로 */
    fun compact(s: String): String = s.replace(Regex("\\s+"), "").lowercase()

    fun isSyllable(c: Char) = c.code in BASE..LAST
    fun isChoseong(c: Char) = CHOSEONG.indexOf(c) >= 0

    /** 글자의 초성. 완성형 한글이 아니면(초성 자모, 영문 등) 그대로 */
    fun initial(c: Char): Char = if (isSyllable(c)) CHOSEONG[(c.code - BASE) / 588] else c

    /** 검색어 글자 q가 이름 글자 n과 맞는지 */
    private fun charMatch(n: Char, q: Char, loose: Boolean): Boolean = when {
        n == q -> true
        isChoseong(q) -> initial(n) == q          // 초성으로 쓴 글자
        loose && isSyllable(q) -> initial(n) == initial(q) // 초성만 같아도 인정
        else -> false
    }

    /**
     * 이름(name)에서 검색어(q)가 처음 맞는 위치로 순위를 매긴다. 맞지 않으면 null.
     * 0 = 이름 전체가 같음, 1 = 이름이 검색어로 시작, 2 = 중간에 포함
     */
    fun rank(name: String, q: String, loose: Boolean): Int? {
        if (q.isEmpty() || q.length > name.length) return null
        for (i in 0..name.length - q.length) {
            var ok = true
            for (j in q.indices) if (!charMatch(name[i + j], q[j], loose)) { ok = false; break }
            if (ok) return if (i == 0 && q.length == name.length) 0 else if (i == 0) 1 else 2
        }
        return null
    }
}

internal fun likeEscape(s: String) = s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
