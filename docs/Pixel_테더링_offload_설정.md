# Pixel 테더링 offload 설정 변경

## 적용 대상

- 루팅된 전용 테스트 기기
- 새 기기, 공장 초기화 또는 OS 업데이트 후에는 다시 적용
- 검증 기기: Pixel 8a

## 1. DeviceConfig 동기화 고정

- 설정: 원격 동기화가 BPF 설정을 `null`로 되돌리지 못하게 고정
- 주의: 기기 전체 DeviceConfig 동기화를 중지하므로 전용 테스트 기기에서만 적용

```powershell
adb shell su -c "cmd device_config set_sync_disabled_for_tests persistent"
```

기대 출력 확인:

```powershell
adb shell su -c "cmd device_config get_sync_disabled_for_tests"
```

```text
persistent
```

## 2. BPF tether offload 비활성화

- 설정: 앱의 iptables fast-path와 충돌하는 BPF tether offload 비활성화

```powershell
adb shell su -c "device_config put connectivity override_tether_enable_bpf_offload false"
```

기대 출력 확인:

```powershell
adb shell su -c "device_config get connectivity override_tether_enable_bpf_offload"
```

```text
false
```

## 3. Hardware tether offload 비활성화

- 설정: hardware tether offload 비활성화

```powershell
adb shell su -c "settings put global tether_offload_disabled 1"
```

기대 출력 확인:

```powershell
adb shell settings get global tether_offload_disabled
```

```text
1
```

## 4. 설정 반영

```powershell
adb reboot
```

재부팅 후 USB 테더링을 다시 켠다.

## 5. 최종 확인

```powershell
adb shell su -c "device_config get connectivity override_tether_enable_bpf_offload"
adb shell settings get global tether_offload_disabled
adb shell dumpsys tethering | Select-String "enableBpfOffload|mIsBpfEnabled|Offload disabled"
```

필수 출력:

```text
false
1
enableBpfOffload: false
mIsBpfEnabled: false
Offload disabled
```

하나라도 다르면 앱 전환 테스트를 진행하지 않는다.

## 6. 앱 실행

1. USB 테더링을 켠다.
2. 앱 상단 `시작`을 누른다.
3. `실행 중`, `root 확보됨`을 확인한다.
4. `USB 테더 경로 제어 활성화`를 켠다.

## 7. 원복

```powershell
adb shell su -c "device_config delete connectivity override_tether_enable_bpf_offload"
adb shell su -c "cmd device_config set_sync_disabled_for_tests none"
adb shell su -c "settings delete global tether_offload_disabled"
adb reboot
```

신규 테스터의 전체 시험 순서는
[실기기_전환_테스트_빠른_시작.md](실기기_전환_테스트_빠른_시작.md)를 따른다.
