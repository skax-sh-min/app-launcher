# app-launcher — 설계 문서

> 상태: 초안 (2026-12-09) · 대상 앱: RAG-Agent, md2docu, 이후 추가될 Java 앱
> 이 문서는 **무엇을 왜 그렇게 하는가**를 적는다. 구현이 이 문서와 달라지면 해당 절에 「구현:」 표시를 남긴다.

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
| 등록된 앱의 실행 · 정상 종료 · 강제 종료 · 재시작 | 앱 설정 내용 관리(앱의 `.env`, DB 등) |
| 크래시 재시작 (횟수 제한) | 여러 서버에 걸친 배포·오케스트레이션 |
| 주기적 liveness 확인, 실패 시 재시작 | 메트릭 수집·대시보드 |
| 업데이트: 확인 → 받기 → 검증 → 교체 → 확인 → 실패 시 롤백 | 런처 자신의 자동 업데이트 |
| 업데이트 전후 hook (앱별 DB 백업·복원 등) | 웹 관리 화면 (2단계) |
| 로컬 관리 API + CLI, 앱이 자기 업데이트 정보를 묻는 앱용 API | 원격 접속 관리 |
| 앱 사이 선후 관계 (시작·중지 순서, §5.6) | 여러 서버에 걸친 의존 관계 |
| 업데이트 없이 실행·중지만 하는 앱 (§4.4) | |

### 1.4 설계 원칙

1. **앱은 런처를 몰라도 된다.** 약속은 liveness URL 하나(업데이트를 쓰는 앱은 필수, 실행만 하는 앱은 권장)다. 나머지(정상 종료 URL, hook)는 선택이다.
2. **런처가 죽거나 재시작돼도 앱은 멈추지 않는다.** 다시 뜬 런처가 실행 중인 앱에 다시 붙는다(§5.4).
3. **앱끼리 서로 막지 않는다.** 앱마다 감독자(supervisor) 하나, 잠금 하나, 상태 파일 하나를 쓴다.
4. **교체와 롤백은 포인터 파일 하나를 원자적으로 바꾸는 것이다.** 실행 중인 jar 를 덮어쓰지 않는다(RAG-Agent 런처에서 검증된 방식, §7.2).
5. **어느 단계에서 죽어도 다음 기동 때 이어서 하거나 안전하게 버린다.** 업데이트는 단계를 디스크에 기록하며 진행한다(§7.4).
6. **업데이트는 선택 기능이다.** 실행·중지·상태 확인만 쓰는 앱도 같은 방식으로 등록한다(§4.4).
7. **확장할 자리를 인터페이스로 둔다.** 실행 방식(`run.type`), 업데이트 소스(`update.source`), hook 종류(`http:`/`cmd:`/`builtin:`)를 처음부터 갈래로 만든다.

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
                │      │  │                    └─ Verifier · Installer · Hooks     │
                │      │  └──── HealthMonitor ── GET liveness URL                   │
                │      └─────── ProcessControl ── start / stop / kill tree / adopt  │
                │                                                                  │
                │   ControlApi (127.0.0.1, 토큰) ◄── CLI `launcher ctl ...`        │
                └──────────────────────────────────────────────────────────────────┘
                          │ 자식 프로세스 (stdout/stderr 는 파일로 직접)
                          ▼
                  java -jar versions/0.5.7/rag-agent-0.5.7.jar   ← current.txt
```

### 2.1 모듈

| 모듈 | 책임 |
|---|---|
| `config` | `launcher.properties`, `apps/*.properties` 읽기·검증. 잘못된 앱 설정은 그 앱만 등록하지 않고 사유를 남긴다(다른 앱은 뜬다) |
| `supervisor` | 앱 하나의 상태기계(§5). 실행·재시작·업데이트 요청을 **한 줄로 세워** 처리한다 — 같은 앱에 두 동작이 겹치지 않는다 |
| `process` | 프로세스 시작(명령 조립, 환경변수, 출력 리다이렉트), 정상 종료 → 강제 종료, 프로세스 트리 정리, 기존 프로세스 다시 붙기 |
| `health` | liveness 폴링, 시작 대기(startup)와 운영 중 감시(liveness) 판정 |
| `update` | 소스에서 새 버전 찾기 → 받기 → 검증 → 설치 → 시험 → 확정/롤백. 단계 기록(`update-job.properties`) |
| `hooks` | `http:` / `cmd:` / `builtin:` hook 실행, 출력 값 수집 |
| `layout` | 앱 home 의 `versions/`, `current.txt`, 오래된 버전 정리 |
| `api` | 로컬 관리 HTTP API (JDK `com.sun.net.httpserver`) |
| `cli` | `launcher run` (서비스 본체), `launcher ctl ...` (API 호출) |
| `state` | 앱별 상태 파일 읽기·쓰기 (pid, 시작 시각, 버전, 마지막 결과) |

### 2.2 기술 선택

- **Java 21, 최대한 JDK 로 직접 구현한다.** 이유: 런처는 모든 앱보다 오래 살고 가장 늦게 업데이트되는 부분이라, 의존성 취약점 때문에 런처를 다시 배포하는 일을 줄인다.
- **라이브러리는 직접 구현의 공수가 지나치게 클 때만, 최소한으로** 넣는다. 판단 기준:
  1. JDK 로 만들면 수백 줄을 넘고, 정확성 검증(테스트 표)까지 큰 부담인가
  2. 잘못 만들면 보안·데이터 손실로 이어지는 영역인가 (예: TLS, 암호)
  3. 의존성 자체가 작고(전이 의존성 없음 권장) 오래 유지되는 것인가
  - 넣을 때는 **이 문서의 §2.3 표에 사유와 함께 기록**하고, 실행 jar 하나로 묶어(shade) 배포한다.
- 설정은 properties, 런처 로그·상태 파일은 줄 단위 텍스트를 쓴다.
- 동시성: 앱마다 가상 스레드. 공유 상태는 `AppRegistry`(선후 관계 그래프 포함, §5.6)와 각 supervisor 의 상태뿐이다.
- 로그: 런처 자신의 로그는 `logs/launcher.log` (날짜별 회전, 직접 구현). 앱의 출력은 런처를 거치지 않는다(§5.4).

### 2.3 직접 구현 / 라이브러리 판단

| 필요한 것 | 결정 | 사유 |
|---|---|---|
| HTTP 클라이언트 (health, GitHub, hook) | JDK `java.net.http.HttpClient` | 충분하다 |
| 관리 API 서버 | JDK `com.sun.net.httpserver` | 로컬 전용 소량 요청이라 충분하다 |
| JSON 출력 (API 응답) | 직접 구현 | 작은 출력기면 된다 |
| JSON 읽기 (GitHub API 응답, 앱 요청 본문) | **직접 구현** (최소 파서: 객체·배열·문자열·숫자·불린·null) | 200줄 안팎. 입력 상한(1MB)·깊이 상한을 두고 테스트 표로 검증한다 |
| cron 식 | 직접 구현 (분·시·일·월·요일, `*` `,` `-` `/` 만) | 필요한 부분이 작다. 초 필드·특수 문자(`L`, `W`, `#`)는 지원하지 않는다 |
| SHA-256, 난수 토큰 | JDK `MessageDigest`, `SecureRandom` | — |
| 프로세스 트리, pid·시작 시각 | JDK `ProcessHandle` | — |
| 파일 잠금, 원자적 이동 | JDK NIO | — |
| 로그 회전 | 직접 구현 (날짜별 파일 + 보존 일수) | 단순하다 |
| (2단계) 웹 관리 화면 | 미정 — 정적 HTML + API 호출로 라이브러리 없이 가능한지 먼저 본다 | |

현재 라이브러리는 **0개**다.

---

## 3. 디렉터리 배치

### 3.1 런처 home

```
launcher-home/
  app-launcher.jar
  launcher.properties        # 런처 자신의 설정 (§4.1)
  launcher.token             # 관리 API 토큰 — 첫 기동 때 생성, 파일 권한으로 보호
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
  data/                      # 앱 소유 — 런처는 건드리지 않는다 (hook 이 건드리는 것은 앱 설정이 정한다)
  logs/
    stdout-20261209-091500.log   # 기동 1회 = 파일 1개
  .launcher/
    lock                     # 이 앱을 감독하는 런처가 쥐는 잠금
    state.properties         # pid, 시작 시각, 버전, 상태 (§5.4 다시 붙기에 쓴다)
    update-job.properties    # 진행 중인 업데이트의 단계 기록 (§7.4)
    result.properties        # 마지막 업데이트 결과
    staging/                 # 받는 중인 파일 (.part)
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
```

### 4.2 앱 설정 `apps/<id>.properties`

```properties
# ── 식별 ──
id=rag-agent                         # 파일 이름과 같아야 한다. [a-z0-9-]{1,40}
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
env.DATA_DIR=C:/apps/rag-agent/data
env-file=.env                        # 선택. home 기준. env.* 가 이긴다
start.on-launcher-start=true

# ── 선후 관계 (§5.6) ──
depends-on=                          # 먼저 정상이어야 하는 앱 id 들, 쉼표 구분. 예: chroma,embedding
depends-on.timeout=300s              # 선행 앱이 정상이 되기를 기다리는 한도. 넘기면 이 앱은 FAILED(사유: dependency-timeout)
depends-on.on-failure=ignore         # 선행 앱이 운영 중 죽거나 재시작될 때: ignore(기본) | stop | restart

# ── 상태 확인 ──
health.url=http://127.0.0.1:8080/api/v1/health   # 업데이트를 쓰면 필수, 아니면 선택 (§4.4)
health.ready-delay=                  # health.url 이 없을 때: 프로세스가 이만큼 살아 있으면 '정상'으로 본다 (예: 10s)
health.startup-timeout=180s          # 기동 후 이 안에 200 이 나와야 '정상'
health.interval=10s
health.timeout=3s                    # 요청 하나의 제한
health.failure-threshold=3           # 운영 중 연속 실패 횟수 → 재시작
health.on-failure=restart            # restart | report (재시작하지 않고 상태만 바꾼다)

# ── 종료 ──
shutdown.url=                        # 선택. 있으면 POST 로 정상 종료 요청
shutdown.timeout=30s                 # 넘기면 프로세스 트리 강제 종료

# ── 재시작 ──
restart.delay=5s
restart.crash-limit=5
restart.crash-window=300s            # 이 안에 crash-limit 번 죽으면 FAILED (수동 시작 필요)
restart.on-clean-exit=false          # 종료 코드 0 이면 다시 띄우지 않는다

# ── 업데이트 ──
update.source=github                 # none(기본) | github | folder — none 이면 아래 update.* · hook.* 는 무시
update.github.repo=skax-sh-min/RAG-Agent
update.github.asset=rag-agent-{version}.jar   # 체크섬은 같은 이름 + .sha256
update.github.token-env=             # 선택. 비공개 저장소면 토큰을 담은 환경변수 이름
update.folder.path=                  # source=folder 일 때: jar + .sha256 을 넣는 폴더
update.check=cron:0 9 * * *          # cron:<식> | interval:<기간> | manual
update.apply=manual                  # manual | auto
update.keep-versions=3
update.verify.build-info=true        # jar 안 build-info.properties 의 build.version = 릴리즈 버전

# ── 앱이 런처에 묻기 (§9.3) ──
app-api.enabled=true                 # 앱에 자기 업데이트 정보를 볼 수 있는 토큰을 준다
app-api.allow-check=true             # 앱이 '지금 확인'을 요청할 수 있다
app-api.allow-apply=false            # 앱이 '적용'을 요청할 수 있다 (관리자 화면의 업데이트 버튼)

# ── hook (선택) ──
hook.pre-update=http:POST http://127.0.0.1:8080/internal/update/prepare
hook.post-update=
hook.rollback=builtin:restore-sqlite db=${home}/data/memory.db backup=${pre-update.dbBackup}
hook.timeout=120s
```

### 4.3 설정 규칙

- 기간은 `ms`/`s`/`m`/`h` 접미사. 접미사가 없으면 거절한다(단위 실수 방지).
- `${home}`, `${id}`, `${version}`, `${pre-update.<키>}` 치환만 지원한다.
- **검증 실패는 그 앱만 등록하지 않는다.** 런처 로그와 `GET /apps` 에 `config-error` 상태와 사유로 보인다.
- 설정을 바꾸면 1단계에서는 **런처를 재시작**해야 반영된다. 앱은 멈추지 않으므로(§5.4) 부담이 작다. 실행 중 다시 읽기는 2단계.
- 같은 `home` 을 두 앱이 쓰면 둘 다 거절한다.
- 설정 파일은 임의 명령(`cmd:` hook, `java.opts`)을 실행할 수 있으므로 **런처 서비스 계정만 쓸 수 있는 권한**으로 둔다. 운영 문서에 적는다.
- `jar.path` 와 `update.source≠none` 을 함께 쓰면, 또는 업데이트를 쓰는데 `health.url` 이 없으면 그 앱은 `CONFIG_ERROR`.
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
| 업데이트 API · 앱용 API | 사용 | `GET /apps/{id}/update` 는 `"source":"none"`, `available:false` 를 돌려주고 check/apply 는 409. 앱에 `LAUNCHER_APP_TOKEN` 을 넘기지 않는다(`app-api.enabled` 는 무시) |
| hook | 사용 | 무시 |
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
- 환경변수: 런처 환경 → `env-file` → `env.*` 순으로 덮는다. 그 위에 런처가 넣는 값:
  - `LAUNCHER_APP_ID`, `LAUNCHER_APP_VERSION` — 정보용. 앱이 읽지 않아도 된다.
  - `app-api.enabled=true` 면 `LAUNCHER_API_URL`, `LAUNCHER_APP_TOKEN` — 앱이 런처의 앱용 API(§9.3)를 부를 때 쓴다. 앱이 자기 설정으로 덮을 수 있다.
- 출력: `stdout`/`stderr` 를 **`logs/stdout-<시각>.log` 파일로 직접 리다이렉트**한다(`ProcessBuilder.redirectOutput(File)`). 파이프로 받지 않는다 — §5.4.
  - 오래된 stdout 파일은 `log.keep-days` 로 정리한다. 앱 자체 로그(logback 등)는 앱이 관리한다.

### 5.3 종료

정상 종료가 중요한 이유: Windows 에서 `Process.destroy()` 는 사실상 강제 종료(TerminateProcess)라서 Spring 의 종료 처리(SQLite 정리, 진행 중 작업 마무리)가 돌지 않는다.

1. `shutdown.url` 이 있으면 `POST` 한다. 없으면 Linux/macOS 는 `destroy()`(SIGTERM).
2. `shutdown.timeout` 동안 종료를 기다린다.
3. 남아 있으면 **자손부터** `destroyForcibly()`, 그다음 본 프로세스. (RAG-Agent 런처의 `stopChild` 와 같은 순서 — 래퍼 뒤에 남은 자식이 포트·파일을 쥐지 않게)
4. Windows 에서 `shutdown.url` 이 없으면 런처 로그에 한 번 경고한다("정상 종료 수단 없음 — 강제 종료됨").

> 구현: 종료 요청에는 `X-Launcher-Token: <앱 토큰>` 헤더가 붙는다 — 앱은 이 값이 `LAUNCHER_APP_TOKEN` 과 같을 때만 종료하면 된다(아무나 앱을 끄지 못하게). 경고는 "한 번"이 아니라 그런 종료마다 남는다.

런처 서비스가 멈출 때(OS 서비스 중지)는 기본적으로 **앱을 멈추지 않는다**(§5.4). 앱까지 멈추려면 `launcher ctl stop --all` 을 먼저 하거나 `launcher.properties` 의 `on-shutdown=stop-apps` (기본 `leave-running`).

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
- 런처의 "모두 중지"(`ctl stop --all`, `on-shutdown=stop-apps`)는 **역순**으로 멈춘다 — 기대는 앱부터.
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
- `ctl status` 는 시작 순서대로 정렬해 보인다.

---

## 6. 상태 확인 (liveness)

- 판정: `GET health.url` → **200 이면 정상**. 그 밖의 상태 코드, 연결 실패, `health.timeout` 초과는 실패.
- 두 구간:
  - **시작 대기**: 프로세스 시작 후 `health.startup-timeout` 안에 첫 200. 이 구간의 실패는 세지 않는다(뜨는 중).
  - **운영 감시**: `health.interval` 마다. 연속 `health.failure-threshold` 회 실패면 `UNHEALTHY` → `on-failure` 에 따라 재시작.
- 마지막 확인 시각·결과·응답 시간과 최근 연속 실패 수를 상태로 들고 있고 API 로 보인다.
- 1단계는 상태 코드만 본다. 응답 본문 해석(예: `{"status":"DOWN"}`)은 필요해지면 `health.expect-body` 같은 선택 항목으로 넣는다.

---

## 7. 업데이트

> 이 장은 `update.source` 가 `github`/`folder` 인 앱에만 해당한다. `none`(기본)인 앱은 §4.4.

### 7.1 흐름

```
check ─► (새 버전 있음) ─► AVAILABLE ──apply(수동/자동)──►
  download ─► verify ─► pre-update hook ─► stop app ─► install ─► switch pointer ─► start ─► trial
                                                                                          │
                                         ┌──────────── healthy within startup-timeout ────┤
                                         ▼                                                ▼
                               commit (prune, post-update hook)            rollback: stop ─► pointer back
                                         │                                    ─► rollback hook ─► start previous
                                     result=ok                                          result=rolled-back
```

| 단계 | 내용 | 실패하면 |
|---|---|---|
| check | 소스에서 최신 버전 조회(§7.3). 현재보다 높고, 받을 파일이 있으면 `AVAILABLE` | 기록만, 다음 주기에 다시 |
| download | `.launcher/staging/` 에 `.part` 로 받고 완료 후 이름 변경. 크기 상한(기본 1GB), 빈 공간 확인 | `rejected: download-failed` |
| verify | SHA-256 = 체크섬 파일, (선택) jar 안 `build.version` = 릴리즈 버전, jar 가 열리고 `Main-Class`/`Start-Class` 가 있다 | `rejected: <사유>` — 앱은 계속 돈다 |
| pre-update hook | 앱이 아직 **돌고 있을 때** 실행(DB 백업 등). 출력 값을 job 에 기록 | **업데이트 중단**, 아무것도 바꾸지 않음 |
| stop | §5.3 정상 종료 | 강제 종료로 진행 |
| install | `versions/<v>/` 에 복사(이미 같은 내용이면 그대로, 다른 내용이면 실패) | `rejected: install-failed`, 이전 버전 다시 시작 |
| switch | `current.txt` 를 임시 파일 → 원자적 이동으로 교체. **이 순간부터 새 버전** | — |
| trial | 새 버전 시작, `startup-timeout` 안에 200 | rollback |
| commit | 오래된 버전 정리(현재·직전 버전은 보호), post-update hook(실패해도 롤백하지 않음 — 경고만) | — |
| rollback | 정지 → 포인터를 직전 버전으로 → rollback hook(앱이 **멈춘 상태**) → 직전 버전 시작 | 직전 버전이 없으면 `FAILED` |

- 롤백 대상은 **한 번도 정상 응답하지 못한 버전**뿐이다. commit 이 끝난 뒤에 생긴 장애는 롤백하지 않고 일반 재시작 규칙을 따른다 — 사용자 요청을 받은 버전을 되돌리면서 DB 를 복원하면 그 사이 데이터를 잃기 때문이다(RAG-Agent 런처의 판단과 같다).
- 업데이트 중에는 같은 앱의 다른 요청(start/stop/다른 update)을 받지 않는다(409).

### 7.2 배치와 원자성

RAG-Agent 런처의 `Layout` 규칙을 그대로 가져온다.

- 버전 문자열은 `[0-9]+(\.[0-9]+){1,3}(-[A-Za-z0-9.]+)?`, 64자 이하만. 폴더 이름이 되므로 `../` 같은 값을 막는다.
- 실행 중인 jar 를 덮어쓰지 않는다 → Windows 파일 잠금 문제 없음, 이전 버전이 파일째 남아 롤백할 것이 있다.
- 같은 버전 이름에 다른 내용이 들어오면 덮어쓰지 않고 실패한다.
- 정리는 최근 `keep-versions` 개 + 현재 + 직전. 지우기 실패(파일을 쥔 프로세스)는 업데이트를 막지 않는다.

### 7.3 업데이트 소스

```java
interface UpdateSource {
    Optional<Release> latest(AppConfig app) throws IOException;   // 가장 높은 정식 버전
    void download(Release r, Path jarTarget, Path shaTarget) throws IOException;
}
record Release(String version, URI jar, URI sha256, long size, String notes) {}
```

**github**
- `GET https://api.github.com/repos/{repo}/releases/latest` (초안·사전 릴리즈 제외).
- 받을 파일: `update.github.asset` 패턴에 맞는 jar 와 같은 이름 `.sha256`. 업로드가 끝난(`state=uploaded`) 것만.
- 내려받기 주소는 `https://github.com/{repo}/releases/download/` 아래만 허용한다(리다이렉트 대상 CDN 은 허용 목록으로).
- 응답 본문 1MB, 릴리즈 노트 4,000자 상한. 비인증 한도(시간당 60회)를 고려해 수동 확인은 10초 간격 제한.
- RAG-Agent `UpdateCheckService` 의 검증 규칙을 옮긴다.

**folder** (폐쇄망용)
- `update.folder.path` 에 `xxx-1.2.3.jar` + `xxx-1.2.3.jar.sha256` 을 넣으면, 패턴에 맞고 현재보다 높은 것 중 가장 높은 버전을 고른다.
- 체크섬 파일이 없거나 형식이 틀리면 그 파일은 후보가 아니다(사유를 상태에 보인다).
- 받은 파일은 지우지 않는다(같은 폴더를 여러 서버가 공유할 수 있다).

**버전 비교** — RAG-Agent `AppVersion` 규칙: 숫자 2~4개 + 선택 한정자. 숫자 하나뿐인 것(`2026-11-16`, `v7`)은 버전이 아니다. 같은 번호에서 정식 > 한정자 있음(`0.5.6` > `0.5.6-SNAPSHOT`). 앞의 `v` 는 떼고 읽는다.

### 7.4 중단에 강한 진행 (update-job)

업데이트는 단계마다 `.launcher/update-job.properties` 를 갱신하며 진행한다.

```properties
version=0.5.7
previous=0.5.6
stage=switched          # downloaded | verified | prepared | stopped | installed | switched | trial
startedAt=2026-12-09T09:00:00Z
pre-update.dbBackup=C:/apps/rag-agent/data/db-backups/pre-update-0.5.7.db
```

런처가 도중에 죽었다가 다시 뜨면:

| 기록된 stage | 다시 뜬 런처가 하는 일 |
|---|---|
| `downloaded`~`prepared` | 아직 아무것도 안 바뀜 → job 을 버리고 `result=interrupted`. 앱이 멈춰 있으면 현재 버전으로 띄운다 |
| `stopped`, `installed` | 포인터는 아직 이전 버전 → job 을 버리고 이전 버전으로 띄운다 |
| `switched`, `trial` | 새 버전 시험을 **처음부터 다시** 한다(띄우고 startup-timeout). 실패하면 정상 롤백 |

- 포인터 교체는 `switched` 기록 **직전**에 한다. 포인터가 바뀌었는데 기록이 `installed` 로 남은 경우는 `current.txt == version` 으로 알아채고 `switched` 로 본다(RAG-Agent 런처의 "이미 적용됨" 판정과 같은 이유).
- 결과는 `.launcher/result.properties` 에 남는다: `status`(`ok`·`rolled-back`·`rejected`·`interrupted`), `version`, `reason`, `at`, `hooks`(각 hook 결과).

### 7.5 적용 정책

- `update.apply=manual`(기본): 확인 결과는 `AVAILABLE` 로 보이기만 하고, API/CLI 로 적용한다. 적용 요청에는 **버전을 명시**해야 한다(`apply?version=0.5.7`) — 확인 이후 더 새 버전이 나와 엉뚱한 버전이 적용되는 것을 막는다.
- `update.apply=auto`: 확인 직후 적용한다. 운영 시간대 제한(maintenance window)은 2단계.

---

## 8. Hook

### 8.1 종류

| 형식 | 예 | 실행 조건 |
|---|---|---|
| `http:<METHOD> <URL>` | `http:POST http://127.0.0.1:8080/internal/update/prepare` | 앱이 **돌고 있어야** 의미가 있다 → `pre-update`, `post-update` 에만 허용 |
| `cmd:<명령>` | `cmd:scripts/restore-db.cmd` | 어느 hook 이든. 작업 폴더 `home` |
| `builtin:<이름> <키=값>...` | `builtin:restore-sqlite db=... backup=...` | 런처에 내장된 동작 |

- `rollback` hook 은 앱이 멈춘 상태에서 돌므로 `http:` 를 쓸 수 없다(설정 검증에서 거절).

### 8.2 입력과 출력

- 입력(환경변수): `LAUNCHER_APP_ID`, `LAUNCHER_HOOK`(이름), `LAUNCHER_FROM_VERSION`, `LAUNCHER_TO_VERSION`, 그리고 앞선 hook 의 출력 값 `LAUNCHER_PRE_UPDATE_<KEY>`.
- 출력: `http:` 는 응답 본문, `cmd:` 는 stdout 에서 **`key=value` 줄만** 읽는다. 값은 job 에 `<hook>.<key>` 로 기록되고 뒤 hook 의 `${pre-update.<key>}` 로 쓸 수 있다.
- 성공 판정: `http:` 는 2xx, `cmd:` 는 종료 코드 0. `hook.timeout` 을 넘기면 실패.
- 실패의 의미: `pre-update` 실패 → 업데이트 중단 / `post-update` 실패 → 경고만 / `rollback` 실패 → 직전 버전은 그래도 띄우고 결과에 `rollbackHook=failed` 를 남긴다.

> 구현: `http:` hook 에도 `X-Launcher-Token: <앱 토큰>` 헤더가 붙는다(앱이 준비 엔드포인트를 런처 호출로만 열 수 있게). 결과 파일의 키는 `hook.<이름>=ok|failed` 이고 hook 출력은 `hook.<이름>.<key>` 다(예: `hook.rollback.restored=true`).

### 8.3 내장 hook

- `builtin:restore-sqlite db=<파일> backup=<파일>` — RAG-Agent 런처의 `restoreDatabase` 를 옮긴 것. `-wal`/`-shm` 을 먼저 지우고(남으면 SQLite 가 새 버전의 WAL 을 복원본 위에 재생한다) 백업을 복사한다. `backup` 이 비었거나 파일이 없으면 아무것도 하지 않고 "복원 안 함"으로 기록한다.
- 내장 hook 은 여러 앱에 공통으로 쓰일 것이 확인된 경우에만 늘린다.

---

## 9. 관리 API 와 CLI

### 9.1 API

- `api.bind`(기본 `127.0.0.1`), `api.port`. 모든 요청에 `Authorization: Bearer <launcher.token>` 이 필요하다. 토큰은 첫 기동 때 32바이트 난수로 만들고 파일 권한으로 보호한다. 비교는 상수 시간.
- `0.0.0.0` 등 루프백이 아닌 주소에 바인딩하면 기동 때 경고한다(1단계에서는 TLS 없음).
- 응답은 JSON. 시각은 ISO-8601 UTC.

| 메서드 · 경로 | 내용 |
|---|---|
| `GET /apps` | 앱 목록과 요약 상태 (상태, 버전, pid, 마지막 health, 업데이트 가능 여부) |
| `GET /apps/{id}` | 상세: 설정 요약(비밀 값 제외), 크래시 기록, 마지막 업데이트 결과 |
| `POST /apps/{id}/start` · `/stop` · `/restart` | 수명주기 조작. `FAILED` 는 `start` 로 풀린다. `start` 는 멈춘 선행 앱을 함께 시작한다. `stop` 은 기대는 앱이 돌고 있으면 409, `?cascade=true` 면 그 앱들을 먼저 멈춘다(§5.6) |
| `POST /apps/start-all` · `/apps/stop-all` | 선후 관계 순서(중지는 역순)로 전체 시작·중지 |
| `POST /apps/{id}/update/check` | 즉시 확인 |
| `POST /apps/{id}/update/apply?version=X` | 적용 (진행 중이면 409, 버전 불일치면 400) |
| `GET /apps/{id}/logs?tail=200` | 최근 stdout 파일의 끝부분 |
| `GET /launcher` | 런처 버전, 기동 시각, 설정 오류 목록 |
| `GET /apps/{id}/update` | 업데이트 상태(§9.3 과 같은 본문) |
| `POST /apps/{id}/rotate-app-token` | 앱 토큰 새로 만들기 |

> 구현: 수명주기 조작·적용은 기다리지 않고 `202` 를 돌려준다(결과는 `GET /apps/{id}` 로 본다). 즉시 확인은 앱마다 10초에 한 번(`429`)이고 결과가 저장될 때까지(최대 30초) 기다렸다 돌려준다. 적용은 선행 앱이 모두 `RUNNING` 이어야 한다(`409 dependency-not-running`).

### 9.2 CLI

```
java -jar app-launcher.jar run [--home DIR]           # 서비스 본체 (OS 서비스가 이걸 띄운다)
java -jar app-launcher.jar ctl status [id]
java -jar app-launcher.jar ctl start|stop|restart <id> [--cascade]
java -jar app-launcher.jar ctl start|stop --all
java -jar app-launcher.jar ctl update check|apply <id> [--version X]
java -jar app-launcher.jar ctl update status <id>
java -jar app-launcher.jar ctl logs <id> [--tail N]
java -jar app-launcher.jar ctl rotate-app-token <id>
java -jar app-launcher.jar validate                   # 설정만 검사하고 끝냄
java -jar app-launcher.jar --version
```

`ctl` 은 같은 home 의 `launcher.properties`·`launcher.token` 을 읽어 API 를 부른다. Windows 용으로 이것을 감싸는 `launcher.cmd` 를, Linux/macOS 용으로 `launcher.sh`(POSIX sh) 를 둔다(PowerShell 스크립트는 만들지 않는다).

### 9.3 앱용 API — 앱 화면에서 업데이트 알림·적용

**목적**: 업데이트 정보의 출처를 런처 하나로 모은다. 앱은 GitHub 를 직접 조회하지 않고, 자기 설정 화면(RAG-Agent 의 `/admin` 「새 버전」 카드 등)에서 런처에 묻는다. 그래서 확인 주기·소스·검증 규칙이 런처 한 곳에만 있고, 폐쇄망의 `folder` 소스도 앱 화면에 그대로 보인다.

**인증 — 앱 범위 토큰**
- 앱마다 별도 토큰을 만들어 `<앱 home>/.launcher/app.token` 에 둔다(첫 등록 때 생성, 런처가 재시작돼도 유지 — 다시 붙은 앱이 계속 쓸 수 있게).
- 앱을 띄울 때 `LAUNCHER_API_URL`, `LAUNCHER_APP_TOKEN` 환경변수로 넘긴다(§5.2).

> 구현: 토큰 교체(`rotate-app-token`)는 즉시 파일과 런처의 비교 값을 바꾼다. 실행 중인 앱은 옛 토큰을 쥐고 있으므로 **다음 기동까지 401** 이다 — 교체 뒤 앱을 재시작할 것. 앱에는 `LAUNCHER_APP_VERSION`(실행 중인 버전)도 넘어간다.
- 이 토큰으로는 **자기 앱의 `/update` 경로만** 부를 수 있다. 다른 앱 경로나 수명주기 조작(start/stop)은 403. 관리자 토큰(`launcher.token`)과 섞이지 않는다.
- 토큰을 바꾸려면 `launcher ctl rotate-app-token <id>` → 다음 앱 기동부터 새 값.

**엔드포인트** (앱 토큰 또는 관리자 토큰)

| 메서드 · 경로 | 내용 | 조건 |
|---|---|---|
| `GET /apps/{id}/update` | 현재 버전, 최신 버전, 새 버전 여부, 릴리즈 노트(4,000자 상한), 마지막 확인 시각·오류, 진행 중 업데이트 단계, 마지막 결과(`ok`/`rolled-back`/…), 앱이 적용할 수 있는지(`canApply`) | 항상 |
| `POST /apps/{id}/update/check` | 즉시 확인 (10초 간격 제한, 넘으면 429) | `app-api.allow-check` |
| `POST /apps/{id}/update/apply?version=X` | 적용 요청. **202 를 먼저 돌려준 뒤** 진행한다(진행 중에 런처가 이 앱을 멈추므로) | `app-api.allow-apply` |

응답 예:

```json
{
  "appId": "rag-agent",
  "current": "0.5.6",
  "latest": "0.5.7",
  "available": true,
  "notes": "…",
  "checkedAt": "2026-12-09T00:00:03Z",
  "checkError": null,
  "job": null,
  "lastResult": { "status": "ok", "version": "0.5.6", "reason": "", "at": "2026-12-01T00:10:00Z" },
  "canCheck": true,
  "canApply": false
}
```

**앱 쪽에서 할 일** (앱 설정·화면에서 구현)
- 설정: 런처 주소·토큰(기본값은 위 환경변수), 사용 여부. 값이 없으면 업데이트 카드를 숨기거나 "런처 없음"으로 보인다.
- 화면: `GET /apps/{id}/update` 로 카드를 그리고, `canCheck`/`canApply` 에 따라 버튼을 켠다.
- 적용 뒤: 앱이 곧 멈췄다 새 버전으로 뜬다. 화면은 지금 RAG-Agent 처럼 "연결이 끊김 → 다시 응답하면 새로 고침"으로 알아챈다. 롤백됐으면 다시 뜬 옛 버전이 `lastResult=rolled-back` 을 보인다.
- 앱 토큰은 브라우저로 내보내지 않는다 — 앱 서버가 런처를 부르고, 화면은 앱 서버의 관리자 전용 엔드포인트를 부른다.

### 9.4 OS 서비스로 띄우기

- 런처 자신의 재시작은 OS 가 맡는다. 런처는 앱만 맡는다.
- Windows: WinSW 같은 서비스 래퍼로 `run` 을 등록하는 예제 설정을 제공한다.
- Linux: systemd 유닛 예제를 제공한다. `KillMode=process` 로 둬야 런처 서비스를 멈출 때 앱(자식)까지 함께 죽지 않는다 — §5.4 원칙과 맞춘다.
- Windows 서비스 래퍼가 자식 프로세스를 함께 죽이는지(Job Object)는 우선순위가 낮다 — 문제가 되면 그때 래퍼 설정이나 `on-shutdown` 으로 맞춘다. (§12 참고 항목)

---

## 10. 기존 앱의 전환

### 10.1 RAG-Agent

| 지금 (앱 안의 런처 연동) | 전환 후 |
|---|---|
| `launcher/*` (런처 jar, `classifier=launcher`) | 삭제. 로직은 app-launcher 로 이동 (`Layout`, 체크섬, trial/롤백, DB 복원) |
| `UpdateApplyService` (받기·검증·백업·pending·종료 코드 42) | 삭제. 받기·검증은 런처, 백업은 `pre-update` hook 엔드포인트로 |
| `UpdateCheckService` / `AppVersion` (GitHub 직접 조회) | 삭제. 조회·검증 규칙은 런처의 github 소스로 이동 |
| `/admin` 「새 버전」 카드 · 관리 메뉴 `NEW` 배지 · `UpdateController` | 유지하되 **데이터 출처를 런처 앱용 API(§9.3)로** 바꾼다. 새 `LauncherClient`(앱 서버 → `GET /apps/rag-agent/update`, `POST …/check`, `POST …/apply`) |
| `app.update.*` 설정 (`enabled`, `cron`, `repo`, `api-base`) | `app.launcher.*` 로 대체: `enabled`, `url`(기본 `LAUNCHER_API_URL`), `token`(기본 `LAUNCHER_APP_TOKEN`), `app-id`(기본 `LAUNCHER_APP_ID`). `/settings` 보안·운영 카드에 조회 전용으로 보인다(토큰은 마스킹) |
| `LauncherWatchdog` | 삭제 (§5.4 원칙과 반대) |
| `Min-Launcher-Protocol`, `RAG_SUPERVISED`, `RAG_LAUNCHER_*` | 삭제. 약속이 HTTP 엔드포인트로 바뀐다 |
| `/api/v1/health` | 그대로 liveness 로 쓴다 |
| 신규 | `POST /internal/update/prepare` (DB 백업 후 `dbBackup=<경로>` 반환), `POST /internal/shutdown` (정상 종료) — 둘 다 루프백 + 토큰으로 보호 |

- 배치(`versions/`, `current.txt`)가 같아서 기존 설치본은 앱 설정 파일만 만들면 등록된다. `jar.name=rag-agent-{version}.jar`.
- 롤백 시 DB 복원: `hook.rollback=builtin:restore-sqlite db=${home}/data/memory.db backup=${pre-update.dbBackup}`.
- 관리자 화면의 [업데이트] 버튼은 런처가 `canApply=true` 를 줄 때만 켠다(앱 설정 `app-api.allow-apply=true`). 끄면 카드는 알림만 보인다.
- 런처 없이 실행하면(`LAUNCHER_API_URL` 없음) 카드는 "런처로 실행되지 않음"을 보이고 바깥으로 요청하지 않는다 — 폐쇄망 전제와 같은 동작.

### 10.1.1 앱 쪽 구현 규칙 (RAG-Agent, md2docu 공통)

- 런처 호출은 **앱 서버에서만** 한다. 앱 토큰을 템플릿·JS·로그에 내보내지 않는다.
- 런처가 응답하지 않으면 카드에 "런처에 연결할 수 없음"을 보이고 앱 동작에는 영향을 주지 않는다(타임아웃 짧게, 3초).
- 화면은 지금처럼 주기적으로 앱 서버의 조각만 다시 읽는다. 런처 조회 결과는 앱 서버가 짧게(예: 30초) 캐시해 화면 폴링이 런처로 그대로 가지 않게 한다.
- 적용 버튼은 관리자 전용 + CSRF. 앱 서버는 화면이 보낸 `version` 을 그대로 런처에 넘긴다(런처가 최신 버전과 다르면 400).

### 10.2 md2docu

- liveness 엔드포인트 추가 (예: `GET /api/health` → 200).
- 정상 종료 엔드포인트(선택, Windows 운영이면 권장).
- 릴리즈에 jar + `.sha256` 을 올리는 스크립트 (RAG-Agent `release.sh` 의 해당 부분을 참고).
- DB 가 없으므로 hook 은 필요 없다.
- (선택) 설정 화면에 업데이트 카드: §10.1.1 규칙대로 런처 앱용 API 를 부른다.

### 10.3 새 앱을 등록하는 최소 조건

**실행·중지만** (§4.4)
1. `java -jar` 로 실행되는 jar 하나 (`jar.path`)
2. (권장) 200 을 돌려주는 liveness URL — 없으면 프로세스 생존으로만 판정

**업데이트까지**
1. 위 1번 + liveness URL (필수)
2. GitHub 릴리즈 또는 폴더에 `<이름>-<버전>.jar` + `.sha256`

**다른 앱이 먼저 떠야 하면**: `depends-on` (§5.6)

---

## 11. 확장 계획

| 단계 | 내용 |
|---|---|
| **1단계 (MVP)** | §4~§9 전부: 여러 앱 감독, 다시 붙기, liveness, **선후 관계(depends-on)**, **업데이트 없는 실행 전용 앱**, github/folder 업데이트, trial/롤백, hook, 관리 API/CLI, **앱용 API(앱 범위 토큰)**, OS 서비스 예제 · RAG-Agent 의 업데이트 카드를 런처 API 로 전환 |
| 2단계 | 설정 다시 읽기(앱 추가·제거·변경을 런처 재시작 없이) · 알림(webhook/메일: 크래시 한도, 업데이트 결과) · 업데이트 시간대 제한 · 외부 대기 조건(런처 밖 서비스의 URL/포트가 열릴 때까지 기다리기) · 간단한 웹 관리 화면(API 위에) |
| 3단계 | `run.type=command`(Java 가 아닌 앱: 실행 파일, Python, llama-server 등) · zip 배포물(jar 하나가 아닌 앱) · 런처 자신의 업데이트 |

확장 지점은 처음부터 인터페이스로 둔다: `RunStrategy`(java-jar → command), `UpdateSource`(github, folder → 사내 저장소), `Hook`(http, cmd, builtin), `Notifier`(2단계).

---

## 12. 미결 사항

결정이 필요한 것들. 결정하면 해당 절을 고치고 여기서 지운다.

현재 남은 미결 사항은 없다.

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

---

## 13. 테스트 전략

RAG-Agent 런처의 방식을 이어 간다.

- **단위**: 설정 파싱·검증, 기간/치환, 버전 비교, `Layout`(설치·포인터·정리), job 단계 복구 판정, hook 출력 파싱.
- **시나리오 (진짜 자식 프로세스)**: Java 가짜 앱 jar(`StubApp` 계승)를 실행 인자로 행동을 정해 띄운다 — N초 뒤 정상, 바로 종료, 끝내 정상 안 됨, 운영 중 health 실패, 종료 요청 무시 등.
  - 크래시 재시작과 한도 → `FAILED`
  - 운영 중 health 실패 → 재시작
  - 정상 종료 URL → 시간 초과 → 트리 강제 종료
  - 업데이트 성공 / 체크섬 불일치 / pre-update hook 실패(아무것도 안 바뀜) / trial 실패 → 롤백 + rollback hook
  - **런처를 각 job 단계에서 죽였다 다시 띄우기** → §7.4 표대로 복구
  - **런처 재시작 후 다시 붙기** (pid + 시작 시각 일치/불일치)
  - 두 앱 동시: 한 앱의 업데이트·크래시 루프가 다른 앱의 상태를 바꾸지 않는다
  - 선후 관계: A→B 기동 순서, B 만 시작하면 A 도 시작, A 중지 409 / cascade 역순 중지, `on-failure` 세 값(ignore·stop·restart), 선행 앱 timeout → `FAILED`, 관계없는 앱의 동시 시작, A 업데이트 중 B 영향(기본 없음), A 가 멈춘 상태에서 B 업데이트 409
  - 업데이트 없는 앱: `jar.path` 로 실행·중지·재시작, `health.url` 없이 `ready-delay` 판정, update API 409/`source:none`, 앱 토큰 미전달
- **설정 검증 단위**: 순환·없는 id·자기 참조가 관련 앱만 `CONFIG_ERROR` 로 만드는지, `jar.path` + `update.source≠none` 거절, 업데이트 사용인데 `health.url` 없음 거절
  - 앱 범위 토큰: 자기 `/update` 만 통과, 다른 앱 경로·수명주기 조작은 403, `allow-apply=false` 면 적용 403, 앱이 요청한 적용이 202 뒤 그 앱을 멈추고 교체
- **직접 구현 부품**: JSON 파서(정상·깨진 입력 표, 깊이·크기 상한), cron 식(경계 시각 표) — 라이브러리 대신 직접 만든 만큼 표 기반 테스트를 두껍게 둔다.
- 소스 테스트: github 는 로컬 HTTP 서버로 API·다운로드를 흉내 낸다. folder 는 임시 폴더.
- 시나리오 테스트는 느리므로 태그로 나눠 평소 빌드에서 빼고 릴리즈 빌드에서 돌린다(RAG-Agent 의 `long-running` 관례).

> 구현: 지금 시나리오 20개가 약 45초라 평소 `mvnw test` 에 포함한다(태그 `scenario` — 빼려면 `-Dtest.excludedGroups=scenario`). 몇 분 단위로 늘면 그때 기본 제외로 바꾼다. 아직 없는 시나리오: 런처를 job 단계마다 실제로 죽이기(지금은 job 파일을 미리 써 두고 복구만 본다), 정상 종료 URL 무시 → 트리 강제 종료, 선행 앱 timeout, 두 앱 동시 업데이트.

---

## 부록 A. RAG-Agent 런처에서 가져오는 것

| 출처 (RAG-Agent) | 가져오는 것 |
|---|---|
| `launcher/Layout.java` | `versions/` + `current.txt` 배치, 버전 문자열 검증, 원자적 포인터 교체, 멱등 설치, 정리 |
| `launcher/Launcher.java` | trial → 확정/롤백 절차, "이미 적용됨" 판정, 크래시 창 계산, 트리 강제 종료 순서, 잠금 파일, DB 복원(→ `builtin:restore-sqlite`) |
| `launcher/Jars.java` | SHA-256, jar 안 `build.version` 읽기 |
| `launcher/Props.java` | 이스케이프 없는 줄 단위 properties, 원자적 이동 |
| `service/UpdateCheckService.java` · `AppVersion.java` | GitHub 릴리즈 조회·첨부 파일 고르기·주소 제한·본문 상한, 버전 비교 규칙 |
| `test/.../launcher/StubApp`, `StubJars`, `LauncherScenariosTest` | 가짜 앱과 시나리오 테스트 틀 |

가져오지 않는 것: 종료 코드 42 약속, `pending.properties` 를 앱이 쓰는 방식, `Min-Launcher-Protocol`, `LauncherWatchdog`, `RAG_*` 환경변수.
