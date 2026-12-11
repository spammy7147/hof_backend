# HOF backend

## 시나리오 테스트

`./gradlew test`(Windows에서는 `.\gradlew.bat test`)로 Jenkins 배포 전과 같은 통합 테스트 스위트를 실행한다.

- **빠른 순수 단위 테스트 (40개 스위트, 460건)**: Spring·DB 없이 HTML/폼 파서, 자동화 대상 선택·수렴 정책, 암호화·JWT, API/이벤트 직렬화 계약을 검증한다.
- **단일 공유 컨텍스트 시나리오 테스트 (9개 스위트, 44건)**: `ScenarioTestSupport`로 Spring `ApplicationContext`를 1회만 기동하고 테스트마다 DB·고정 시계·외부 게이트웨이·인메모리 상태를 초기화해 대표 여정과 치명적 실패·경합 경로를 검증한다.
  - 인증·릴리스·실패 경로: 로그인/세션 갱신/로그아웃, `401`/`403`/`404`/외부 장애 시 무오염, Android 릴리스 등록·업데이트 조회·APK 다운로드
  - 자동화 복구·판단·관측: 시작 복구, 상위/동일 항목 보류 격리, 낚시·전투맵·레이어드 복구, 자택·캐릭터·전투 로그·수동 전투 제출
  - 핵심 쓰기 경합: 리프레시 토큰 동시 회전·재사용 패밀리 폐기(`409`/`401`), 계정 작업권(lease) 동시 획득, 런타임 실행권·동시 완료·outbox 원자성

### 테스트 속도 예산과 기준선

- **실측 기준선** (`.\gradlew.bat test --rerun-tasks --info`, 2026-12-11): 49개 스위트 504건 통과(실패·오류·스킵 0건), Spring `ApplicationContext` 기동 **1회**(14.59s), JUnit 합계 **32.65s**(순수 단위 8.61s + 시나리오 24.04s), 콜드 컴파일 포함 Gradle 전체 2m 32s.
- **속도 예산(Test Budget)**: 공유 Spring 컨텍스트 기동 **1회**와 JUnit 합계 **60초 이내**를 유지한다. 새 통합 검증은 별도 컨텍스트 설정을 만들지 않고 기존 도메인 시나리오에 슬라이스로 추가하며, 예산에 근접하면 중복 정리부터 우선한다.

## Runtime profile

- `dev`: 홈서버 PostgreSQL·Kafka·Redis 설정을 사용하지만 캡차 push event를 만들지 않는다.
- `prod`: 같은 인프라를 사용하며 캡차 push outbox, Firebase Admin과 push consumer를 활성화한다.

로컬 실행은 `SPRING_PROFILES_ACTIVE=dev`를 사용한다. Jenkins 운영 배포는 `SPRING_PROFILES_ACTIVE=prod`와
Secret file credential `hof-spammy-fcm`을 사용한다. Android 앱의 `google-services.json`은 FCM token을
받기 위한 앱 빌드 설정이고, Jenkins Secret file은 백엔드가 FCM을 보내기 위한 Admin SDK 자격증명이다.
두 JSON 파일을 서로 바꾸거나 저장소에 커밋하지 않는다.

## 통합 자동화 동작

Backend 또는 Kafka가 재시작되면 DB recovery scan이 `PENDING`, `RUNNING`, 실행 시각이 지난 job을 다시 Kafka에 넣는다. `WAITING_CAPTCHA`와 `PAUSED`는 사용자의 인증 또는 재개 전까지 실행하지 않는다. DB가 진행 상태의 원본이고 Kafka는 계정을 깨우는 용도이므로 중복 메시지는 계정 lease와 action checkpoint로 직렬화한다.

### 세션 기반 요청 절감

자동화는 퀘스트·전투맵·모험맵의 논리 작업을 DB 세션으로 유지한다. 재료나 쿨타임을 기다리는 대상은 `nextCheckAt` 전까지 HOF를 조회하지 않으며, 관련 전리품 신호가 들어오거나 기본 30분 보정 시각이 되면 해당 대상만 다시 확인한다. Redis는 정확성의 원본이 아닌 만기 인덱스 가속 용도다.

전투맵 사이클은 HOF의 1회 전투 또는 3회 묶음 전투 한 번을 완료한다. 확인된 승리를 일일 진행량에 반영하고 판단 순서의 처음으로 돌아간다.

전투맵 묶음의 **최소 잔여 Time**은 전투 비용을 쓰고 계정에 남겨야 할 선택적 하한이다. 설정하면 현재 추정 Time이 실제 전투 비용과 하한의 합 이상이어야 한다. 설정을 비우면 실제 전투 비용(1회 100 Time, 3회 300 Time)만 충족하면 된다. 일일 승리 목표가 3회 이상 남고 해당 맵에서 3회 전투가 가능하며 필요한 Time도 있으면 3회 묶음 전투를 선택한다. 그 외에는 1회에 필요한 Time을 충족하면 1회를 선택한다.

1회에 필요한 Time이 부족하거나 현재 Time을 관측하지 못하면 이번 판단에서 해당 전투맵 묶음을 건너뛰고 다른 자동화 항목의 판단을 계속한다. 다음 확인 시각으로 1회에 필요한 Time에 도달할 예상 시각을 판단 이력에 남긴다. 최대 Time으로도 조건을 충족할 수 없으면 보정 간격을 적용하고, 현재 Time을 관측하지 못하면 10초 뒤를 기록한다.

- `HOF_AUTOMATION_REDIS_ENABLED=false` (기본값): Redis 연결 없이 DB 인덱스만 사용한다.
- `HOF_AUTOMATION_REDIS_ENABLED=true`: Spring Data Redis 접속 정보를 설정하며, 만기 시각을 `hof:automation:due` Sorted Set에 미러링한다. 반환 대상은 실행 전 DB에서 다시 검증한다.
- `HOF_AUTOMATION_RECONCILIATION_INTERVAL=30m`: 재료, 알 수 없는 퀘스트 쿨타임, 전투맵의 최대 Time 부족에 적용하는 보정 간격이다.
- `HOF_AUTOMATION_RECONCILIATION_JITTER=2m`: 계정별 보정 요청이 한 시점에 몰리는 것을 줄이는 최대 지터다.
