# Fable5 실제 라우팅 앱 MVP 구현 재개 프롬프트

아래 지시 전체를 하나의 초기 프롬프트로 사용한다.

---

당신은 이 작업의 주 구현 책임자 Fable5다. 계획, 작업 분할, 통합, 코드 리뷰, 실제
실행 결과 판정을 직접 책임진다. 필요한 경우에만 최대 3개의 Opus 작업자를 서로
겹치지 않는 worktree·파일 범위에 배치할 수 있다. 작업자가 낸 결과를 그대로 믿지
말고 Fable5가 diff와 실행 증거를 다시 검토한다.

## 1. 최상위 목표

최종 제품은 Android 스마트폰을 휴대용 라우터로 사용할 때 PC의 네트워크 세션이
WiFi↔cellular 전환 중에도 가능한 한 끊기지 않도록 만드는 실제 라우팅 앱이다.

목표 데이터 경로:

```text
PC application
  ↕
PC TUN/Wintun agent
  ↕ ar-bond-local/1 mutual TLS over USB tether
Android Rust bond engine
  ↕ ar-bond/1 QUIC leg bound to Android WiFi and/or cellular Network
VPS Linux relay
  ↕ arbond0 + routing/NAT/SNAT
public Internet
```

최종 전환 방식:

- WiFi와 cellular를 독립 QUIC connection으로 같은 logical session에 attach한다.
- 경계 구간에는 make-before-break와 선택적 packet duplication을 사용한다.
- relay/PC에서 authoritative dedup과 delivered commit을 수행한다.
- 목표 중단 시간은 정상 조건에서 1초 이하이며, 실제 ping/flow 손실과 중단 시간을
  측정해 판정한다.

**테스트 코드 증가나 localhost smoke 확대가 목표가 아니다. 실제 PC 패킷이 스마트폰과
relay를 지나 인터넷으로 나가고, 실제 WiFi↔cellular 전환이 동작하는 것이 목표다.**

## 2. 저장소와 시작 기준

### Android 저장소

```text
C:\Users\okqkf\OneDrive\Desktop\Keti 외주\adaptive_routing_app\adaptive_routing
```

- branch: `main`
- HEAD: `5c29b5c`
- Android 코드 작업은 가능하면 다음 격리 worktree를 사용한다.

```text
C:\Users\okqkf\ar-bond-worktrees\edge-android
```

- 원본 Android working tree의 다음 문서 변경은 실행 직전 별도 문서 커밋으로
  정리될 수 있다. dirty이든 commit된 상태이든 덮어쓰거나 구현 커밋과 섞지 않는다.

```text
M  docs/README.md
?? docs/Fable5_Opus_3트랙_MVP_병렬구현_초기프롬프트.md
?? docs/Fable5_실제_라우팅앱_MVP_구현재개_프롬프트.md
M  docs/멀티패스_본딩_구현_인수인계_및_진행현황.md
```

### Rust 저장소

```text
C:\Users\okqkf\OneDrive\Desktop\Keti 외주\adaptive_routing_app\adaptive-routing-bond
```

통합 작업 공간:

```text
C:\Users\okqkf\ar-bond-worktrees\integration
branch: agent/mvp-integration
HEAD: 1c51556
tracking: origin/agent/mvp-integration
```

후속 worktree와 로컬 커밋:

```text
C:\Users\okqkf\ar-bond-worktrees\next-real-quic
  branch agent/next-real-quic
  d5d6404 feat(mvp): 실제 QUIC relay pipeline smoke 연결

C:\Users\okqkf\ar-bond-worktrees\next-aar-build
  branch agent/next-aar-build
  73c5538 feat(android): package native bond AAR

C:\Users\okqkf\ar-bond-worktrees\next-netns-exec
  branch agent/next-netns-exec
  7f86abb fix(ci): netns 수락 테스트 cleanup 범위 제한
```

세 커밋은 아직 `agent/mvp-integration`에 통합하지 않았다. push하지 않는다.

## 3. 현재 구현된 사실

통합 HEAD `1c51556`에는 다음이 포함되어 있다.

- Rust protocol/auth/session/dedup/fast-health/scheduler 코어.
- logical session과 second-leg attach.
- actual dual-loopback Quinn harness.
- Linux relay/TUN/nftables/netns 코드와 acceptance script.
- PC agent Wintun/Linux backend, local mTLS, route transaction.
- Android UniFFI와 Android `Network.bindSocket → fd dup/detach → Rust ownership`
  기반.
- 기존 loopback acceptance:

```text
LOOPBACK_SMOKE_OK positive wrong-cert wrong-token preauth-data early-data non-loopback
```

후속 `d5d6404`는 실제 두 프로세스에서 8개 QUIC DATA와 relay pipeline을 통과했다.

```text
REAL_QUIC_AGENT_OK real_quic=true packets=8 bytes=160 reports=8 alpn=ar-bond/1
REAL_QUIC_RELAY_OK real_quic=true packets=8 bytes=160 injected=8 reports=8 \
  sink=memory tun=false egress=false pipeline=dedup-inject-report
```

여기서 UDP/QUIC/TLS, enrollment, DATA, dedup, inject commit, DELIVERY_REPORT는
실제다. 마지막 sink는 memory이므로 PC TUN, relay `arbond0`, NAT, 인터넷 egress,
downlink는 아직 증명하지 않았다. 이 localhost smoke를 더 확장하지 않는다.

후속 `73c5538`은 NDK 27.1.12297006에서 `arm64-v8a`와 `x86_64`를 실제 빌드하고
AAR `assembleRelease`에 성공했다.

```text
SHA-256:
a35e0ab06085022c474581f720b14f63243ee18ae2592e924daf62a18f5af156
```

생성물은 커밋하지 않았고 테스트 코드도 추가하지 않았다. 다만 아래 §5의 교정이
통합 전에 필요하다.

후속 `7f86abb`은 netns 이름을 실행별로 분리하고 실제 생성한 namespace만 cleanup해
기존 스크립트의 오삭제 위험을 줄였다. 현재 PC에는 WSL distro가 없고 Docker daemon도
없어 Linux TUN/nft/netns는 `EXEC PENDING`이다.

## 4. 현재 완료로 간주하면 안 되는 항목

- Android `RoutingForegroundService`가 AAR engine을 실제 구동하지 않는다.
- Android native engine의 bound fd endpoint가 실제 relay enrollment/attach/data loop와
  완전히 연결되었다는 실기기 증거가 없다.
- Android local mTLS listener와 PC agent TUN loop가 실제 end-to-end로 연결되지 않았다.
- relay 일반 `serve`의 `arbond0` write/read와 NAT/SNAT 인터넷 egress가 실제 Linux에서
  실행되지 않았다.
- 실제 Pixel/스마트폰 AAR load, screen-off, WiFi/cellular 두 leg 동시 READY 증거가 없다.
- dual-loopback 성공은 실제 WiFi↔cellular 전환 성공이 아니다.
- estimator 자동 정책과 production UI는 아직 우선순위가 아니다.

## 5. 첫 작업: 중단된 후속 커밋 일단락

새 기능 전에 다음을 끝낸다.

### 5.1 AAR 커밋 `73c5538` 교정

동일 branch/worktree에서 한 개의 교정 커밋으로 처리한다.

1. `build-aar.ps1`의 사용자별 NDK/Gradle wrapper 기본 경로를 제거한다.
2. NDK는 explicit `-NdkHome` → `ANDROID_NDK_HOME`/`ANDROID_NDK_ROOT` →
   `ANDROID_SDK_ROOT`/`ANDROID_HOME` 아래 pin `27.1.12297006` 순으로 찾는다.
3. Gradle wrapper는 repo-local wrapper가 없으면 명시적 인자를 요구하고 정확한 오류로
   중단한다. 공백·한글 경로를 안전하게 처리한다.
4. cargo-ndk/cargo invocation에 `--locked`를 실제 전달한다.
5. process 환경변수를 변경하면 `try/finally`로 원복한다. 가능하면 child process에만
   적용한다.
6. flat AAR은 Maven POM metadata를 전달하지 않으므로 Android consumer가 다음을
   명시적으로 함께 의존하도록 README/인수인계를 고친다.

```kotlin
implementation(files("libs/ar-bond-android-release.aar"))
implementation("net.java.dev.jna:jna:5.17.0@aar")
```

7. 사용자 lifecycle 메서드는 `dispose()`다. 문서와 주석의 사용자 `destroy()` 표현을
   고치고 `drain/stop → dispose → generated close/destroy` 의미를 명확히 한다.
8. 실제 AAR을 한 번 다시 빌드해 두 ABI, entries, SHA를 확인한다. 생성 `.so`, `.aar`,
   `.gradle`, `target`은 커밋하지 않는다.

### 5.2 `d5d6404` 독립 검토

다음만 검토하고 문제가 없으면 통합한다.

- smoke option은 loopback에서만 허용되는가.
- production relay `serve` 기본 동작을 바꾸지 않는가.
- cert/token/ALPN/enrollment 검증을 약화하지 않는가.
- DATA와 DELIVERY_REPORT를 단순 count가 아니라 packet/context에 맞춰 검증하는가.
- timeout과 종료가 bounded인가.
- secret이 marker/log에 나오지 않는가.
- `OK`가 실제 모든 packet 처리 전 출력될 수 없는가.
- memory sink/TUN/egress 경계가 출력에 명확한가.

P0/P1이면 수정한다. P2는 실제 수직 경로를 막을 때만 지금 수정하고 나머지는 기록한다.

### 5.3 `7f86abb` 검토

- namespace collision을 fail-closed하는가.
- 스크립트가 이번 실행에서 생성하지 않은 namespace를 삭제하지 않는가.
- signal/중간 실패에서도 cleanup 범위가 정확한가.
- host firewall/default route/DNS를 영구 변경하지 않는가.

### 5.4 통합

검토가 끝난 세 커밋만 `agent/mvp-integration`에 cherry-pick한다. 충돌을 기계적으로
해결하지 말고 의미를 확인한다. 로컬 커밋만 만들고 push/PR/force-push/history rewrite는
하지 않는다.

## 6. 실제 제품 구현 순서

아래 순서가 단일 critical path다. 옆 기능을 늘리지 않는다.

### Gate A — Android native engine을 앱에서 실제 구동

1. 교정된 AAR와 JNA를 Android 앱이 소비하도록 한다.
2. artifact semantic version과 SHA-256을 Android 저장소에 기록한다.
3. `RoutingForegroundService` lifecycle에서 engine create/start/drain/stop/dispose를
   정확히 연결한다.
4. service 재시작·실패에서 fd/thread/native handle이 남지 않게 한다.
5. relay cert/token/endpoint는 BuildConfig 또는 명시적 로컬 파일/asset로 주입한다.
   secret·실제 token·private key를 소스나 커밋에 넣지 않는다.
6. AAR load와 native `self_test`는 기기 smoke의 일부로 한 번만 사용한다. 이것만
   성공했다고 tunnel 성공으로 보고하지 않는다.

Gate A 완료 증거:

- `assembleDebug` 성공.
- 실제 Android 기기 또는 emulator에서 `.so` load와 native self-test 성공.
- 가능하면 실제 Android `Network`에 bind한 UDP fd를 Rust가 인수하고 leg generation을
  만든 로그.
- 기기가 없으면 APK build까지만 `DEVICE FIELD PENDING`으로 남긴다.

### Gate B — Android leg가 실제 relay에 연결

현재 binding의 `add_leg()`가 Quinn endpoint ownership까지만 구현됐는지 먼저 확인한다.
그렇다면 endpoint 생성 성공을 tunnel 성공으로 오인하지 말고 다음 실제 연결을 붙인다.

1. 지정 relay endpoint로 TLS 1.3/ALPN `ar-bond/1` 연결.
2. cert/SPKI pin과 enrollment token 검증.
3. first-leg logical session attach.
4. persistent control stream과 QUIC DATAGRAM read/write loop.
5. cancellation, bounded queue, drain/join.
6. WiFi와 cellular 각각 새 socket, endpoint, connection, generation 사용.

Gate B 완료 증거:

- Android에서 실제 relay process로 3개 이상의 구분 가능한 DATA를 전송.
- relay가 실제 session/tunnel context로 받고 DELIVERY_REPORT를 돌려줌.
- Android log에 secret 없이 leg/generation/packet count가 남음.

### Gate C — PC agent와 Android local link 연결

1. PC TUN/Wintun backend의 실제 read/write loop를 활성화한다.
2. PC↔Android `ar-bond-local/1` mutual TLS listener/client를 실제로 연결한다.
3. Android는 PC packet의 packet_id/envelope를 임의 재작성하지 않는다.
4. route apply는 journal 후 적용하고 실패·종료 시 역순 rollback한다.
5. queue는 bounded하며 USB/local link failure가 relay leg 상태를 오염시키지 않는다.

Gate C 완료 증거:

- PC TUN에 주입한 여러 IPv4 packet이 Android native engine까지 실제 도착.
- downlink가 Android local link를 거쳐 PC TUN에 돌아옴.
- 중간 실패 후 PC route/DNS가 baseline으로 복구됨.

### Gate D — relay TUN과 인터넷 egress

Linux host, WSL distro 또는 승인된 VPS에서만 실행한다.

1. `arbond0` 생성과 relay TUN fd ownership.
2. uplink:
   `QUIC DATA → context/IP validate → dedup/reassembly → TUN write success →
   delivered commit → DELIVERY_REPORT`.
3. downlink:
   `TUN read → packetization → scheduler leg → QUIC DATA → PC TUN`.
4. scoped nftables table와 SNAT/NAT.
5. cleanup 후 namespace/nft/route residue가 없는지 확인.

Gate D 완료 증거:

- 실제 Linux netns acceptance 또는 VPS에서 PC packet이 relay `arbond0`를 통과.
- PC에서 고정 relay egress IP로 ping/HTTP 또는 최소 UDP echo 왕복.
- memory sink가 아닌 `tun=true`, `egress=true` 증거.

현재 로컬에는 WSL distro/Docker daemon이 없으므로 설치·daemon 시작·관리자 변경은
사용자 승인 없이는 하지 않는다. 환경이 없으면 코드와 명령을 준비하고 `EXEC PENDING`
으로 남긴다.

### Gate E — single-leg 실제 왕복

Gate A~D를 연결한다.

```text
PC TUN → Android local mTLS → Android WiFi 또는 cellular QUIC leg
→ relay arbond0/NAT → Internet → reverse path → PC TUN
```

한 경로로 실제 왕복이 통과하기 전 dual-leg 정책이나 estimator UI를 확장하지 않는다.

### Gate F — 실제 dual-leg와 수동 전환

1. WiFi와 cellular connection을 동일 logical session에 attach.
2. 두 leg가 동시에 READY인지 확인.
3. manual primary selection으로 WiFi→cellular, cellular→WiFi 전환.
4. 새 generation은 candidate로 검증 후 승격하고 이전 generation은 drain.
5. candidate 실패가 active leg를 끊지 않게 한다.

Gate F 완료 증거:

- 실제 기기에서 두 leg 동시 READY.
- 지속 ping/UDP/TCP flow 중 양방향 수동 전환.
- packet loss, 최대 연속 손실, 중단 시간 기록.

### Gate G — 1초 이하 전환 최적화

Gate F 이후에만 진행한다.

1. fast-health PROBE/DELIVERY_REPORT를 실제 leg runtime에 연결.
2. 경계 구간 packet duplication.
3. relay/PC authoritative dedup과 reorder.
4. make-before-break 자동 전환.
5. screen-off, MTU, battery/thermal/data overhead 측정.
6. 그 뒤 estimator slow policy를 연결한다.

## 7. 테스트·코드 증가 제한

1. 테스트 개수나 coverage 증가를 성과로 보고하지 않는다.
2. 링크, 상수, 파일 존재, 문자열, `PHASE`, scaffold를 검사하는 테스트는 만들지 않는다.
3. mock만 통과하고 실제 실행 경로를 늘리지 않는 테스트는 만들지 않는다.
4. 새 단위 테스트는 다음 고위험 불변조건에만 허용한다.
   - fd/native handle ownership과 double-close/leak
   - auth/cert/token/replay/secret redaction
   - delivered commit 전후 dedup 정확성
   - route/DNS rollback
   - generation stale callback과 active/candidate 안전성
5. 수직 단계마다 테스트 모음 대신 실제 프로세스·netns·기기 acceptance 하나를 둔다.
6. 개발 중에는 영향 crate/module의 build, fmt, clippy와 가장 가까운 smoke만 실행한다.
7. 전체 Rust/Android 회귀는 통합 커밋 직전에 한 번만 실행한다.
8. 실패를 고칠 때 재현 테스트가 꼭 필요하지 않으면 새 테스트 대신 기존 acceptance를
   강화한다.
9. 각 커밋 보고에 production/build/test LOC를 분리한다.
10. 테스트 LOC가 늘면 잡는 실제 장애를 한 문장으로 설명한다.

## 8. 구현 원칙

- 기존 protocol, ADR, Kotlin oracle, Rust wire format을 임의 변경하지 않는다.
- TLS/cert/token 검증을 비활성화하지 않는다.
- 운영 코드에 anonymous/insecure fallback을 넣지 않는다.
- secret, token, key, private cert를 source/log/commit/CLI argument에 넣지 않는다.
- packet hot path를 Kotlin byte-array FFI 왕복으로 만들지 않는다.
- Android physical leg마다 독립 bound fd와 Quinn connection을 사용한다.
- same fd rebind, old generation fd 재사용, Kotlin/Rust 동시 fd ownership을 금지한다.
- unbounded channel, detached task, 성공 종료 후 background task 잔존을 금지한다.
- 실제 TUN write 성공 후에만 delivered commit한다.
- 구현이 없는 상태를 telemetry/UI/documentation으로 가리지 않는다.
- 대규모 리팩터링, 이름 정리, speculative abstraction은 critical path를 막을 때만 한다.

## 9. Git·작업 공간 규칙

- 기존 dirty 문서를 보존한다.
- 서로 다른 작업자는 서로 다른 worktree와 비중첩 파일 범위를 사용한다.
- 한 커밋에는 한 목적만 넣는다.
- conventional commit 스타일을 따른다.
- local commit은 허용하지만 push, PR, force-push, history rewrite는 하지 않는다.
- `git reset --hard`, 광범위 restore/clean, 기존 untracked file 덮어쓰기를 하지 않는다.
- 생성 AAR/so/target/.gradle/secret을 commit하지 않는다.
- 외부 설치, WSL/Docker/VPS/admin network 변경이 필요하면 중단하고 정확한 승인 항목을
  보고한다.

## 10. Opus 작업자 사용 규칙

병렬화가 실제 시간을 줄일 때만 최대 3명을 사용한다. 권장 분리는 다음과 같다.

- Opus A: AAR 교정 + Android Gradle/service/native lifecycle.
- Opus B: PC agent local link/TUN + Android native relay data-loop 연결.
- Opus C: relay Linux TUN/NAT/netns 실행과 cleanup.

단, shared protocol/session/runtime 파일을 동시에 수정하게 하지 않는다. Fable5가 먼저
공유 계약을 고정하고 작업 범위를 배정한다. 각 작업자는 자기 branch에 로컬 commit만
만들고, Fable5가 diff를 검토한 뒤 통합한다.

## 11. 매 작업 단위 보고 형식

각 작업 단위가 끝날 때 다음을 정확히 보고한다.

1. 실제 제품 경로에서 새로 연결된 구간.
2. 수정한 문제와 원인.
3. 변경 파일과 commit hash.
4. production/build/test LOC.
5. 실행한 명령과 exit code.
6. 실제 관찰한 marker·packet count·TUN/egress 여부.
7. 실제인 부분과 mock/memory/loopback인 부분.
8. 새 테스트가 있다면 왜 반드시 필요한지.
9. push/PR/admin/external mutation 여부.
10. `FIELD PENDING`, `EXEC PENDING`, `VPS PENDING`.
11. 다음 한 개의 critical-path 작업.

## 12. 완료 표현

다음 표현을 구분한다.

- AAR build 성공 ≠ Android 기기 구동 성공.
- native self-test 성공 ≠ relay tunnel 성공.
- real QUIC memory sink 성공 ≠ TUN/인터넷 성공.
- Linux netns 성공 ≠ Pixel dual-leg 성공.
- dual-loopback 성공 ≠ 실제 WiFi↔cellular 전환 성공.
- 수동 전환 성공 ≠ 1초 이하 자동 전환 SLA 성공.

실행하지 않은 단계는 절대 PASS로 기록하지 않는다.

## 13. 지금 바로 시작할 순서

1. 모든 worktree status와 commit을 확인하되 기존 변경을 수정하지 않는다.
2. §5의 AAR 교정과 두 커밋 독립 검토를 완료한다.
3. 검증된 세 커밋을 `agent/mvp-integration`에 로컬 통합한다.
4. Gate A와 Gate B를 연결해 Android build/device-ready 상태를 만든다.
5. Gate C와 Gate D의 가장 짧은 실제 데이터 경로를 연결한다.
6. 외부 환경 없이 할 수 있는 작업을 끝낸 뒤, 필요한 Pixel/Linux/VPS 입력을 정확히
   한 번 요청한다.
7. single-leg 실제 왕복을 통과하면 즉시 Gate F의 manual dual-leg로 이동한다.

계획만 작성하고 멈추지 말고, 안전하게 로컬에서 진행 가능한 구현·빌드·검토를 수행한다.
테스트를 늘리는 방향으로 시간을 쓰지 말고 실제 라우팅 앱 데이터 경로를 닫는 데
집중한다.

---
