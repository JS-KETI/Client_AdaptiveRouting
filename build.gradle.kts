// 최상위 빌드 파일 — 하위 모듈에서 공통 사용할 플러그인을 apply false로 선언
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.jvm) apply false
}
