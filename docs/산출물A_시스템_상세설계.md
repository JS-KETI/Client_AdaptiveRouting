# 산출물 A — 시스템 전체 라우팅 앱 상세 설계

> 상태: **설계 초안 (승인 대기)** · 구현 코드 없음(인터페이스 스케치·의사코드·명령 시퀀스만)
> 상위 문서: [라우팅앱_구현플랜.md](../../신호%20품질%20히트맵%20&%20이터넷%20라우터/라우팅앱_구현플랜.md)
> 자매 문서: [산출물B_신호예측_알고리즘_설계.md](산출물B_신호예측_알고리즘_설계.md) — Estimator 내부 알고리즘 (§5에서 참조)
> 확정 사항(플랜 §2): 별도 앱 · 시스템 전체 전환(control-plane) · root(Magisk)/시스템앱 전제 · `bindProcessToNetwork` → 커널 라우팅 전환 교체
>
> **2026-07-21 정정:** §7~§9의 S1(table 900/NAT) 실행부는 실기기 실패로 폐기됐다. 현재 구현과
> 마이그레이션 기준은 [전환실행부_재설계_구현노트.md](전환실행부_재설계_구현노트.md)를 따른다.

---

## 1. 개요·설계 원칙

한 줄 정의: 폰이 이더넷 테더링된 PC의 라우터가 되어, WiFi↔셀룰러 중 더 좋은 망으로 **OS 기본 라우팅 자체**를 자동 전환한다. 앱은 데이터 통로가 아니라 **control-plane**이다.

| 원칙 | 내용 |
|---|---|
| **Fail-open** | 앱의 라우팅 규칙(전용 테이블 900)이 비거나 삭제되면 커널이 다음 규칙(netd 기본)으로 폴스루 → 앱이 죽어도 폰은 stock 동작으로 복귀. 원복은 `ip rule del` 2줄 |
| **선언-조정(reconcile)** | Switcher는 "원하는 상태(DesiredRoute)"를 선언하고, 감시 루프가 실제 커널 상태와의 차이를 지속 조정 — netd 덮어쓰기를 이벤트+주기 양쪽으로 방어 |
| **예측은 가속만** | 판정은 MoQ 검증 규칙(백스톱) + 예측 계층(산출물 B)의 OR — 예측 고장 시에도 기존 검증 동작 유지 |
| **관측 가능성** | 모든 전환·재적용·실패를 Room에 기록, CSV export — 산출물 B §12의 재생 하니스 원료 |
| **재사용 우선** | MoQ의 warm standby·RSSI 폴·health·FSM 안정화 파라미터를 이식하고, 전환 실행부만 신규 |

---

## 2. 전체 아키텍처

```mermaid
flowchart LR
    PC[PC 임무컴퓨터] -- "이더넷 테더링\n(USB-이더넷)" --> ETH[eth0/tether IF]
    subgraph PHONE[폰 · 라우팅 앱]
        ETH --> TET[Tethering\nNAT·DNS DNAT]
        COL[Collector\nWiFi폴·셀메트릭·PathProber] --> EST[Estimator\n산출물B 파이프라인 ×경로·신호]
        EST --> DEC[Decision FSM\nL1 긴급 / L2 점수]
        DEC --> SW[Switcher ★\nip rule/route/iptables via root]
        SW --> RS[RootShell\n영속 su 세션]
        SW <--> WD[Reconcile Watchdog\n1s + CM콜백]
        SVC[Foreground Service] -.orchestrates.-> COL & EST & DEC & SW & TET
        LOG[(Room Logger)] & UI[Compose UI]
        COL --> LOG; DEC --> LOG; SW --> LOG
        EST --> UI; DEC --> UI; SW --> UI
    end
    PHONE -- wlan0 --> WIFI[WiFi AP]
    PHONE -- rmnet* --> CELL[5G/LTE]
    WIFI & CELL --> NET[외부망/서버]
```

계층: `ui`(Compose) → `vm` → `domain`(model·usecase) → `data`(network / probe / root / db) + `service`(Foreground). **Estimator 코어는 안드로이드 의존성 0의 순수 Kotlin 모듈**(`:estimator`)로 분리 — JVM 재생 하니스(산출물 B §12.2)와 앱이 동일 코드를 사용.

### 데이터 흐름 (한 tick = 0.5 s)

```
WifiManager 폴(0.5s) ─┐
TelephonyCallback(3s) ─┼→ Collector → RadioSample ┐
PathProber(0.5s×2경로) ┘            → ProbeResult ┼→ Estimator → PathQuality{x̂,v̂,â,τ,score,detector} ×2경로
                                                   ┘        ↓
                             Decision FSM ← (활성경로 detector, 점수차, 핸들 유무, holdoff 타이머)
                                   ↓ SwitchCommand(target, reason)
                             Switcher: preflight → table900 갱신 → conntrack → verify → publish/rollback
                                   ↓ AppliedRoute
                             Logger(Room) + UI(StateFlow)
```

---

## 3. 데이터 모델·모듈 인터페이스 (스케치)

```kotlin
// ── 공통 모델 ──
enum class NetworkPath { WIFI, CELLULAR }
data class RadioSample(val ts: Long, val path: NetworkPath, val kind: SignalKind, val value: Double)
enum class SignalKind { RSSI, RSRP, SINR }
data class ProbeResult(val ts: Long, val path: NetworkPath, val seq: Long, val rttMs: Double?, val timeout: Boolean)
data class PathQuality(                       // Estimator 출력 (경로별)
    val level: Double?, val vel: Double?, val acc: Double?, val sigmaV: Double?,
    val tauToThresholdS: Double?,             // §B6.1 — null = 도달 없음
    val score: Int,                           // 0~100 (§B9.2)
    val detector: DetectorLevel,              // OK | PREEMPTIVE | DEGRADED | CRITICAL
    val reasons: List<String>, val warmedUp: Boolean)

// ── 모듈 경계 ──
interface SignalCollector { fun start(); fun stop(); val samples: SharedFlow<RadioSample> }
interface PathProber     { fun start(); fun stop(); val results: SharedFlow<ProbeResult>
                           suspend fun probeOnce(path: NetworkPath): ProbeResult }   // 전환 preflight/verify용
interface NetworkWarmKeeper {                 // MoQ NetworkManagerImpl 이식(핸들 부분)
    fun start(); fun stop()
    val wifiNetwork: StateFlow<Network?>; val cellularNetwork: StateFlow<Network?>
    val osDefaultPath: StateFlow<NetworkPath?>
    fun linkPropsFor(path: NetworkPath): LinkProperties? }   // iface명·gateway·DNS — Switcher 입력
interface QualityEstimator {                  // :estimator 모듈 어댑터
    fun onRadio(s: RadioSample); fun onProbe(r: ProbeResult); fun onSwitched(ts: Long)  // 3s 억제창 시작
    val quality: StateFlow<Map<NetworkPath, PathQuality>> }
interface RoutingDecisionEngine { val state: StateFlow<FsmState>; val commands: SharedFlow<SwitchCommand>
    fun setMode(mode: Mode /* AUTO | MANUAL(path) */) }
interface RouteSwitcher {
    suspend fun apply(target: NetworkPath, reason: String): SwitchResult   // 멱등
    suspend fun reconcile(): ReconcileResult                               // watchdog 진입점
    suspend fun teardown()                                                 // 원복(kill-switch)
    val applied: StateFlow<NetworkPath?>; val reapplyCount: StateFlow<Int> }
interface RootShell { val available: StateFlow<Boolean>
    suspend fun exec(cmd: String, timeoutMs: Long = 2_000): ShellResult }  // 영속 su 세션, 직렬 큐
interface TetherController { val tetherIface: StateFlow<String?>          // eth*/usb* 감시
    suspend fun ensureTetherRules(upstreams: List<String>) }
```

**재사용 매핑** (플랜 §8 구체화):

| MoQ 자산 | 본 앱에서 |
|---|---|
| `NetworkManagerImpl` warm 확보·RSSI 0.5s 폴·health 디바운스 | `NetworkWarmKeeper` + `SignalCollector`로 분리 이식. `selectPath/bindProcessToNetwork`·`bindDatagramSocket`은 **미이식**(Switcher가 대체). 단 프로브 소켓의 `Network.bindSocket`은 유지 |
| `AutoNetworkMigrationController` FSM·200ms/3s/7s/30s | `RoutingDecisionEngine` — 트리거 입력을 (RSSI health, txStalled/txDegraded) → (detector, 점수차)로 치환 |
| `PublisherRuntime` RTT 미분·350/600·sustain·3s 억제 | 절대 임계·sustain·억제창은 백스톱으로 이식, 유한차분은 Kalman으로 대체 (산출물 B §6.3) |
| `CellularWarmup` | 셀 경로 프로브(0.5s)가 radio attach 유지를 겸함 → 별도 keepalive 불필요. 프로브 중지 설정 시에만 15s keepalive 폴백 |
| `NetworkHealth` | 그대로 (백스톱 판정 내부 상태) |

---

## 4. Collector 상세

### 4.1 라디오 수집 (MoQ 이식)

- **WiFi RSSI**: `WifiManager.connectionInfo.rssi` 0.5 s 폴 (셀 바인딩 무관, -127/양수 무효 처리 — MoQ 코드 그대로). LinkSpeed·주파수 병행 로깅.
- **셀룰러**: `TelephonyCallback.SignalStrengthsListener`(push) 우선 + 3 s 폴 백업. LTE RSRP/RSRQ/RSSNR, NR ssRsrp/ssRsrq/ssSinr — 권한 없으면 "n/a" degrade (MoQ 방식). `READ_PHONE_STATE`+`ACCESS_FINE_LOCATION` 필요(본 앱은 manifest 선언·런타임 요청).

### 4.2 능동 경로 프로브 (신규 ★ — MoQ RTT 소스 대체)

관찰할 스트림이 없으므로 **두 경로 모두에 주기 프로브**를 쏜다. warm 핸들에 소켓을 바인딩하면 비활성 경로도 측정 가능:

```
매 0.5s, 경로별:
  sock = DatagramSocket(); network.bindSocket(sock)        # 핵심 — 라우팅 무관하게 해당 IF로 강제
  t0 = now; send(DNS A-query, target=서버[seq%2]); recv(timeout=1000ms)
  → ProbeResult(rtt = now-t0)  |  timeout → ProbeResult(timeout=true)
```

- **프로브 방식 선택**: ① **UDP DNS 질의(기본)** — 공용 리졸버(8.8.8.8, 1.1.1.1 교대)에 A 질의. 비특권·경량(수십 바이트)·응답 보장. ② UDP echo(KETI 기준 서버 제공 시 — **권장 최종형**, rate-limit 걱정 없음, 설정으로 전환) ③ ICMP `ping -I <iface>`(root, 폴백·수동 진단용).
- 시퀀스 번호로 지연 응답·중복 매칭. 타임아웃 1 s → loss 집계(산출물 B §8). 트래픽: 2경로 × 2 Hz ≈ 수 KB/min — 무시 가능. 셀 경로 프로브가 radio attach 유지를 겸한다(§3 표).
- **주의**: 프로브는 대상 서버까지의 경로 품질이다. 두 경로가 **동시에** 타임아웃하면 서버/프로브 인프라 의심 → 예측·RTT 판정 동결, 라디오 신호만으로 동작(§12 실패 매트릭스 F7).

---

## 5. Estimator

산출물 B의 파이프라인(전처리 → Kalman-CA → 게이팅 → τ → 검출기 + 점수)을 경로·신호별 채널로 인스턴스화한다. 채널 구성·파라미터·판정 규칙 전체는 [산출물 B](산출물B_신호예측_알고리즘_설계.md) §3~§10. 본 문서에서는 시스템 결합점만 규정:

- 입력: `RadioSample`, `ProbeResult`. 출력: `Map<NetworkPath, PathQuality>` StateFlow (tick 0.5 s).
- `onSwitched()` 호출로 전환 후 3 s 억제창 동기화 (FSM → Estimator).
- `:estimator`는 순수 Kotlin — `SystemClock`·`Log` 등 안드로이드 API 금지(시각은 인자로 주입).

---

## 6. Decision FSM

### 6.1 상태도

```mermaid
stateDiagram-v2
    [*] --> INIT
    INIT --> WIFI_ACTIVE: wifi 핸들+검증 OK (기본 선호)
    INIT --> CELL_ACTIVE: wifi 없음·cell만
    WIFI_ACTIVE --> SWITCHING: L1 트리거(디바운스 200ms)\n또는 L2 점수차(H·D 충족)
    CELL_ACTIVE --> SWITCHING: 복귀 게이트(6.3) 충족\n또는 cell 열화·wifi 우위
    SWITCHING --> CELL_ACTIVE: 성공(target=CELL)
    SWITCHING --> WIFI_ACTIVE: 성공(target=WIFI)
    SWITCHING --> SWITCH_FAILED: 실행/검증 실패
    SWITCH_FAILED --> WIFI_ACTIVE: 롤백 성공(원경로 유지)
    SWITCH_FAILED --> NO_PATH: 양경로 불가
    WIFI_ACTIVE --> NO_PATH: 양 핸들 소실
    CELL_ACTIVE --> NO_PATH: 양 핸들 소실
    NO_PATH --> INIT: 핸들 재획득
    note right of SWITCHING: 재진입 금지(mutex)\nSwitcher 완료까지 트리거 큐잉·병합
```

MANUAL 모드: FSM 트리거 평가를 정지하고 사용자가 지정한 경로를 유지. 단 **지정 경로 핸들 소실 시 자동 failover**(설정, 기본 on) — 무인 운용 안전장치.

### 6.2 전환 트리거 표 (WIFI_ACTIVE → CELL)

| 트리거 | 조건 (Estimator 출력) | 디바운스 | 가드 |
|---|---|---|---|
| CRITICAL | RSSI≤-72 · RTT≥600 · 연속 타임아웃≥3 · 핸들 lost | **0** (즉시) | cell 핸들 존재 |
| DEGRADED | RSSI WEAK 디바운스 · RTT≥350 sustain · loss≥0.3 | 200 ms (MoQ) | + S_cell ≥ S_floor(30) |
| PREEMPTIVE | τ ≤ τ_act sustain (산출물 B §6.2) | 200 ms | + S_cell ≥ S_floor + S_cell > S_wifi_predicted |
| L2 점수 | S_cell − S_wifi ≥ H(15), D(5 s) 지속 | — (D가 겸함) | 정상상태 최적화용 |

**대상 경로 건강 가드(신규)**: MoQ는 셀 핸들 존재만 확인했으나, 본 앱은 셀도 상시 프로브하므로 **더 나쁜 곳으로의 전환을 점수로 거부**할 수 있다. 갈 곳이 없으면 잔류+로깅(MoQ `currentPathUnusable` 의미론 계승).

### 6.3 복귀 게이트 (CELL → WIFI) — MoQ 검증값 유지

전 조건 AND: wifi 핸들 존재 ∧ RSSI health USABLE(≥-60 진입·히스테리시스) ∧ **3 s debounce + 7 s 연속 sustain + 30 s stall-flee holdoff** ∧ S_wifi − S_cell ≥ H. 예측(τ) 미사용 — 비대칭 원칙(산출물 B §6.4). sustain은 MoQ처럼 1 s 폴 루프로 "연속 충족"을 재평가(단발 실패로 영구 고착 금지).

### 6.4 안정화 파라미터 (MoQ §12 계승)

| 항목 | 값 | | 항목 | 값 |
|---|---|---|---|---|
| 셀 fallback 디바운스 | 200 ms | | WiFi 복귀 sustain | 7 s |
| WiFi 복귀 디바운스 | 3 s | | flee 후 holdoff | 30 s |
| 전환 후 판정 억제 | 3 s | | 전환 실패 후 재시도 | 백오프 1→2→4 s, 3회 후 30 s lockout |

---

## 7. Switcher — 시스템 전체 전환 실행 ★핵심

### 7.1 전략 선택

| 전략 | 방식 | 평가 |
|---|---|---|
| **S1 (채택)** | **고우선순위 `ip rule` + 전용 테이블 900** — netd가 관리하지 않는 우리 소유 테이블로 기본 경로를 선언 | netd 규칙(pref ≥ 10000)보다 앞서므로 netd의 테이블 재작성과 **구조적으로 독립**. fail-open(테이블 비면 폴스루). 결정적·검증 용이 |
| S2 (폴백) | `ndc network default set <netId>` — netd에 직접 기본망 변경 명령 | 간단하고 OS 정합적이나 ConnectivityService가 다음 네트워크 이벤트에서 되돌림 → 결국 감시·재적용 필요. OEM/버전별 ndc 인터페이스 편차. **S1 불가 기기의 폴백**으로만 |
| S3 (기각) | netd fwmark 규칙 조작 | netd 내부 구현에 결합 — 버전 취약, 이득 없음 |

Android ip rule 우선순위 지형(참고): 0 local ‹ **1000/1010 (본 앱)** ‹ 10000~32000 (netd: VPN·명시적 네트워크·기본망 22000 등). VPN 공존은 비목표(§13 리스크).

### 7.2 규칙·테이블 구성 (서비스 시작 시 1회, 멱등)

```sh
# RT_TABLE 900 = 본 앱 소유. 규칙 2개가 전체 전환의 스위치.
ip rule add pref 1000 iif <tetherIf> lookup 900     # PC(테더) 발 forward 트래픽
ip rule add pref 1010 from all lookup 900           # 폰 자체 트래픽 (시스템 전체 전환)
ip -6 rule add pref 1000 iif <tetherIf> lookup 900  # v6는 차단 테이블(§7.5)
```

- 테이블 900이 비어 있으면 두 규칙 모두 폴스루 → stock 동작. **원복(teardown) = `ip rule del pref 1000; ip rule del pref 1010`** (+iptables 체인 flush).
- `<tetherIf>`·인터페이스명·게이트웨이·DNS는 하드코딩 금지 — `LinkProperties`(`interfaceName`, `routes[].gateway`, `dnsServers`)에서 동적 취득 (rmnet_data0/ccmni0 등 기기 편차 흡수).

### 7.3 NAT·포워딩 (양 업스트림 선설치, 멱등 — 전환 시 변경 불필요)

```sh
sysctl -w net.ipv4.ip_forward=1
# 본 앱 전용 체인 — netd 소유 체인(tetherctrl_*)은 건드리지 않고 병존
iptables -t nat    -N ADAPT_NAT;  iptables -t nat    -I POSTROUTING 1 -j ADAPT_NAT
iptables -t filter -N ADAPT_FWD;  iptables -t filter -I FORWARD 1 -j ADAPT_FWD
iptables -t nat -A ADAPT_NAT -o <wlanIf> -j MASQUERADE
iptables -t nat -A ADAPT_NAT -o <cellIf> -j MASQUERADE
iptables -A ADAPT_FWD -i <tetherIf> -o <wlanIf> -j ACCEPT   # ×4방향 (cell 왕복 포함)
iptables -A ADAPT_FWD -m state --state ESTABLISHED,RELATED -j ACCEPT
# MSS 클램프 — 셀 MTU(≈1400)와 WiFi(1500) 차이로 인한 PMTU 블랙홀 방지
iptables -t mangle -A FORWARD -p tcp --tcp-flags SYN,RST SYN -j TCPMSS --clamp-mss-to-pmtu
```

**PC DNS 문제(설계 필수)**: 테더 클라이언트의 DNS는 폰의 dnsmasq를 거쳐 "OS 기본망의 DNS 서버"로 나간다. 우리가 egress를 셀로 돌리면 WiFi 사설 DNS(예: 192.168.0.1)는 **셀 경로로 도달 불가** → PC 이름해석 전면 붕괴. 대응(기본): 테더 발 53 포트를 공용 리졸버로 DNAT —

```sh
iptables -t nat -A PREROUTING -i <tetherIf> -p udp --dport 53 -j DNAT --to-destination 8.8.8.8
iptables -t nat -A PREROUTING -i <tetherIf> -p tcp --dport 53 -j DNAT --to-destination 8.8.8.8
```

(대안: 테이블 900에 각 경로 DNS 서버로의 host route 유지 — 규칙 수 증가·DNS 서버 변경 추적 부담으로 차선.)

### 7.4 전환 시퀀스 (make-before-break)

```
apply(target, reason):                                   # Switcher 내부 mutex — 동시 실행 금지
 1 PREFLIGHT   target 핸들 존재 && 직근 프로브 성공(2s 내) — 아니면 probeOnce() 1회 → 실패 시 중단(SwitchResult.PRE_FAIL)
 2 SNAPSHOT    현 table900 내용 저장 (롤백용)
 3 ROUTE       WiFi:  ip route replace default via <gw> dev <wlanIf> table 900
               Cell:  ip route replace default dev <cellIf> table 900        # P2P — via 없음(LinkProperties의 route 형태 그대로)
 4 CONNTRACK   conntrack -F                              # 낡은 NAT 매핑 제거 — 구경로 고착 세션 정리
 5 VERIFY      (a) ip route get 8.8.8.8               → dev == target IF     # 폰 자체 경로
               (b) ip route get 8.8.8.8 from <pcIp> iif <tetherIf> → dev == target IF   # PC forward 경로(커널 시뮬레이션)
               (c) probeOnce(target, 비바인딩 소켓)     → 응답 OK             # 실제 왕복
               (d) [전환 이벤트당 1회] STUN Binding → 공인 IP 기록·변화 로깅
 6a 성공       applied=target 발행; onSwitched() 통지; EVENT(SWITCH_VERIFIED, 소요ms)
 6b 실패       table900 ← SNAPSHOT 복원; conntrack -F; 재검증; EVENT(SWITCH_FAILED)
               → FSM: SWITCH_FAILED 상태·백오프 재시도(§6.4)
```

- 3~4단계 실제 다운타임 목표 < 300 ms (Phase 3에서 실측 → 산출물 B §5.2 τ_act 보정).
- `conntrack -F`는 폰 자체 TCP 세션도 초기화한다 — 시스템 전체 전환의 의도된 비용(플랜 §11: 공인 IP 변경으로 어차피 세션 단절, 무중단은 오버레이 옵션). UDP/QUIC(MoQ 앱)는 자체 마이그레이션으로 생존.
- 검증 (a)(b)는 커널 라우팅 판단의 직접 확인이라 프로브보다 빠르고 결정적 — 1차 게이트. (c)는 실제 도달성, (d)는 요구된 "공인 IP 변화 확인"의 구현.

### 7.5 IPv6 방침 (초기)

**v4 전용 운용.** 테더 구간의 v6를 살려두면 PC가 RA로 받은 v6 기본경로가 우리 테이블을 우회한다(전환 안 따라감). → 초기 Phase에서는 테더 IF의 v6 forward를 차단(`ip6tables -A FORWARD -i <tetherIf> -j DROP` + v6 rule의 빈 테이블)해 PC가 v4로 동작하게 강제. v6 대칭 지원은 Phase 6 이후 옵션. → **결정 필요 §15-Q2**.

### 7.6 netd 덮어쓰기 대응 — Reconcile Watchdog

netd는 우리 규칙을 **직접 지우지 않지만**, (i) 해당 IF가 down/up 하면 테이블 900의 그 IF 경로가 커널에 의해 제거되고, (ii) IF 재기동 시 게이트웨이·IP가 바뀔 수 있다.

```
DesiredState = { rules: [pref1000, pref1010], table900: default→target, natChains, dnat }
트리거: ConnectivityManager 콜백(onAvailable/onLost/onLinkPropertiesChanged) + 주기 1 s tick
reconcile():
    actual ← 파싱(ip rule show; ip route show table 900; iptables-save -t nat | grep ADAPT)
    diff   ← DesiredState − actual
    if diff ≠ ∅: 재적용(diff만); reapplyCount++; EVENT(REAPPLY, diff요약)
    if reapplyCount 급증(>10/min): EVENT(REAPPLY_STORM) → UI 경고(외부 간섭 의심)
```

LinkProperties 변경(게이트웨이 변경 등)은 DesiredState 자체를 갱신 후 조정한다. 앱 재시작 시에도 reconcile()이 잔존 규칙을 읽어 **멱등 복구/청소**한다(크래시 잔존물 처리).

### 7.7 RootShell 설계

- **영속 su 세션 1개**(libsu 패턴): 매 명령 `su -c` 포크 비용(수십~수백 ms) 제거 — 전환 지연 예산의 지배 항 제거.
- 직렬 명령 큐 + 명령별 타임아웃 2 s + 종료코드 sentinel(`; echo RC=$?`) 파싱. 배치 실행은 `cmd1 && cmd2` 체인으로 중간 실패 전파.
- 명령은 **전부 코드 내 템플릿 + 검증된 인자만 삽입**(IF명은 `[a-z0-9_.-]+` 화이트리스트) — 셸 주입 원천 차단.
- su 획득 실패/철회: `available=false` → 앱은 **모니터·판정·로깅 전용 모드**로 계속 동작(전환만 불가), UI 배너 경고. 복구 시 reconcile로 재개.
- 바이너리 의존성: `ip`, `iptables`, `conntrack`, `sysctl` — 부팅 후 1회 존재·버전 확인(`conntrack` 부재 기기: Magisk 모듈로 동봉 or 전환 후 flush 생략+타임아웃 의존, 성능 저하 감수 — 진단 화면에 표시).

---

## 8. Tethering 통합

- **활성화**: 이더넷 테더링은 시스템 설정 UI로 사용자가 켜는 것을 기본으로 하고(가장 안정), 앱은 `TetheringManager#startTethering(TETHERING_ETHERNET)`(system API — root/priv 전제라 리플렉션·`cmd tethering` 폴백 가능)로 **켜짐 감시·재시도**를 담당. DHCP·주소 할당(192.168.x.x/24)은 OS tethering 스택 그대로 사용.
- 테더 IF 탐지: `ip link` 폴 + `EthernetManager` 콜백 — eth0/usb0 등장 시 §7.2 규칙의 `<tetherIf>` 갱신 + reconcile.
- netd의 tetherctrl NAT와 본 앱 ADAPT 체인은 병존한다(우리 체인이 POSTROUTING 앞순위). netd가 자기 upstream 기준으로 건 규칙은 매칭이 안 될 뿐 충돌하지 않는다.
- **PC 검증 시나리오(Phase 4 수용 기준)**: PC에서 `ping 8.8.8.8` 연속 + 공인 IP 조회 사이트 → 전환 시 (i) 끊김 구간 측정 (ii) 공인 IP가 통신사↔ISP로 바뀜 확인. 폰 쪽 로그(§7.4-5d STUN)와 대조.

---

## 9. Service·생명주기

- **Foreground Service** (`dataSync`+`connectedDevice` type), 부팅 완료 리시버로 자동 시작(설정), `START_STICKY`.
- 시작 시퀀스: RootShell 확보 → 바이너리 점검 → WarmKeeper 시작 → 잔존 규칙 reconcile → Collector/Prober → Estimator → FSM(초기 3 s는 관측만) → watchdog.
- 종료 시퀀스(정상): FSM 정지 → **teardown()(규칙 원복)** → 나머지 역순. 설정 "종료 시 규칙 유지" 옵션(기본 off — fail-open 우선).
- 배터리 최적화 예외 요청(`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`), Doze 대응: 프로브는 소켓 I/O라 Doze에서 제한 — 상시 충전 운용 전제 명시(라우터 용도 특성).
- 프로세스 사망 대비: 규칙은 커널에 잔존(트래픽 지속) → 재시작 시 reconcile이 이어받음. **워치독 부재 중 netd 이벤트로 규칙이 깨진 경우가 최악 시나리오**이나 fail-open으로 stock 라우팅 복귀 — 인터넷 자체는 유지.

---

## 10. Logger·저장 스키마 (Room)

```
signal_samples(id, ts, path, kind, raw, level, vel, acc, sigma_v, tau, score)     # 0.5s×채널 — 링버퍼성
probe_samples (id, ts, path, seq, rtt_ms, timeout)
events        (id, ts, type, from_path, to_path, reason, detail_json, duration_ms)
   type ∈ { SWITCH_DECIDED, SWITCH_APPLIED, SWITCH_VERIFIED, SWITCH_FAILED, ROLLBACK,
            REAPPLY, REAPPLY_STORM, ROOT_LOST, ROOT_RESTORED, PATH_LOST, PATH_RESTORED,
            TETHER_UP, TETHER_DOWN, MODE_CHANGED, PARAM_CHANGED }
```

- 보존: samples 48 h 또는 200 MB 상한(선도래 기준) 순환 삭제, events 30일.
- **CSV export**(SAF 공유) — 산출물 B §12.2 재생 하니스의 입력 스키마와 동일 컬럼. Phase 6 튜닝 루프의 원료.

---

## 11. UI 설계 (와이어프레임 매핑)

**화면 1 — 메인 모니터링** (와이어프레임 유지 + 보강):

| 와이어프레임 요소 | 데이터 소스 | 보강 |
|---|---|---|
| 현재 인터페이스 카드 + 점수(72) | `applied` + `PathQuality.score` | 점수 옆 **추세 화살표(v̂ 부호·크기)**, PREEMPTIVE 시 "τ=1.2s — 전환 예정" 배지 |
| 경로별 신호 바 (RSSI -71·58점 / RSRP -95·72점) | PathQuality | RTT·loss 병기 (예: "RTT 42ms · loss 0%") |
| 전환 모드: AUTO / 마지막 전환 | FSM state | MANUAL 시 고정 경로 표시 |
| 전환 로그 ("14:03 WiFi→5G 점수차 +17") | events | reason 문자열 = 트리거 표(§6.2)의 사유 + 점수차 |
| — (신규) | reapplyCount, root 상태 | 워치독 재적용 횟수·root 배너, **원복(전체 해제) 버튼**(§7.2 teardown) |

**화면 2 — 설정** (와이어프레임 유지): Hysteresis 마진(H, 기본 15) · 유지시간 Dwell(D, 기본 5 s) · 샘플링 주기(1/2 Hz) · 전환 모드(자동/수동) · 권한 상태(root/위치) · 프리셋 저장. **보강**: 프로브 서버 주소, 고급(백스톱 임계·τ_act·κ — 접힘, 기본 잠금), 로그 CSV 내보내기, shadow 모드 토글(Phase 2~: 예측은 로깅만).

---

## 12. 실패·복구 시나리오 매트릭스

| # | 시나리오 | 감지 | 대응 | 최종 상태 |
|---|---|---|---|---|
| F1 | 전환 명령 실패 (ip/iptables 오류) | ShellResult RC≠0 | SNAPSHOT 롤백 → 재검증 → 백오프 재시도 3회 → 30 s lockout | 원경로 유지, 이벤트 기록 |
| F2 | 전환 후 검증 실패 (경로는 바뀌었는데 불통) | §7.4-5 (a~c) 불일치/무응답 | 즉시 롤백 + 대상 경로 quarantine 30 s (점수 강제 0) | 원경로 복귀 |
| F3 | 전환 도중 대상 핸들 소실 | onLost + mutex 내 재확인 | 시퀀스 중단·롤백 | 원경로 유지 |
| F4 | 활성 경로 핸들 소실 (급사) | onLost | CRITICAL 즉시 전환(생존 경로로), 억제창 무시 | 생존 경로 |
| F5 | 양 경로 소실 | 두 핸들 null | NO_PATH — 규칙은 fail-open 폴스루 상태로 유지, 재획득 대기 | 자동 복구 |
| F6 | root 실패/철회 | su exec 실패, `available=false` | 모니터 전용 모드 + UI 배너. 판정·로깅 지속 | 전환 불가, 관측 유지 |
| F7 | 프로브 서버 불통 (양 경로 동시 타임아웃) | 두 경로 동시 timeout streak | RTT/loss 판정·예측 동결, **라디오 신호만으로 판정** (RSSI/RSRP 백스톱) | 기능 축소 지속 |
| F8 | netd 재적용 폭풍 | reapply >10/min | REAPPLY_STORM 경고, 재적용은 지속 (포기하지 않음) | 관찰 필요 알림 |
| F9 | 서비스 강제 종료/크래시 | 재시작 시 | reconcile로 잔존 규칙 인수 또는 청소 후 재구성 | 재개 |
| F10 | 테더 IF 소실 (PC 분리) | link 폴/콜백 | pref 1000 규칙 유휴화(무해). 폰 자체 전환(1010)은 계속 | 라우터 대기 |
| F11 | conntrack 바이너리 부재 | 시작 점검 | flush 생략 모드 (세션 정리를 타임아웃에 위임) + 진단 표시 | 성능 저하 감수 |
| F12 | 핑퐁 (경계 전파 환경) | 전환 횟수/h 지표 | holdoff 30 s + L2 히스테리시스(H) 증가 제안 알림 | 안정화 |

---

## 13. 권한·보안·리스크

- **권한**: `CHANGE_NETWORK_STATE`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`, `FOREGROUND_SERVICE(+type)`, `ACCESS_FINE_LOCATION`·`READ_PHONE_STATE`(셀 메트릭), `RECEIVE_BOOT_COMPLETED`, `INTERNET`. root는 Magisk 프롬프트 1회 승인.
- **보안**: 셸 템플릿 화이트리스트(§7.7) — 외부 입력이 명령에 닿는 유일 지점은 프로브 서버 주소(설정) → IP/호스트명 형식 검증 + 셸 미경유(소켓 API 사용). 로그에 위치 추정 가능 정보(BSSID) 저장 안 함.
- **필드 배포 리스크 (플랜 §11 보강)**: priv-app은 SELinux 정책상 `ip`/`iptables` 직접 실행이 차단된다 — 필드 전환 시 (a) Magisk 유지, (b) 커스텀 ROM에 init 기동 root 헬퍼 데몬 추가(앱↔데몬 로컬 소켓), (c) netd/NetworkStack 시스템 API 연동 중 택일 필요. **PoC 산출물이 (b)로 이행 가능하도록 Switcher를 인터페이스 뒤에 격리**해 둔다(§3 `RouteSwitcher`). → 결정 필요 §15-Q6.
- VPN 공존, 폰의 사설망 동시 접속(멀티홈 정책 라우팅 정교화)은 비목표.

---

## 14. 구현 단계 매핑 (플랜 §10 + 본 설계 보강)

| Phase | 범위 (본 설계 §) | 수용 기준 보강 |
|---|---|---|
| 0 스캐폴드 | §2 계층, `:estimator` 모듈 분리, Service 골격 | 빈 앱 Foreground 유지 + root 획득·바이너리 점검 화면 |
| 1 감지 | §4 Collector·**PathProber**, WarmKeeper | 두 경로 RSSI/RSRP/RTT/loss 실시간 표시. **프로브 RTT의 정지환경 분산 실측**(B §10.2-1) |
| 2 판정 (로그만) | §5 Estimator + §6 FSM + **재생 하니스**(B §12.2) | 전환 결정이 사유·τ·점수와 함께 로깅. 합성 트레이스 A/B(B §12.4) 통과. shadow 모드 동작 |
| 3 전환 ★ | §7 Switcher·RootShell·watchdog | 폰 기본 라우팅 실전환 + 검증 통과. **전환 소요 실측 → τ_act 보정**. netd 이벤트(WiFi off/on) 후 1 s 내 재적용 |
| 4 테더링 | §8 + §7.3 DNAT/MSS | PC 공인 IP 전환 확인, PC ping 단절 구간 실측 |
| 5 안정화 | §7.4 make-before-break 정밀화, conntrack, 파라미터 | 전환 갭 목표 < 1 s(PC 체감), 핑퐁 0 (시나리오 ⑥ 재현 테스트) |
| 6 필드 | §10 CSV → B §12.5 shadow 튜닝 루프 | 이동 시나리오 로그 확보, B §12.4 지표 리포트, 예측 계층 실전환 승격 |

---

## 15. 결정 필요 사항(질문)·가정

설계는 아래 **기본값(가정)** 으로 작성되었다. 승인 시 확정, 이견 시 해당 절만 수정:

| # | 질문 | 기본값(가정) | 근거 |
|---|---|---|---|
| Q1 | 프로브 기준 서버는? | 공용 DNS(8.8.8.8/1.1.1.1 교대) + STUN. **KETI 서버 제공 가능하면 UDP echo로 교체 권장** | 공용 리졸버 rate-limit/차단 리스크 회피, 서버 RTT의 대표성 (§4.2) |
| Q2 | IPv6 처리는? | Phase 1~5 **v4 전용**(테더 v6 차단) | v6 우회 경로가 전환을 무효화 (§7.5) |
| Q3 | PC의 DNS는? | 테더 발 53 포트 → 공용 리졸버 DNAT | WiFi 사설 DNS의 셀 경로 도달 불가 문제 (§7.3) |
| Q4 | 전환 범위 — 폰 자체 트래픽 포함? | **포함**(pref 1010 from all) — 플랜 "시스템 전체 전환" 문언 그대로 | PC만 원하면 1010 규칙 1줄 제거로 축소 가능 |
| Q5 | 예측 알고리즘 채택안 승인? | Kalman-CA + τ 판정 + MoQ 백스톱 (ML 초기 비채택) | 산출물 B §0·§11 |
| Q6 | 필드(priv-app) 전환 경로? | 미확정 — PoC는 Magisk. 필드는 init 데몬(b)안 우세 | SELinux 제약 (§13). **Phase 5 전 결정 필요** |
