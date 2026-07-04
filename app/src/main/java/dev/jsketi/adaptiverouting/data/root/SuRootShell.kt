package dev.jsketi.adaptiverouting.data.root

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.Writer

/**
 * 영속 su 세션 기반 RootShell 실구현 (산출물 A §7.7).
 *
 * ## 설계 (§7.7)
 *  - **영속 su 세션 1개**: `Runtime.exec("su")` 로 프로세스를 띄우고 stdin/stdout 스트림을 유지한다.
 *    매 명령 su 포크 비용(수십~수백 ms)을 제거 — 전환 지연 예산의 지배 항 제거(§7.7).
 *  - **sentinel**: 명령마다 `echo __RC_<nonce>_$?` 를 붙여([Sentinel.wrap]) 출력 경계·종료코드를 파싱.
 *  - **직렬 명령 큐**: [Mutex] 로 한 번에 하나만 실행(§7.7 직렬 큐).
 *  - **명령별 타임아웃 2s**: 초과 시 세션 재생성(§7.7). 재생성 실패 시 available=false.
 *  - **available: StateFlow**: su 획득 실패/철회 → false → 앱 모니터 전용 모드(F6, §7.7).
 *
 * ## 라이브러리 미사용 근거 (지침 §제약)
 * libsu 등 외부 라이브러리를 쓰지 않고 [Process] 를 직접 관리한다 — 의존성 최소화. libsu 가 제공하는
 * 편의(세션 풀·콜백)는 본 앱의 단순 직렬 사용 패턴(전환·reconcile 명령만)에 과하고, 셸 문자열은
 * [RouteCommands] 화이트리스트로 이미 통제되므로 직접 관리가 위험도 대비 이득이 크다.
 *
 * ## I/O 스레드 (지침 §3)
 * exec 는 blocking read/write 를 [Dispatchers.IO] 로 감싼다 — 호출부(RouteSwitcher)가 IO 디스패처에서
 * 도는 것과 별개로, 셸 I/O 자체를 FSM confined 스레드에 절대 얹지 않는다.
 *
 * @param suCommand su 실행 명령(테스트·기기 편차 대비 주입 가능, 기본 "su").
 */
class SuRootShell(
    private val suCommand: String = "su",
) : RootShell {

    private val mutex = Mutex()   // 직렬 명령 큐(§7.7)
    private var session: Session? = null
    private var nonceSeq = 0L

    private val _available = MutableStateFlow(false)
    override val available: StateFlow<Boolean> = _available.asStateFlow()

    override suspend fun exec(cmd: String, timeoutMs: Long): ShellResult = mutex.withLock {
        withContext(Dispatchers.IO) {
            val s = ensureSession()
                ?: return@withContext ShellResult("", -1, sessionError = true)
            val nonce = nonceSeq++
            try {
                withTimeout(timeoutMs) { s.run(cmd, nonce) }
            } catch (e: TimeoutCancellationException) {
                // 타임아웃 → 세션 손상 가정, 재생성(§7.7). 이번 명령은 timedOut 으로 실패 반환.
                Log.w(TAG, "명령 타임아웃(${timeoutMs}ms) → 세션 재생성: $cmd")
                recreateSession()
                ShellResult("", -1, timedOut = true)
            } catch (t: Throwable) {
                // 스트림 파손(세션 사망) → available=false, 재생성 시도(다음 exec 에서).
                Log.w(TAG, "세션 오류 → 파기: ${t.javaClass.simpleName}: ${t.message}")
                destroySession()
                ShellResult("", -1, sessionError = true)
            }
        }
    }

    override fun close() {
        destroySession()
    }

    /** 세션이 없거나 죽었으면 생성 시도. 성공 시 available=true. 실패 시 null + available=false. */
    private fun ensureSession(): Session? {
        session?.let { if (it.alive) return it }
        return try {
            val proc = ProcessBuilder(suCommand)
                .redirectErrorStream(true)   // stderr 를 stdout 으로 합쳐 sentinel 경계에 포함
                .start()
            val s = Session(proc)
            session = s
            _available.value = true
            Log.i(TAG, "su 세션 생성 성공")
            s
        } catch (t: Throwable) {
            _available.value = false
            Log.w(TAG, "su 세션 생성 실패(모니터 전용 모드 F6): ${t.message}")
            null
        }
    }

    private fun recreateSession() {
        destroySession()
        ensureSession()
    }

    private fun destroySession() {
        session?.close()
        session = null
        _available.value = false
    }

    /**
     * 영속 su 프로세스 1개를 감싼 세션. stdin 에 명령+sentinel 을 쓰고 stdout 을 sentinel 까지 읽어
     * [ShellResult] 로 만든다([Sentinel] 프로토콜). blocking I/O — 호출부가 IO 디스패처에서 실행.
     */
    private class Session(private val process: Process) {
        private val stdin: Writer = OutputStreamWriter(process.outputStream)
        private val stdout: BufferedReader = BufferedReader(InputStreamReader(process.inputStream))

        val alive: Boolean get() = process.isAlive

        /** 명령 실행 + sentinel 까지 stdout 읽기(§7.7). 마커 이전 줄이 본문, 마커 값이 RC. */
        fun run(cmd: String, nonce: Long): ShellResult {
            stdin.write(Sentinel.wrap(cmd, nonce))
            stdin.write("\n")
            stdin.flush()
            val body = StringBuilder()
            while (true) {
                val line = stdout.readLine() ?: return ShellResult(body.toString(), -1, sessionError = true)
                if (Sentinel.isMarker(line, nonce)) {
                    val rc = Sentinel.parseExitCode(line, nonce)
                    return ShellResult(body.toString(), rc)
                }
                if (body.isNotEmpty()) body.append('\n')
                body.append(line)
            }
        }

        fun close() {
            runCatching { stdin.write("exit\n"); stdin.flush() }
            runCatching { stdin.close() }
            runCatching { stdout.close() }
            runCatching { process.destroy() }
        }
    }

    companion object {
        private const val TAG = "SuRootShell"
    }
}
