package com.charles.g2bridge.core

import android.content.Context
import android.content.SharedPreferences
import androidx.lifecycle.LifecycleOwner
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

/** 모듈이 start()에서 받는 실행 환경 */
class BridgeContext(
    val app: Context,
    /** BridgeService의 수명 (CameraX bindToLifecycle 등에 사용) */
    val lifecycleOwner: LifecycleOwner,
    val events: EventBus,
) {
    /** 모듈 전용 설정 저장소 */
    fun prefs(moduleId: String): SharedPreferences = Prefs.module(app, moduleId)
}

/** 모듈 → WebSocket 구독자로 이벤트 전달. 토픽은 "<모듈id>.<이름>" (예: "media.state") */
class EventBus {
    fun interface Listener {
        fun onEvent(topic: String, data: JSONObject)
    }

    private val listeners = CopyOnWriteArrayList<Listener>()

    fun subscribe(l: Listener) {
        listeners.add(l)
    }

    fun unsubscribe(l: Listener) {
        listeners.remove(l)
    }

    fun publish(topic: String, data: JSONObject) {
        for (l in listeners) l.onEvent(topic, data)
    }
}
