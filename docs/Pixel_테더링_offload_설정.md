# Pixel USB 테더링 offload 설정

신규 테스터용 최소 절차는 [실기기_전환_테스트_빠른_시작.md](실기기_전환_테스트_빠른_시작.md)를 따른다.

## 적용 이유

이 앱의 빠른 테더링 전환 경로는 USB 입력 패킷을 `ip rule pref 20900`과
라우팅 테이블 `900`, 앱 소유 iptables NAT/FORWARD 체인으로 전달한다.

Pixel의 테더링 BPF offload가 활성화되면 일부 테더링 패킷이 이 iptables 경로를
통과하지 않을 수 있다. 앱은 잘못된 성공 판정을 피하기 위해
`mIsBpfEnabled: true`일 때 fast-path 설치를 거부한다.

2026-07-27 14:22 실기기 진단에서는 다음 순서가 확인됐다.

1. 셀룰러 Network 핸들은 Wi-Fi 종료 약 13초 전부터 활성 상태였다.
2. Wi-Fi 소실 후 약 147ms 만에 휴대폰 기본망이 셀룰러로 변경됐다.
3. 약 233ms 만에 앱도 셀룰러 전환을 요청했다.
4. 전환은 `tether eBPF offload enabled; fast path refused`로 실패했다.

따라서 당시 PC 연결 지연은 셀룰러 웜업 대기가 아니라 앱 fast-path가 비활성화된
상태에서 Android 기본 테더링 upstream 수렴을 기다린 결과다.

## 적용한 설정

2026-07-27에 루팅된 Pixel 8a에서 다음 값을 적용했다.

```sh
device_config put connectivity override_tether_enable_bpf_offload false
```

이 키는 `Settings.Global`이 아니라 DeviceConfig의 `connectivity` 네임스페이스에
있다. 값은 기기 전체 테더링에 적용된다. 로컬 저장값은 재부팅 후에도 남지만
DeviceConfig 원격 동기화가 수동 테스트 값을 지워 다시 `null`로 만들 수 있다.

다음 hardware offload 설정은 이번 조치 전부터 이미 `1`이었다.

```text
Settings.Global tether_offload_disabled=1
```

두 설정의 역할은 다르다.

- `override_tether_enable_bpf_offload=false`: 테더링 BPF offload 비활성화
- `tether_offload_disabled=1`: 테더링 hardware offload 비활성화

앱의 iptables fast-path에는 둘 다 비활성 상태가 필요하다. 처리량 감소 및
CPU·발열·배터리 사용 증가 가능성이 있으므로 일반 사용자에게 숨겨서 적용하면 안 된다.

## 전용 테스트 기기에서 값 고정

2026-07-27 재시험 전에 `override_tether_enable_bpf_offload`가 `false`에서 `null`로
돌아간 사례가 확인됐다. 당시 DeviceConfig 동기화 상태는 `none`이었다. Android 공식
문서에서도 장시간 수동 테스트 중 원격 flag 동기화가 로컬 값을 초기화할 수 있다고
설명한다.

루팅된 **전용 개발·시험 기기**에서만 다음 순서로 동기화를 고정한다.

```powershell
adb shell su -c "cmd device_config set_sync_disabled_for_tests persistent"
adb shell su -c "device_config put connectivity override_tether_enable_bpf_offload false"
adb shell su -c "settings put global tether_offload_disabled 1"
adb reboot
```

재부팅 후 기대값은 다음과 같다.

```powershell
adb shell su -c "cmd device_config get_sync_disabled_for_tests"
adb shell su -c "device_config get connectivity override_tether_enable_bpf_offload"
adb shell settings get global tether_offload_disabled
```

```text
persistent
false
1
```

`set_sync_disabled_for_tests persistent`는 `connectivity` 한 항목이 아니라 기기 전체
DeviceConfig 동기화를 중지한다. 따라서 개인용·일반 배포 기기에는 적용하지 않는다.
일반 기기에서는 앱 시작 시 두 offload 값을 검사하고 조건이 맞지 않으면 전환을
거부하면서 재설정·재부팅을 안내하는 방식이 안전하다.

- Android DeviceConfig 동기화 설명:
  <https://source.android.com/docs/core/connect/time#configure_a_device_using_the_device_config_service>
- Tethering BPF override 구현:
  <https://android.googlesource.com/platform/packages/modules/Connectivity/+/69b176143f05dd07864b25c9bc6d867a5e1144c2/Tethering/src/com/android/networkstack/tethering/TetheringConfiguration.java>

## 반영 및 확인

새 테스트 기기, 공장 초기화된 기기 또는 OS 업데이트가 적용된 기기는 아래 확인을
생략하지 않는다. Pixel 8a 외 기기에서는 동일 필드가 없거나 OEM 테더링 구현이 다를
수 있으므로 기대값과 실제 데이터 경로를 모두 확인하기 전에는 지원 기기로 판정하지 않는다.

DeviceConfig 변경 직후 구성값은 `enableBpfOffload: false`로 바뀌었지만 이미 생성된
NetworkStack 런타임의 `mIsBpfEnabled`는 계속 `true`였다. 정상 재부팅으로 런타임을
다시 생성한 뒤 아래 명령으로 확인한다.

```powershell
adb shell su -c "device_config get connectivity override_tether_enable_bpf_offload"
adb shell settings get global tether_offload_disabled
adb shell dumpsys tethering | Select-String "enableBpfOffload|mIsBpfEnabled|Offload disabled"
```

필수 기대값:

```text
override_tether_enable_bpf_offload = false
tether_offload_disabled = 1
enableBpfOffload: false
mIsBpfEnabled: false
Hardware offload: Offload disabled
```

2026-07-27 직접 NetworkStack 프로세스만 재시작하는 검증도 시도했으나 USB 테더링과
ADB가 함께 내려간 뒤 즉시 복구되지 않았다. 이 방법은 앱에서 자동 실행하지 않는다.

이후 사용자가 기기를 정상 재부팅했고 다음 값을 실측해 설정 반영을 확인했다.

```text
enableBpfOffload: false
mIsBpfEnabled: false
BPF offload: Polling not started
Hardware offload: Offload disabled
```

재부팅 전후 `boot_id`가 변경됐고 NetworkStack도 새 PID로 생성됐다. offload 준비
단계는 `PASS`이며, 앱의 실제 `pref 20900`/table `900` 활성화와 PC 전환 단절시간은
별도 실기기 전환 테스트로 확인한다.

## 원복

BPF override를 Android 기본값으로 되돌리려면 다음 명령을 실행하고 정상 재부팅한다.
위의 `persistent` 동기화 고정을 사용했다면 동기화도 함께 복원한다.

```powershell
adb shell su -c "device_config delete connectivity override_tether_enable_bpf_offload"
adb shell su -c "cmd device_config set_sync_disabled_for_tests none"
```

hardware offload까지 Android 기본값으로 되돌리려는 경우에만 다음 명령을 추가한다.
이 값은 이번 조치 이전부터 `1`이었으므로 원복 범위를 확인한 뒤 실행해야 한다.

```powershell
adb shell su -c "settings delete global tether_offload_disabled"
```

마지막으로 `adb reboot`를 실행하고 Android 기본 동작으로 복귀했는지 확인한다.

## 앱 구현 원칙

- fast-path 활성화 전에 두 offload 상태를 반드시 검사한다.
- 조건이 맞지 않으면 성공으로 표시하지 않고 필요한 설정과 재부팅을 UI에 안내한다.
- 앱이 NetworkStack 종료나 휴대폰 재부팅을 자동 실행하지 않는다.
- 실제 전환 성공은 `pref 20900`, table `900`, 앱 소유 iptables 체인과 PC 데이터
  재개 시각을 함께 확인한 뒤 판정한다.
