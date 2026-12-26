plugins {
    java
    application
}

group = "com.filemanager"
version = "0.0.1-SNAPSHOT"

// 2026년 기준 최신 LTS(25). JDK가 없으면 foojay 플러그인이 자동 다운로드한다.
java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(25))
    }
}

repositories {
    mavenCentral()
}

dependencies {
    // netty-all 대신 실제 사용하는 모듈만 명시 (codec-http가 buffer/common/codec를 전이 의존)
    implementation("io.netty:netty-codec-http:4.2.22.Final")
    implementation("io.netty:netty-transport:4.2.22.Final")
}

application {
    mainClass.set("com.filemanager.FileManagerApplication")
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
}

tasks.withType<Jar>().configureEach {
    archiveBaseName.set("filemanager")
}
