# app-launcher — 설계 문서

> 상태: 초안 (2026-12-09) · 대상 앱: RAG-Agent, md2docu, 이후 추가될 Java 앱
> 이 문서는 **무엇을 왜 그렇게 하는가**를 적는다. 구현이 이 문서와 달라지면 해당 절에 「구현:」 표시를 남긴다.
>
> **개정 (2026-12-09)**: 업데이트 절차를 다시 정의했다 — 데이터 백업·복원을 런처가 한다(`backup.paths`), 정지 전에 앱에 묻는다(`stop-check`), hook 은 `cmd:` 만 남긴다(§7, §8). 앱 쪽 연동은 이 저장소의 라이브러리로 제공한다(§9.5).

---

## 1. 목적과 범위

### 1.1 한 줄 정의

설정 파일로 등록한 앱들을 **자식 프로세스로 실행·종료하고, 주기적으로 상태를 확인하고, 새 버전으로 교체(실패하면 되돌리기)하는** 독립 서비스.

### 1.2 왜 따로 만드는가

- RAG-Agent 안에 들어 있던 런처(`com.example.ragagent.launcher`)는 앱과 **약속으로 묶여 있다** — 앱이 직접 새 jar 를 받고 검증해 `pending.properties` 를 쓰고 종료 코드 42 로 끝나야 런처가 이어받는다. 다른 앱이 쓰려면 그 업데이트 코드 전부를 앱마다 다시 넣어야 한다.
- 앱마다 런처를 따로 두면 실행·감시·업데이트 방식이 앱마다 갈라진다.
- 그래서 **런처가 업데이트 전 과정을 혼자 맡고**, 앱은 상태 확인 URL 하나만 내놓으면 등록할 수 있게 한다.

### 1.3 범위 (1단계)

| 한다 | 하지 않는다 (지금은) |
|---|---|
| 등록된 앱의 실행 · 정상 종료 · 강제 종료 · 재시작 | 앱 설정 내용 관리(앱의 `.env`, DB 내용 등) · 정기 데이터 백업 |
| 크래시 재시작 (횟수 제한) | 여러 서버에 걸친 배포·오케스트레이션 |
| 주기적 liveness 확인, 실패 시 재시작 | 메트릭 수집·대시보드 |
| 업데이트: 확인 → 받기 → 검증 → 교체 → 확인 → 실패 시 롤백 | 런처 자신의 자동 업데이트 |
| 업데이트 때 지정한 데이터 폴더의 백업·롤백 시 복원, 정지 전 확인(§7.3, §7.4) | 웹 관리 화면 (2단계) |
| 로컬 관리 API + CLI, 앱이 자기 업데이트 정보를 묻는 앱용 API | 원격 접속 관리 |
| 앱 사이 선후 관계 (시작·중지 순서, §5.6) | 여러 서버에 걸친 의존 관계 |
| 업데이트 없이 실행·중지만 하는 앱 (§4.4) | |

### 1.4 설계 원칙

1. **앱은 런처를 몰라도 된다.** 약속은 liveness URL 하나(업데이트를 쓰는 앱은 필수, 실행만 하는 앱은 권장)다. 나머지(정지 확인 URL, 정상 종료 URL, hook)는 선택이다(§7.6).
2. **파일은 런처만 만진다.** jar 교체와 데이터 백업·복원을 런처가 한다. 앱은 묻는 말에 답할 뿐 업데이트를 위해 파일을 만들지 않는다(§7.1).
3. **런처가 죽거나 재시작돼도 앱은 멈추지 않는다.** 다시 뜬 런처가 실행 중인 앱에 다시 붙는다(§5.4).
4. **앱끼리 서로 막지 않는다.** 앱마다 감독자(supervisor) 하나, 잠금 하나, 상태 파일 하나를 쓴다.
5. **교체와 롤백은 포인터 파일 하나를 원자적으로 바꾸는 것이다.** 실행 중인 jar 를 덮어쓰지 않는다(RAG-Agent 런처에서 검증된 방식, §7.7).
6. **어느 단계에서 죽어도 다음 기동 때 이어서 하거나 안전하게 버린다.** 업데이트는 단계를 디스크에 기록하며 진행한다(§7.9).
7. **업데이트는 선택 기능이다.** 실행·중지·상태 확인만 쓰는 앱도 같은 방식으로 등록한다(§4.4).
8. **확장할 자리를 인터페이스로 둔다.** 실행 방식(`run.type`), 업데이트 소스(`update.source`)를 처음부터 갈래로 만든다.

---

## 2. 전체 구조

```
                ┌──────────────────── app-launcher (OS 서비스) ────────────────────┐
                │                                                                  │
 apps/*.properties ──► config ──► AppRegistry                                      │
                │                    │                                             │
                │          ┌─────────┼──────────────┐                              │
                │          ▼         ▼              ▼                              │
                │     Supervisor  Supervisor   Supervisor   (앱마다 하나, 가상 스레드) │
                │     rag-agent   md2docu      ...                                 │
                │      │  │  │                                                     │
                │      │  │  └─ UpdateManager ── UpdateSource(github | folder)      │
                │      │  │                    └─ Verifier · Backup · Installer    │
                │      │  └──── HealthMonitor ── GET liveness URL                   │
                │      └─────── ProcessControl ── start / stop / kill tree / adopt  │
                │                                                                  │
                │   ControlApi (127.0.0.1, 토큰) ◄── CLI `launcher --ctl ...`      │
                └──────────────────────────────────────────────────────────────────┘
                          │ 자식 프로세스 (stdout/stderr 는 파일로 직접)
                          ▼
                  java -jar versions/0.5.7/rag-agent-0.5.7.jar   ← current.txt
```

### 2.1 모듈

저장소는 Maven 다중 모듈이다.

| Maven 모듈 (artifactId) | 무엇 | 의존성 |
|---|---|---|
| `launcher` (`app-launcher`) | 런처 서비스 본체 — 실행 jar | 없음 (JDK) |
| `integration` (`app-launcher-integration`) | 앱이 넣는 연동 라이브러리 — jar 하나에 JDK 전용 클라이언트(`com.applauncher.client`: 런처 앱용 API, 정지 확인·종료 요청의 확인 규칙)와 Spring Boot 자동 설정(`com.applauncher.spring`: 엔드포인트·보안 체인·빈 등록) (§9.5). **부모 pom 을 상속하지 않는다** — 루트는 묶어서 빌드할 뿐이다 | 실행 의존성 없음 (Spring Boot 는 provided) |

아래는 `launcher` 모듈 안의 패키지(`com.applauncher.*`)다. 위 그림의 이름과는 이렇게 이어진다: `AppRegistry` → `AppManager`, `UpdateManager` → `Supervisor` 의 업데이트 절차와 `update` 패키지, `HealthMonitor` → `HealthChecker`, `ControlApi` → `ApiServer`.

| 패키지 | 책임 |
|---|---|
| `config` | `launcher.properties`, `apps/*.properties` 읽기·검증(`AppConfigParser`, 선후 관계 그래프 `AppSet`). 잘못된 앱 설정은 그 앱만 등록하지 않고 사유를 남긴다(다른 앱은 뜬다) |
| `supervisor` | 앱마다 하나인 상태기계(`Supervisor`, §5)와 앱 전체·선후 관계 규칙(`AppManager`). 실행·재시작·업데이트 요청을 **한 줄로 세워** 처리한다 — 같은 앱에 두 동작이 겹치지 않는다. 업데이트 절차(§7)와 상태 파일 기록도 여기서 한다 |
| `process` | 프로세스 시작(명령 조립, 환경변수, 출력 리다이렉트), 정상 종료 → 강제 종료, 프로세스 트리 정리, 기존 프로세스 다시 붙기(`ProcessControl`). liveness 확인(`HealthChecker`)과 정지 확인(`StopChecker`) |
| `update` | 업데이트 소스(github · folder), 받은 jar 검증(`Verifier`), 데이터 백업·복원·보존 정리(`DataBackup`), `cmd:` hook 실행(`HookRunner`) |
| `app` | 앱 home 의 배치 — `versions/`, `current.txt`, `.launcher/`, 오래된 버전 정리(`AppLayout`) |
| `api` | 로컬 관리 HTTP API (JDK `com.sun.net.httpserver`, `ApiServer`) |
| `cli` | `--ctl ...`(API 호출), `--install`·`--add-app`. 서비스 본체 `--run` 은 `LauncherService` |
| `util` | 직접 구현한 부품 — JSON, cron, 기간, 버전, 줄 단위 설정 파일, 로그, 토큰, HTTP 전체 제한(`HttpCalls`), 파일 권한 |

### 2.2 기술 선택

- **Java 21, 최대한 JDK 로 직접 구현한다.** 이유: 런처는 모든 앱보다 오래 살고 가장 늦게 업데이트되는 부분이라, 의존성 취약점 때문에 런처를 다시 배포하는 일을 줄인다.
- **라이브러리는 직접 구현의 공수가 지나치게 클 때만, 최소한으로** 넣는다. 판단 기준:
  1. JDK 로 만들면 수백 줄을 넘고, 정확성 검증(테스트 표)까지 큰 부담인가
  2. 잘못 만들면 보안·데이터 손실로 이어지는 영역인가 (예: TLS, 암호)
  3. 의존성 자체가 작고(전이 의존성 없음 권장) 오래 유지되는 것인가
  - 넣을 때는 **이 문서의 §2.3 표에 사유와 함께 기록**하고, 실행 jar 하나로 묶어(shade) 배포한다.
- 설정은 properties, 런처 로그·상태 파일은 줄 단위 텍스트를 쓴다.
- 동시성: 앱마다 가상 스레드. 공유 상태는 `AppRegistry`(구현: `AppManager` · `AppSet`, 선후 관계 그래프 포함, §5.6)와 각 supervisor 의 상태뿐이다.
- 로그: 런처 자신의 로그는 `logs/launcher-<yyyy-MM-dd>.log` (날짜별 파일, `log.keep-days` 만큼 보존, 직접 구현). 앱의 출력은 런처를 거치지 않는다(§5.4).

### 2.3 직접 구현 / 라이브러리 판단

| 필요한 것 | 결정 | 사유 |
|---|---|---|
| HTTP 클라이언트 (health, stop-check, shutdown, GitHub) | JDK `java.net.http.HttpClient` | 충분하다 |
| 관리 API 서버 | JDK `com.sun.net.httpserver` | 로컬 전용 소량 요청이라 충분하다 |
| JSON 출력 (API 응답) | 직접 구현 | 작은 출력기면 된다 |
| JSON 읽기 (GitHub API 응답, 앱 요청 본문) | **직접 구현** (최소 파서: 객체·배열·문자열·숫자·불린·null) | 200줄 안팎. 입력 상한(1MB)·깊이 상한을 두고 테스트 표로 검증한다 |
| cron 식 | 직접 구현 (분·시·일·월·요일, `*` `,` `-` `/` 만) | 필요한 부분이 작다. 초 필드·특수 문자(`L`, `W`, `#`)는 지원하지 않는다 |
| SHA-256, 난수 토큰 | JDK `MessageDigest`, `SecureRandom` | — |
| 릴리즈 서명 확인 (선택, §7.8) | JDK `Signature`(Ed25519), `KeyFactory` + PEM 은 Base64 로 직접 읽기 | OpenSSL 로 만든 키·서명을 그대로 받는다 |
| 프로세스 트리, pid·시작 시각 | JDK `ProcessHandle` | — |
| 파일 잠금, 원자적 이동, 트리 복사 | JDK NIO (`Files.walkFileTree`) | — |
| 로그 회전 | 직접 구현 (날짜별 파일 + 보존 일수) | 단순하다 |
| (2단계) 웹 관리 화면 | 미정 — 정적 HTML + API 호출로 라이브러리 없이 가능한지 먼저 본다 | |

런처(`launcher` 모듈)의 라이브러리는 **0개**다. 앱에 넣는 `integration` 의 클라이언트 쪽도 JDK 만 쓴다(앱의 의존성 충돌을 만들지 않게). 자동 설정 쪽의 Spring 은 앱이 이미 가진 것을 `provided` 로 쓴다.

---

## 3. 디렉터리 배치

### 3.1 런처 home

```
launcher-home/
  app-launcher.jar
  launcher.properties        # 런처 자신의 설정 (§4.1)
  launcher.token             # 관리 API 토큰 — 첫 기동 때 생성, 소유자만 읽고 쓰게 권한을 좁힌다
  apps/
    rag-agent.properties     # 앱 하나 = 파일 하나 (§4.2)
    md2docu.properties
  logs/
    launcher-2026-12-09.log
```

### 3.2 앱 home (앱마다)

```
C:/apps/rag-agent/
  versions/
    0.5.6/rag-agent-0.5.6.jar
    0.5.7/rag-agent-0.5.7.jar
  current.txt                # 지금 버전 한 줄: 0.5.7
  data/                      # 앱 소유 — 런처는 backup.paths 에 적힌 것만 업데이트 때 복사·복원한다
  logs/
    stdout-20261209-091500.log   # 기동 1회 = 파일 1개
  .launcher/
    lock                     # 이 앱을 감독하는 런처가 쥐는 잠금
    app.token                # 앱 토큰 (§9.3) — 잠금을 쥔 런처가 만들고, 소유자만 읽고 쓰게 권한을 좁힌다
    state.properties         # pid, 시작 시각, 버전, 상태 (§5.4 다시 붙기에 쓴다)
    update-job.properties    # 진행 중인 업데이트의 단계 기록 (§7.9)
    result.properties        # 마지막 업데이트 결과
    staging/                 # 받는 중인 파일 (.part)
    backups/                 # 업데이트 전 데이터 백업 (§7.4) — backup.dir 로 바꿀 수 있다
      0.5.7-20261209090000/    # 만드는 중에는 0.5.7-20261209090000.part
        manifest.properties    # 경로마다 원래 위치 · 종류(dir/file/absent) · 저장 위치 · 짝 파일 · 파일 수 · 바이트
        items/0/data/...       # backup.paths 의 n 번째 경로의 사본(items/<n>/<이름>). 짝 파일(-wal 등)도 같은 폴더
        rejected/0/...         # 롤백 때 옮겨 둔 새 버전의 데이터 (§7.5). 두 번째 롤백 시도면 rejected-2/
```

- `versions/` + `current.txt` 는 **RAG-Agent 런처와 같은 배치**다. 기존 RAG-Agent 설치본은 앱 설정만 만들면 그대로 등록된다(§10).
- jar 파일 이름은 앱 설정 `jar.name` (기본 `{id}-{version}.jar`) 으로 정한다.

---

## 4. 설정

### 4.1 `launcher.properties`

```properties
api.bind=127.0.0.1
api.port=7070
api.token-file=launcher.token
apps.dir=apps
log.dir=logs
log.keep-days=30
on-shutdown=leave-running    # 런처 서비스가 멈출 때: leave-running(기본) | stop-apps (§5.3)
time-zone=                   # 비면 시스템 시간대. cron 식(update.check)과 로그 시각의 시간대. 예: Asia/Seoul
tick=500ms                   # 감독 루프 주기(10ms 이상). 보통 바꾸지 않는다 — 시험이 줄여 쓴다
```

### 4.2 앱 설정 `apps/<id>.properties`

```properties
# ── 식별 ──
id=rag-agent                         # 파일 이름과 같아야 한다. [a-z0-9][a-z0-9-]{0,39} (하이픈으로 시작할 수 없다)
enabled=true                         # false 면 등록만 하고 띄우지 않는다
home=C:/apps/rag-agent

# ── 실행 ──
run.type=java-jar                    # 1단계는 java-jar 하나. 확장: command (§11)
java.bin=                            # 비면 런처를 띄운 JVM 의 java
java.opts=-Xmx2g -Dfile.encoding=UTF-8
args=
jar.name={id}-{version}.jar         # 버전 배치(versions/ + current.txt)를 쓸 때
jar.path=                            # 고정 jar 경로 (§4.4). jar.path 를 쓰면 update.source=none 이어야 한다
env.SERVER_PORT=8080                 # env.* 는 그대로 앱 환경변수가 된다
env.DATA_DIR=${home}/data                # 데이터 위치도 런처 설정이 출처 — backup.paths 와 같은 값을 쓴다
env-file=.env                        # 선택. home 기준. env.* 가 이긴다
start.on-launcher-start=true

# ── 선후 관계 (§5.6) ──
depends-on=                          # 먼저 정상이어야 하는 앱 id 들, 쉼표 구분. 예: chroma,embedding
depends-on.timeout=300s              # 선행 앱이 정상이 되기를 기다리는 한도. 넘기면 이 앱은 FAILED(사유: dependency-timeout)
depends-on.on-failure=ignore         # 선행 앱이 운영 중 죽거나 재시작될 때: ignore(기본) | stop | restart

# ── 상태 확인 ──
health.url=http://127.0.0.1:8080/api/v1/health   # 업데이트를 쓰면 필수, 아니면 선택 (§4.4)
health.ready-delay=5s                # health.url 이 없을 때: 프로세스가 이만큼 살아 있으면 '정상'으로 본다
health.startup-timeout=180s          # 기동 후 이 안에 200 이 나와야 '정상'
health.interval=10s
health.timeout=3s                    # 요청 하나의 제한 — 응답 전체(헤더와 본문)
health.failure-threshold=3           # 운영 중 연속 실패 횟수 → 재시작
health.on-failure=restart            # restart | report (재시작하지 않고 상태만 바꾼다)

# ── 종료 ──
shutdown.url=                        # 선택. 있으면 POST 로 정상 종료 요청 (§7.6). 루프백 주소만(앱 토큰을 싣는다)
shutdown.timeout=30s                 # 넘기면 프로세스 트리 강제 종료

# ── 재시작 ──
restart.delay=5s
restart.crash-limit=5
restart.crash-window=300s            # 이 안에 crash-limit 번 죽으면 FAILED (수동 시작 필요)
restart.on-clean-exit=false          # 종료 코드 0 이면 다시 띄우지 않는다

# ── 업데이트 ──
update.source=github                 # none(기본) | github | folder — none 이면 아래 update.* · hook.* 는 무시
update.github.repo=skax-sh-min/RAG-Agent
update.github.asset=rag-agent-{version}.jar   # 기본은 jar.name. 체크섬은 같은 이름 + .sha256
update.github.api-base=https://api.github.com   # GitHub Enterprise 등. https 만(http 는 루프백 시험 서버만)
update.github.token-env=             # 선택. 비공개 저장소면 토큰을 담은 런처 환경변수 이름. 이 변수는 어느 앱 · hook 에도 물려주지 않는다
update.github.download-hosts=github.com,*.githubusercontent.com   # 내려받기가 리다이렉트되어 갈 수 있는 호스트(https 만). API 호스트는 늘 허용. 적으면 기본을 대신한다
update.folder.path=                  # source=folder 일 때: jar + .sha256 을 넣는 폴더
update.folder.asset=                 # 폴더에서 찾을 파일 이름. 기본은 jar.name
update.check=cron:0 9 * * *          # cron:<식> | interval:<기간>(1m 이상) | manual
update.apply=manual                  # manual | auto
update.keep-versions=3
update.verify.build-info=true        # jar 안 build-info.properties 의 build.version = 릴리즈 버전
update.max-size-mb=1024              # 받을 jar 의 크기 상한(MB)
update.signature.public-key=         # 선택. Ed25519 공개키 PEM 파일(home 기준). 설정하면 릴리즈마다 <jar>.sha256.sig 가 있어야 하고 맞아야 한다(§7.8)

# ── 정지 확인 (§7.3) ──
stop-check.url=                      # 선택. GET → {"ready":true|false,"reason":"…"}. 없으면 묻지 않는다. 루프백 주소만
stop-check.interval=10s
stop-check.timeout=30m               # 0 = 무제한. 넘기면 rejected: busy-timeout

# ── 데이터 백업 (§7.4) ──
backup.paths=                        # 업데이트 때 백업·롤백 때 복원할 폴더/파일. 비면 데이터 백업 없음
backup.keep=3
backup.dir=                          # 비면 {home}/.launcher/backups

# ── 앱이 런처에 묻기 (§9.3) ──
app-api.enabled=true                 # 앱에 자기 업데이트 정보를 볼 수 있는 토큰을 준다
app-api.allow-check=true             # 앱이 '지금 확인'을 요청할 수 있다
app-api.allow-apply=false            # 앱이 '적용'을 요청할 수 있다 (관리자 화면의 업데이트 버튼)
app-api.allow-restart=false          # 앱이 자기 재시작을 요청할 수 있다 (설정 변경 적용). 업데이트 없는 앱도 쓸 수 있다

# ── hook (선택, §8) ──
hook.pre-update=                     # cmd:<명령>
hook.post-update=
hook.rollback=
hook.timeout=120s
```

### 4.3 설정 규칙

- 기간은 `ms`/`s`/`m`/`h` 접미사. 접미사가 없으면 거절한다(단위 실수 방지).
- `${home}`, `${id}`, `${version}`, `${env.<키>}`(같은 파일의 `env.<키>` 값 — 데이터 위치를 한 번만 적기 위해) 치환만 지원한다. `${env.X}` 는 `env-file` 값을 읽지 않는다(출처를 런처 설정 파일 하나로 두려고).
- **검증 실패는 그 앱만 등록하지 않는다.** 런처 로그와 `GET /apps` 에 `config-error` 상태와 사유로 보인다.
- 설정을 바꾸면 1단계에서는 **런처를 재시작**해야 반영된다. 앱은 멈추지 않으므로(§5.4) 부담이 작다. 실행 중 다시 읽기는 2단계.
- 같은 `home` 을 두 앱이 쓰면 둘 다 거절한다.
- 설정 파일은 임의 명령(`cmd:` hook, `java.opts`)을 실행할 수 있으므로 **런처 서비스 계정만 쓸 수 있는 권한**으로 둔다. 운영 문서에 적는다. 구현: 런처 home · `launcher.properties` · `apps/` 를 다른 사용자가 바꿀 수 있으면 기동 로그와 `--validate` 가 경고한다.
- `jar.path` 와 `update.source≠none` 을 함께 쓰면, 또는 업데이트를 쓰는데 `health.url` 이 없으면 그 앱은 `CONFIG_ERROR`.
- `stop-check.url`·`shutdown.url` 이 이 PC(루프백: `127.0.0.1`·`[::1]`·`localhost`)가 아니면 `CONFIG_ERROR` — 앱 토큰을 평문 HTTP 로 싣기 때문이다. 이름은 DNS 로 풀지 않으므로 루프백으로 풀리는 다른 이름도 거절한다. `health.url` 은 토큰을 싣지 않아 다른 기계도 된다.
- `backup.paths` 가 `versions/`·`.launcher/`·`logs/`·`backup.dir` 과 겹치거나 두 경로가 서로를 포함하면, `hook.*` 이 `cmd:` 로 시작하지 않으면 `CONFIG_ERROR`(§7.4, §8). 경로가 지금 없는 것은 오류가 아니다(백업 때 "없었음"으로 기록).
- `depends-on` 에 없는 앱 id, 자기 자신, 순환이 있으면 **순환에 걸린 앱들과 그 앱에 기대는 앱들**만 `CONFIG_ERROR` 로 등록하지 않는다(§5.6).

### 4.4 업데이트 없이 실행·중지만 하는 앱

업데이트가 필요 없는 앱(외부 도구, 직접 배포하는 앱, 테스트용 서버 등)은 실행·중지·상태 확인·크래시 재시작·선후 관계만 쓴다.

```properties
id=embedding-server
home=C:/apps/embedding
jar.path=C:/apps/embedding/embedding-server.jar   # 고정 경로. versions/ · current.txt 를 만들지 않는다
java.opts=-Xmx1g
env.PORT=28091
health.url=http://127.0.0.1:28091/health          # 없으면 health.ready-delay 로 판정
# update.source 를 적지 않으면 none
```

| 항목 | 업데이트 사용 앱 | 업데이트 없는 앱 |
|---|---|---|
| jar 위치 | `versions/<v>/{jar.name}` + `current.txt` | `jar.path` 고정 경로 (또는 버전 배치를 그대로 쓰되 `update.source=none`) |
| `health.url` | 필수 (새 버전 시험에 쓴다) | 선택. 없으면 `health.ready-delay` 동안 살아 있으면 정상, 이후에는 프로세스 생존만 본다 |
| 업데이트 API · 앱용 API | 사용 | `GET /apps/{id}/update` 는 `"source":"none"`, `available:false` 를 돌려주고 check/apply 는 409. `LAUNCHER_APP_TOKEN` 은 `shutdown.url` 이 있으면(종료 요청 인증용) 또는 `app-api.allow-restart=true` 면 넘기고, 뒤의 경우에만 `LAUNCHER_API_URL` 도 넘긴다(§5.2) |
| stop-check · backup · hook | 사용 | 무시 |
| 버전 표시 | `current.txt` | jar 안 `build-info.properties` 의 `build.version` → 매니페스트 `Implementation-Version` → 없으면 `unknown` |

- `jar.path` 의 파일을 사람이 직접 바꾸고 `restart` 하는 운영도 된다. 런처는 그 교체를 검증하거나 롤백하지 않는다 — 그게 필요하면 업데이트 사용 앱으로 등록한다.
- 업데이트 사용 앱으로 바꿀 때는 `jar.path` 를 지우고 `update.source` 를 정한 뒤, 첫 기동에서 지금 jar 를 `versions/<v>/` 로 설치한다(RAG-Agent 런처의 첫 설치와 같다).

---

## 5. 프로세스 관리

### 5.1 상태기계

```
            start      선행 앱 정상     healthy
 STOPPED ───► WAITING ─────────► STARTING ───────────► RUNNING   (선행 앱이 없으면 WAITING 을 건너뛴다)
    ▲                  │  │                    │   │
    │ stop             │  │ startup-timeout    │   │ 연속 실패 ≥ threshold
    │                  │  │ 또는 종료           │   ▼
    │                  │  └──────────┐    UNHEALTHY ─(on-failure=restart)─┐
    │                  │             ▼                                    │
    │                  │        RESTARTING (restart.delay 대기) ◄──────────┘
    │                  │             │   ▲            ▲
    │                  │             │   │ 프로세스 비정상 종료
    │                  ▼             ▼   │
    │               FAILED ◄── crash-limit 초과
    │
 UPDATING ── 업데이트 진행 중 (§7). 끝나면 RUNNING 또는 (롤백 뒤) RUNNING / FAILED
```

| 상태 | 뜻 |
|---|---|
| `STOPPED` | 의도적으로 멈춰 있다 (사용자 중지, `enabled=false`, 종료 코드 0) |
| `WAITING` | 시작 요청을 받았고 선행 앱(§5.6)이 정상이 되기를 기다린다. 프로세스는 아직 없다 |
| `STARTING` | 프로세스는 떴고 첫 200 을 기다린다 (`health.url` 이 없으면 `health.ready-delay`) |
| `RUNNING` | 마지막 확인이 정상 |
| `UNHEALTHY` | 운영 중 연속 실패. `on-failure=report` 면 여기 머문다 |
| `RESTARTING` | 다시 띄우기 전 대기 |
| `FAILED` | 재시작 한도를 넘었거나 실행할 수 없다. 사람이 `start` 해야 한다 |
| `UPDATING` | 업데이트 중. 이 동안 health 판정은 업데이트 절차가 직접 한다 |
| `CONFIG_ERROR` | 설정이 잘못돼 등록되지 않았다 |

- 크래시 횟수에는 **비정상 종료 + 운영 중 health 실패로 인한 재시작**이 모두 들어간다.
- `STARTING` 에서 `startup-timeout` 을 넘기면 강제로 멈추고 크래시 한 번으로 센다.

### 5.2 시작

- 명령: `{java.bin} {java.opts} -jar {jar} {args}`. `{jar}` 는 `jar.path` 가 있으면 그 파일, 없으면 `{home}/versions/{current}/{jar.name}`. 작업 폴더는 `home`.
- 환경변수: 런처 환경 → `env-file` → `env.*` 순으로 덮는다. 단 런처 환경에서 업데이트 토큰 변수(모든 앱의 `update.github.token-env` 가 가리키는 이름)는 빼고 넘긴다 — 런처만 쓰는 비밀이다. 앱이 같은 이름이 필요하면 `env-file`·`env.*` 로 직접 준다. 그 위에 런처가 넣는 값:
  - `LAUNCHER_APP_ID`, `LAUNCHER_APP_VERSION` — 정보용. 앱이 읽지 않아도 된다.
  - `app-api.enabled=true` 이고 업데이트를 쓰거나 `app-api.allow-restart=true` 면 `LAUNCHER_API_URL` — 앱이 런처의 앱용 API(§9.3)를 부를 때 쓴다.
  - `LAUNCHER_APP_TOKEN` — 앱용 API 를 쓰는 앱(`app-api.enabled=true` 이고 업데이트를 쓰거나 `app-api.allow-restart=true`), `shutdown.url` 이 있는 앱, 업데이트를 쓰면서 `stop-check.url` 이 있는 앱에 넘긴다. 앱은 런처의 요청(§7.6)을 이 값으로 확인한다. 앱이 자기 설정으로 덮을 수 있다.
- `env-file` 형식: 설정 파일과 다르게 읽는다 — 비밀번호처럼 `#` 이 든 값이 잘리지 않게. `#` 으로 시작하는 줄만 주석이고, 따옴표 없는 값은 줄 끝까지 그대로다(`PASSWORD=abc #1` → `abc #1`). `"`·`'` 로 시작하는 값은 닫는 따옴표까지가 값이고 그 뒤(주석)는 버린다. 이스케이프는 해석하지 않고, 줄 앞의 `export ` 는 무시한다.
- 출력: `stdout`/`stderr` 를 **`logs/stdout-<시각>.log` 파일로 직접 리다이렉트**한다(`ProcessBuilder.redirectOutput(File)`). 파이프로 받지 않는다 — §5.4.
  - 오래된 stdout 파일은 `log.keep-days` 로 정리한다. 앱 자체 로그(logback 등)는 앱이 관리한다.

### 5.3 종료

정상 종료가 중요한 이유: Windows 에서 `Process.destroy()` 는 사실상 강제 종료(TerminateProcess)라서 Spring 의 종료 처리(SQLite 정리, 진행 중 작업 마무리)가 돌지 않는다.

1. `shutdown.url` 이 있으면 `POST` 한다. 없으면 Linux/macOS 는 `destroy()`(SIGTERM).
2. `shutdown.timeout` 동안 종료를 기다린다.
3. 남아 있으면 **자손부터** `destroyForcibly()`, 그다음 본 프로세스. (RAG-Agent 런처의 `stopChild` 와 같은 순서 — 래퍼 뒤에 남은 자식이 포트·파일을 쥐지 않게)
4. Windows 에서 `shutdown.url` 이 없으면 런처 로그에 한 번 경고한다("정상 종료 수단 없음 — 강제 종료됨").

> 구현: 종료 요청에는 `X-Launcher-Token: <앱 토큰>` 헤더가 붙는다 — 앱은 이 값이 `LAUNCHER_APP_TOKEN` 과 같을 때만 종료하면 된다(아무나 앱을 끄지 못하게). 종료 요청은 응답 전체를 5초 안에 받아야 하고 2xx 여야 받아들여진 것으로 본다 — 그렇지 않으면 곧바로 `destroy()` 한 뒤 2·3단계로 간다(Windows 에서는 강제 종료가 된다). 경고는 "한 번"이 아니라 그런 종료마다 남는다.

런처 서비스가 멈출 때(OS 서비스 중지)는 기본적으로 **앱을 멈추지 않는다**(§5.4). 앱까지 멈추려면 `launcher --ctl stop --all` 을 먼저 하거나 `launcher.properties` 의 `on-shutdown=stop-apps` (기본 `leave-running`).

### 5.4 런처가 재시작될 때 — 다시 붙기 (adopt)

- 앱을 띄울 때 `.launcher/state.properties` 에 `pid`, `startInstant`(`ProcessHandle.info().startInstant()`), `version` 을 기록한다.
- 런처가 뜨면 앱마다:
  1. `ProcessHandle.of(pid)` 가 살아 있고 **시작 시각이 기록과 같으면** 같은 프로세스로 보고 붙는다(pid 재사용 오인 방지). 바로 health 확인부터 이어 간다.
  2. 아니면 프로세스가 없는 것으로 보고 `start.on-launcher-start` 에 따라 띄운다.
- 붙은 프로세스는 자식이 아니라서 **종료 코드를 알 수 없다.** `ProcessHandle.onExit()` 로 종료만 감지하고, 중지 요청이 없었으면 크래시로 센다.
- 이 방식이 가능하려면 앱 출력이 런처와 파이프로 연결돼 있으면 안 된다. 파이프였다면 런처가 죽는 순간 앱이 쓰기에서 막히거나 함께 죽는다 → §5.2 의 파일 리다이렉트가 전제다.
- 기존 RAG-Agent 의 `LauncherWatchdog`(런처가 사라지면 앱이 스스로 종료)는 이 원칙과 반대라 **새 런처에서는 쓰지 않는다**(§10).

> 구현: 붙은 프로세스의 종료는 `onExit()` 대신 감독 루프의 주기(`tick`)마다 `isAlive()` 로 본다(자식과 같은 경로). 상태 파일에는 `desired=stopped|running` 도 남긴다 — 사용자가 멈춘 앱은 런처가 재시작돼도 `start.on-launcher-start` 와 무관하게 멈춘 채로 둔다(그렇지 않으면 OS 재부팅이 일부러 끈 앱을 되살린다).

### 5.5 잠금

- 앱마다 `.launcher/lock` 을 런처가 쥔다. 같은 앱을 두 런처가 감독하지 못하게 한다(다른 런처 home 에서 같은 앱 home 을 등록한 경우 포함).
- 잠금을 못 얻은 앱은 `FAILED`(사유: `locked-by-other-launcher`)로 보이고 나머지 앱은 정상 진행한다.

### 5.6 선후 관계 (depends-on)

앱 B 가 앱 A(예: 벡터 DB, 임베딩 서버)를 필요로 할 때 `B.depends-on=A` 로 적는다. "A 가 **정상(RUNNING)** 이 된 뒤에 B 를 띄운다"는 뜻이다.

**그래프**
- 기동 때 모든 앱 설정을 읽고 `depends-on` 으로 방향 그래프를 만든다. 위상 정렬로 시작 순서를 정한다.
- 없는 앱 id, 자기 자신, 순환이 있으면 순환에 걸린 앱과 그 앱에 (직간접으로) 기대는 앱만 `CONFIG_ERROR`. 관계없는 앱은 정상 등록된다.
- `enabled=false` 인 앱에 기대는 앱은 등록되지만, 시작하면 `WAITING` 에 머물다 `depends-on.timeout` 에 `FAILED`(사유: `dependency-disabled`) — 설정 실수를 조용히 넘기지 않는다.
- 선후 관계는 **같은 런처에 등록된 앱끼리만**이다. 외부 서비스(런처 밖 DB 등)를 기다려야 하면 앱 자체가 기다리거나, 2단계의 "외부 대기 조건"(§11)을 쓴다.

**시작**
- 런처 기동(`start.on-launcher-start=true`): 위상 순서대로 시작한다. 서로 관계없는 앱은 **동시에** 시작한다(순서 때문에 전체 기동이 느려지지 않게).
- B 를 시작하면 B 는 `WAITING` 이 되고, 선행 앱 전부가 `RUNNING` 이 되는 순간 프로세스를 띄운다.
- 선행 앱이 `STOPPED` 면 **함께 시작한다**(선행 앱이 `enabled=true` 일 때). 사용자가 B 하나만 시작해도 필요한 것이 다 뜬다. 선행 앱이 `FAILED` 면 자동으로 풀지 않고 B 는 기다리다 `dependency-timeout`.
- 다시 붙기(§5.4): 이미 돌고 있는 앱은 순서와 관계없이 그대로 붙는다. 순서는 **새로 띄울 때만** 적용한다.

**중지**
- 런처의 "모두 중지"(`--ctl stop --all`, `on-shutdown=stop-apps`)는 **역순**으로 멈춘다 — 기대는 앱부터.
- 선행 앱 A 하나를 멈추려는데 A 에 기대는 앱이 돌고 있으면 **거절한다**(409, 기대는 앱 목록과 함께). `--cascade`(API `?cascade=true`)를 주면 기대는 앱들을 역순으로 먼저 멈춘 뒤 A 를 멈춘다.
- B 를 멈춰도 A 는 그대로 둔다.

**운영 중 선행 앱 장애** — `depends-on.on-failure`

| 값 | 선행 앱이 `RUNNING` 에서 벗어날 때 (크래시·health 실패·재시작) | 선행 앱이 다시 `RUNNING` 이 되면 |
|---|---|---|
| `ignore` (기본) | 아무것도 하지 않는다. 앱이 스스로 재연결한다고 본다 | — |
| `stop` | B 를 멈추고 `WAITING` 으로 둔다 | B 를 다시 띄운다 |
| `restart` | 그대로 둔다 | B 를 재시작한다 (재연결을 못 하는 앱용) |

- 이 동작으로 생긴 중지·재시작은 B 의 크래시 횟수에 넣지 않는다.

**업데이트와의 관계**
- 선행 앱 A 의 업데이트 중에는 A 가 잠시 멈춘다. 이것도 위 표의 "벗어날 때"로 다룬다(기본 `ignore` 면 B 에 영향 없음).
- 업데이트 시험(trial)에 실패해 롤백되더라도 A 가 이전 버전으로 다시 `RUNNING` 이 되면 위 표대로 이어진다.
- B 를 업데이트할 때 A 가 `RUNNING` 이 아니면 업데이트를 시작하지 않는다(409, 사유: `dependency-not-running`) — 시험에서 B 가 A 탓에 실패해 엉뚱하게 롤백되지 않게.

**보이기**
- `GET /apps`·`/apps/{id}` 에 `dependsOn`, `requiredBy`, 그리고 `WAITING` 이면 무엇을 기다리는지(`waitingFor`) 를 싣는다.
- `--ctl status` 는 시작 순서대로 정렬해 보인다.

---

## 6. 상태 확인 (liveness)

- 판정: `GET health.url` → **200 이면 정상**. 그 밖의 상태 코드, 연결 실패, `health.timeout` 초과는 실패. 제한은 응답 전체(헤더와 본문)에 걸린다 — 헤더만 보내고 본문을 멈춘 응답도 실패다.
- 두 구간:
  - **시작 대기**: 프로세스 시작 후 `health.startup-timeout` 안에 첫 200. `health.interval` 과 1초 중 짧은 간격으로 묻는다. 이 구간의 실패는 세지 않는다(뜨는 중).
  - **운영 감시**: `health.interval` 마다. 연속 `health.failure-threshold` 회 실패면 `UNHEALTHY` → `on-failure` 에 따라 재시작.
- 요청은 감독 루프 밖(가상 스레드)에서 보내고 결과만 루프로 돌아온다 — 느린 앱이 그 앱의 중지·재시작·업데이트 명령을 `health.timeout` 만큼 붙잡지 않는다. 한 프로세스에 대해 한 번에 하나만 묻고, 결과가 오기 전에 프로세스가 바뀌었으면(중지·재시작) 그 결과는 버린다. 업데이트 시험(trial, §7.5)의 확인은 업데이트 절차가 직접 한다.
- 마지막 확인 시각·결과·응답 시간과 최근 연속 실패 수를 상태로 들고 있고 API 로 보인다.
- 1단계는 상태 코드만 본다. 응답 본문 해석(예: `{"status":"DOWN"}`)은 필요해지면 `health.expect-body` 같은 선택 항목으로 넣는다.

---

## 7. 업데이트

> 이 장은 `update.source` 가 `github`/`folder` 인 앱에만 해당한다. `none`(기본)인 앱은 §4.4.

### 7.1 원칙

1. **파일은 런처만 만진다.** jar 교체·데이터 백업·데이터 복원을 모두 런처가 한다. 백업한 코드가 같은 경로로 복원하므로 "백업한 곳과 복원하는 곳이 다른" 일이 없다. 앱은 묻는 말에 답하기만 한다(§7.6).
2. **데이터 백업은 런처 설정에 적은 폴더만 한다.** `backup.paths` 가 없으면 데이터 백업은 없다 — 롤백은 jar(포인터)만 되돌린다.
3. **데이터 백업은 앱이 멈춘 뒤에 한다.** 멈춘 앱의 파일은 복사만으로 일관된 사본이 된다(SQLite 도 `-wal`/`-shm` 을 함께 복사하면 된다). 앱이 도는 중에 백업하면 백업과 종료 사이에 쓴 내용이 롤백 때 사라진다.
4. **멈추기 전에 앱에게 "지금 멈춰도 되는가"를 묻는다.** 앱이 아니라고 하면 기다린다. 오래 걸리는 작업(인덱싱 등)을 업데이트가 끊지 않게 한다.
5. **아무것도 바꾸기 전의 실패는 거절이다.** 받기·검증·정지 대기·백업 공간 확인에서 실패하면 앱은 그대로 돌거나(정지 전) 그대로 다시 뜬다(정지 후). 바꾼 뒤(포인터 교체 뒤)의 실패만 롤백이다.

### 7.2 흐름

```
check ─► (새 버전 있음) ─► AVAILABLE ──apply(수동/자동)──►
  download ─► verify ─► stop-check(대기) ─► pre-update hook ─► stop ─► backup ─► install ─► switch ─► start ─► trial
                                                                                                          │
                                         ┌──────────────────── healthy within startup-timeout ────────────┤
                                         ▼                                                                ▼
                         commit (정리, post-update hook)               rollback: stop ─► restore data ─► pointer back
                                         │                                ─► rollback hook ─► start previous ─► 확인
                                     result=ok                                                 result=rolled-back
```

| 단계 | 내용 | 실패하면 | 앱 |
|---|---|---|---|
| check | 소스에서 최신 버전 조회(§7.8). 현재보다 높고 받을 파일이 있으면 `AVAILABLE` | 기록만, 다음 주기에 다시 | 실행 중 |
| download | `.launcher/staging/` 에 `.part` 로 받고 완료 후 이름 변경. 크기 상한(`update.max-size-mb`, 기본 1GB). 미리 빈 공간을 재지는 않는다 — 모자라면 쓰기가 실패해 거절된다. GitHub 에서 받을 때 60초 동안 데이터가 오지 않거나(응답 헤더 대기도 60초) 파일 하나가 30분을 넘기면 끊는다 | `rejected: download-failed` | 실행 중 |
| verify | (서명을 요구하면) 체크섬 파일의 Ed25519 서명이 고정한 공개키로 맞다(§7.8), SHA-256 = 체크섬 파일, (선택) jar 안 `build.version` = 릴리즈 버전, jar 가 열리고 `Main-Class`/`Start-Class` 가 있다 | `rejected: <사유>` | 실행 중 |
| stop-check | §7.3. `stop-check.url` 에 `ready:true` 가 나올 때까지 `stop-check.interval`(10초)마다 묻는다 | `stop-check.timeout` 초과 → `rejected: busy-timeout` / 취소 → `rejected: cancelled` | 실행 중 |
| pre-update hook | (선택) `cmd:` hook. 앱이 아직 돌고 있다 | `rejected: pre-update-hook-failed` | 실행 중 |
| backup 공간 확인 | `backup.paths` 의 크기 합 × 1.1 + 100MB 가 백업 위치의 빈 공간보다 크면 멈추지 않는다 | `rejected: no-space-for-backup` | 실행 중 |
| stop | §5.3 정상 종료 → 시간 초과면 트리 강제 종료. **프로세스가 끝난 것을 확인한 뒤** 다음 단계 | (강제 종료로 진행) | 멈춤 |
| backup | §7.4. `backup.paths` 를 `.launcher/backups/<작업 id>/` 로 복사. 없으면 건너뜀 | `rejected: backup-failed`, 부분 사본 삭제, **이전 버전 다시 시작** | 멈춤 |
| install | `versions/<v>/` 에 복사(같은 내용이면 그대로, 다른 내용이면 실패) | `rejected: install-failed`, 이전 버전 다시 시작 | 멈춤 |
| switch | `current.txt` 를 임시 파일 → 원자적 이동으로 교체. **이 순간부터 새 버전** | — | 멈춤 |
| trial | 새 버전 시작, `health.startup-timeout` 안에 200 | rollback | 새 버전 |
| commit | 결과 `ok`, 오래된 버전·백업 정리(§7.4, §7.7), post-update hook(실패해도 롤백하지 않음 — 경고만) | — | 새 버전 |
| rollback | §7.5 | 데이터 복원 실패 → `FAILED`(앱을 띄우지 않는다) | 이전 버전 |

- 롤백 대상은 **한 번도 정상 응답하지 못한 버전**뿐이다. commit 이 끝난 뒤에 생긴 장애는 롤백하지 않고 일반 재시작 규칙을 따른다 — 사용자 요청을 받은 버전을 되돌리면서 데이터를 복원하면 그 사이 데이터를 잃기 때문이다.
- 업데이트 중에는 같은 앱의 다른 요청(start/stop/다른 update)을 받지 않는다(409). 단, stop-check 대기 중의 **취소**(§7.3)는 받는다.
- 정지 전 단계(download~backup 공간 확인)의 실패·취소에서는 앱이 한 번도 멈추지 않는다.

### 7.3 정지 확인 (stop-check)

앱이 "지금 멈추면 안 되는" 작업(문서 인덱싱, 임베딩 재생성, 긴 배치 등)을 하고 있는지 업데이트 전에 묻는다.

- 설정: `stop-check.url`(선택), `stop-check.interval`(기본 `10s`), `stop-check.timeout`(기본 `30m`, `0` = 무제한).
- `stop-check.url` 이 없으면 묻지 않고 바로 다음 단계로 간다.
- 판정은 §7.6 의 응답 규칙을 따른다. `ready:true` 면 진행, 그 밖(`ready:false`, 연결 실패, 2xx 아님, 본문을 읽을 수 없음)은 **아직 안 됨**으로 보고 다음 간격에 다시 묻는다 — 판정할 수 없을 때는 멈추지 않는 쪽을 고른다.
- 대기 중에는 job 단계가 `waiting-stop` 이고, 마지막 응답의 `reason` 과 대기 시작 시각이 API(§9.3 `job`)에 보인다. 앱 화면은 "인덱싱이 끝나면 업데이트합니다 — 문서 3개 남음"처럼 보일 수 있다.
- **시간 제한의 기본값은 30분이다.** 무제한을 기본으로 하지 않는 이유: 앱의 "바쁨" 판정에 버그가 있거나 작업이 매달리면 업데이트가 조용히 영원히 멈춰 있고, 그 동안 다른 업데이트·수명주기 요청이 모두 409 다. 시간을 넘기면 `rejected: busy-timeout`(마지막 `reason` 포함)으로 끝나고 아무것도 바뀌지 않는다. `update.apply=auto` 면 다음 확인 주기에 다시 시도한다. 작업이 몇 시간씩 걸리는 앱은 값을 늘리거나 `0`(무제한)으로 둔다.
- 대기 중 취소: `POST /apps/{id}/update/cancel` (관리자 토큰, 또는 `app-api.allow-apply` 인 앱 토큰) → `rejected: cancelled`.
- 기다리지 않고 진행: 관리자 API 의 `apply?version=X&force=true` 만 stop-check 를 건너뛴다. 앱 토큰으로는 `force` 를 쓸 수 없다(앱 화면의 버튼이 자기 작업을 끊지 못하게).
- `ready:true` 를 받은 뒤 실제 정지까지는 pre-update hook 과 공간 확인 시간뿐이다. 그 사이에 앱이 새 작업을 시작할 수 있는 틈은 남는다 — 앱은 종료 요청(§5.3)을 받으면 진행 중인 작업을 정리하고 끝나야 한다.
- 일반 `stop`/`restart` 요청(관리자가 직접)은 stop-check 를 하지 않는다. 사람이 멈추라고 한 것이기 때문이다.

### 7.4 데이터 백업

**대상** — 앱 설정의 `backup.paths`. **쉼표(`,`)로 구분해 여러 경로**를 적는다. 각 경로는 폴더 또는 파일, `home` 기준 상대 경로 또는 절대 경로.

```properties
backup.paths=data/memory.db, data/converted, D:/shared/rag-index     # 비면(기본) 데이터 백업 없음
backup.keep=3                                  # 남길 백업 수 (성공한 업데이트 기준)
backup.dir=                                    # 비면 {home}/.launcher/backups
```

- 쓰는 법: 항목마다 앞뒤 공백은 지운다. 빈 항목(`a,,b`, 끝의 `,`)은 무시한다. 같은 경로가 두 번 나오면 한 번으로 친다. 경로 안에 쉼표를 쓸 수 없다(쉼표가 든 폴더는 그 부모를 적는다). `${home}`·`${id}`·`${env.<키>}` 치환은 항목마다 적용된다.
- `backup.paths` 가 없으면 backup·restore 단계를 건너뛴다. 결과에 `backup=none` 이 남는다.
- 설정 검증(§4.3): `versions/`, `.launcher/`, `logs/` 와 그 안쪽, `backup.dir` 과 겹치는 경로, 서로 포함하는 두 경로는 거절한다(`CONFIG_ERROR`).
- 앱의 데이터 위치와 `backup.paths` 가 어긋나지 않게, 데이터 위치를 앱에 넘기는 값도 런처 설정에 두고 같은 값을 쓴다 — `env.DATA_DIR=${home}/data`, `backup.paths=${env.DATA_DIR}/memory.db` (§4.3 치환). 앱의 `.env` 에 같은 키가 있어도 `env.*` 가 이긴다(§5.2).

**만드는 법** (앱이 멈춘 뒤)
1. `backup.dir/<작업 id>/` (작업 id = `<버전>-<yyyyMMddHHmmss>`) 를 `.part` 이름으로 만든다.
2. 경로마다 그대로 복사한다(폴더는 트리 전체, 속성·수정 시각 유지, 심볼릭 링크는 따라가지 않고 링크로 복사). SQLite 의 `-wal`/`-shm` 같은 짝 파일은 **파일을 지정했을 때 같은 이름으로 시작하는 짝(`<이름>-wal`, `<이름>-shm`, `<이름>-journal`)도 함께** 복사한다.
3. 지정한 경로가 없으면 오류가 아니라 "없었음"으로 기록한다 — 복원 때 그 경로에 생긴 것을 치운다.
4. `manifest.properties` 에 경로마다 원래 위치·종류(dir/file/absent)·저장 위치(`items/<n>/<이름>`)·짝 파일·파일 수·바이트 수를 쓴다. 복원은 이 기록을 그대로 믿지 않고 지금 설정과 대조한다(§7.5).
5. 다 되면 `.part` 를 떼는 이름 변경으로 확정하고 job 에 `backup=<폴더>` 를 기록한다. 이름이 확정된 백업만 복원에 쓴다.

**보존** — 성공한 업데이트 뒤 최근 `backup.keep` 개만 남긴다(만든 시각 순). 롤백에 쓴 백업은 그 결과를 알아볼 수 있게 남겨 두고 개수에 넣는다. 거절된 업데이트(설치 실패 등 포인터를 바꾸기 전의 실패)의 백업은 바로 지운다 — 데이터를 바꾸지 않았으니 쓸 일이 없다. 끝나지 않은 `.part` 는 다음 업데이트 때 지운다.

**한계** — 백업은 롤백을 위한 것이지 정기 백업이 아니다. 앱 자체의 정기 백업(RAG-Agent 의 DB 백업 등)은 그대로 둔다. 백업(복사)하는 동안 앱이 멈춰 있으므로 다운타임이 데이터 크기만큼 늘어난다 — 큰 폴더(업로드 원본 등)는 넣을지 따져서 정한다. 크기를 재는 공간 확인은 앱을 멈추기 전에 하므로 다운타임에 들지 않는다.

### 7.5 롤백

trial 이 실패하면(시간 안에 200 이 없거나 그 사이 프로세스가 죽음):

1. 새 버전을 멈춘다(§5.3, 끝난 것을 확인).
2. **데이터 복원** (백업이 있을 때) — 경로마다:
   - 지금 있는 것을 `backup.dir/<작업 id>/rejected/` 로 **옮겨 둔다**(같은 볼륨이면 이름 변경, 아니면 복사 뒤 삭제). 새 버전이 남긴 데이터를 원인 조사에 쓸 수 있게 지우지 않는다.
   - 백업에서 그 경로를 복사해 놓는다. `absent` 였던 경로는 옮겨 두기만 한다(없던 상태로 돌아간다).
   - 짝 파일(`-wal`/`-shm`/`-journal`)도 같이 옮기고 복원한다 — 남으면 SQLite 가 새 버전의 WAL 을 복원본 위에 재생한다.
3. 포인터를 이전 버전으로 되돌린다.
4. (선택) `cmd:` rollback hook.
5. 이전 버전을 시작하고 `startup-timeout` 안에 200 을 확인한다. 결과 `rolled-back`.

- **데이터 복원이 실패하면 앱을 띄우지 않는다** — 반쯤 복원된 데이터나 새 버전이 바꾼 데이터(예: 앞으로만 가는 DB 마이그레이션)로 이전 버전을 띄우면 더 망가질 수 있다. 포인터는 이전 버전으로 되돌려 두고(사람이 데이터를 고친 뒤 `start` 하면 검증된 버전이 뜨게), 상태 `FAILED`(사유 `restore-failed`), 결과 `rolled-back` + `restore=failed`, 백업과 `rejected/` 를 그대로 남긴다.
- 이전 버전이 없으면(첫 설치) 되돌릴 수 없으므로 `FAILED`(사유 `no-previous-version`).
- **복원은 백업의 매니페스트를 그대로 믿지 않는다** — 백업 폴더의 파일은 바뀌었을 수 있다. 작업 기록의 백업 위치는 그 앱의 `backup.dir` 바로 아래여야 하고, 매니페스트의 경로는 모두 **지금 설정의** `backup.paths` 에 있어야 하며, 사본은 `items/<n>/<이름>` 에서만, 짝 파일은 그 경로 이름 + `-wal`/`-shm`/`-journal` 만 받는다. 하나라도 어긋나면 아무것도 옮기거나 덮지 않고 복원 실패(위 규칙)로 끝난다. 그래서 백업 뒤 롤백 전에 `backup.paths` 를 바꾸면 그 롤백의 복원은 거절된다.
- 이전 버전도 시간 안에 정상이 되지 않으면 일반 크래시 규칙(§5.1)으로 넘어간다 — 다시 롤백하지 않는다.

### 7.6 런처 → 앱 API (앱이 구현하는 것)

앱이 구현하는 엔드포인트는 셋이고, 모두 **앱 설정에 URL 을 적는 방식**이라 경로는 앱이 정한다. 런처는 아래 요청·응답 모양만 약속한다.

| 이름 | 설정 | 요청 | 필수 여부 |
|---|---|---|---|
| 상태 확인 | `health.url` | `GET` | 업데이트를 쓰면 필수 (§6) |
| 정지 확인 | `stop-check.url` | `GET` | 선택 (§7.3) |
| 정상 종료 | `shutdown.url` | `POST` | 선택, Windows 면 권장 (§5.3) |

**공통**
- 런처는 정지 확인·정상 종료 요청에 `X-Launcher-Token: <앱 토큰>` 헤더를 붙인다(§9.3 의 토큰과 같다). 앱은 이 값을 상수 시간으로 비교하고, 틀리면 403 을 돌려준다. 상태 확인(health)에는 토큰을 붙이지 않는다 — 인증 없이 답해야 한다.
- 런처는 루프백 주소로만 부른다 — 정지 확인·정상 종료 주소가 루프백이 아니면 설정 오류다(§4.3). 앱은 이 엔드포인트를 외부에 열지 않는다(루프백 원격 주소만 받고, 프록시를 거친 요청은 거절).
- 요청 하나의 제한은 `health.timeout`(기본 3초)이고, 응답 전체(헤더와 본문)를 그 안에 받아야 한다. 정상 종료 요청만 5초다.

**정지 확인** — `GET {stop-check.url}?toVersion=<버전>`

```json
200 {"ready": true}
200 {"ready": false, "reason": "문서 인덱싱 중 (3개 남음)"}
```

- `reason` 은 사람이 읽을 한 줄(200자 상한, 런처가 자른다)이다. 앱 화면과 런처 로그에 그대로 보인다.
- 앱은 이 요청에서 **상태를 바꾸지 않는다**(백업하지 않고, 새 작업을 막지도 않는다) — 여러 번 불려도 같은 답이어야 한다.
- `toVersion` 은 정보용이다.

**정상 종료** — `POST {shutdown.url}` → `202` 를 **먼저** 돌려주고 잠시 뒤 정상 종료한다. 그 자리에서 종료하면 응답이 나가기 전에 연결이 끊긴다. 같은 요청이 다시 와도 `202` 를 돌려주되 종료는 한 번만 시작한다.

> 구현: 처음 설계는 "응답 코드와 관계없이 `shutdown.timeout` 동안 기다린다"였다. 지금은 2xx 응답 전체를 5초 안에 받아야 정상 종료 요청이 받아들여진 것으로 보고 `shutdown.timeout` 동안 기다린다. 그 밖(다른 코드, 연결 실패, 5초 초과)이면 곧바로 프로세스 종료(`destroy()`, Windows 에서는 강제 종료)로 넘어간다(§5.3). 그래서 앱은 인증 뒤 곧바로 `202` 를 돌려줘야 한다.

### 7.7 배치와 원자성

- 버전 문자열은 `[0-9]+(\.[0-9]+){1,3}(-[A-Za-z0-9.]+)?`, 64자 이하만. 폴더 이름이 되므로 `../` 같은 값을 막는다.
- 실행 중인 jar 를 덮어쓰지 않는다 → Windows 파일 잠금 문제 없음, 이전 버전이 파일째 남아 롤백할 것이 있다.
- 같은 버전 이름에 다른 내용이 들어오면 덮어쓰지 않고 실패한다.
- 정리는 최근 `keep-versions` 개 + 현재 + 직전. 지우기 실패(파일을 쥔 프로세스)는 업데이트를 막지 않는다.

### 7.8 업데이트 소스

```java
interface UpdateSource {                                           // 앱 설정마다 UpdateSource.of(cfg) 로 만든다
    Optional<Release> latest() throws IOException;                  // 가장 높은 정식 버전. 쓸 파일이 없는 사유는 SourceException
    void download(Release r, Path jarTarget, Path checksumTarget, long maxBytes) throws IOException;
}
// jar · checksum 은 소스가 해석하는 위치 — github 는 URL, folder 는 파일 경로. size 는 모르면 -1
record Release(Version version, String jarName, String jar, String checksum, long size, String notes) {}
```

**github**
- `GET https://api.github.com/repos/{repo}/releases/latest` (초안·사전 릴리즈 제외).
- 받을 파일: `update.github.asset` 패턴에 맞는 jar 와 같은 이름 `.sha256`. 업로드가 끝난(`state=uploaded`) 것만.
- 내려받기 주소: 토큰(`update.github.token-env`)이 없으면 첨부 파일의 `browser_download_url`(`https://github.com/{repo}/releases/download/` 아래만), 있으면 비공개 저장소도 받을 수 있는 API 주소(`{api-base}/repos/{repo}/releases/assets/{id}`, `Accept: application/octet-stream`). 저장소 이름은 대소문자를 가리지 않는다.
- 두 주소 모두 파일 저장소(CDN)로 리다이렉트된다. 런처는 리다이렉트를 직접 따라가며 https 로만 가고, **토큰은 API 호스트에만** 싣는다 — CDN 으로 넘기면 토큰이 새고, 서명된 주소는 두 번째 인증을 거절한다. 리다이렉트로 갈 수 있는 호스트는 API 호스트와 `update.github.download-hosts`(기본 `github.com`, `*.githubusercontent.com`)뿐이다 — 그 밖이면 내려받기를 거절한다(`download-failed`). GitHub 가 파일 저장소 이름을 바꾸면 이 키에 더한다.
- 응답 본문 1MB, 릴리즈 노트 4,000자 상한. 비인증 한도(시간당 60회)를 고려해 수동 확인은 10초 간격 제한.

**folder** (폐쇄망용)
- `update.folder.path` 에 `xxx-1.2.3.jar` + `xxx-1.2.3.jar.sha256` 을 넣으면, 패턴에 맞고 현재보다 높은 것 중 가장 높은 버전을 고른다.
- 체크섬 파일이 없거나 형식이 틀리면 그 파일은 후보가 아니다(사유를 상태에 보인다).
- 받은 파일은 지우지 않는다(같은 폴더를 여러 서버가 공유할 수 있다).

**릴리즈 서명** (선택, `update.signature.public-key`)
- `.sha256` 은 같은 곳(같은 릴리즈·같은 폴더)에서 오므로 전송 오류만 잡는다. 저장소·토큰·공유 폴더를 빼앗긴 경우에도 남의 jar 를 설치하지 않으려면 운영자가 공개키를 **런처 PC 에 고정**하고 서명을 요구한다.
- 형식: Ed25519. 서명하는 대상은 jar 가 아니라 **체크섬 파일** `<jar>.sha256` 이고, 서명은 `<jar>.sha256.sig`(64바이트 그대로 또는 Base64 한 줄)에 둔다 — 체크섬 파일이 jar 의 해시와 이름을 담으므로 이것으로 jar 까지 묶이고, 큰 jar 를 메모리에 올리지 않는다. 공개키는 PEM(`BEGIN PUBLIC KEY`) 파일이다.
- 키를 설정하면: github 는 릴리즈에 `.sha256.sig` 첨부가 없으면 확인 오류, folder 는 `.sha256.sig` 가 없는 jar 를 후보에서 뺀다. verify 단계에서 서명이 없으면 `rejected: signature-missing`, 맞지 않으면 `rejected: signature-invalid`. 키 파일을 읽을 수 없거나 Ed25519 공개키가 아니면 앱이 `CONFIG_ERROR`.
- 앱 저장소의 릴리즈 절차에서 OpenSSL 로 만든다(비밀키는 릴리즈하는 곳에만 둔다):

  ```sh
  openssl genpkey -algorithm ed25519 -out release-key.pem                # 한 번 — 비밀키
  openssl pkey -in release-key.pem -pubout -out release-key.pub.pem       # 한 번 — 런처 PC 에 둘 공개키
  openssl pkeyutl -sign -inkey release-key.pem -rawin -in app-1.2.3.jar.sha256 -out app-1.2.3.jar.sha256.sig   # 릴리즈마다
  ```

**버전 비교** — 숫자 2~4개 + 선택 한정자. 숫자 하나뿐인 것(`2026-11-16`, `v7`)은 버전이 아니다. 같은 번호에서 정식 > 한정자 있음(`0.5.6` > `0.5.6-SNAPSHOT`). 앞의 `v` 는 떼고 읽는다.

### 7.9 중단에 강한 진행 (update-job)

업데이트는 단계마다 `.launcher/update-job.properties` 를 갱신하며 진행한다.

```properties
id=0.5.7-20261209090000
version=0.5.7
previous=0.5.6
stage=backed-up         # downloading | downloaded | verified | waiting-stop | prepared | stopping | stopped | backed-up | installed | switched | trial | rolling-back
startedAt=2026-12-09T09:00:00Z
waitingSince=2026-12-09T09:00:05Z
waitReason=문서 인덱싱 중 (3개 남음)
backup=C:/apps/rag-agent/.launcher/backups/0.5.7-20261209090000      # backup.paths 가 없으면 none
```

런처가 도중에 죽었다가 다시 뜨면:

| 기록된 stage | 상황 | 다시 뜬 런처가 하는 일 |
|---|---|---|
| `downloading`, `downloaded`, `verified`, `waiting-stop`, `prepared` | 아무것도 안 바뀜, 앱은 실행 중 | job 을 버리고 `result=interrupted`. 앱이 돌고 있으면 그대로 붙는다 |
| `stopping`, `stopped` | 앱만 멈춤(또는 멈추는 중), 백업은 없거나 `.part` | 부분 백업을 지우고 job 을 버린 뒤 이전 버전을 띄운다 |
| `backed-up`, `installed` | 포인터는 아직 이전 버전, 데이터는 손대지 않음 | job 을 버리고 이전 버전을 띄운다(백업은 남는다, 보존 규칙대로 정리) |
| `switched`, `trial` | 새 버전 | 새 버전 시험을 **처음부터 다시** 한다. 실패하면 정상 롤백(§7.5) |
| `rolling-back` | 복원 도중 | 복원을 **처음부터 다시** 한다(백업에서 다시 덮는 것은 몇 번 해도 같다. 이미 옮겨 둔 `rejected/` 는 덮지 않고 그 옆에 번호를 붙인다) → 포인터 → 이전 버전 시작 |

- 포인터 교체는 `switched` 기록 **직전**에 한다. 포인터가 바뀌었는데 기록이 `installed` 로 남은 경우는 `current.txt == version` 으로 알아채고 `switched` 로 본다.

- "이전 버전을 띄운다"(`stopping`·`stopped`·`backed-up`·`installed`)는 `start.on-launcher-start` 와 관계없이 한다 — 업데이트 전에 돌고 있던 앱(`wasRunning=true`)이고, 사용자가 멈춘 앱이 아니고, 이전 실행의 프로세스가 살아 있어 다시 붙은 경우가 아닐 때. 업데이트 전에 멈춰 있던 앱은 멈춘 채로 둔다.
- 결과는 `.launcher/result.properties` 에 남는다: `status`(`ok`·`rolled-back`·`rejected`·`interrupted`), `version`, `from`, `reason`, `at`, `backup`(`none`·백업 폴더), `restore`(`ok`·`failed`·`none`), `hook.<이름>`(각 hook 결과).

### 7.10 적용 정책

- `update.apply=manual`(기본): 확인 결과는 `AVAILABLE` 로 보이기만 하고, API/CLI 로 적용한다. 적용 요청에는 **버전을 명시**해야 한다(`apply?version=0.5.7`) — 확인 이후 더 새 버전이 나와 엉뚱한 버전이 적용되는 것을 막는다.
- `update.apply=auto`: 확인 직후 적용한다. stop-check 시간 초과로 거절되면 다음 확인 주기에 다시 시도한다. 운영 시간대 제한(maintenance window)은 2단계.

---

## 8. Hook

Hook 은 업데이트 절차에 **앱별 추가 작업**을 끼우는 선택 기능이다. 데이터 백업·복원(§7.4, §7.5)과 정지 확인(§7.3)은 hook 이 아니라 런처의 정해진 단계라서, 대부분의 앱은 hook 이 필요 없다.

### 8.1 형식과 시점

형식은 `cmd:<명령>` 하나다. 작업 폴더는 `home`, 셸로 실행한다(Windows `cmd.exe /c`, 그 밖 `/bin/sh -c`) — 리다이렉트·`&&` 를 쓸 수 있다. 값 안의 `${version}`·`${from-version}`·`${id}`·`${home}`·`${backup-dir}`(이번 업데이트의 백업 폴더, 없으면 빈 값) 은 실행 때 채운다.

| hook | 언제 | 앱 | 실패하면 |
|---|---|---|---|
| `hook.pre-update` | stop-check 통과 뒤, 정지 전 | 실행 중 | `rejected: pre-update-hook-failed`, 아무것도 바뀌지 않음 |
| `hook.post-update` | commit 뒤 | 새 버전 실행 중 | 경고만 |
| `hook.rollback` | 데이터 복원·포인터 되돌리기 뒤, 이전 버전 시작 전 | 멈춤 | 이전 버전은 그래도 띄우고 결과에 `hook.rollback=failed` |

- 예전 설계의 `http:` hook(앱이 백업하고 경로를 돌려주는 방식)과 `builtin:restore-sqlite` 는 없앴다. 백업한 쪽(앱)과 복원하는 쪽(런처)이 갈라져 경로가 두 곳에 있었고, 앱이 도는 중의 백업이라 종료 전에 쓴 내용이 롤백 때 사라졌기 때문이다(§7.1).

### 8.2 입력과 판정

- 입력(환경변수): 앱과 같은 환경(`env-file` → `env.*`, 업데이트 토큰 변수는 뺀다 — §5.2) 위에 `LAUNCHER_APP_ID`, `LAUNCHER_HOOK`(이름), `LAUNCHER_FROM_VERSION`, `LAUNCHER_TO_VERSION`, `LAUNCHER_BACKUP_DIR`(이번 업데이트의 백업 폴더, 없으면 빈 값). 앱의 데이터 위치(`DATA_DIR` 등)를 hook 이 그대로 쓸 수 있게 앱 환경을 넘긴다.
- 성공 판정: 종료 코드 0. `hook.timeout`(기본 120초)을 넘기면 프로세스 트리를 강제 종료하고 실패.
- 출력은 런처 로그에 남기기만 한다(앞뒤 각 2,000자). 다음 단계로 값을 넘기는 약속은 없다. 출력은 파이프가 아니라 `.launcher/hook-<이름>-*.log` 파일로 받아 hook 이 끝나는 순간 읽고 지운다 — hook 이 출력을 물려받은 백그라운드 자식(서비스를 띄우는 스크립트 등)을 남겨도 결과는 hook 의 종료 코드로 바로 정해진다.

---

## 9. 관리 API 와 CLI

### 9.1 API

- `api.bind`(기본 `127.0.0.1`), `api.port`. 모든 요청에 `Authorization: Bearer <launcher.token>` 이 필요하다. 토큰은 첫 기동 때 32바이트 난수로 만들고 소유자만 읽고 쓰게 한다(POSIX `rw-------`, Windows 는 소유자 · SYSTEM · Administrators 만 남긴 ACL — 앱 토큰도 같다). 비교는 상수 시간.
- `0.0.0.0` 등 루프백이 아닌 주소에 바인딩하면 기동 때 경고한다(1단계에서는 TLS 없음).
- 응답은 JSON. 시각은 ISO-8601 UTC.

| 메서드 · 경로 | 내용 |
|---|---|
| `GET /apps` | 앱 목록과 요약 상태 (상태, 버전, pid, 마지막 health, 업데이트 가능 여부) |
| `GET /apps/{id}` | 상세: 요약 상태에 더해 앱 home, 크래시 창 안의 횟수(`crashesInWindow`), 다음 재시작 시각, 출력 파일(`logFile`), 업데이트 상태(§9.3 본문 — 마지막 결과 포함), `requiredBy` |
| `POST /apps/{id}/start` · `/stop` · `/restart` | 수명주기 조작. `FAILED` 는 `start` 로 풀린다. `start` 는 멈춘 선행 앱을 함께 시작한다. `stop` 은 기대는 앱이 돌고 있으면 409, `?cascade=true` 면 그 앱들을 먼저 멈춘다(§5.6) |
| `POST /apps/start-all` · `/apps/stop-all` | 선후 관계 순서(중지는 역순)로 전체 시작·중지 |
| `POST /apps/{id}/update/check` | 즉시 확인 |
| `POST /apps/{id}/update/apply?version=X[&force=true]` | 적용 (진행 중이면 409, 버전 불일치면 400). 마지막으로 확인한 최신 버전과 다르면 소스를 다시 확인하되, 마지막 확인이 10초 안이면 그 결과로 답한다(틀린 버전을 거듭 보내 GitHub 호출 한도를 쓰지 못하게). `force=true` 는 stop-check 대기를 건너뛴다 — 관리자 토큰만(§7.3) |
| `POST /apps/{id}/update/cancel` | stop-check 대기 중인 업데이트 취소(`rejected: cancelled`). 대기 단계가 아니면 409 — 정지 뒤에는 취소할 수 없다 |
| `GET /apps/{id}/logs?tail=200` | 최근 stdout 파일의 끝부분 |
| `GET /launcher` | 런처 버전, 기동 시각, 설정 오류 목록 |
| `GET /apps/{id}/update` | 업데이트 상태(§9.3 과 같은 본문) |
| `POST /apps/{id}/rotate-app-token` | 앱 토큰 새로 만들기 |

> 구현: 수명주기 조작·적용은 기다리지 않고 `202` 를 돌려준다(결과는 `GET /apps/{id}` 로 본다). 즉시 확인은 앱마다 10초에 한 번(`429`)이고 결과가 저장될 때까지(최대 30초) 기다렸다 돌려준다. 적용은 선행 앱이 모두 `RUNNING` 이어야 한다(`409 dependency-not-running`).

### 9.2 CLI

```
java -jar app-launcher.jar --run [--home DIR]         # 서비스 본체 (OS 서비스가 이걸 띄운다)
java -jar app-launcher.jar --ctl status [id]
java -jar app-launcher.jar --ctl start|stop|restart <id>
java -jar app-launcher.jar --ctl stop <id> --cascade  # 기대는 앱들을 먼저 멈춘다(§5.6)
java -jar app-launcher.jar --ctl start|stop --all
java -jar app-launcher.jar --ctl update check|apply <id> [--version X] [--force]
java -jar app-launcher.jar --ctl update cancel <id>
java -jar app-launcher.jar --ctl update status <id>
java -jar app-launcher.jar --ctl logs <id> [--tail N]
java -jar app-launcher.jar --ctl rotate-app-token <id>
java -jar app-launcher.jar --validate                 # 설정만 검사하고 끝냄
java -jar app-launcher.jar --install                  # home 기본 구조(launcher.properties · apps/ · logs/). 있는 파일은 두고
java -jar app-launcher.jar --add-app                  # 대화형으로 앱 설정 초안 만들기
java -jar app-launcher.jar --version
```

모든 명령은 `--home DIR` 을 받는다(기본: 현재 폴더). `--home` 뒤에 폴더가 없으면 어느 명령이든 사용법 오류(종료 코드 2)다 — 현재 폴더로 읽어 엉뚱한 곳에 런처를 띄우지 않게. 옛 이름 `run`·`ctl`·`add-app`·`validate`(앞의 `--` 없이)도 받는다.

`--ctl` 은 같은 home 의 `launcher.properties`·`launcher.token` 을 읽어 API 를 부른다. Windows 용으로 이것을 감싸는 `launcher.cmd` 를, Linux/macOS 용으로 `launcher.sh`(POSIX sh) 를 둔다(PowerShell 스크립트는 만들지 않는다).

### 9.3 앱용 API — 앱 화면에서 업데이트 알림·적용

**목적**: 업데이트 정보의 출처를 런처 하나로 모은다. 앱은 GitHub 를 직접 조회하지 않고, 자기 설정 화면(RAG-Agent 의 `/admin` 「새 버전」 카드 등)에서 런처에 묻는다. 그래서 확인 주기·소스·검증 규칙이 런처 한 곳에만 있고, 폐쇄망의 `folder` 소스도 앱 화면에 그대로 보인다.

**인증 — 앱 범위 토큰**
- 앱마다 별도 토큰을 만들어 `<앱 home>/.launcher/app.token` 에 둔다(첫 등록 때 생성, 런처가 재시작돼도 유지 — 다시 붙은 앱이 계속 쓸 수 있게).
- 앱을 띄울 때 `LAUNCHER_API_URL`, `LAUNCHER_APP_TOKEN` 환경변수로 넘긴다(§5.2).

> 구현: 토큰 교체(`rotate-app-token`)는 즉시 파일과 런처의 비교 값을 바꾼다. 실행 중인 앱은 옛 토큰을 쥐고 있으므로 **다음 기동까지 401** 이다 — 교체 뒤 앱을 재시작할 것. 그 재시작(정상 종료)과 정지 확인은 앱이 쥔 옛 토큰으로 보내고, 다시 띄우는 앱에 새 토큰을 넘긴다. 다른 런처가 잡은 앱의 토큰은 바꾸지 않는다(409). 앱에는 `LAUNCHER_APP_VERSION`(실행 중인 버전)도 넘어간다.
- 이 토큰으로는 **자기 앱의 `/update` 경로와 `POST /apps/{id}/restart`** 만 부를 수 있다. 자기 앱의 다른 경로(start/stop 등)는 403, 다른 앱의 경로는 그 앱의 토큰이 아니므로 401 이다. 관리자 토큰(`launcher.token`)과 섞이지 않는다.
- 토큰을 바꾸려면 `launcher --ctl rotate-app-token <id>` → 다음 앱 기동부터 새 값.

**엔드포인트** (앱 토큰 또는 관리자 토큰)

| 메서드 · 경로 | 내용 | 조건 |
|---|---|---|
| `GET /apps/{id}/update` | 현재 버전, 최신 버전, 새 버전 여부, 릴리즈 노트(4,000자 상한), 마지막 확인 시각·오류, 진행 중 업데이트 단계, 마지막 결과(`ok`/`rolled-back`/…), 앱이 적용할 수 있는지(`canApply`) | 항상 |
| `POST /apps/{id}/update/check` | 즉시 확인 (10초 간격 제한, 넘으면 429) | `app-api.allow-check` |
| `POST /apps/{id}/update/apply?version=X` | 적용 요청. **202 를 먼저 돌려준 뒤** 진행한다(진행 중에 런처가 이 앱을 멈추므로). 앱 토큰으로는 `force` 를 쓸 수 없다(400) | `app-api.allow-apply` |
| `POST /apps/{id}/update/cancel` | stop-check 대기 중인 업데이트 취소 | `app-api.allow-apply` |
| `POST /apps/{id}/restart` | 자기 앱 재시작 요청 — 설정(LLM 등) 변경 적용. **202 를 먼저 돌려주고 5초 뒤** 그 앱만 정상 종료 후 다시 띄운다(런처는 재시작하지 않는다). 그 5초 사이에 관리자가 멈췄거나 업데이트가 시작됐으면 하지 않는다. 정지 확인은 묻지 않는다. 앱 토큰은 30초 간격 제한(넘으면 429). 관리자 토큰은 즉시·제한 없음 | `app-api.allow-restart` |

응답 예:

```json
{
  "appId": "rag-agent",
  "source": "github",
  "current": "0.5.6",
  "latest": "0.5.7",
  "available": true,
  "notes": "…",
  "checkedAt": "2026-12-09T00:00:03Z",
  "checkError": null,
  "job": null,
  "lastResult": { "status": "ok", "version": "0.5.6", "from": "0.5.5", "reason": "", "at": "2026-12-01T00:10:00Z",
                  "backup": "none", "restore": "none" },
  "canCheck": true,
  "canApply": false,
  "canRestart": false
}
```

정지 확인을 기다리는 동안의 `job`:

```json
"job": { "version": "0.5.7", "stage": "waiting-stop", "waitingSince": "2026-12-09T09:00:05Z",
         "waitReason": "문서 인덱싱 중 (3개 남음)", "waitDeadline": "2026-12-09T09:30:05Z" }
```

`waitDeadline` 은 `stop-check.timeout=0`(무제한)이면 `null` 이다.

**앱 쪽에서 할 일** (앱 설정·화면에서 구현)
- 설정: 런처 주소·토큰(기본값은 위 환경변수), 사용 여부. 값이 없으면 업데이트 카드를 숨기거나 "런처 없음"으로 보인다.
- 화면: `GET /apps/{id}/update` 로 카드를 그리고, `canCheck`/`canApply` 에 따라 버튼을 켠다. `job.stage=waiting-stop` 이면 `waitReason` 과 [취소] 를 보인다.
- 적용 뒤: 앱이 곧 멈췄다 새 버전으로 뜬다. 화면은 지금 RAG-Agent 처럼 "연결이 끊김 → 다시 응답하면 새로 고침"으로 알아챈다. 롤백됐으면 다시 뜬 옛 버전이 `lastResult=rolled-back` 을 보인다.
- 앱 토큰은 브라우저로 내보내지 않는다 — 앱 서버가 런처를 부르고, 화면은 앱 서버의 관리자 전용 엔드포인트를 부른다.

### 9.4 OS 서비스로 띄우기

- 런처 자신의 재시작은 OS 가 맡는다. 런처는 앱만 맡는다.
- Windows: WinSW 같은 서비스 래퍼로 `--run` 을 등록하는 예제 설정을 제공한다.
- Linux: systemd 유닛 예제를 제공한다. `KillMode=process` 로 둬야 런처 서비스를 멈출 때 앱(자식)까지 함께 죽지 않는다 — §5.4 원칙과 맞춘다.
- Windows 서비스 래퍼가 자식 프로세스를 함께 죽이는지(Job Object)는 우선순위가 낮다 — 문제가 되면 그때 래퍼 설정이나 `on-shutdown` 으로 맞춘다. (§12 참고 항목)

---

### 9.5 앱 연동 라이브러리 (`app-launcher-integration`)

**왜**: §7.6 의 엔드포인트(정지 확인·정상 종료)와 그 보호 규칙(루프백만, 프록시 거절, 토큰 상수 시간 비교, 토큰이 없으면 404), §9.3 앱용 API 클라이언트(루프백 확인·짧은 타임아웃·캐시·사유 읽기)는 **앱마다 똑같다**. 앱마다 직접 구현하면 보안 규칙이 앱마다 갈라지고, 약속을 바꿀 때 모든 앱을 따로 고쳐야 한다. 그래서 이 저장소에서 jar 로 만들어 앱이 의존성으로 넣는다. 앱마다 다른 것은 **"지금 바쁜가" 판정**과 **화면의 업데이트 카드**뿐이다.

라이브러리는 선택이다 — 런처 쪽 약속은 여전히 §7.6 의 HTTP URL 세 개라서, 라이브러리를 안 쓰는 앱(다른 언어, 다른 프레임워크)도 같은 계약을 직접 구현하면 된다(`docs/TARGET-APP-API.md`).

jar 하나(`com.applauncher:app-launcher-integration`, Java 17 — Spring Boot 3 앱도 쓸 수 있게)에 두 패키지가 있다. 컴파일과 자동 시험(`AppLauncherAutoConfigurationTest`)은 Spring Boot 4.2 로만 한다 — Boot 3 은 두 버전에 같은 API 만 쓰게 만들었지만 자동 시험으로 확인하지 않으므로, Boot 3 앱에 넣을 때는 그 앱에서 정지 확인·종료 엔드포인트를 한 번 확인한다. Spring 이 없는 앱은 클라이언트 패키지만 쓰면 된다 — 자동 설정 클래스는 Spring Boot 가 `AutoConfiguration.imports` 를 읽을 때만 로드된다.

**클라이언트** (`com.applauncher.client` — JDK 만)

| 클래스 | 역할 |
|---|---|
| `LauncherSettings` | 런처가 넘긴 환경변수(`LAUNCHER_API_URL`·`LAUNCHER_APP_TOKEN`·`LAUNCHER_APP_ID`·`LAUNCHER_APP_VERSION`)와 앱 설정 값을 합친다. 설정 값이 비면 환경변수 |
| `LauncherClient` | §9.3 앱용 API — `status()`(30초 캐시, 만료 순간 동시에 불려도 런처에는 한 번만 묻는다) · `refresh()` · `check()` · `apply(version)` · `cancel()` · `restart()`. 주소는 **루프백만**(IP 리터럴·`localhost`, 이름을 풀지 않는다 — 아니면 `CONFIG_ERROR` 로 아무 요청도 하지 않는다), 연결·읽기 3초(확인은 런처가 결과를 저장할 때까지 35초, 적용은 런처가 버전을 다시 확인할 수 있어 40초). 상태는 `Mode` 다섯(`OFF`·`UNMANAGED`·`CONFIG_ERROR`·`UNREACHABLE`·`OK`). 런처의 거절은 상태 코드와 런처가 준 `message` 를 담은 `LauncherException` |
| `LauncherRequestGuard` | 런처가 보낸 요청인가 — 원격 주소가 루프백, `X-Forwarded-For` 없음, `X-Launcher-Token` 상수 시간 비교. 결과는 `ALLOW` / `NOT_FOUND`(앱 토큰이 없다 — 런처로 실행되지 않음) / `FORBIDDEN` |
| `StopGuard` | 앱이 구현하는 한 가지 — "지금 멈추면 안 되면 사유, 괜찮으면 빈 값". 여러 개를 둘 수 있다 |
| `StopCheck` | `StopGuard` 들을 물어 `{"ready":…,"reason":…}` 를 만든다. 첫 "바쁨" 의 사유를 쓴다. guard 가 예외를 던지면 **바쁨**으로 본다(판정할 수 없으면 멈추지 않는다, §7.3) |

**자동 설정** (`com.applauncher.spring` — Spring Boot 3·4, Spring MVC. 이하 "스타터")

- 자동 설정이 등록하는 것:
  - `LauncherClient` 빈 (`@ConditionalOnMissingBean`)
  - `GET {base-path}/stop-check` · `POST {base-path}/shutdown` (기본 `base-path=/internal/launcher`). 보호는 `LauncherRequestGuard`. 정지 확인은 앱의 모든 `StopGuard` 빈을 묻는다. 종료는 202 를 먼저 돌려주고 잠시 뒤 `SpringApplication.exit` → `System.exit`. 다시 와도 202 를 돌려주고 종료는 한 번만 시작한다.
  - Spring Security 가 있으면 그 **두 경로만** 맡는 `SecurityFilterChain`(CSRF·세션 없음, 확인은 위 보호가 한다). `{base-path}` 아래에 앱이 둔 다른 경로는 이 체인에 들지 않고 앱의 보안 규칙을 따른다. 앱의 체인보다 먼저 잡도록 순서가 높다(`app-launcher.security-order`, 기본 `Ordered.HIGHEST_PRECEDENCE + 100`). 앱이 같은 이름의 빈을 만들면 물러난다.
  - 이벤트 `LauncherShutdownRequestedEvent`(종료 요청을 받았다) — 앱이 감사 기록 등에 쓴다.
- 설정 (`app-launcher.*`):

  ```properties
  app-launcher.enabled=true               # false 면 아무것도 등록하지 않는다
  app-launcher.url=                       # 비면 LAUNCHER_API_URL
  app-launcher.token=                     # 비면 LAUNCHER_APP_TOKEN
  app-launcher.app-id=                    # 비면 LAUNCHER_APP_ID, 그것도 없으면 spring.application.name
  app-launcher.base-path=/internal/launcher
  app-launcher.endpoints-enabled=true     # 엔드포인트·보안 체인만 끈다(클라이언트는 남는다)
  # app-launcher.security-order=<정수>    # 보안 체인 순서. 기본 Ordered.HIGHEST_PRECEDENCE + 100
  app-launcher.shutdown-delay-millis=300  # 종료 요청에 202 를 보낸 뒤 종료를 시작하기까지
  ```
- 앱이 할 일: 의존성 추가 · `StopGuard` 빈(바쁜 작업마다) · (선택) 업데이트 카드 — `LauncherClient` 를 주입받아 관리자 전용 엔드포인트에서 부른다. 앱 전용 필터(예: 모든 URL 에 걸린 자동 로그인 필터)가 `{base-path}/**` 를 막으면 앱이 그 필터에서 그 경로를 빼야 한다 — 스타터는 앱의 필터를 알 수 없다.
- 하지 않는 것: 화면(카드)·관리자 권한 판정 — 앱마다 화면 기술과 권한 모델이 다르다.

**배포 — jar 하나 · pom 하나**: 처음엔 `client`·`spring-boot-starter`·부모 pom 의 다섯 파일이었다. Maven 은 의존성의 pom 을 읽을 때 그 **부모 pom 과 `<scope>import</scope>` BOM 까지** 받으려 하므로, 공개 저장소에 없는 이 라이브러리를 앱 저장소에 동봉하거나 폐쇄망으로 옮길 때 파일이 늘고 하나만 빠져도 앱 빌드가 멈춘다. 그래서 한 모듈로 합치고 그 pom 은 **부모도 BOM 가져오기도 두지 않으며** Spring 버전을 직접 적는다(전부 `provided` — 앱에 전이되는 의존성 0). 결과는 `integration/target/app-launcher-integration-<버전>.jar` 와 `integration/pom.xml`(→ `app-launcher-integration-<버전>.pom`) 두 파일이다.

- 공개 Maven 저장소에는 아직 올리지 않는다(§12). 앱은 두 파일을 **파일 기반 Maven 저장소**(`libs/maven/com/applauncher/app-launcher-integration/<버전>/`)로 동봉하고 pom `<repositories>` 에 `file://${project.basedir}/libs/maven` 을 둔다 — RAG-Agent 가 그렇게 한다. 사내 미러를 쓰는 폐쇄망은 `settings.xml` 의 `<mirrorOf>*</mirrorOf>` 가 그 파일 저장소까지 가로채므로 `*,!<그 저장소 id>` 로 뺀다.
- **릴리즈 버전만 내보낸다**(SNAPSHOT 금지) — 같은 이름으로 내용이 바뀌면 각 PC 의 `~/.m2` 사본이 남고, 앱 릴리즈가 어느 라이브러리로 빌드됐는지 알 수 없다.
- 개발 중에는 `./mvnw install` 로 `~/.m2` 에 넣어 앱에서 시험해도 된다.

**호환**: 런처와 라이브러리의 약속은 §7.6·§9.3 의 HTTP 계약이다. 라이브러리 버전과 런처 버전은 따로 올라가도 되도록 계약은 **필드 추가만** 한다(모르는 필드는 양쪽 모두 무시한다).

## 10. 기존 앱의 전환

### 10.1 RAG-Agent

| 지금 (앱 안의 런처 연동) | 전환 후 |
|---|---|
| `launcher/*` (런처 jar, `classifier=launcher`) | 삭제. 로직은 app-launcher 로 이동 (`Layout`, 체크섬, trial/롤백, 데이터 복원) |
| `UpdateApplyService` (받기·검증·백업·pending·종료 코드 42) | 삭제. 받기·검증·업데이트 전 데이터 백업은 런처(`backup.paths`) |
| `UpdateCheckService` / `AppVersion` (GitHub 직접 조회) | 삭제. 조회·검증 규칙은 런처의 github 소스로 이동 |
| `/admin` 「새 버전」 카드 · 관리 메뉴 `NEW` 배지 · `UpdateController` | 유지하되 **데이터 출처를 런처 앱용 API(§9.3)로** 바꾼다 — 스타터의 `LauncherClient`(§9.5) |
| `app.update.*` 설정 (`enabled`, `cron`, `repo`, `api-base`) | 스타터의 `app-launcher.*`(§9.5)로 대체. `/settings` 운영 카드에 조회 전용으로 보인다(토큰은 마스킹) |
| `LauncherWatchdog` | 삭제 (§5.4 원칙과 반대) |
| `Min-Launcher-Protocol`, `RAG_SUPERVISED`, `RAG_LAUNCHER_*` | 삭제. 약속이 HTTP 엔드포인트로 바뀐다 |
| `/api/v1/health` | 그대로 liveness 로 쓴다 |
| 신규 | `app-launcher-integration` 의존성 — `GET /internal/launcher/stop-check`, `POST /internal/launcher/shutdown`(§7.6, §9.5). 앱이 구현하는 것은 `StopGuard` 둘(문서 인덱싱 · 임베딩 재생성)과 종료 감사 기록뿐이다. 앱은 업데이트를 위해 백업하지 않는다 |

- 배치(`versions/`, `current.txt`)가 같아서 기존 설치본은 앱 설정 파일만 만들면 등록된다. `jar.name=rag-agent-{version}.jar`.
- 앱 설정 예:
  ```properties
  env.DATA_DIR=${home}/data
  stop-check.url=http://127.0.0.1:8080/internal/launcher/stop-check
  shutdown.url=http://127.0.0.1:8080/internal/launcher/shutdown
  backup.paths=${env.DATA_DIR}/memory.db,${env.DATA_DIR}/converted
  ```
  `memory.db` 하나에 대화·설정·문서 레지스트리·키워드 색인·(sqlite-vec 이면) 벡터가 다 있다. `converted/`(변환 MD)는 재인덱싱이 읽는 원본이라 DB 와 같은 시점으로 되돌려야 한다. 업로드 원본(`docs/`)·이미지는 크고 업데이트가 바꾸지 않으므로 넣지 않는다. Chroma 백엔드의 벡터는 런처 밖(Chroma 서버)이라 대상이 아니다.
- `.env` 의 `DATA_DIR` 은 지운다 — 런처의 `env.DATA_DIR` 이 이기지만, 둘이 다르면 사람이 헷갈린다.
- 관리자 화면의 [업데이트] 버튼은 런처가 `canApply=true` 를 줄 때만 켠다(앱 설정 `app-api.allow-apply=true`). 끄면 카드는 알림만 보인다.
- 런처 없이 실행하면(`LAUNCHER_API_URL` 없음) 카드는 "런처로 실행되지 않음"을 보이고 바깥으로 요청하지 않는다 — 폐쇄망 전제와 같은 동작.

### 10.1.1 앱 쪽 구현 규칙 (RAG-Agent, md2docu 공통)

아래 규칙 중 앞의 둘은 연동 라이브러리의 클라이언트(§9.5)가 지킨다 — 라이브러리를 쓰는 앱은 화면과 권한만 맞추면 된다.

- 런처 호출은 **앱 서버에서만** 한다. 앱 토큰을 템플릿·JS·로그에 내보내지 않는다.
- 런처가 응답하지 않으면 카드에 "런처에 연결할 수 없음"을 보이고 앱 동작에는 영향을 주지 않는다(타임아웃 짧게, 3초).
- 화면은 지금처럼 주기적으로 앱 서버의 조각만 다시 읽는다. 런처 조회 결과는 앱 서버가 짧게(예: 30초) 캐시해 화면 폴링이 런처로 그대로 가지 않게 한다.
- 적용 버튼은 관리자 전용 + CSRF. 앱 서버는 화면이 보낸 `version` 을 그대로 런처에 넘긴다(런처가 최신 버전과 다르면 400).

### 10.2 md2docu

- liveness 엔드포인트 추가 (예: `GET /api/health` → 200).
- 정상 종료 엔드포인트(선택, Windows 운영이면 권장).
- 릴리즈에 jar + `.sha256` 을 올리는 스크립트 (RAG-Agent `release.sh` 의 해당 부분을 참고).
- DB 가 없으므로 `backup.paths` 는 비워 둔다(롤백은 jar 만). 긴 변환 작업이 있으면 `stop-check.url` 을 구현한다.
- Spring Boot 앱이면 `app-launcher-integration` 을 넣는다(§9.5) — 정지 확인·정상 종료가 따라온다.
- (선택) 설정 화면에 업데이트 카드: §10.1.1 규칙대로 런처 앱용 API 를 부른다(스타터의 `LauncherClient`).

### 10.3 새 앱을 등록하는 최소 조건

**실행·중지만** (§4.4)
1. `java -jar` 로 실행되는 jar 하나 (`jar.path`)
2. (권장) 200 을 돌려주는 liveness URL — 없으면 프로세스 생존으로만 판정

**업데이트까지**
1. 위 1번 + liveness URL (필수)
2. GitHub 릴리즈 또는 폴더에 `<이름>-<버전>.jar` + `.sha256`
3. (선택) 롤백 때 되돌릴 데이터가 있으면 `backup.paths`, 끊으면 안 되는 작업이 있으면 `stop-check.url`, Windows 면 `shutdown.url`

**다른 앱이 먼저 떠야 하면**: `depends-on` (§5.6)

---

## 11. 확장 계획

| 단계 | 내용 |
|---|---|
| **1단계 (MVP)** | §4~§9 전부: 여러 앱 감독, 다시 붙기, liveness, **선후 관계(depends-on)**, **업데이트 없는 실행 전용 앱**, github/folder 업데이트, 정지 확인, 데이터 백업·복원, trial/롤백, `cmd:` hook, 관리 API/CLI, **앱용 API(앱 범위 토큰)**, OS 서비스 예제 · RAG-Agent 의 업데이트 카드를 런처 API 로 전환 |
| 2단계 | 설정 다시 읽기(앱 추가·제거·변경을 런처 재시작 없이) · 알림(webhook/메일: 크래시 한도, 업데이트 결과) · 업데이트 시간대 제한 · 외부 대기 조건(런처 밖 서비스의 URL/포트가 열릴 때까지 기다리기) · 간단한 웹 관리 화면(API 위에) |
| 3단계 | `run.type=command`(Java 가 아닌 앱: 실행 파일, Python, llama-server 등) · zip 배포물(jar 하나가 아닌 앱) · 런처 자신의 업데이트 |

확장 지점은 처음부터 인터페이스로 둔다: `RunStrategy`(java-jar → command), `UpdateSource`(github, folder → 사내 저장소), `Notifier`(2단계).

---

## 12. 미결 사항

결정이 필요한 것들. 결정하면 해당 절을 고치고 여기서 지운다.

- **연동 라이브러리의 배포 저장소** (§9.5): 지금은 앱 저장소에 jar·pom 두 파일을 동봉한다. 앱이 늘면 Maven Central(받는 쪽 인증 없음, 사내 미러가 보통 이미 프록시한다)에 올리고 동봉을 지우는 것이 다음 단계다. GitHub Packages 는 받을 때도 토큰이 필요해 고르지 않는다.

참고 (우선순위 낮음): Windows 서비스 래퍼(WinSW 등)가 자식 프로세스를 Job Object 로 묶어 함께 죽이는지 — 문제가 되면 그때 확인한다.

### 결정된 사항 (2026-12-09)

| 항목 | 결정 | 반영 위치 |
|---|---|---|
| 의존성 | 최대한 JDK 로 직접 구현, 공수가 지나치게 클 때만 최소 라이브러리 | §2.2, §2.3 |
| Windows 서비스 래퍼의 자식 처리 | 중요도 매우 낮음 — 미결에서 참고 항목으로 내림 | §9.4 |
| 앱 화면의 업데이트 알림 | 런처에 앱용 API 를 두고, 각 앱이 자기 설정·화면에서 그 API 를 불러 구현한다. 앱은 GitHub 를 직접 조회하지 않는다 | §4.2, §5.2, §9.3, §10.1, §10.1.1 |
| 이름 | `app-launcher` 로 확정 | 전체 |
| 런처 서비스 중지 시 앱 처리 | 기본 `leave-running`(앱은 계속 실행), `on-shutdown=stop-apps` 로 바꿀 수 있다 | §4.1, §5.3 |
| API 보안 | 1단계는 루프백 바인딩 + 토큰(관리자 토큰 / 앱 범위 토큰). TLS·사용자 구분은 원격 관리가 필요해질 때 | §9.1, §9.3 |
| 앱 선후 관계 | 1단계에 포함. `depends-on` 으로 시작·중지 순서와 대기 조건을 정한다 | §4.2, §5.6 |
| 업데이트 없는 앱 | 1단계에 포함. `update.source=none`(기본값) + 고정 jar 경로(`jar.path`)로 실행·중지·상태 확인만 | §4.4 |
| 데이터 백업의 주체 | 런처. 백업할 폴더/파일을 앱 설정 `backup.paths` 에 적고, 없으면 데이터 백업은 없다. 앱이 정지한 뒤 복사한다 | §7.1, §7.4 |
| 앱의 백업 엔드포인트(`pre-update` http hook) | 없앤다. `http:`·`builtin:` hook 도 없애고 `cmd:` 만 남긴다 | §8 |
| 정지 전 확인 | `stop-check.url` 을 10초마다 묻는다. 기본 한도 30분(`0` = 무제한), 넘기면 아무것도 바꾸지 않고 거절. 대기 중 취소 가능, 관리자만 `force` | §7.3 |
| 앱 쪽 연동 | 앱마다 직접 구현하지 않고 이 저장소의 jar 하나(`app-launcher-integration` — JDK 전용 클라이언트 + Spring Boot 자동 설정)를 넣는다. 런처 쪽 약속은 HTTP 계약 그대로라 라이브러리는 선택이다 | §2.1, §9.5 |

---

## 13. 테스트 전략

RAG-Agent 런처의 방식을 이어 간다.

- **단위**: 설정 파싱·검증, 기간/치환, 버전 비교, `Layout`(설치·포인터·정리), job 단계 복구 판정, hook 출력 파싱.
- **시나리오 (진짜 자식 프로세스)**: Java 가짜 앱 jar(`StubApp` 계승)를 실행 인자로 행동을 정해 띄운다 — N초 뒤 정상, 바로 종료, 끝내 정상 안 됨, 운영 중 health 실패, 종료 요청 무시 등.
  - 크래시 재시작과 한도 → `FAILED`
  - 운영 중 health 실패 → 재시작
  - 정상 종료 URL → 시간 초과 → 트리 강제 종료
  - 업데이트 성공 / 체크섬 불일치 / pre-update hook 실패(아무것도 안 바뀜) / trial 실패 → 롤백 + rollback hook
  - stop-check: `ready:false` 동안 대기 → `ready:true` 에 진행 / 시간 초과 → `busy-timeout`(앱이 한 번도 멈추지 않음) / 대기 중 취소 / 연결 실패는 "아직 안 됨" / 앱 토큰의 `force` 400
  - 데이터 백업: 정지 뒤 복사(파일·폴더·`absent`·짝 파일), trial 실패 시 복원 — 새 버전이 바꾼 파일·새로 만든 파일·지운 파일이 모두 백업 시점으로 돌아가고 `rejected/` 에 남는다 / 백업 공간 부족 → 정지 전 거절 / 백업 실패 → 이전 버전 재시작 / 복원 실패 → `FAILED`, 앱을 띄우지 않음 / `backup.paths` 없음 → 포인터만 롤백
  - **런처를 각 job 단계에서 죽였다 다시 띄우기** → §7.9 표대로 복구 (`waiting-stop`, `backed-up`, `rolling-back` 포함)
  - **런처 재시작 후 다시 붙기** (pid + 시작 시각 일치/불일치)
  - 두 앱 동시: 한 앱의 업데이트·크래시 루프가 다른 앱의 상태를 바꾸지 않는다
  - 선후 관계: A→B 기동 순서, B 만 시작하면 A 도 시작, A 중지 409 / cascade 역순 중지, `on-failure` 세 값(ignore·stop·restart), 선행 앱 timeout → `FAILED`, 관계없는 앱의 동시 시작, A 업데이트 중 B 영향(기본 없음), A 가 멈춘 상태에서 B 업데이트 409
  - 업데이트 없는 앱: `jar.path` 로 실행·중지·재시작, `health.url` 없이 `ready-delay` 판정, update API 409/`source:none`, 앱 토큰 미전달
- **설정 검증 단위**: 순환·없는 id·자기 참조가 관련 앱만 `CONFIG_ERROR` 로 만드는지, `jar.path` + `update.source≠none` 거절, 업데이트 사용인데 `health.url` 없음 거절, `backup.paths` 의 금지 위치·서로 포함 거절, `cmd:` 아닌 hook 거절, `${env.X}` 치환
  - 앱 범위 토큰: 자기 `/update`·`/restart` 만 통과, 자기 앱의 수명주기 조작은 403, 다른 앱 경로는 401, `allow-apply=false` 면 적용 403, 앱이 요청한 적용이 202 뒤 그 앱을 멈추고 교체
- **직접 구현 부품**: JSON 파서(정상·깨진 입력 표, 깊이·크기 상한), cron 식(경계 시각 표) — 라이브러리 대신 직접 만든 만큼 표 기반 테스트를 두껍게 둔다.
- 소스 테스트: github 는 로컬 HTTP 서버로 API·다운로드를 흉내 낸다. folder 는 임시 폴더.
- 시나리오 테스트는 느리므로 태그로 나눠 평소 빌드에서 빼고 릴리즈 빌드에서 돌린다(RAG-Agent 의 `long-running` 관례).

> 구현: 지금 시나리오 33개가 1~2분이라 평소 `mvnw test` 에 포함한다(태그 `scenario` — 빼려면 `-Dtest.excludedGroups=scenario`). 몇 분 단위로 늘면 그때 기본 제외로 바꾼다. 아직 없는 시나리오: 런처를 job 단계마다 실제로 죽이기(지금은 job 파일을 미리 써 두고 복구만 본다), 정상 종료 URL 무시 → 트리 강제 종료, 선행 앱 timeout, 두 앱 동시 업데이트.

---

## 부록 A. RAG-Agent 런처에서 가져오는 것

| 출처 (RAG-Agent) | 가져오는 것 |
|---|---|
| `launcher/Layout.java` | `versions/` + `current.txt` 배치, 버전 문자열 검증, 원자적 포인터 교체, 멱등 설치, 정리 |
| `launcher/Launcher.java` | trial → 확정/롤백 절차, "이미 적용됨" 판정, 크래시 창 계산, 트리 강제 종료 순서, 잠금 파일, DB 복원 시 `-wal`/`-shm` 처리(→ §7.5 데이터 복원) |
| `launcher/Jars.java` | SHA-256, jar 안 `build.version` 읽기 |
| `launcher/Props.java` | 이스케이프 없는 줄 단위 properties, 원자적 이동 |
| `service/UpdateCheckService.java` · `AppVersion.java` | GitHub 릴리즈 조회·첨부 파일 고르기·주소 제한·본문 상한, 버전 비교 규칙 |
| `test/.../launcher/StubApp`, `StubJars`, `LauncherScenariosTest` | 가짜 앱과 시나리오 테스트 틀 |

가져오지 않는 것: 종료 코드 42 약속, `pending.properties` 를 앱이 쓰는 방식, 앱이 업데이트 전에 DB 를 백업하는 방식, `Min-Launcher-Protocol`, `LauncherWatchdog`, `RAG_*` 환경변수.
