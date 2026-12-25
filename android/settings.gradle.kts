pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}
rootProject.name = "g2-bridge"

// 코어(서버·인증·서비스) + 기능 모듈 + 조립용 앱
include(":core")
include(":modules:camera")
include(":modules:phone")
include(":app")
