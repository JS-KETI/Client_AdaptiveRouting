package dev.jsketi.adaptiverouting.data.log

import android.os.Handler
import android.os.HandlerThread
import android.os.Message
import android.util.Log
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 파일 기반 구조화 진단 로거 (지침 §1 ★핵심).
 *
 * 앱 오류 디버깅을 위해 오류 시점 전후의 **실측 타임라인**·상태 전이·오류 스택을 JSONL 로 남긴다.
 * 핫루프(0.5s tick) 전 메서드 계측 대신 구조화 로깅으로 동등 이상 정보를 확보한다(지침 목적).
 *
 * ## 성능 가드 (지침 §1)
 *  - **전용 단일 스레드**([HandlerThread]) + [RotatingJsonlFile](BufferedWriter). 호출 스레드(핫패스)는
 *    이벤트를 메시지 큐에 넣기만 하고 즉시 반환한다 — 직렬화·파일 write 는 로거 스레드가 수행.
 *  - 직렬화 객체 최소화: [DiagEvent.fields] 를 [StringBuilder](재사용)로 수동 JSON 화([JsonlWriter]).
 *    외부 JSON 라이브러리 미사용(지침 §제약).
 *  - **5s 주기 flush** + **ERROR 즉시 flush**. 평시 write 는 버퍼에만 모아 syscall 을 줄인다.
 *  - **verbose 샘플링**: 평시 SAMPLE 은 4 tick당 1건(2초마다), verbose ON 이면 매 tick. 카운터는
 *    로거 스레드에서만 갱신(스레드 안전).
 *
 * ## 회전 (지침 §1)
 * 파일당 5MB·최대 6개(총 ~30MB), `filesDir/diag/diag-<idx>.jsonl` 순환, 시작 시 이어쓰기([RotatingJsonlFile]).
 *
 * ## 크래시 핸들러 (지침 §1)
 * [installCrashHandler] 로 [Thread.setDefaultUncaughtExceptionHandler] 등록 —
 * 기존 핸들러를 체이닝(기록+flush 후 기존 핸들러 호출)해 시스템 크래시 대화상자를 유지한다.
 *
 * ## :estimator 불수정 (지침 §1)
 * 계측은 전부 app 계층에서 한다. 어댑터가 매 tick 입출력을 이미 보므로 estimator 를 건드리지 않는다.
 *
 * @param dir       로그 디렉터리(서비스에서 `File(filesDir, "diag")` 주입).
 * @param verbose   verbose 초기값(기본 false). 런타임 변경은 [setVerbose].
 * @param nowMs     벽시계(테스트 주입).
 * @param maxBytes/maxFiles 회전 파라미터(테스트 축소 주입 가능).
 */
class DiagLogger(
    private val dir: File,
    verbose: Boolean = false,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val maxBytes: Long = 5L * 1024 * 1024,
    private val maxFiles: Int = 6,
) {
    // verbose 는 임의 스레드(UI 토글)에서 읽고 쓰므로 @Volatile. 실제 샘플링 판정은 로거 스레드에서만.
    @Volatile private var verbose: Boolean = verbose

    private val started = AtomicBoolean(false)
    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    // write·flush·회전·샘플링 순수 코어(로거 스레드에서만 접근 — 스레드 confine). null=파일 오픈 전/후.
    private var core: DiagWriteCore? = null

    /** 로거 스레드 기동 + 파일 오픈 + 주기 flush 예약. 멱등(이미 시작이면 무시). */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        val t = HandlerThread("DiagLogger").apply { start() }
        thread = t
        val h = Handler(t.looper) { msg -> handleMessage(msg); true }
        handler = h
        // 파일 오픈은 로거 스레드에서(FileWriter 생성 I/O 를 호출 스레드에 얹지 않음).
        h.post {
            runCatching { core = DiagWriteCore(dir, maxBytes, maxFiles, SAMPLE_KEEP_EVERY) }
                .onFailure { Log.e(TAG, "로그 파일 오픈 실패: ${it.message}") }
        }
        scheduleFlush()
        Log.i(TAG, "started dir=${dir.absolutePath} verbose=$verbose")
    }

    /** flush 후 스레드 종료. 서비스 종료 시 호출. */
    fun stop() {
        if (!started.compareAndSet(true, false)) return
        val h = handler
        val t = thread
        handler = null
        thread = null
        h?.post {
            runCatching { core?.close() }
            core = null
        }
        // 큐에 쌓인 이벤트가 처리·flush 되도록 안전 종료.
        t?.quitSafely()
        Log.i(TAG, "stopped")
    }

    /** verbose 토글(UI/DetectionState). ON → 매 tick SAMPLE + SHELL stdout 전문. */
    fun setVerbose(v: Boolean) {
        verbose = v
    }

    /** 현재 로그 총 바이트(UI 사용량 표시). 파일 시스템 조회이므로 임의 스레드에서 호출 가능. */
    fun currentSizeBytes(): Long =
        runCatching { RotatingJsonlFileSize.totalBytes(dir) }.getOrDefault(0L)

    /** 현재 로그 파일 목록(내보내기용). flush 를 먼저 하려면 [flushBlocking] 을 호출부가 선행. */
    fun logFiles(): List<File> = RotatingJsonlFileSize.logFiles(dir)

    /**
     * 즉시 flush 후 완료를 대기(내보내기 직전 호출 — zip 전에 버퍼를 파일에 반영, 지침 §3).
     * 로거 스레드에 flush 작업을 넣고 [timeoutMs] 까지 블로킹 대기한다.
     */
    fun flushBlocking(timeoutMs: Long = 2_000L) {
        val h = handler ?: return
        val latch = java.util.concurrent.CountDownLatch(1)
        h.post {
            runCatching { core?.flush() }
            latch.countDown()
        }
        runCatching { latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS) }
    }

    // ────────────────────────── 카테고리별 기록 API ──────────────────────────

    /** 임의 이벤트 기록(카테고리별 헬퍼가 내부적으로 사용). ERROR 는 즉시 flush. */
    fun log(cat: DiagCategory, level: DiagLevel, fields: List<Pair<String, Any?>>) {
        enqueue(DiagEvent(nowMs(), cat, level, fields))
    }

    /**
     * SAMPLE 배치 기록(한 tick의 여러 경로를 **한 샘플링 단위**로, 지침 §1).
     *
     * verbose OFF 면 4 tick당 1건(2초마다 1건)만 남긴다. 스로틀은 **tick 단위**로 판정하므로 한 tick의 모든
     * 경로(WiFi+셀)를 함께 남기거나 함께 버린다 — 경로별로 개별 판정하면 두 경로가 엇갈려 짝이 안 맞는다.
     * 판정은 로거 스레드에서 카운터로 수행(스레드 안전). verbose ON 이면 매 tick 전부 기록.
     *
     * @param perPathFields tick 내 경로별 필드 목록(보통 [WiFi, 셀] 2건).
     */
    fun logSampleTick(perPathFields: List<List<Pair<String, Any?>>>) {
        if (perPathFields.isEmpty()) return
        val ts = nowMs()
        val batch = perPathFields.map { DiagEvent(ts, DiagCategory.SAMPLE, DiagLevel.DEBUG, it) }
        enqueueSampleBatch(batch)
    }

    /** ERROR 기록 + 즉시 flush. message + 스택트레이스. */
    fun logError(message: String, throwable: Throwable?, extra: List<Pair<String, Any?>> = emptyList()) {
        val fields = buildList {
            add("message" to message)
            if (throwable != null) {
                add("exception" to throwable.javaClass.name)
                add("stack" to stackTraceString(throwable))
            }
            addAll(extra)
        }
        enqueue(DiagEvent(nowMs(), DiagCategory.ERROR, DiagLevel.ERROR, fields))
    }

    // ────────────────────────── 크래시 핸들러 ──────────────────────────

    /**
     * [Thread.setDefaultUncaughtExceptionHandler] 등록(지침 §1). 기존 핸들러를 체이닝한다 —
     * 예외를 ERROR 로 기록·flush 한 뒤 기존 핸들러(시스템 크래시 대화상자)를 호출한다.
     * 앱 프로세스당 1회(서비스 onCreate) 호출 권장.
     */
    fun installCrashHandler() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        // 자기 자신 재등록 방지(멱등).
        if (prev is ChainingHandler) return
        Thread.setDefaultUncaughtExceptionHandler(ChainingHandler(prev))
    }

    private inner class ChainingHandler(
        private val next: Thread.UncaughtExceptionHandler?,
    ) : Thread.UncaughtExceptionHandler {
        override fun uncaughtException(t: Thread, e: Throwable) {
            runCatching {
                logError("uncaughtException thread=${t.name}", e, listOf("fatal" to true))
                flushBlocking(1_500L)   // 프로세스 사망 전 확실히 디스크 반영.
            }
            // 기존 핸들러 체이닝(시스템 크래시 처리 유지). 없으면 프로세스 종료.
            next?.uncaughtException(t, e)
                ?: run { android.os.Process.killProcess(android.os.Process.myPid()); System.exit(10) }
        }
    }

    // ────────────────────────── 내부: 큐잉·직렬화 ──────────────────────────

    private fun enqueue(ev: DiagEvent) {
        val h = handler ?: return   // 미시작 시 조용히 드롭(로깅은 부가 기능 — 절대 크래시 금지).
        h.obtainMessage(MSG_EVENT, ev).sendToTarget()
    }

    private fun enqueueSampleBatch(batch: List<DiagEvent>) {
        val h = handler ?: return
        h.obtainMessage(MSG_SAMPLE, batch).sendToTarget()
    }

    private fun scheduleFlush() {
        handler?.sendEmptyMessageDelayed(MSG_FLUSH, FLUSH_INTERVAL_MS)
    }

    /** 로거 스레드 메시지 처리 — write·flush·회전·샘플링은 전부 순수 코어([DiagWriteCore])에 위임. */
    private fun handleMessage(msg: Message) {
        val c = core
        when (msg.what) {
            MSG_EVENT -> if (c != null) runCatching { c.write(msg.obj as DiagEvent) }.onFailure { logWriteFail(it) }
            MSG_SAMPLE -> if (c != null) {
                @Suppress("UNCHECKED_CAST")
                val batch = msg.obj as List<DiagEvent>
                runCatching { c.writeSampleBatch(batch, verbose) }.onFailure { logWriteFail(it) }
            }
            MSG_FLUSH -> {
                runCatching { c?.periodicFlush() }
                scheduleFlush()   // 다음 주기 재예약(started 인 동안).
            }
        }
    }

    private fun logWriteFail(t: Throwable) {
        Log.w(TAG, "write 실패: ${t.message}")
    }

    companion object {
        private const val TAG = "DiagLogger"
        private const val MSG_EVENT = 1
        private const val MSG_SAMPLE = 2
        private const val MSG_FLUSH = 3
        private const val FLUSH_INTERVAL_MS = 5_000L   // 지침 §1: 5s 주기 flush
        private const val SAMPLE_KEEP_EVERY = 4        // 지침 §1: 평시 4 tick당 1건(2초마다)

        /** 예외 스택트레이스를 문자열로(개행 포함 — JsonlWriter 가 이스케이프). */
        fun stackTraceString(t: Throwable): String {
            val sw = java.io.StringWriter()
            t.printStackTrace(java.io.PrintWriter(sw))
            return sw.toString()
        }
    }
}

/**
 * 로거 스레드에 접근하지 않고 파일 시스템만으로 크기·목록을 조회하는 헬퍼(UI/내보내기용).
 * [RotatingJsonlFile] 과 동일한 명명 규칙(diag-*.jsonl)을 공유한다.
 */
internal object RotatingJsonlFileSize {
    fun logFiles(dir: File): List<File> =
        dir.listFiles { f -> f.isFile && f.name.startsWith("diag-") && f.name.endsWith(".jsonl") }
            ?.sortedBy { it.name.removePrefix("diag-").removeSuffix(".jsonl").toIntOrNull() ?: Int.MAX_VALUE }
            .orEmpty()

    fun totalBytes(dir: File): Long = logFiles(dir).sumOf { it.length() }
}
