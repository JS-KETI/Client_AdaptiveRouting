package dev.jsketi.adaptiverouting.estimator

/**
 * :estimator 모듈 마커. Phase 2에서 산출물 B의 Kalman-CA 파이프라인으로 구현된다.
 * 이 모듈은 안드로이드 의존성 0을 유지해야 하며, 시각은 항상 인자로 주입한다(산출물 A §5).
 */
class Estimator {
    /** Phase 0 스캐폴드 표식 — 모듈이 정상 링크되는지 확인하는 용도. */
    fun placeholder(): String = "estimator-core"
}
