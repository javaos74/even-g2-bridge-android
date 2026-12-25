package com.charles.g2bridge.camera

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import com.charles.g2bridge.core.ModulePanel

/** 브릿지 앱 화면의 카메라 카드: 캡처 프레임 미리보기 + 하단에 겹친 줌 슬라이더 */
internal class CameraPanel(private val activity: Activity, private val module: CameraModule) : ModulePanel {

    private val preview = ImageView(activity).apply {
        adjustViewBounds = true
        setBackgroundColor(Color.BLACK)
        minimumHeight = dp(160)
    }
    private val zoomBar = SeekBar(activity).apply {
        max = 100
        progress = (module.zoom(activity) * 100).toInt()
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                if (fromUser) module.setZoom(activity, p / 100f)
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })
    }
    private val zoomLabel = label("1.0×").apply {
        minWidth = dp(48)
        gravity = Gravity.END
    }

    override val view: View = FrameLayout(activity).apply {
        addView(preview, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.argb(0x88, 0, 0, 0))
            setPadding(dp(12), dp(4), dp(12), dp(4))
            addView(label("−", 22f).apply { setPadding(dp(6), 0, dp(6), 0); setOnClickListener { step(-10) } })
            addView(zoomBar, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(label("+", 22f).apply { setPadding(dp(6), 0, dp(6), 0); setOnClickListener { step(10) } })
            addView(zoomLabel)
        }
        addView(bar, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
    }

    override fun refresh() {
        val running = module.isRunning
        zoomBar.isEnabled = running
        zoomLabel.text = module.zoomRatio?.let { String.format("%.1f×", it) } ?: ""
        val bmp = FrameStore.snapshot()
        if (running && bmp != null) preview.setImageBitmap(bmp) else preview.setImageDrawable(null)
    }

    private fun step(delta: Int) {
        if (!zoomBar.isEnabled) return
        zoomBar.progress = (zoomBar.progress + delta).coerceIn(0, 100)
        module.setZoom(activity, zoomBar.progress / 100f)
    }

    private fun label(s: String, size: Float = 14f) = TextView(activity).apply {
        text = s
        textSize = size
        setTextColor(Color.WHITE)
        setTypeface(typeface, Typeface.BOLD)
    }

    private fun dp(v: Int) = (v * activity.resources.displayMetrics.density).toInt()
}
