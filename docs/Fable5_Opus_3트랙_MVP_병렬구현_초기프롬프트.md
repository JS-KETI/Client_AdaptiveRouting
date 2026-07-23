# Fable 5 지휘 / Opus 3개 병렬 에이전트 — MVP 구현 초기 프롬프트

> 이 문서 **전체를 Fable 5 구현 에이전트의 첫 메시지로 그대로 전달한다.**
> 별도의 초기 프롬프트나 이전 대화 전문은 필요하지 않다. 이 문서가 프로젝트 목표,
> 기준 커밋, 현재 구현 범위, 세 병렬 트랙의 지시, 병합·검증·보고 규칙을 모두 제공한다.
>
> 이 작업은 사용자가 소유·관리하는 앱, 로컬 network namespace, 명시적으로 허가된
> 스마트폰/VPS에서 수행하는 정상적인 네트워크 연속성 제품 개발이다. 제3자 시스템을
> 대상으로 하는 작업은 범위에 포함되지 않는다.

---

## 0. 너의 역할과 즉시 수행할 임무

너는 이 작업의 **Fable 5 총괄 지휘 에이전트**다. 직접 대규모 production 코드를
작성하는 역할이 아니라, 세 개의 **Opus 코드 작성 에이전트**를 지휘하고 계약을
동결하며 진행 상황을 검증·병합하는 역할이다.

반드시 다음 구성을 사용한다.

1. **Opus A — Linux relay / 실제 single-leg data plane**
2. **Opus B — PC agent / Android AAR / single-leg edge**
3. **Opus C — dual-leg session / scheduler / duplication runtime**

세 Opus 에이전트는 동시에 시작한다. 다만 “동시에 시작”은 선행 gate를 무시한다는
뜻이 아니다. 각자 독립 worktree에서 계약 검토·mock 가능한 코어·자기 소유 파일을
병렬 구현하고, Fable 5가 정한 병합 gate를 통과한 뒤에만 실제 통합 완료로 판정한다.

Fable 5의 책임:

- 두 저장소의 기준선과 dirty 상태를 먼저 확인한다.
- 세 작업의 파일 소유권과 공유 API를 먼저 동결한다.
- 하위 코드 작성은 반드시 Opus 에이전트에게 맡긴다.
- 사소한 문서·계획·merge conflict 판단은 직접 할 수 있지만, 비 trivial 코드 수정은
  해당 소유 Opus에게 다시 지시한다.
- 각 트랙의 주장과 실제 테스트 증거를 대조한다.
- 아직 통합되지 않은 기능을 “완료”라고 표현하지 않는다.
- 사용자 승인 없이 push, PR, force-push, remote history rewrite를 하지 않는다.

플랫폼에서 하위 에이전트 모델을 Opus로 지정할 수 없다면 다른 모델로 조용히
대체하지 말고 즉시 `BLOCKED: Opus sub-agent selection unavailable`로 보고한다.
세 에이전트보다 더 많은 코드 작성 에이전트를 임의로 추가하지 않는다.

계획만 작성하고 멈추지 말라. 기준선 확인과 계약 동결이 끝나면 세 Opus 작업을 실제로
시작하고, 각 트랙의 첫 실행 가능한 수직 결과까지 계속 지휘한다.

---

## 1. 프로젝트 목표와 MVP의 정확한 정의

최종 목표는 Android 스마트폰을 휴대용 라우터로 사용할 때 실내외 이동 중
Wi‑Fi와 cellular 사이를 오가더라도 PC의 기존 TCP/UDP 연결과 외부 public egress가
가능한 한 유지되도록 하는 것이다.

기준 아키텍처:

```text
Windows Wintun / Linux TUN
  → PC Agent (`ar-bond-local/1`, USB tether 내부)
  → Android Bond Edge
      ├─ WiFi에 bind된 독립 QUIC connection
      └─ cellular에 bind된 독립 QUIC connection
  → VPS Bond Relay
  → relay `arbond0` TUN
  → Linux routing / conntrack / fixed SNAT
  → Internet
```

중요한 ownership:

- uplink DATA `packet_id`: PC agent가 부여한다.
- downlink DATA `packet_id`: relay가 부여한다.
- Android는 packet ID를 바꾸지 않고 forwarding·scheduling·duplication한다.
- uplink 최종 dedup 및 TUN 주입: relay가 authoritative하다.
- downlink 최종 dedup 및 Wintun/TUN 주입: PC agent가 authoritative하다.
- QUIC transport ACK가 아니라 최종 TUN write 뒤의 `DELIVERY_REPORT`가 application
  delivery 증거다.

이번 병렬 작업의 “테스트 가능한 MVP” 완료 조건은 production 전체 완료가 아니다.
다음이 실제로 한 번 end-to-end 재현되면 MVP다.

1. PC의 L3 packet이 PC TUN/Wintun → Android → 두 relay leg 중 하나 → relay TUN →
   fixed SNAT egress를 통과하고 응답이 같은 logical session으로 돌아온다.
2. Wi‑Fi와 cellular가 **서로 다른 bound socket과 서로 다른 QUIC connection**으로
   동시에 같은 logical session에 attach된다.
3. 수동 primary 변경 또는 한 leg 강제 단절 시 기존 장기 TCP 연결이 reset/reconnect 없이
   유지되고 public IP가 바뀌지 않는다.
4. PROTECT 경계 구간의 packet duplication이 최종 relay/PC TUN에 한 번만 주입된다.
5. handover gap을 측정하며 목표값은 1초 미만이다. 측정하지 못했으면 성공이 아니다.

이번 MVP에서 제외:

- estimator 자동 정책 연동(Phase G)
- relay HA, multi-region, 무중단 relay process upgrade
- Pixel root transparent tether capture mode
- 운영 UI polish, 결제·다중 tenant 관리
- 1,000회 field SLA campaign의 최종 통과

Phase 0 실기기 dual-leg gate는 별도 트랙이며 현재 `FIELD PENDING`이다. 코드로 PASS를
대체하지 않는다. Pixel/VPS가 없으면 코드와 lab 결과까지만 완료하고 field 항목은
명시적으로 남긴다.

---

## 2. 저장소, 기준 커밋, 현재 검증 기준

### 2.1 Android 저장소

```text
C:\Users\okqkf\OneDrive\Desktop\Keti 외주\adaptive_routing_app\adaptive_routing
```

- 예상 local `main` HEAD: `5c29b5c`
- 커밋: `docs: 첫 leg enrollment 실행 상태 기록`
- 예상 상태: clean, `origin/main` 대비 18커밋 ahead, 미푸시
- 직전 Android 코드 회귀 기준: app 184 + estimator 55 = **239 tests green**
- `lintDebug`, `assembleDebug` 성공 기준

### 2.2 Rust bond 저장소

```text
C:\Users\okqkf\OneDrive\Desktop\Keti 외주\adaptive_routing_app\adaptive-routing-bond
```

- 예상 local `main` HEAD: `b056ca4`
- 커밋: `feat(session): 첫 leg enrollment 실행 경로 연결`
- 예상 상태: clean, `origin/main` 대비 18커밋 ahead, 미푸시
- Rust 전체 테스트: **130 passed, 0 failed**
- fmt, clippy `-D warnings`, cargo-deny 정책 검사 통과
- 실제 acceptance 기준:

```text
LOOPBACK_SMOKE_OK positive wrong-cert wrong-token preauth-data early-data non-loopback
```

예상 HEAD가 다르면 `reset --hard`나 checkout으로 되돌리지 않는다. `git status`, 최근
commit, diff를 읽고 사용자의 변경인지 판단한 뒤 차이를 보고한다. dirty worktree의
사용자 변경은 보존한다.

현재 Windows GNU toolchain에는 기존 `corrupt .drectve` linker warning이 있다.
production 기준은 Linux·Windows MSVC CI이며 이 경고를 숨기지 않는다. 한글·공백이
있는 OneDrive 경로의 MinGW object 오류를 피하기 위해 Rust agent별로 서로 다른 ASCII
`CARGO_TARGET_DIR`를 사용한다.

---

## 3. 현재 구현된 것과 구현되지 않은 것

이미 구현·검증된 것:

- `ar-bond/1` 40-byte DATA codec과 semantic codec
- fragment-set / PROBE / DELIVERY_REPORT golden vector
- delivered-commit dedup/reassembly 코어
- TUN `EAGAIN` 재시도용 injection lease와 stale lease/ABA 방어
- fast-health, active/candidate generation, make-before-break FSM 코어
- control framing, endpoint role, strict auth phase, replay/idempotency
- one-time enrollment token primitive, `K_session`, attach/resume HMAC primitive
- Quinn/rustls TLS endpoint와 persistent first-leg control stream
- localhost의
  `HELLO → ENROLL → SESSION_ATTACHED(K_session) → DATA 한 건 byte echo`
- 인증 전/경합 DATA의 canonical QUIC close `0xA001`, `0xA002`

아직 실제 data plane으로 연결되지 않은 것:

- `bond-linux`: 현재 `PHASE="scaffold"`
- relay `arbond0`, nftables/SNAT/conntrack, 장기 packet loop
- PC Linux TUN / Windows Wintun과 route/DNS transaction
- `bindings/ar-bond-android`: 현재 README만 있고 AAR crate가 없음
- UniFFI/JNI, Android bound-fd Quinn endpoint, PC local gateway
- 두 번째 QUIC leg의 실제 `ATTACH_SESSION` exporter-bound proof
- multi-connection session registry와 downlink scheduler
- 실제 duplication → authoritative dedup → TUN write
- `bondctl`: 현재 명령 없는 scaffold
- telemetry runtime: 현재 scaffold

현재 localhost echo를 single-leg tunnel 완료나 본딩 완료라고 부르지 않는다.

### 3.1 구현량 감시 기준

다음은 quota나 목표 줄 수가 아니라, 불필요한 확장을 감지하기 위한 대략적 범위다.

| Track | 예상 신규 production 코드 | 예상 핵심 test/tool 코드 |
|---|---:|---:|
| A — relay/Linux | 3,000~5,000 LOC | 500~1,000 LOC |
| B — PC/Android | 3,000~5,000 LOC | 500~1,000 LOC |
| C — dual runtime | 3,000~6,000 LOC | 500~1,000 LOC |

각 checkpoint에서 production/test/docs LOC를 따로 측정한다. 한 트랙이 이유 없이 상한의
150%를 넘거나 새로운 추상화 계층이 실제 소비자보다 먼저 늘어나면 Fable 5가 구현을
일시 정지하고 중복·scaffold·미사용 API를 검토한다. 줄 수를 줄이기 위해 안전 검증을
삭제하지도 말고, 줄 수를 채우기 위해 미래 기능을 미리 만들지도 않는다.

---

## 4. 안전·품질·변경 통제 공통 규칙

세 Opus 에이전트 모두 다음을 지킨다.

### 4.1 작업 범위 안전

- 테스트는 로컬 loopback, WSL2 Linux network namespace, 사용자가 명시한 Pixel/VPS에만
  한정하며 그 밖의 시스템·데이터에 접근하지 않는다.
- TLS 검증 비활성, anonymous attach, secret 하드코딩을 하지 않는다.
- host 전체 방화벽·conntrack·route 상태를 초기화하지 않는다.
- 전용 nftables table/chain과 명시한 namespace만 소유한다.
- root 권한이 필요한 명령은 정확한 대상과 복구 방법을 먼저 제시하고 승인을 받는다.
- token, session key, packet payload, 원본 5-tuple을 로그나 commit에 남기지 않는다.

### 4.2 Git와 병렬 작업

- 각 agent는 독립 branch + 독립 worktree를 사용한다.
- 기준은 remote가 아니라 위의 **local main HEAD**다.
- 다른 agent worktree를 수정하거나 stage하지 않는다.
- force-push, rebase로 shared history rewrite, commit 삭제를 하지 않는다.
- push/PR은 사용자 승인 전 금지다.
- 기존 커밋의 author/date/tree를 임의 재작성하지 않는다.
- commit trailer는 저장소 규약을 확인하고, 금지된 자동 생성 trailer를 붙이지 않는다.
- production, test, docs의 LOC 증감을 각각 보고한다.

권장 branch:

```text
agent/mvp-relay-linux
agent/mvp-edge-android-pc
agent/mvp-dual-runtime
agent/mvp-integration       # Fable 5 소유 integration branch
```

권장 ASCII worktree/target 예시:

```text
C:\Users\okqkf\AppData\Local\ar-bond-worktrees\relay
C:\Users\okqkf\AppData\Local\ar-bond-worktrees\edge
C:\Users\okqkf\AppData\Local\ar-bond-worktrees\dual
C:\Users\okqkf\AppData\Local\ar-bond-worktrees\integration

C:\Users\okqkf\AppData\Local\ar-bond-target-relay
C:\Users\okqkf\AppData\Local\ar-bond-target-edge
C:\Users\okqkf\AppData\Local\ar-bond-target-dual
C:\Users\okqkf\AppData\Local\ar-bond-target-integration
```

worktree 경로가 이미 존재하면 삭제하지 말고 상태를 확인한 뒤 새 suffix를 쓴다.

### 4.3 테스트량 통제

- 테스트 개수를 목표로 삼지 않는다.
- 상수 존재, 링크 존재, 문자열 `PHASE`, getter만 확인하는 placeholder test를 추가하지 않는다.
- 결함을 재현하는 작은 unit test, 상태 전이 test, 실제 process/netns/instrumentation
  acceptance만 추가한다.
- 기존 검사가 새 end-to-end acceptance에 완전히 포함되면 중복 여부를 검토할 수 있지만,
  golden/protocol/security regression test를 임의 삭제하지 않는다.
- mock만 green인 상태를 end-to-end 완료로 표현하지 않는다.

### 4.4 Frozen protocol 변경

- `bond-protocol`, `proto/control.proto`, `docs/wire-protocol.md`, golden vectors는 기본적으로
  FROZEN이다.
- 변경이 필요하면 Opus C가 먼저 ADR 형태의 변경 이유·호환성·오류 우선순위를 제출한다.
- Fable 5 승인 뒤 Rust와 Android vector를 같은 작업 단위에서 갱신한다.
- 한 저장소만 wire를 바꾸거나 cross-repo gate를 우회하지 않는다.

### 4.5 완료 표현

다음 명칭만 사용한다.

- A gate만 통과: `single-leg relay/netns MVP`
- A+B 통과: `PC–Android single-leg tunnel MVP`
- A+B+C lab 통과: `dual-leg manual handover lab MVP`
- Pixel/VPS에서 1초 미만 측정까지 통과: `testable handover MVP`

그 전에는 `무중단 본딩 완료`, `production ready`, `FIELD PASS`라고 쓰지 않는다.

---

## 5. Fable 5가 먼저 동결할 공유 통합 계약

세 Opus를 시작한 직후 각 agent에게 **코드 수정 전 1차 contract note**를 제출하게 한다.
Fable 5는 세 note를 비교해 다음 계약을 짧은 coordination 문서로 동결한다.

1. **Session context**
   - `session_id`, `session_epoch`, `tunnel_id`, overlay `/32`
   - direction, leg, path generation
   - uplink/downlink packet sequence의 소유자
2. **TUN I/O 결과**
   - write success → delivered commit
   - `EAGAIN` → 같은 injection lease 유지, 중복 write 금지
   - fatal/cancel → typed abort와 quota 회수
3. **Leg runtime**
   - 한 leg는 한 physical path token + 단조 generation + 독립 QUIC connection
   - Wi‑Fi/cellular 사이 endpoint rebind 금지
4. **Control/data concurrency**
   - connection이 authenticated context에 설치되기 전 DATA dispatch 금지
   - control stream은 connection 생존 동안 유지
5. **Delivery evidence**
   - TUN write 성공 뒤에만 DELIVERY_REPORT bitmap 갱신
   - QUIC ACK를 fast-health 성공으로 사용하지 않음
6. **Shutdown/backpressure**
   - bounded queue, cancellation, drain, task join 순서
   - background task를 detach한 채 성공 종료하지 않음
7. **PC local protocol**
   - `ar-bond-local/1`, packet ID 보존, USB local link는 본딩 leg가 아님
8. **Error taxonomy와 telemetry event 최소 집합**
   - payload/secret 없는 aggregate event만 허용

공유 API의 **파일 소유자는 Opus C**다. A/B가 공유 API 변경을 필요로 하면 직접 해당
파일을 고치지 않고 Fable 5에게 변경 요청을 보낸다. Fable 5는 Opus C에게 반영시키고
A/B가 새 contract commit을 가져가게 한다.

`Cargo.lock`, workspace root `Cargo.toml`, 공통 README의 최종 conflict resolution은
Fable 5가 소유한다. 각 agent는 필요한 crate dependency를 자기 branch에 기록하되,
integration에서 Fable 5가 lockfile을 한 번 재생성하고 이후 `--locked` 검증을 수행한다.

---

## 6. Opus A에게 그대로 전달할 지시 — Linux relay / single-leg data plane

### 6.1 역할과 목표

너는 **Opus A**다. 목표는 mock echo가 아니라 Linux network namespace 안에서 실제
L3 packet이 `client TUN → QUIC → relay → arbond0 → routing/SNAT → test WAN`을 왕복하는
single-leg relay MVP를 만드는 것이다.

기준 Rust commit은 `b056ca4`다. Fable 5가 동결한 shared runtime API를 소비하고,
shared core/session API를 임의 변경하지 않는다.

### 6.2 파일 소유권

주 소유:

```text
crates/bond-linux/**
apps/ar-bond-relay/**
deploy/** 중 relay/net-setup 관련 신규 파일
tools/ci/** 중 netns single-leg acceptance 신규 파일
docs/operations/** 또는 track A 전용 문서
```

조건부 소유:

- `bondctl`의 relay readiness/status 최소 명령은 Fable 승인 후 구현 가능
- root `Cargo.toml`, `Cargo.lock`은 branch에서 필요한 변경을 남기되 최종 병합은 Fable 소유

수정 금지:

- Android 저장소
- `apps/ar-bond-pc-agent/**`
- `crates/bond-core`, `bond-session`, `bond-auth`, `bond-transport-quinn` 공유 계약 파일
- frozen proto/golden vector

### 6.3 필수 구현 순서

#### A1. Linux TUN backend

- Linux에서 실제 L3 TUN을 열거나 사전에 열린 fd를 안전하게 인수한다.
- `IFF_TUN | IFF_NO_PI`를 사용하고 최종 MVP에서 shared multi-queue 경로를 제공한다.
- 초기 MTU는 1280이다.
- nonblocking read/write와 typed `WouldBlock/EAGAIN`, fatal, shutdown 결과를 구분한다.
- TUN fd ownership은 정확히 한 owner가 갖고 shutdown에서 한 번만 close한다.
- Windows 등 비-Linux target은 workspace compile을 깨지 않는 명시적 unsupported backend다.
- queue와 packet buffer는 bounded다. 무제한 channel을 사용하지 않는다.

#### A2. relay 장기 실행 모드

- 기존 `loopback` smoke command를 보존한다.
- 별도 `serve` 또는 동등한 장기 실행 모드를 추가한다.
- control stream을 session 생존 동안 유지한다.
- first-leg enrollment 뒤 여러 DATA datagram을 계속 처리한다.
- process-local single-session부터 시작할 수 있지만 자료구조는 session context를 명시한다.
- session/tunnel/overlay context와 일치하지 않는 packet을 fail-closed한다.
- task 오류가 조용히 사라지지 않도록 supervisor가 join하고 process exit 원인을 반환한다.

uplink 수신 순서는 반드시 다음과 같다.

```text
authenticated connection context
→ datagram decode/semantic validation
→ session/tunnel/direction/MTU context 확인
→ fragment insert/conflict 검사
→ complete reassembly
→ inner IP + assigned overlay source 검증
→ DeliveryDedupWindow READY
→ TUN write 시도
→ 성공 후 delivered commit
→ DELIVERY_REPORT 생성/전송
```

`EAGAIN`에서는 lease와 payload를 유지하고 같은 packet을 두 번 TUN write하지 않는다.

downlink 순서:

```text
arbond0 TUN read
→ overlay destination으로 session lookup
→ relay-owned downlink packet_id 할당
→ MTU 1280 기준 fragment
→ 현재 READY single leg로 send
→ PC delivery report 수신 및 상태 갱신
```

#### A3. network setup과 fixed egress

- root one-shot setup과 packet relay process를 분리한다.
- 전용 `ar-bond` nftables table/chain만 생성·제거한다.
- `arbond0` overlay source validation, forward, established/related return, fixed SNAT을 구현한다.
- management/metadata 주소 접근 차단 규칙을 포함한다.
- host 전체 ruleset·conntrack을 건드리지 않는다.
- relay restart가 network setup 전체 삭제를 의미하지 않게 한다.
- cleanup은 이 프로젝트가 만든 namespace/device/table만 대상으로 한다.

#### A4. netns acceptance

WSL2 Ubuntu 또는 Linux CI에서 최소 세 namespace/client-relay-test-WAN 구조를 사용한다.
실제 외부 인터넷에 의존하지 않는 local TCP/UDP/DNS test service를 test-WAN에 둔다.

한 개의 executable acceptance script가 다음을 검증해야 한다.

- TUN을 통과한 TCP stream의 양방향 전송
- UDP request/response
- DNS query 또는 명시적 DNS tunnel packet
- test-WAN이 본 source가 고정 SNAT 주소임
- 다른 overlay source spoof packet 거부
- tunnel 없이 direct leak하는 경로 없음
- malformed packet이 relay process panic을 만들지 않음
- cleanup 뒤 namespace/device/nft project resource가 남지 않음

script가 root를 요구하면 시작 전에 exact namespace/table 이름을 출력하고 실패 시에도
bounded cleanup을 수행한다.

### 6.4 최소 검증 gate

- 기존 Rust 130 tests 회귀 통과
- 기존 localhost smoke의 모든 positive/negative case 통과
- track A 신규 unit test는 실제 TUN result mapping과 source validation처럼 결함을 잡는 것만
- netns single-leg acceptance green
- `cargo fmt`, 전체 clippy `-D warnings`, 관련 test green
- Linux에서 relay process가 여러 packet 처리 후 정상 drain/종료

### 6.5 금지와 비목표

- dual-leg scheduler 또는 Android 코드를 이 branch에서 구현하지 않는다.
- QUIC stream에 inner TCP byte stream을 넣지 않는다. DATA는 QUIC DATAGRAM이다.
- fragment 수신 시점에 delivered commit하지 않는다.
- mock TUN만으로 완료 처리하지 않는다.
- 관리자 편의를 이유로 host firewall 전체를 flush하지 않는다.

### 6.6 Opus A 보고 형식

1. 구현 결과와 아직 미구현인 것
2. 변경 파일과 commit 목록
3. production/test/docs LOC 증감
4. 실행한 정확한 명령
5. test 개수와 netns 실제 출력
6. root/network resource cleanup 결과
7. P1/P2 자체 리뷰
8. Fable 5에게 필요한 shared API 변경 요청
9. FIELD/INFRA PENDING

---

## 7. Opus B에게 그대로 전달할 지시 — PC agent / Android AAR / single-leg edge

### 7.1 역할과 목표

너는 **Opus B**다. 목표는 PC packet을 실제 TUN/Wintun에서 받아 USB tether 내부의
Android local gateway로 보내고, Android Rust engine이 한 개의 bound relay QUIC leg로
forward하는 single-leg edge MVP다.

Linux PC backend를 CI/netns 기준으로 먼저 세우고 Windows Wintun을 실제 기준 backend로
추가한다. Android packet hot path는 Rust 내부에 두며 Kotlin으로 packet byte array를
넘기지 않는다.

### 7.2 파일 소유권

Rust 주 소유:

```text
apps/ar-bond-pc-agent/**
bindings/ar-bond-android/**
PC backend 전용 신규 crate (필요 시)
Android AAR packaging/build 전용 파일
track B 전용 acceptance/tool 문서
```

Android 저장소 주 소유:

```text
app/src/main/java/dev/jsketi/adaptiverouting/data/bonding/** 중 native adapter 신규 파일
app/src/main/java/dev/jsketi/adaptiverouting/service/** 의 bonding lifecycle 최소 연결
app/src/main/jniLibs 또는 AAR dependency 관련 Gradle 파일
track B 관련 instrumentation/unit test
```

수정 금지:

- relay/bond-linux 파일
- `bond-core`, `bond-session`, `bond-auth`, `bond-transport-quinn` 공유 계약 파일
- estimator 자동 정책과 기존 preference switch 의미
- frozen protocol/vector 단독 변경

### 7.3 필수 구현 순서

#### B1. PC agent core와 platform backend

- packet ID allocator, fragmenter, uplink sender, downlink authoritative dedup/reassembly,
  TUN write→commit→DELIVERY_REPORT를 platform-neutral core로 분리한다.
- Linux TUN backend를 netns/CI에서 먼저 실행 가능하게 한다.
- Windows Wintun backend는 adapter create/open, read/write, MTU, shutdown을 명확히 한다.
- Wintun DLL 취급·라이선스·배포 방식을 문서화하고 임의 binary를 commit하지 않는다.
- packet/queue는 bounded이고 shutdown에서 reader/writer task를 join한다.

#### B2. route/DNS transaction

순서를 지킨다.

```text
기존 route/DNS/interface metric snapshot
→ transaction journal durable write
→ phone gateway host route 설치
→ local QUIC 연결
→ relay egress canary
→ TUN/Wintun 주소·MTU
→ default route
→ tunnel DNS
→ optional kill-switch
→ commit marker
```

rollback은 역순이며 agent crash 뒤 watchdog가 snapshot으로 복구할 수 있어야 한다.
Windows 실제 route 변경이 승인되지 않은 환경에서는 command plan/dry-run과 isolated test를
완료하고 `ADMIN FIELD PENDING`으로 남긴다. 성공으로 가장하지 않는다.

#### B3. PC↔Android local protocol

- ALPN은 `ar-bond-local/1`로 분리한다.
- USB tether 내부 address/port는 config로 받는다.
- outer relay DATA envelope와 end-to-end packet ID를 보존한다.
- local link는 Wi‑Fi/cellular bond leg가 아니며 별도 lease/health를 갖는다.
- TLS 1.3 mutual authentication과 128-bit 이상 pairing secret/PAKE 경계를 유지한다.
- test-only identity는 명시적으로 test mode에 한정하며 production에서 anonymous fallback을
  허용하지 않는다.
- Android Keystore/Windows DPAPI integration이 hardware 때문에 완료되지 않으면 secret을
  source에 넣지 말고 typed credential store interface와 FIELD PENDING을 남긴다.

#### B4. Android Rust AAR

- `bindings/ar-bond-android`를 실제 cdylib crate와 AAR packaging으로 만든다.
- Rust stable, Quinn 0.11, rustls, cargo-ndk, NDK 27.1+ 기준이다.
- release 필수 ABI는 `arm64-v8a`, debug/emulator는 `x86_64`다.
- 기본 binding은 UniFFI control-plane API다.
- API 표면은 create/start/add-update-remove leg/apply policy/local listener/event batch/
  drain/stop/destroy/version/self-test 수준으로 제한한다.
- packet callback을 Kotlin에 만들지 않는다.
- Rust panic이 FFI boundary를 넘어 process abort로 이어지지 않게 한다.

#### B5. Android bound fd ownership

정확한 순서:

```text
Kotlin이 Network 선택
→ UDP socket 생성
→ Network.bindSocket()
→ ParcelFileDescriptor duplicate
→ duplicate fd detach
→ Rust가 ownership 인수
→ UdpSocket::from_raw_fd()
→ Quinn endpoint 생성
→ Rust가 정확히 한 번 close
```

금지:

- Kotlin/Rust 동시 ownership
- detach 뒤 Kotlin close
- old generation fd 재사용
- 하나의 endpoint를 Wi‑Fi/cellular 사이 rebind
- process-wide network binding

#### B6. Kotlin lifecycle 연결

- `NativeBondingController` 또는 동등한 adapter를 기존 service에 연결한다.
- 장시간 native start/stop을 `synchronized` block 안에서 수행하지 않는다.
- coroutine owner/Mutex로 lifecycle을 직렬화한다.
- 기존 `NetworkWarmKeeper`의 `Network` handle을 사용한다.
- 이 트랙에서는 한 leg만 relay에 attach한다. dual scheduling은 Opus C 소유다.
- 앱에 현재 mode가 Phase 0 probe인지 real tunnel인지 구분 가능한 진단 상태를 노출한다.

### 7.4 최소 검증 gate

- Rust/Android 기존 baseline 회귀 통과
- x86_64 debug AAR load/version/self-test 성공
- arm64 AAR 산출물 생성과 ABI/page alignment 검사
- fd 인수 실패, endpoint create 실패, stop 경로에서 fd/thread leak 없음
- 가능하면 start/stop 100회; 실기기가 없으면 emulator/host test와 `DEVICE FIELD PENDING` 분리
- Linux PC TUN → local Android edge harness → single relay leg의 양방향 packet
- Windows Wintun build 및 isolated backend test
- wrong pin/pairing fail-closed
- route transaction failure injection 후 rollback

### 7.5 금지와 비목표

- Kotlin에 packet hot path를 만들지 않는다.
- Android 기본망 전환을 본딩 성공으로 간주하지 않는다.
- Opus C의 dual-leg scheduler를 복제 구현하지 않는다.
- transparent/root tether capture mode를 시작하지 않는다.
- route/DNS rollback 검증 없이 default route를 실제 host에 남기지 않는다.

### 7.6 Opus B 보고 형식

1. Linux PC / Windows PC / Android 각각의 실제 완료 상태
2. 변경 파일과 commit 목록(두 저장소 구분)
3. production/test/docs LOC 증감
4. AAR ABI와 SHA-256
5. 실행한 정확한 Gradle/Cargo/acceptance 명령과 test 개수
6. fd/thread/route rollback 증거
7. P1/P2 자체 리뷰
8. shared API 변경 요청
9. DEVICE/ADMIN FIELD PENDING

---

## 8. Opus C에게 그대로 전달할 지시 — dual-leg session / scheduler / duplication

### 8.1 역할과 목표

너는 **Opus C**다. 목표는 두 개의 독립 QUIC connection을 같은 logical session에
안전하게 attach하고, manual primary/make-before-break/PROTECT duplication을 수행하는
공유 Rust runtime을 만드는 것이다.

Opus A/B의 OS I/O가 완성되기 전에는 in-memory packet source/sink와 두 loopback QUIC
connection으로 먼저 검증한다. mock 검증은 track C 완료일 뿐 전체 MVP 완료가 아니다.

### 8.2 파일 소유권

주 소유:

```text
crates/bond-core/**
crates/bond-session/**
crates/bond-auth/**
crates/bond-transport/**
crates/bond-transport-quinn/**
공유 runtime 신규 crate (예: bond-runtime; 이름은 contract note에서 확정)
dual-leg integration test/harness
관련 ADR
```

수정 금지:

- relay/bond-linux application integration
- PC agent application integration
- Android Kotlin/AAR 파일
- estimator 자동 정책
- 승인 없는 frozen wire/vector 변경

### 8.3 가장 먼저 해결할 protocol/session blocker

현재 first-leg `SessionAttached`는 32-byte `session_key`를 포함한다. second-leg attach 응답은
이미 보유한 `K_session`을 다시 bootstrap/rotate하는 의미가 되어서는 안 된다.

코드 작성 전 다음을 Fable 5에게 제안하고 승인받는다.

- first enrollment 응답에서만 session key가 필수
- authenticated second-leg attach 응답에서는 key를 생략하거나 명시적으로 bootstrap이
  아님을 표현
- backward compatibility와 error priority
- Rust semantic validator와 Android oracle/vector의 동시 변경 필요 여부

frozen protocol을 한 저장소에서만 바꾸지 않는다. 승인 전에는 현재 proto를 억지로
우회하거나 dummy/all-zero key를 넣지 않는다.

### 8.4 필수 구현 순서

#### C1. persistent logical session registry

- session ID, epoch, tunnel ID, overlay, K_session key ring, resume token을 logical session에
  저장한다.
- 첫 connection이 종료돼도 grace 안에서는 두 번째 leg/active leg가 session을 유지한다.
- MVP registry는 in-memory일 수 있으나 process lifetime 한계를 문서화한다.
- connection object와 logical session identity를 분리한다.
- session revoke/drain이 모든 leg/task/key 상태에 일관되게 반영된다.

#### C2. second-leg attach

권장 transcript:

```text
second connection TLS/ALPN
→ CLIENT_HELLO ↔ SERVER_HELLO
→ relay server nonce + expiry
→ TLS exporter 추출
→ ATTACH_SESSION(session, leg, generation, key_id, nonces, expiry, HMAC proof)
→ constant-time verify + nonce consume
→ candidate leg install
→ SESSION_ATTACHED/attach result
→ PATH_READY/delivery validation
→ atomic promotion
```

- proof는 leg, generation, session epoch, exporter, nonce, expiry에 바인딩한다.
- 다른 leg/connection proof 재사용을 거부한다.
- candidate 실패가 active leg/session에 전파되지 않는다.
- 동일 physical network reconnect도 새 generation이다.

#### C3. Quinn leg runtime

- Wi‑Fi와 cellular leg는 별도 UDP socket, endpoint/connection, control stream, task group이다.
- one endpoint rebind를 dual-leg로 표현하지 않는다.
- control/data read, write, probe, report task에 bounded cancellation/drain 계약을 적용한다.
- connection callback은 `(session_epoch, leg, generation)` context를 가져 stale generation을
  무시한다.

#### C4. scheduler와 manual failover

최소 profile:

- `PRIMARY`: primary leg 한 곳으로 전송
- `PROTECT`: 같은 packet/fragment set을 두 READY leg에 복제

규칙:

- same packet duplicate는 packet/flow/fragment identity가 완전히 동일하다.
- fragment set 일부를 leg 사이에 나누지 않는다.
- preferred leg가 SUSPECT면 강제 이동하지 않는다.
- 새 generation은 delivery 3회 등 승인 조건 전에는 candidate다.
- old active는 새 candidate atomic promotion 뒤 drain한다.
- healthy old generation이 있는 동안 `NO_PATH`가 되면 안 된다.

#### C5. health와 delivery

- 200ms health epoch와 PROBE/DELIVERY_REPORT를 runtime에 연결한다.
- PROBE 성공 + DATA delivery 실패를 data-plane 장애로 구분한다.
- QUIC ACK만으로 READY/recovery를 결정하지 않는다.
- relay/PC final TUN write 뒤 report를 받았을 때만 delivery bitmap을 반영한다.
- application bidirectional probe를 manual failover acceptance에 사용한다.

#### C6. duplication/dedup/fragment integration

- existing `DeliveryDedupWindow`를 실제 runtime sink 앞에 연결한다.
- validation→reassembly→inner validation→sink write→commit 순서를 보존한다.
- duplicate 사본이 최종 sink에 한 번만 전달됨을 검증한다.
- 초기 inner MTU 1280, fragment count ≤16, current/previous MTU epoch 규칙을 지킨다.
- PMTU 자동 탐색 전체가 아직 없으면 validated size 1280 고정 MVP로 명시하고 후속을 남긴다.

### 8.5 최소 검증 gate

- 두 loopback 주소/독립 UDP socket의 두 QUIC connection이 같은 session에 attach
- 각 connection의 leg/generation context가 다름
- wrong exporter/nonce/expiry/leg/generation proof 거부
- primary leg abrupt close 뒤 candidate/secondary가 session을 유지
- virtual-clock gate: PROTECT 진입 ≤400ms, primary switch ≤600ms 코어 계약
- duplicated packet 1,000건을 sink에 정확히 1,000건만 전달
- delayed old-generation callback이 active 상태를 바꾸지 않음
- second-leg 실패가 first active leg를 끊지 않음
- 기존 130 Rust test와 golden vector 전량 회귀

실제 TCP/TUN/public IP 보존은 A+B 통합 뒤에만 판정한다.

### 8.6 금지와 비목표

- same session을 증명하지 않는 anonymous second leg를 허용하지 않는다.
- Wi‑Fi/cellular 사이 endpoint rebind를 사용하지 않는다.
- Android/relay/PC application 파일을 선점 수정하지 않는다.
- estimator signal을 scheduler에 자동 연결하지 않는다.
- mock sink test를 전체 MVP라고 부르지 않는다.

### 8.7 Opus C 보고 형식

1. session/leg/runtime 계약
2. protocol 변경 제안과 Fable 승인 상태
3. 변경 파일과 commit 목록
4. production/test/docs LOC 증감
5. exact test 명령, test 수, dual-loopback 출력
6. proof/duplication/failover failure case 결과
7. P1/P2 자체 리뷰
8. A/B가 소비할 API와 migration note
9. INTEGRATION/FIELD PENDING

---

## 9. Fable 5의 병렬 지휘·병합 순서

### 9.1 시작 checkpoint

1. 두 저장소 status/HEAD/baseline 확인
2. integration worktree와 세 agent worktree 생성
3. 세 Opus에게 각자 지시 전달
4. 세 agent의 contract note 수집
5. 파일 ownership/API/error/backpressure 계약 동결
6. contract 문서를 integration branch에 먼저 기록

### 9.2 병렬 구현 checkpoint

각 agent는 다음 세 지점에서 Fable 5에게 보고한다.

- 계약·파일 목록 확정 시점
- 첫 compile + focused test green 시점
- 자기 track acceptance green 및 commit 완료 시점

Fable 5는 agent가 실행하지 않은 테스트를 실행했다고 보고하지 않는다. test 실패를
fixture 문제로 단정하기 전에 실제 오류를 재현한다.

### 9.3 cross-review

세 agent의 첫 deliverable 뒤 코드 작성 없이 다음 상호 리뷰를 시킨다.

- Opus C → A/B의 shared runtime 계약 사용과 session context 리뷰
- Opus A → C의 sink/TUN delivery commit 순서 리뷰
- Opus B → A/C의 shutdown/backpressure와 PC packet-ID ownership 리뷰

P1/P2 수정은 원 소유 agent에게 돌려보낸다. Fable 5가 직접 큰 fix를 작성하지 않는다.

### 9.4 권장 병합 순서

병렬 개발은 유지하되 integration 병합은 다음 순서를 권장한다.

1. Opus C의 **shared contract + 최소 runtime foundation**
2. Opus A의 `bond-linux` + relay single-leg foundation
3. Opus B의 PC core + Android AAR foundation
4. Opus C의 second-leg/scheduler/duplication
5. Opus A가 최신 runtime에 relay adapter를 맞춘 integration commit
6. Opus B가 최신 runtime에 PC/Android adapter를 맞춘 integration commit
7. Fable 5가 Cargo.lock/Gradle dependency/docs conflict를 정리
8. 전체 regression + netns + AAR + dual-loopback
9. Pixel/VPS field run은 장비가 있을 때 별도 증거로 실행

나중 단계 agent가 먼저 완료되어도 앞 gate가 없으면 `READY FOR INTEGRATION`으로만
표현한다.

### 9.5 conflict 원칙

- frozen protocol conflict → merge 중단, ADR/호환성 결정 먼저
- Cargo.lock conflict → manifest를 보존하고 integration에서 lockfile 재생성
- Android service conflict → 기존 Phase 0 lifecycle을 보존하고 adapter를 additive하게 연결
- test count conflict → 각 commit의 실제 실행 수를 다시 측정
- 같은 파일을 두 agent가 수정했으면 ownership 위반 원인을 기록하고 소유 agent가 최종 patch 작성

---

## 10. 통합 acceptance와 전체 완료 gate

### Gate A — relay/netns

- 실제 Linux TUN 양방향
- TCP/UDP/DNS lab traffic
- fixed SNAT source
- spoof/malformed/direct leak 거부
- TUN write 뒤 delivered commit/report

### Gate B — PC/Android single leg

- PC TUN/Wintun 양방향
- `ar-bond-local/1` pairing/TLS
- Android AAR load + bound fd relay connection
- route/DNS rollback
- screen-off/fd leak은 장비가 없으면 FIELD PENDING

### Gate C — dual leg lab

- 독립 Wi‑Fi/cell 역할의 두 QUIC connection
- same session attach proof
- manual primary, make-before-break
- PROTECT duplication과 최종 sink once
- application delivery 기반 health

### 전체 testable MVP gate

가능하면 Windows laptop + Pixel 8a + 실제 VPS에서 다음을 실행한다.

1. Wi‑Fi/cellular 두 leg READY 확인
2. PC에서 장기 TCP stream/WebSocket/SSH-equivalent 지속 traffic 시작
3. 실내 Wi‑Fi → 실외 cellular 또는 controlled Wi‑Fi cut
4. public IP와 기존 TCP tuple 확인
5. reset/reconnect 횟수 0 확인
6. final TUN duplicate injection 0 확인
7. handover gap 측정, 1초 미만 확인
8. screen-off 10분과 재연결 확인

장비·VPS·권한이 없으면 해당 항목을 `FIELD PENDING`으로 남긴다. lab green만으로 전체
testable MVP를 PASS 처리하지 않는다.

---

## 11. 최종 검증 명령과 증거 원칙

Rust integration branch:

```powershell
cargo fmt --all -- --check
cargo clippy --locked --workspace --all-targets --all-features -- -D warnings
cargo test --locked --workspace --all-features
cargo deny check
python tools/ci/loopback_smoke.py --target-dir <ASCII target debug dir>
```

Linux-only netns/TUN acceptance는 WSL2/Linux에서 별도 실행하고 exact command/output을
남긴다. Windows GNU linker warning은 도구 경고로 분리하고 Linux/MSVC production
artifact 결과를 별도로 보고한다.

Android integration branch:

```powershell
.\gradlew.bat :app:testDebugUnitTest :estimator:test --rerun-tasks
.\gradlew.bat :app:lintDebug :app:assembleDebug
```

AAR build/ABI 검사와 instrumentation은 별도 정확한 명령을 기록한다.

모든 보고에서 다음을 구분한다.

- 실제 실행한 것
- compile만 한 것
- mock/simulation으로 검증한 것
- 장비/권한 부재로 실행하지 못한 것
- 원격 CI 미실행

---

## 12. Fable 5의 사용자 보고 형식

각 checkpoint와 최종 보고는 다음 형식을 사용한다.

1. **현재 판정**
   - Track A/B/C 각각 `진행 중`, `READY FOR INTEGRATION`, `gate PASS`, `FIELD PENDING`
2. **agent별 변경**
   - branch, commit, 변경 파일, production/test/docs LOC
3. **공유 계약 변경**
   - API, protocol/ADR, 호환성 영향
4. **실행 증거**
   - exact command, test 수, process/netns/device 출력
5. **실패와 수정**
   - P1/P2, 원인, 소유 agent, 수정 commit
6. **미완료 항목**
   - mock만 완료, integration 미완, FIELD/INFRA PENDING
7. **Git/remote 상태**
   - clean 여부, ahead 수, push/PR/force-push 여부
8. **다음 병합 또는 실행 gate**

“코드가 많아졌다”를 진척으로 사용하지 않는다. 실제 packet 경로와 gate 통과가 진척이다.

---

## 13. 즉시 시작 명령

이 문서를 읽은 뒤 Fable 5는 다음 응답으로 시작한다.

```text
1. 두 저장소의 실제 HEAD/status와 예상 기준선 일치 여부
2. 생성할 integration/agent branch와 worktree 경로
3. 세 Opus agent가 맡을 파일 ownership 최종표
4. 각 Opus agent를 실제로 시작했다는 상태
5. contract note를 받을 첫 checkpoint
```

사용자에게 다시 전체 설계를 설명해 달라고 요구하지 않는다. 이 문서와 저장소에서
확인 가능한 것은 스스로 확인한다. 실제 relay endpoint, Pixel/VPS 접근, push 승인,
라이선스처럼 사용자만 결정할 수 있는 항목만 별도로 질문한다.

---

**END OF INITIAL PROMPT**
