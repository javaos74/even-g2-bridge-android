package com.charles.g2bridge.camera

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Matrix
import android.util.Log
import android.util.Size
import android.view.OrientationEventListener
import android.view.Surface
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import com.charles.g2bridge.core.Action
import com.charles.g2bridge.core.BridgeContext
import com.charles.g2bridge.core.BridgeError
import com.charles.g2bridge.core.BridgeModule
import com.charles.g2bridge.core.ModulePanel
import com.charles.g2bridge.core.ModuleStatus
import com.charles.g2bridge.core.Prefs
import com.charles.g2bridge.core.Reply
import com.charles.g2bridge.core.Request
import com.charles.g2bridge.core.Route
import org.json.JSONObject
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * 카메라 모듈: 후면 카메라 최신 프레임을 JPEG로 제공한다.
 *
 *   GET  /v1/camera/frame?maxEdge=1024&q=75&maxBytes=180000   최신 프레임 JPEG (maxEdge 최대 1600)
 *   GET  /v1/camera/status                                     카메라 상태
 *   동작 camera.status, camera.setZoom {linear: 0~1}
 *
 * CameraX ImageAnalysis 1920×1440(지원 안 되면 그보다 작은 가까운 크기), 약 5fps로 최신 1장만 긴 변 1600으로 보관한다.
 * 포그라운드 서비스 camera 타입이 필요하므로 브릿지 앱 화면에서 켜야 한다.
 */
class CameraModule : BridgeModule {

    override val id = "camera"
    override val title = "카메라"
    override val description = "후면 카메라 프레임을 Camera AI 앱에 제공합니다. 실행 중에는 다른 앱이 카메라를 쓸 수 없습니다."
    override val permissions = listOf(Manifest.permission.CAMERA)
    override val foregroundServiceType = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA

    @Volatile private var status: ModuleStatus = ModuleStatus.STOPPED
    private var ctx: BridgeContext? = null
    private var provider: ProcessCameraProvider? = null
    private var analysis: ImageAnalysis? = null
    @Volatile private var camera: Camera? = null
    private var executor: ExecutorService? = null
    private var orientationListener: OrientationEventListener? = null
    @Volatile private var lastFrameAt = 0L

    override fun status() = status

    override fun start(ctx: BridgeContext) {
        this.ctx = ctx
        status = ModuleStatus.STARTING
        val exec = Executors.newSingleThreadExecutor().also { executor = it }
        val future = ProcessCameraProvider.getInstance(ctx.app)
        future.addListener({
            if (this.ctx !== ctx) return@addListener // 그 사이 stop()된 경우
            try {
                val p = future.get()
                provider = p
                val selector = ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    // 1280×960은 지원 목록에 없는 기기가 많아(예: Fold7) "가까운 작은 크기" 규칙으로 960×720까지 떨어진다.
                    // 고화질 프리셋(긴 변 1024)과 글자 읽기를 위해 4:3 중 흔히 지원되는 1920×1440을 요청한다.
                    .setResolutionStrategy(
                        ResolutionStrategy(REQUEST_SIZE, ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER),
                    )
                    .build()
                val ia = ImageAnalysis.Builder()
                    .setResolutionSelector(selector)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setTargetRotation(Surface.ROTATION_0)
                    .build()
                ia.setAnalyzer(exec, ::onFrame)
                analysis = ia
                p.unbindAll()
                camera = p.bindToLifecycle(ctx.lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, ia).also {
                    it.cameraControl.setLinearZoom(zoom(ctx.app))
                }
                Log.i(TAG, "analysis resolution ${ia.resolutionInfo?.resolution} (requested $REQUEST_SIZE)")
                startOrientationTracking(ctx.app, ia)
                status = ModuleStatus.RUNNING
            } catch (e: Exception) {
                Log.e(TAG, "camera start failed", e)
                status = ModuleStatus.error("카메라 시작 실패: ${e.message}")
            }
        }, ctx.app.mainExecutor)
    }

    override fun stop() {
        ctx = null
        camera = null
        orientationListener?.disable()
        orientationListener = null
        analysis?.clearAnalyzer()
        analysis = null
        provider?.unbindAll()
        provider = null
        executor?.shutdown()
        executor = null
        FrameStore.clear()
        status = ModuleStatus.STOPPED
    }

    /** 휴대폰을 가로/세로로 들어도 사진이 바로 서도록 targetRotation을 갱신 */
    private fun startOrientationTracking(context: Context, ia: ImageAnalysis) {
        orientationListener = object : OrientationEventListener(context) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                val rotation = when (orientation) {
                    in 45 until 135 -> Surface.ROTATION_270
                    in 135 until 225 -> Surface.ROTATION_180
                    in 225 until 315 -> Surface.ROTATION_90
                    else -> Surface.ROTATION_0
                }
                if (ia.targetRotation != rotation) ia.targetRotation = rotation
            }
        }.also { if (it.canDetectOrientation()) it.enable() }
    }

    /** 약 5fps로 프레임을 비트맵으로 바꿔 보관 (배터리 절약) */
    private fun onFrame(image: ImageProxy) {
        image.use { img ->
            val now = System.currentTimeMillis()
            if (now - lastFrameAt < FRAME_INTERVAL_MS) return
            lastFrameAt = now
            val bitmap = img.toBitmap()
            val rotation = img.imageInfo.rotationDegrees
            // 카메라가 요청보다 큰 해상도를 주면 보관할 때 긴 변 MAX_STORE_EDGE로 줄인다 (회전과 한 번에 처리)
            val scale = minOf(1f, MAX_STORE_EDGE.toFloat() / maxOf(bitmap.width, bitmap.height))
            val upright = if (rotation == 0 && scale >= 1f) bitmap else {
                val m = Matrix().apply {
                    if (scale < 1f) postScale(scale, scale)
                    postRotate(rotation.toFloat())
                }
                Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, m, true)
            }
            FrameStore.update(upright)
        }
    }

    // ───────────────────────── API ─────────────────────────

    override fun health(): JSONObject = statusJson()

    private fun statusJson(): JSONObject {
        val bmp = FrameStore.snapshot()
        return JSONObject()
            .put("camera", status.state.label)
            .put("width", bmp?.width ?: 0)
            .put("height", bmp?.height ?: 0)
            .put("frameAgeMs", FrameStore.ageMs)
            .put("zoomRatio", zoomRatio?.toDouble() ?: JSONObject.NULL)
    }

    override fun routes() = listOf(
        Route.get("/frame", ::frame),
        Route.get("/status") { Reply.Json(statusJson()) },
    )

    override fun actions() = listOf(
        Action("status", "카메라 상태 (해상도, 프레임 나이, 줌 배율)") { statusJson() },
        Action(
            "setZoom",
            "줌 설정. linear는 0(최소)~1(최대)",
            JSONObject("""{"type":"object","properties":{"linear":{"type":"number","minimum":0,"maximum":1}},"required":["linear"]}"""),
        ) { p ->
            if (!p.has("linear")) throw BridgeError.badRequest("linear가 필요합니다")
            setZoom(ctx?.app ?: throw BridgeError.unavailable("카메라가 꺼져 있습니다"), p.getDouble("linear").toFloat())
            statusJson()
        },
    )

    private fun frame(req: Request): Reply {
        val maxEdge = (req.int("maxEdge") ?: 1024).coerceIn(64, MAX_STORE_EDGE)
        val quality = req.int("q") ?: 75
        val maxBytes = req.int("maxBytes") ?: 0

        // 카메라를 막 켠 직후라면 첫 프레임을 잠깐 기다린다
        val deadline = System.currentTimeMillis() + FIRST_FRAME_WAIT_MS
        while (FrameStore.snapshot() == null && System.currentTimeMillis() < deadline) Thread.sleep(50)

        if (FrameStore.snapshot() == null) {
            throw BridgeError.unavailable("카메라 프레임이 아직 없습니다 (${status.state.label})")
        }
        val age = FrameStore.ageMs
        if (age > STALE_MS) {
            throw BridgeError.unavailable("카메라 프레임이 ${age}ms 동안 갱신되지 않았습니다 (${status.state.label})")
        }
        val f = FrameStore.encode(maxEdge, quality, maxBytes) ?: throw BridgeError.unavailable("프레임 인코딩 실패")
        return Reply.Bytes(
            f.jpeg, "image/jpeg",
            headers = mapOf(
                "X-Frame-Width" to f.width.toString(),
                "X-Frame-Height" to f.height.toString(),
                "X-Frame-Quality" to f.quality.toString(),
                "X-Source-Width" to f.sourceWidth.toString(),
                "X-Source-Height" to f.sourceHeight.toString(),
                "X-Frame-Age-Ms" to f.ageMs.toString(),
            ),
        )
    }

    // ───────────────────────── 줌 (화면과 API 공용) ─────────────────────────

    /** 현재 줌 배율 (예: 1.0, 2.5). 카메라가 꺼져 있으면 null */
    val zoomRatio: Float? get() = camera?.cameraInfo?.zoomState?.value?.zoomRatio

    val isRunning: Boolean get() = status.state == ModuleStatus.State.RUNNING

    /** linear 0(최소)~1(최대). 저장해 두었다가 다음 시작 때도 적용한다 */
    fun setZoom(context: Context, linear: Float) {
        val v = linear.coerceIn(0f, 1f)
        prefs(context).edit().putFloat(KEY_ZOOM, v).apply()
        camera?.cameraControl?.setLinearZoom(v)
    }

    fun zoom(context: Context): Float = prefs(context).getFloat(KEY_ZOOM, 0f)

    private fun prefs(context: Context): SharedPreferences = Prefs.module(context, id)

    override fun createPanel(activity: Activity): ModulePanel = CameraPanel(activity, this)

    companion object {
        private const val TAG = "CameraModule"
        const val FRAME_INTERVAL_MS = 200L
        /** 카메라에 요청하는 분석 해상도 (4:3) */
        private val REQUEST_SIZE = Size(1920, 1440)
        /** 보관 프레임의 긴 변 최대 크기 (= /frame maxEdge 상한) */
        private const val MAX_STORE_EDGE = 1600
        private const val FIRST_FRAME_WAIT_MS = 2500L
        private const val STALE_MS = 3000L
        private const val KEY_ZOOM = "zoom"
    }
}
