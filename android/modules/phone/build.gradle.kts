plugins {
    id("com.android.library")
}

android {
    namespace = "com.charles.g2bridge.phone"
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
    implementation(project(":core"))
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
