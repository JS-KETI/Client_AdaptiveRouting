plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

// ── 비ASCII 프로젝트 경로("Keti 외주") 대응 (Windows 한정, :estimator/build.gradle.kts 와 동일 방어) ──
// Gradle 테스트 워커는 긴 클래스패스를 pathing-jar 로 축약해 워커 JVM 에 전달하는데, 경로에 한글·공백이
// 있으면 워커의 URLClassLoader 가 상대 file: URL 디코딩에 실패해 ClassNotFoundException 이 발생한다
// (코드 정상 — ASCII 경로에서는 통과). 비ASCII 경로일 때만 build 디렉터리를 ASCII 임시 경로로 옮긴다.
run {
    val projectPathAscii = rootDir.absolutePath.all { it.code < 128 }
    if (!projectPathAscii) {
        val tmpRoot = System.getenv("TEMP")?.takeIf { it.isNotBlank() && it.all { c -> c.code < 128 } }
            ?: "C:/Temp"
        val tag = Integer.toHexString(rootDir.absolutePath.hashCode())
        layout.buildDirectory.set(file("$tmpRoot/adaptive_routing_build/$tag/app"))
    }
}

android {
    namespace = "dev.jsketi.adaptiverouting"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.jsketi.adaptiverouting"
        minSdk = 30
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlin {
        jvmToolchain(17)
    }

    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(project(":estimator"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.service)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    debugImplementation(libs.androidx.ui.tooling)

    testImplementation(libs.junit4)
}
