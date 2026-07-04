package dev.jsketi.adaptiverouting.data.log

import java.io.File

/**
 * 진단 로그 write·flush·회전·샘플링의 **Android 무관 순수 코어** (지침 §1·§4).
 *
 * [DiagLogger] 는 HandlerThread(Android)에서 이벤트를 받아 이 코어에 위임한다. 코어는 안드로이드 API 0이라
 * 순수 JVM 에서 유닛 테스트로 회전·4:1 샘플링·ERROR 즉시 flush 경로를 검증할 수 있다([DiagWriteCoreTest]).
 *
 * ## 스레드
 * 스레드 안전하지 않다. [DiagLogger] 전용 단일 스레드에서만 호출된다(직렬화 보장). 재사용 [StringBuilder]·
 * 카운터·dirty 플래그가 그 스레드에 confine 된다.
 *
 * @param dir      로그 디렉터리.
 * @param maxBytes/maxFiles 회전 파라미터.
 * @param keepEvery SAMPLE 스로틀(기본 4 → 2초마다 1건).
 */
internal class DiagWriteCore(
    dir: File,
    maxBytes: Long = 5L * 1024 * 1024,
    maxFiles: Int = 6,
    keepEvery: Int = 4,
) {
    private val file = RotatingJsonlFile(dir, maxBytes, maxFiles)
    private val sb = StringBuilder(512)
    private val throttle = SampleThrottle(keepEvery)
    private var dirtySinceFlush = false

    /**
     * 일반 이벤트 1건 write. ERROR 카테고리면 즉시 flush(지침 §1).
     * @return 이번 호출에서 flush 가 일어났으면 true.
     */
    fun write(ev: DiagEvent): Boolean {
        serializeAndWrite(ev)
        if (ev.cat == DiagCategory.ERROR) {
            file.flush()
            dirtySinceFlush = false
            return true
        }
        return false
    }

    /**
     * SAMPLE 배치(한 tick의 경로들) write — tick 단위 4:1 스로틀(verbose OFF). verbose ON 이면 전부.
     * @return 실제로 기록된 이벤트 수(0=이번 tick drop).
     */
    fun writeSampleBatch(batch: List<DiagEvent>, verbose: Boolean): Int {
        if (!throttle.shouldKeep(verbose)) return 0
        for (ev in batch) serializeAndWrite(ev)
        return batch.size
    }

    /** 주기 flush(호출부 5s 타이머). dirty 일 때만 실제 flush. */
    fun periodicFlush() {
        if (dirtySinceFlush) {
            file.flush()
            dirtySinceFlush = false
        }
    }

    fun flush() {
        file.flush()
        dirtySinceFlush = false
    }

    fun close() = file.close()

    fun logFiles(): List<File> = file.logFiles()
    fun totalBytes(): Long = file.totalBytes()

    private fun serializeAndWrite(ev: DiagEvent) {
        sb.setLength(0)
        // 공통 3필드(ts,cat,level) + 카테고리별 필드.
        val all = ArrayList<Pair<String, Any?>>(ev.fields.size + 3)
        all.add("ts" to ev.ts)
        all.add("cat" to ev.cat.name)
        all.add("level" to ev.level.name)
        all.addAll(ev.fields)
        JsonlWriter.writeObject(sb, all)
        file.writeLine(sb.toString())
        dirtySinceFlush = true
    }

    // 테스트 관찰용.
    internal fun dirtyForTest(): Boolean = dirtySinceFlush
}
