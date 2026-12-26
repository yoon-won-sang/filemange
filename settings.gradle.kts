plugins {
    // 로컬에 없는 JDK(25)를 자동으로 다운로드할 수 있게 해주는 Gradle 공식 권장 플러그인
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "filemanager"
