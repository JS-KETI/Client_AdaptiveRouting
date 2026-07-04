package dev.jsketi.adaptiverouting.data.log

import dev.jsketi.adaptiverouting.data.root.RootShell
import dev.jsketi.adaptiverouting.data.root.ShellResult
import kotlinx.coroutines.flow.StateFlow

/**
 * [RootShell] 데코레이터 — SHELL 진단 로깅 (지침 §1·§2, 침습 최소).
 *
 * [SuRootShell] 자체를 수정하지 않고 감싸서 매 [exec] 의 cmd/rc/durationMs/stdout(절단)/timedOut/sessionError 를
 * [DiagLogger] 에 SHELL 카테고리로 남긴다. RootShell 인터페이스 계약(available/close)은 그대로 위임한다.
 *
 * ## stdout 절단 (지침 §1)
 * 평시엔 stdout 2KB 절단, verbose ON 이면 전문. verbose 판정은 [verbose] 공급자로 런타임 조회한다.
 *
 * @param delegate 실제 셸([SuRootShell]).
 * @param logger   진단 로거.
 * @param verbose  verbose 여부 공급자(DetectionState 토글).
 */
class LoggingRootShell(
    private val delegate: RootShell,
    private val logger: DiagLogger,
    private val verbose: () -> Boolean,
) : RootShell {

    override val available: StateFlow<Boolean> get() = delegate.available

    override suspend fun exec(cmd: String, timeoutMs: Long): ShellResult {
        val start = System.currentTimeMillis()
        val result = delegate.exec(cmd, timeoutMs)
        val durationMs = System.currentTimeMillis() - start
        // SHELL 로깅(핫패스 아님 — 전환/reconcile 시에만). 실패해도 셸 동작에 영향 없게 방어.
        runCatching {
            val stdout = if (verbose()) result.stdout else truncate(result.stdout, STDOUT_LIMIT)
            val level = when {
                result.sessionError -> DiagLevel.ERROR
                result.timedOut || !result.ok -> DiagLevel.WARN
                else -> DiagLevel.INFO
            }
            logger.log(
                DiagCategory.SHELL, level,
                listOf(
                    "cmd" to cmd,
                    "rc" to result.exitCode,
                    "durationMs" to durationMs,
                    "stdout" to stdout,
                    "timedOut" to result.timedOut,
                    "sessionError" to result.sessionError,
                ),
            )
        }
        return result
    }

    override fun close() = delegate.close()

    private fun truncate(s: String, limit: Int): String =
        if (s.length <= limit) s else s.substring(0, limit) + "…(${s.length - limit}자 절단)"

    companion object {
        private const val STDOUT_LIMIT = 2048   // 지침 §1: 평시 stdout 2KB 절단
    }
}
