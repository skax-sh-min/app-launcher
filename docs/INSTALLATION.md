# app-launcher 설치·운영 가이드

Ubuntu·라즈베리파이OS, macOS, Windows에서 `app-launcher`를 설치하고, 앱을 등록해 서비스로 운영하는 절차다.
런처 설정 전체는 [DESIGN.md](DESIGN.md)를, 타깃 앱 연동은
[TARGET-APP-API.md](TARGET-APP-API.md)와 [JAVA-APP-INTEGRATION.md](JAVA-APP-INTEGRATION.md)를 참고한다.

## 1. 준비 사항

- 런처 실행 호스트에 Java 21 이상을 설치한다. OS별 설치 명령은 [2절](#2-os별-설치)에 있다.
- 앱을 등록하고 업데이트할 때 런처 서비스 계정이 앱의 jar·설정·데이터 경로에 접근할 수 있어야 한다.
- 관리 API는 기본적으로 `127.0.0.1:7070`에서만 열린다. 원격으로 노출하지 않는 것을 권장한다. 다른 PC에서 앱 상태를 보고
  다루려면 관리 API 대신 [웹 관리 화면](#10-웹-관리-화면-콘솔)을 연다.

Java 설치를 확인한다.

```text
java -version
```

서비스 계정에서 실행할 때도 동일한 Java 21 이상이 `PATH` 또는 `JAVA_HOME`으로 확인되어야 한다.

## 2. OS별 설치

처음부터 서비스 등록까지 OS마다 한 절로 적었다. 자기 OS의 절만 위에서부터 차례로 따라 하면 된다.

| OS | 절 | 설치 폴더(예) | 서비스 |
|---|---|---|---|
| Ubuntu 22.04 · 24.04 · 26.04, 라즈베리파이OS | [2.1](#21-ubuntu--라즈베리파이os) | `/opt/app-launcher` | systemd, 전용 계정 `applauncher` |
| macOS (Apple Silicon — M5 등) | [2.2](#22-macos-apple-silicon) | `~/app-launcher` | launchd LaunchAgent, 로그인한 사용자 |
| Windows 10 · 11 (CMD) | [2.3](#23-windows-cmd) | `C:\services\app-launcher` | WinSW, LocalSystem |

- **받는 파일은 하나다.** [GitHub 릴리즈](https://github.com/skax-sh-min/app-launcher/releases)의
  `app-launcher-<버전>-install.zip`에 런처 jar, `launcher.cmd`, `launcher.sh`, 웹 관리 화면이 모두 들어 있고, 모든 OS와 CPU(x64·ARM)가
  같은 파일을 쓴다. 아래 예는 `0.2.0`이다 — 새 버전이면 버전 숫자만 바꾼다.
- **서비스를 멈출 때 앱이 어떻게 되는지는 OS마다 다르다.** [8절](#8-os-서비스-등록)의 표를 먼저 보고 정한다.

### 2.1 Ubuntu · 라즈베리파이OS

두 OS는 Java 설치(1단계)만 다르고 나머지는 같다. 라즈베리파이는 64비트 OS를 권장한다(`uname -m`이 `aarch64`).

**1) Java 21과 도구 설치**

OS 버전을 확인한다.

```sh
grep PRETTY_NAME /etc/os-release
```

| OS | Java 21 패키지 |
|---|---|
| Ubuntu 22.04 · 24.04 · 26.04 | 기본 저장소의 `openjdk-21-jre-headless` |
| 라즈베리파이OS — Debian 13 (trixie) 기반, 현재 버전 | 기본 저장소의 `openjdk-21-jre-headless` |
| 라즈베리파이OS — Debian 12 (bookworm) 기반, 64비트 | 기본 저장소에는 17까지만 있다 → 아래 Temurin 저장소 |
| 라즈베리파이OS — Debian 12 (bookworm) 기반, 32비트 (Legacy) | 두 저장소 모두에 없다 → 현재 버전의 라즈베리파이OS(64비트 권장)로 새로 설치한다 |

Ubuntu와 trixie 기반 라즈베리파이OS:

```sh
sudo apt update
sudo apt install -y openjdk-21-jre-headless curl unzip
```

bookworm 기반 64비트 라즈베리파이OS는 Eclipse Temurin 저장소를 더해서 설치한다.

```sh
sudo apt update
sudo apt install -y wget gpg curl unzip
wget -qO - https://packages.adoptium.net/artifactory/api/gpg/key/public | gpg --dearmor | sudo tee /etc/apt/trusted.gpg.d/adoptium.gpg > /dev/null
echo "deb https://packages.adoptium.net/artifactory/deb bookworm main" | sudo tee /etc/apt/sources.list.d/adoptium.list
sudo apt update
sudo apt install -y temurin-21-jre
```

버전이 21 이상인지 확인한다. 다른 버전이 나오면 `sudo update-alternatives --config java`로 21을 고른다.

```sh
java -version
```

**2) 내려받기와 체크섬 확인**

```sh
VER=0.2.0
cd /tmp
curl -fLO https://github.com/skax-sh-min/app-launcher/releases/download/v$VER/app-launcher-$VER-install.zip
curl -fLO https://github.com/skax-sh-min/app-launcher/releases/download/v$VER/SHA256SUMS
sha256sum --check --ignore-missing SHA256SUMS
```

`app-launcher-0.2.0-install.zip: OK`가 나와야 한다.

**3) 전용 계정을 만들고 설치 폴더에 풀기**

```sh
sudo useradd --system --user-group --home-dir /opt/app-launcher --shell /usr/sbin/nologin applauncher
sudo mkdir -p /opt/app-launcher
sudo unzip /tmp/app-launcher-$VER-install.zip -d /opt/app-launcher
sudo chown -R applauncher:applauncher /opt/app-launcher
sudo chmod 750 /opt/app-launcher
```

**4) 기본 구조 만들기와 설정 검사**

폴더를 `applauncher`만 쓰게 했으므로, 앞으로 런처 명령은 모두 `sudo -u applauncher`로 실행한다.

```sh
sudo -u applauncher /opt/app-launcher/launcher.sh --install
sudo -u applauncher /opt/app-launcher/launcher.sh --validate
```

`launcher.properties: ok`와 `ok      console`이 보이면 된다. 메모리가 작은 라즈베리파이에서 웹 관리 화면이 필요 없으면
`/opt/app-launcher/apps/console.properties`에 `enabled=false`를 더한다(콘솔은 힙을 최대 256MB 쓴다).

**5) systemd 서비스 등록**

`launcher.sh`를 실행하므로 런처를 업그레이드해도 유닛 파일은 고치지 않는다. 아래를 통째로 붙여 넣는다.

```sh
sudo tee /etc/systemd/system/app-launcher.service > /dev/null <<'UNIT'
[Unit]
Description=app-launcher
Wants=network-online.target
After=network-online.target

[Service]
User=applauncher
WorkingDirectory=/opt/app-launcher
ExecStart=/opt/app-launcher/launcher.sh --run
Restart=on-failure
RestartSec=10
# 런처만 멈추고 앱은 그대로 둔다
KillMode=process
# Java 는 정상으로 멈춰도 143 으로 끝난다. 없으면 중지할 때마다 failed 로 보인다
SuccessExitStatus=143

[Install]
WantedBy=multi-user.target
UNIT
sudo systemctl daemon-reload
sudo systemctl enable --now app-launcher
```

**6) 확인**

```sh
systemctl status app-launcher --no-pager
sudo -u applauncher /opt/app-launcher/launcher.sh --ctl status
```

`console`이 `running`이면 끝이다. 뜨는 데 몇 초 걸리고 라즈베리파이에서는 더 걸린다. 문제가 있으면 로그를 본다.

```sh
sudo journalctl -u app-launcher -n 50 --no-pager
```

웹 관리 화면은 처음에 그 PC에서만 열린다(`http://127.0.0.1:7080/`). 모니터가 없는 서버나 라즈베리파이라면 **내 PC에서** SSH 터널을 열고
내 PC의 브라우저로 같은 주소를 연다. 이렇게 열면 런처 PC에서 연 것과 같은 권한이다.

```sh
ssh -L 7080:127.0.0.1:7080 사용자@서버주소
```

같은 서브넷에 계속 열어 두려면 [10.1](#101-설치)을, 앱 등록은 [4절](#4-앱-등록)을 본다. 등록할 앱의 폴더도 `applauncher`가 읽고 쓸 수 있어야 한다.

**업그레이드** — 새 런처 jar를 폴더에 넣고 다시 시작한다. 버전이 가장 높은 jar가 실행되고, 돌던 앱은 그대로 이어진다.

```sh
VER=새버전
cd /tmp
curl -fLO https://github.com/skax-sh-min/app-launcher/releases/download/v$VER/app-launcher-$VER.jar
sudo install -o applauncher -g applauncher -m 644 app-launcher-$VER.jar /opt/app-launcher/
sudo systemctl restart app-launcher
```

**제거** — 앱을 먼저 멈춘다. 마지막 두 줄은 앱 설정과, 설치 폴더 안에 둔 앱·데이터까지 지우므로 필요한 것을 옮긴 뒤 실행한다.

```sh
sudo -u applauncher /opt/app-launcher/launcher.sh --ctl stop --all
sudo systemctl disable --now app-launcher
sudo rm /etc/systemd/system/app-launcher.service
sudo systemctl daemon-reload
sudo rm -r /opt/app-launcher
sudo userdel applauncher
```

### 2.2 macOS (Apple Silicon)

macOS 27(Golden Gate)과 M5 등 Apple Silicon Mac 기준이다. 런처와 앱은 로그인한 사용자 권한으로 돈다. 명령은 **터미널** 앱에 입력한다.

**1) Java 21 설치**

[Homebrew](https://brew.sh)가 있으면 다음 한 줄이다. 설치 중에 Mac 로그인 암호를 묻는다.

```sh
brew install --cask temurin@21
```

Homebrew가 없으면 [Adoptium](https://adoptium.net/temurin/releases/?version=21&os=mac&arch=aarch64)에서 macOS **aarch64** `.pkg`를 받아 설치한다.
`brew install openjdk@21`은 macOS가 바로 찾지 못하는 위치에 설치되므로 여기서는 쓰지 않는다.

```sh
/usr/libexec/java_home -v 21
java -version
```

첫 줄이 `/Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home`처럼 나와야 한다.

**2) 내려받기와 체크섬 확인**

```sh
VER=0.2.0
mkdir -p ~/app-launcher
cd ~/app-launcher
curl -fLO https://github.com/skax-sh-min/app-launcher/releases/download/v$VER/app-launcher-$VER-install.zip
curl -fLO https://github.com/skax-sh-min/app-launcher/releases/download/v$VER/SHA256SUMS
shasum -a 256 --check --ignore-missing SHA256SUMS
```

`app-launcher-0.2.0-install.zip: OK`가 나와야 한다.

- 설치 폴더를 `문서`·`데스크탑`·`다운로드` 안에 두지 않는다. macOS가 백그라운드 프로그램의 접근을 막는 폴더다.
- 브라우저로 받은 ZIP은 "확인되지 않은 개발자" 경고로 막힐 수 있다. 압축을 푼 뒤 격리 표시를 지운다:
  `xattr -dr com.apple.quarantine ~/app-launcher`. 위처럼 `curl`로 받으면 필요 없다.

**3) 풀고 기본 구조 만들기**

```sh
unzip app-launcher-$VER-install.zip
rm app-launcher-$VER-install.zip SHA256SUMS
chmod 700 ~/app-launcher
./launcher.sh --install
./launcher.sh --validate
```

`launcher.properties: ok`와 `ok      console`이 보이면 된다.

**4) launchd 등록 (로그인하면 자동 시작)**

아래를 통째로 붙여 넣는다. 사용자 폴더와 Java 경로는 자동으로 채워진다.

```sh
mkdir -p ~/Library/LaunchAgents
cat > ~/Library/LaunchAgents/com.applauncher.launcher.plist <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>Label</key><string>com.applauncher.launcher</string>
  <key>ProgramArguments</key>
  <array>
    <string>$HOME/app-launcher/launcher.sh</string>
    <string>--run</string>
  </array>
  <key>WorkingDirectory</key><string>$HOME/app-launcher</string>
  <key>EnvironmentVariables</key>
  <dict>
    <key>JAVA_HOME</key><string>$(/usr/libexec/java_home -v 21)</string>
  </dict>
  <key>RunAtLoad</key><true/>
  <key>KeepAlive</key>
  <dict>
    <key>SuccessfulExit</key><false/>
  </dict>
  <key>AbandonProcessGroup</key><true/>
  <key>StandardOutPath</key><string>$HOME/app-launcher/logs/launchd.log</string>
  <key>StandardErrorPath</key><string>$HOME/app-launcher/logs/launchd.log</string>
</dict>
</plist>
PLIST
plutil -lint ~/Library/LaunchAgents/com.applauncher.launcher.plist
launchctl bootstrap gui/$(id -u) ~/Library/LaunchAgents/com.applauncher.launcher.plist
```

- `AbandonProcessGroup`이 없으면 launchd가 런처를 멈출 때 앱까지 함께 끝낸다. 지우지 않는다.
- `launchd.log`는 자동으로 정리되지 않는다. 커지면 비운다: `: > ~/app-launcher/logs/launchd.log`. 날짜별 런처 로그는 `logs/launcher-<날짜>.log`에 따로 남는다.
- 로그인 항목 알림이 뜨면 허용한다. 껐다면 **시스템 설정 → 일반 → 로그인 항목 및 확장 프로그램**에서 다시 켠다.

**5) 확인**

```sh
~/app-launcher/launcher.sh --ctl status
open http://127.0.0.1:7080/
```

`console`이 `running`이면 끝이다. 안 뜨면 `tail -n 50 ~/app-launcher/logs/launchd.log`를 본다. 이어서 [4절](#4-앱-등록)대로 앱을 등록한다.

- Mac이 잠자면 앱도 멈춘다. 계속 돌려야 하면 **시스템 설정**에서 자동 잠자기를 끈다.
- LaunchAgent는 로그인해야 시작하고 로그아웃하면 끝난다. 로그인 없이 돌리려면 [8.2](#82-다른-계정으로-실행)의 LaunchDaemon을 쓴다.

**중지와 다시 시작**

```sh
launchctl bootout gui/$(id -u)/com.applauncher.launcher
```

```sh
launchctl bootstrap gui/$(id -u) ~/Library/LaunchAgents/com.applauncher.launcher.plist
```

중지 직후 시작하면 `Bootstrap failed: 5: Input/output error`가 날 수 있다. 몇 초 뒤 다시 실행한다.

**업그레이드** — 위 명령으로 중지하고, 새 jar를 넣은 뒤 다시 시작한다.

```sh
VER=새버전
cd ~/app-launcher
curl -fLO https://github.com/skax-sh-min/app-launcher/releases/download/v$VER/app-launcher-$VER.jar
```

**제거** — 마지막 줄은 앱 설정과, 설치 폴더 안에 둔 앱·데이터까지 지우므로 필요한 것을 옮긴 뒤 실행한다.

```sh
~/app-launcher/launcher.sh --ctl stop --all
launchctl bootout gui/$(id -u)/com.applauncher.launcher
rm ~/Library/LaunchAgents/com.applauncher.launcher.plist
rm -r ~/app-launcher
```

### 2.3 Windows (CMD)

Windows 10·11의 **명령 프롬프트(CMD)** 기준이다. 시작 메뉴에서 `cmd`를 찾아 **관리자 권한으로 실행**하고, 모든 단계를 그 창에서 한다.
PowerShell에는 그대로 붙여 넣지 않는다(`%변수%`와 `^`의 뜻이 다르다).

**1) Java 21 설치**

```bat
winget install --id EclipseAdoptium.Temurin.21.JRE -e
```

`winget`이 없으면 [Adoptium](https://adoptium.net/temurin/releases/?version=21&os=windows&arch=x64&package=jre)에서 `.msi`를 받아 설치하고,
설치 화면에서 **JAVA_HOME 변수 설정**도 켠다. 설치가 끝나면 **관리자 CMD 창을 새로 열고** 확인한다.

```bat
java -version
echo %JAVA_HOME%
```

버전이 21 이상이고 `JAVA_HOME`에 경로가 나와야 한다. `%JAVA_HOME%`이 그대로 나오면 설정되지 않은 것이다. 런처는 `JAVA_HOME`을 `PATH`보다
먼저 쓰므로, 옛 Java를 가리키고 있으면 21 경로로 바꾼다.

**2) 폴더를 만들고 권한 좁히기**

`C:\` 아래 새 폴더는 일반 사용자도 고칠 수 있는 경우가 많다. 먼저 SYSTEM과 Administrators만 남긴다.

```bat
mkdir C:\services\app-launcher
icacls C:\services\app-launcher /inheritance:r /grant:r "*S-1-5-18:(OI)(CI)F" "*S-1-5-32-544:(OI)(CI)F"
cd /d C:\services\app-launcher
```

**3) 내려받기와 체크섬 확인**

```bat
set VER=0.2.0
curl.exe -fLO https://github.com/skax-sh-min/app-launcher/releases/download/v%VER%/app-launcher-%VER%-install.zip
curl.exe -fLO https://github.com/skax-sh-min/app-launcher/releases/download/v%VER%/SHA256SUMS
certutil -hashfile app-launcher-%VER%-install.zip SHA256
findstr install.zip SHA256SUMS
```

마지막 두 명령이 보여 준 해시가 같아야 한다.

**4) 풀고 기본 구조 만들기**

```bat
%SystemRoot%\System32\tar.exe -xf app-launcher-%VER%-install.zip
del app-launcher-%VER%-install.zip SHA256SUMS
.\launcher.cmd --install
.\launcher.cmd --validate
```

`launcher.properties: ok`와 `ok      console`이 보이면 된다. `launcher.cmd`를 배치 파일 안에서 부를 때는 앞에 `call`을 붙인다.

**5) WinSW로 서비스 등록**

[WinSW](https://github.com/winsw/winsw/releases)는 일반 프로그램을 Windows 서비스로 돌려 주는 실행 파일이다. 런처 폴더에
`app-launcher.exe`라는 이름으로 받는다(ARM PC는 `WinSW-arm64.exe`).

```bat
curl.exe -fL -o app-launcher.exe https://github.com/winsw/winsw/releases/download/v2.15.0/WinSW-x64.exe
notepad app-launcher.xml
```

메모장에서 새로 만들기를 고르고 아래를 붙여 넣어 저장한다. jar 이름의 버전은 실제 파일과 같아야 한다.

```xml
<service>
  <id>app-launcher</id>
  <name>app-launcher</name>
  <description>Runs registered apps, checks liveness, applies updates.</description>
  <executable>%JAVA_HOME%\bin\java.exe</executable>
  <arguments>-jar "%BASE%\app-launcher-0.2.0.jar" --run --home "%BASE%"</arguments>
  <workingdirectory>%BASE%</workingdirectory>
  <logpath>%BASE%\logs</logpath>
  <log mode="roll-by-size"><sizeThreshold>10240</sizeThreshold><keepFiles>5</keepFiles></log>
  <onfailure action="restart" delay="10 sec"/>
  <stoptimeout>120 sec</stoptimeout>
</service>
```

**WinSW는 서비스를 멈출 때 런처가 띄운 앱까지 끝낸다**(런처의 `leave-running` 설정과 관계없다). 앱이 정상 종료 절차를 밟도록 런처가 먼저
멈추게 한다 — `notepad launcher.properties`로 열어 다음 줄을 바꾼다.

```properties
on-shutdown=stop-apps
```

등록하고 시작한다.

```bat
.\app-launcher.exe install
.\app-launcher.exe start
.\app-launcher.exe status
```

**6) 확인**

```bat
.\launcher.cmd --ctl status
start http://127.0.0.1:7080/
```

`console`이 `running`이면 끝이다. 뜨는 데 몇 초 걸린다. 이어서 [4절](#4-앱-등록)대로 앱을 등록한다.

- 서비스가 시작되지 않으면 `logs\app-launcher.wrapper.log`(WinSW)와 `logs\app-launcher.out.log`(런처 출력)를 본다.
- Java를 막 설치했다면 서비스가 새 `JAVA_HOME`을 아직 모를 수 있다. PC를 다시 시작하거나 XML의 `<executable>`에 `java.exe`의 전체 경로를 적는다.
- `--ctl`은 관리자 CMD에서 실행한다. 토큰 파일을 관리자와 SYSTEM만 읽을 수 있다.
- 서비스는 SYSTEM 계정으로 돈다. 다른 계정으로 돌리려면 [8.2](#82-다른-계정으로-실행)를 본다.

**업그레이드** — 앱도 함께 멈췄다가 다시 뜬다. `app-launcher.xml`의 jar 버전을 꼭 바꾼다.

```bat
cd /d C:\services\app-launcher
set VER=새버전
curl.exe -fLO https://github.com/skax-sh-min/app-launcher/releases/download/v%VER%/app-launcher-%VER%.jar
.\app-launcher.exe stop
notepad app-launcher.xml
.\app-launcher.exe start
```

**제거** — 마지막 줄은 앱 설정과, 설치 폴더 안에 둔 앱·데이터까지 지우므로 필요한 것을 옮긴 뒤 실행한다.

```bat
cd /d C:\services\app-launcher
.\app-launcher.exe stop
.\app-launcher.exe uninstall
cd /d C:\
rmdir /s C:\services\app-launcher
```

### 2.4 런처 jar만 받거나 소스에서 빌드할 때

- **jar만**: 릴리즈의 `app-launcher-<버전>.jar`만으로도 돈다(웹 관리 화면은 없다). 감싸기 스크립트 없이
  `java -jar app-launcher-<버전>.jar --install --home <설치 폴더>`처럼 실행한다. 스크립트를 함께 쓰려면 버전이 붙은 파일 이름을 그대로 둔다 —
  스크립트가 같은 폴더의 `app-launcher-<버전>.jar`에서 가장 높은 버전을 찾는다.
- **소스에서**: Java 21만 있으면 된다. Maven은 프로젝트의 Maven Wrapper가 정해진 버전을 받아 쓴다.

  ```text
  .\mvnw.cmd package          Windows
  sh ./mvnw package           Linux · macOS
  ```

  끝나면 `dist/target/app-launcher-<버전>-install.zip`이 생긴다. 릴리즈 ZIP 대신 이 파일로 위 절차를 그대로 따른다.
  릴리즈를 만드는 절차는 [RELEASE.md](RELEASE.md), 앱에 넣는 연동 라이브러리는 [Java 앱 연동 가이드](JAVA-APP-INTEGRATION.md)에 있다.

`--install`은 `launcher.properties`, `apps/`, `logs/`와 웹 관리 화면 설정(`console/current.txt`, `apps/console.properties`)을 만든다.
이미 있는 파일은 덮어쓰지 않으므로 다시 실행해도 된다. `launcher.token`은 런처를 처음 실행할 때 생긴다.

### 2.5 런처 home 구조

최소 배치는 다음과 같다. `launcher.properties`가 없으면 런처 기본값을 사용한다.

```text
<launcher-home>/
  app-launcher-<버전>.jar
  launcher.cmd                 # Windows에서 선택
  launcher.sh                  # Linux·macOS에서 선택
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

### 2.6 파일 권한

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
tick=1000ms                # 감독 루프 주기(최소 10ms). 보통 바꾸지 않는다

# 앱 자동 등록 (7절)
register.enabled=true              # 앱이 스스로 하는 등록(POST /register)을 받는다
register.remote=false              # true 면 런처 PC 와 같은 서브넷의 다른 PC 에서 온 등록도 받는다(7.3)
monitor.interval=10m               # 자동 등록 앱의 상태 확인 주기
monitor.failure-threshold=3        # 이만큼 연속으로 답이 없으면 감시를 멈춘다(OFFLINE)
monitor.update-check=interval:1h   # 자동 등록 앱의 업데이트 확인 주기(업데이트 설정이 있을 때)
```

설명과 함께 모든 런처 설정을 담은 [예제 파일](../examples/launcher.properties)도 있다. 예제의 시간대는 `Asia/Seoul`이다.

상대 경로는 런처 home 기준이다. `on-shutdown=leave-running`이면 런처는 종료할 때 앱을 멈추지 않는다. 앱도 함께 중지하려면
`stop-apps`로 설정하거나 서비스 중지 전에 `--ctl stop --all`을 실행한다. Windows의 WinSW 서비스는 이 설정과 관계없이 앱까지 끝낸다
([8.1](#81-런처를-멈출-때-앱은-어떻게-되나)).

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

서비스로 등록하기 전 상태와 로그를 확인하고, 이상이 없으면 `Ctrl+C`로 시험 실행을 종료한다. 이때 Windows에서는 앱이 계속 돌고,
Linux·macOS에서는 앱도 함께 끝난다([8.1](#81-런처를-멈출-때-앱은-어떻게-되나)). Windows에서 앱도 내리려면 종료 전에 다른 창에서
`--ctl stop --all`을 실행한다. 남겨 둔 앱에는 다음 런처 기동 때 다시 붙는다. CMD가 `일괄 작업을 끝내시겠습니까 (Y/N)?`라고 물으면 `Y`를 누른다.

설치 디렉터리의 wrapper를 이용할 수도 있다.

```powershell
.\launcher.cmd --validate
.\launcher.cmd --run
.\launcher.cmd --ctl status
```

Linux/macOS에서는 `./launcher.sh --validate`, `./launcher.sh --run`,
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

등록 절차는 OS별 설치에 있다 — [Ubuntu·라즈베리파이OS](#21-ubuntu--라즈베리파이os), [macOS](#22-macos-apple-silicon),
[Windows](#23-windows-cmd). 이 절은 서비스를 멈출 때의 동작과, 다른 계정으로 돌리는 방법을 다룬다. 서비스는 런처만 실행하고,
앱 프로세스는 런처가 따로 띄운다. 서비스 계정에는 런처 home, 앱 home, 데이터 경로에 필요한 권한만 준다.

### 8.1 런처를 멈출 때 앱은 어떻게 되나

`on-shutdown=leave-running`(기본)은 "런처가 앱에 중지를 요청하지 않는다"는 뜻이다. OS나 서비스 래퍼가 앱을 끝내는 것까지 막지는 못한다.

| 런처를 멈추는 방법 | `leave-running`일 때 앱 |
|---|---|
| Linux systemd (`KillMode=process`) | 계속 돈다. 런처가 다시 뜨면 같은 프로세스에 다시 붙는다 |
| macOS launchd (`AbandonProcessGroup`) | 계속 돈다. 런처가 다시 뜨면 다시 붙는다 |
| Windows WinSW | **끝난다.** WinSW가 런처를 멈춘 뒤 그 자식 프로세스도 차례로 끝낸다 |
| 터미널의 `--run`에서 `Ctrl+C` — Linux · macOS | **끝난다.** 터미널이 앱에도 같은 신호를 보낸다 |
| CMD의 `--run`에서 `Ctrl+C` — Windows | 계속 돈다 |

앱도 늘 함께 멈추려면 `on-shutdown=stop-apps`로 둔다. 런처가 다른 앱에 기대는 앱(`depends-on`)부터 차례로, `shutdown.url`이 있으면 그 주소로 정상 종료를 요청하고 기다린다. 앱이 끝나는 데
걸리는 시간(`shutdown.timeout`, 앱마다 기본 30초)보다 서비스의 종료 대기 시간을 길게 잡는다 — WinSW `<stoptimeout>`, systemd `TimeoutStopSec`,
launchd `ExitTimeOut`.

### 8.2 다른 계정으로 실행

#### Linux: 전용 계정 없이 현재 사용자로 (systemd 사용자 서비스)

2.1의 3)~5) 대신, `sudo` 없이 사용자 home에 설치한다. ZIP을 `/tmp`에 받은 다음부터다.

```sh
mkdir -p ~/app-launcher ~/.config/systemd/user
unzip /tmp/app-launcher-0.2.0-install.zip -d ~/app-launcher
chmod -R go-w ~/app-launcher
chmod 700 ~/app-launcher
~/app-launcher/launcher.sh --install
```

`~/.config/systemd/user/app-launcher.service` 파일에 다음 내용을 저장한다.

```ini
[Unit]
Description=app-launcher

[Service]
WorkingDirectory=%h/app-launcher
ExecStart=%h/app-launcher/launcher.sh --run
Restart=on-failure
RestartSec=10
KillMode=process
SuccessExitStatus=143

[Install]
WantedBy=default.target
```

```sh
systemctl --user daemon-reload
systemctl --user enable --now app-launcher
systemctl --user status app-launcher
journalctl --user -u app-launcher -f
```

사용자 서비스는 로그인해야 시작한다. 로그인하지 않아도 부팅할 때 시작하고 로그아웃한 뒤에도 돌게 하려면 linger를 켠다.

```sh
sudo loginctl enable-linger "$USER"
```

#### macOS: 로그인 없이 부팅할 때 시작 (LaunchDaemon)

서버처럼 쓰는 Mac이면 같은 plist를 시스템 영역에 등록한다. 2.2의 4)에서 만든 파일을 옮기고, 실행할 사용자를 `UserName`으로 더한다.

```sh
launchctl bootout gui/$(id -u)/com.applauncher.launcher
sudo mv ~/Library/LaunchAgents/com.applauncher.launcher.plist /Library/LaunchDaemons/
sudo plutil -insert UserName -string "$USER" /Library/LaunchDaemons/com.applauncher.launcher.plist
sudo chown root:wheel /Library/LaunchDaemons/com.applauncher.launcher.plist
sudo chmod 644 /Library/LaunchDaemons/com.applauncher.launcher.plist
sudo launchctl bootstrap system /Library/LaunchDaemons/com.applauncher.launcher.plist
```

중지는 `sudo launchctl bootout system/com.applauncher.launcher`다. FileVault를 켠 Mac은 재부팅한 뒤 누군가 디스크 잠금을 풀어야 시작한다.

#### Windows: WinSW를 다른 계정으로

WinSW 서비스는 기본적으로 `LocalSystem` 계정으로 돈다. 다른 계정으로 바꾸려면 서비스를 설치한 뒤 `services.msc`에서 `app-launcher`의
**속성 → 로그온 → 계정 지정**을 고르고, 로컬 계정은 `.\사용자이름`, 도메인 계정은 `도메인\사용자이름`과 암호를 넣은 다음 서비스를 다시 시작한다.
암호를 XML 파일에 적지 않는다. 그 계정에 런처 home 권한도 준다(계정 이름을 바꿔 적는다).

```bat
icacls C:\services\app-launcher /grant:r "svc-launcher:(OI)(CI)F"
```

계정에 **서비스로 로그온** 권한이 필요할 수 있다. 서비스는 사용자 화면과 분리되어 돌기 때문에, 연결된 네트워크 드라이브(`Z:` 등) 대신 전체 경로를 쓴다.

2절의 systemd 유닛과 WinSW XML은 저장소의 [`examples/`](../examples/)에도 같은 내용으로 있다.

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

런처 자체는 자동 업데이트되지 않는다. 새 버전으로 바꾸는 명령은 OS별 설치 절의 **업그레이드**에 있다([2.1](#21-ubuntu--라즈베리파이os) ·
[2.2](#22-macos-apple-silicon) · [2.3](#23-windows-cmd)). 이와 별개로 `--ctl update`는 등록된 **타깃 앱**을 업데이트한다.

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

