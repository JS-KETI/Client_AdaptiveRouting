# 적응형 라우팅 앱 — 설계 문서

| 문서 | 내용 | 상태 |
|---|---|---|
| [산출물A_시스템_상세설계.md](산출물A_시스템_상세설계.md) | 모듈 구조·프로브·FSM의 초기 설계. 구형 S1 전환부는 후속 문서로 대체됨 | 부분 대체 |
| [산출물B_신호예측_알고리즘_설계.md](산출물B_신호예측_알고리즘_설계.md) | ★ 신호 단기 예측 수학 알고리즘 — Kalman(등가속도) 상태추정, v·a 산출, 운동학 외삽, time-to-threshold 판정, MoQ 정량 비교, 검증 설계 | 초안 — 승인 대기 |
| [전환실행부_재설계_구현노트.md](전환실행부_재설계_구현노트.md) | S1 폐기, OS 기본망 선호 전환, verify/rollback/failsafe, 마이그레이션, 실기기 체크리스트 | 구현 반영 |
| [테더링_원자_전환_브리지_설계.md](테더링_원자_전환_브리지_설계.md) | offload 비활성 기기에서 forwarding/NAT를 미리 준비하고 pref-20900 한 규칙으로 전환하는 단기 IPv4 브리지 | 구현 반영·실기기 검증 대기 |
| [Pixel_테더링_offload_설정.md](Pixel_테더링_offload_설정.md) | Pixel의 BPF/hardware tether offload 비활성화, DeviceConfig 동기화 고정과 원복 | 실기기 적용 |
| [실기기_전환_테스트_빠른_시작.md](실기기_전환_테스트_빠른_시작.md) | 신규 테스터용 기기 설정·앱 실행·양방향 전환·증거 수집 최소 절차 | 실행 체크리스트 |
| [현재_상황_및_다음_작업.md](현재_상황_및_다음_작업.md) | rooted USB 테더 fast-path의 현재 실기기 상태와 다음 구현·검증 작업 | 최신 요약 |
| [멀티패스_본딩_무중단_전환_설계.md](멀티패스_본딩_무중단_전환_설계.md) | Dual-QUIC 본딩, 고정 VPS egress, packet 복제·dedup, PC agent/transparent mode, SLA·단계별 구현 | 상세설계 |
| [멀티패스_본딩_구현_인수인계_및_진행현황.md](멀티패스_본딩_구현_인수인계_및_진행현황.md) | 현재 커밋·검증 상태, MoQ 재사용 경계, 신규 Rust 저장소, Android/PC/relay 구현 티켓·gate·운영 인수인계 | 구현 기준 |
| [Fable5_Opus_3트랙_MVP_병렬구현_초기프롬프트.md](Fable5_Opus_3트랙_MVP_병렬구현_초기프롬프트.md) | Fable 5가 지휘하고 Opus 3개가 Linux relay·PC/Android edge·dual-leg runtime을 병렬 구현하기 위한 self-contained 초기 프롬프트 | 실행 지시 |
| [Fable5_실제_라우팅앱_MVP_구현재개_프롬프트.md](Fable5_실제_라우팅앱_MVP_구현재개_프롬프트.md) | 3트랙 결과 이후 실제 PC→Android→VPS 인터넷 경로와 WiFi↔cellular 전환 앱 완성을 우선하는 Fable5 재개 프롬프트 | 최신 실행 지시 |

상위 문서: `..\..\신호 품질 히트맵 & 이터넷 라우터\라우팅앱_구현플랜.md` (구현 플랜 · 확정 사항)
와이어프레임: `..\..\신호 품질 히트맵 & 이터넷 라우터\라우터 와이어프레임.png`
참고 소스: `C:\Users\okqkf\OneDrive\Desktop\MoQ\Client_Kotlin` (기존 검증 로직)

**승인 전 확인 필요**: 산출물 A §15의 결정 필요 사항 Q1~Q6 (프로브 서버, IPv6, PC DNS, 전환 범위, 알고리즘 채택, 필드 배포 경로).
