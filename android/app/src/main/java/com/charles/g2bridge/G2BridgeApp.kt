package com.charles.g2bridge

import android.app.Application
import com.charles.g2bridge.camera.CameraModule
import com.charles.g2bridge.core.Bridge
import com.charles.g2bridge.phone.PhoneModule

class G2BridgeApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // 기능 모듈 등록. 새 모듈은 app/build.gradle.kts 의존성과 여기 목록에 추가한다.
        Bridge.install(
            modules = listOf(
                CameraModule(),
                PhoneModule(),
            ),
            version = BuildConfig.VERSION_NAME,
        )
    }
}
