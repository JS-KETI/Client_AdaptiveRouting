package dev.jsketi.adaptiverouting.data.probe

import android.net.Network
import android.util.Log
import dev.jsketi.adaptiverouting.domain.model.NetworkPath
import dev.jsketi.adaptiverouting.domain.model.ProbeResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

/**
 * 능동 경로 프로브 (산출물 A §4.2 ★ — MoQ RTT 소스 대체).
 *
 * 관찰할 스트림이 없으므로 두 경로 모두에 주기 프로브를 쏜다. warm 핸들에 소켓을 바인딩하면
 * **비활성 경로도 라우팅 무관하게 측정** 가능하다(§4.2 핵심):
 * ```
 * 매 0.5s, 경로별:
 *   sock = DatagramSocket(); network.bindSocket(sock)   # 라우팅 무관 강제 바인딩(MoQ Network.bindSocket 유지)
 *   t0 = now; send(DNS A-query, target=서버[seq%2]); recv(timeout=1000ms)
 *   → ProbeResult(rtt = now-t0)  |  timeout → ProbeResult(timeout=true)
 * ```
 *
 * - 대상 서버 8.8.8.8 / 1.1.1.1 교대(seq%2). DNS 질의는 표준 형식 직접 조립([DnsProbePacket]),
 *   트랜잭션 ID = seq 하위 16비트로 응답 매칭.
 * - 타임아웃 1 s → loss 집계(산출물 B §8). IOException·바인딩 실패는 해당 tick timeout 처리(§4.2).
 * - 프로브 대상 서버는 설정 가능 구조([config]) — 상수 기본값 + 후일 UI 연동.
 * - `probeOnce(path)` 노출: 전환 preflight/verify 대비(산출물 A §7.4).
 *
 * 출력: SharedFlow<ProbeResult>. seq 는 경로별 단조 증가(지연·중복 응답을 seq 로 매칭).
 *
 * @param wifiNetwork WiFi warm 핸들(바인딩 대상).
 * @param cellularNetwork 셀 warm 핸들.
 * @param config 프로브 설정(서버·질의명·주기·타임아웃).
 */
class PathProber(
    private val wifiNetwork: StateFlow<Network?>,
    private val cellularNetwork: StateFlow<Network?>,
    private val config: ProbeConfig = ProbeConfig(),
) {
    private val _results = MutableSharedFlow<ProbeResult>(
        replay = 0,
        extraBufferCapacity = 64,
    )
    /** 프로브 결과 스트림 (산출물 A §3). */
    val results: SharedFlow<ProbeResult> = _results.asSharedFlow()

    private var scope: CoroutineScope? = null

    // 경로별 seq 카운터. 서버 교대(seq%2)·트랜잭션 ID 매칭·응답 매칭에 사용.
    private var wifiSeq = 0L
    private var cellSeq = 0L

    fun start() {
        check(scope == null) { "PathProber already started; call stop() first" }
        // IO 디스패처 — 소켓 blocking recv 를 담는다.
        val s = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = s
        // 경로별 독립 루프(한 경로 실패가 다른 경로를 막지 않게).
        s.launch { probeLoop(NetworkPath.WIFI) }
        s.launch { probeLoop(NetworkPath.CELLULAR) }
        Log.i(TAG, "started — 두 경로 UDP DNS 프로브(${config.intervalMs}ms 주기, 서버=${config.servers})")
    }

    fun stop() {
        scope?.cancel()
        scope = null
        Log.i(TAG, "stopped")
    }

    private suspend fun probeLoop(path: NetworkPath) {
        // 고정 주기(fixed-rate) 루프 (Phase 1 리뷰 P1 — §B1.1 tick 정합).
        // 근거: probeOnce 는 성공 시 수 ms, 타임아웃 시 최대 timeoutMs(1s) 소요한다. 이전 방식
        // (probeOnce 후 항상 delay(intervalMs))은 타임아웃이 연발하면 실효 주기가
        // timeoutMs + intervalMs(≈1.5s)로 늘어나, Estimator RTT 채널의 T=0.5s 가정(§B1.1 판정
        // tick 0.5s, §B3.6 채널 T)을 위반한다 — Kalman 예측 스텝의 Δt 가 실제와 어긋나 v̂/τ 가 왜곡된다.
        // 대신 루프 시작 시각 기준으로 남은 시간만 대기해 tick 경계를 T=intervalMs 에 고정한다.
        // 한 tick 안에 probeOnce 가 끝나지 못하면(예: 타임아웃 ≈ interval) elapsed≥interval 이라
        // delay(0)로 즉시 다음 tick — 뒤처짐을 누적하지 않고 다음 경계에서 재정렬한다.
        while (currentCoroutineContext().isActive) {
            val startMs = System.currentTimeMillis()
            val result = probeOnce(path)
            _results.tryEmit(result)
            val elapsed = System.currentTimeMillis() - startMs
            delay((config.intervalMs - elapsed).coerceAtLeast(0L))
        }
    }

    /**
     * 단발 프로브 (전환 preflight/verify 대비 노출 — 산출물 A §7.4).
     *
     * 핸들 없음/바인딩 실패/IOException/타임아웃 → timeout=true 로 반환(§4.2).
     * seq 는 경로별 카운터를 증가시켜 부여하되, 이 함수 자체는 스트림에 방출하지 않는다
     * (호출자가 필요 시 방출; probeLoop 는 방출). 순수 왕복 측정만 담당.
     */
    suspend fun probeOnce(path: NetworkPath): ProbeResult = withContext(Dispatchers.IO) {
        val seq = nextSeq(path)
        val network = networkFor(path)
        val ts = System.currentTimeMillis()
        if (network == null) {
            // 핸들 없음 — 측정 불가, timeout 으로 집계(경로 사망 판정에 기여, §6.3).
            return@withContext ProbeResult(ts = ts, path = path, seq = seq, rttMs = null, timeout = true)
        }
        val server = config.servers[(seq % config.servers.size).toInt()]
        runProbe(path, network, seq, server)
    }

    /**
     * 비바인딩 단발 프로브 (산출물 A §7.4-5c VERIFY(c) — "비바인딩 소켓").
     *
     * [probeOnce] 는 소켓을 warm 핸들에 바인딩해 **라우팅과 무관하게** 대상 경로를 측정한다(비활성 경로 관측용).
     * 반면 전환 검증(§7.4-5c)은 **현재 커널 라우팅으로 실제 나가는 경로**의 왕복 도달성을 봐야 하므로 바인딩하지
     * 않는다 — 전환이 실제로 반영됐는지(기본 경로가 대상 IF 로 나가는지)를 실측한다. network=null 로 runProbe 호출.
     *
     * @param path 로깅용 경로 태그(측정 자체는 바인딩 없이 현 기본 경로로 나감).
     */
    suspend fun probeUnbound(path: NetworkPath): ProbeResult = withContext(Dispatchers.IO) {
        val seq = nextSeq(path)
        val server = config.servers[(seq % config.servers.size).toInt()]
        runProbe(path, network = null, seq = seq, server = server)
    }

    /**
     * 실제 소켓 왕복 (§4.2 의사코드). 어떤 예외에서도 timeout=true 로 degrade — crash 금지.
     * @param network null 이면 소켓을 바인딩하지 않는다(비바인딩 — 현 커널 라우팅으로 송신, §7.4-5c).
     */
    private fun runProbe(
        path: NetworkPath,
        network: Network?,
        seq: Long,
        server: String,
    ): ProbeResult {
        val ts = System.currentTimeMillis()
        val timeout = ProbeResult(ts = ts, path = path, seq = seq, rttMs = null, timeout = true)
        var socket: DatagramSocket? = null
        return try {
            val serverAddr = InetAddress.getByName(server)   // 리터럴 IP → DNS 조회 없음
            val query = DnsProbePacket.buildQuery(config.qname, seq)
            socket = DatagramSocket()
            // network!=null 이면 warm 핸들에 바인딩(경로 강제, 비활성 경로 관측). null 이면 비바인딩 —
            // 현 커널 라우팅으로 송신(§7.4-5c VERIFY(c) 전환 반영 실측).
            network?.bindSocket(socket)                       // MoQ Network.bindSocket 유지 — 경로 강제
            socket.connect(InetSocketAddress(serverAddr, DNS_PORT))

            val t0 = System.nanoTime()
            val deadlineNs = t0 + config.timeoutMs * 1_000_000L
            socket.send(DatagramPacket(query, query.size))

            // 응답 대기 — 트랜잭션 ID 매칭될 때까지 최대 timeoutMs(총 상한, deadline 재계산).
            // 매칭 안 되는 지연/이전 seq 응답은 스킵하고 남은 예산만큼만 더 기다린다.
            val buf = ByteArray(RECV_BUF)
            val packet = DatagramPacket(buf, buf.size)
            var result: ProbeResult = timeout
            while (true) {
                val remainingMs = ((deadlineNs - System.nanoTime()) / 1_000_000L).toInt()
                if (remainingMs <= 0) break
                socket.soTimeout = remainingMs
                socket.receive(packet)  // SocketTimeoutException 이면 catch 로(→ timeout)
                val parsed = DnsProbePacket.parseResponse(packet.data, packet.length, seq)
                if (parsed.matched) {
                    val rttMs = (System.nanoTime() - t0) / 1_000_000.0
                    if (!parsed.isValidResponse) {
                        // 매칭됐으나 RCODE≠0(SERVFAIL 등) — 왕복은 성공했으므로 RTT 는 유효.
                        Log.d(TAG, "$path seq=$seq rcode=${parsed.rcode} (RTT 유효 처리)")
                    }
                    result = ProbeResult(ts = ts, path = path, seq = seq, rttMs = rttMs, timeout = false)
                    break
                }
                // 매칭 안 됨(지연된 이전 seq 응답 등) — 남은 예산만큼 계속 대기.
            }
            result
        } catch (e: SocketTimeoutException) {
            timeout
        } catch (t: Throwable) {
            // IOException·바인딩 실패(죽은 망 ENONET)·UnknownHost 등 — 해당 tick timeout 처리(§4.2).
            Log.d(TAG, "$path seq=$seq 프로브 실패(timeout 처리): ${t.javaClass.simpleName}: ${t.message}")
            timeout
        } finally {
            runCatching { socket?.close() }
        }
    }

    private fun nextSeq(path: NetworkPath): Long = when (path) {
        NetworkPath.WIFI -> wifiSeq++
        NetworkPath.CELLULAR -> cellSeq++
    }

    private fun networkFor(path: NetworkPath): Network? = when (path) {
        NetworkPath.WIFI -> wifiNetwork.value
        NetworkPath.CELLULAR -> cellularNetwork.value
    }

    companion object {
        private const val TAG = "PathProber"
        private const val DNS_PORT = 53
        private const val RECV_BUF = 512
    }
}

/**
 * 프로브 설정 (산출물 A §4.2 — "설정 가능 구조: 상수 + 후일 UI 연동").
 *
 * @param servers   프로브 대상 리졸버 IP(리터럴). seq%크기 로 교대(§4.2: 8.8.8.8/1.1.1.1).
 * @param qname     DNS A 질의명(§4.2 예: connectivitycheck.gstatic.com).
 * @param intervalMs 프로브 주기(§4.2: 0.5 s).
 * @param timeoutMs 타임아웃(§4.2: 1 s → loss 집계).
 */
data class ProbeConfig(
    val servers: List<String> = listOf("8.8.8.8", "1.1.1.1"),
    val qname: String = "connectivitycheck.gstatic.com",
    val intervalMs: Long = 500L,
    val timeoutMs: Long = 1000L,
)
