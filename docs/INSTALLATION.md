# app-launcher 설치·운영 가이드

Windows 또는 Linux에서 `app-launcher`를 설치하고, 앱을 등록해 서비스로 운영하는 절차다.
런처 설정 전체는 [DESIGN.md](DESIGN.md)를, 타깃 앱 연동은
[TARGET-APP-API.md](TARGET-APP-API.md)와 [JAVA-APP-INTEGRATION.md](JAVA-APP-INTEGRATION.md)를 참고한다.

## 1. 준비 사항

- 런처 실행 호스트에 Java 21 이상을 설치한다.
- 앱을 등록하고 업데이트할 때 런처 서비스 계정이 앱의 jar·설정·데이터 경로에 접근할 수 있어야 한다.
- 관리 API는 기본적으로 `127.0.0.1:7070`에서만 열린다. 원격으로 노출하지 않는 것을 권장한다.

Java 설치를 확인한다.

```text
java -version
```

서비스 계정에서 실행할 때도 동일한 Java 21 이상이 `PATH` 또는 `JAVA_HOME`으로 확인되어야 한다.

## 2. 런처 파일 설치

### 설치 ZIP 사용 (권장)

`launcher/target/app-launcher-<버전>-install.zip` 또는 배포된 설치 ZIP을 원하는 설치 디렉터리에
푼다. ZIP에는 `launcher.cmd`, `launcher.sh`, `app-launcher-<버전>.jar`만 들어 있다. Windows와
Linux/macOS에서 각 파일의 실행 스크립트를 사용한다.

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
만든다. 기존 설정과 앱 파일은 덮어쓰지 않는다. `launcher.token`은 설치 시 만들지 않고
런처를 처음 실행할 때 생성한다.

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
패키징이 끝나면 바로 설치할 수 있는 `launcher/target/app-launcher-<버전>-install.zip`도 생성된다.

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
  앱 설정의 명령으로 서비스 계정 권한을 얻을 수 있으므로 경고가 사라질 때까지 권한을 고친다.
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
java -jar C:\services\app-launcher\app-launcher-0.1.1.jar --validate --home C:\services\app-launcher
```

검사 결과에 각 앱의 `ok`, 경고 또는 `ERROR`가 표시된다. 오류가 있으면 해당 앱 설정을 수정한 뒤
다시 검사한다. 기존 `validate`, `run`, `ctl`, `add-app` 명령도 호환성을 위해 사용할 수 있다.

런처를 포그라운드에서 시험 실행한다.

```powershell
java -jar C:\services\app-launcher\app-launcher-0.1.1.jar --run --home C:\services\app-launcher
```

다른 터미널에서 상태를 조회한다.

```powershell
java -jar C:\services\app-launcher\app-launcher-0.1.1.jar --ctl --home C:\services\app-launcher status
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

## 7. OS 서비스 등록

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
sudo cp app-launcher-0.1.1.jar /opt/app-launcher/app-launcher.jar   # 릴리즈에서 받은 런처 jar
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

## 8. 운영 점검 및 변경

서비스 기동 뒤 설치 경로의 wrapper 또는 jar로 앱 상태를 확인한다.

```text
.\launcher.cmd --ctl status               # Windows
./launcher.sh --ctl status                # Linux/macOS
```

상태가 `CONFIG_ERROR` 또는 `FAILED`이면 런처 로그, 앱 설정, 앱 stdout 파일을 확인한다.
`api.port`를 바꾸면 `launcher.properties` 변경 후 런처 서비스를 재시작한다. 앱 설정을 바꾼 경우도
현재 1단계에서는 런처 재시작 후 반영된다.

런처 자체는 자동 업데이트되지 않는다. 새 런처 버전으로 교체할 때는 서비스를 중지하고 jar를
교체한 뒤 서비스를 다시 시작한다. 이와 별개로 `--ctl update`는 등록된 **타깃 앱**을 업데이트한다.

## 관련 문서

- [타깃 앱 API 참조](TARGET-APP-API.md): 앱과 런처 간 HTTP API 계약
- [Java 앱 연동 가이드](JAVA-APP-INTEGRATION.md): Java 의존성 추가와 앱 코드 연동
- [설계 문서](DESIGN.md): 전체 설정 키·기본값·운영 동작

