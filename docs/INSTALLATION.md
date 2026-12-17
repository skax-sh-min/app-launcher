# app-launcher 설치·운영 가이드

Windows 또는 Linux에서 `app-launcher`를 설치하고, 앱을 등록해 서비스로 운영하는 절차다.
런처 설정 전체는 [DESIGN.md](DESIGN.md)를, 타깃 앱 연동은
[TARGET-APP-API.md](TARGET-APP-API.md)와 [JAVA-APP-INTEGRATION.md](JAVA-APP-INTEGRATION.md)를 참고한다.

## 1. 준비 사항

- 런처 실행 호스트에 Java 21 이상을 설치한다.
- 앱을 등록하고 업데이트할 때 런처 서비스 계정이 앱의 jar·설정·데이터 경로에 접근할 수 있어야 한다.
- 관리 API는 기본적으로 `127.0.0.1:7070`에서만 열린다. 원격으로 노출하지 않는 것을 권장한다. 다른 PC에서 앱 상태를 보고
  다루려면 관리 API 대신 [웹 관리 화면](#10-웹-관리-화면-콘솔)을 연다.

Java 설치를 확인한다.

```text
java -version
```

서비스 계정에서 실행할 때도 동일한 Java 21 이상이 `PATH` 또는 `JAVA_HOME`으로 확인되어야 한다.

## 2. 런처 파일 설치

### 설치 ZIP 사용 (권장)

배포된 설치 ZIP(또는 소스에서 빌드한 `dist/target/app-launcher-<버전>-install.zip`)을 원하는 설치
디렉터리에 푼다. ZIP에는 `launcher.cmd`, `launcher.sh`, `app-launcher-<버전>.jar`와 웹 관리 화면
`console/versions/<버전>/app-launcher-console-<버전>.jar`가 들어 있다. Windows와 Linux/macOS에서
각 파일의 실행 스크립트를 사용한다.

```text
Windows: C:\services\app-launcher\
Linux:   /opt/app-launcher/
```

압축을 푼 뒤 설치 디렉터리에서 기본 구조를 만든다.

```powershell
.\launcher.cmd --install
```

Linux/macOS:

```sh
./launcher.sh --install
```

`--install`은 기본 `launcher.properties`가 없을 때만 생성하고 `apps/`, `logs/` 디렉터리를
만든다. ZIP에 든 웹 관리 화면을 앱 하나로 세운다 — `console/current.txt`(콘솔 버전)와
`apps/console.properties`(이 PC에서만 열리는 초안, 10절). 기존 설정과 앱 파일은 덮어쓰지 않는다.
`launcher.token`은 설치 시 만들지 않고 런처를 처음 실행할 때 생성한다.

### 배포 jar만 사용

배포된 `app-launcher-<버전>.jar`를 받아 설치 디렉터리에 둔다. 예를 들어:

```text
Windows: C:\services\app-launcher\
Linux:   /opt/app-launcher/
```

Windows/Linux wrapper를 사용할 경우 버전이 붙은 파일명을 유지한다. `launcher.cmd`와
`launcher.sh`는 같은 디렉터리에서 `app-launcher-<버전>.jar`를 찾고, 별도 `--home`이 없으면
자기 디렉터리를 런처 home으로 사용한다.

### 소스에서 빌드

저장소 루트에서 프로젝트의 Maven Wrapper로 빌드한다. Maven을 따로 설치하지 않아도 되고, 버전이
`.mvn/wrapper/maven-wrapper.properties`에 고정돼 PC마다 같다. Java 21은 필요하다.

```powershell
.\mvnw.cmd package
```

Linux/macOS에서는 `sh ./mvnw package`를 쓴다. 릴리즈 파일을 만들어 게시하는 절차는 [RELEASE.md](RELEASE.md)에 있다.

런처 jar 산출물은 `launcher/target/app-launcher-<버전>.jar`다. `integration` 산출물은 타깃 앱에
넣는 라이브러리이며 런처 서비스 실행 파일이 아니다. 앱 쪽 라이브러리 배포는
[Java 앱 연동 가이드](JAVA-APP-INTEGRATION.md)를 참고한다.
웹 관리 화면은 `console/target/app-launcher-console-<버전>.jar`다 — 런처가 띄우는 앱 하나다(10절).
패키징이 끝나면 둘을 묶어 바로 설치할 수 있는 `dist/target/app-launcher-<버전>-install.zip`도 생성된다.

### 런처 home 구조

최소 배치는 다음과 같다. `launcher.properties`가 없으면 런처 기본값을 사용한다.

```text
<launcher-home>/
  app-launcher-<버전>.jar
  launcher.cmd                 # Windows에서 선택
  launcher.sh                  # Linux에서 선택
  launcher.properties          # 선택
  apps/
    <app-id>.properties
  launcher.token               # 첫 실행 때 생성
  logs/
  history/apps/<app-id>/       # 웹 관리 화면(설정 API)이 고치기 전 설정 파일 — 앱마다 최근 20개
  console/                     # 웹 관리 화면(10절) — 런처가 감독하는 앱의 home
    current.txt                #   지금 콘솔 버전
    versions/<버전>/app-launcher-console-<버전>.jar
```

설치 시 `apps/` 디렉터리를 만들고 각 앱의 `<app-id>.properties`를 그 안에 둔다.
`launcher.properties`가 없으면 기본 경로인 `apps/`와 `logs/`를 사용한다.

실행하면 `launcher.token`, 로그, 앱별 메타데이터·잠금 파일 등이 필요한 위치에 만들어진다.
`launcher.token`은 관리 API 접근 권한이므로 런처 서비스 계정만 읽을 수 있게 보호한다.
앱 설정에는 `java.opts`, hook 명령, 파일 경로 등 권한 있는 작업이 포함될 수 있으므로
`apps/`도 서비스 계정만 수정할 수 있게 한다.

### 파일 권한

- **토큰 파일은 런처가 좁힌다.** `launcher.token`과 앱마다의 `.launcher/app.token`은 만들 때부터
  소유자만 읽고 쓸 수 있다. Linux·macOS는 `rw-------`이고, Windows는 소유자·`SYSTEM`·`Administrators`만 남긴
  ACL이다. 관리자 권한 창의 `--ctl`이 LocalSystem 서비스의 토큰을 읽을 수 있도록 `Administrators`를 남긴다. 예전 버전이
  만든 토큰 파일도 다음 기동 때 같은 권한으로 바뀐다.
- **설정을 남이 바꿀 수 있으면 경고한다.** 런처 home, `launcher.properties`, `apps/`(와 그 안의 설정 파일)을 서비스
  계정이 아닌 사용자가 바꿀 수 있으면, 기동 로그와 `--validate`에 `warning … can be changed by …`가 보인다. 그 사용자는
  앱 설정의 명령으로 서비스 계정 권한을 얻을 수 있으므로 경고가 사라질 때까지 권한을 고친다. 경고는 런처를 실행한 계정을
  서비스 계정으로 본다. 그래서 서비스를 별도 계정(예: `svc-launcher`)으로 돌리면 관리자 창의 `--validate`에는 그 계정이 나올
  수 있다. 기동 로그에 없으면 괜찮다.
- **Windows에서는 `C:\` 바로 아래 폴더를 조심한다.** 그런 폴더는 일반 사용자에게 수정 권한을 물려주는 경우가 많다. 런처
  home과 각 앱 home의 상속을 끊고 필요한 계정만 남긴다. 아래 SID는 언어와 상관없이 `SYSTEM`(`S-1-5-18`)과
  `Administrators`(`S-1-5-32-544`)를 가리킨다. 서비스를 LocalSystem으로 돌리면 세 번째 `/grant:r`은 빼고, 다른 계정이면
  그 계정 이름을 적는다.

```powershell
icacls C:\services\app-launcher /inheritance:r /grant:r "*S-1-5-18:(OI)(CI)F" "*S-1-5-32-544:(OI)(CI)F" "svc-launcher:(OI)(CI)F"
```

- Linux에서는 런처 home을 서비스 계정 소유로 두고 `chmod 700`(또는 `750`)으로 다른 사용자를 막는다.

## 3. 런처 설정

`launcher.properties`는 선택 사항이다. 기본 설정을 파일로 명시하려면 다음처럼 작성한다.

```properties
api.bind=127.0.0.1
api.port=7070
api.token-file=launcher.token
apps.dir=apps
log.dir=logs
log.keep-days=30
on-shutdown=leave-running
time-zone=                 # 비면 시스템 시간대. update.check 의 cron 과 로그 시각에 쓴다(예: Asia/Seoul)

# 앱 자동 등록 (7절)
register.enabled=true              # 앱이 스스로 하는 등록(POST /register)을 받는다
register.remote=false              # true 면 런처 PC 와 같은 서브넷의 다른 PC 에서 온 등록도 받는다(7.3)
monitor.interval=10m               # 자동 등록 앱의 상태 확인 주기
monitor.failure-threshold=3        # 이만큼 연속으로 답이 없으면 감시를 멈춘다(OFFLINE)
monitor.update-check=interval:1h   # 자동 등록 앱의 업데이트 확인 주기(업데이트 설정이 있을 때)
```

상대 경로는 런처 home 기준이다. `on-shutdown=leave-running`이면 런처 서비스가 종료되어도 앱은
계속 실행된다. 서비스 중지와 함께 앱도 중지하려면 `stop-apps`로 설정하거나 서비스 중지 전에
`--ctl stop --all`을 실행한다.

기본 API 주소와 보안 주의:

- 기본 주소는 `http://127.0.0.1:7070`이다. 포트는 `api.port`로 바꿀 수 있다.
- `launcher.token`은 첫 실행 때 생성되며 CLI는 이 토큰으로 관리 API를 호출한다.
- `api.bind`를 루프백이 아닌 주소로 바꾸면 TLS 없이 API가 열리므로 네트워크에 노출하지 않는다.

## 4. 앱 등록

앱 하나마다 `apps/<id>.properties` 파일을 만든다. 실행만 할 앱의 최소 예:

```properties
id=my-tool
home=C:/services/my-tool
jar.path=my-tool.jar
health.url=http://127.0.0.1:9000/health
```

`home`은 앱의 작업 디렉터리다. `jar.path`는 앱 home 기준 상대 경로 또는 절대 경로를 사용할 수
있다. 앱 설정에서 `update.source`를 생략하면 업데이트하지 않는 실행 전용 앱으로 등록된다.
`health.url`은 선택이지만, 지정하면 HTTP `200`을 정상으로 본다. 생략할 경우 런처는
`health.ready-delay`로 초기 생존을 판정하고 이후에는 프로세스 생존을 확인한다.

업데이트를 사용할 앱은 버전별 jar 배치와 업데이트 소스 설정을 추가한다. 예:

```properties
id=my-service
home=C:/services/my-service
health.url=http://127.0.0.1:8080/health
stop-check.url=http://127.0.0.1:8080/internal/launcher/stop-check
shutdown.url=http://127.0.0.1:8080/internal/launcher/shutdown

update.source=github
update.github.repo=owner/my-service
update.check=cron:0 9 * * *
update.apply=manual
app-api.allow-check=true
app-api.allow-apply=false
app-api.allow-restart=false      # true면 앱이 설정 변경 후 자기 재시작을 요청할 수 있다

backup.paths=data
```

앱이 제공하는 `health.url`, `stop-check.url`, `shutdown.url`의 포트는 **타깃 앱의 포트**다.
런처 관리 API의 기본 포트 `7070`과 혼동하지 않는다. 업데이트 앱은 `health.url`이 필수이며,
배포 소스에는 jar와 체크섬 파일이 필요하다. 저장소나 공유 폴더를 빼앗겨도 남의 jar를 설치하지 않으려면
`update.signature.public-key`에 Ed25519 공개키를 지정해 릴리즈 서명(`<jar>.sha256.sig`)을 요구할 수 있다
([DESIGN.md §7.8](DESIGN.md)). GitHub 내려받기는 `github.com`과 `*.githubusercontent.com`으로만 리다이렉트를
따라가므로, GitHub Enterprise처럼 파일 저장소 호스트가 다르면 `update.github.download-hosts`에 적는다.
정지 확인·정상 종료 endpoint 구현은
[Java 앱 연동 가이드](JAVA-APP-INTEGRATION.md)를 참고한다. 전체 키와 제약은
[DESIGN.md §4](DESIGN.md)를 확인한다.

## 5. 설정 검사와 수동 실행

서비스 등록 전에 설정을 검사한다. 아래 예시는 Windows PowerShell 기준이며 경로는 환경에 맞게
바꾼다.

```powershell
java -jar C:\services\app-launcher\app-launcher-0.2.0.jar --validate --home C:\services\app-launcher
```

검사 결과에 각 앱의 `ok`, 경고 또는 `ERROR`가 표시된다. 오류가 있으면 해당 앱 설정을 수정한 뒤
다시 검사한다. 기존 `validate`, `run`, `ctl`, `add-app` 명령도 호환성을 위해 사용할 수 있다.

런처를 포그라운드에서 시험 실행한다.

```powershell
java -jar C:\services\app-launcher\app-launcher-0.2.0.jar --run --home C:\services\app-launcher
```

다른 터미널에서 상태를 조회한다.

```powershell
java -jar C:\services\app-launcher\app-launcher-0.2.0.jar --ctl --home C:\services\app-launcher status
```

서비스로 등록하기 전 상태와 로그를 확인하고, 이상이 없으면 `Ctrl+C`로 시험 실행을 종료한다.
기본 `on-shutdown=leave-running`에서는 이때 앱 프로세스가 계속 살아 있을 수 있다. 다시 시험할
때 앱도 내리려면 종료 전에 `--ctl stop --all`을 실행한다. 그렇지 않으면 다음 런처 기동 때 기존 앱에
다시 붙는다.

설치 디렉터리의 wrapper를 이용할 수도 있다.

```powershell
.\launcher.cmd --validate
.\launcher.cmd --run
.\launcher.cmd --ctl status
```

Linux/macOS에서는 실행 권한을 준 뒤 `./launcher.sh --validate`, `./launcher.sh --run`,
`./launcher.sh --ctl status`를 사용한다.
버전은 `launcher.cmd --version` 또는 `launcher.cmd -v`로 확인한다. Linux/macOS에서도
`./launcher.sh --version` 또는 `./launcher.sh -v`를 사용할 수 있다.

## 6. 앱 설정 초안 생성

설치 디렉터리에서 다음 명령을 실행하면 앱 ID와 포트를 차례로 묻는다.

```powershell
.\launcher.cmd --add-app
```

Linux/macOS:

```sh
./launcher.sh --add-app
```

앱 ID는 `[a-z0-9][a-z0-9-]{0,39}` 형식이어야 하며 포트는 `1`부터 `65535`까지 입력한다.
명령은 설정 파일을 `apps.dir`(기본 `apps/`) 아래 `<app-id>.properties`로 생성하고 그 위치를
출력한다. 같은 이름의 파일이 있으면 덮어쓰지 않고 종료한다.

생성 파일에는 `id`, 기본 앱 home, jar 경로, `env.SERVER_PORT`, 입력 포트의
`health.url=http://127.0.0.1:<port>/health`가 들어간다. 이 값은 시작점일 뿐이다. 출력된 경로의
파일을 열어 실제 jar 이름, 앱이 읽는 환경변수, health 경로, 업데이트·백업 설정 등을 사용자가
직접 수정한 뒤 `--validate`를 다시 실행한다.

## 7. 앱 자동 등록

연동 라이브러리([Java 앱 연동 가이드](JAVA-APP-INTEGRATION.md))를 넣은 앱은 런처 밖에서 실행되면 런처를 찾아
**스스로 등록**한다. 설정 파일을 직접 쓰지 않아도 런처 목록에 나타나고, 런처가 상태를 감시한다. 설계는
[DESIGN.md §9.6](DESIGN.md)에 있다.

- 감지는 따로 하지 않는다. 앱이 준비되면(웹 서버가 열린 뒤) 런처에 등록 요청을 보내고, 연결이 안 되면 런처가 없는
  것으로 보고 1·2·4·8분 뒤 다시 보낸다(처음 요청 포함 5회, 약 15분). PC가 켜질 때 앱이 런처보다 먼저 떠도 그 안에 런처가
  뜨면 등록된다. 5회째도 실패하면 그만두고 앱은 런처 없이 그대로 돈다 — 그 뒤에 뜬 런처에 등록하려면 앱을 다시 시작한다.
  더 오래 기다려야 하는 PC 는 `app-launcher.register.retry-interval`(첫 간격)·`retry-attempts`(횟수)를 늘린다.
  앱의 관리 화면에 [런처 접속] 버튼이 있으면(앱이 연동 라이브러리의 `LauncherConnection` 으로 만든다) 재시작 대신 그 버튼을 누른다 —
  거절된 등록도 원인을 고친 뒤 그 버튼으로 다시 보낸다.
- 런처가 띄운 앱(`LAUNCHER_APP_TOKEN` 환경변수가 있는 앱)은 이미 등록돼 있으므로 요청하지 않는다.
- 한 번 등록된 앱은 다시 만들지 않는다. 같은 앱이 다시 실행되면 "다시 알림"으로 그 프로세스에 다시 붙는다.

### 7.1 감시 방식

자동 등록 앱은 사람이 쓴 앱과 다르게 감시한다.

| | 사람이 쓴 앱(4절) | 자동 등록 앱 |
|---|---|---|
| 상태 확인 주기 | `health.interval`(기본 10초) | `monitor.interval`(기본 10분, 런처 전체 설정) |
| 죽었을 때 | 런처가 다시 띄운다(크래시 한도까지) | **다시 띄우지 않고 감시를 멈춘다**(`OFFLINE`) |
| 다시 감시 | — | 앱이 다시 실행되어 등록 요청을 보내거나, 살아 있던 앱이 다시 답하게 되어 생존 알림(5분마다)을 보내거나, 관리자가 `--ctl start <id>` |
| 런처 기동 때 | `start.on-launcher-start`(기본 true) | 띄우지 않는다(`start.on-launcher-start=false`) |

- "죽음"은 프로세스 종료(같은 PC 앱은 바로 안다), 연속 `monitor.failure-threshold`(3)회 무응답, 시작 대기 시간 초과다.
  답하지 않을 뿐 살아 있는 프로세스는 죽이지 않는다. `OFFLINE` 에서 `--ctl start` 를 하면 그 프로세스를 다시 감시한다.
- `OFFLINE` 동안은 상태 확인과 업데이트 확인을 하지 않는다.
- 앱마다 바꾸려면 만든 설정 파일에 `on-down=restart`(죽으면 다시 띄우기), `health.interval` 등을 적고 런처를 재시작한다.

### 7.2 같은 PC 에서 등록하기

1. 런처가 실행 중이고 `register.enabled=true`(기본)인지 확인한다.
2. 앱을 **앱 home 을 작업 폴더로 해서** `java -jar` 로 실행한다. 런처는 나중에 같은 폴더에서 같은 명령으로 앱을 다시 띄운다.

   ```powershell
   cd C:\services\my-service
   java -Xmx1g -jar my-service-1.2.3.jar --server.port=8090
   ```

   런처 주소·포트가 기본(`127.0.0.1:7070`)과 다르면 환경변수로 알려 준다. 쓸 수 있는 값:

   | 환경변수 | 기본 | 뜻 |
   |---|---|---|
   | `APP_LAUNCHER_HOST` | `127.0.0.1` | 런처 주소. IP 주소만(이름은 풀지 않는다) — 루프백, 이 PC 의 IP, 같은 서브넷의 IP |
   | `APP_LAUNCHER_PORT` | `7070` | 런처 `api.port` |
   | `APP_LAUNCHER_REGISTER` | `true` | `false` 면 등록하지 않는다 |
   | `APP_LAUNCHER_APP_ID` | `spring.application.name` 을 id 규칙에 맞춘 값 | 앱 id(`[a-z0-9][a-z0-9-]{0,39}`) |
   | `APP_LAUNCHER_REGISTER_ENV` | 없음 | 런처가 다시 띄울 때도 줄 환경변수 이름들(쉼표). 예: `SERVER_PORT,DATA_DIR` |
   | `APP_LAUNCHER_HEALTH_URL` | 스타터의 `{base-path}/health` | 런처가 쓸 상태 확인 URL |
   | `APP_LAUNCHER_GITHUB_REPO` | 없음 | 공개 GitHub 저장소 `owner/name` — 있으면 업데이트 설정까지 만든다 |
   | `APP_LAUNCHER_GITHUB_ASSET` | 실행 중인 jar 이름에서 | 릴리즈 첨부 파일 이름 패턴(예: `my-service-{version}.jar`) |
   | `APP_LAUNCHER_UPDATE_APPLY` | `manual` | `auto` 면 새 버전을 찾으면 바로 적용한다(승인 뒤) |

   같은 값을 앱 설정 `app-launcher.register.*`(`host`, `port`, `enabled`, `env`, `health-url`, `github-repo`, `github-asset`,
   `update-apply`, `retry-interval`, `retry-attempts`)으로 적어도 된다. 앱 설정이 환경변수보다 이긴다.
3. 등록을 확인한다. 런처는 `apps/<id>.properties` 를 만들고 그 프로세스에 붙는다. 상태 목록에서 승인 전 앱은 `*` 로 보인다.

   ```powershell
   .\launcher.cmd --ctl status
   ```
   ```text
   APP                  STATE        VERSION          PID      REASON
   my-service           running*     1.2.3            12345    healthy
   * registered itself, not approved yet - the launcher does not start it: --ctl approve <id>
   ```
4. **승인**한다. 승인 전에는 감시와 종료(`--ctl stop`)만 되고, 시작·재시작·업데이트 적용은 `409 not-approved` 다.
   승인 명령은 실행할 jar 의 경로·크기·SHA-256, java 와 옵션, 다른 사용자가 jar·폴더를 바꿀 수 있는지를 먼저 보이고 확인을 받는다.

   ```powershell
   .\launcher.cmd --ctl approve my-service
   ```
   스크립트에서는 `--yes` 로 확인을 건너뛴다. 승인은 설정 파일의 `approved=false` 한 줄을 `true` 로 바꾸고 런처 재시작 없이 반영된다.
   [웹 관리 화면](#10-웹-관리-화면-콘솔)의 **승인** 탭에서도 같은 내용을 보고 승인한다 — 런처 PC 에서 연 화면에서만 된다.
5. 그 뒤의 변경(업데이트 소스, `env.*`, `on-down`)은 웹 관리 화면의 **설정** 탭에서 고치면 바로 반영된다(실행 설정은 런처 PC 에서만).
   파일을 직접 고쳤다면 런처를 재시작한다.

주의:

- 승인이 필요한 이유: 등록 요청에는 인증이 없다. 승인 뒤에는 런처가 그 jar 를 **런처 서비스 계정으로** 실행하므로,
  모르는 앱은 승인하지 말고 파일을 지운 뒤 런처를 재시작한다. 승인 전 앱의 `--ctl stop` 은 등록 요청이 알려 준 프로세스를
  멈추므로 모르는 앱은 멈추지도 말고 지운다.
- 런처가 다시 띄운 앱은 런처 서비스 계정으로 돈다. 처음 사람이 띄웠을 때의 사용자 폴더·권한·환경변수와 다를 수 있다.
  앱이 환경변수로 설정을 받으면(`SERVER_PORT` 등) `APP_LAUNCHER_REGISTER_ENV` 에 이름을 적거나 등록 뒤 `env.*` 를 더한다.
- 포트를 `0`(임의)으로 쓰는 앱, 루프백이 아닌 특정 주소에만 열린 앱(`server.address`)은 같은 PC 등록에 맞지 않는다.
- IDE 실행처럼 `java -jar <jar 하나>` 가 아니면 같은 PC 의 런처에는 등록하지 않는다(로그 한 줄).
- `APP_LAUNCHER_GITHUB_REPO` 로 등록하면 실행 중인 jar 를 `versions/<버전>/` 으로 복사한다. 그 뒤로는 그 jar 로 실행하거나
  `--ctl start` 해야 다시 붙는다(원래 jar 로 실행하면 `409 jar-mismatch`). 버전을 알 수 없는 jar 는 업데이트 없이 등록된다.
- 같은 폴더에서 두 앱을 실행하면 두 번째는 `409 home-taken` 이다. 앱마다 home 폴더를 따로 둔다.

### 7.3 다른 PC 에서 등록하기 (내부망)

런처 PC 와 **같은 서브넷**의 다른 PC 에서 실행한 앱도 등록할 수 있다. 런처는 다른 PC 의 프로세스를 띄우거나 붙을 수 없으므로,
그런 앱은 **감시와 정상 종료 요청만** 하는 원격 앱(`run.type=remote`)이 된다. 기본으로 꺼져 있다.

| | 같은 PC 앱 | 다른 PC 앱 |
|---|---|---|
| 상태 확인 · 업데이트 확인 | 한다 | 한다 — 업데이트는 새 버전이 있다는 것만 보인다 |
| 죽음 감지 | 프로세스 종료(즉시) + 연속 무응답 | 연속 무응답만(기본 최대 30분) |
| `--ctl stop` | 정상 종료 요청 → 시간 초과면 강제 종료 | 정상 종료 요청만. 앱이 거절하면 `502 shutdown-failed`, 상태는 그대로 |
| `--ctl start` · `restart` · 업데이트 적용 | 승인 뒤 | 하지 않는다(`409 remote-app`). `OFFLINE` 에서 `start` 는 감시만 다시 시작 |
| 승인 | 필요 | 없다 — 런처 PC 에서 실행되는 것이 없다 |
| 앱 토큰으로 할 수 있는 것 | 자기 업데이트 정보 · (설정에 따라) 확인·적용·재시작 | 자기 업데이트 정보 조회만 |
| 모두 중지 · `on-shutdown=stop-apps` | 멈춘다 | 건드리지 않는다 |

**런처 PC 설정**

1. 관리 API 를 LAN 에 연다. `api.bind` 를 런처 PC 의 LAN IP(권장) 또는 `0.0.0.0` 으로 바꾸고, 다른 PC 의 등록을 켠다.

   ```properties
   api.bind=192.168.0.10
   api.port=7070
   register.remote=true
   ```
2. 방화벽에서 같은 서브넷만 런처 포트로 들어오게 연다.

   ```powershell
   New-NetFirewallRule -DisplayName "app-launcher API" -Direction Inbound -Protocol TCP -LocalPort 7070 -RemoteAddress LocalSubnet -Action Allow
   ```
   Linux(ufw)라면 `sudo ufw allow from 192.168.0.0/24 to any port 7070 proto tcp`.
3. 런처를 재시작한다. `api.bind` 를 바꾸면 기동 로그에 `the API has no TLS` 경고가 보인다 — 아래 제약 참고.
4. 같은 PC 의 `--ctl` 은 `api.bind` 주소로 API 를 부르므로 그대로 쓸 수 있다.

**앱 PC 설정**

1. 앱에 연동 라이브러리를 넣고, 런처 PC 의 LAN IP 를 알려 준다.

   ```powershell
   $env:APP_LAUNCHER_HOST = "192.168.0.10"
   java -jar my-service-1.2.3.jar
   ```
2. 앱이 **런처 PC 에서 닿는 주소로** 열려 있어야 한다. `server.address=127.0.0.1` 처럼 루프백에만 열면 런처의 상태 확인이 닿지 않아
   곧 `OFFLINE` 이 된다. 앱 PC 의 방화벽에서 런처 PC 가 앱 포트로 들어오게 연다.
3. 런처는 앱이 보낸 URL(`http://127.0.0.1:<포트>/...`)의 호스트를 요청이 온 주소로 바꿔 적는다
   (`health.url=http://192.168.0.21:8090/internal/launcher/health`). 앱은 `{base-path}/health`·`/shutdown` 을 그 런처 주소에서 온
   요청에만 답한다.

등록 결과는 런처 PC 의 `apps/<id>.properties` 에 `run.type=remote`, `remote.host`(앱 PC 주소), `remote.home`(앱 PC 의 작업 폴더)로
남는다. 런처 쪽 상태 파일은 `<런처 home>/remote/<id>/.launcher/` 에 둔다.

**제약사항**

- **같은 서브넷만** 받는다. 런처 PC 의 켜진 네트워크 인터페이스 주소와 접두사 길이(예: `192.168.0.10/24`)로 판정한다. 라우터를
  건너는 다른 대역, 다른 대역의 VPN 은 `403 not-local` 이다. 이 판정은 런처가 기동할 때 원격 앱 설정을 읽을 때도 한다 — 런처 PC 의
  주소가 바뀌어 서브넷이 달라지면 그 앱은 `CONFIG_ERROR` 가 된다.
- **IP 주소로만** 판정하고 기록한다. 앱 PC 의 IP 가 DHCP 로 바뀌면 다시 알림이 `409 id-taken` 이 된다(등록된 `remote.host` 와 다름).
  고정 IP(또는 DHCP 예약)를 쓰고, 바뀌었으면 런처 PC 에서 그 앱 파일을 지우고 런처를 재시작한 뒤 앱을 다시 실행한다.
- **TLS 가 없다.** 등록 응답의 앱 토큰, 런처의 종료 요청(`X-Launcher-Token`), 관리 API 가 내부망을 평문 HTTP 로 지난다. 같은 서브넷
  안의 엿보기는 받아들인 위험이다 — 원격 앱의 토큰은 조회 전용이라, 엿본 토큰으로 할 수 있는 것은 그 앱의 업데이트 정보 조회와
  그 앱에 종료 요청을 보내는 것이다. 관리 API 는 관리자 토큰(`launcher.token`)이 있어야 하지만 그 토큰도 평문으로 오가므로,
  `--ctl` 은 런처 PC 에서만 쓴다. 믿을 수 없는 사용자·기기가 있는 망에서는 켜지 않는다.
- **감지가 느리다.** 런처는 다른 PC 의 프로세스를 볼 수 없어 연속 무응답(기본 10분 × 3)으로만 죽음을 안다. 더 빨리 알고 싶으면
  `monitor.interval` 을 줄인다(모든 자동 등록 앱에 걸린다).
- **멈추기만 요청한다.** 강제 종료 수단이 없다. 앱이 종료 요청을 거절하거나 답하지 않으면 그 PC 에서 직접 멈춘다.
- **업데이트는 알림만** 한다. `APP_LAUNCHER_GITHUB_REPO` 를 주면 새 버전이 있는지 보이지만, 받기·교체는 그 PC 에서 한다
  (`APP_LAUNCHER_UPDATE_APPLY=auto` 는 무시하고 경고로 알린다). 버전은 앱이 알려 준 값이다.
- **런처가 재시작되면** 원격 앱을 곧바로 다시 확인한다 — 답하면 `running`, `health.startup-timeout`(기본 180초) 안에 답이 없으면
  `OFFLINE`. 앱이 다시 실행되면 다시 알림으로 감시가 돌아온다.
- 같은 PC 의 앱이 `APP_LAUNCHER_HOST` 에 런처 PC 의 LAN IP(= 자기 PC 의 IP)를 적으면 같은 PC 앱으로 등록된다.

### 7.4 사람이 쓴 설정의 앱을 손으로 먼저 띄웠을 때

런처가 띄울 앱(사람이 쓴 `apps/<id>.properties`)을 런처보다 먼저 손으로 실행했어도 두 개가 뜨지 않는다.

- 런처는 앱을 띄우기 직전에 `health.url` 을 한 번 묻는다. 이미 200 으로 답하면 띄우지 않고 `offline`
  ("already answering on health.url")으로 둔다. `--ctl start <id>` 는 `409 already-answering` 이다.
- 그 앱이 연동 라이브러리를 넣었으면 등록 요청을 보내고, 런처가 띄울 jar 와 같은 jar 로 실행했다면 런처가 그 프로세스에 붙는다
  (`adopted`). 그 뒤로는 설정대로 감시한다 — 죽으면 런처가 다시 띄운다.
- 연동 라이브러리가 없는 앱은 런처가 그 프로세스를 감시하지 않는다. 손으로 띄운 프로세스를 끝낸 뒤 `--ctl start <id>` 로 런처가
  띄우게 한다.
- 크래시 뒤 재시작은 이 확인을 하지 않는다.

### 7.5 자동 등록 끄기와 등록 해제

- 런처에서 전부 끄기: `register.enabled=false` → 모든 등록 요청이 `403 register-disabled`. 다른 PC 만 끄기: `register.remote=false`(기본).
- 앱에서 끄기: `APP_LAUNCHER_REGISTER=false` 또는 `app-launcher.register.enabled=false`.
- 등록 해제: 앱을 멈추고 `apps/<id>.properties` 를 지운 뒤 런처를 재시작한다. 앱이 다시 실행되면 또 등록되므로, 계속 빼 두려면 파일을
  지우지 말고 `enabled=false` 로 바꾼다(그러면 등록 요청에 `known` 으로만 답하고 감시하지 않는다).

### 7.6 등록이 안 될 때

앱 로그의 `[app-launcher]` 줄에 런처의 답이 남는다.

| 답 | 뜻 · 할 일 |
|---|---|
| `no launcher at http://…` | 런처에 연결이 안 된다 — 런처 실행 여부, `APP_LAUNCHER_HOST`/`PORT`, 방화벽, `api.bind` 확인. 1·2·4·8분 뒤 다시 시도하고 5회째에 그만둔다 |
| `not registering: …` | 앱 쪽에서 등록하지 않을 사유(꺼짐, id 없음, `java -jar` 아님, 서브넷 밖 주소 등) |
| `403 register-disabled` / `remote-disabled` | 런처의 `register.enabled` / `register.remote` 가 꺼져 있다 |
| `403 not-local` | 요청이 런처 PC 의 서브넷 밖에서 왔다 |
| `409 id-taken` | 같은 id 가 다른 폴더(또는 다른 PC)로 등록돼 있다 — 다른 `APP_LAUNCHER_APP_ID` 를 쓰거나 기존 파일을 정리 |
| `409 home-taken` | 같은 폴더를 다른 앱이 쓴다 |
| `409 jar-mismatch` | 런처가 띄우는 jar 와 다른 jar 로 실행했다(GitHub 등록 뒤 `versions/` 의 jar 를 써야 한다) |
| `409 already-running` | 런처가 이미 이 앱의 다른 프로세스를 감시 중이다 |
| `409 config-error` | 런처의 그 앱 설정 파일이 잘못됐다 — `--validate` |
| `429 too-many-registrations` | 1분에 새 등록 5개 상한 — 잠시 뒤 자동으로 다시 시도한다 |
| `400 bad-request` | 보낸 값이 설정 파일로 옮겨지지 않는다(큰따옴표가 든 인자, `${` 가 든 값 등) — 메시지에 항목이 있다 |
| `200 known` | `enabled=false` 이거나, 사람이 쓴 설정과 다른 jar 로 실행한 앱 — 런처 밖에서 그대로 돈다 |

## 8. OS 서비스 등록

서비스는 런처만 실행한다. 앱 프로세스는 런처가 별도로 관리한다. 서비스 실행 계정에 런처 home,
앱 home, 설정 파일 및 데이터 경로의 필요한 권한만 부여한다.

### 현재 사용자 계정으로 실행

전용 서비스 계정을 만들지 않으려면 아래 방법을 사용한다. 런처 home과 앱 파일은 현재 사용자가
읽고 쓸 수 있는 경로에 둔다.

#### Linux: systemd 사용자 서비스

`systemd --user` 서비스는 로그인한 사용자 권한으로 실행되며 시스템 유닛의 `User=` 설정은 필요 없다.
런처를 사용자의 home 아래 `app-launcher/`에 설치한 예시는 다음과 같다.

사용자 유닛 디렉터리를 만든다.

```sh
mkdir -p ~/.config/systemd/user
```

`~/.config/systemd/user/app-launcher.service` 파일에 다음 내용을 저장한다.

```ini
[Unit]
Description=app-launcher

[Service]
WorkingDirectory=%h/app-launcher
ExecStart=%h/app-launcher/launcher.sh --run
Restart=on-failure
KillMode=process

[Install]
WantedBy=default.target
```

현재 사용자로 서비스를 활성화하고 시작한다.

```sh
systemctl --user daemon-reload
systemctl --user enable --now app-launcher
systemctl --user status app-launcher
journalctl --user -u app-launcher -f
```

이 방식은 기본적으로 사용자 세션이 시작된 뒤 실행된다. 로그아웃 상태에서도 부팅 시 자동 시작해야
하면 관리자 권한으로 linger를 활성화한다.

```sh
sudo loginctl enable-linger "$USER"
```

#### Windows: WinSW를 현재 사용자로 실행

WinSW 서비스는 기본적으로 `LocalSystem` 계정으로 실행된다. 현재 사용자로 실행하려면 WinSW 서비스를
설치한 뒤 `services.msc`에서 `app-launcher` 서비스의 **속성 → 로그온**을 열고 **다음 계정으로 로그온**
을 선택한다. 로컬 계정은 `.\사용자이름`, 도메인 계정은 `도메인\사용자이름`을 입력하고 해당 계정의
암호를 지정한 다음 서비스를 다시 시작한다. 암호를 XML 설정 파일에 저장하지 않는다.

서비스 계정은 런처 home과 앱 경로에 필요한 권한이 있어야 하며, Windows에서 해당 계정에
**서비스로 로그온** 권한이 필요할 수 있다. 서비스는 대화형 사용자 세션과 분리되어 실행되므로
매핑된 네트워크 드라이브 대신 절대 경로를 사용한다.

### Linux: systemd

저장소의 [`examples/app-launcher.service`](../examples/app-launcher.service)를 참고한다.
예제는 `/opt/app-launcher`에 `app-launcher.jar`가 있고 `applauncher` 계정이 있는 배치를 전제로
한다. jar 이름이나 설치 경로가 다르면 유닛의 `ExecStart`와 `WorkingDirectory`를 맞춘다.

전용 서비스 계정을 만들고 런처 home을 준비한다. `useradd` 옵션은 배포판 정책에 맞게 조정한다.

```sh
sudo useradd --system --home-dir /opt/app-launcher --shell /usr/sbin/nologin applauncher
sudo install -d -o applauncher -g applauncher /opt/app-launcher/apps
sudo cp app-launcher-0.2.0.jar /opt/app-launcher/app-launcher.jar   # 릴리즈에서 받은 런처 jar
sudo chown -R applauncher:applauncher /opt/app-launcher
```

예제 유닛의 주요 값:

```ini
User=applauncher
WorkingDirectory=/opt/app-launcher
ExecStart=/usr/bin/java -jar /opt/app-launcher/app-launcher.jar --run --home /opt/app-launcher
Restart=on-failure
KillMode=process
```

저장소에서 유닛 파일을 `/etc/systemd/system/app-launcher.service`에 복사하고 서비스를 활성화한다.

```sh
sudo cp examples/app-launcher.service /etc/systemd/system/app-launcher.service
sudo systemctl daemon-reload
sudo systemctl enable --now app-launcher
sudo systemctl status app-launcher
sudo journalctl -u app-launcher -f
```

`KillMode=process`는 systemd가 런처와 함께 앱 프로세스까지 종료하지 않도록 하는 설정이다.
런처가 앱도 종료하게 하려면 `on-shutdown=stop-apps`를 사용한다.

### Windows: WinSW

저장소의 [`examples/app-launcher-winsw.xml`](../examples/app-launcher-winsw.xml)을 참고한다.
예제의 `%BASE%`는 WinSW 실행 파일이 있는 디렉터리다. 다음 파일을 같은 설치 디렉터리에 둔다.

```text
app-launcher.exe       # WinSW 실행 파일 이름
app-launcher.xml       # 서비스 정의 파일 이름
app-launcher.jar       # 런처 jar; XML의 이름과 일치해야 함
launcher.properties
apps\
```

버전이 붙은 배포 jar를 쓰려면 WinSW XML의 jar 경로도 실제 파일명으로 변경한다. 서비스 계정에서
`java`를 찾을 수 없으면 XML의 `<executable>`에 Java 실행 파일의 전체 경로를 지정한다.
관리자 권한 터미널에서 설치·시작한다.

```powershell
.\app-launcher.exe install
.\app-launcher.exe start
.\app-launcher.exe status
```

WinSW가 서비스 중지 때 자식 프로세스를 함께 종료하는지는 래퍼 설정과 환경에 따라 확인해야
한다. `on-shutdown=leave-running`은 런처가 앱에 중지를 요청하지 않는다는 뜻이지, OS 서비스
래퍼가 앱 프로세스에 영향을 주지 않는다는 보장은 아니다.

## 9. 운영 점검 및 변경

서비스 기동 뒤 설치 경로의 wrapper 또는 jar로 앱 상태를 확인한다.

```text
.\launcher.cmd --ctl status               # Windows
./launcher.sh --ctl status                # Linux/macOS
```

상태가 `CONFIG_ERROR` 또는 `FAILED`이면 런처 로그, 앱 설정, 앱 stdout 파일을 확인한다. `OFFLINE`은 자동 등록 앱이 죽었거나
답하지 않아 감시를 멈춘 상태다(7.1) — 앱을 다시 실행하거나 `--ctl start <id>` 로 다시 감시한다. 상태 옆의 `*` 는 승인 전 앱이다(7.2).
`api.port`를 바꾸면 `launcher.properties` 변경 후 런처 서비스를 재시작한다.

앱 설정(`apps/<id>.properties`)이 반영되는 때:

| 어떻게 바꿨나 | 반영 |
|---|---|
| 파일을 직접 고침 | 런처를 재시작한 뒤 |
| 웹 관리 화면의 설정 탭(설정 API `PUT /apps/{id}/config`) | 바로 — 런처가 기동 때와 같은 검사를 하고 파일을 줄 단위로 고친다(주석·순서는 그대로). 실행 설정(`java.opts`, `env.*` 등)은 앱의 다음 시작부터이고, 그 전까지 상태에 "재시작 필요"가 보인다. 정지 확인·백업·hook 은 다음 업데이트부터 |
| 자동 등록이 만든 새 앱, 승인(`--ctl approve`, 승인 탭) | 바로 |

설정 API 로 고치기 전 파일은 `history/apps/<id>/` 에 앱마다 최근 20개 남는다. 파일을 직접 고친 뒤 재시작하지 않은 채 화면에서
저장하면, 직접 고친 내용도 그때 함께 반영된다(화면이 미리 알린다). 설정 오류(`CONFIG_ERROR`) 앱도 설정 탭에서 고치면 런처
재시작 없이 바로 등록된다(중지 상태).

런처 자체는 자동 업데이트되지 않는다. 새 런처 버전으로 교체할 때는 서비스를 중지하고 jar를
교체한 뒤 서비스를 다시 시작한다. 이와 별개로 `--ctl update`는 등록된 **타깃 앱**을 업데이트한다.

## 10. 웹 관리 화면 (콘솔)

런처 PC와 **같은 서브넷**의 브라우저에서 앱 목록·상태·버전·새 버전을 보고, 시작·중지·재시작, 업데이트 확인·적용, 승인,
앱 설정 보기·고치기를 한다. 설계는 [DESIGN.md §9.7](DESIGN.md)에 있다.

- 콘솔은 런처에 들어 있지 않다. 런처가 띄우고 감독하는 **앱 하나**(Spring Boot)다 — 런처는 의존성 없이 그대로이고, 콘솔이 멈춰도
  런처와 앱은 그대로 돈다(그때는 `--ctl` 을 쓴다).
- LAN에 열리는 것은 콘솔뿐이다. 관리 API는 루프백에 그대로 두고, 콘솔이 `launcher.token` 으로 부른다. 브라우저는 토큰을 보지 않는다.
- **로그인이 없다.** 접속할 수 있는 범위(런처 PC의 서브넷)가 곧 권한이다. 아래 10.3을 읽고 쓴다.

### 10.1 설치

설치 ZIP으로 새로 설치했으면 **이미 설치돼 있다**(2절) — `--install` 이 `console/current.txt` 와 아래 `apps/console.properties` 를
만들고, 런처를 시작하면 콘솔도 함께 뜬다. 처음에는 **런처 PC에서만** 열린다: `http://127.0.0.1:7080/`.

```properties
# apps/console.properties — --install 이 쓴 초안 (있으면 다시 쓰지 않는다)
id=console
home=console                                          # 런처 home 기준
jar.name=app-launcher-console-{version}.jar           # console/versions/<버전>/ 의 jar
java.opts=-Xmx256m -Dfile.encoding=UTF-8
env.CONSOLE_LAUNCHER_HOME=C:/services/app-launcher    # launcher.properties · launcher.token 을 읽을 곳 (설치한 런처 home)
# env.CONSOLE_LISTEN=192.168.0.10                     # 루프백 말고 더 열 주소 — 이 PC 의 LAN IP
env.SERVER_PORT=7080
start.on-launcher-start=true
health.url=http://127.0.0.1:7080/internal/launcher/health
shutdown.url=http://127.0.0.1:7080/internal/launcher/shutdown
update.source=github                                  # 이 저장소의 릴리즈 — 새 콘솔이 나오면 업데이트로 보인다
update.github.repo=skax-sh-min/app-launcher
update.github.asset=app-launcher-console-{version}.jar
update.apply=manual
```

같은 서브넷에 열려면:

1. `apps/console.properties` 에서 `env.CONSOLE_LISTEN` 의 `#` 을 지우고 이 PC의 LAN IP를 적는다.
2. 방화벽에서 같은 서브넷만 콘솔 포트로 들어오게 연다.

   ```powershell
   New-NetFirewallRule -DisplayName "app-launcher console" -Direction Inbound -Protocol TCP -LocalPort 7080 -RemoteAddress LocalSubnet -Action Allow
   ```
   Linux(ufw)라면 `sudo ufw allow from 192.168.0.0/24 to any port 7080 proto tcp`.
3. 런처를 재시작한다(앱 파일을 손으로 고친 것은 재시작 때 읽는다 — 9절). `--ctl status` 에 `console running` 이 보이면 브라우저로
   `http://192.168.0.10:7080/` 을 연다. 런처 PC의 콘솔 설정 탭에서 고치면 재시작 없이 다음 콘솔 시작부터 반영된다.

- **콘솔을 쓰지 않으려면** `apps/console.properties` 에 `enabled=false` 를 적는다. 파일을 지우면 다음 `--install` 이 다시 만든다.
- **0.2.0 전 런처를 업그레이드했다면**(런처 jar 만 바꿨다면) 콘솔이 없다. 새 설치 ZIP의 `console\` 폴더를 런처 home 에 풀어 넣고
  `launcher.cmd --install` 을 다시 실행한다 — 기존 설정은 그대로 두고 콘솔만 더한다. 그 뒤 런처를 재시작한다.
- 콘솔은 **런처가 띄워야** 한다. `launcher.token` 은 런처 서비스 계정만 읽을 수 있어서, 다른 사용자가 손으로 띄운 콘솔은
  "런처에 연결할 수 없음"을 보인다.
- **콘솔 업데이트**는 보통의 앱 업데이트다. 이 저장소에 새 릴리즈가 나오면 콘솔 앱에 새 버전이 보이고, 콘솔 화면(콘솔 앱의 업데이트 탭)이나
  `--ctl update apply console` 로 적용한다 — 런처가 콘솔을 멈추고 바꾼 뒤 다시 띄우며, 뜨지 않으면 되돌린다. 적용하는 동안 화면이 잠시 끊긴다.
  폐쇄망이면 `update.source=folder` 로 바꾸고 릴리즈의 `app-launcher-console-<버전>.jar` 와 `.sha256` 을 그 폴더에 둔다(DESIGN §7.8).
- 화면에서 콘솔 자신을 멈추면 다시 켜는 것은 런처 PC의 `--ctl start console` 로만 된다.
- 런처가 설정 API를 모르는 옛 버전이면 설정 탭은 안내만 보인다(콘솔은 런처의 `GET /launcher` 의 `features` 를 본다).

### 10.2 콘솔 설정

`apps/console.properties` 의 `env.*` 로 준다. 바꾼 뒤에는 콘솔을 재시작한다.

| 환경변수 | 기본 | 뜻 |
|---|---|---|
| `CONSOLE_LAUNCHER_HOME` | (필수) | 런처 home. `launcher.properties` 의 `api.bind`·`api.port` 로 관리 API 주소를 정하고 `launcher.token` 을 읽는다 |
| `CONSOLE_LISTEN` | (없음) | 루프백 말고 더 열 주소들(쉼표). **루프백(`127.0.0.1`)은 늘 연다** — 런처의 상태 확인·종료 요청이 루프백으로 온다. `0.0.0.0` 은 모든 인터페이스(VPN 포함)에 열리므로 경고가 남는다 |
| `SERVER_PORT` | `7080` | |
| `CONSOLE_ALLOW` | `subnet` | 접속을 받는 범위. `subnet` = 이 PC의 켜진 인터페이스와 같은 서브넷. 또는 CIDR 목록(`192.168.0.0/24,10.20.0.0/16`), 섞어도 된다. 루프백은 늘 받는다. 밖이면 `403` |
| `CONSOLE_HOSTS` | (없음) | 주소창에 쓸 이름(쉼표). IP 주소와 `localhost` 는 늘 받는다. 예: `launcher-pc,launcher-pc.corp.local` — 적지 않은 이름으로 열면 `403`(DNS 리바인딩 방지) |
| `CONSOLE_LOCAL_EDIT` | `true` | 런처 PC에서 실행 설정 고치기·승인·환경변수 값 보기를 할지(10.3) |

- 프록시(역방향 프록시·`X-Forwarded-For` 등)를 앞에 두지 않는다 — 접속 주소로 범위와 런처 PC를 가르므로 프록시를 거친 요청은 `403` 이다.
- TLS 는 없다. 관리 토큰과 환경변수 값은 LAN 으로 나가지 않는다.

### 10.3 어디서 무엇을 할 수 있나

| 어디서 | 할 수 있는 일 |
|---|---|
| 허용 범위 밖 | 없다(`403`) |
| LAN(같은 서브넷) | 보기 전부(환경변수 값은 가림) · 시작·중지·재시작 · 업데이트 확인·적용·취소 · 실행과 관계없는 설정(감시·재시작·선후 관계·업데이트 정책 등) 고치기 |
| 런처 PC(`http://127.0.0.1:7080`) | 위 전부 + 🔒 실행 설정(java·옵션·인자·jar·환경변수·업데이트 소스·백업·hook) 고치기 · 승인 · 환경변수 값 보기 |

- "런처 PC"는 **접속 주소가 루프백인가**로 판정한다. 런처 PC에서도 LAN 주소로 열면 LAN이다. 화면 위쪽에 `접속 LAN` / `접속 런처 PC` 가 보인다.
- 실행 설정을 런처 PC로 묶는 까닭: 로그인이 없으므로, 그렇지 않으면 같은 서브넷의 누구나 실행 설정을 바꿔 런처 서비스 계정으로
  명령을 실행할 수 있다. 판정은 서버가 한다 — LAN 에서 보내 오면 `403 launcher-pc-only`.
- 다른 사람도 로그인하는 런처 PC(공용 서버·원격 데스크톱)에서는 `CONSOLE_LOCAL_EDIT=false` 로 둔다. 그 사람도 루프백으로 들어오기
  때문이다. 그러면 런처 PC도 LAN과 같아지고, 실행 설정과 승인은 파일과 `--ctl` 로만 한다.
- 받아들인 위험: 같은 서브넷의 누구나 앱을 멈추고 켜고, 이미 정한 소스의 업데이트를 적용하고, 감시 규칙을 바꿀 수 있다. 누가 했는지는
  접속 주소로만 남는다 — 콘솔 로그에 작업마다 접속 주소가 남고, 설정 변경은 런처 로그에도
  `config changed via the admin API (<주소>)` 로 남는다. 믿을 수 없는 사용자·기기가 있는 망에서는
  `CONSOLE_LISTEN` 을 비워 런처 PC 에서만 연다.

### 10.4 화면

- **대시보드** `/` — 요약 카드(전체·실행 중·문제·승인 대기·업데이트, 누르면 그 상태만), 설정 오류 경고, 앱 표(상태·종류·현재 → 최신
  버전·상태 확인·선후 관계)와 행마다 ⋮ 메뉴(시작·재시작·중지). 5초마다 새로 읽는다. 기대는 앱이 도는 앱을 멈추면 함께 멈출지 묻는다.
- **앱 상세** — 위쪽 상태 머리와 탭:
  - 개요: 상태 확인 결과, 크래시 수, 선후 관계, 등록 정보.
  - 업데이트: [지금 확인], [적용…](정지 확인을 기다리지 않음은 따로 체크), 진행 단계, 정지 확인을 기다리는 동안 [취소], 마지막 결과.
  - 설정: 무리별 칸 — 칸을 비우면 기본값, 바꾸면 런처가 바로 검사해 칸 밑에 오류를 보인다. [저장…] 에서 바뀔 내용(지금 값 · 새 값 ·
    반영 시점)을 확인한 뒤 저장한다. 화면을 연 뒤 누가 파일을 고쳤으면 저장하지 않고 새로 읽게 한다. 파일 원문도 볼 수 있다.
  - 로그: 앱 출력의 끝 200·500·2000줄, [따라가기].
  - 승인: 승인 대기 앱만 — 실행할 jar·크기·SHA-256·소유자·java·옵션과 경고. 런처 PC 에서 앱 id 를 입력해야 승인된다.
- 런처에 연결되지 않으면 화면 위쪽에 "연결할 수 없음"이 보이고 마지막으로 받은 정보를 그대로 둔다.

## 관련 문서

- [타깃 앱 API 참조](TARGET-APP-API.md): 앱과 런처 간 HTTP API 계약
- [Java 앱 연동 가이드](JAVA-APP-INTEGRATION.md): Java 의존성 추가와 앱 코드 연동
- [설계 문서](DESIGN.md): 전체 설정 키·기본값·운영 동작

