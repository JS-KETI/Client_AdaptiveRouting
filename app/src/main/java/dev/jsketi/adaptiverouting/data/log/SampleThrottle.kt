package dev.jsketi.adaptiverouting.data.log

/**
 * SAMPLE tick 스로틀 판정 (지침 §1 verbose 샘플링, 순수 로직 — 유닛 테스트 대상).
 *
 * verbose OFF 면 [keepEvery] tick당 1건만 keep(기본 4 → 2초마다 1건, tick=0.5s). verbose ON 이면 전부 keep.
 * 카운터는 호출자(로거 스레드)가 단일 스레드에서만 접근한다(스레드 안전 가정 없음).
 *
 * DiagLogger 가 이 판정을 위임해 스로틀 규칙을 Android Looper 없이 순수 JVM 에서 검증할 수 있게 한다.
 */
internal class SampleThrottle(private val keepEvery: Int = 4) {
    private var tick = 0

    /**
     * 이번 tick 을 기록할지 판정하고 카운터를 전진시킨다.
     * @param verbose true 면 항상 keep(카운터도 전진 — OFF 복귀 시 위상 일관).
     * @return keep 여부.
     */
    fun shouldKeep(verbose: Boolean): Boolean {
        val keep = verbose || (tick % keepEvery == 0)
        tick++
        return keep
    }

    /** 현재 카운터(테스트 관찰용). */
    fun tickForTest(): Int = tick
}
