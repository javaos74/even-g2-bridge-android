plugins {
    id("com.android.library")
}

android {
    namespace = "com.charles.g2bridge.core"
    compileSdk = 36

    defaultConfig {
        minSdk = 29
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    // 모듈이 BridgeContext.lifecycleOwner(LifecycleService)를 쓰므로 api로 노출
    api("androidx.lifecycle:lifecycle-service:2.11.1")
    // NanoWSD: 같은 포트에서 HTTP와 WebSocket. 모듈에는 노출하지 않는다 (Request/Reply로 감쌈)
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    implementation("org.nanohttpd:nanohttpd-websocket:2.3.1")
}
