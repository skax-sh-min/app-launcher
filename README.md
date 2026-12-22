# app-launcher

설정 파일로 등록한 앱(실행 jar)을 **띄우고 · 멈추고 · 주기적으로 살아 있는지 확인하고 · 업데이트**하는 런처 서비스.
앱과 런처는 별개의 프로세스다 — 런처가 재시작돼도 앱은 계속 돌고, 다시 뜬 런처가 그 앱에 다시 붙는다.

- Java 21, **런타임 의존성 없음**(JDK 만 — HTTP 서버·JSON·cron 까지 직접 구현, 테스트에만 JUnit)
- 웹 관리 화면(`console`, Spring Boot)은 런처 밖의 별도 앱이다 — 설치 ZIP 에 들어 있고 런처가 띄우는 앱 하나로 돌며, 같은 서브넷의
  브라우저에서 앱 상태·업데이트·승인·설정을 다룬다. 콘솔 자신도 보통의 앱 업데이트로 새 릴리즈를 받는다([INSTALLATION.md §10](docs/INSTALLATION.md))

| 문서 | 누구에게 · 무엇 |
|---|---|
| [docs/INSTALLATION.md](docs/INSTALLATION.md) | 운영자 — 설치, 런처·앱 설정, 수동 실행, OS 서비스 등록(systemd · launchd · WinSW), 업그레이드, 웹 관리 화면 |
| [docs/RELEASE.md](docs/RELEASE.md) | 관리자 — 릴리즈 만들기·게시(`scripts/release`), 릴리즈 전 로컬 실행(`scripts/run_by_jar`) |
| [docs/TARGET-APP-API.md](docs/TARGET-APP-API.md) | 앱 개발자 — 앱이 구현할 HTTP 계약과 앱이 부르는 런처 API |
| [docs/JAVA-APP-INTEGRATION.md](docs/JAVA-APP-INTEGRATION.md) | Java 앱 개발자 — 연동 라이브러리 추가와 앱 코드 연동 |
| [docs/DESIGN.md](docs/DESIGN.md) | 설계와 결정 근거, 설정 키 전체와 기본값 |

## 설치 (요약)

OS별로 처음부터 서비스 등록까지 따라 하는 절차: [Ubuntu·라즈베리파이OS](docs/INSTALLATION.md#21-ubuntu--라즈베리파이os) ·
[macOS](docs/INSTALLATION.md#22-macos-apple-silicon) · [Windows CMD](docs/INSTALLATION.md#23-windows-cmd). 아래는 공통 순서다.

1. Java 21 을 준비하고, GitHub 릴리즈의 `app-launcher-<버전>-install.zip` 을 설치 폴더(예: `C:\services\app-launcher`, `/opt/app-launcher`)에 푼다.
2. `.\launcher.cmd --install`(Linux/macOS: `./launcher.sh --install`) — `launcher.properties`, `apps/`, `logs/` 와 웹 관리 화면 설정(`apps/console.properties`, 처음엔 이 PC 에서만 열림)을 만든다. 있는 파일은 덮어쓰지 않는다.
3. 앱마다 `apps/<id>.properties` 를 쓴다 — 직접 쓰거나 `--add-app` 으로 초안을 만든다([앱 등록](#앱-등록--최소-설정)).
4. `--validate` 로 설정을 검사하고 `--run` 으로 포그라운드에서 띄워 본다.
5. OS 서비스로 등록한다 — Linux 는 systemd, macOS 는 launchd, Windows 는 WinSW.

런처를 새 버전으로 바꿀 때는 서비스를 멈추고 `app-launcher-<새 버전>.jar` 를 설치 폴더에 둔 뒤 다시 시작한다. 기본 설정
(`on-shutdown=leave-running`)이면 앱은 그동안 계속 돌고 새 런처가 다시 붙는다(Windows 의 WinSW 서비스는 앱도 함께 끝낸다 — [INSTALLATION.md §8.1](docs/INSTALLATION.md#81-런처를-멈출-때-앱은-어떻게-되나)). 감싸기 스크립트는 폴더에서 버전이 가장 높은 jar 를 고른다. 런처는 자기 자신을 업데이트하지 않는다.

## 릴리즈 (요약)

자세한 절차와 문제 해결은 [RELEASE.md](docs/RELEASE.md). 릴리즈는 이 PC 에서 스크립트로 만들어 GitHub 릴리즈로 게시한다(GitHub Actions 없음).

```
scripts\release.cmd [X.Y.Z] [옵션]      # Windows (Git for Windows 의 bash 로 release.sh 를 실행)
sh scripts/release.sh [X.Y.Z] [옵션]    # Linux · macOS · Git Bash
```

- 버전을 생략하면 pom 버전에서 `-SNAPSHOT` 을 뗀 값으로 릴리즈하고, 끝나면 다섯 pom(`pom.xml`, `launcher/pom.xml`·`console/pom.xml`·
  `dist/pom.xml` 의 parent, `integration/pom.xml`)을 다음 `-SNAPSHOT` 으로 올린다.
- 빌드·테스트 → 릴리즈 파일 검증 → 커밋·태그 `vX.Y.Z` → 푸시 → `gh` 로 게시. 게시 파일은 일곱 개다: 설치 ZIP, 런처 jar,
  콘솔 jar 와 그 `.sha256`(설치된 콘솔의 업데이트 소스), 연동 라이브러리 jar·pom, `SHA256SUMS`. 파일은 `target/release/` 에 남는다.
- **`main` 브랜치에서, 커밋되지 않은 것이 없을 때만** 돈다 — 시작하자마자 확인하고 어긋나면 아무것도 하지 않고 멈춘다
  (수정·스테이징·새 파일, 진행 중인 merge·rebase 등. `--build-only` 도 마찬가지).
- 주요 옵션: `--build-only`(빌드·검증만, git 불변), `--no-publish`(로컬 커밋·태그까지), `--pr`(`main` 이 PR 만 받을 때),
  `-st`(테스트 생략), `--next X.Y.Z-SNAPSHOT`, `--notes-file F`. 게시에는 로그인한 `gh`(GitHub CLI)가 필요하다 —
  없으면 아래처럼 한다.

**`main` 에 push 할 수 있고 `gh` 가 없을 때** (자세히는 [RELEASE.md 경우 2](docs/RELEASE.md#경우-2--main-직접-push--gh-없음))

```
git switch main && git pull && git status          # "working tree clean" 이어야 한다
scripts\release.cmd --no-publish                    # 질문 셋에 y — 로컬에 릴리즈 커밋 · 태그 vX.Y.Z · 다음 SNAPSHOT 커밋
git push origin main
git push origin vX.Y.Z
```

그다음 GitHub 저장소의 *Releases → Draft a new release* 에서 태그 `vX.Y.Z` 를 고르고(새 태그를 만들지 않는다), 제목 `X.Y.Z`,
*Generate release notes* 를 누른 뒤 `target\release\` 의 다섯 파일을 올리고 **업로드가 다 끝나면** *Publish release* 한다.
출력되는 `gh …` 명령은 건너뛴다.

## 빌드

Maven 다중 모듈이다 — 런처 본체(`launcher`), 앱에 넣는 연동 라이브러리 하나(`integration`, [DESIGN §9.5](docs/DESIGN.md)),
웹 관리 화면(`console`, [DESIGN §9.7](docs/DESIGN.md)), 둘을 묶는 설치 ZIP(`dist`, 코드 없음).
Maven 은 따로 설치하지 않아도 된다 — 프로젝트의 Maven Wrapper(`mvnw`, `mvnw.cmd`)가 고정된 버전을 받아 쓴다.

```
.\mvnw.cmd package                 # 모든 모듈, 테스트 포함(런처 시나리오 1~2분)
.\mvnw.cmd package -DskipTests
.\mvnw.cmd install -DskipTests     # 라이브러리를 로컬 Maven 저장소(~/.m2)에 넣는다 — 앱이 의존성으로 쓰려면
.\mvnw.cmd package -pl launcher    # 런처만
```

Linux/macOS 와 Git Bash 에서는 `.\mvnw.cmd` 대신 `sh ./mvnw` 를 쓴다(`mvnw` 에 실행 권한이 저장돼 있지 않다).

| 산출물 | 무엇 |
|---|---|
| `launcher/target/app-launcher-<버전>.jar` | 런처 — 실행 jar |
| `console/target/app-launcher-console-<버전>.jar` | 웹 관리 화면 — 런처가 띄우는 앱([INSTALLATION.md §10](docs/INSTALLATION.md)). jar 루트의 `META-INF/build-info.properties` 에 버전이 있다(런처의 업데이트 검증) |
| `dist/target/app-launcher-<버전>-install.zip` | 설치 묶음 — `launcher.cmd`, `launcher.sh`, 런처 jar, `console/versions/<버전>/` 의 콘솔 jar |
| `integration/target/app-launcher-integration-<버전>.jar` | 앱용 라이브러리(jar 하나, 실행 의존성 없음): 런처 앱용 API 클라이언트·런처 요청 확인·정지 확인(JDK 만) + Spring Boot 자동 설정(정지 확인·정상 종료 엔드포인트와 보안 체인). 앱에 동봉할 때는 이 jar 와 `integration/pom.xml`(→ `app-launcher-integration-<버전>.pom`) 두 파일만 옮기면 된다 — 부모 pom 이 없다. 릴리즈에는 둘 다 붙는다([RELEASE.md](docs/RELEASE.md)) |

## 앱에서 쓰기 (Spring Boot)

```xml
<dependency>
    <groupId>com.applauncher</groupId>
    <artifactId>app-launcher-integration</artifactId>
    <version>0.2.0</version>
</dependency>
```

```java
@Component
class IndexingStopGuard implements StopGuard {          // 끊으면 안 되는 작업마다 하나
    public Optional<String> busyReason() {
        return indexing.running() ? Optional.of("문서 인덱싱 중") : Optional.empty();
    }
}
```

그러면 `GET /internal/launcher/stop-check` · `POST /internal/launcher/shutdown` 이 생기고(루프백 + 앱 토큰만), `LauncherClient` 빈으로
업데이트 상태 조회·확인·적용·취소를 부를 수 있다. 앱 설정에 `stop-check.url` · `shutdown.url` 을 그 주소로 적는다. 설정과 규칙은
[DESIGN §9.5](docs/DESIGN.md), 라이브러리 없이 직접 구현할 때의 계약은 [TARGET-APP-API.md](docs/TARGET-APP-API.md).
런처 관리 API의 기본 주소는 `http://127.0.0.1:7070` (`api.bind=127.0.0.1`, `api.port=7070`)이며, 앱 자체 HTTP 포트와는 별개다.

## 배치

```
<런처 home>/
  app-launcher-<버전>.jar
  launcher.cmd · launcher.sh   Windows · Linux 용 감싸기 (선택)
  launcher.properties       런처 설정 (없으면 기본값)
  apps/<id>.properties      앱 하나당 파일 하나
  launcher.token            관리 API 토큰 (첫 기동 때 생성)
  logs/launcher-<날짜>.log
  history/apps/<id>/        설정 API(웹 관리 화면)로 고치기 전 설정 파일 — 앱마다 최근 20개

<앱 home>/                  앱마다 (설정의 home)
  versions/<버전>/<jar>     업데이트하는 앱
  current.txt               지금 실행할 버전
  logs/stdout-<시각>.log    앱 출력
  .launcher/                상태·잠금·앱 토큰·업데이트 진행 기록
```

예제는 [examples/](examples/) — 런처 설정, 업데이트하는 앱(GitHub · 폴더), 실행만 하는 앱, systemd 유닛, WinSW 설정.

## 실행

설치 폴더에서는 감싸기 스크립트를 쓴다 — Windows 는 `launcher.cmd`, Linux/macOS 는 `./launcher.sh`. 인수는 그대로 jar 에 넘기고,
`--home` 을 안 주면 스크립트가 있는 폴더를 home 으로 붙인다. `JAVA_HOME` 이 있으면 그 `java` 를 쓴다.
아래 예는 Windows 이고, Linux/macOS 에서는 `.\launcher.cmd` 를 `./launcher.sh` 로 바꿔 읽는다.

```
.\launcher.cmd --install                # home 기본 구조 만들기 (launcher.properties · apps/ · logs/)
.\launcher.cmd --add-app                # 대화형으로 앱 설정 초안 만들기
.\launcher.cmd --validate               # 설정만 검사하고 끝낸다
.\launcher.cmd --run                    # 서비스 본체 — 포그라운드로 돈다 (OS 서비스가 이것을 띄운다)
.\launcher.cmd --version
```

`--ctl` 은 돌고 있는 런처의 관리 API(기본 `127.0.0.1:7070`)를 `launcher.token` 으로 부른다.

```
.\launcher.cmd --ctl status [id]
.\launcher.cmd --ctl start|stop|restart <id>
.\launcher.cmd --ctl stop <id> --cascade                     # 이 앱에 기대는(depends-on) 앱들을 먼저 멈춘 뒤 멈춘다
.\launcher.cmd --ctl start|stop --all
.\launcher.cmd --ctl update check|status|cancel <id>
.\launcher.cmd --ctl update apply <id> --version X.Y.Z [--force]   # --force: 앱의 정지 확인을 기다리지 않는다
.\launcher.cmd --ctl logs <id> [--tail N]                    # 앱 stdout 의 끝부분
.\launcher.cmd --ctl rotate-app-token <id>                   # 앱 토큰 교체 — 그 앱을 재시작해야 새 토큰을 받는다
.\launcher.cmd --ctl approve <id> [--yes]                    # 스스로 등록한 앱 승인 — 그 뒤로 런처가 시작·재시작한다
```

jar 를 직접 실행할 때는 `java -jar app-launcher-<버전>.jar <명령> [--home DIR]` 이다. 이때 `--home` 의 기본은 **현재 폴더**다.
옛 이름 `run`, `ctl`, `add-app`, `validate`(앞의 `--` 없이)도 호환을 위해 받는다. 설정 검사부터 서비스 등록까지는
[INSTALLATION.md §5–§9](docs/INSTALLATION.md).

## 스크립트

| 파일 | 용도 |
|---|---|
| `launcher.cmd` · `launcher.sh` | 설치 폴더용 감싸기. 같은 폴더의 `app-launcher-<버전>.jar` 중 버전이 가장 높은 것을 실행한다(`0.10.0` > `0.9.0`, `1.2.0` > `1.2.0-SNAPSHOT`). 설치 ZIP 에 들어 있다 |
| `mvnw` · `mvnw.cmd` | Maven Wrapper — 빌드 |
| `scripts/release.cmd` · `scripts/release.sh` | 릴리즈 빌드·검증·태그·게시 — [RELEASE.md](docs/RELEASE.md) |
| `scripts/run_by_jar.cmd` · `scripts/run_by_jar.sh` | 릴리즈 전에 빌드한 런처를 설치 없이 띄워 본다. 런처 home 은 기본 `run/`(git 이 무시)이고, 첫 실행 때 `--install` 한다 — [RELEASE.md](docs/RELEASE.md#릴리즈-전-로컬에서-띄워-보기) |

```
scripts\run_by_jar.cmd -cb -st     # clean build(테스트 생략) 뒤 run\ 을 home 으로 --run
sh scripts/run_by_jar.sh -b        # Linux · macOS · Git Bash — 빌드(테스트 포함) 뒤 실행
```

`run_by_jar` 옵션: `-b`/`--build`, `-cb`/`--clean-build`, `-st`/`--skip-test`(빌드와 함께만), `--home DIR`, `-h`/`--help`.
같은 PC 에 런처 서비스가 이미 돌고 있으면 `run\launcher.properties` 의 `api.port` 를 바꾼다.

## 앱 등록 — 최소 설정

실행만 하는 앱:

```properties
id=my-tool
home=C:/services/my-tool
jar.path=my-tool.jar                     # 또는 home 에 my-tool-1.0.0.jar 를 두면 첫 버전으로 설치
health.url=http://127.0.0.1:9000/health  # 없으면 health.ready-delay(기본 5s) 뒤 RUNNING
```

업데이트하는 앱은 `update.source=github|folder` 와 `health.url`(새 버전 시험용)이 필요하다. 다른 앱보다 늦게 떠야 하면 `depends-on=<id>`.
키 전체와 기본값은 DESIGN §4.2.

**자동 등록** — 연동 라이브러리를 넣은 앱은 런처 밖에서 `java -jar` 로 한 번 실행하면 런처를 찾아(`APP_LAUNCHER_HOST`·`APP_LAUNCHER_PORT`,
기본 `127.0.0.1:7070`) 스스로 등록하고, 런처가 `apps/<id>.properties` 를 만든다. 승인(`--ctl approve <id>`) 전에는 감시·종료만 하고,
죽으면 다시 띄우지 않고 감시를 멈췄다가(`OFFLINE`) 앱이 다시 실행되면 이어서 감시한다. 같은 서브넷의 다른 PC 의 앱도 받을 수 있다
(`register.remote=true`, 감시·종료 요청만). 절차와 제약은 [INSTALLATION.md §7](docs/INSTALLATION.md).

## 업데이트 흐름

확인 → 받기 → 검증((선택) 서명 · SHA-256 · jar 안 `build.version` · 시작 클래스) → 정지 확인(`stop-check.url` 이 `ready:true` 일 때까지) →
`pre-update` hook → 앱 중지 → 데이터 백업(`backup.paths`) → 설치 → `current.txt` 교체 →
새 버전이 `health.startup-timeout` 안에 200 이면 완료, 아니면 데이터를 백업 시점으로 되돌리고 이전 버전으로 돌아간 뒤 `rollback` hook(`cmd:` 만).
진행 단계는 `.launcher/update-job.properties` 에 남아, 중간에 런처가 죽어도 다음 기동이 이어서 하거나 버린다. 자세히는 DESIGN §7.

## 앱 쪽에서 쓰는 API

런처는 앱을 띄울 때 `LAUNCHER_API_URL` · `LAUNCHER_APP_TOKEN` · `LAUNCHER_APP_VERSION` 을 넘긴다. 앱 서버는 그 토큰으로

- `GET  /apps/{id}/update` — 현재·최신 버전, 노트, 마지막 결과, `canCheck`/`canApply`/`canRestart`
- `POST /apps/{id}/update/check`
- `POST /apps/{id}/update/apply?version=X` (`app-api.allow-apply=true` 일 때만)
- `POST /apps/{id}/restart` — 자기 앱 재시작 요청. 202 후 5초 뒤 그 앱만 다시 띄운다(런처는 그대로). LLM 등 설정을 바꾼 뒤 적용할 때 (`app-api.allow-restart=true` 일 때만, 30초 간격 제한)

를 불러 자기 설정 화면에 업데이트 카드를 그린다. 앱 토큰은 자기 앱의 `/update` 경로와 `/restart` 만 통과한다.
업데이트를 쓰지 않는 앱도 `app-api.allow-restart=true` 면 토큰과 런처 주소를 받아 재시작을 요청할 수 있다.
반대 방향으로, 런처가 앱에 보내는 정지 확인(`stop-check.url`)과 종료 요청(`shutdown.url`)에는 같은 앱 토큰이 `X-Launcher-Token` 으로
붙고, 두 주소는 이 PC(루프백)만 받는다. 계약 전체는 [타깃 앱 API 참조](docs/TARGET-APP-API.md).

## 라이선스

[LICENSE](LICENSE)
