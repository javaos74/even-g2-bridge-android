package com.charles.g2bridge

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.charles.g2bridge.core.Bridge
import com.charles.g2bridge.core.BridgeModule
import com.charles.g2bridge.core.BridgeService
import com.charles.g2bridge.core.ModulePanel
import com.charles.g2bridge.core.ModuleStatus
import com.charles.g2bridge.core.Prefs

/**
 * 브릿지 관리 화면: 서비스 시작/정지, 토큰, 모듈별 켜기·권한·상태, 모듈 전용 화면(ModulePanel).
 * 모듈 카드는 Bridge.modules에서 자동으로 만든다. (의존성을 줄이려고 XML/Compose 없이 코드로 만든다)
 */
class MainActivity : Activity() {

    private class Card(
        val module: BridgeModule,
        val toggle: Switch,
        val status: TextView,
        /** 목록 카드에만 있음. 미리보기 위 겹친 바에서는 상태 글자를 눌러 권한을 요청한다 */
        val permButton: Button?,
        val panel: ModulePanel?,
        /** true면 상태를 미리보기 위(어두운 바탕)에 표시 */
        val overlay: Boolean = false,
    )

    private lateinit var serviceStatus: TextView
    private lateinit var startBtn: Button
    private lateinit var stopBtn: Button
    private lateinit var tokenView: TextView
    private val cards = mutableListOf<Card>()
    /** 모듈 id → 모듈 전용 화면 (시작/정지 버튼 아래에 표시) */
    private val panels = mutableMapOf<String, ModulePanel>()
    /** 권한 요청 후 켤 모듈 */
    private var pendingModule: String? = null
    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, REFRESH_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
    }

    override fun onResume() {
        super.onResume()
        handler.post(ticker)
    }

    override fun onPause() {
        handler.removeCallbacks(ticker)
        super.onPause()
    }

    private fun buildUi(): ScrollView {
        val pad = dp(16)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        root.addView(text("G2 Bridge", 22f, bold = true))
        root.addView(text("Even 앱(G2 안경 앱)에 휴대폰 기능을 127.0.0.1:${Bridge.PORT} 로 제공합니다. v${Bridge.version}", 13f, Color.GRAY))

        serviceStatus = text("", 15f).also { root.addView(it, lp(top = 16)) }
        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        startBtn = Button(this).apply { text = "시작"; setOnClickListener { startService() } }
        stopBtn = Button(this).apply { text = "정지"; setOnClickListener { BridgeService.stop(this@MainActivity) } }
        buttons.addView(startBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        buttons.addView(stopBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        root.addView(buttons, lp(top = 8))

        // 모듈 전용 화면(카메라 미리보기 등)은 시작/정지 버튼 바로 아래에 두고,
        // 켜기 스위치와 상태는 그 위에 겹쳐 올린다 (목록 카드는 만들지 않음)
        for (m in Bridge.modules) {
            val panel = m.createPanel(this) ?: continue
            panels[m.id] = panel
            root.addView(buildOverlayPanel(m, panel), lp(top = 12))
        }

        root.addView(text("브릿지 토큰 (각 Even 앱 [설정]에 입력)", 13f, Color.GRAY), lp(top = 20))
        tokenView = text(Prefs.token(this), 26f, bold = true).apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        root.addView(tokenView)
        val tokenButtons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        tokenButtons.addView(Button(this).apply { text = "토큰 복사"; setOnClickListener { copyToken() } },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        tokenButtons.addView(Button(this).apply {
            text = "새 토큰"
            setOnClickListener {
                tokenView.text = Prefs.newToken(this@MainActivity)
                toast("새 토큰을 만들었습니다. 각 Even 앱 설정도 바꿔 주세요.")
            }
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        root.addView(tokenButtons)

        val listed = Bridge.modules.filter { it.id !in panels }
        if (listed.isNotEmpty()) {
            root.addView(text("기능", 18f, bold = true), lp(top = 24))
            for (m in listed) root.addView(buildCard(m), lp(top = 8))
        }

        root.addView(text(
            "· 시작과 카메라 켜기는 이 화면에서 해야 합니다 (Android 정책). 시작 후에는 다른 앱으로 가도 계속 동작합니다.\n" +
                "· 서비스가 꺼지지 않도록 배터리 최적화에서 이 앱을 '제한 없음'으로 두세요.\n" +
                "· 이전 G2 Camera Bridge 앱이 같은 포트(8765)를 쓰고 있으면 정지하거나 삭제하세요.",
            12f, Color.GRAY,
        ), lp(top = 20))
        root.addView(Button(this).apply {
            text = "배터리 최적화 설정 열기"
            setOnClickListener { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }, lp(top = 4))

        return ScrollView(this).apply { addView(root) }
    }

    /** 모듈 화면 위 상단에 [제목 · 상태 ……… 스위치] 바를 겹친다 */
    private fun buildOverlayPanel(m: BridgeModule, panel: ModulePanel): FrameLayout {
        val frame = FrameLayout(this)
        frame.addView(panel.view, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.argb(0x88, 0, 0, 0))
            setPadding(dp(12), dp(2), dp(8), dp(2))
        }
        val status = text("", 14f, Color.WHITE, bold = true).apply {
            // 권한이 없을 때 누르면 권한 요청
            setOnClickListener { if (Bridge.missingPermissions(this@MainActivity, m).isNotEmpty()) enableModule(m) }
        }
        bar.addView(status, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        val toggle = moduleSwitch(m)
        bar.addView(toggle)
        frame.addView(bar, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP))
        cards += Card(m, toggle, status, null, panel, overlay = true)
        return frame
    }

    private fun moduleSwitch(m: BridgeModule) = Switch(this).apply {
        isChecked = Bridge.isEnabled(this@MainActivity, m.id)
        setOnCheckedChangeListener { _, on -> if (on) enableModule(m) else Bridge.disable(this@MainActivity, m.id) }
    }

    private fun buildCard(m: BridgeModule): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.rgb(0xdd, 0xdd, 0xdd))
            }
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(text(m.title, 17f, bold = true), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        val toggle = moduleSwitch(m)
        header.addView(toggle)
        card.addView(header)
        card.addView(text(m.description, 12f, Color.GRAY))
        val status = text("", 14f).also { card.addView(it, lp(top = 6)) }
        val permButton = Button(this).apply {
            text = "권한 허용"
            setOnClickListener { enableModule(m) }
        }
        card.addView(permButton, lp(top = 4))
        cards += Card(m, toggle, status, permButton, panels[m.id])
        return card
    }

    private fun startService() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFY)
        }
        BridgeService.start(this)
    }

    /** 필요한 권한을 받은 뒤 모듈을 켠다 (서비스가 꺼져 있으면 함께 시작) */
    private fun enableModule(m: BridgeModule) {
        val needed = Bridge.missingPermissions(this, m).toMutableList()
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            needed += Manifest.permission.POST_NOTIFICATIONS
        }
        if (needed.isEmpty()) {
            Bridge.enable(this, m.id)
            return
        }
        pendingModule = m.id
        requestPermissions(needed.toTypedArray(), REQ_MODULE)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_MODULE) return
        val m = pendingModule?.let { Bridge.module(it) } ?: return
        pendingModule = null
        val missing = Bridge.missingPermissions(this, m)
        if (missing.isEmpty()) {
            Bridge.enable(this, m.id)
        } else {
            toast("${m.title}: 권한이 필요합니다")
            // 다시 묻지 않음 상태면 앱 설정으로 안내
            if (missing.none { shouldShowRequestPermissionRationale(it) }) {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            }
        }
    }

    private fun refresh() {
        val running = BridgeService.isRunning
        serviceStatus.text = when {
            running -> "● 실행 중 · 127.0.0.1:${Bridge.PORT} · WebSocket ${BridgeService.wsClients}개 연결"
            BridgeService.serverError.isNotEmpty() -> "오류: ${BridgeService.serverError}"
            else -> "정지됨"
        }
        serviceStatus.setTextColor(
            when {
                running -> GREEN
                BridgeService.serverError.isNotEmpty() -> RED
                else -> Color.DKGRAY
            },
        )
        startBtn.isEnabled = !running
        stopBtn.isEnabled = running

        for (c in cards) {
            val enabled = Bridge.isEnabled(this, c.module.id)
            if (c.toggle.isChecked != enabled) {
                // 사용자 조작이 아닌 동기화이므로 리스너를 잠시 떼고 바꾼다
                c.toggle.setOnCheckedChangeListener(null)
                c.toggle.isChecked = enabled
                c.toggle.setOnCheckedChangeListener { _, on ->
                    if (on) enableModule(c.module) else Bridge.disable(this, c.module.id)
                }
            }
            val s = Bridge.status(this, c.module)
            val label = when (s.state) {
                ModuleStatus.State.RUNNING -> "● 실행 중" + if (s.message.isNotEmpty()) " · ${s.message}" else ""
                ModuleStatus.State.STARTING -> "시작하는 중…"
                ModuleStatus.State.STOPPED -> s.message.ifEmpty { "정지됨" }
                ModuleStatus.State.ERROR -> "오류: ${s.message}"
            }
            val needsPerm = enabled && Bridge.missingPermissions(this, c.module).isNotEmpty()
            c.status.text = if (c.overlay) "${c.module.title} · $label" + (if (needsPerm) " (눌러서 허용)" else "") else label
            c.status.setTextColor(
                when (s.state) {
                    ModuleStatus.State.RUNNING -> if (c.overlay) LIGHT_GREEN else GREEN
                    ModuleStatus.State.ERROR -> if (c.overlay) LIGHT_RED else RED
                    else -> if (c.overlay) Color.WHITE else Color.DKGRAY
                },
            )
            c.permButton?.visibility = if (needsPerm) android.view.View.VISIBLE else android.view.View.GONE
            c.panel?.refresh()
        }
    }

    private fun copyToken() {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("bridge token", tokenView.text))
        toast("토큰을 복사했습니다")
    }

    private fun text(s: String, size: Float, color: Int = Color.BLACK, bold: Boolean = false) = TextView(this).apply {
        text = s
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun lp(top: Int = 0) = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(top) }
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    companion object {
        private const val REQ_MODULE = 1
        private const val REQ_NOTIFY = 2
        /** 카메라 미리보기 프레임 주기(200ms)에 맞춤 */
        private const val REFRESH_MS = 200L
        private val GREEN = Color.rgb(0x1b, 0x8a, 0x3a)
        private val RED = Color.rgb(0xc0, 0x39, 0x2b)
        /** 어두운 미리보기 위에서 읽히는 색 */
        private val LIGHT_GREEN = Color.rgb(0x6e, 0xe7, 0x8c)
        private val LIGHT_RED = Color.rgb(0xff, 0x8a, 0x80)
    }
}
