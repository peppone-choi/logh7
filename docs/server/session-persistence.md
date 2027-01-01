# 세션 checkpoint·journal 복구

작성: Peppone Choi · 2026-10-09 · LOGH-43

## 구현과 적용 범위

`FileSessionStore`는 현재 `SessionSimulation`의 전체 상태와 엔진의 elapsed, restartAt, revision, accepted/rejected 카운터를 보존한다. generation, 밀리초 나머지를 포함한 gameMillis, 전략/CP 카운터, 참가자의 세력·원본 여부·접속 상태, 제외 기록, 전투별 시작 시각과 tick, 종료 이유·대상·시각을 포함한다. 개수만 담은 `WorldSnapshot`은 복구 입력으로 사용하지 않는다. RNG나 전략 작업·조직·지도·재고는 현재 이 시뮬레이션에 없으며 이번 저장 형식에 추가했다고 주장하지 않는다.

공유 경계의 구현 담당은 `WorldEngine` 한 곳이다. 엔진 소유 `SessionDurability` 인터페이스로 persistence의 순환 의존을 피하고, `transitionSession`을 실시간 후보 계산과 저널 검증에 함께 쓴다. 기존 메모리/세대 marker 경로는 유지한다. 저장 경로에서는 세대 marker를 따로 advance하지 않고 전체 상태 저널을 세대의 단일 기준으로 사용한다.

서버 시작 시 `LOGH7_SESSION_STORE_DIR`를 저장소 밖의 로컬 디렉터리로 지정하면 실제 `app → WorldEngine → EngineGameAdmission → GameExchange` 입장 경로가 연결된다. 상위 디렉터리는 미리 존재해야 한다. 이 변수를 지정하지 않은 기본 실행에는 전체 세션 내구성이 없다. 새 저장소의 최초 generation은 기존 세대 marker에서 가져오며, 기존 저장소에서는 저널의 generation을 사용한다. marker와 캐릭터 파일은 전체 세션으로 자동 변환하지 않는다. 저장 경로를 끄고 오래된 marker로 되돌아가는 운영 전환에는 별도 마이그레이션이 필요하다.

## 기록·응답 순서

1. 이전 상태에서 분리된 후보를 계산한다. 잘못된 도메인 명령은 부분 변경을 버리고 거절 카운터만 기록한다.
2. 순번, 규칙 fingerprint, 명령, 전체 결과 상태, 입장 판정, 이벤트를 하나의 체크섬 frame으로 append한다.
3. 파일 `force(true)`가 반환하고 필요한 checkpoint 교체까지 성공한 다음 후보 상태를 게시한다.
4. 실제 입장 future를 완료한다. 그 후 gateway가 성공 `0x0206` ACK를 만들 수 있다. 이벤트 callback은 게시 후 호출한다.

append/force/checkpoint 오류 시 엔진 상태와 성공 ACK, 이벤트를 게시하지 않는다. 해당 엔진의 후속 변경도 차단한다. 파일에 쓰였지만 응답하지 못한 명령이 다음 부팅에서 복원될 수 있다. 성공 응답이 없다는 이유로 같은 프로세스에서 다시 append하지 않는다. 이 구현은 클라이언트 업무 명령의 멱등 키나 응답 재전송을 제공하지 않는다.

운영 API의 `GET /health`는 정상 엔진에 200 `ok`, 저장 commit 또는 commit 뒤 처리 실패로 변경이 차단된 엔진에 503 `engine storage failed`를 반환한다. actor 또는 ticker가 종료되면 저장 실패 여부보다 우선하여 503 `engine stopped`를 반환한다. 이 관측은 자동 재시작·복구를 수행하지 않으며, `close()`는 비동기이므로 종료 직후가 아니라 작업 종료가 관측된 뒤 정지 상태가 된다. `/health`에는 운영자 헤더나 감사 로그 설정이 필요 없다.

## 형식과 복원

모든 `SessionRules` 필드의 SHA-256 fingerprint, 길이 제한 8 MiB, frame payload SHA-256을 사용한다. Java 객체 역직렬화는 사용하지 않는다. 기록과 첫 구간의 checkpoint는 형식 3, 기준점이 있는 checkpoint는 형식 4다. 형식 1~4를 읽는다. 단일 writer 파일 lock을 유지한다.

### 파일과 한도

| 파일 | 내용 |
|---|---|
| `session.checkpoint` | 재생을 시작할 기준 상태와 그 순번(`baseSeq`), 대조할 `cutSeq`의 상태. 첫 구간의 기준은 genesis(순번 0)다 |
| `session.journal` | 1번 기록부터 시작하는 첫 구간. 옛 형식의 저널과 같은 파일이다 |
| `session.journal.<20자리 순번>` | 그 순번의 기록부터 시작하는 다음 구간 |
| `session.checkpoint.previous` | 지난 구간의 기준점. 지난 구간의 마지막 상태를 함께 담는다 |

프레임 하나의 상한은 저널 기록 8 MiB, checkpoint 16 MiB다. checkpoint에는 상태가 두 벌 들어가므로 한 벌의 한도는 저널 기록과 같다.

구간은 기록 16,384개(접속이 없을 때 약 68분)나 32 MiB 중 먼저 닿는 쪽에서 바뀐다. 지금 구간과 바로 앞 구간만 남기고 그 이전은 지운다. 저널은 64 MiB에 마지막 기록 하나씩을 더한 크기를 넘지 않는다. 지우지 못한 파일(Windows에서 백업이나 검사 프로그램이 잡고 있을 때)은 다음 전환 때 다시 지운다. 저널 크기는 [지표와 경보](../ops/alerts.md)로 본다.

기록은 매 정산마다 남긴다. 접속이 없어도 정산마다 경과 시간이 바뀌므로 건너뛰면 강제 종료 뒤 시계가 그만큼 되돌아간다. 크기는 구간 정리로 제한한다.

checkpoint는 기록 256개마다, 그리고 구간을 바꿀 때 쓴다. 임시 파일을 force하고 다시 읽어 대조한 뒤 atomic rename한다. 기본 REQUIRED 모드에서는 디렉터리도 force한다.

### 구간 전환

마지막 기록을 force한 뒤 다음 순서로 바꾼다. 4의 rename이 전환의 확정이다.

1. 지금 기준점과 마지막 상태를 `session.checkpoint.previous`에 쓴다.
2. 다음 순번의 빈 구간 파일을 만들고 force한다.
3. 마지막 상태를 새 기준점으로 삼은 checkpoint를 임시 파일에 쓰고 대조한다.
4. `session.checkpoint`로 rename한다.
5. 지난 구간보다 앞선 구간을 지운다.

2와 4 사이에서 멈췄으면 옛 기준점부터 두 구간을 이어 재생하고, 새 기록을 받기 전에 전환을 마친다.

### 기동 검사

기준점 다음 순번의 구간부터 엄격하게 읽는다. 인접한 동일 순번·동일 바이트의 중복은 한 번만 적용한다. 다른 중복, 순서 역전, 누락, 빠진 구간, 부분 tail, checksum/schema/rules 불일치, 재계산한 상태·입장 판정·이벤트 불일치는 부팅을 중단한다. 손상된 tail을 자동으로 자르지 않는다. checksum은 우발적 손상 검사이며 인증 서명이 아니다.

`session.checkpoint.previous`도 매번 읽는다.

- 지난 구간의 마지막 순번이 지금 기준점이고 상태도 같으면 정상이다. 순번은 같은데 상태가 다르면 지금 기준점을 믿을 수 없으므로 중단한다.
- 기준점이 `session.checkpoint`와 같으면 전환 도중에 멈춘 정상 상태다.
- 그 밖에는 낡은 파일이다. 지금 상태는 `session.checkpoint`와 지금 구간으로 확인되므로 경고를 남기고 시작하며, 다음 전환 때 새로 쓴다. 파일이 없을 때도 같다. 그동안 checkpoint가 손상되면 백업에서 복원한다.
- 손상됐으면 중단한다.

지난 구간의 저널 본문은 평소 기동에서 읽지 않으며, 아래 복구와 `server_release.py --session` 검사에서 읽는다.

### checkpoint가 손상됐을 때

기동 실패 문구로 할 일을 나눈다.

| 문구 | 뜻 | 할 일 |
|---|---|---|
| `Damaged session.checkpoint` | 길이, 체크섬, 프레임 수가 깨졌다 | 아래 복구 |
| `Damaged session.checkpoint.previous` | 지난 기준점만 깨졌다 | 그 파일을 다른 이름으로 옮기고 시작한다. 다음 전환 때 다시 만든다 |
| `Cannot open session.checkpoint` | 규칙 불일치, 지원하지 않는 형식, 읽기 거부 등 | 파일을 옮기지 않는다. 세션 설정과 릴리스를, 읽지 못했다는 문구면 디스크, 파일 잠금, 권한을 먼저 확인한다 |
| `segment ... is missing` | 저널 구간이 빠졌다 | 이 절차를 쓰지 않는다. 빠진 파일을 되찾거나 백업에서 복원한다 |

손상된 `session.checkpoint`를 서버가 스스로 건너뛰지 않는다. 운영자가 그 파일을 치우면 서버가 이전 기준점에서 복구한다.

시작 전에 확인한다.

- 서버가 멈췄고 문구가 `Damaged session.checkpoint`다.
- `session.checkpoint.previous`가 있다.
- `session.journal.<20자리 순번>` 가운데 가장 뒤의 구간이 그대로 있다. 마지막 백업의 목록과 비교한다.

복구 순서는 다음과 같다.

1. 세션 폴더 전체를 복사해 둔다.
2. `session.checkpoint`를 `session.checkpoint.damaged`로 이름을 바꾼다. `session.checkpoint.previous`는 옮기거나 이름을 바꾸지 않는다.
3. 구간을 읽는 지금 릴리스로 서버를 시작한다. 복구 기동을 마치기 전에는 릴리스를 바꾸지 않는다. 지난 구간과 지금 구간을 이어 재생하고 두 checkpoint를 다시 만든다.
4. 기동 로그의 `Session store: last record <마지막 순번>, base <기준점>, replayed segments <재생한 구간>`과 `recovered from session.checkpoint.previous`를 확인한다. 마지막 순번이 이전 기동 로그나 최근 백업의 순번보다 작으면 구간의 끝이 잘린 것이므로 백업과 비교한다.

복구에서는 지난 구간 다음 구간의 파일이 없으면 `Cannot recover`로 기동을 거절한다. 지난 구간만 재생하면 그 뒤 기록이 사라지기 때문이다. `session.checkpoint.previous`를 손으로 `session.checkpoint`로 바꾸면 이 검사를 거치지 않는다.

전환이 `session.checkpoint.previous`를 쓴 직후 멈춘 저장은 `session.checkpoint`가 온전하므로 그대로 열린다. 그 순간에 checkpoint까지 손상되면 구간이 빠진 저장과 구별할 수 없어 복구를 거절한다. 이때와 두 checkpoint 또는 구간 파일이 손상됐을 때, 첫 구간(`session.checkpoint.previous`가 아직 없음)의 checkpoint가 손상됐을 때는 [백업](../ops/backup.md)에서 복원한다.

### 옛 저장과 되돌리기

- 기준점이 없는 옛 저장(형식 1~3)은 그대로 연다. 첫 기동은 저널 전체를 재생하므로 기록 수만큼 걸린다. 이미 한도를 넘었으면 다음 기록에서 첫 전환을 하고, 옛 `session.journal`은 그다음 전환 때 지운다. 그때까지 디스크 여유가 필요하다.
- 첫 전환 전에는 저장 형식이 그대로여서 이전 서버로 되돌릴 수 있다. 첫 전환 뒤에는 이전 서버가 `Unsupported session schema`로 열지 않고, `server_release.py`의 `activate`·`rollback`도 `--session` 검사에서 거부한다. 되돌리려면 전환 전 백업을 복원한다.
- 재고·항행 파일이 대상 릴리스의 상한을 넘으면 `--world`·`--characters` 검사가 전환을 거부한다. 상한 상수가 없는 이전 릴리스는 4,000,000바이트로 본다.

복구 과정에서는 참가자와 제외 기록을 유지하고 online=false, connection=null 변경을 별도 `RecoverConnections` 기록으로 강제 저장한다. 원래 전투 이벤트 순서를 위해 map 삽입 순서도 보존한다. 복구된 elapsed를 ticker의 새 원점에 더하고 restartAt도 복원한다. 서버 정지 시간은 게임 시간을 자동 진행시키지 않는다. 정상 종료는 actor queue를 비운 다음 파일 lock을 닫는다.

## 검사와 남은 범위

전체 상태와 후속 advance 이벤트 동등성, 종료/세대 재시작, 입장 규칙, checkpoint cut, 동일/다른 중복, 순번 누락/역전, checksum/schema/rules 불일치, 잘못된 결과 상태/입장/이벤트, 부분 tail, writer 중복과 실제 checkpoint 경로 오류를 검사한다. 실제 `EngineGameAdmission` future가 append와 force 사이에서 미완료임을 확인하고, `GameExchange`의 암호화된 성공 ACK가 force 뒤에만 생성되는 것과 저장 오류의 성공 ACK 0건을 검사한다. 이 검사는 합성 프로토콜 교환이며 원본 클라이언트 실행/새 TCP 연결 시험은 아니다.

별도로 생성한 JVM을 다음 다섯 지점에서 `destroyForcibly`로 종료하고 새로운 JVM을 실행했다: append 전, append 후 force 전, force 후 상태 게시 전, checkpoint force 후 rename 전, checkpoint rename 후. 새 프로세스에서 전체 상태 hash와 접속 정리·재입장·후속 advance 후 전체 상태 hash를 비교했다. append 후 force 전 기록이 살아남은 것은 이번 프로세스 종료 관측이며 전원 장애 내구성 보증으로 확대하지 않는다.

구간 전환은 `SessionSegmentTest`와 `SessionCrashTest`가 확인한다. 지난 checkpoint의 force·rename, 새 구간 생성, 새 기준점의 force·rename, 옛 구간 삭제의 여섯 지점에서 자식 JVM을 강제 종료하고 새 JVM에서 전체 상태를 대조했다. 모든 지점에서 예외를 넣은 뒤 재개방과 후속 구간 전환, 옛 단일 저널의 이행, 손상·부분 tail·빠진 구간의 거부, 위 복구 절차, 실행 중 백업본의 재개방도 확인한다.

기본 `DirectorySync.REQUIRED`는 파일·디렉터리 force와 atomic move를 사용하고 지원하지 않는 파일시스템의 오류를 숨기지 않는다. Windows NIO는 디렉터리 `FileChannel.open(..., READ)`를 지원하지 않아 기본 모드의 시작이 실패한다. 로컬 Windows 연습에는 `LOGH7_SESSION_DIRECTORY_SYNC=files-only`를 **명시**해 `FILE_CONTENTS_ONLY`를 선택할 수 있다. 이때 파일 내용의 force·원자적 교체·체크섬·단일 writer·저장 후 ACK는 유지하지만 디렉터리 엔트리의 전원 장애 내구성은 OS/파일시스템에 맡긴다. 시작 로그에도 이 제한을 표시한다. 기본값이 자동으로 약해지거나 Linux 오류를 삼키는 방식은 아니다.

2026-10-25 Windows에서는 이 명시적 모드로 전체 저장소 검사와 다섯 지점의 자식 JVM 강제 종료·새 JVM 복원 검사를 통과했다. Windows 기본 모드가 계속 거부되는 검사도 있다. 프로세스 종료 관측을 전원 장애 보증으로 해석하지 않는다. 실제 전원 장애, 외부 백업·PostgreSQL/WAL/PITR, RPO ≤300초와 RTO, 이벤트 구독자의 부작용/outbox 복구는 미검증 또는 미구현이다. LOGH-43 전체 완료로 처리하지 않는다.

## 2026-10-29 점령과 종료 저널 사이의 복구

작성자: Peppone Choi

점령은 `FileWorldStateStore`에 먼저 확정하고, 그 소유권에서 도출한 수도 함락/잔존
성계 감소는 `FileSessionStore`의 `Territory` 명령으로 강제 저장한다. 엔진은 후자의
성공 후 종료 상태를 공개한다. 서로 다른 저장소의 원자적 동시 커밋은 제공하지 않는다.

월드만 저장되고 종료 기록이 없는 경우에는 복구한 소유권에서 종료를 다시 도출한다.
종료 기록까지 저장됐으나 공개되지 않은 경우에는 기존 저널을 재생하며 같은 종료를
추가하지 않는다. 두 경우 모두 새 가입/이동보다 먼저 판정하고, 종료 저장에 실패한
실행 중 엔진은 저장 실패 상태로 후속 변경을 차단한다. 따라서 성공 응답을 받지 못한
점령이 재시작 후 살아 있을 수 있으나, 같은 점령의 병력 손실·창고 접수는 반복하지 않는다.

`TerritoryRecoveryTest`의 두 검사는 실제 파일의 수도 점령 후 종료 `BEFORE_APPEND`와
`AFTER_FORCE`에 I/O 예외를 주입했다. 엔진 저장 실패·종료 이벤트 미공개, 두 저장소
재개방 후 새 입장 `ENDED`, 패배 세력·저널 순번·소유권·월드 저장 1회 보존 및 추가
재개방을 확인했다. Windows 명시적 `FILE_CONTENTS_ONLY` 범위다. 이번 검사는 예외
주입과 정상 close/reopen이며 프로세스 강제 종료나 전원 장애 시험으로 확대하지 않는다.
원본 결과창 전달과 보상/outbox는 별도 미완료 범위다.
