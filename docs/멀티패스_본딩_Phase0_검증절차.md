# 멀티패스 본딩 Phase 0 검증 절차

## 1. 이 검증이 확인하는 것

Phase 0는 Android가 보유한 WiFi `Network`와 cellular `Network`를 **동시에 별도 경로로 사용할 수 있는지** 확인하는 사전 게이트다. 앱은 각 경로에 고정한 UDP 소켓으로 1,200바이트 난수를 전송하고, 같은 바이트가 그대로 돌아온 경우에만 해당 leg를 `READY`로 표시한다.

이 단계에서 말하는 “릴레이 주소”는 일반 웹 사이트나 기존 HTTPS API 주소가 아니다. 운영자가 직접 관리하는 VPS 또는 서버의 공인 호스트명/IP이며, 그 서버의 **UDP 443 포트**에는 수신한 데이터그램을 바이트 단위로 그대로 돌려주는 exact-echo 서비스가 있어야 한다. 일반 QUIC/HTTPS 서버는 임의 UDP 데이터그램을 echo하지 않으므로 대신 사용할 수 없다.

현재 Phase 0에는 인증과 암호화가 없다. exact-echo 서비스는 검증 시간에만 열고, 가능하면 방화벽 허용 범위와 패킷 속도를 제한한다. 이는 장기 운영용 QUIC relay가 아니다.

## 2. 현재 구현의 안전한 기본값

- `bondProbeHost`를 지정하지 않은 기본 빌드는 Phase 0가 비활성화된다.
- 이때 화면에는 `릴레이 미설정`이 표시되고, Phase 0용 screen monitor, dual-leg probe, partial wake lock은 생성하거나 사용하지 않는다.
- 따라서 **Phase 0 기능이 만드는 외부 트래픽은 0바이트**다. 단, 서비스를 시작하면 기존 `PathProber`의 경로 품질 측정 트래픽은 별도로 발생할 수 있다.
- `bondProbePort`의 기본값은 443이지만, host가 비어 있으면 port만으로 활성화되지 않는다.
- 주소는 APK의 `BuildConfig`에 컴파일되므로 설치 후 런타임에서 바꿀 수 없다. 주소를 바꾸려면 다시 빌드하고 설치한다.

## 3. 준비 사항

다음 조건을 모두 준비한다.

1. 운영자가 통제하는 공인 VPS 한 대와 그 VPS를 가리키는 호스트명 또는 IP
2. VPS 인바운드 방화벽의 UDP 443 허용 및 반환 경로
3. WiFi에 연결되어 있으면서 mobile data도 사용 가능한 Android 기기
4. 앱의 root 권한 승인
5. USB 테더링으로 Android에 연결한 PC
6. `adb`에서 보이는 디버그 기기

현재 서비스는 USB 테더 인터페이스를 `ip -o link show`로 우선 확인한다. 따라서 root 권한이 없거나 기기/OEM에서 `ncm0`, `rndis0`, `usb*`, `eth*` 계열 인터페이스가 보이지 않으면 Phase 0 probe를 시작하지 않는다.

### 3.1 임시 exact-echo 서버의 동작 규약

서버는 다음 규약만 만족하면 된다.

- UDP 443에서 수신한다.
- 1,200바이트 데이터그램만 동일한 송신자 주소로 돌려준다.
- payload를 변경하거나 접두사·길이 필드를 추가하지 않는다.
- 테스트 로그에는 송신자 주소와 길이만 남기고 payload는 남기지 않는다.

예를 들어 VPS에서 다음과 같은 최소 Python 프로그램으로 일회성 gate를 만들 수 있다. 공개 reflector로 계속 운영하지 말고 테스트 후 종료한다. 443 같은 privileged port를 여는 권한과 방화벽 설정은 VPS 운영 정책에 맞게 부여한다.

```python
#!/usr/bin/env python3
import socket
import time

sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
sock.bind(("0.0.0.0", 443))

while True:
    payload, peer = sock.recvfrom(2048)
    if len(payload) != 1200:
        continue
    sock.sendto(payload, peer)
    print(time.strftime("%Y-%m-%dT%H:%M:%S%z"), peer, len(payload), flush=True)
```

호스트명을 사용할 경우 두 Android 경로에서 해석 가능한 A 레코드를 권장한다. IPv6만 게시하려면 echo 서버와 방화벽도 IPv6를 함께 지원해야 한다.

## 4. relay 주소를 넣어 빌드하기

아래 PowerShell 예시의 `phase0-relay.example.invalid`는 실수로 외부 서버에 접속하지 않도록 한 **비동작 placeholder**다. 실제 검증에서는 이를 운영자가 통제하는 VPS 호스트명 또는 IP로 반드시 교체한다. `https://` 같은 scheme, 경로, 사용자 정보는 넣지 않는다.

```powershell
$BondProbeHost = 'phase0-relay.example.invalid' # 실제 operator VPS 주소로 교체
$BondProbePort = 443

.\gradlew.bat "-PbondProbeHost=$BondProbeHost" "-PbondProbePort=$BondProbePort" `
    :app:assembleDebug :app:testDebugUnitTest :estimator:test --stacktrace
```

빌드와 테스트가 통과하면 같은 property로 디버그 APK를 설치한다. 프로젝트의 build directory는 비ASCII 경로에서 임시 ASCII 경로로 이동할 수 있으므로 APK 경로를 직접 추측하지 않고 Gradle install task를 사용한다.

```powershell
.\gradlew.bat "-PbondProbeHost=$BondProbeHost" "-PbondProbePort=$BondProbePort" `
    :app:installDebug --stacktrace
```

`bondProbePort`가 정수가 아니거나 1..65535 범위를 벗어나면 Gradle 구성 단계에서 빌드가 실패한다. host에 scheme이나 경로를 넣은 경우 앱 화면에 `릴레이 설정 오류`가 표시된다. endpoint는 비밀번호가 아니지만 환경별 주소를 저장소의 `gradle.properties`에 커밋하지 말고, 위와 같이 `-P` 인자로 주입하는 편이 안전하다.

## 5. 실행 절차

1. VPS의 exact-echo 서비스를 시작하고 UDP 443이 열려 있는지 확인한다.
2. Android에서 WiFi를 연결하고 mobile data를 켠다. 두 경로를 하나의 VPN으로 강제 합류시키는 설정은 검증 중 해제한다.
3. 앱을 실행한다.

   ```powershell
   adb devices
   adb shell am start -n dev.jsketi.adaptiverouting/.MainActivity
   ```

4. 앱에 필요한 런타임 권한과 root 요청을 승인하고 감지 서비스를 시작한다.
5. **USB 테더를 연결하기 전** `멀티패스 본딩 준비 (Phase 0)` 카드가 `USB 테더 PC 연결 대기`를 표시하고, `화면 OFF 유지`가 비활성인지 확인한다. 이 구간에는 Phase 0 UDP echo가 발생하면 안 된다.
6. PC를 USB로 연결하고 Android의 USB 테더링을 켠다. 테더 인터페이스 감시 주기는 2초이므로 잠시 기다린다.
7. 카드에서 다음 변화를 확인한다.
   - `USB 테더`: `ncm0`, `rndis0`, `usb*` 또는 기기에서 선택된 실제 인터페이스
   - `WiFi leg`, `Cell leg`: `검증 중`에서 `READY`로 전환
   - 각 READY 상세: RTT, `1200B`, generation
   - `화면 OFF 유지`: `활성`
   - `Gate`: `양쪽 최근 UDP/443 1,200B echo 성공`
8. 화면이 켜진 동안 각 leg는 기본 5초 간격으로 다시 검증한다. 화면을 끄면 partial wake lock은 유지되며 probe 간격은 30초로 낮아진다. 화면 OFF 상태에서 최소 2회 주기가 이어지는지 확인한다.
9. USB 테더를 끄거나 케이블을 분리한다. 약 2초 안에 probe가 중지되고 partial wake lock이 해제되는지 확인한다.

WiFi와 cellular probe는 별도 worker에서 병렬 실행된다. hostname 해석은 `Network.getAllByName()`으로, UDP 소켓은 `Network.bindSocket()`으로 각 leg의 Android `Network`에 고정된다. 네트워크 handle이 교체되면 generation이 증가하며, 이전 generation에서 늦게 도착한 결과는 버린다.

## 6. adb와 구조화 로그로 관찰하기

### 6.1 서비스, 테더, wake lock

다음 명령은 앱 동작을 변경하지 않는 관찰 명령이다.

```powershell
adb logcat -v time "RoutingFgService:I" "TetherController:I" "NetworkWarmKeeper:I" "*:S"
```

다른 PowerShell 창에서 테더 인터페이스와 wake lock을 확인한다.

```powershell
adb shell su -c "ip -o link show"
adb shell dumpsys tethering
adb shell dumpsys power | Select-String 'bond-phase0|PARTIAL_WAKE_LOCK'
adb shell dumpsys connectivity | Select-String 'WIFI|CELLULAR|NetworkAgentInfo'
```

`dev.jsketi.adaptiverouting:bond-phase0` wake lock은 **relay가 설정되고 USB 테더 인터페이스가 감지된 동안에만** 보여야 한다. USB 분리 후에도 남아 있으면 실패다.

### 6.2 `LEG` JSONL 이벤트

Phase 0 결과는 `files/diag/diag-*.jsonl`에 `cat=LEG`, `event=phase0_udp_echo`로 기록된다. `READY` 이벤트에는 `leg`, `networkHandle`, `generation`, `attempt`, `rttMs`, `payloadBytes=1200`이 포함된다. 실패에는 `error`가 포함된다. 정상 이벤트는 최대 5초 뒤 flush될 수 있다.

디버그 APK는 `run-as`로 읽을 수 있다.

```powershell
$PackageName = 'dev.jsketi.adaptiverouting'
Start-Sleep -Seconds 6
$DiagFiles = adb shell run-as $PackageName ls files/diag

foreach ($DiagFile in $DiagFiles) {
    $Name = $DiagFile.Trim()
    if ($Name -like 'diag-*.jsonl') {
        adb exec-out run-as $PackageName cat "files/diag/$Name" |
            Select-String '"cat":"LEG"|"event":"bond_phase0|"event":"bond_wake_lock"'
    }
}
```

앱의 진단 ZIP 내보내기를 사용하면 같은 JSONL과 프로세스 logcat을 함께 보관할 수 있다. VPS 쪽에서는 payload를 저장하지 않고 송신자 주소, 수신 시각, 1,200바이트 길이만 관찰한다. WiFi와 cellular의 공인 NAT 주소가 서로 다르면 두 source가 보이는 것이 추가 근거가 된다. 통신사 또는 VPN 정책 때문에 공인 주소가 같을 수 있으므로, 공인 source 주소만으로 leg 바인딩 성공/실패를 단정하지 않는다.

## 7. 판정 기준

### PASS

다음을 모두 만족해야 Phase 0 gate를 통과한 것으로 본다.

1. USB 연결 전 Phase 0 패킷이 발생하지 않고 wake lock이 잡히지 않는다.
2. USB 연결 후 WiFi와 cellular 모두 `READY`가 된다.
3. 두 leg의 최근 성공 이벤트에 서로 독립된 유효 `networkHandle`, `payloadBytes=1200`, 유한한 RTT가 있다.
4. VPS가 두 leg의 exact-echo 요청을 수신하고 동일한 1,200바이트를 반환한다.
5. 화면 OFF에서도 30초 cadence로 성공이 이어지고 wake lock이 유지된다.
6. USB 분리 후 probe가 중지되고 wake lock이 해제되며 새 Phase 0 패킷이 더 발생하지 않는다.

### FAIL 또는 보류

| 관찰 | 의미와 우선 확인 항목 |
|---|---|
| `릴레이 미설정` | `bondProbeHost` 없이 빌드한 안전 기본 상태다. 실패가 아니라 `DISABLED`다. |
| `USB 테더 PC 연결 대기`가 계속됨 | root 승인, USB 테더링 상태, `ip -o link show`의 tether iface를 확인한다. |
| leg `경로 없음` / `UNAVAILABLE` | 해당 WiFi 또는 cellular `Network` handle이 없다. 연결 상태와 mobile data를 확인한다. |
| `udp_timeout` | VPS process, UDP 443 방화벽, carrier/WiFi의 UDP 차단, 반환 NAT 경로를 확인한다. |
| `dns_no_addresses` 또는 DNS 예외 | 해당 leg에서 hostname을 해석하지 못했다. DNS/A 레코드를 확인하거나 통제된 IP로 분리 진단한다. |
| `echo_mismatch` | 서버가 payload 또는 길이를 변경했다. 일반 QUIC/HTTPS 서버를 echo 서버로 잘못 사용하지 않았는지 확인한다. |
| 한 leg만 `READY` | gate 미통과다. 실패 leg의 `LEG.error`, 경로별 방화벽/UDP 정책을 확인한다. |
| USB 분리 후 wake lock 유지 | lifecycle 실패다. 서비스를 중지해 lock을 해제하고 로그와 재현 절차를 보관한다. |

## 8. 아직 구현되지 않은 경계

Phase 0 PASS는 “두 Android 물리 경로에 동시에 UDP 소켓을 고정할 수 있다”는 뜻일 뿐, 네트워크 마이그레이션 완성을 뜻하지 않는다.

현재 실제 데이터 평면에는 다음이 아직 연결되어 있지 않다.

- TLS 인증, QUIC handshake/connection, QUIC DATAGRAM을 처리하는 운영 relay
- 두 leg에서 받은 중복 패킷의 relay-side dedup, 순서 복원, 고정 egress와 반환 경로
- PC 트래픽을 캡처·주입하는 PC TUN agent와 Android-릴레이 간 세션
- 실경로 PMTU 탐색과 live transport의 fragmentation/reassembly 적용
- 경계 구간의 실제 PC 패킷 복제 전송과 application delivery ACK
- 기존 TCP/UDP 세션의 5-tuple/외부 IP를 유지하는 종단 간 세션 보존

따라서 이 단계만으로 WiFi↔cellular 전환 중단시간 1초 이하를 보장할 수 없다. 현재 endpoint는 단순한 Phase 0 UDP echo 서버이고, 최종 구조에는 별도의 **인증된 QUIC bonding relay**와 PC TUN 데이터 평면이 필요하다. MoQ도 QUIC을 기반으로 할 수 있지만 미디어 object 전송 프로토콜이고, 여기서 설계한 것은 임의 IP 패킷의 경로 본딩·중복 제거·고정 egress를 위한 별도 세션 계층이므로 같은 프로토콜은 아니다.
