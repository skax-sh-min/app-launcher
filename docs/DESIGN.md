# app-launcher — 설계 문서

> 상태: 초안 (2026-12-09) · 대상 앱: RAG-Agent, md2docu, 이후 추가될 Java 앱
> 이 문서는 **무엇을 왜 그렇게 하는가**를 적는다. 구현이 이 문서와 달라지면 해당 절에 「구현:」 표시를 남긴다.
>
> **개정 (2026-12-09)**: 업데이트 절차를 다시 정의했다 — 데이터 백업·복원을 런처가 한다(`backup.paths`), 정지 전에 앱에 묻는다(`stop-check`), hook 은 `cmd:` 만 남긴다(§7, §8). 앱 쪽 연동은 이 저장소의 라이브러리로 제공한다(§9.5).
>
> **개정 (2026-12-16)**: 앱 자동 등록을 설계하고 구현했다 — 연동 라이브러리를 넣은 앱이 실행될 때 같은 PC(또는 같은 서브넷의 PC)의 런처를 찾아 스스로 등록하고, 런처는 설정 파일을 만들어 그 앱을 감시한다. 다른 PC 의 앱은 감시와 정상 종료 요청만 한다. 런처가 그 앱을 새로 띄우는 일은 관리자 승인 뒤에만 하고, 앱이 죽으면 감시를 멈추고 앱이 다시 알려 오기를 기다린다(§9.6).
>
> **개정 (2026-12-17)**: 웹 관리 화면을 설계하고 구현 순서 1~5 를 구현했다(콘솔은 설치 ZIP 에 들어 있고 릴리즈의 콘솔 jar 로 스스로 업데이트된다) — 앱 목록·상태·버전·업데이트를 보고 앱마다 설정을 보고 고친다. 런처에 넣지 않고 런처가 감독하는 별도 앱(`console` 모듈, Thymeleaf + Layout Dialect + HTMX)으로 두어 런처의 의존성 0 을 지키고, 로그인 없이 같은 서브넷에서만 열리며 실행 설정과 승인은 런처 PC 에서만 고친다. 런처에는 앱 설정 읽기·쓰기 API 와 앱 하나의 설정 다시 읽기를 더한다(§9.7).
>
> **개정 (2026-12-17)**: 앱 생명주기 알림을 설계하고 구현 순서 1(종료 예고 · 등록 재시도 제한)과 앱 화면의 런처 접속 버튼, 띄우기 전 점유 확인·사람이 쓴 설정 앱의 등록 붙기, 생존 알림을 구현했다 — 연동 라이브러리가 앱의 종료를 런처에 미리 알려(`POST /apps/{id}/lifecycle`) 런처가 "앱이 스스로 종료"를 크래시와 구분하고 원격 앱의 종료를 곧바로 알며, 런처 밖에서 먼저 뜬 사람이 쓴 설정 앱에 붙는다. 알림은 힌트이고 판정은 런처의 확인으로 한다. 자동 등록 재시도는 1·2·4·8분 간격 5회에서 그만두게 바꾼다(런처 없이 실행되는 앱을 위해)(§9.6, §9.8).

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
| 업데이트 때 지정한 데이터 폴더의 백업·롤백 시 복원, 정지 전 확인(§7.3, §7.4) | 런처 PC 의 서브넷 밖(다른 망·인터넷)에서의 관리 |
| 로컬 관리 API + CLI, 앱이 자기 업데이트 정보를 묻는 앱용 API | 웹 화면의 로그인·사용자 구분 |
| 웹 관리 화면 — 앱 목록·상태·버전·업데이트, 앱마다 설정 보기·고치기. 런처 PC 와 같은 서브넷에서만 (§9.7, 설계) | |
| 앱 사이 선후 관계 (시작·중지 순서, §5.6) | 여러 서버에 걸친 의존 관계 |
| 업데이트 없이 실행·중지만 하는 앱 (§4.4) | |
| 앱 자동 등록 — 연동 라이브러리를 넣은 앱이 실행될 때 같은 PC 의 런처에 등록, 승인 전에는 감시·종료만. 같은 서브넷의 다른 PC 앱은 감시·종료 요청만 (§9.6) | 다른 PC 앱의 실행·재시작·업데이트 적용 · 서브넷 밖의 등록 · 등록 해제 API |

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
                │                                ◄── 웹 관리 화면 console (§9.7)  │
                │   RegisterApi (토큰 없음) ◄── 앱의 연동 라이브러리 (§9.6)        │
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
| `console` (`app-launcher-console`) — 설계 | 웹 관리 화면 — 런처가 감독하는 별도 앱, 관리 API 의 클라이언트 (§9.7) | Spring Boot · Thymeleaf · Layout Dialect · Spring Security · WebJars(Bootstrap · Bootstrap Icons · htmx) · 연동 라이브러리 |

아래는 `launcher` 모듈 안의 패키지(`com.applauncher.*`)다. 위 그림의 이름과는 이렇게 이어진다: `AppRegistry` → `AppManager`, `UpdateManager` → `Supervisor` 의 업데이트 절차와 `update` 패키지, `HealthMonitor` → `HealthChecker`, `ControlApi` → `ApiServer`.

| 패키지 | 책임 |
|---|---|
| `config` | `launcher.properties`, `apps/*.properties` 읽기·검증(`AppConfigParser`, 선후 관계 그래프 `AppSet`). 잘못된 앱 설정은 그 앱만 등록하지 않고 사유를 남긴다(다른 앱은 뜬다) |
| `supervisor` | 앱마다 하나인 상태기계(`Supervisor`, §5)와 앱 전체·선후 관계 규칙(`AppManager`), 자동 등록의 판정(`Registrar`, §9.6). 실행·재시작·업데이트 요청을 **한 줄로 세워** 처리한다 — 같은 앱에 두 동작이 겹치지 않는다. 업데이트 절차(§7)와 상태 파일 기록도 여기서 한다 |
| `process` | 프로세스 시작(명령 조립, 환경변수, 출력 리다이렉트), 정상 종료 → 강제 종료, 프로세스 트리 정리, 기존 프로세스 다시 붙기(`ProcessControl`). liveness 확인(`HealthChecker`)과 정지 확인(`StopChecker`) |
| `update` | 업데이트 소스(github · folder), 받은 jar 검증(`Verifier`), 데이터 백업·복원·보존 정리(`DataBackup`), `cmd:` hook 실행(`HookRunner`) |
| `app` | 앱 home 의 배치 — `versions/`, `current.txt`, `.launcher/`, 오래된 버전 정리(`AppLayout`) |
| `api` | 로컬 관리 HTTP API (JDK `com.sun.net.httpserver`, `ApiServer`) — 토큰 없는 자동 등록 `POST /register` 포함(§9.6) |
| `cli` | `--ctl ...`(API 호출), `--install`·`--add-app`. 서비스 본체 `--run` 은 `LauncherService` |
| `util` | 직접 구현한 부품 — JSON, cron, 기간, 버전, 줄 단위 설정 파일, 로그, 토큰, HTTP 전체 제한(`HttpCalls`), 파일 권한, 이 PC · 서브넷 판정(`Networks`) |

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
| 웹 관리 화면 | 런처 밖의 별도 앱(`console` 모듈) — Spring Boot + Thymeleaf + Layout Dialect + HTMX | 서버 렌더링 화면에는 템플릿·세션·CSRF·폼 바인딩이 필요하다. 런처에 넣으면 의존성 0 이 깨지므로 런처가 감독·업데이트하는 앱으로 뗀다(§9.7) |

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
    md2docu.properties       # 자동 등록(§9.6)이 만든 파일도 같은 자리 — origin=registered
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
tick=1000ms                  # 감독 루프 주기(10ms 이상). 보통 바꾸지 않는다 — 시험이 줄여 쓴다

# ── 앱 자동 등록 (§9.6) ──
register.enabled=true        # 앱의 자동 등록 요청(POST /register)을 받는다. false 면 403
register.remote=false        # true 면 런처 PC 와 같은 서브넷의 다른 PC 에서 온 등록도 받는다(원격 앱 — 감시·종료 요청만). api.bind 도 LAN 주소여야 닿는다
monitor.interval=10m         # 자동 등록 앱(origin=registered)의 상태 확인 주기. 앱 설정에 health.interval 을 적으면 그 값
monitor.failure-threshold=3  # 자동 등록 앱의 연속 무응답 한도 → on-down. 앱 설정에 health.failure-threshold 를 적으면 그 값
monitor.update-check=interval:1h   # 자동 등록 앱의 업데이트 확인(update.source 가 있을 때). 앱 설정에 update.check 를 적으면 그 값
```

### 4.2 앱 설정 `apps/<id>.properties`

```properties
# ── 식별 ──
id=rag-agent                         # 파일 이름과 같아야 한다. [a-z0-9][a-z0-9-]{0,39} (하이픈으로 시작할 수 없다)
enabled=true                         # false 면 등록만 하고 띄우지 않는다
home=C:/apps/rag-agent
origin=config                        # config(기본 — 사람이 쓴 설정) | registered(자동 등록이 만든 설정, §9.6)
approved=true                        # false 면 런처가 이 앱의 프로세스를 새로 띄우지 않는다 — 감시·종료는 한다(§9.6). 자동 등록은 false 로 만든다

# ── 실행 ──
run.type=java-jar                    # 1단계는 java-jar 하나. 확장: command (§11). remote 는 다른 PC 의 자동 등록 앱 — 띄우지 않고 감시·종료 요청만(§9.6)
remote.host=                         # run.type=remote 일 때: 그 앱의 PC 주소(런처 PC 와 같은 서브넷). remote.home 은 그 PC 의 작업 폴더(정보용)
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
on-down=restart                      # 앱이 죽었을 때(예상하지 않은 종료, 연속 실패): restart(기본 — 위 규칙, §5.1) | pause(OFFLINE — 감시를 멈추고 앱이 다시 알려 오기를 기다린다, §9.6). pause 면 health.on-failure 는 쓰지 않는다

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
- 설정을 바꾸면 1단계에서는 **런처를 재시작**해야 반영된다. 앱은 멈추지 않으므로(§5.4) 부담이 작다. 실행 중 다시 읽기는 2단계. 예외는 셋이다 — 자동 등록이 만든 새 앱과 승인(`approved`)은 런처가 파일을 쓰면서 바로 반영한다(§9.6). 설정 API(`PUT /apps/{id}/config` — 웹 관리 화면이 쓴다)로 바꾼 것도 런처가 파일을 쓰면서 바로 반영한다(§9.7). 파일을 직접 고친 것은 여전히 런처 재시작이다.
- 같은 `home` 을 두 앱이 쓰면 둘 다 거절한다.
- 설정 파일은 임의 명령(`cmd:` hook, `java.opts`)을 실행할 수 있으므로 **런처 서비스 계정만 쓸 수 있는 권한**으로 둔다. 운영 문서에 적는다. 구현: 런처 home · `launcher.properties` · `apps/` 를 다른 사용자가 바꿀 수 있으면 기동 로그와 `--validate` 가 경고한다.
- `jar.path` 와 `update.source≠none` 을 함께 쓰면, 또는 업데이트를 쓰는데 `health.url` 이 없으면 그 앱은 `CONFIG_ERROR`.
- `stop-check.url`·`shutdown.url` 이 이 PC(루프백: `127.0.0.1`·`[::1]`·`localhost`)가 아니면 `CONFIG_ERROR` — 앱 토큰을 평문 HTTP 로 싣기 때문이다. 이름은 DNS 로 풀지 않으므로 루프백으로 풀리는 다른 이름도 거절한다. `health.url` 은 토큰을 싣지 않아 다른 기계도 된다. 예외는 원격 앱(`run.type=remote`, §9.6)의 `shutdown.url` — 호스트가 `remote.host`(런처 PC 와 같은 서브넷)여야 한다.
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
 OFFLINE  ── on-down=pause 인 앱이 죽었다 — 감시 중지 (§9.6). 앱의 다시 알림 또는 start 로 STARTING, stop 으로 STOPPED
```

| 상태 | 뜻 |
|---|---|
| `STOPPED` | 의도적으로 멈춰 있다 (사용자 중지, `enabled=false`, 종료 코드 0, 앱의 종료 예고 뒤 종료 — §9.8 설계) |
| `WAITING` | 시작 요청을 받았고 선행 앱(§5.6)이 정상이 되기를 기다린다. 프로세스는 아직 없다 |
| `STARTING` | 프로세스는 떴고 첫 200 을 기다린다 (`health.url` 이 없으면 `health.ready-delay`) |
| `RUNNING` | 마지막 확인이 정상 |
| `UNHEALTHY` | 운영 중 연속 실패. `on-failure=report` 면 여기 머문다 |
| `RESTARTING` | 다시 띄우기 전 대기 |
| `FAILED` | 재시작 한도를 넘었거나 실행할 수 없다. 사람이 `start` 해야 한다 |
| `UPDATING` | 업데이트 중. 이 동안 health 판정은 업데이트 절차가 직접 한다 |
| `OFFLINE` | `on-down=pause` 인 앱(자동 등록 앱의 기본)이 죽었거나 연속 무응답이라 **감시를 멈췄다**. 다시 띄우지 않는다. 앱이 다시 실행되며 등록 요청을 보내거나, 살아 있던 앱이 생존 알림을 보내 상태 확인이 통과하거나(§9.8.3), 관리자가 `start` 하면 풀린다(§9.6) |
| `CONFIG_ERROR` | 설정이 잘못돼 등록되지 않았다 |

- 크래시 횟수에는 **비정상 종료 + 운영 중 health 실패로 인한 재시작**이 모두 들어간다.
- `STARTING` 에서 `startup-timeout` 을 넘기면 강제로 멈추고 크래시 한 번으로 센다. `on-down=pause` 인 앱은 예외다 — 죽이지 않고 `OFFLINE` 으로 둔다(런처 밖에서 띄운 프로세스일 수 있다, §9.6).
- `approved=false` 인 앱(§9.6)은 위 그림에서 **프로세스를 새로 띄우는 화살표**(시작, `RESTARTING` 뒤의 재시작, 업데이트)를 타지 않는다 — 요청이면 `409 not-approved`, 런처가 스스로 하려던 재시작이면 띄우지 않고 `OFFLINE` 으로 둔다. 이미 떠 있는 프로세스의 감시와 `stop` 은 된다.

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
- 자동 등록(§9.6)은 **런처가 띄우지 않은 프로세스**에도 같은 방식으로 붙는다 — 등록 요청이 준 pid 의 시작 시각을 런처가 읽어 `state.properties` 에 적는다. 그 뒤로는 런처가 재시작될 때도 위 1·2 그대로다(자동 등록 앱은 `start.on-launcher-start=false` 라서 2 에서는 띄우지 않고 `OFFLINE`).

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
- 자동 등록 앱(`origin=registered`)은 주기·연속 실패 한도를 런처 전체 설정 `monitor.interval`(기본 10분)·`monitor.failure-threshold`(3)에서 가져온다 — 앱 설정에 `health.*` 를 적으면 그 값. 한도를 넘으면 `on-down` 을 따르고, `pause` 면 `OFFLINE` 이 되어 다시 알려 올 때까지 묻지 않는다(§9.6).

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
- 일반 `stop`/`restart`도 `stop-check.url` 이 설정되어 있으면 같은 대기 규칙을 쓴다. 타임아웃이나 취소 때 앱은 실행 상태로 남는다.
- 기다리지 않고 진행: 관리자 API 의 `apply?version=X&force=true`, `stop?force=true`, `restart?force=true` 만 stop-check 를 건너뛴다. 앱 토큰으로는 `force` 를 쓸 수 없다(앱 화면의 버튼이 자기 작업을 끊지 못하게).
- `ready:true` 를 받은 뒤 실제 정지까지는 pre-update hook 과 공간 확인 시간뿐이다. 그 사이에 앱이 새 작업을 시작할 수 있는 틈은 남는다 — 앱은 종료 요청(§5.3)을 받으면 진행 중인 작업을 정리하고 끝나야 한다.
- `POST /apps/{id}/lifecycle/cancel` 은 `stop`/`restart` 의 대기만 취소한다. 앱 토큰은 `app-api.allow-restart=true` 인 자기 앱에서,
  자신이 요청한 `restart`만 취소할 수 있다. 관리자 작업은 관리자 토큰으로만 취소한다.
- `stop-all` 은 제한 시간 안에서 일반 대기 규칙을 쓰며, 런처 종료는 종료 보장을 위해 stop-check 를 건너뛴다.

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
- `approved=false` 인 앱(§9.6)은 적용하지 않는다 — 수동 적용은 `409 not-approved`, 자동 적용은 `AVAILABLE` 로 두었다가 승인 뒤 다음 확인에서 적용한다. 확인은 승인 전에도 한다(새 버전이 있다는 것만 보인다).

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

- `api.bind`(기본 `127.0.0.1`), `api.port`. 모든 요청에 `Authorization: Bearer <launcher.token>` 이 필요하다(앱 토큰은 §9.3, 예외는 토큰이 없는 앱의 자동 등록 `POST /register` 하나 — §9.6). 토큰은 첫 기동 때 32바이트 난수로 만들고 소유자만 읽고 쓰게 한다(POSIX `rw-------`, Windows 는 소유자 · SYSTEM · Administrators 만 남긴 ACL — 앱 토큰도 같다). 비교는 상수 시간.
- `0.0.0.0` 등 루프백이 아닌 주소에 바인딩하면 기동 때 경고한다(1단계에서는 TLS 없음).
- 응답은 JSON. 시각은 ISO-8601 UTC.

| 메서드 · 경로 | 내용 |
|---|---|
| `GET /apps` | 앱 목록과 요약 상태 (상태, 버전, pid, 마지막 health, 업데이트 가능 여부, `origin`·`approved`) |
| `GET /apps/{id}` | 상세: 요약 상태에 더해 앱 home, 크래시 창 안의 횟수(`crashesInWindow`), 다음 재시작 시각, 출력 파일(`logFile`), 업데이트 상태(§9.3 본문 — 마지막 결과 포함), `requiredBy` |
| `POST /apps/{id}/start` · `/stop` · `/restart` | 수명주기 조작. `FAILED` 는 `start` 로 풀린다. `start` 는 멈춘 선행 앱을 함께 시작한다. `stop` 은 기대는 앱이 돌고 있으면 409, `?cascade=true` 면 그 앱들을 먼저 멈춘다(§5.6). `stop`/`restart` 는 설정된 stop-check 를 먼저 기다리며 관리자 토큰의 `?force=true` 로만 건너뛴다 |
| `POST /apps/{id}/lifecycle/cancel` | stop-check 대기 중인 일반 `stop`/`restart` 취소. 앱은 계속 실행한다. 대기 단계가 아니면 409 |
| `POST /apps/start-all` · `/apps/stop-all` | 선후 관계 순서(중지는 역순)로 전체 시작·중지 |
| `POST /apps/{id}/update/check` | 즉시 확인 |
| `POST /apps/{id}/update/apply?version=X[&force=true]` | 적용 (진행 중이면 409, 버전 불일치면 400). 마지막으로 확인한 최신 버전과 다르면 소스를 다시 확인하되, 마지막 확인이 10초 안이면 그 결과로 답한다(틀린 버전을 거듭 보내 GitHub 호출 한도를 쓰지 못하게). `force=true` 는 stop-check 대기를 건너뛴다 — 관리자 토큰만(§7.3) |
| `POST /apps/{id}/update/cancel` | stop-check 대기 중인 업데이트 취소(`rejected: cancelled`). 대기 단계가 아니면 409 — 정지 뒤에는 취소할 수 없다 |
| `GET /apps/{id}/logs?tail=200` | 최근 stdout 파일의 끝부분 |
| `GET /launcher` | 런처 버전, 기동 시각, 설정 오류 목록 |
| `GET /apps/{id}/update` | 업데이트 상태(§9.3 과 같은 본문) |
| `POST /apps/{id}/rotate-app-token` | 앱 토큰 새로 만들기 |
| `GET /apps/{id}/approve` | 승인할 내용 — jar 경로·크기·SHA-256·소유자, java·옵션·인자, 경고(§9.6). 관리자 토큰만 |
| `POST /apps/{id}/approve` | 자동 등록 앱 승인 — 앱 설정의 `approved=false` 를 `true` 로 바꿔 쓰고 바로 반영(§9.6). 관리자 토큰만 |
| `POST /register` | 앱 자동 등록·다시 알림. **토큰 없음** — 이 PC 또는 같은 서브넷에서 온 JSON 요청만, `register.enabled=true` 일 때(§9.6) |
| `GET /apps/{id}/config` | 앱 설정 — 파일 원문, `etag`, 키마다 파일의 값·적용 값·출처, `restartNeeded`. 설정 오류 앱도. 관리자 토큰만(§9.7) |
| `PUT /apps/{id}/config[?dryRun=true]` | 키 단위로 고치고 바로 반영 — `If-Match` 필수, 기동 때와 같은 검증, 줄 단위로 써서 주석·순서를 지킨다. 관리자 토큰만(§9.7) |
| `POST /apps/{id}/lifecycle` | 앱의 종료 예고 · 생존 알림. 그 앱의 앱 토큰만(원격 앱의 조회 전용 토큰 포함, 관리자 토큰은 403) (§9.8) |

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
java -jar app-launcher.jar --ctl approve <id> [--yes]   # 자동 등록 앱 승인(§9.6). 승인할 내용을 보이고 확인을 받는다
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
- 앱을 띄울 때 `LAUNCHER_API_URL`, `LAUNCHER_APP_TOKEN` 환경변수로 넘긴다(§5.2). 런처 밖에서 실행돼 스스로 등록한 앱은 등록 응답으로 받는다(§9.6).

> 구현: 토큰 교체(`rotate-app-token`)는 즉시 파일과 런처의 비교 값을 바꾼다. 실행 중인 앱은 옛 토큰을 쥐고 있으므로 **다음 기동까지 401** 이다 — 교체 뒤 앱을 재시작할 것. 그 재시작(정상 종료)과 정지 확인은 앱이 쥔 옛 토큰으로 보내고, 다시 띄우는 앱에 새 토큰을 넘긴다. 다른 런처가 잡은 앱의 토큰은 바꾸지 않는다(409). 앱에는 `LAUNCHER_APP_VERSION`(실행 중인 버전)도 넘어간다.
- 이 토큰으로는 **자기 앱의 `/update` 경로와 `POST /apps/{id}/restart`** 만 부를 수 있다(다른 PC 의 원격 앱 토큰은 `GET /apps/{id}/update` 만, §9.6). 자기 앱의 다른 경로(start/stop 등)는 403, 다른 앱의 경로는 그 앱의 토큰이 아니므로 401 이다. 관리자 토큰(`launcher.token`)과 섞이지 않는다.
- 토큰을 바꾸려면 `launcher --ctl rotate-app-token <id>` → 다음 앱 기동부터 새 값.

**엔드포인트** (앱 토큰 또는 관리자 토큰)

| 메서드 · 경로 | 내용 | 조건 |
|---|---|---|
| `GET /apps/{id}/update` | 현재 버전, 최신 버전, 새 버전 여부, 릴리즈 노트(4,000자 상한), 마지막 확인 시각·오류, 진행 중 업데이트 단계, 마지막 결과(`ok`/`rolled-back`/…), 앱이 적용할 수 있는지(`canApply`) | 항상 |
| `POST /apps/{id}/update/check` | 즉시 확인 (10초 간격 제한, 넘으면 429) | `app-api.allow-check` |
| `POST /apps/{id}/update/apply?version=X` | 적용 요청. **202 를 먼저 돌려준 뒤** 진행한다(진행 중에 런처가 이 앱을 멈추므로). 앱 토큰으로는 `force` 를 쓸 수 없다(400) | `app-api.allow-apply` |
| `POST /apps/{id}/update/cancel` | stop-check 대기 중인 업데이트 취소 | `app-api.allow-apply` |
| `POST /apps/{id}/restart` | 자기 앱 재시작 요청 — 설정(LLM 등) 변경 적용. **202 를 먼저 돌려주고 5초 뒤** stop-check 를 확인해 그 앱만 정상 종료 후 다시 띄운다(런처는 재시작하지 않는다). 대기 중 취소·시간 초과 시 앱은 계속 실행한다. 그 5초 사이에 관리자가 멈췄거나 업데이트가 시작됐으면 하지 않는다. 앱 토큰은 30초 간격 제한(넘으면 429). 관리자 토큰은 즉시·제한 없음 | `app-api.allow-restart` |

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
| `LauncherRegistration` · `RegistrationSettings` · `Hosts` | 자동 등록(§9.6) — 런처 밖에서 실행된 앱이 같은 PC(또는 같은 서브넷의 PC)의 런처에 등록 요청을 보내고, 런처를 못 찾으면 간격을 두고 다시 한다. 받은 앱 토큰과 런처 주소를 위 `LauncherSettings` 대신 쓰게 넘긴다(메모리에만). Spring 이 없는 앱은 이것을 직접 부른다 |
| `LauncherConnection` | 자동 등록의 진행·결과와 [런처 접속] — 앱 화면의 버튼이 등록을 지금 다시 하게 한다(§9.8.7) |
| `LauncherLifecycle` | 종료 예고 — 앱이 스스로 끝날 때 런처에 미리 알린다(§9.8.1) |

> 구현(§9.6): 런처 주소의 "루프백만" 규칙은 **루프백, 이 PC 의 IP, 또는 이 PC 와 같은 서브넷의 IP 리터럴**로 넓힌다 — 런처를 LAN 주소(`api.bind`)에 묶은 PC 와, 같은 서브넷의 다른 PC 에 있는 런처를 위해. 다른 PC 의 런처로는 토큰이 내부망을 평문으로 지나므로 그 토큰은 조회 전용이다. `LauncherRequestGuard` 도 루프백 말고 등록한 런처의 주소에서 온 요청을 받는다(원격 앱일 때).

**자동 설정** (`com.applauncher.spring` — Spring Boot 3·4, Spring MVC. 이하 "스타터")

- 자동 설정이 등록하는 것:
  - `LauncherClient` 빈 (`@ConditionalOnMissingBean`)
  - `GET {base-path}/stop-check` · `POST {base-path}/shutdown` (기본 `base-path=/internal/launcher`). 보호는 `LauncherRequestGuard`. 정지 확인은 앱의 모든 `StopGuard` 빈을 묻는다. 종료는 202 를 먼저 돌려주고 잠시 뒤 `SpringApplication.exit` → `System.exit`. 다시 와도 202 를 돌려주고 종료는 한 번만 시작한다.
  - Spring Security 가 있으면 그 **두 경로만** 맡는 `SecurityFilterChain`(CSRF·세션 없음, 확인은 위 보호가 한다). `{base-path}` 아래에 앱이 둔 다른 경로는 이 체인에 들지 않고 앱의 보안 규칙을 따른다. 앱의 체인보다 먼저 잡도록 순서가 높다(`app-launcher.security-order`, 기본 `Ordered.HIGHEST_PRECEDENCE + 100`). 앱이 같은 이름의 빈을 만들면 물러난다.
  - 이벤트 `LauncherShutdownRequestedEvent`(종료 요청을 받았다) — 앱이 감사 기록 등에 쓴다.
  - 자동 등록(§9.6, `LauncherAutoRegistration`) — 앱이 준비되면(`ApplicationReadyEvent`) 런처 밖에서 실행된 경우에만 등록 요청을 보낸다. 런처가 쓸 상태 확인 `GET {base-path}/health`(토큰 없음, 루프백만, 200) 도 등록하고 보안 체인에 넣는다. 설정은 `app-launcher.register.*`(§9.6 표).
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

### 9.6 앱 자동 등록

> 상태: 구현 (2026-12-16). 설계와 달라진 것·더한 것은 이 절 끝의 「구현:」에 있다. 운영 절차와 제약은 `docs/INSTALLATION.md` 7절.

**목적**: 지금은 앱 하나를 런처에 올리려면 사람이 `apps/<id>.properties` 를 쓴다(§4.2, `--add-app`). 연동 라이브러리(§9.5)를 넣은 앱은 **실행되는 순간 같은 PC 의 런처를 찾아 스스로 등록**하게 해서, 설정 파일을 쓰지 않아도 런처 목록에 나타나고 런처로 시작·종료·재시작할 수 있게 한다. 업데이트 설정은 만들지 않는다 — 사용자가 나중에 앱 설정에 더한다. 공개 GitHub 저장소를 환경변수로 알려 준 앱만 첫 등록 때 업데이트 설정까지 만든다.

런처 PC 와 **같은 서브넷의 다른 PC** 에서 온 등록도 받는다. 런처는 다른 PC 의 프로세스를 띄우거나 붙을 수 없으므로, 그런 앱은 **감시와 정상 종료 요청만** 하는 원격 앱(`run.type=remote`)으로 등록한다(아래 "다른 PC 의 앱").

```
 앱 (런처 밖에서 java -jar 로 실행)                  app-launcher (같은 PC 또는 같은 서브넷, APP_LAUNCHER_HOST:PORT)
   │
   │ ① 준비 완료. LAUNCHER_APP_TOKEN 이 있으면 런처가 띄운 앱이므로 여기서 끝
   │
   │ ② POST /register ───────────────────────────►  연결 안 됨 → 런처 없음. 1·2·4·8분 뒤 ② 다시, 5회째 실패면 그만둔다
   │                                                처음 보는 id → 설정 파일 생성, 이 프로세스에 붙기 (201)
   │                                                아는 자동 등록 앱 · 프로세스 없음 → 다시 붙기 (200)
   │ ③ ◄─────────────────────── 앱 토큰 · 런처 주소
   │    정지 확인·종료 요청 확인과 앱용 API 에 쓴다
   │                                                ④ 감시: 상태 10분 · 업데이트 확인 1시간 (monitor.*)
   │                                                   죽음(종료 · 연속 3회 무응답) → OFFLINE, 감시 중지
   ▼                                                   → 앱이 다시 실행되어 ② 를 보낼 때까지 기다린다
```

**앱 쪽 — 감지와 등록 요청** (연동 라이브러리)

- 감지를 따로 하지 않는다 — **등록 요청 자체가 감지다.** 연결이 안 되면(거절·3초 초과) 이 PC 에 런처가 없는 것이다.
- 언제: 앱이 요청을 받을 준비가 된 뒤 한 번(Spring: `ApplicationReadyEvent`). 그전에 등록하면 런처의 첫 상태 확인이 실패한다.
- 하지 않는 경우 (로그 한 줄만 남긴다):
  - 런처가 띄운 앱 — `LAUNCHER_APP_TOKEN` 이 있다. 이미 등록돼 있다.
  - 자동 등록을 껐다(아래 `enabled`).
  - (런처가 같은 PC 일 때) `java -jar <jar 하나>` 로 실행되지 않았다(IDE, `-cp`, 풀린 클래스) — 런처는 `java -jar` 로만 띄울 수 있다(§5.2). 다른 PC 의 런처에는 상관없다 — 띄울 일이 없다.
  - (런처가 같은 PC 일 때) 앱이 루프백이 아닌 특정 주소에만 열려 있다(Spring `server.address`) — 런처의 정지 확인·종료 요청은 루프백으로만 간다(§4.3).
- 런처가 같은 PC 인지 다른 PC 인지는 `host` 로 안다: 루프백·이 PC 의 IP 면 같은 PC, 이 PC 와 같은 서브넷의 다른 주소면 다른 PC.
- 런처를 못 찾으면 간격을 두 배씩 늘리며 다시 하고, **정해진 횟수에서 그만둔다** — PC 가 켜질 때 앱이 런처보다 먼저 뜰 수 있지만, 런처 없이 실행되는 앱(개발 PC, 단독 운영)도 있기 때문이다. 실패 로그는 처음 한 번과 그만둘 때 한 번만 남긴다. 런처가 답하면(받아들임·거절 모두) 멈춘다.

  > 구현 (2026-12-17) — 그전에는 `retry-interval`(1분)마다 끝없이 다시 했다.

  | 시도 | 1 | 2 | 3 | 4 | 5 |
  |---|---|---|---|---|---|
  | 언제 | 준비 직후 | 1분 뒤 | 그 2분 뒤 | 그 4분 뒤 | 그 8분 뒤 (처음부터 약 15분) |

  - 첫 간격은 `retry-interval`(기본 1분)이고 매번 두 배, 횟수는 `retry-attempts`(기본 5 — 처음 요청 포함. `1` 이면 다시 하지 않는다).
  - 다시 하는 경우: 연결 실패(거절·3초 초과)와 `429`·`5xx`(런처가 잠시 받을 수 없다). 모두 같은 횟수로 센다.
  - 5회째도 실패하면 등록 스레드를 끝내고 로그를 남긴다("런처를 찾지 못해 자동 등록을 그만둔다 — 런처 없이 계속 실행"). 앱은 런처로 실행되지 않은 앱(`UNMANAGED`) 그대로 아무 영향 없이 돈다.
  - 그 뒤에 런처가 떠도 이 앱은 등록되지 않는다 — 앱을 다시 시작하면 다시 5회 시도한다. 15분은 PC 부팅 때 런처 서비스가 늦게 뜨는 경우(보통 수 분 안)를 덮는 값이다. 더 길게 기다려야 하는 PC 는 `retry-interval`·`retry-attempts` 를 늘린다.

설정 — 앱 설정 값이 비면 환경변수, 그것도 없으면 기본값(§9.5 와 같은 순서):

| 앱 설정 (`app-launcher.register.*`) | 환경변수 | 기본 | 뜻 |
|---|---|---|---|
| `enabled` | `APP_LAUNCHER_REGISTER` | `true` | 자동 등록을 할지 |
| `host` | `APP_LAUNCHER_HOST` | `127.0.0.1` | 런처 주소. IP 리터럴만(이름은 풀지 않는다) — 루프백, 이 PC 의 IP, 또는 이 PC 의 네트워크 인터페이스와 같은 서브넷의 주소. 그 밖이면 등록하지 않는다 |
| `port` | `APP_LAUNCHER_PORT` | `7070` | 런처 API 포트(`api.port`) |
| (`app-launcher.app-id`, §9.5 의 그 키) | `APP_LAUNCHER_APP_ID` | `spring.application.name` 을 id 규칙에 맞춘 값 | 앱 id. 런처가 띄운 앱의 `LAUNCHER_APP_ID` 자리를 자동 등록에서는 이 환경변수가 맡는다. `spring.application.name` 은 소문자로 바꾸고 `[a-z0-9-]` 밖의 글자를 `-` 로, 40자까지 자른다. id 규칙(§4.2)에 맞출 수 없으면 등록하지 않는다 |
| `health-url` | `APP_LAUNCHER_HEALTH_URL` | `http://127.0.0.1:{포트}{base-path}/health` | 런처가 쓸 상태 확인 URL. 앱에 이미 있는 것(액추에이터 등)을 쓰려면 적는다 |
| `env` | `APP_LAUNCHER_REGISTER_ENV` | (없음) | 앱 설정 `env.*` 로 옮길 환경변수 이름들(쉼표) |
| `github-repo` | `APP_LAUNCHER_GITHUB_REPO` | (없음) | 공개 GitHub 저장소 `owner/name`. 있으면 업데이트 설정까지 만든다 |
| `github-asset` | `APP_LAUNCHER_GITHUB_ASSET` | 실행 중인 jar 이름의 버전 부분을 `{version}` 으로 바꾼 것 | 릴리즈 첨부 파일 이름 패턴(§7.8) |
| `update-apply` | `APP_LAUNCHER_UPDATE_APPLY` | `manual` | `manual` \| `auto` (§7.10) |
| `retry-interval` | — | `1m` | 런처를 못 찾았을 때 다시 묻는 첫 간격. 다시 할 때마다 두 배 |
| `retry-attempts` | — | `5` | 등록 요청을 보내는 최대 횟수(처음 요청 포함). 다 실패하면 그만둔다 |

**등록 요청**

```json
POST /register
Content-Type: application/json

{
  "id": "md2docu",
  "pid": 12345,
  "version": "1.2.3",
  "home": "C:/apps/md2docu",
  "jar": "C:/apps/md2docu/md2docu-1.2.3.jar",
  "javaBin": "C:/Program Files/Java/jdk-21/bin/java.exe",
  "javaOpts": ["-Xmx1g", "-Dspring.profiles.active=prod"],
  "args": ["--server.port=8090"],
  "env": { "DATA_DIR": "C:/apps/md2docu/data" },
  "healthUrl": "http://127.0.0.1:8090/internal/launcher/health",
  "stopCheckUrl": "http://127.0.0.1:8090/internal/launcher/stop-check",
  "shutdownUrl": "http://127.0.0.1:8090/internal/launcher/shutdown",
  "github": { "repo": "owner/md2docu", "asset": "md2docu-{version}.jar", "apply": "manual" },
  "library": "0.2.0"
}
```

- `home` 은 앱의 작업 폴더(`user.dir`)다. 런처는 앱을 `home` 에서 띄우므로(§5.2) 앱이 상대 경로로 읽는 것(`./data`, `.env`)이 다시 띄워도 그대로 맞는다.
- `jar` 는 `java.class.path` 의 jar 하나를 작업 폴더 기준 절대 경로로, `javaBin` 은 `java.home` 의 `bin/java`.
- `javaOpts` 는 JVM 인자 그대로에서 디버거(`-agentlib:jdwp`, `-Xdebug`, `-Xrunjdwp`)만 뺀다. `args` 는 앱 인자(Spring: `ApplicationArguments.getSourceArgs()`). 큰따옴표가 든 항목은 `java.opts`·`args` 의 나누기 규칙으로 옮길 수 없으므로 등록을 거절한다(400, 사유에 그 항목).
- **환경변수는 `env` 에 적은 이름만 옮긴다.** 전부 옮기지 않는 이유: `PATH`·사용자 폴더 같은 그 셸만의 값과 비밀이 설정 파일에 남는다. 옮기지 않은 환경변수에 기대는 앱(예: 포트를 `SERVER_PORT` 로 받는 앱)은 런처가 다시 띄우면 다르게 뜬다 — `env` 에 이름을 적거나, 등록 뒤 앱 설정에 `env.*` 를 더한다.
- URL 의 포트는 실제로 열린 포트(Spring Environment 의 `local.server.port`)다 — Boot 3·4 에서 이름이 같다(`WebServerInitializedEvent` 는 Boot 4 에서 패키지가 바뀌어 쓰지 않는다). 포트를 `0`(임의)으로 쓰는 앱은 다시 뜰 때 주소가 바뀌므로 자동 등록에 맞지 않는다 — 런처의 상태 확인이 실패해 `OFFLINE` 이 된다.
- `github` 은 `github-repo` 가 있을 때만 싣는다.
- `version` 은 jar 안 `build-info.properties` → 매니페스트 `Implementation-Version`(§4.4 와 같은 순서), 모르면 비운다. 같은 PC 면 런처가 jar 를 직접 읽은 값이 이기고, 다른 PC 면 이 값을 그대로 쓴다.
- 다른 PC 의 런처로 보낼 때는 `pid`·`jar`·`javaBin`·`javaOpts`·`args`·`env`·`stopCheckUrl` 을 싣지 않는다 — 런처가 그 PC 에서 할 수 없는 일에 쓰는 값이다. URL 의 호스트(`127.0.0.1`)는 런처가 요청의 원격 주소로 바꿔 적는다.

**런처 쪽 — 받는 조건** — 하나라도 어긋나면 거절하고 아무것도 만들지 않는다

- `launcher.properties` 의 `register.enabled=true`(기본). 아니면 `403 register-disabled`.
- **이 PC 또는 같은 서브넷에서 온 요청** — 원격 주소가 루프백, 이 PC 의 IP(→ 같은 PC 의 앱), 또는 런처 PC 의 켜진 네트워크 인터페이스 하나와 같은 서브넷(인터페이스 주소와 접두사 길이로 판정, 루프백 인터페이스 제외)(→ 다른 PC 의 앱). 그 밖은 403. 다른 PC 의 등록은 `register.remote=true` 일 때만 받는다(기본 꺼짐 — 아니면 `403 remote-disabled`). 런처가 `api.bind=127.0.0.1`(기본)이면 다른 PC 의 요청은 애초에 닿지 않는다 — 받으려면 LAN 주소나 `0.0.0.0` 에 묶는다(관리 API 도 함께 열리므로 §9.1 의 경고 그대로).
- **브라우저에서 온 요청이 아니다** — `Origin` 헤더가 있으면 403, `Content-Type` 이 `application/json` 이 아니면 415. 웹 페이지의 스크립트가 `127.0.0.1:7070` 으로 등록을 보내는 것을 막는다(JSON 본문은 브라우저가 CORS 사전 요청을 먼저 보내는데, 런처는 그것에 답하지 않는다).
- 본문 64KB 이하. 값: id 규칙(§4.2), (같은 PC 일 때) `home`·`jar`·`javaBin` 이 있는 절대 경로, `jar` 가 열리고 `Main-Class` 가 있다, `pid` 의 프로세스가 살아 있다(알 수 있으면 그 실행 파일이 `java` 인지도 본다), URL 규칙(§4.3 — 정지 확인·종료는 루프백).
- 새 등록은 1분에 5개까지(넘으면 429) — 파일을 쏟아 넣지 못하게.

**런처 쪽 — 판정** (위에서부터 처음 맞는 줄. 다른 PC 의 앱은 아래 "다른 PC 의 앱" 의 표)

| 상황 | 런처가 하는 일 | 응답 |
|---|---|---|
| id 가 없고 `home` 을 다른 앱이 쓴다 | 만들지 않는다 | `409 home-taken` |
| id 가 없다 | 설정 파일을 만들고(아래) 앱을 더한 뒤, 요청한 프로세스에 붙는다(§5.4 와 같은 방식) → `STARTING` | `201 registered` + 앱 토큰 |
| id 가 있는데 `home` 이 다르다 | 바꾸지 않는다 | `409 id-taken` |
| id 가 있고 그 앱의 프로세스가 살아 있다 | 바꾸지 않는다 | `409 already-running` |
| id 가 있고 `enabled=false` | 바꾸지 않는다 — 요청한 앱은 런처 밖에서 그냥 돈다 | `200 known` (토큰 없음) |
| 사람이 쓴 설정(`origin=config`)인데 `jar` 가 런처가 띄울 jar 와 다르다 | 바꾸지 않는다 — 이 설정의 앱이 아니다 | `200 known` (토큰 없음) |
| 사람이 쓴 설정, 프로세스 없음, 같은 jar | **붙는다**(§9.8.2) — 아래 "다시 알림" 과 같다. 업데이트 중이면 `409 updating` | `200 adopted` + 새 앱 토큰 |
| 자동 등록 앱인데 `jar` 가 런처가 띄울 jar 와 다르다 | 바꾸지 않는다 | `409 jar-mismatch` — 메시지에 런처가 띄우는 jar 경로 |
| 자동 등록 앱이 업데이트 중이다(§7) | 바꾸지 않는다 | `409 updating` |
| 자동 등록 앱, 프로세스 없음 | **다시 알림** — 요청한 프로세스에 붙고 감시를 다시 시작한다. 앱 토큰을 새로 만든다(프로세스마다 새 토큰) | `200 adopted` + 새 앱 토큰 |

- 응답 본문: `{"result":"registered|adopted|known","appId":…,"token":…,"apiUrl":"http://127.0.0.1:7070","approved":false,"state":"STARTING","warnings":[…]}` — `token` 은 `registered`·`adopted` 에만. `apiUrl` 은 앱이 부른 주소 그대로다. 거절은 다른 API 와 같은 `{"code":…,"message":…}`.
- "런처가 띄울 jar": `jar.path` 앱은 그 경로, 버전 배치 앱은 `versions/<current>/<jar.name>`. GitHub 로 등록한 앱은 처음 실행한 jar 를 `versions/` 로 복사하므로(아래) **다음부터는 그 jar 로 실행하거나 런처로 시작해야 다시 붙는다** — 등록 응답의 `warnings` 와 앱 로그에 그 경로를 남긴다.
- 등록·다시 알림은 앱 목록 단위로 한 줄로 처리한다 — 같은 id 의 두 요청이나 등록과 다른 API 요청이 겹치지 않게.

**만드는 설정 파일** (`apps/<id>.properties`)

```properties
# 자동 등록 2026-12-16T01:23:45Z (pid 12345, 연동 라이브러리 0.2.0) — DESIGN §9.6
# 승인 전에는 감시·종료만 된다. 승인: launcher --ctl approve md2docu
origin=registered
approved=false
id=md2docu
home=C:/apps/md2docu
java.bin=C:/Program Files/Java/jdk-21/bin/java.exe
java.opts=-Xmx1g -Dspring.profiles.active=prod
args=--server.port=8090
jar.path=C:/apps/md2docu/md2docu-1.2.3.jar
env.DATA_DIR=C:/apps/md2docu/data
start.on-launcher-start=false
on-down=pause
health.url=http://127.0.0.1:8090/internal/launcher/health
stop-check.url=http://127.0.0.1:8090/internal/launcher/stop-check
shutdown.url=http://127.0.0.1:8090/internal/launcher/shutdown
```

GitHub 저장소를 받았으면 `jar.path` 대신 버전 배치(§3.2)로 만든다:

```properties
jar.name=md2docu-{version}.jar
update.source=github
update.github.repo=owner/md2docu
update.github.asset=md2docu-{version}.jar
update.apply=manual                  # 앱이 auto 를 보냈으면 auto
update.verify.build-info=false       # 지금 jar 에 build-info.properties 가 없을 때만 적는다
```

- **`start.on-launcher-start=false`** — 자동 등록 앱은 런처 밖의 무언가(사람, 작업 스케줄러, 앱 자신의 서비스 등록)가 띄우는 앱이다. 런처까지 부팅 때 띄우면 둘이 같은 포트를 두고 다툰다. 런처가 띄우게 하려면 사람이 `true` 로 바꾼다.
- **`health.interval`·`health.failure-threshold`·`update.check` 는 적지 않는다** — 런처 전체 설정 `monitor.*`(§4.1)를 따른다. 앱 설정에 적으면 그 값이 이긴다.
- 업데이트를 쓰는 앱은 `health.url` 이 필수다(§4.3) — 스타터의 `{base-path}/health` 가 채운다.
- 버전 배치로 만들 때는 실행 중인 jar 를 `versions/<버전>/<jar.name>` 으로 **복사**하고(이미 그 자리에서 실행 중이면 복사하지 않는다) `current.txt` 를 쓴다. 버전은 런처가 jar 에서 읽는다(§4.4 의 버전 표시 순서). 버전을 알 수 없으면 업데이트 없이(`jar.path`) 등록하고 `warnings` 에 `update-not-registered: version-unknown` 을 남긴다.
- 파일은 임시 이름으로 쓰고, 기동 때와 같은 검증(§4.3)을 통과해야 이름을 바꿔 확정한다. 검증에 실패하면 파일을 남기지 않고 400 과 사유를 돌려준다.
- **한 번 만든 파일은 등록이 다시 쓰지 않는다** — 다시 알림도 파일을 바꾸지 않는다. 런처가 쓰는 것은 승인(`approved` 한 줄)과, 사람이 설정 API(웹 관리 화면, §9.7)로 요청한 변경뿐이다. 그 밖의 변경(업데이트 소스 추가, `env.*`, 자동 재시작으로 바꾸기)은 사람이 파일을 고치고 런처를 재시작한다(§4.3).
- 지금까지 앱 목록은 런처 기동 때 한 번 만들고 고정이었다. 자동 등록은 **앱 추가만** 실행 중에 한다 — 2단계의 "설정 다시 읽기" 중 일부를 앞당긴다(§11). 선후 관계가 없는 새 앱이라 그래프 검증은 그 앱 하나로 끝난다.

**승인** — 런처가 그 앱을 새로 띄우는 일은 관리자 승인 뒤에만

- 자동 등록은 인증 없는 요청으로 설정 파일을 만든다. 그 앱을 런처가 띄우면 **런처 서비스 계정으로** 그 jar 가 실행되므로, 같은 PC 의 다른 계정·프로그램이 등록한 jar 가 그대로 실행되지 않게 한 단계를 둔다.
- `approved=false` 면 런처는 **새 프로세스를 띄우지 않는다** — `start`(프로세스가 없을 때), `restart`, `start-all`, 선행 앱으로서 함께 시작(§5.6), `on-down=restart` 의 재시작, 업데이트 적용(수동·자동, §7.10), 앱이 요청한 재시작(§9.3) 모두 `409 not-approved`.
- 승인 전에도 되는 것: 감시(상태 확인·업데이트 확인), 다시 알림, `stop`(떠 있는 프로세스를 멈출 뿐 새로 실행하는 것이 없다), 앱용 API 의 조회.
- 승인: `launcher --ctl approve <id>`(API `POST /apps/{id}/approve`, 관리자 토큰만). 런처가 앱 설정의 `approved=false` 한 줄을 `true` 로 바꿔 쓰고(임시 파일 → 원자적 이동) 바로 반영한다. 파일을 직접 고치고 런처를 재시작해도 된다.
- 승인 명령은 먼저 무엇을 승인하는지 보이고 확인을 받는다(`--yes` 면 묻지 않는다): jar 경로·크기·SHA-256, `java.bin`·`java.opts`·`args`, 그리고 jar·`home` 을 다른 사용자가 바꿀 수 있으면 그 경고(§4.3 과 같은 점검).
- 사람이 쓴 설정은 `approved` 를 적지 않으면 `true` 다 — 지금 동작 그대로.

**감시** — 자동 등록 앱(`on-down=pause`)

| 항목 | `launcher.properties` (기본) | 뜻 |
|---|---|---|
| 상태 확인 주기 | `monitor.interval=10m` | `health.url` 을 이 간격으로 묻는다 |
| 연속 실패 한도 | `monitor.failure-threshold=3` | 이만큼 연속으로 답이 없으면 "죽음" |
| 업데이트 확인 | `monitor.update-check=interval:1h` | `update.source` 가 있는 앱만. GitHub 비인증 한도(시간당 60회, §7.8)를 앱 여럿이 나눠 쓰므로 상태 확인보다 길게 둔다 |

- **프로세스 종료는 주기와 관계없이 바로 안다** — 붙은 프로세스는 감독 루프의 `tick` 마다 본다(§5.4). 주기는 "살아 있지만 답하지 않음"을 잡는 데만 쓴다.
- "죽음" = 예상하지 않은 종료(중지 요청 없이 끝남 — 붙은 프로세스는 종료 코드를 모르므로 사람이 창을 닫은 것도 여기에 든다), 연속 무응답 `monitor.failure-threshold` 회, 또는 시작 대기 시간 초과(§5.1). 그때 `on-down` 에 따라:
  - `pause` (자동 등록 기본): `OFFLINE` 이 되고 **상태 확인과 업데이트 확인을 멈춘다.** 다시 띄우지 않는다. 프로세스가 아직 살아 있으면(무응답) 죽이지 않고 둔다 — 종료만 지켜보다 끝나면 놓는다.
  - `restart`: 지금 규칙(§5.1 — 재시작, 크래시 한도). 사람이 바꾼 경우다. `approved=false` 면 다시 띄우지 못하므로 `pause` 처럼 `OFFLINE` 으로 둔다.
- `OFFLINE` 에서 벗어나는 길:
  - 앱이 다시 실행되며 등록 요청을 보낸다 → 다시 알림(판정 표의 마지막 줄) → `STARTING` → 감시 재개.
  - 살아 있던 앱(잠깐 무응답)이 생존 알림을 보낸다 → 런처가 상태 확인을 한 번 하고 답하면 → `STARTING` → 감시 재개(§9.8.3).
  - 관리자 `start`: 프로세스가 아직 살아 있으면(무응답이던 앱) 새로 띄우지 않고 감시만 다시 시작한다. 없으면 띄운다(승인 필요).
  - 관리자 `stop`: 살아 있는 프로세스가 있으면 멈추고 `STOPPED`.
- 런처가 재시작될 때: 기록된 프로세스가 살아 있으면 붙는다(§5.4). 없으면 띄우지 않고 `OFFLINE`(관리자가 멈춘 앱이면 `STOPPED`) — 앱이 뜨며 보낼 등록 요청을 기다린다.
- 업데이트(§7) 중에는 `UPDATING` 이고 이 감시와 관계없다. 업데이트가 띄운 새 버전이 commit 뒤에 죽으면 `on-down` 을 따른다.
- 사람이 쓴 앱(`origin=config`)은 이 절과 관계없다 — `health.*` 와 `on-down=restart`(기본) 그대로.

**다른 PC 의 앱** (같은 서브넷, `run.type=remote`)

런처는 다른 PC 의 프로세스를 띄우거나 pid 로 붙을 수 없다. 그래서 같은 서브넷에서 온 등록은 **감시와 정상 종료 요청만** 하는 원격 앱이 된다.

| 동작 | 같은 PC 의 자동 등록 앱 | 다른 PC 의 앱 |
|---|---|---|
| 상태 확인 · 업데이트 확인 (`monitor.*`) | 한다 | 한다 — 업데이트는 새 버전이 있다는 것만 보인다 |
| 죽음 감지 | 프로세스 종료(즉시) + 연속 무응답 | 연속 무응답만(기본 최대 30분) |
| `stop` | 정상 종료 요청 → 시간 초과면 트리 강제 종료(§5.3) | 정상 종료 요청(`shutdown.url`)만. 2xx 면 `STOPPED`, 아니면 `502 shutdown-failed` 로 상태를 그대로 둔다 — 강제 종료 수단이 없다 |
| `start` · `restart` · 업데이트 적용 | 승인 뒤 | 하지 않는다 — `409 remote-app`. 단 `OFFLINE` 에서 `start` 는 감시만 다시 시작한다 |
| 승인(`approved`) | 필요 | 없다 — 띄울 것이 없다. 파일에 적지 않는다 |
| 앱 토큰 | 앱용 API(§9.3, 앱 설정의 `app-api.*` 대로) | **조회만** — `GET /apps/{id}/update`. 확인·적용·취소·재시작은 403 |

만드는 설정 파일:

```properties
# 자동 등록 2026-12-16T01:23:45Z (192.168.0.20, 연동 라이브러리 0.2.0) — DESIGN §9.6
origin=registered
run.type=remote
id=md2docu
home={런처 home}/remote/md2docu       # 런처 쪽 상태 파일(.launcher/ — 잠금·앱 토큰·상태)만 두는 곳. 런처가 만든다
remote.host=192.168.0.20              # 등록 요청이 온 주소
remote.home=C:/apps/md2docu           # 그 PC 의 작업 폴더 — 보이기와 다시 알림 대조용
start.on-launcher-start=false
on-down=pause
health.url=http://192.168.0.20:8090/internal/launcher/health
shutdown.url=http://192.168.0.20:8090/internal/launcher/shutdown
# GitHub 저장소를 받았을 때만 — 확인만 한다
update.source=github
update.github.repo=owner/md2docu
update.github.asset=md2docu-{version}.jar
```

- 설정 검증(§4.3)의 차이: `run.type=remote` 는 `remote.host`·`health.url` 이 필수이고, `health.url`·`shutdown.url` 의 호스트가 `remote.host` 여야 하며, `remote.host` 가 런처 PC 와 같은 서브넷이어야 한다(§4.3 의 "토큰을 싣는 URL 은 루프백만" 규칙의 예외 — 종료 요청의 앱 토큰이 내부망을 평문으로 지난다). 실행·업데이트 적용에만 쓰는 키(`jar.*`·`java.*`·`args`·`env.*`·`env-file`·`stop-check.*`·`backup.*`·`hook.*`·`depends-on`, `update.apply=auto`)를 적으면 `CONFIG_ERROR`. 버전 배치(`versions/`) 없이 `update.source` 를 쓸 수 있는 것은 원격 앱뿐이다 — 받지도 설치하지도 않으므로.
- 현재 버전은 등록·다시 알림 요청의 `version` 을 상태 파일에 적어 쓴다 — 그 PC 의 jar 를 읽을 수 없다. 버전을 모르면 최신 버전만 보이고 새 버전 여부(`available`)는 `false`.
- 판정 (위에서부터 처음 맞는 줄):

| 상황 | 런처가 하는 일 | 응답 |
|---|---|---|
| id 가 없고 같은 `remote.host`·`remote.home` 의 앱이 있다 | 만들지 않는다 | `409 home-taken` |
| id 가 없다 | 설정 파일을 만들고 앱을 더한다 → `STARTING`(곧바로 상태 확인) | `201 registered` + 조회 전용 앱 토큰 |
| id 가 있는데 같은 PC 의 앱이거나 `remote.host`·`remote.home` 이 다르다 | 바꾸지 않는다 | `409 id-taken` |
| id 가 있고 `enabled=false` | 바꾸지 않는다 | `200 known` (토큰 없음) |
| 그 밖 | **다시 알림** — 상태와 관계없이 받는다(프로세스를 볼 수 없어 "이미 돌고 있음"을 가릴 수 없고, 같은 자리에서 온 요청은 다시 뜬 앱이다). 앱 토큰을 새로 만들고 `STARTING` → 감시 재개 | `200 adopted` + 새 조회 전용 토큰 |

- 런처가 재시작될 때: 붙을 프로세스가 없으므로 마지막 상태가 `OFFLINE`·`STOPPED` 가 아니면 `STARTING` 으로 두고 곧바로 상태 확인한다 — 답하면 `RUNNING`, `health.startup-timeout` 안에 답이 없으면 `OFFLINE`.
- 앱 쪽: 받은 토큰을 메모리에 두는 것은 같고, 덧붙여 연동 라이브러리의 런처 요청 확인(`LauncherRequestGuard`)이 루프백 말고도 **등록한 런처의 주소(`host`)** 에서 온 요청을 받는다 — 상태 확인·정상 종료 요청이 거기서 온다(`X-Forwarded-For` 거절과 종료의 토큰 확인은 그대로). 앱이 루프백에만 열려 있으면(`server.address=127.0.0.1`) 런처가 닿지 못해 `OFFLINE` 이 된다.

**앱 쪽 — 등록 뒤**

- 응답의 앱 토큰과 런처 주소는 **메모리에만** 둔다(파일로 쓰지 않는다). 그 뒤로는 런처가 띄운 앱과 같다 — 정지 확인·종료 요청의 `X-Launcher-Token` 확인(`LauncherRequestGuard`)과 앱용 API 호출(`LauncherClient`)이 이 값을 쓴다. 그래서 런처 밖에서 띄운 앱도 런처의 `stop` 을 정상 종료(§5.3)로 받는다.
- 토큰을 받지 못했으면(`known`, 거절, 런처 없음) 지금과 같다 — 런처로 실행되지 않은 앱(`UNMANAGED`).
- 런처가 띄운 앱은 등록 요청을 보내지 않는다 — 이미 환경변수로 토큰을 받았다.

**보안 정리**

- 믿는 범위는 **같은 PC 와 런처 PC 의 서브넷** 이다. 그 안의 다른 계정·프로그램·PC 도 등록 요청을 보낼 수 있다는 것을 받아들이고, 그 결과가 "목록에 승인 대기 앱(같은 PC) 또는 원격 앱(다른 PC)이 생긴다"를 넘지 않게 한다 — 런처 PC 에서 무엇을 실행하는 것은 같은 PC 앱의 승인(관리자 토큰) 뒤에만 하고, 다른 PC 에서 온 등록으로는 런처 PC 에서 아무것도 실행되지 않는다.
- 등록·다시 알림 응답은 그 앱의 토큰을 돌려준다. 같은 PC 앱의 토큰으로 할 수 있는 일은 자기 앱의 `/update` 와 재시작 요청뿐이고(§9.3), 적용·재시작은 승인 전에는 409 다. 같은 PC 앱의 다시 알림은 프로세스가 없을 때만 받고 토큰을 새로 만들므로, 돌고 있는 앱의 토큰을 가로챌 수 없다.
- 원격 앱의 토큰은 조회 전용이고, 그 토큰과 종료 요청은 TLS 없이 내부망을 지난다 — 같은 서브넷 안의 엿보기는 받아들인 위험이다. 엿본 토큰으로 할 수 있는 것은 그 앱의 업데이트 정보 조회와, 그 앱에 종료 요청을 보내는 것이다. 원격 앱의 다시 알림은 상태와 관계없이 받지만 `remote.host` 가 같아야 하므로, 다른 PC 가 남의 원격 앱의 새 토큰을 받아 갈 수는 없다(`409 id-taken`).
- 브라우저발 요청과 서브넷 밖의 요청을 막고, 새 등록 수를 제한하며, `register.enabled=false` 로 기능 전체를, 다른 PC 의 등록은 `register.remote=true` 로 켰을 때만 받는다(기본 꺼짐).
- 남는 위험: 다른 계정·PC 가 남의 앱 id 를 먼저 등록해 둘 수 있다(진짜 앱은 `409 id-taken`). 승인 대기 앱의 `stop` 은 등록 요청이 준 pid 를 멈춘다. 관리자는 `--ctl status` 의 승인 대기 앱·원격 앱 중 모르는 것은 멈추지 말고 지운다(파일 삭제 → 런처 재시작).

**한계**

- 런처가 다시 띄운 앱은 **런처 서비스 계정으로** 돈다 — 처음 사람이 띄웠을 때의 사용자 폴더·권한·환경변수와 다를 수 있다.
- 런처 밖에서 띄운 프로세스의 출력은 런처가 모른다(그것을 띄운 곳으로 간다). `GET /apps/{id}/logs` 는 런처가 띄운 뒤부터 쓸모 있다.
- 등록 해제 API 는 없다 — 파일을 지우고 런처를 재시작한다. 앱이 다시 뜨면 또 등록되므로, 계속 빼 두려면 파일을 지우지 말고 `enabled=false` 로 둔다(id 가 있으니 다시 만들지 않고 붙지도 않는다).

> 구현 (2026-12-16):
> - 런처: 판정과 파일 만들기는 `supervisor.Registrar`, 이 PC · 서브넷 판정은 `util.Networks`(인터페이스 주소와 접두사 길이). 새 앱은 `AppManager` 가 앱 묶음과 supervisor 목록을 통째로 바꿔 끼워 더한다(읽는 쪽은 받은 사본을 그대로 쓴다).
> - `origin=registered` 인 앱은 `start.on-launcher-start` 를 적지 않아도 `false` 다(만드는 파일에도 적는다).
> - `GET /apps/{id}/approve` 를 더했다 — `--ctl approve` 가 확인을 받기 전에 보이는 내용(jar 경로·크기·SHA-256·소유자, java·옵션·인자, 다른 사용자 쓰기 경고). 관리자 토큰만.
> - 응답 본문에는 다른 API 처럼 `code`·`message` 도 있다(`code` = `result`). 원격 앱이면 `approved` 는 `null`, `remote` 는 `true`.
> - 원격 앱: `on-down=restart` 는 `CONFIG_ERROR`, STOPPED 에서의 `start` 는 `409 remote-app`(감시 재개는 OFFLINE 에서만), STOPPED 의 `stop` 은 아무것도 보내지 않고 200. "모두 중지"와 `on-shutdown=stop-apps` 는 원격 앱을 건드리지 않는다.
> - 연동 라이브러리는 연결 실패뿐 아니라 `429`·`5xx` 에도 `retry-interval` 뒤 다시 보낸다(런처가 잠시 받을 수 없는 경우). 간격을 두 배씩 늘리고 `retry-attempts` 회에서 그만두는 것은 2026-12-17 에 더했다(위 "앱 쪽"). 상태 확인 엔드포인트(`{base-path}/health`)는 등록 전에도 답한다 — 런처가 등록 직후 묻는다.
> - 등록 요청의 값이 설정 파일 한 줄로 옮겨지지 않으면(줄바꿈, `${`, 값 뒤 주석으로 읽힐 `" #"`, 큰따옴표가 든 인자) `400` 이다.

### 9.7 웹 관리 화면 (`app-launcher-console`)

> 상태: 설계 (2026-12-17). 구현 순서 1~5(런처 쪽 설정 API · 콘솔 뼈대 · 업데이트·승인 탭 · 설정 탭 · 배포)를 모두 구현했다.
> 사용자가 정한 것: 서버 렌더링(Thymeleaf + Layout Dialect + HTMX, Bootstrap 5 + Bootstrap Icons, JS 프레임워크 없음) · 메인은 앱 목록과 상태·버전·업데이트 가능 여부 · 목록에서 앱을 눌러 그 앱의 설정 보기·고치기 · 내부망(같은 망)에서만 접속 · 로그인 없음 · 런처 밖의 별도 앱 · 실행 설정과 승인은 런처 PC 에서만(§12 결정된 사항 2026-12-17). 그 밖은 이 절의 제안이다.

**목적**: 지금은 앱 상태를 보려면 런처 PC 에서 `--ctl status` 를, 설정을 바꾸려면 `apps/<id>.properties` 를 고치고 런처를 재시작해야 한다(§4.3). 웹 화면 하나에서 앱 목록·상태·버전·새 버전을 보고, 앱을 눌러 그 앱의 설정을 보고 고치게 한다. 화면은 **런처 PC 와 같은 망(서브넷)** 에서만 열린다.

| 한다 | 하지 않는다 (지금은) |
|---|---|
| 앱 목록 — 상태, 버전(현재 → 최신), 업데이트 가능, 상태 확인 결과, 선후 관계, 승인 대기 · 원격 앱 표시 | 앱 추가·삭제 — 추가는 자동 등록(§9.6)·`--add-app`, 삭제는 2단계 "설정 다시 읽기" |
| 앱 상세 — 개요, 업데이트(확인·적용·취소), 설정 보기·고치기, 출력 로그, 승인 | `launcher.properties` 고치기 — 보기만 |
| 시작·중지·재시작, 모두 시작·중지 | 로그인 · 사용자 구분 — 같은 서브넷이면 누구나 쓴다(아래 ③ 이 실행 설정을 막는다) |
| 설정 오류 앱(`CONFIG_ERROR`)의 설정 고치기 → 검증을 통과하면 바로 등록 | 앱 자체의 설정(앱의 `.env`·DB — §1.3 그대로) |
| | 여러 런처를 한 화면에 · 실시간 푸시(SSE·WebSocket) — 몇 초 간격 폴링으로 충분하다 |

**구조 — 런처 밖의 앱 하나**

```
 브라우저 (런처 PC 와 같은 서브넷)
    │ HTTP :7080                              ← LAN 에 열리는 것은 이것뿐
    ▼
 app-launcher-console   Spring Boot · Thymeleaf + Layout Dialect + HTMX · Bootstrap 5 + Bootstrap Icons
    │  런처가 띄우고 감독·업데이트하는 앱 하나 (apps/console.properties)
    │  ① 접근 범위 필터 ② 요청 위조 막기(Host · CSRF) ③ 실행 설정 · 승인은 런처 PC 에서만   (아래 "접근 제어")
    │
    │ HTTP 127.0.0.1:7070 · Authorization: Bearer <launcher.token>   ← 관리 API(§9.1), 루프백 그대로
    ▼
 app-launcher   의존성 0 그대로
```

- **런처에 넣지 않는다.** 런처는 라이브러리가 0개다(§2.2) — 모든 앱보다 오래 살고 가장 늦게 업데이트되므로 의존성 취약점 때문에 다시 배포하는 일을 줄이려는 것이다. Thymeleaf·Layout Dialect·Spring 과 그 전이 의존성을 넣으면 이 원칙이 깨진다. 콘솔을 런처가 감독하는 앱으로 두면 콘솔 의존성의 갱신은 **콘솔 릴리즈 → 런처의 보통 업데이트(§7, trial·롤백 포함)** 로 끝나고 런처는 재시작하지 않는다.
- **LAN 에 열리는 것은 콘솔뿐**이다. 관리 API 는 루프백에 남는다(`register.remote=true` 로 LAN 에 묶은 경우는 지금 그대로, §9.6).
- **콘솔은 관리 API 의 클라이언트일 뿐**이다. 콘솔이 읽는 파일은 런처 주소를 알기 위한 `launcher.properties` 와 `launcher.token` 둘이고, 앱 설정 파일은 런처가 쓴다(아래 "런처 쪽 — 설정 API") — 검증 코드가 하나이고, 자동 등록·승인과 같은 줄에 세워 쓴다(원칙 2 "파일은 런처만 만진다"와 같은 결).
- 콘솔이 죽거나 멈춰도 런처와 앱은 그대로다. CLI(§9.2)도 그대로 남는다 — 콘솔을 다시 켜는 것은 `launcher --ctl start console`.

버린 안:

| 안 | 버린 이유 |
|---|---|
| 런처에 넣기 (Thymeleaf 를 JDK `HttpServer` 위에서 직접) | 런처 의존성 0 원칙이 깨진다. 세션·CSRF·폼 바인딩을 직접 만들어야 한다. 런처 프로세스가 LAN 에 열린다 |
| 런처가 정적 HTML 을 주고 브라우저 JS 가 관리 API 를 부른다 (§2.3 의 처음 생각) | 정한 기술(서버 렌더링 + HTMX)이 아니다. 브라우저가 관리 토큰을 쥐어야 하고 관리 API 가 LAN 에 열려야 한다 |
| 콘솔을 런처와 따로 OS 서비스로 | 서비스를 하나 더 등록해야 하고, 콘솔 업데이트 수단을 따로 만들어야 한다 |

**배치·실행**

- 저장소의 새 Maven 모듈 `console`(artifactId `app-launcher-console`, Java 21, 실행 jar 하나). Spring Boot 4.2(연동 라이브러리와 같은 줄, §9.5) — Spring MVC · Spring Security · Thymeleaf · `thymeleaf-layout-dialect` · 연동 라이브러리. Bootstrap · Bootstrap Icons · htmx 는 **jar 안에 넣는다**(WebJars, `/webjars/**`) — 폐쇄망(§7.8 folder 소스의 전제)에서도 화면이 깨지지 않게 CDN 을 쓰지 않는다. 버전은 pom 에 고정한다.
- 연동 라이브러리를 넣으므로 콘솔은 상태 확인·정지 확인·정상 종료 엔드포인트를 갖춘 **보통의 앱**이다(§9.5) — Windows 에서도 정상 종료된다. 런처가 띄우므로 자동 등록은 하지 않는다(`LAUNCHER_APP_TOKEN` 이 있다).
- 릴리즈에 `app-launcher-console-X.Y.Z.jar` 와 `.sha256` 을 더한다(`docs/RELEASE.md`) — 그래서 콘솔 앱 설정은 이 저장소의 GitHub 릴리즈를 업데이트 소스로 쓴다. 콘솔 빌드는 jar **루트**의 `META-INF/build-info.properties` 에 `build.version` 을 넣는다 — 런처의 검증(§7.2 verify)이 그 자리를 읽는다. spring-boot-maven-plugin 의 `build-info` 목표면 된다: 처음엔 `BOOT-INF/classes/` 아래로 들어갈 줄 알았으나, repackage 는 원래 jar 의 `META-INF/`(서비스 파일 등 몇 가지만 빼고)를 루트에 그대로 둔다(구현 때 확인). 릴리즈 스크립트가 루트의 값을 검증한다.
- 설치 ZIP 에 콘솔 jar 를 **콘솔 home 의 버전 배치 그대로**(`console/versions/<v>/app-launcher-console-<v>.jar`, §3.2) 넣는다 — 푸는 곳이 런처 home 이므로 복사할 것이 없다. ZIP 은 런처와 콘솔을 함께 담으므로 런처 모듈이 아니라 둘에 의존하는 `dist` 모듈(코드 없음, pom 하나)이 만든다. `--install` 은 `console/current.txt`(없을 때만 — 가장 높은 버전)와 아래 초안 `apps/console.properties` 를 만든다(있는 파일은 둔다). 콘솔 jar 가 없으면(런처 jar 만 받은 설치) 둘 다 만들지 않는다 — jar 없는 앱 설정은 시작마다 실패만 남긴다.
- 초안은 `CONSOLE_LISTEN` 을 주석으로 둔다 — **처음엔 런처 PC 에서만 열린다.** LAN 에 여는 것은 운영자가 주소를 적고 방화벽을 열 때다. `home=console`(런처 home 기준), `env.CONSOLE_LAUNCHER_HOME` 은 설치한 런처 home 의 절대 경로.

```properties
id=console
home=C:/app-launcher/console
jar.name=app-launcher-console-{version}.jar
java.opts=-Xmx256m -Dfile.encoding=UTF-8
env.CONSOLE_LAUNCHER_HOME=C:/app-launcher      # launcher.properties · launcher.token 을 읽을 곳
env.CONSOLE_LISTEN=192.168.0.10                # 루프백 말고 더 열 주소 — 이 PC 의 LAN 주소. 비면 루프백만(이 PC 에서만 열림)
env.SERVER_PORT=7080
start.on-launcher-start=true
health.url=http://127.0.0.1:7080/internal/launcher/health
shutdown.url=http://127.0.0.1:7080/internal/launcher/shutdown
update.source=github
update.github.repo=skax-sh-min/app-launcher
update.github.asset=app-launcher-console-{version}.jar
update.apply=manual
```

콘솔 설정 (환경변수 또는 콘솔의 `application.properties`):

| 키 (환경변수) | 기본 | 뜻 |
|---|---|---|
| `console.launcher-home` (`CONSOLE_LAUNCHER_HOME`) | (필수) | 런처 home. `launcher.properties` 의 `api.bind`·`api.port` 로 관리 API 주소를 정하고(`0.0.0.0` 이면 `127.0.0.1`), `launcher.token` 을 읽는다 |
| `console.listen` (`CONSOLE_LISTEN`) | (없음) | 루프백(`127.0.0.1`) 말고 더 열 주소들. **루프백은 늘 연다** — 런처의 상태 확인·종료 요청이 루프백으로 오고(§4.3), 런처 PC 에서만 하는 일(아래 ③)도 루프백으로 판정한다. `0.0.0.0` 도 받지만 기동 때 경고한다 — VPN·다른 망의 인터페이스에도 열린다(①이 막지만 OS 방화벽으로도 막을 것) |
| `server.port` (`SERVER_PORT`) | `7080` | |
| `console.allow` (`CONSOLE_ALLOW`) | `subnet` | 접속을 받는 범위. `subnet` = 이 PC 의 켜진 인터페이스와 같은 서브넷(§9.6 의 판정과 같다 — 연동 라이브러리의 `Hosts`). 또는 CIDR 목록(`192.168.0.0/24,10.20.0.0/16`) — 둘을 섞어도 된다(`subnet,10.20.0.0/16`). 루프백은 늘 받는다 |
| `console.hosts` (`CONSOLE_HOSTS`) | (없음) | `Host` 헤더로 받을 이름(IP 리터럴과 `localhost` 는 늘 받는다). 예: `launcher-pc,launcher-pc.corp.local` |
| `console.local-edit` (`CONSOLE_LOCAL_EDIT`) | `true` | 런처 PC(루프백)에서 실행 키 고치기·승인·가린 값 보기를 할지. `false` 면 루프백도 LAN 과 같다(아래 ③) |

**접근 제어 — 세 겹**

로그인은 없다(결정 2026-12-17). 접속할 수 있는 범위 — 런처 PC 의 서브넷 — 가 곧 신뢰 범위이고, 그 안의 누구나 화면을 쓴다. 그래서 ① 이 범위를 지키고, ② 가 그 범위 안의 브라우저를 빌린 요청을 막고, ③ 이 런처 PC 에서 새로운 것을 실행하게 하는 일만 런처 PC 에 남긴다.

① **망 — 같은 서브넷만** (요구 사항)
- 모든 요청의 맨 앞(Spring Security 체인보다 앞, 정적 파일 포함)에서 **소켓의 원격 주소**를 `console.allow` 와 대조한다. 밖이면 `403`(짧은 텍스트, 로그는 같은 주소당 분에 한 번).
- 프록시 헤더(`Forwarded`, `X-Forwarded-For`, `X-Real-IP`)가 있으면 `403` 이다 — 앞에 프록시를 두면 모든 요청이 프록시 주소(흔히 루프백)로 보여 범위 판정과 ③ 이 무의미해진다(§7.6 의 프록시 거절과 같은 결). Spring 의 `server.forward-headers-strategy` 는 `none`.
② **요청 위조 막기** — 로그인이 없으므로 "범위 안에서 온 요청"이 곧 권한이다. 그래서 범위 안 사용자의 브라우저를 빌려 오는 요청(그 사용자가 연 외부 웹 페이지가 보내는 요청)을 막는 것이 이 겹의 일이다.
- `Host` 헤더가 IP 리터럴·`localhost`·`console.hosts` 가 아니면 `403` — DNS 리바인딩을 막는다. 리바인딩되면 외부 페이지가 콘솔과 같은 출처가 되어 화면을 읽고 아래 CSRF 토큰까지 가져갈 수 있으므로, 로그인이 없는 이 화면에서는 이 확인이 CSRF 토큰의 전제다.
- CSRF: Spring Security 기본(동기화 토큰). 다른 사이트의 폼 POST 는 토큰을 모르므로 거절된다. 레이아웃의 `<meta name="_csrf">`·`<meta name="_csrf_header">` 를 `app.js` 가 쓰기 htmx 요청 헤더에 싣는다(`htmx:config:request`).
- 쓰기 요청(POST)에 `Origin` 헤더가 있으면 콘솔 자신의 출처여야 한다 — CSRF 토큰과 겹치는 두 번째 확인.
- 세션은 CSRF 토큰을 두는 데만 쓴다(사용자 정보는 없다). 쿠키는 `HttpOnly` · `SameSite=Strict`. 열어 둔 화면은 폴링이 세션을 살려 두므로 토큰이 끊기지 않는다. 콘솔이 재시작돼 토큰이 맞지 않으면 htmx 요청에 `HX-Refresh: true` 를 돌려 화면을 다시 읽게 한다(입력 중이던 설정 값은 잃는다 — 토스트로 알린다).

③ **"무엇을 실행할지" 정하는 일은 런처 PC 에서만**
- 왜: 로그인이 없으므로 이것이 없으면 같은 서브넷의 누구나 실행 설정(`java.opts`·`env.*`·`hook.*`·`update.github.repo` 등)을 바꿔 **런처 서비스 계정으로 임의 명령을 실행**할 수 있다(§4.3). §9.6 은 런처 PC 에서 무엇을 실행하는 일을 관리자 승인 뒤에 두었다 — 콘솔이 이 경계를 허물면 안 된다.
- 원칙: **이미 정한 것을 켜고 끄는 일은 내부망에서, 런처 PC 에서 무엇을 실행할지 정하는 일은 런처 PC 에서만.** 지금 CLI 의 승인(`--ctl approve`)이 런처 PC 에서만 되는 것과 같은 경계다.
- 런처 PC 에서만 하는 일: 실행 키(아래 "설정 화면" 표의 🔒) 고치기, 승인, 가린 값(`env.*`) 보기. 판정은 소켓의 원격 주소가 루프백인가이다(프록시 헤더는 ① 에서 이미 거절).
- **판정은 서버가 한다** — 화면의 입력칸을 막는 것은 보이기일 뿐이고, LAN 에서 실행 키를 보내면 `403 launcher-pc-only`.
- 런처 PC 의 **다른 사용자**도 루프백으로 들어온다. CLI 승인은 `launcher.token`(소유자만 읽는다)이 있어야 되지만 콘솔은 그것을 묻지 않으므로, 런처를 별도 서비스 계정이나 SYSTEM 으로 돌리고 다른 사람도 로그인하는 PC(공용 서버·원격 데스크톱)에서는 그 사람이 서비스 계정으로 명령을 실행할 수 있다. 그런 PC 는 `console.local-edit=false` 로 둔다 — 루프백도 LAN 과 똑같이 다뤄 실행 키·승인은 파일과 CLI 로만 하고, `env.*` 값은 늘 가린다.

정리하면:

| 어디서 | 할 수 있는 일 |
|---|---|
| 허용 범위 밖 | 없다 (`403`) |
| LAN (같은 서브넷) | 보기 전부(`env.*` 값은 가림) · 시작·중지·재시작 · 업데이트 확인·적용·취소 · 감시·재시작·업데이트 정책 설정 |
| 런처 PC (루프백) | 위 전부 + 실행 키 고치기 · 승인 · 가린 값 보기 (`console.local-edit=true` 일 때) |

받아들인 위험: 같은 서브넷의 누구나 앱을 멈추고 켜고, 이미 정한 소스의 업데이트를 적용하고, 감시·재시작 규칙을 바꿀 수 있다. 누가 했는지는 접속 주소로만 남는다(아래 "보안 정리"의 로그). 런처 PC 에서 새로운 것을 실행하게 할 수는 없다.

TLS 는 두지 않는다 — LAN 으로 비밀이 오가지 않는다(관리 토큰은 콘솔 안에만 있고, `env.*` 값은 LAN 응답에 싣지 않는다). 필요해지면 `server.ssl.*` 에 PEM 인증서를 주는 것으로 더할 수 있다.

**화면**

공통 레이아웃(`layout/base.html`, 각 화면은 `layout:decorate="~{layout/base}"`): 위쪽 막대에 런처 PC 이름·주소, 런처 버전, 런처 연결 상태(● 연결됨 / ● 연결 안 됨), 지금 접속이 어디서인지(`LAN` / `런처 PC` — 🔒 항목을 고칠 수 있는지 미리 알게). 토스트 자리(`#toasts`)와 모달 자리(`#modal`)를 둔다.

대시보드 `/`:

```
┌ app-launcher · LAUNCHER-PC (192.168.0.10) ─────────────────── 런처 0.2.0 ● 연결됨 · 접속 LAN ┐
│ [전체 6] [실행 중 3] [문제 2] [승인 대기 1] [업데이트 1]                [모두 시작] [모두 중지] │
│ ⚠ 설정 오류 1 — legacy-tool: depends-on: unknown app 'chroma'                      [고치기]  │
│ 검색 [________]  상태 [전체 ▾]                                                               │
│  상태          앱             종류                 버전             상태 확인          선후 관계 │
│  ● 실행 중     rag-agent      업데이트             0.5.6 → 0.5.7 ⬆  12ms · 3초 전     ← chroma  │
│  ● 실행 중     chroma         실행 전용            1.0.2            8ms · 5초 전      → rag-agent│
│  ◐ 시작 중     md2docu        자동 등록 · 승인 대기  1.2.3            —                           │
│  ○ 오프라인    report         원격 192.168.0.20     2.0.0            무응답 3회                  │
│  ✕ 실패        embedding      실행 전용            0.3.1            연결 거부                   │
│                                                            5초마다 새로 고침 · 마지막 10:42:13 │
└──────────────────────────────────────────────────────────────────────────────────────────────┘
```

- 행을 누르면 `/apps/{id}`. 행 끝의 ⋮ 메뉴로 시작·중지·재시작(행을 누르지 않고).
- 요약 카드를 누르면 그 상태로 거른다(`?state=problem` — 주소에 남겨 새로 고침·공유해도 같다).
- 정렬은 `--ctl status` 처럼 시작 순서(선후 관계, §5.6), 같은 순위는 id. 설정 오류 앱은 표 위의 경고로 따로 보인다.
- 콘솔 자신의 행에는 "이 화면" 표시. 중지는 확인 모달에서 "콘솔이 멈추면 런처 PC 에서 `launcher --ctl start console` 로만 다시 켤 수 있습니다"를 보인다.

상태 표시 — 색만으로 가르지 않고 아이콘과 글자를 함께 쓴다(Bootstrap 배지 + Bootstrap Icons):

| 상태 (§5.1) | 글자 | 색 | 아이콘 |
|---|---|---|---|
| `running` | 실행 중 | success | `bi-check-circle-fill` |
| `starting` · `waiting` · `restarting` | 시작 중 · 선행 앱 대기 · 재시작 대기 | info | `bi-hourglass-split` · `bi-arrow-repeat` |
| `updating` | 업데이트 중 | primary | `bi-cloud-arrow-down` |
| `unhealthy` | 응답 없음 | warning | `bi-exclamation-triangle-fill` |
| `offline` | 오프라인(감시 중지) | secondary | `bi-plug` |
| `stopped` | 중지 | light | `bi-stop-circle` |
| `failed` | 실패 | danger | `bi-x-octagon-fill` |
| `config-error` | 설정 오류 | danger | `bi-file-earmark-x` |

덧붙임 배지: 승인 대기(`bi-shield-exclamation`), 원격 + 주소(`bi-pc-display`), 자동 등록, 업데이트 가능(`bi-arrow-up-circle-fill`), 재시작 필요(`bi-arrow-clockwise` — 실행 설정을 바꿨는데 돌고 있는 프로세스는 옛 설정이다).

앱 상세 `/apps/{id}/{tab}` — 위쪽은 상태 머리(상태·지속 시간·pid·버전·배지·작업 버튼), 아래는 탭:

```
┌ ← 목록   rag-agent  ● 실행 중 3일 2시간 · pid 12345 · 0.5.6   ⟳ 재시작 필요    [재시작] [중지 ▾] ┐
│  [개요]  [업데이트 ⬆]  [설정]  [로그]                                                        │
```

| 탭 | 내용 |
|---|---|
| 개요 `overview` | 상태와 사유, 상태 확인(URL·마지막 시각·응답 시간·연속 실패·오류), 크래시 창 안의 횟수, 다음 재시작 시각, 선후 관계(`dependsOn`·`requiredBy`·`waitingFor`, 앱 이름은 링크), `origin`·`approved`·원격 주소, 앱 home. 중지 메뉴의 "기대는 앱까지 중지"(`cascade`)는 모달에 멈출 앱 목록을 보인다 |
| 업데이트 `update` | 소스, 현재 → 최신, 마지막 확인 시각·오류, 릴리즈 노트, 진행 중 작업의 단계(§7.9 의 stage 를 단계 표시줄로 — `waiting-stop` 이면 `waitReason`·한도 시각과 [취소]), 마지막 결과(`ok`·`rolled-back` + 사유·백업·복원). [지금 확인] · [적용 0.5.7…] — 적용 모달은 버전·노트·정지 확인 안내를 보이고, "정지 확인을 기다리지 않음"(`force`)은 경고와 함께 따로 체크해야 한다. `update.source=none` 이면 "업데이트를 쓰지 않는 앱"만 |
| 설정 `config` | 아래 "설정 화면" |
| 로그 `logs` | `GET /apps/{id}/logs` 의 끝 200줄(500·2000 고를 수 있다). [따라가기] 를 켜면 3초마다 다시 읽는다. 런처 밖에서 띄운 앱은 "런처가 띄운 뒤부터 보입니다"(§9.6 한계) |
| 승인 `approve` | 승인 대기 앱만. `GET /apps/{id}/approve` 의 내용(jar 경로·크기·SHA-256·소유자, java·옵션·인자, 경고). 런처 PC 에서만 [승인] — 앱 id 를 입력해야 눌린다. LAN 에서는 "런처 PC 에서 이 화면을 열거나 `launcher --ctl approve <id>`" 안내 |

런처 정보 `/launcher`: 런처 버전·기동 시각·home, 관리 API 주소, 자동 등록 설정(`register.*`), 감시 기본값(`monitor.*`), 시간대, 설정 오류 목록(앱마다 [고치기] → 그 앱의 설정 탭). 보기만.

**HTMX 쓰는 법**

- **같은 주소가 전체 페이지와 조각을 돌려준다.** 요청에 `HX-Request` 가 있으면 조각(`"app/config :: tab"`), 없으면 레이아웃을 입힌 전체 페이지. 탭은 `hx-get` + `hx-push-url` 이라 뒤로 가기·새로 고침·주소 공유가 된다. 응답에 `Vary: HX-Request`, 설정은 `history="reload"` — 뒤로 가기 때 전체 페이지를 다시 읽는다. HTML 응답은 `Cache-Control: no-store`.
- **폴링** — `hx-trigger="every Ns"` 로 조각만 다시 읽는다:
  - 대시보드: 표 본문 5초. 한 번의 응답에 표 본문 + 요약 카드·설정 오류 경고·연결 상태를 `hx-swap-oob` 로 함께 실어 런처 호출 한 번으로 끝낸다.
  - 상세 상태 머리: 바뀌는 중(`starting`·`waiting`·`restarting`·`updating`)이면 2초, 아니면 10초. 서버가 상태를 보고 다시 그리는 조각의 `hx-trigger` 값을 바꾼다(`outerHTML` 교체라 다음 주기가 바뀐다).
  - 로그: [따라가기] 가 켜졌을 때만 3초.
  - 탭이 안 보이면(`document.hidden`) 폴링 요청을 보내지 않는다 — CSP 가 eval 을 막으므로 `app.js` 가 `htmx:before:request` 에서 `data-poll` 요소의 요청을 취소하고, 다시 보이면 바로 한 번 읽는다.
  - 콘솔은 `GET /apps`(2초)·`GET /launcher`(10초) 응답을 모든 세션이 함께 쓰도록 짧게 캐시한다 — 브라우저 수만큼 런처 호출이 늘지 않게.
- **작업 버튼** — `hx-post` + `hx-disable="this"`(두 번 누르기 방지) + 가벼운 것은 `hx-confirm`(브라우저 확인 창). 무거운 것(기대는 앱까지 중지, 업데이트 적용, `force`, 승인, 콘솔 자신의 중지)은 서버가 그린 확인 모달을 `#modal` 로 받아 그 안의 폼으로 보낸다. 런처는 수명주기 조작에 `202` 를 주므로(§9.1) 콘솔은 곧바로 상태 조각을 다시 그려 돌려주고, 결과는 폴링이 따라간다.
- **알림** — 결과는 응답 헤더 `HX-Trigger: {"toast":{"level":"success|info|warning|danger","message":"…"}}` 로 싣고 `app.js` 가 Bootstrap 토스트로 보인다. 런처의 거절(`{"code","message"}`)은 code 마다 한국어 문장으로 바꾼다(`messages_ko.properties` — 예: `not-approved` → "승인 전에는 시작할 수 없습니다. 런처 PC 에서 승인하세요", `dependency-not-running`, `remote-app`, `updating`, `already-running`). 모르는 code 는 런처의 `message` 그대로. 콘솔이 처리한 거절은 `200` + 바뀌지 않은 조각 + 토스트다 — htmx 는 4xx·5xx 를 기본으로 교체하지 않으므로 상태 코드로 화면을 바꾸지 않는다.
- **런처에 연결할 수 없을 때** — 조각은 마지막으로 받은 내용 위에 "런처에 연결할 수 없음 — 마지막 정보 10:42:13" 띠를 `hx-swap-oob` 로 얹고 폴링은 계속한다. 작업 버튼은 막는다.
- **CSRF 토큰이 맞지 않을 때**(콘솔 재시작으로 세션이 사라졌다) — htmx 요청에는 `HX-Refresh: true` 를 돌려 페이지를 다시 읽게 한다(htmx 는 이 헤더를 상태 코드보다 먼저 처리한다). 그렇지 않으면 403 이 조용히 무시돼 버튼이 아무 일도 하지 않는 것처럼 보인다.
- **htmx 설정** (레이아웃의 `<meta name="htmx-config">`): `includeIndicatorCSS=false` · `implicitInheritance=true` · `history="reload"` · `mode="same-origin"` · `noSwap=[204,304,"4xx","5xx"]` · `defaultTimeout=0`. 응답 조각의 스크립트는 `app.js` 가 교체 전에 제거한다.
- **`app.js` 가 하는 일은 넷뿐이다** (프레임워크 없음, 100줄 안쪽): CSRF 헤더 싣기 · `toast` 이벤트 → Bootstrap 토스트 · `#modal` 에 들어온 모달 열고 닫기 · 숨은 탭의 폴링 멈추기. 그 밖의 동작은 모두 서버가 그린 HTML 과 `hx-*` 속성으로 한다.

**설정 화면** (`/apps/{id}/config`)

키를 무리로 나눠 아코디언으로 보인다. 칸마다: 입력(기간은 `30s` 꼴 글자, 정수, 고르기 — `health.on-failure` 등 정해진 값, 켜고 끄기, 글자), 지금 적용 중인 값과 출처(파일 / 런처 기본 `monitor.*` / 기본값), [기본값으로](파일에서 그 줄을 지운다), 반영 시점 표시. 키 이름·설명·무리·입력 종류는 콘솔의 표(`KeyCatalog`, 화면용)에 있고, **기본값·지금 값·검증은 런처가 준다** — 기본값을 두 곳에 적어 어긋나지 않게.

| 무리 | 키 | 고치는 곳 | 반영 |
|---|---|---|---|
| 기본 | `enabled`, `start.on-launcher-start` | LAN | 즉시. `enabled=false` 는 돌고 있는 앱을 멈추지 않는다 — 다음 시작부터 거절 |
| 선후 관계 | `depends-on`, `depends-on.timeout`, `depends-on.on-failure` | LAN | 즉시 — 그래프를 다시 검증해 바꿔 끼운다. `WAITING` 이면 새 목록으로 기다린다 |
| 상태 확인 | `health.*` | LAN | 즉시 — 다음 확인부터 |
| 종료 | `shutdown.url`, `shutdown.timeout` | LAN | 즉시 — 다음 종료부터 |
| 재시작·장애 | `restart.*`, `on-down` | LAN | 즉시 |
| 정지 확인 | `stop-check.*` | LAN | 다음 업데이트부터 |
| 업데이트 정책 | `update.check`, `update.apply`, `update.keep-versions`, `update.max-size-mb` | LAN | 즉시 — `update.check` 는 다음 확인 시각을 다시 센다 |
| 앱용 API | `app-api.*` | LAN | 토큰 범위 판정은 즉시. 앱에 넘기는 환경변수(`LAUNCHER_API_URL` 등, §5.2)는 다음 시작부터 |
| 실행 🔒 | `java.bin`, `java.opts`, `args`, `jar.name`, `jar.path`, `env.*`, `env-file` | 런처 PC | 다음 시작부터 — 돌고 있으면 "재시작 필요" |
| 업데이트 소스 🔒 | `update.source`, `update.github.*`, `update.folder.*`, `update.signature.public-key`, `update.verify.build-info` | 런처 PC | 즉시 — 마지막 확인 결과를 지우고 다시 확인. 배치가 바뀌면(`jar.path` ↔ 버전 배치, §4.4) 다음 시작부터 |
| 데이터 백업 🔒 | `backup.*` | 런처 PC | 다음 업데이트부터 |
| hook 🔒 | `hook.*` | 런처 PC | 다음 업데이트부터 |
| 바꾸지 않음 | `id`, `home`, `origin`, `approved`, `run.type`, `remote.*` | — | 보이기만. `approved` 는 승인으로만. `home` 을 옮기려면 파일을 고치고 런처 재시작(잠금·상태 파일이 따라가야 한다) |
| 기타 | 런처가 모르는 키 | — | 보이기만(경고 표시). 파일에 그대로 남는다 |

원격 앱(`run.type=remote`)은 원격 앱에 쓸 수 있는 키만 보인다(§9.6 — 실행 키를 적으면 `CONFIG_ERROR`).

- **즉시 검사**: 칸을 바꾸면(`hx-trigger="change delay:300ms"`) 폼 전체를 검사 요청(`dryRun`)으로 보내고, 키마다 오류를 `hx-swap-oob` 로 그 칸 밑에 그린다. 아래 막대에 "바뀐 항목 n개 · [되돌리기] [저장…]".
- **저장**: [저장…] → 바꿀 내용을 보이는 모달(키 · 지금 값 · 새 값 · 반영 시점) → [저장] → 런처가 쓴다. 성공하면 탭을 다시 그리고 "저장했습니다 — java.opts 는 다음 시작부터 적용됩니다 [지금 재시작]" 띠를 보인다.
- **충돌**: 화면을 연 뒤에 누가 파일을 직접 고쳤으면(`409 config-changed`) 저장하지 않고 "그 사이 파일이 바뀌었습니다 — [새로 읽기]"를 보인다. 입력한 값을 남의 변경 위에 덮어쓰지 않는다.
- **원문 보기**: 파일 원문을 그대로(읽기 전용, 주석 포함). LAN 에서는 `env.*` 값을 가린 원문이다.
- **설정 오류 앱**: 같은 화면으로 고친다. 검증 오류가 칸마다 보이고, 통과하면 런처가 바로 등록한다(아래). 고칠 것이 없는데 다른 앱 탓에 오류였으면(선행 앱이 고쳐졌다) [다시 검사] — 바꾼 것 없이 저장한다.

**런처 쪽 — 설정 API 와 앱 하나 다시 읽기**

2단계 "설정 다시 읽기"(§11) 중 **변경**을 앞당긴다(추가는 §9.6 이 앞당겼다, 제거는 여전히 2단계). 관리자 토큰만.

| 메서드 · 경로 | 내용 |
|---|---|
| `GET /apps/{id}/config` | 파일 원문(`text`), `etag`, 키마다 파일의 값 · 적용 값 · 출처 · 반영 시점(`applies`) · 바꿀 수 없는 키(`readOnly`), 런처가 모르는 키(`unknown`), 파일의 검증 오류(`errors` — 설정 오류 앱이면 그 사유), 경고, `applied`(아래), `restartNeeded` |
| `PUT /apps/{id}/config` | 키 단위로 고친다. `If-Match: <etag>` 필수(없으면 `428`). `?dryRun=true` 면 검사와 바뀔 내용만 돌려주고 아무것도 바꾸지 않는다. `set`·`remove` 가 둘 다 비어도 된다 — 바꾼 것 없이 다시 검사(설정 오류 앱의 [다시 검사]) |

```json
GET /apps/rag-agent/config
{
  "appId": "rag-agent",
  "file": "C:/app-launcher/apps/rag-agent.properties",
  "etag": "\"sha256:9f2c…\"",
  "text": "# …파일 원문…",
  "state": "loaded",
  "applied": true,
  "errors": [],
  "warnings": ["unknown key 'x-note' (ignored)"],
  "keys": [
    { "key": "java.opts",       "value": "-Xmx2g", "effective": "-Xmx2g", "from": "file",    "applies": "next-start", "readOnly": false },
    { "key": "health.interval", "value": null,     "effective": "10s",    "from": "default", "applies": "now",        "readOnly": false },
    { "key": "x-note",          "value": "1",      "effective": null,     "from": "file", "unknown": true }
  ],
  "restartNeeded": []
}

PUT /apps/rag-agent/config
If-Match: "sha256:9f2c…"
{ "set": { "health.interval": "30s", "java.opts": "-Xmx3g" }, "remove": ["restart.delay"] }

200
{ "etag": "\"sha256:41ab…\"",
  "changed": [ { "key": "health.interval", "from": null,     "to": "30s",    "applies": "now" },
               { "key": "java.opts",       "from": "-Xmx2g", "to": "-Xmx3g", "applies": "next-start" },
               { "key": "restart.delay",   "from": "5s",     "to": null,     "applies": "now" } ],
  "warnings": [],
  "restartNeeded": ["java.opts"] }
```

`from` 은 `file` · `monitor`(§4.1 의 `monitor.*`) · `default`, `applies` 는 `now` · `next-start` · `next-update`. `effective` 는 파일 내용으로 계산한 값이다 — 기본값과 `monitor.*` 를 런처가 한 곳(파서)에서 준다. `applied` 는 런처가 지금 쓰는 설정이 이 파일 내용인가이다: 파일을 직접 고치고 런처를 재시작하지 않았으면 `false` 이고, 그 상태로 저장하면 직접 고친 것도 함께 반영된다(저장은 파일 전체를 다시 검증해 바꿔 끼운다). 설정 오류 앱이면 `null`.

거절: `400 invalid-config`(+ `errors: [{key, message}]` — `key` 는 알 수 있을 때만) · `400 read-only-key` · `400 unknown-key`(런처가 모르는 키를 `set` 에 — 오타. `remove` 로 지우는 것은 된다) · `400 bad-value`(+ `key`) · `400 bad-request`(본문 모양, 같은 키가 `set`·`remove` 둘에) · `404 unknown-app` · `404 no-file` · `409 config-changed`(+ 지금 `etag`) · `409 updating` · `409 locked`(다른 런처가 잡은 앱) · `503 busy`(앱의 감독 루프가 30초 안에 받지 못했다 — 정상 종료 대기 등. 아무것도 바꾸지 않았다) · `403 browser`(`Origin` 이 있는 요청) · `415` · `413`(64KB) · `428 etag-required`.

`PUT` 의 처리 — 앱 목록 단위로 한 줄로 세운다(자동 등록·승인과 같은 잠금, §9.6):
1. 앱이 등록돼 있거나 설정 오류 목록에 있는가(없으면 `404`). 업데이트 중이면 `409 updating` — 진행 중인 업데이트가 쓰는 설정(백업 경로 등)을 바꾸지 않는다.
2. 파일을 다시 읽어 `etag`(바이트의 SHA-256)를 맞춘다. 다르면 `409 config-changed`.
3. 키 검사: 런처가 아는 키 또는 `env.<변수 이름>` 만(`400 unknown-key`). `id`·`home`·`origin`·`approved`·`run.type`·`remote.*` 는 `400 read-only-key`. 값은 앞뒤 공백을 지우고, 줄바꿈이나 값 뒤 주석으로 읽힐 `" #"` 가 있으면 `400 bad-value`. `${home}` 같은 치환(§4.3)은 쓸 수 있다.
4. **줄 단위로 고친다** — 사람이 쓴 파일의 순서·주석·빈 줄·모르는 키를 그대로 둔다. 있는 키는 그 줄의 값만 바꾸고 값 뒤 주석은 남긴다. 같은 키가 여러 줄이면(뒤의 것이 이긴다, `ConfFile`) 마지막 줄을 바꾸고 앞의 줄들은 지운다. 없는 키는 파일 끝에 붙인다. 지우는 키는 그 줄을 지운다.
5. 고친 내용을 **기동 때와 같은 검증**(`AppConfigParser` + 선후 관계 그래프 `AppSet`)에 넣는다. 이 앱이 `CONFIG_ERROR` 가 되거나, 지금 등록된 다른 앱 하나라도 그래프 때문에 `CONFIG_ERROR` 가 되면 파일을 바꾸지 않고 `400 invalid-config`. `dryRun` 은 여기서 돌려준다.
6. 고치기 전 파일을 `{런처 home}/history/apps/<id>/<yyyyMMddHHmmss>.properties` 로 복사한다(앱마다 최근 20개, `apps/` 와 같은 권한). `apps/` 안에 두지 않는다 — 기동 때 설정으로 읽히지 않게. 그다음 임시 파일 → 원자적 이동(`ConfFile.moveReplacing`).
7. 반영: 등록된 앱이면 supervisor 에 새 `AppConfig` 를 넘긴다(승인 반영과 같은 길 — supervisor 루프 안에서 바꾼다). 업데이트는 루프에서 시작하므로 "업데이트 중이 아님 확인 → 파일 쓰기 → 바꿔 끼우기" 를 루프 안에서 한 번에 한다. 앱 묶음(선후 관계 그래프 · 시작 순서)도 이때 통째로 바꿔 끼운다. 반영 시점은 위 "설정 화면" 표. 설정 오류 앱이었으면 자동 등록과 같은 길로 앱을 더한다(잠금·앱 토큰·supervisor, §9.6 구현 — 앱 묶음을 통째로 바꿔 끼운다). `start.on-launcher-start` 와 관계없이 띄우지 않는다(`STOPPED`).
8. 런처 로그에 한 줄: `config changed via the admin API (127.0.0.1): health.interval -> 30s; java.opts -Xmx2g -> -Xmx3g; -restart.delay`. 괄호 안은 콘솔이 싣는 `X-Launcher-Actor` 헤더 그대로다(제어 문자를 빼고 100자까지, 없으면 괄호도 없다) — 콘솔에 접속한 브라우저의 주소(관리자 토큰을 쥔 쪽의 말을 적을 뿐, 인증이 아니다). `env.*` 값은 로그에 적지 않는다(`env.DB_PASSWORD (changed)`).

"재시작 필요"(`restartNeeded`):
- 런처가 프로세스를 띄울 때 실행 키(`java.bin`·`java.opts`·`args`·실제 jar·`env.*` 전체·`env-file` 경로)의 값마다 SHA-256 을 `state.properties` 에 적는다(`launch.java.opts=…`). 값 그대로 적지 않는다 — `env.*` 에 비밀이 있을 수 있다.
- 지금 설정의 값과 해시가 다른 키를 `restartNeeded` 로 돌려준다 — 키 이름은 `java.bin` · `java.opts` · `args` · `jar`(실제 jar 경로 — `jar.name`·`jar.path` 를 바꾸면 이것) · `env.*`(한 덩어리) · `env-file`. 다시 붙은 프로세스(§5.4)도 상태 파일의 해시로 비교한다. 런처가 띄우지 않은 프로세스(자동 등록으로 붙은 것)는 해시가 없으므로 비운다. 멈춘 앱도 비운다 — 다음 시작이 새 설정이다.
- `env-file` 의 **내용**이 바뀐 것은 알지 못한다(경로만 본다).

그 밖에 더하는 것 — 필드 추가만(§9.5 호환 규칙):
- `GET /apps`: `latestVersion`(대시보드의 "현재 → 최신"), `restartNeeded`(참·거짓).
- `GET /apps/{id}`: `restartNeeded`(키 목록).
- `GET /launcher`: `home`, `api`(`bind`·`port`), `register`(`enabled`·`remote`), `monitor`(`interval`·`failureThreshold`·`updateCheck`), `timeZone`, `features`(예: `["config-api"]`). 콘솔은 버전 비교 대신 `features` 를 본다 — 설정 API 가 없는 런처면 설정 탭을 보기 전용으로 두고 "런처를 올리면 고칠 수 있습니다"를 보인다.

**콘솔 내부 구조**

```
console/src/main/java/com/applauncher/console/
  ConsoleApplication.java
  launcher/   LauncherApi        관리 API 클라이언트 — JDK HttpClient, 연결·읽기 3초(확인 35초, 적용 40초 — §9.5 LauncherClient 와 같은 값),
                                 토큰은 launcher.token 에서 읽고 401 이면 한 번 다시 읽는다, GET /apps · /launcher 짧은 캐시
              LauncherError      {code, message} → 메시지 키
              model/*            AppSummary · AppDetail · UpdateStatus · ConfigView … (record, Jackson — 모르는 필드는 무시)
  security/   NetworkGate        ① 허용 범위 · 프록시 헤더 · Host (서블릿 필터, 맨 앞)
              SecurityConfig     ② CSRF · Origin 확인 · 인증 없음(모든 요청 허용 — 거르는 것은 NetworkGate) · 응답 헤더(CSP 등) ·
                                 토큰이 맞지 않는 htmx 요청의 HX-Refresh
              Locality           ③ 요청이 런처 PC(루프백)에서 왔는가 · console.local-edit
  web/        DashboardController · AppController(탭) · ActionController(수명주기·업데이트·승인) ·
              ConfigController(폼·검사·미리보기·저장) · LauncherController · HtmxSupport(HX-Request · Vary · HX-Trigger 토스트)
  config/     KeyCatalog         키 → 무리 · 입력 종류 · 🔒 여부 (화면용 — 기본값·검증은 런처)
console/src/main/resources/
  templates/layout/base.html
  templates/dashboard.html · app/{overview,update,config,logs,approve}.html · launcher.html · error.html
  templates/fragments/{app-rows,summary,status-header,toast,modal-confirm,modal-config-diff}.html
  static/js/app.js · static/css/app.css
  messages_ko.properties         상태 이름 · 키 설명 · 런처 오류 코드 문장
```

- 탭 화면 파일 하나가 전체 페이지(레이아웃 decorate)와 탭 조각(`th:fragment="tab"`)을 함께 갖는다 — 같은 마크업을 두 번 쓰지 않는다.
- 탭 이름은 enum 으로 받고 뷰 이름은 코드의 상수뿐이다(아래 "보안 정리").

**보안 정리** (접근 제어 세 겹 말고)

- **출력은 모두 이스케이프한다.** 런처·앱·GitHub 에서 온 글자(상태 사유, `waitReason`, 릴리즈 노트, 로그, 상태 확인 오류, 설정 값)는 `th:text` 로만 넣는다. 템플릿에 `th:utext` 를 쓰지 않는다(시험이 템플릿을 훑어 확인한다). 릴리즈 노트는 마크다운을 해석하지 않고 글자 그대로(`white-space: pre-wrap`).
- **뷰 이름에 요청 값을 섞지 않는다.** Thymeleaf 는 뷰 이름 안의 전처리 식(`__${…}__`)을 실행하므로, 요청 값(탭 이름 등)으로 뷰 이름을 만들면 서버에서 식이 실행될 수 있다. 탭은 enum, 뷰 이름은 상수.
- **CSP**: `default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data:; font-src 'self'; connect-src 'self'; form-action 'self'; frame-ancestors 'none'; base-uri 'none'`(`img-src data:` 는 Bootstrap 의 CSS 안 SVG 때문). 인라인 `<script>`·`style=`·`hx-on` 을 쓰지 않는다. CSP 가 eval 을 막고, htmx 의 `includeIndicatorCSS=false` 대신 표시기 CSS 를 `app.css` 에 둔다.
- **브라우저에 남기지 않는다**: htmx 4 는 기본적으로 페이지를 localStorage 에 캐시하지 않고, HTML 은 `Cache-Control: no-store`.
- **관리 토큰은 콘솔 서버 메모리에만** 둔다 — 템플릿·응답·로그에 싣지 않고, 브라우저는 런처를 직접 부르지 않는다(§10.1.1 의 앱 토큰 규칙과 같다).
- 상태를 바꾸는 요청은 POST + CSRF 만. GET 은 아무것도 바꾸지 않는다.
- `env.*` 값은 LAN 응답에 **싣지 않는다**(`●●●●` 로 바꿔 보낸다 — CSS 로 가리는 것이 아니다). 원문 보기도 같다.
- 응답 헤더: `X-Frame-Options: DENY`, `Referrer-Policy: no-referrer`, `X-Content-Type-Options: nosniff`.
- 콘솔 로그: 모든 쓰기 작업(어느 주소 · 무엇)과 ①·② 에서 거절한 요청. 로그인이 없으므로 "누가"는 접속 주소뿐이다. 런처에는 `X-Launcher-Actor` 로 넘겨 런처 로그에도 남는다.

**한계**

- 로그인이 없다 — 같은 서브넷의 누구나 앱을 멈추고 켜고 업데이트를 적용할 수 있고, 누가 했는지는 접속 주소로만 안다(③ 의 "받아들인 위험").
- 런처 PC 에 다른 사람도 로그인하는 경우 그 사람도 실행 키를 고칠 수 있다 — `console.local-edit=false` 로 막는다(③).
- 콘솔은 런처 하나만 본다. 콘솔이 멈추면 화면이 없다 — 런처 PC 의 CLI 로 다시 켠다.
- 설정 API 로 바꾼 것만 바로 반영된다. 파일을 직접 고치면 지금처럼 런처를 재시작해야 한다(§4.3).
- 원격 앱의 로그는 볼 수 없다(런처가 그 PC 의 파일을 읽지 못한다).

**구현 순서**

1. 런처: 설정 API(`GET`·`PUT`·`dryRun`) · 앱 하나 다시 읽기 · `restartNeeded` · `GET /apps`·`/launcher` 필드. — **구현 (2026-12-17)**
2. 콘솔 뼈대: 모듈 · 접근 제어 세 겹 · 레이아웃 · `LauncherApi` · 대시보드 · 상세 개요·로그 · 수명주기 작업. — **구현 (2026-12-17)**
   - 아직 없는 것: 대시보드의 검색 칸, 런처 정보 화면 `/launcher`, 실행 설정·승인의 런처 PC 판정을 쓰는 화면(③ 의 `Locality` 는 있고, 쓰는 곳은 승인·설정 탭).
   - 구현에서 정한 것: `HX-Trigger` 의 한국어는 JSON 유니코드 이스케이프로 싣는다(HTTP 헤더는 ISO-8859-1). 템플릿의 `th:hx-*` 는 Thymeleaf 3.1 의 제한 모드로 계산되어 빈 참조(`@fmt`)와 `param` 이라는 이름을 쓸 수 없다 — 폴링 주기 같은 값은 컨트롤러가 모델로 준다. 표 안의 ⋮ 메뉴는 표의 가로 스크롤에 잘리지 않게 Popper `fixed` 로 띄우고, 메뉴·모달이 열려 있으면 폴링 요청과 교체를 멈춘다. 모달을 여는 버튼은 `hx-swap="innerHTML"` 을 적는다(폴링 영역의 `outerHTML` 이 물려 내려오므로).
3. 콘솔: 업데이트 탭 · 승인 탭. — **구현 (2026-12-17)**
   - 승인 탭은 승인 대기 앱에만 보인다(주소로 열면 "승인됨"·"원격 앱" 을 보인다). LAN 의 승인 요청은 런처에 보내지 않고 `403` + 응답 헤더 `X-Console-Code: launcher-pc-only` + 토스트(htmx 는 `HX-Trigger` 를 상태 코드보다 먼저 처리한다).
   - 폴링 영역 안의 버튼이 요청 중이면(업데이트 확인은 35초까지) 폴링 요청과 교체를 미룬다 — 바꾸면 그 버튼이 사라져 결과 알림이 문서에 닿지 않는다. 미룬 폴링은 요청이 끝나면 바로 한 번 한다. 요청 표시기는 바로 안쪽만 켠다(폴링 영역 전체의 `htmx-request` 가 안의 표시기를 켜지 않게).
4. 콘솔: 설정 탭. — **구현 (2026-12-17)**
   - 모든 칸은 "비우면 기본값"이다 — 켜고 끄기·정해진 값도 고르기 칸에 "기본값"이 있다(파일에 없는 키와 기본값과 같은 값을 적은 키를 구분해 보인다). 폼에 칸이 없으면(막힌 칸은 브라우저가 보내지 않는다) 그대로, 비었으면 그 줄을 지운다, 파일의 값과 다르면 그 값.
   - 환경변수는 따로 무리(🔒)로 보이고 런처 PC 에서 새 변수를 더할 수 있다. 런처가 모르는 키는 "기타" 무리에서 보이기만 하고 [파일에서 지우기]만 된다(LAN 에서도 — 실행과 관계없다).
   - 저장 모달은 검사를 통과한 변경을 숨은 칸으로 실어 보낸다 — 저장은 그 변경을 그대로 쓰고, 그 사이 파일이 바뀌었으면 런처가 `409 config-changed`.
   - LAN 에서 🔒 키를 보내 오면 검사(dryRun)든 저장이든 런처에 보내지 않는다 — 검사는 그 칸에 "런처 PC 에서만", 저장은 `403 launcher-pc-only`.
   - 모달이 열려 있는 동안 멈췄던 폴링은 모달이 닫히면 바로 한 번 한다(저장 뒤 상태 머리의 "재시작 필요"가 곧바로 바뀐다).
5. 배포: 릴리즈에 콘솔 jar · `--install` 의 `apps/console.properties` 초안 · `docs/INSTALLATION.md` 에 콘솔 절. — **구현 (2026-12-17)**
   - 콘솔 jar 루트의 build-info(위 "배치·실행"), 설치 ZIP 은 새 `dist` 모듈이 만들고(`dist/target/app-launcher-<v>-install.zip`), 릴리즈는 콘솔 jar 와 `.sha256` 을 더해 일곱 파일이다. 릴리즈 스크립트는 콘솔 jar 의 `Implementation-Version`·루트 `build.version`·`Start-Class` 와, ZIP 안의 콘솔 jar 가 릴리즈 파일과 같은지 검증한다. pom 은 다섯(`dist/pom.xml` 의 parent 추가).
   - 확인: 릴리즈 빌드의 ZIP 을 빈 폴더에 풀어 `--install` → `--validate` → `--run` 하면 콘솔이 0.2.0 으로 뜨고, 같은 방식으로 만든 0.2.1 의 콘솔 jar + `.sha256` 으로 폴더 소스 업데이트(체크섬·build-info 검증 포함)가 된다.

### 9.8 앱 생명주기 알림 (시작·종료·생존)

> 상태: 구현 (2026-12-17) — 구현 순서 1·2·3 과 런처 접속 버튼(9.8.7). 구현에서 정한 것은 이 절 끝의 「구현:」.

**목적**: 연동 라이브러리(§9.5)를 넣은 앱이 시작·종료를 런처에 알려, 런처가 앱의 상태를 더 빨리, 더 바르게 알게 한다. 알림은 앱에 영향이 없도록 백그라운드에서 보내고, 실패해도 앱은 그대로 돈다.

**지금의 관계** (이 절 이전)

```
 런처 → 앱                                            앱 → 런처
 ─────────────────────────────────────────            ──────────────────────────────────────────
 프로세스 감시  같은 PC: 감독 루프 tick 마다 isAlive      자동 등록  POST /register (§9.6)
 상태 확인      GET health.url (200 = 정상, §6)                  런처 밖에서 뜬 앱만, 준비 직후
 정지 확인      GET stop-check (업데이트 전, §7.3)               런처가 없으면 간격을 늘리며 5회까지
 정상 종료      POST shutdown (앱 토큰, §5.3)          앱용 API   업데이트 조회·확인·적용·취소·재시작 (§9.3)
 다시 붙기      런처 재시작 때 pid + 시작 시각 (§5.4)              앱이 필요할 때만
 환경변수       LAUNCHER_APP_TOKEN · LAUNCHER_API_URL 등
```

| 사건 | 런처가 띄운 앱 | 같은 PC 자동 등록 앱 | 다른 PC 원격 앱 |
|---|---|---|---|
| 앱 시작 | 런처가 띄우니 안다 | 등록 요청으로 안다 | 등록 요청으로 안다 |
| 앱이 먼저, 런처가 나중에 뜸 | 띄운 앱이면 pid 로 다시 붙는다(§5.4) | 앱의 등록 재시도로 붙는다(약 15분 안) | 같다 |
| 앱이 **스스로** 정상 종료 | 종료 코드 0 → `STOPPED`. 단 다시 붙은 프로세스는 코드를 몰라 **크래시로 세고 재시작** | 곧바로 알지만 크래시와 구분하지 못한다 → `OFFLINE` | 연속 무응답까지 **최대 약 30분**(10분 × 3회) → `OFFLINE` |
| 크래시 | 곧바로 → 재시작 | 곧바로 → `OFFLINE` | 최대 약 30분 |
| 살아 있지만 무응답 | 10초 × 3회 → 재시작 | 10분 × 3회 → `OFFLINE` | 같다 |

**빈 곳**

- **G1** 원격 앱의 종료를 늦게 안다 — 프로세스를 볼 수 없어 상태 확인 실패가 쌓일 때까지 기다린다.
- **G2** "스스로 정상 종료"와 "죽음"을 구분하지 못한다 — 다시 붙은 프로세스와 원격 앱은 종료 코드를 모른다. 사람이 일부러 끈 앱을 런처가 다시 띄우거나(사람이 쓴 설정 앱) 장애로 보인다.
- **G3** `OFFLINE` 은 앱이 새로 시작해야만 풀린다 — 잠깐 무응답이었을 뿐 살아 있는 앱은 등록을 다시 보내지 않고, 같은 PC 에서 다시 보내도 `409 already-running` 이다. 관리자가 `start` 할 때까지 감시 밖에 남는다.
- **G4** 등록은 첫 답에서 멈춘다 — 런처가 나중에 그 앱을 잃어도(설정 파일 삭제 뒤 재시작, 런처 home 재설치) 앱은 다시 알리지 않는다.
- **G5** 사람이 쓴 설정 앱(`origin=config`)을 런처 밖에서 먼저 띄우면 등록은 `200 known`(감시 안 함)이고, 런처가 기동하며 같은 앱을 또 띄워 포트 충돌 → 크래시 → `FAILED` 가 된다.

**원칙**

- **알림은 힌트, 판정은 런처.** 런처는 알림을 받으면 그 자리에서 프로세스 생존·상태 확인으로 확인하고, 그 결과로만 상태를 바꾼다. 알림이 빠져도(강제 종료·정전·네트워크) 지금의 감시가 그대로 받치고, 토큰을 가진 쪽이 거짓 알림을 보내도 할 수 있는 것은 "확인 한 번 앞당기기"와 아래 종료 예고 시간 동안 무응답을 세지 않는 것뿐이다.
- **새 상태를 만들지 않는다** — 상태기계(§5.1)는 그대로, 판정 경로와 사유만 더한다.
- **앱에 영향 없음** — 아래 "라이브러리 규칙".
- 계약은 필드·값 추가만(§9.5 호환). 옛 라이브러리 + 새 런처, 새 라이브러리 + 옛 런처 모두 지금처럼 동작한다.

**API** — `POST /apps/{id}/lifecycle` (그 앱의 앱 토큰. 원격 앱의 조회 전용 토큰도 이 경로는 받는다)

```json
{ "event": "stopping", "pid": 12345, "reason": "context-closed" }
```

| 필드 | 뜻 |
|---|---|
| `event` | `stopping`(종료 예고) \| `alive`(생존). 모르는 값은 `400 bad-event` — 앱은 그 값을 다시 보내지 않는다 |
| `pid` | 이 프로세스의 pid. 같은 PC 의 앱은 필수 — 런처가 띄운 앱의 토큰은 프로세스가 바뀌어도 그대로라(§9.3), 지난 프로세스의 늦은 알림을 새 프로세스에 잘못 걸지 않게 한다. 원격 앱은 보내지 않는다(다시 알림마다 토큰이 새로 나와 토큰이 곧 그 프로세스다) |
| `reason` | 보이기용 짧은 글(200자 상한). 예: `context-closed`, `shutdown-hook` |

| 응답 | 뜻 | 앱이 할 일 |
|---|---|---|
| `202 accepted` | `stopping` 을 받았다 — 확인은 런처가 한다 | 없음 |
| `202 ignored` | 받았지만 할 일이 없다 — 런처가 그 앱을 멈추는 중·업데이트 중이거나 감시하지 않는 상태 | 없음 |
| `200 monitored` / `200 not-monitored` | `alive` 를 받았다. 감시 중 / 감시하지 않음(`STOPPED` 등 — 사람의 뜻이라 바꾸지 않는다) | 없음 |
| `202 checking` | `alive` 를 받았고 감시를 멈춘(`OFFLINE`) 앱이다 — 런처가 상태 확인을 한 번 하고, 답하면 감시를 다시 시작한다 | 없음 |
| `409 pid-mismatch` | 런처가 아는 이 앱의 프로세스가 아니다 — 무시했다 | 로그 한 번 |
| `401` | 런처가 이 토큰을 모른다(토큰 교체, 앱을 잃음) | 스스로 등록한 앱이면 등록을 다시 한다(G4, 아래). 런처가 띄운 앱이면 로그 한 번, 알림을 그만둔다 |
| `404` | 이 경로가 없는 옛 런처 | 알림을 그만둔다 |
| `400 bad-event` (`alive`) | `alive` 를 모르는 런처(구현 순서 1 까지) | 생존 알림을 그만둔다 |

#### 9.8.1 종료 예고 `stopping` — G1, G2

**앱 쪽**
- 보내는 때: Spring 앱은 `ContextClosedEvent`(컨텍스트를 닫기 시작할 때 — 웹 서버의 정상 종료보다 앞). Spring 이 없는 앱은 `LauncherLifecycle.install()` 이 거는 JVM 종료 hook. 둘 다 사람이 창을 닫거나 Ctrl+C·SIGTERM·`System.exit` 로 끝날 때 돈다. 강제 종료(`kill -9`, 작업 관리자)·정전에는 돌지 않는다 — 그때는 지금의 감시가 잡는다.
- 보내지 않는 때:
  - 준비(`ApplicationReadyEvent`) 전 — 기동 실패는 크래시다.
  - 런처가 종료를 요청했다(§7.6 종료 요청 — 런처가 이미 안다. `LauncherShutdownRequestedEvent` 와 같은 표시).
  - 앱 토큰이 없다(런처로 실행되지 않음·등록 안 됨).
- 한 번만, 다시 하지 않는다. 별도 스레드에서 보내고 종료 스레드는 **최대 2초**만 기다린다 — 앱 종료를 2초 넘게 늦추지 않는다.

**런처 쪽** — 런처가 그 앱을 멈추는 중(`stop`·`restart`·업데이트·앱이 요청한 재시작)이면 받기만 하고(202) 아무것도 하지 않는다. 그 밖에는:

| 앱 | 런처가 하는 일 |
|---|---|
| 같은 PC (런처가 띄움·다시 붙음·자동 등록) | `pid` 가 지금 프로세스면 **종료 예고**를 기록하고 사유에 남긴다. 예고 뒤 `shutdown.timeout`(기본 30초) 동안은 상태 확인 실패를 세지 않는다. 그 안에 프로세스가 끝나면 아래 "스스로 종료"로 판정한다. 끝나지 않으면 예고를 버리고(로그 한 줄) 지금 규칙으로 돌아간다 |
| 원격 | 예고 뒤 2초 간격으로 상태 확인을 묻는다(`shutdown.timeout` 동안). **첫 실패**에서 "스스로 종료"로 판정한다 — 약 30분 → 수 초. 시간 안에 계속 답하면 예고를 버린다 |

**"스스로 종료" 판정** — 알림받은 종료는 **종료 코드 0 과 같게** 다룬다(§5.1 `STOPPED` 의 "종료 코드 0").
- `STOPPED`(사유 "the app shut itself down"), 크래시 횟수에 넣지 않는다. 사람이 쓴 설정 앱·자동 등록 앱·원격 앱 모두 같다.
  - 자동 등록 앱·원격 앱은 그 뒤 앱이 다시 실행되면 등록 요청으로 다시 붙는다(§9.6 판정 — 프로세스가 없으므로 `adopted`). `OFFLINE` 이 아니라 `STOPPED` 인 것은 사람이 일부러 끈 것과 장애를 화면에서 구분하기 위해서다.
  - 런처가 재시작돼도 `desired=stopped` 로 남아 띄우지 않는다(§5.4 구현).
- `restart.on-clean-exit=true` 인 앱은 지금처럼 다시 띄운다 — 다시 띄워야 하는 앱은 이 값으로 둔다.
- **종료 코드를 알면 종료 코드가 이긴다.** 런처가 띄운 자식이 0 이 아닌 코드로 끝나면 예고가 있어도 크래시다. 코드를 모를 때(다시 붙은 프로세스·원격)만 예고를 믿는다 — 그래서 `System.exit(1)` 로 끝난 그런 앱도 정상 종료로 보인다(받아들인 한계, 아래).

#### 9.8.2 시작 — 새 알림 없이 지금 것을 보강 (G5)

- **런처 밖에서 뜬 앱**: 지금의 등록 요청(§9.6)이 곧 시작 알림이다. 런처가 앱보다 늦게 뜨는 경우는 등록 재시도(1·2·4·8분, 5회, 약 15분 — §9.6 "앱 쪽")가 덮는다. 그보다 늦게 뜬 런처에는 앱이 알리지 않는다 — 런처 없이 실행되는 앱이 계속 시도하지 않게 하려는 것이다.
- **런처가 띄운 앱**: 런처가 이미 알고, 시작 대기 중에는 1초 간격으로 상태를 묻는다(§6). 시작 알림을 따로 두지 않는다.
- **G5 는 런처 쪽에서 고친다** (라이브러리와 무관) — **구현 (2026-12-17)**:
  1. **띄우기 전 점유 확인** — 런처 기동(`start.on-launcher-start`)과 `start`(`STOPPED`·`FAILED`·`OFFLINE` 에서)로 프로세스를 새로 띄우기 직전, `health.url` 이 있으면 한 번 묻는다. 답하면(200) 띄우지 않고 `OFFLINE`(사유 "already answering on health.url - started outside the launcher?")으로 둔다. `start` 요청이면 `409 already-answering`. 크래시 뒤 재시작·업데이트는 지금 그대로다(묻지 않는다).
  2. **사람이 쓴 설정 앱도 등록으로 붙는다** — 지금은 `200 known` 으로 끝난다. 같은 PC 요청이고, 그 앱의 프로세스가 없고, `home` 과 런처가 띄울 jar 가 요청과 같고, `enabled=true` 면 자동 등록 앱의 다시 알림과 같게 붙는다(`200 adopted`, 앱 토큰을 새로 만든다). 붙기만 하고 새로 실행하는 것이 없으므로 승인 경계(§9.6)는 바뀌지 않는다. 다르면 지금처럼 `known`.
  - 둘을 합치면: 사람이 앱을 먼저 띄움 → 런처가 뜨며 1 에서 띄우지 않음(`OFFLINE`) → 앱의 등록 재시도가 2 로 붙음 → `RUNNING`.

#### 9.8.3 생존 알림 `alive` — G3, G4 — **구현 (2026-12-17)**

- 토큰이 있는 앱이 `app-launcher.lifecycle.alive-interval`(기본 5분, ±20% 흩뜨림)마다 보낸다.
- 런처: 감시 중이면 아무것도 하지 않는다(상태 확인 결과를 대신하지 않는다, `200 monitored`). `OFFLINE` 이면 — 같은 PC 는 `pid` 가 런처가 쥔 프로세스이고 살아 있을 때 — **곧바로 상태 확인을 한 번** 하고(`202 checking`, 루프 밖에서), 답하면 감시를 다시 시작한다(`STARTING` → `RUNNING`), 답하지 않으면 그대로 `OFFLINE`. `STOPPED` 는 사람의 뜻이므로 바꾸지 않는다(`200 not-monitored`).
- 앱: `401` 을 받으면 — 스스로 등록한 앱이면 등록을 처음부터 다시 한다(재시도 규칙 §9.6 그대로, 5회). 런처가 띄운 앱은 로그 한 번 남기고 그만둔다.

#### 9.8.4 런처 쪽에 더할 것

- `POST /apps/{id}/lifecycle` (위 API).
- **환경변수 `LAUNCHER_LIFECYCLE_URL`** — 앱 토큰을 넘기는 모든 앱에 런처 주소를 넘긴다. 지금 `LAUNCHER_API_URL` 은 앱용 API 를 쓰는 앱에만 가서(§5.2), 정상 종료만 쓰는 앱은 어디로 알릴지 모른다. `LAUNCHER_API_URL` 을 모든 앱에 넘기지 않는 이유: 라이브러리의 `LauncherClient` 가 그 값이 있으면 앱용 API 를 쓸 수 있는 것으로 보고(`Mode.OK`) 업데이트 카드를 그리는데, 앱용 API 가 꺼진 앱에서는 거절만 받는다 — 옛 라이브러리도 그렇게 된다. 라이브러리는 `LAUNCHER_API_URL`, 없으면 `LAUNCHER_LIFECYCLE_URL` 로 알린다. 스스로 등록한 앱은 등록 요청을 보낸 주소로 알린다.
- 종료 예고 상태(프로세스 · 시각)는 메모리에만 둔다 — 런처가 그 사이 재시작되면 버린다(지금 규칙으로 돌아간다).
- 보이기: 상태 사유("the app announced its shutdown", "stopped by the app")와 `GET /apps/{id}` 의 `lastLifecycle`(사건 · 시각 · 사유). 웹 관리 화면(§9.7)은 이것으로 "앱이 스스로 종료"를 크래시와 구분해 보인다.

#### 9.8.5 라이브러리 규칙 — 서비스 앱에 영향이 없게

- 데몬 스레드 하나(`app-launcher-lifecycle`)에서만 보낸다. 요청 처리 스레드와 기동 경로에서는 보내지 않는다.
- 연결 300ms, 전체 2초. 실패는 삼키고, 실패 로그는 처음 한 번만 남긴다.
- 설정 (`app-launcher.lifecycle.*`, 환경변수 `APP_LAUNCHER_LIFECYCLE`):

  ```properties
  app-launcher.lifecycle.enabled=true        # false 면 종료 예고·생존 알림을 보내지 않는다 (등록은 app-launcher.register.*)
  app-launcher.lifecycle.alive-interval=5m   # 생존 알림 간격(±20%). 0 이면 보내지 않는다
  ```
- Spring 이 없는 앱: `LauncherLifecycle.install(settings)` 한 번 — 종료 hook 과 생존 알림 스레드를 건다.

#### 9.8.6 고르지 않은 안

| 안 | 이유 |
|---|---|
| 알림만으로 상태 바꾸기 | 알림이 빠지거나 거짓이면 상태가 틀어진다 |
| 상시 연결(WebSocket·long-poll·SSE) | 런처의 의존성 0 원칙과 맞지 않고, 앱에 스레드와 재연결 처리가 는다 |
| 종료 예고의 재시도·대기열 | 앱 종료를 늦춘다 |
| 런처가 앱에 먼저 물어 시작 확인(push) | 런처가 모르는 앱에는 보낼 수 없다 |
| 런처를 못 찾으면 끝없이 등록 재시도 | 런처 없이 실행되는 앱이 계속 연결을 시도한다 — 5회로 끊는다(§9.6) |
| `LAUNCHER_API_URL` 을 모든 앱에 | 위 9.8.4 — 앱용 API 가 꺼진 앱의 업데이트 카드가 오류로 보인다 |
| 등록 전에 기본 정보(id 등)만 보내 등록 여부를 먼저 묻기 | 런처는 다시 붙기에도 id·home·jar·pid·version 이 필요하고 새 등록은 실행 정보 전부가 필요하다 — 얻는 것 없이 왕복만 는다. 두 요청 사이에 상태가 바뀔 수 있고, 토큰 없는 "등록돼 있나?" 조회는 서브넷의 누구에게나 앱 목록을 알려 준다(9.8.7) |

#### 9.8.7 런처 접속 버튼 — 앱 화면에서 지금 다시 등록

> 상태: 구현 (2026-12-17).

**왜**: 등록 재시도는 약 15분(5회)에서 그만둔다(§9.6). 그보다 늦게 뜬 런처, 또는 거절(`id-taken`·`jar-mismatch`·`already-running` 등)의 원인을 고친 뒤에 앱을 재시작하지 않고 붙일 수단이 필요하다. 업데이트 카드의 [지금 확인]처럼 앱의 관리 화면에 [런처 접속] 버튼을 둔다.

**무엇을 보내나**: 자동 등록과 **같은 등록 요청 하나**(`POST /register`, 본문 전부)다. 새 API 도 "먼저 묻기" 단계도 없다(9.8.6). 런처의 판정 표(§9.6)가 그대로 답한다 — 이미 감시 중인 같은 PC 앱은 `409 already-running`, 처음이면 `201 registered`, 프로세스를 잃었던 앱은 `200 adopted`.

**라이브러리 — `LauncherConnection`** (JDK 전용, Spring 은 빈으로 준다)

| 상태 | 뜻 | 버튼 |
|---|---|---|
| `NOT_READY` | 앱이 아직 준비되지 않았다(준비되면 자동 등록이 시작된다) | 끔 |
| `MANAGED` | 런처가 띄운 앱 — 이미 등록돼 있다 | 끔 |
| `OFF` | 자동 등록을 하지 않는다(꺼짐, `java -jar` 아님, 범위 밖 주소 등) — 사유 | 끔 |
| `CONNECTING` | 묻는 중이거나 다음 재시도를 기다린다(다음 시각) | 켬 — 기다리지 않고 지금 묻는다 |
| `CONNECTED` | 런처가 이 프로세스를 감시한다(토큰을 받았다) | 끔 |
| `KNOWN` | 런처가 이 id 를 알지만 이 프로세스는 감시하지 않는다(사람이 쓴 설정 · `enabled=false`) | 켬 |
| `REFUSED` | 런처가 거절했다 — 런처의 `code`·`message` | 켬 — 원인을 고친 뒤 |
| `NO_LAUNCHER` | 정해진 횟수 동안 답이 없어 그만뒀다 | 켬 — 런처를 띄운 뒤 |

- `status()` — 위 상태와 사유·런처 주소·보낸 횟수·마지막/다음 시각. `canConnect()` 가 버튼을 켤지.
- `connect(wait)` — 한 번 바로 묻는다. 재시도를 기다리는 중이면 기다림을 끊고 지금 묻는다(남은 재시도는 이어진다). 끝난 상태(그만둠·거절·known)면 한 번만 묻는다 — 다시 5회 재시도를 시작하지 않는다(버튼은 사람이 다시 누른다). 버튼이 끌 상태면 아무것도 하지 않는다. 결과를 `wait` 만큼 기다리고, 넘으면 `CONNECTING` 으로 돌아온다(런처가 파일을 쓰는 동안 — 결과는 `status()`).
- 등록 요청은 이 객체의 스레드 하나에서만 보낸다 — 여러 번 눌러도 요청이 겹치지 않는다. 받아들여지면 자동 등록과 같이 토큰을 엔드포인트 보호·`LauncherClient`·종료 예고에 넘긴다.
- 런처의 새 등록 상한(1분에 5개, `429`)은 그대로 — 받아들여진 뒤에는 버튼이 꺼지므로 같은 앱이 상한을 쓰지 않는다.

**앱 쪽** (§10.1.1 의 업데이트 카드 규칙과 같다)
- 버튼과 상태 표시는 앱의 관리 화면이 만든다 — 라이브러리는 화면을 두지 않는다(§9.5).
- 관리자 전용 + CSRF. 브라우저는 앱 서버를 부르고, 앱 서버가 `LauncherConnection` 을 부른다 — 토큰은 응답에 싣지 않는다.
- 요청 제한 시간은 `wait` 보다 길게. 권장 `wait` 는 10초(연결 실패는 3초 안에 끝난다).

**한계**
- 종료 코드를 모르는 앱(다시 붙은 프로세스·원격)은 `System.exit(1)` 같은 비정상 종료도 종료 hook 이 돌면 "스스로 종료"(`STOPPED`)로 보인다. 다시 띄우지 않으므로 장애를 놓칠 수 있다 — 앱의 로그로 확인한다.
- 런처가 약 15분보다 늦게 뜨면 런처 밖에서 뜬 앱은 등록되지 않는다 — 앱 화면의 [런처 접속](9.8.7)을 누르거나 앱을 다시 시작한다.
- 생존 알림은 앱의 HTTP 가 막혀도 보낼 수 있으므로, 감시 재개는 런처의 상태 확인이 통과할 때만 한다.

**구현 순서**

1. 종료 예고 + `LAUNCHER_LIFECYCLE_URL` (G1, G2) · 등록 재시도 1·2·4·8분 5회(§9.6). — **구현 (2026-12-17)**
   - 런처 접속 버튼(9.8.7) — **구현 (2026-12-17)**. 연동 라이브러리만 바뀐다(런처는 그대로).
2. 띄우기 전 점유 확인 + 사람이 쓴 설정 앱의 등록 붙기 (G5). — **구현 (2026-12-17)**
3. 생존 알림 (G3, G4). — **구현 (2026-12-17)**

> 구현 (2026-12-17, 순서 1):
> - 런처: `Supervisor.stoppingNotice` 가 예고를 대상(프로세스, 원격이면 감시 회차)과 함께 메모리에 둔다. 대상이 바뀌거나 `shutdown.timeout` 이 지나면 버리고 사유를 되돌린다. 예고를 받은 같은 PC 앱은 그동안 상태 확인 실패를 세지 않고 시작 대기 시간 초과도 보지 않는다(확인은 `min(2초, health.interval)` 간격). 원격 앱은 곧바로, 이어서 같은 간격으로 묻고 첫 실패에서 `STOPPED`.
> - "스스로 종료" 판정은 `OFFLINE` 에 남겨 둔(답하지 않던) 프로세스에도 쓴다 — 예고 뒤 끝나면 `STOPPED`. 예고가 없으면 지금처럼 놓기만 한다.
> - 루프가 다른 일(정상 종료 대기 등)로 1초 안에 처리하지 못하면 `202 accepted`("queued")로 먼저 답한다 — 일은 루프에 남는다. 그 사이 런처가 프로세스를 멈췄으면 `ignored` 가 된다.
> - 순서 1 만 구현한 런처는 `alive` 를 모른다(`400 bad-event` — 라이브러리는 생존 알림을 그만둔다). `GET /launcher` 의 `features` 에 `lifecycle`, `GET /apps/{id}` 에 `lastLifecycle`(종료 예고의 사건·시각·pid·사유).
> - 라이브러리: `LauncherLifecycle`(JDK 전용 — 보내기·한 번만·최대 2초)과 `LauncherLifecycleNotifier`(Spring — 이 컨텍스트의 `ApplicationReadyEvent` · `ContextClosedEvent` · `LauncherShutdownRequestedEvent`). 런처 주소의 호스트가 루프백·이 PC·같은 서브넷이 아니면 토큰을 싣지 않는다. Spring 이 없는 앱은 `install()`(JVM 종료 hook).
> - 런처 재시작으로 다시 붙은 앱은 기동 때 받은 `LAUNCHER_LIFECYCLE_URL` 로 알린다 — 런처의 `api.port` 가 바뀌면 그 앱의 예고는 닿지 않는다(다음 기동부터 맞다).

> 구현 (2026-12-17, 순서 2):
> - 점유 확인은 `health.url` 에 한 번, 제한 `min(2초, health.timeout)`. 200 만 "이미 돈다"로 본다 — 다른 상태 코드(프록시의 502 등)는 띄운다. 아무것도 없으면 연결 거절로 곧바로 끝나 평소 시작이 늦어지지 않는다.
> - 묻는 때는 `doStart` 로 시작한 뒤의 첫 띄우기뿐이다(선행 앱을 기다린 뒤라도) — 관리자 `start`·`restart`, 런처 기동의 자동 시작, `start-all`, 선행 앱으로서 함께 시작, 끊긴 업데이트 뒤 이전 버전 다시 띄우기. 크래시 뒤 재시작과 선행 앱 때문의 재시작은 묻지 않는다.
> - 관리 요청의 `start` 는 API 스레드에서도 한 번 물어 `409 already-answering` 으로 바로 알린다(멈춰 있고 프로세스가 없을 때만). 런처 기동의 자동 시작은 앱마다 supervisor 루프가 묻는다 — 앱이 많아도 기동이 늦어지지 않게.
> - `OFFLINE` 이 된 사람이 쓴 설정 앱은 그 앱의 등록 요청으로 붙거나, 바깥 프로세스가 끝난 뒤 `start` 로 풀린다. 연동 라이브러리가 없는 앱은 등록하지 않으므로 바깥 프로세스가 끝날 때까지 `OFFLINE` 이다 — 런처는 그 프로세스를 감시하지 않는다.
> - 붙은 사람이 쓴 설정 앱은 그 뒤 설정대로다 — 런처가 띄운 것이 아니어서 종료 코드를 모르므로, 종료 예고(§9.8.1) 없이 끝나면 크래시로 보고 다시 띄운다(`on-down=restart`). 앱 토큰은 새로 만들어 파일에 쓴다(다음 기동부터 그 값).
> - 같은 PC 의 다른 계정이 그 앱의 id·home·jar 와 남의 pid 로 등록 요청을 보내 붙게 할 수 있는 것은 자동 등록 앱의 다시 알림과 같은 받아들인 위험이다(§9.6 보안 정리) — 붙기만 하고 새로 실행하는 것이 없다.

> 구현 (2026-12-17, 순서 3):
> - 런처: `Supervisor.aliveNotice` — 같은 PC 앱은 런처가 쥔 프로세스가 없거나 pid 가 다르면 `409 pid-mismatch`. `OFFLINE` 의 상태 확인은 가상 스레드에서 하고, 그 사이 상태나 프로세스가 바뀌었으면 결과를 버린다. 같은 확인을 겹쳐 하지 않는다(`checking`). `health.url` 이 없는 같은 PC 앱은 살아 있는 프로세스가 판정의 전부라 바로 감시를 다시 시작한다. 업데이트 중이면 `monitored`. `GET /apps/{id}` 에 `lastAliveAt`.
> - 라이브러리: `LauncherLifecycle` 이 준비 뒤, 런처 주소와 토큰이 생기면(런처가 띄운 앱은 곧바로, 스스로 등록한 앱은 등록 뒤) 데몬 스레드 `app-launcher-alive` 하나로 보낸다. 실패는 처음 한 번만 로그. 종료 예고를 보낸 뒤·런처가 종료를 요청한 뒤에는 보내지 않는다.
> - `401`: 등록으로 받은 토큰이면 `LauncherConnection.lost` — 연결된 상태에서 등록을 처음부터(5회 규칙) 다시 하고, 새 토큰을 받으면 생존 알림도 다시 시작한다. 런처가 띄운 앱(환경변수 토큰 — 관리자가 토큰을 교체했다)은 그만둔다.

---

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

**자동 등록으로** (§9.6)
1. 연동 라이브러리를 넣은 jar 를 런처가 도는 PC 에서 `java -jar` 로 한 번 실행한다 — 런처가 `apps/<id>.properties` 를 만들고 감시를 시작한다.
2. `launcher --ctl approve <id>` — 그 뒤로 런처가 시작·재시작할 수 있다.
3. (선택) 업데이트·자동 재시작·`env.*` 는 만든 파일을 고친 뒤 런처 재시작. 공개 GitHub 릴리즈가 있으면 1 에서 `APP_LAUNCHER_GITHUB_REPO` 를 주어 업데이트 설정까지 한 번에 만든다.

같은 서브넷의 다른 PC 에서 실행하면(`APP_LAUNCHER_HOST=<런처 PC 의 LAN IP>`, 런처는 그 주소에 열려 있고 `register.remote=true` 여야 한다) 승인 없이 원격 앱으로 등록되고, 런처는 감시와 정상 종료 요청만 한다.

---

## 11. 확장 계획

| 단계 | 내용 |
|---|---|
| **1단계 (MVP)** | §4~§9 전부: 여러 앱 감독, 다시 붙기, liveness, **선후 관계(depends-on)**, **업데이트 없는 실행 전용 앱**, github/folder 업데이트, 정지 확인, 데이터 백업·복원, trial/롤백, `cmd:` hook, 관리 API/CLI, **앱용 API(앱 범위 토큰)**, OS 서비스 예제 · RAG-Agent 의 업데이트 카드를 런처 API 로 전환 |
| **1단계 추가** (2026-12-16) | 앱 자동 등록 · 승인 · `on-down=pause` 감시(`OFFLINE`) · 런처 전체 감시 설정 `monitor.*` · 같은 서브넷 다른 PC 의 원격 앱(`run.type=remote`, 감시·종료 요청만) (§9.6). 2단계 "설정 다시 읽기" 중 **앱 추가**만 앞당긴다 |
| **1단계 추가** (설계 2026-12-17 · 런처 쪽 설정 API 구현) | 웹 관리 화면(`console` 모듈 — 앱 목록·상태·업데이트, 앱마다 설정 보기·고치기, 같은 서브넷만) · 설정 API · 앱 하나의 설정 다시 읽기 (§9.7). 2단계 "설정 다시 읽기" 중 **변경**을 앞당긴다 |
| **1단계 추가** (2026-12-17) | 앱 생명주기 알림 — 종료 예고·띄우기 전 점유 확인·사람이 쓴 설정 앱의 등록 붙기, 자동 등록 재시도 5회 제한, 앱 화면의 런처 접속 버튼, 생존 알림 (§9.6, §9.8) |
| 2단계 | 설정 다시 읽기(앱 **제거**, 파일을 직접 고친 변경을 런처 재시작 없이) · 알림(webhook/메일: 크래시 한도, 업데이트 결과) · 업데이트 시간대 제한 · 외부 대기 조건(런처 밖 서비스의 URL/포트가 열릴 때까지 기다리기) · 웹 화면에서 앱 추가·삭제 · 설정 변경 기록 보기·되돌리기 |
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

### 결정된 사항 (2026-12-16)

| 항목 | 결정 | 반영 위치 |
|---|---|---|
| 앱 자동 등록 | 연동 라이브러리가 앱 준비 직후 `POST /register` 로 같은 PC(또는 같은 서브넷의 PC)의 런처를 찾아(감지 = 등록 요청) 등록 정보가 없을 때만 등록한다. 접속 정보는 환경변수 `APP_LAUNCHER_HOST`·`APP_LAUNCHER_PORT`(기본 `127.0.0.1`·`7070`) | §9.6 |
| 등록 보안 | 같은 PC 또는 런처 PC 와 같은 서브넷에서 온 요청이면 인증 없이 등록한다(브라우저발·서브넷 밖 요청 거절, `register.enabled` 로 끔). 그 대신 런처가 그 앱의 프로세스를 새로 띄우는 일(시작·재시작·업데이트 적용)은 관리자 승인(`--ctl approve`) 뒤에만. 승인 전에는 감시·종료만 | §5.1, §9.1, §9.6 |
| 자동 등록 앱의 감시 | 주기는 런처 전체 설정(`monitor.*` — 상태 10분, 연속 3회, 업데이트 확인 1시간), 죽었을 때의 처리는 앱별 설정(`on-down`, 자동 등록 기본 `pause` → `OFFLINE`, 감시 중지 후 앱의 다시 알림을 기다림). 사람이 쓴 앱은 지금 그대로 | §4.1, §4.2, §5.1, §6, §9.6 |
| 자동 등록 때의 업데이트 | 처음에는 업데이트 설정을 만들지 않는다. `APP_LAUNCHER_GITHUB_REPO`(공개 저장소)를 준 앱만 첫 등록 때 만든다. 적용은 기본 수동, `APP_LAUNCHER_UPDATE_APPLY=auto` 면 자동 | §9.6 |
| 다른 PC 의 등록 | 내부망 = 런처 PC 의 네트워크 인터페이스와 **같은 서브넷**. 그곳의 앱은 원격 앱(`run.type=remote`)으로 등록해 감시(상태·업데이트 확인)와 정상 종료 요청만 한다 — 시작·재시작·업데이트 적용·강제 종료는 없다. `register.remote=true` 로 켜야 받는다(기본 꺼짐) | §4.1, §4.2, §4.3, §9.6 |
| 원격 앱의 토큰 | 준다, 조회 전용(`GET /apps/{id}/update`) — 앱 화면의 새 버전 알림용. TLS 없이 내부망을 지나는 것은 받아들인 위험 | §9.3, §9.6 |
| 런처 주소의 범위 (연동 라이브러리) | "루프백만" → "루프백, 이 PC 의 IP, 또는 같은 서브넷의 IP" — 런처를 LAN 주소에 묶은 PC 와 다른 PC 의 런처를 위해 | §9.5, §9.6 |

### 결정된 사항 (2026-12-17)

| 항목 | 결정 | 반영 위치 |
|---|---|---|
| 웹 관리 화면의 기술 | 서버 렌더링 — Thymeleaf + Layout Dialect + HTMX, Bootstrap 5 + Bootstrap Icons. JS 프레임워크 없음 | §2.1, §2.3, §9.7 |
| 웹 관리 화면의 내용 | 메인은 등록된 앱 목록과 상태·버전·업데이트 가능 여부. 목록에서 앱을 눌러 그 앱의 설정 보기·고치기 | §9.7 |
| 웹 관리 화면의 접속 범위 | 내부망(런처 PC 와 같은 망)에서만 | §9.7 ① |
| 웹 관리 화면의 자리 | 런처에 넣지 않고 런처가 감독·업데이트하는 별도 앱(`console` 모듈, Spring Boot). 런처의 의존성 0 을 지키고, LAN 에는 콘솔만 열린다 | §2.1, §2.3, §9.7 |
| 웹 관리 화면의 로그인 | 두지 않는다. 접속 범위(런처 PC 의 서브넷)가 곧 신뢰 범위다. 대신 Host 확인·CSRF 로 범위 안 브라우저를 빌린 요청을 막는다 | §9.7 ② |
| 자동 등록 재시도 | 런처를 못 찾으면 1·2·4·8분 뒤 다시, 처음 요청 포함 5회에서 그만둔다(약 15분). 런처 없이 실행되는 앱이 끝없이 시도하지 않게. `retry-interval`·`retry-attempts` 로 바꾼다 | §9.6, §9.8.2 |
| 런처 접속 버튼 | 앱 화면의 버튼으로 자동 등록을 지금 다시 한다(재시도를 그만둔 뒤·거절 원인을 고친 뒤). 등록 요청은 지금처럼 한 번에 다 보낸다 — 기본 정보만 먼저 보내 등록 여부를 묻는 단계는 두지 않는다 | §9.8.7 |
| 앱 생명주기 알림 | 종료는 앱이 미리 알린다(`stopping`, 최대 2초·재시도 없음). 시작은 새 알림 없이 등록 요청을 쓴다. 알림은 힌트, 판정은 런처의 확인. 알림받은 종료는 종료 코드 0 과 같게 `STOPPED` | §9.8 |
| 실행 설정·승인 | 런처 PC(루프백)의 브라우저에서만 — 내부망에서는 켜고 끄기·업데이트·감시 정책까지. 로그인이 없으므로 같은 서브넷이 런처 서비스 계정으로 명령을 실행하지 못하게 하는 장치다. 다른 사람도 로그인하는 런처 PC 는 `console.local-edit=false` 로 루프백에서도 막는다 | §9.7 ③ |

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
  - 자동 등록(§9.6 — `RegisterScenarioTest`, `PauseAndRemoteScenarioTest`, `RegistrationConfigTest`, 연동 라이브러리의 `RegistrationTest`): 처음 보는 id → 파일 생성·검증·붙기·`201` + 토큰 / 같은 id 다시(프로세스 없음) → 다시 알림·새 토큰 / 프로세스 있음·`home`·`jar` 불일치·업데이트 중 → 409 / 사람이 쓴 설정·`enabled=false` → `known` / `Origin` 헤더·JSON 아님·PC 밖 주소·`register.enabled=false`·분당 상한 거절 / 검증 실패면 파일이 남지 않음 / GitHub 등록이면 `versions/` 복사·`current.txt`, 버전을 모르면 업데이트 없이 + 경고
  - 승인: 승인 전 `start`·`restart`·적용(수동·자동)·앱 요청 재시작은 409, `stop`·감시·다시 알림은 됨 / `approve` 뒤 파일의 그 한 줄만 바뀌고 바로 반영
  - `on-down=pause`: 프로세스 종료 즉시 `OFFLINE` / 무응답 연속 3회 → `OFFLINE`, 프로세스는 그대로 / `OFFLINE` 동안 상태·업데이트 확인 없음 / 다시 알림·`start` 로 재개 / 런처 재시작 때 프로세스 없으면 `OFFLINE` / 사람이 쓴 앱은 영향 없음
  - 연동 라이브러리: `LAUNCHER_APP_TOKEN` 이 있으면 등록하지 않음 / `java -jar` 가 아니면 등록하지 않음(같은 PC 일 때만) / 런처 없음 → 간격 두고 재시도 / 응답 토큰으로 정지 확인·종료 요청 확인과 앱용 API 가 동작 / `APP_LAUNCHER_HOST` 가 서브넷 밖이면 등록하지 않음
  - 다른 PC(원격 앱): 같은 서브넷 주소에서 온 등록 → `run.type=remote` 파일·URL 호스트를 원격 주소로 / 서브넷 밖·`register.remote=false`(기본) → 403 / 무응답 3회 → `OFFLINE`, 다시 알림으로 재개(상태와 관계없이, `remote.host` 가 다르면 409) / `stop` 은 종료 요청만(실패면 502, 상태 그대로) / `start`·`restart`·적용 409 / 토큰은 `GET /update` 만 / 실행용 키를 적은 원격 앱 설정은 `CONFIG_ERROR` / 앱 쪽 guard 가 등록한 런처 주소의 요청을 받음
- **설정 검증 단위**: 순환·없는 id·자기 참조가 관련 앱만 `CONFIG_ERROR` 로 만드는지, `jar.path` + `update.source≠none` 거절, 업데이트 사용인데 `health.url` 없음 거절, `backup.paths` 의 금지 위치·서로 포함 거절, `cmd:` 아닌 hook 거절, `${env.X}` 치환
  - 앱 범위 토큰: 자기 `/update`·`/restart` 만 통과, 자기 앱의 수명주기 조작은 403, 다른 앱 경로는 401, `allow-apply=false` 면 적용 403, 앱이 요청한 적용이 202 뒤 그 앱을 멈추고 교체
- **설정 API·다시 읽기** (§9.7, 런처): 줄 단위 쓰기가 순서·주석·값 뒤 주석·모르는 키를 지킨다 / 같은 키 여러 줄 → 마지막 줄만 남는다 / `etag` 불일치 409·없음 428, 파일 그대로 / 바꿀 수 없는 키·줄바꿈·`" #"` 값 400 / 검증 실패(순환 `depends-on`, `jar.path`+`update.source`, 다른 앱을 `CONFIG_ERROR` 로 만드는 변경) → 파일·상태 그대로 / `dryRun` 은 아무것도 바꾸지 않는다 / 업데이트 중 409 / 반영 시점 — `health.interval` 은 다음 확인부터, `java.opts` 는 돌고 있으면 `restartNeeded` 에 남고 재시작 뒤 빠진다, 다시 붙은 프로세스도 상태 파일의 해시로 판정 / 설정 오류 앱을 고치면 등록되고 `STOPPED` / 변경 전 파일이 `history/` 에 남고 20개만 / 로그에 `env.*` 값이 없다
- **웹 관리 화면** (§9.7, 콘솔 — 관리 API 를 흉내 낸 가짜 런처로 MVC 시험): 허용 범위 밖·프록시 헤더·모르는 `Host` → 403(정적 파일 포함) / CSRF 없는 POST·다른 출처의 `Origin` 거절, 토큰이 맞지 않는 htmx 요청은 `HX-Refresh` / `HX-Request` 면 조각, 아니면 전체 페이지, 둘 다 `Vary: HX-Request` / LAN 에서 실행 키 저장·승인 거절(입력칸이 아니라 서버가), 루프백이면 됨, `console.local-edit=false` 면 루프백도 거절 / LAN 응답에 `env.*` 값이 없다 / 런처의 거절 code 가 한국어 토스트로 / 런처 연결 실패 띠 / 상태 사유·릴리즈 노트·로그의 `<script>` 가 이스케이프된다 / 템플릿에 `th:utext` 가 없다(템플릿을 훑는 시험)
- **직접 구현 부품**: JSON 파서(정상·깨진 입력 표, 깊이·크기 상한), cron 식(경계 시각 표) — 라이브러리 대신 직접 만든 만큼 표 기반 테스트를 두껍게 둔다.
- 소스 테스트: github 는 로컬 HTTP 서버로 API·다운로드를 흉내 낸다. folder 는 임시 폴더.
- 시나리오 테스트는 느리므로 태그로 나눠 평소 빌드에서 빼고 릴리즈 빌드에서 돌린다(RAG-Agent 의 `long-running` 관례).

> 구현: 지금 시나리오 45개(`ScenarioTest` · `PauseAndRemoteScenarioTest` · `RegisterScenarioTest`)가 2~3분이라 평소 `mvnw test` 에 포함한다(태그 `scenario` — 빼려면 `-Dtest.excludedGroups=scenario`). 몇 분 단위로 늘면 그때 기본 제외로 바꾼다. 아직 없는 시나리오: 런처를 job 단계마다 실제로 죽이기(지금은 job 파일을 미리 써 두고 복구만 본다), 정상 종료 URL 무시 → 트리 강제 종료, 선행 앱 timeout, 두 앱 동시 업데이트.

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
