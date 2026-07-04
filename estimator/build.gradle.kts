// :estimator — 순수 Kotlin(JVM) 모듈. 안드로이드 의존성 0 (산출물 A §2·§5, 산출물 B §12.2).
// JVM 재생 하니스와 앱이 동일 코드를 공유하므로 android.* / SystemClock / Log 사용 금지.
plugins {
    alias(libs.plugins.java.library)
    alias(libs.plugins.kotlin.jvm)
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(17))
    }
}

dependencies {
    testImplementation(libs.junit.jupiter)
}

// ── 비ASCII 프로젝트 경로("Keti 외주") 대응 (Windows 한정) ──
// Gradle 테스트 워커는 긴 클래스패스를 매니페스트 pathing-jar로 축약해 워커 JVM에 전달하는데,
// 경로에 한글·공백이 있으면 워커의 URLClassLoader가 상대 file: URL 디코딩에 실패해
// ClassNotFoundException이 발생한다(코드 자체는 정상 — ASCII 경로에서는 그대로 통과).
// 프로젝트 경로가 비ASCII일 때만, 이 모듈의 build 디렉터리를 ASCII 임시 경로로 옮겨
// 컴파일 산출물·pathing-jar를 모두 ASCII화한다. ASCII 경로면 이 블록은 무시된다.
run {
    val projectPathAscii = rootDir.absolutePath.all { it.code < 128 }
    if (!projectPathAscii) {
        val tmpRoot = System.getenv("TEMP")?.takeIf { it.isNotBlank() && it.all { c -> c.code < 128 } }
            ?: "C:/Temp"
        // 프로젝트 경로 해시로 서로 다른 체크아웃 간 충돌 방지
        val tag = Integer.toHexString(rootDir.absolutePath.hashCode())
        layout.buildDirectory.set(file("$tmpRoot/adaptive_routing_build/$tag/estimator"))
    }
}

tasks.named<Test>("test") {
    useJUnitPlatform()
    jvmArgs("-Dfile.encoding=UTF-8", "-Dsun.jnu.encoding=UTF-8")
}
