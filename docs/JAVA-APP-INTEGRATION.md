# Java 앱의 app-launcher 연동 가이드

이 문서는 다른 Java 앱을 `app-launcher`에 등록하고 앱 쪽 연동을 구현하는 단계별 안내다.
HTTP 요청·응답의 전체 계약은 [타깃 앱 API 참조](TARGET-APP-API.md), 설계 배경과 상세 설정은
[설계 문서](DESIGN.md)를 참고한다.

## 1. 연동 방식 선택

Java 연동 라이브러리는 `app-launcher-integration` 단일 jar다. 앱은 Java 17 이상을 사용하면
되며, 런처 본체는 Java 21로 실행한다.

| 앱 종류 | 권장 방법 |
|---|---|
| Spring Boot 3·4, Spring MVC | 라이브러리의 자동 설정을 사용. `StopGuard`만 구현하면 정지 확인·종료 endpoint가 등록되고 `LauncherClient`가 주입된다. 자동 시험은 Spring Boot 4.2로만 하므로 Boot 3 앱은 연동 뒤 endpoint 두 개를 한 번 확인한다 |
| Spring이 없는 Java 앱 | 같은 jar의 `com.applauncher.client`를 사용. 앱용 API 클라이언트를 사용할 수 있고, 정지 확인·종료 HTTP endpoint는 앱의 서버 프레임워크에 맞게 직접 연결한다 |
| 다른 언어·프레임워크 | 라이브러리 없이 [HTTP API 참조](TARGET-APP-API.md)의 계약을 직접 구현한다 |

연동은 선택 사항이다. 업데이트 기능이 필요하지 않으면 앱용 API 클라이언트/UI 없이 실행할 수
있다. 라이브러리를 넣은 앱은 런처 밖에서 실행되면 런처에 **스스로 등록**한다 — 런처 설정 파일을 직접 쓰지 않아도 된다(3.4). 앱은 `health.url`이 있으면 liveness 응답을 제공해야 하고, 긴 작업을 업데이트 중 끊지
않으려면 정지 확인 guard를 등록한다.

## 2. 라이브러리 가져오기

Maven 좌표:

```text
com.applauncher:app-launcher-integration:0.2.0
```

```xml
<dependency>
    <groupId>com.applauncher</groupId>
    <artifactId>app-launcher-integration</artifactId>
    <version>0.2.0</version>
</dependency>
```

현재 공개 Maven 저장소는 없다. 로컬 개발에서는 app-launcher 저장소 루트에서 프로젝트의 Maven
Wrapper로 실행한다(Linux/macOS는 `sh ./mvnw install -DskipTests`).

```powershell
.\mvnw.cmd install -DskipTests
```

`package`는 `integration/target/`에 jar를 생성하지만 별도의 버전이 붙은 pom 파일은
생성하지 않는다. pom 원본은 `integration/pom.xml`이다. `install`을 실행하면 jar와 pom이
기본적으로 `~/.m2/repository/com/applauncher/app-launcher-integration/<버전>/`에 설치된다.
로컬 Maven 저장소 경로를 변경했다면 해당 경로를 확인한다. 릴리즈 사이의 소스는 pom 버전이
`0.2.0-SNAPSHOT`처럼 `-SNAPSHOT`으로 끝나므로, 소스에서 설치한 라이브러리를 쓰려면 앱 의존성의 버전도 그 값으로 적는다.

다른 개발 PC나 앱 빌드 환경에서는 GitHub 릴리즈에 붙은 `app-launcher-integration-0.2.0.jar`와
`app-launcher-integration-0.2.0.pom` 두 파일을 받아 쓴다([RELEASE.md](RELEASE.md)). 직접 빌드했다면
`integration/target/app-launcher-integration-<버전>.jar`와 `integration/pom.xml`을 쓰되, pom 원본을
`app-launcher-integration-<버전>.pom`으로 이름을 바꿔 복사한다. 파일 기반 Maven 저장소를 쓸 경우 아래 구조로
배치한다. 버전이 달라지면 디렉터리와 두 파일의 버전도 함께 바꾼다.

```text
libs/maven/
  com/applauncher/app-launcher-integration/0.2.0/
    app-launcher-integration-0.2.0.jar
    app-launcher-integration-0.2.0.pom
```

앱의 `pom.xml`에 해당 파일 저장소를 등록한다.

```xml
<repositories>
    <repository>
        <id>app-launcher-local</id>
        <url>file://${project.basedir}/libs/maven</url>
    </repository>
</repositories>
```

통합 jar는 JDK 전용 클라이언트와 Spring 자동 설정 코드를 함께 담는다. pom에는 부모 pom도 BOM
가져오기도 없어서 jar와 pom 두 파일 외에 받을 것이 없다. Spring Boot 관련
의존성은 `provided`라 앱에 전이되지 않는다. Spring Boot 앱은 자체 Spring Boot 버전을 계속
사용한다. Spring이 없는 앱도 같은 jar에서 `com.applauncher.client` 패키지를 사용할 수 있다.

## 3. Spring Boot 앱 설정

### 3.1 런처 연동 endpoint 주소 등록

스타터 기본 경로는 `/internal/launcher`다. 런처 앱 설정에 앱이 실제로 사용하는 HTTP 포트와
경로를 등록한다. 아래 `8080`은 **앱 포트**이며, 런처 API의 기본 포트 `7070`과 다르다.

```properties
id=my-service
home=C:/apps/my-service

# 앱이 구현하거나 이미 제공하는 liveness endpoint
health.url=http://127.0.0.1:8080/health

# integration starter가 제공하는 endpoint
stop-check.url=http://127.0.0.1:8080/internal/launcher/stop-check
shutdown.url=http://127.0.0.1:8080/internal/launcher/shutdown

# 업데이트를 쓸 때
update.source=github
update.github.repo=owner/my-service
app-api.enabled=true
app-api.allow-check=true
app-api.allow-apply=false

# 앱이 설정(LLM 등) 변경 후 자기 재시작을 요청할 때 — 업데이트를 쓰지 않아도 된다
app-api.allow-restart=true
```

런처 관리 API는 기본 `http://127.0.0.1:7070`이며 `launcher.properties`의 `api.bind`,
`api.port`로 바꿀 수 있다. 앱을 실행할 때 실제 주소는 `LAUNCHER_API_URL`로 전달되므로,
일반적으로 앱 설정에서 `app-launcher.url`을 직접 지정할 필요가 없다.

업데이트를 사용하지 않는 앱은 `update.source`를 `none`으로 두거나 생략한다. 이 경우 업데이트
확인·적용 API는 사용할 수 없다. 그러나 `stop-check.url`이 있으면 일반 중지·재시작에도
정지 가능 여부 확인을 사용한다. 실행 상태 확인이 필요하면 앱의 `health.url`을 설정한다.
정상 종료를 원하면 `shutdown.url`을 설정하고 앱 연동 라이브러리를 사용할 수 있다.

### 3.2 바쁜 작업의 정지 확인

`StopGuard`는 "지금 앱을 종료해도 되는가"를 답한다. 진행 중인 인덱싱·배치 작업이 있으면
사람이 읽을 이유를 반환하고, 안전하게 멈출 수 있으면 빈 `Optional`을 반환한다.
여러 guard가 등록되어도 되며, 하나라도 바쁘다고 답하면 런처는 기다린다. 응답에는 처음 바쁘다고
답한 guard의 이유가 쓰인다. 이유는 줄바꿈을 공백으로 바꾼 한 줄로 보내고, 200자를 넘으면 자른다.

```java
import com.applauncher.client.StopGuard;
import java.util.Optional;
import org.springframework.stereotype.Component;

@Component
final class IndexingStopGuard implements StopGuard {
    private final IndexingService indexing;

    IndexingStopGuard(IndexingService indexing) {
        this.indexing = indexing;
    }

    @Override
    public Optional<String> busyReason() {
        return indexing.isRunning()
                ? Optional.of("문서 인덱싱 중")
                : Optional.empty();
    }
}
```

이 메서드는 빠르고 읽기 전용이어야 한다. 새 작업을 막거나 데이터를 백업하지 않는다.
guard에서 예외가 발생하면 라이브러리는 안전한 정지를 확인할 수 없는 것으로 보고 `ready:false`를
반환한다.

스타터는 다음 endpoint를 제공한다.

| 메서드·경로 | 동작 |
|---|---|
| `GET /internal/launcher/stop-check` | 등록된 모든 `StopGuard`를 평가하고 `{"ready":true}` 또는 `{"ready":false,"reason":"..."}` 반환 |
| `POST /internal/launcher/shutdown` | `202 Accepted`를 반환한 뒤 Spring 애플리케이션을 정상 종료 |
| `GET /internal/launcher/health` | `200 {"status":"UP"}` — 자동 등록(3.4)한 앱의 상태 확인 URL 기본값. 토큰 없음 |

정지 확인·종료 요청은 앱 토큰과 요청한 주소를 확인한다. 앱 토큰이 없거나 연동이 꺼져 있으면 `404`,
토큰이 틀렸거나 런처일 수 없는 주소(루프백이 아니고, 다른 PC 의 런처에 등록했다면 그 런처 주소도 아닌 곳)·프록시 요청이면 `403`을
반환한다. 상태 확인은 같은 주소 규칙만 보고 토큰은 보지 않는다.

### 3.3 앱용 API 클라이언트 설정

스타터는 `LauncherClient` 빈을 자동 등록한다. 기본 설정은 아래와 같고 빈 값은 런처가 전달하는
환경변수로 대체된다.

```properties
app-launcher.enabled=true
app-launcher.url=                    # 비면 LAUNCHER_API_URL
app-launcher.token=                  # 비면 LAUNCHER_APP_TOKEN
app-launcher.app-id=                 # 비면 LAUNCHER_APP_ID, 그 다음 spring.application.name
app-launcher.base-path=/internal/launcher
app-launcher.endpoints-enabled=true  # false면 stop-check/shutdown만 비활성화
app-launcher.shutdown-delay-millis=300   # 종료 요청에 202를 보낸 뒤 종료를 시작하기까지
# app-launcher.security-order=<정수>     # 스타터 보안 체인 순서. 기본 Ordered.HIGHEST_PRECEDENCE + 100
```

`app-launcher.enabled=false`면 스타터 자동 설정 전체를 비활성화한다. `endpoints-enabled=false`는
정지 확인·종료·상태 확인 endpoint만 비활성화하고 `LauncherClient`는 유지한다.

앱이 Spring Security를 사용하면 스타터는 자체 endpoint 세 경로(`stop-check`, `shutdown`, `health`)에만 전용 보안 체인을
등록한다. `/internal/launcher` 아래에 앱이 다른 endpoint를 두면 그 경로는 앱의 보안 규칙을 그대로 따른다.
앱의 사용자 정의 필터가 모든 요청을 가로막는다면 `/internal/launcher/**` 경로를 해당 필터에서
제외해야 한다. 스타터는 앱의 로그인 정책이나 관리자 권한을 대신 설정하지 않는다.

### 3.4 런처에 자동 등록

스타터는 앱이 준비되면(`ApplicationReadyEvent` — 웹 서버가 열린 뒤) 런처에 등록 요청(`POST /register`)을 보낸다. 런처가 띄운 앱
(`LAUNCHER_APP_TOKEN`이 있는 앱)은 보내지 않는다. 연결이 안 되면 런처가 없는 것으로 보고 1·2·4·8분 뒤 다시 보내고, 처음 요청을
포함해 5회째도 실패하면 그만둔다(런처 없이 실행되는 앱도 있으므로). 그 뒤에 뜬 런처에 등록하려면 앱을 다시 시작한다.

```properties
# 비면 괄호의 환경변수, 그것도 없으면 기본값
app-launcher.register.enabled=        # APP_LAUNCHER_REGISTER, 기본 true
app-launcher.register.host=           # APP_LAUNCHER_HOST, 기본 127.0.0.1 (IP 주소만)
app-launcher.register.port=           # APP_LAUNCHER_PORT, 기본 7070
app-launcher.register.health-url=     # APP_LAUNCHER_HEALTH_URL, 기본 http://127.0.0.1:<포트>/internal/launcher/health
app-launcher.register.env=            # APP_LAUNCHER_REGISTER_ENV — 런처가 다시 띄울 때도 줄 환경변수 이름(쉼표)
app-launcher.register.github-repo=    # APP_LAUNCHER_GITHUB_REPO — 공개 저장소 owner/name. 있으면 업데이트 설정까지
app-launcher.register.github-asset=   # APP_LAUNCHER_GITHUB_ASSET — 기본은 실행 중인 jar 이름의 버전을 {version}으로
app-launcher.register.update-apply=   # APP_LAUNCHER_UPDATE_APPLY, 기본 manual (auto 면 승인 뒤 자동 적용)
app-launcher.register.retry-interval=1m   # 첫 간격 — 다시 할 때마다 두 배
app-launcher.register.retry-attempts=5    # 처음 요청 포함 최대 횟수. 다 실패하면 그만둔다
# 앱 id: app-launcher.app-id → APP_LAUNCHER_APP_ID → spring.application.name(소문자, [a-z0-9-] 밖은 '-', 40자까지)
```

- **같은 PC 의 런처**(기본): `java -jar <jar 하나>` 로 실행됐을 때만 등록한다. pid, jar, java 경로, JVM 인자(디버거 옵션은 런처가 뺀다),
  앱 인자, `register.env` 에 적은 환경변수, 상태 확인·정지 확인·종료 URL 을 보낸다. 작업 폴더가 앱 home 이 된다. 런처는 승인
  (`--ctl approve <id>`) 전에는 감시와 종료만 한다.
- **같은 서브넷의 다른 PC 의 런처**(`register.host=<런처 PC 의 LAN IP>`, 런처는 `register.remote=true`): 상태 확인·종료 URL 과 버전만
  보낸다. 런처는 감시와 정상 종료 요청만 한다. 앱은 런처 PC 에서 닿는 주소로 열려 있어야 한다.
- 받은 앱 토큰과 런처 주소는 메모리에만 둔다. 그 뒤로 정지 확인·종료 요청 확인과 `LauncherClient` 가 그 값을 쓴다 — 런처가 띄운
  앱과 같다. 런처가 앱용 API 를 열지 않은 앱(업데이트 설정도 `app-api.allow-restart` 도 없는 앱)은 `LauncherClient` 가 계속
  "런처로 실행되지 않음"으로 보인다.
- 결과는 앱 로그의 `[app-launcher]` 줄에 남는다. 운영 절차·제약·거절 사유는 [설치·운영 가이드 7절](INSTALLATION.md)을 본다.

### 3.5 런처 접속 버튼

자동 등록은 약 15분(5회)에서 그만둔다. 그보다 늦게 뜬 런처나, 거절(`id-taken` 등)의 원인을 고친 뒤에는 앱을 재시작하지 않고
관리 화면의 [런처 접속] 버튼으로 다시 등록한다. 스타터가 `LauncherConnection` 빈을 주므로 앱은 버튼과 상태 표시만 만든다
(업데이트 카드와 같이 관리자 전용 + CSRF, 런처 호출은 앱 서버에서만). 보내는 것은 자동 등록과 같은 요청 하나다.

```java
import com.applauncher.client.LauncherConnection;
import java.time.Duration;
import org.springframework.stereotype.Service;

@Service
final class LauncherConnectService {
    private final LauncherConnection connection;

    LauncherConnectService(LauncherConnection connection) {
        this.connection = connection;
    }

    LauncherConnection.Status status() {
        return connection.status();               // 화면: state · message · canConnect()
    }

    LauncherConnection.Status connect() {
        return connection.connect(Duration.ofSeconds(10));   // 지금 한 번 묻고 최대 10초 기다린다
    }
}
```

| `state` | 화면에서의 의미 | 버튼 (`canConnect()`) |
|---|---|---|
| `NOT_READY` | 앱이 아직 준비되지 않음 | 끔 |
| `MANAGED` | 런처가 띄운 앱 — 이미 연결됨 | 끔 |
| `OFF` | 자동 등록을 하지 않음. `message` 가 사유(꺼짐, `java -jar` 아님 등) | 끔 |
| `CONNECTING` | 묻는 중이거나 다음 재시도를 기다림(`nextAttemptAt`) | 켬 — 기다리지 않고 지금 묻는다 |
| `CONNECTED` | 런처가 이 앱을 감시함 | 끔 |
| `KNOWN` | 런처가 이 id 를 알지만 이 프로세스는 감시하지 않음(운영자가 쓴 설정) | 켬 |
| `REFUSED` | 런처가 거절함. `code`·`message` 를 운영자에게 보인다 | 켬 — 원인을 고친 뒤 |
| `NO_LAUNCHER` | 런처가 답하지 않아 그만둠 | 켬 — 런처를 띄운 뒤 |

- `connect()` 는 한 번만 묻는다(다시 5회 재시도를 시작하지 않는다). 여러 번 눌러도 요청은 겹치지 않는다.
- `wait` 안에 답이 없으면 `CONNECTING` 으로 돌아온다 — 화면은 `status()` 를 다시 읽는다. 앱의 요청 제한 시간은 `wait` 보다 길게.
- 받아들여지면 토큰이 엔드포인트 보호·`LauncherClient`·종료 예고에 바로 쓰인다(자동 등록과 같다).

### 3.6 종료 예고

앱이 **스스로** 끝날 때(창 닫기, Ctrl+C, SIGTERM, `System.exit`) 스타터가 런처에 종료를 미리 알린다
(`POST /apps/{id}/lifecycle`, [설계 문서](DESIGN.md) §9.8). 그러면 런처는 이 종료를 크래시로 세지 않고 `STOPPED` 로 둔다 —
사람이 일부러 끈 앱을 다시 띄우지 않고, 다른 PC 의 앱이 내려간 것도 수 초 안에 안다. 앱이 할 일은 없다.

- 런처가 띄웠거나(토큰을 받은 앱) 스스로 등록한 앱만 보낸다. 준비(`ApplicationReadyEvent`) 전의 종료(기동 실패)와 런처가 요청한
  종료는 보내지 않는다.
- 한 번만, 다시 하지 않는다. 별도 데몬 스레드에서 보내고 종료는 **최대 2초**만 기다린다(연결 300ms). 실패해도 앱 종료는 그대로
  진행되고 런처는 평소 감시로 알아챈다. 강제 종료·정전에는 보내지 못한다.
- 런처 주소는 `LAUNCHER_API_URL`, 없으면 `LAUNCHER_LIFECYCLE_URL`(런처가 토큰을 넘기는 모든 앱에 준다). 스스로 등록한 앱은 등록한
  런처 주소.
- 끄기: `app-launcher.lifecycle.enabled=false` (환경변수 `APP_LAUNCHER_LIFECYCLE=false`).
- 런처가 종료 코드를 아는 경우(런처가 띄운 프로세스) 종료 코드가 이긴다 — 0 이 아니면 예고가 있어도 크래시다.

### 3.7 생존 알림

스타터는 앱이 준비된 뒤 **5분(±20%)마다** 런처에 "살아 있다"를 알린다(`event=alive`). 앱이 잠깐 답하지 않아 런처가 감시를 멈췄어도
(`OFFLINE`), 다시 답하게 되면 이 알림으로 런처가 확인하고 감시를 다시 시작한다. 앱이 할 일은 없다.

- 런처 주소와 토큰이 있을 때만 보낸다 — 런처가 띄운 앱, 스스로 등록한 앱(등록 뒤).
- 런처가 이 앱의 토큰을 모르면(`401` — 런처의 설정 파일을 지우고 다시 띄웠거나 런처를 다시 설치했다) 스스로 등록한 앱은 **등록을 처음부터
  다시 한다**(3.4 의 재시도 규칙). 런처가 띄운 앱은 그만둔다(관리자가 토큰을 바꿨다 — 다음 기동부터 맞다).
- 생존 알림을 모르는 옛 런처(`404`·`400`)에는 그만둔다. 실패는 처음 한 번만 로그를 남긴다.
- 간격: `app-launcher.lifecycle.alive-interval=5m` — `0` 이면 보내지 않는다. `app-launcher.lifecycle.enabled=false` 면 종료 예고와 함께 꺼진다.

## 4. 앱의 업데이트 화면 연결

런처가 관리하는 업데이트 상태를 앱 서버가 읽고, 관리자 화면에는 앱 서버가 필요한 데이터만
전달한다. 브라우저에서 런처를 직접 호출하거나 앱 토큰을 HTML·JavaScript로 보내지 않는다.

```java
import com.applauncher.client.LauncherClient;
import org.springframework.stereotype.Service;

@Service
final class UpdateService {
    private final LauncherClient launcher;

    UpdateService(LauncherClient launcher) {
        this.launcher = launcher;
    }

    LauncherClient.Status status() {
        return launcher.status();
    }

    LauncherClient.Status checkNow() {
        return launcher.check();
    }

    void apply(String version) {
        launcher.apply(version);
    }

    void cancelWaitingUpdate() {
        launcher.cancel();
    }

    /** 설정(LLM 등)을 저장한 뒤 적용 — 런처가 약 5초 뒤 이 앱을 정상 종료하고 다시 띄운다. */
    void restartToApplySettings() {
        launcher.restart();
    }

    /** 앱이 스스로 요청한 재시작의 stop-check 대기만 취소한다. */
    void cancelRestartWait() {
        launcher.cancelLifecycle();
    }
}
```

앱의 관리자 전용 controller는 이 서비스에 권한 검사와 CSRF 방어를 적용한다. 화면에는
`status.mode()`와 `status.update()`를 함께 고려해 보여준다.

| 상태·필드 | 화면에서의 의미 |
|---|---|
| `Mode.OK` | 런처에서 상태를 읽음. `update()`의 `current`, `latest`, `notes`, `lastResult`를 표시 |
| `Mode.UNMANAGED` | 런처 환경변수 없이 실행. 런처를 사용할 수 없음을 표시 |
| `Mode.UNREACHABLE` | 호출했으나 런처에 연결할 수 없음. 앱 본 기능은 계속 제공 |
| `Mode.CONFIG_ERROR` | URL·토큰·앱 ID 설정 오류. 메시지를 운영자에게 표시 |
| `Mode.OFF` | 연동이 앱 설정에서 비활성화됨 |
| `update.canCheck` | 즉시 확인 버튼을 제공할 수 있는지 |
| `update.available`와 `update.canApply` | 둘 다 참일 때 적용 버튼을 제공할 수 있는지 |
| `update.job.stage=waiting-stop` | 정지 가능 여부를 기다리는 중. `waitReason`과 취소 기능을 표시 |
| `update.lifecycleOperation` | 일반 중지·재시작의 정지 확인 대기. `operation`, `stage`, `waitReason`, `waitingSince`, `waitDeadline`을 표시 |
| `update.lastLifecycleResult` | 최근 중지·재시작 요청 결과(`status`, `operation`, `finishedAt` 등) |
| `update.canRestart` | "재시작하여 적용" 버튼을 제공할 수 있는지 (`app-api.allow-restart`) |

`status()`는 조회 결과를 30초 캐시하며 연결 불가도 상태로 돌려준다. `refresh()`는 캐시를
무시하고 다시 조회한다. `check()`는 즉시 확인을 요청하고 완료 결과를 조회한다. 확인에는 최대
35초가 걸릴 수 있다. `apply(version)`에는 화면에서 확인한 `latest`를 넘기며, 런처가 적용 전에 버전을
다시 확인하므로 최대 40초가 걸릴 수 있다. 앱의 요청 타임아웃을 이보다 길게 잡는다. 적용은 `202`
접수 후 비동기로 진행되며 새 버전 전환 때 현재 앱 프로세스가 종료되므로, 클라이언트 연결이
끊긴 뒤 다시 열렸을 때 상태를 재조회한다.

`restart()`는 이 앱의 재시작을 요청한다. 런처는 `202`를 돌려준 뒤 **5초 뒤** `StopGuard`로 정지 가능 여부를 확인하고,
준비되면 이 앱만 정상 종료(`shutdown.url`)한 다음 다시 띄운다 — 런처 자신은 재시작하지 않는다. 바쁘면 사유와 제한 시각이
`update.lifecycleOperation`에 보이고, `cancelLifecycle()`로 대기만 취소할 수 있다. 5초 안에 브라우저에 응답을 돌려주고,
화면은 연결 끊김 뒤 재연결을 처리한다. 30초 안에 다시 요청하면 `429`,
`app-api.allow-restart=false`면 `403`이다. 그 5초 사이에 관리자가 앱을 멈췄거나 업데이트가 시작됐으면 재시작하지 않는다.
앱 토큰으로는 자신이 요청한 `restart` 대기만 취소할 수 있다. 관리자가 요청한 중지·재시작은 앱 토큰으로 취소할 수 없으며
`403`이 반환된다. 관리자 토큰만 `force=true`로 정지 확인을 건너뛸 수 있고, 앱 토큰은 강제 요청 시 `400`/`force-not-allowed`를 받는다.

`check()`·`apply()`·`cancel()`·`cancelLifecycle()`·`restart()`가 거절되거나 런처에 연결하지 못하면 `LauncherException`이
발생할 수 있다. HTTP 응답은 예외의 `status()`와 설명 메시지를 사용해 앱의 API 응답으로
변환한다. `LauncherClient`는 런처 주소가 이 PC(루프백·이 PC 의 IP)나 같은 서브넷의 IP 주소가 아니면 토큰이 바깥으로 전송되지
않도록 호출을 거부한다. 연동이 꺼져 있거나 설정 오류가 있거나 런처로 실행되지 않았으면 런처에 요청하지 않고,
`status()`는 그 사실을 `Mode`로 알려 준다.

## 5. 일반 Java 앱에서 사용

Spring Boot 자동 설정이 없는 앱도 같은 라이브러리에서 클라이언트와 요청 확인 도구를 쓸 수 있다.
앱 설정값이 있으면 환경변수보다 우선하고, 빈 설정은 런처가 전달한 환경변수에서 채운다.

```java
import com.applauncher.client.LauncherClient;
import com.applauncher.client.LauncherSettings;

LauncherSettings settings = LauncherSettings.resolve(
        true,
        "", // URL: LAUNCHER_API_URL
        "", // 토큰: LAUNCHER_APP_TOKEN
        ""  // 앱 ID: LAUNCHER_APP_ID
);
LauncherClient launcher = new LauncherClient(settings);
LauncherClient.Status status = launcher.status();
```

일반 Java 웹 앱은 `LauncherRequestGuard`로 요청의 원격 주소·`X-Forwarded-For`·
`X-Launcher-Token`을 확인하고, `StopCheck.evaluate(...)`로 `StopGuard` 응답 본문을 만들 수 있다.
응답을 작성하는 웹 프레임워크 연결과 graceful shutdown은 앱에서 구현해야 한다. 보안 규칙과
상태 코드 세부사항은 [API 참조](TARGET-APP-API.md)를 따른다.

자동 등록은 `LauncherRegistration` 으로 한다. 설정은 환경변수(3.4 의 괄호 안 이름)에서 읽고, URL 과 앱 인자는 앱이 넘긴다.

```java
import com.applauncher.client.LauncherConnection;
import com.applauncher.client.LauncherRegistration;
import com.applauncher.client.RegistrationSettings;

RegistrationSettings rs = RegistrationSettings.fromEnvironment("my-tool");        // 앱 id
LauncherRegistration registration = new LauncherRegistration(rs,
        new LauncherRegistration.Urls("http://127.0.0.1:9000/health", null, "http://127.0.0.1:9000/shutdown"),
        java.util.List.of(args));
LauncherConnection connection = new LauncherConnection();
connection.begin(registration, result -> {                                       // 백그라운드 — 런처가 답할 때마다
    if (result.accepted()) {
        guard.useRegistration(result.token(), result.remote() ? rs.host() : null);
        launcher.useRegistration(result.apiUrl(), result.token(), result.appId());
        lifecycle.useRegistration(registration.launcherUrl(), result.token(), result.appId());
    }
});
// 관리 화면의 [런처 접속] 버튼(3.5): connection.connect(java.time.Duration.ofSeconds(10))
```

종료 예고(3.6)는 `LauncherLifecycle` 로 한다. 앱이 요청을 받을 준비가 된 뒤 `install()` 을 한 번 부르면 JVM 종료 hook 에서 보낸다.
런처의 종료 요청(`/shutdown`)을 처리하는 코드에서는 종료를 시작하기 전에 `launcherRequestedShutdown()` 을 부른다(런처가 이미 안다).

```java
import com.applauncher.client.LauncherLifecycle;

LauncherLifecycle lifecycle = LauncherLifecycle.of(settings, null);   // null: APP_LAUNCHER_LIFECYCLE, 없으면 켜짐
// ... 서버가 열린 뒤
lifecycle.install();
```

## 6. 연동 확인 체크리스트

- [ ] 앱 빌드에서 `app-launcher-integration:0.2.0`을 resolve할 수 있다.
- [ ] 런처 앱 설정의 `id`가 앱의 `LAUNCHER_APP_ID`와 일치한다(자동 등록이면 앱 로그의 `[app-launcher] registered as <id>`).
- [ ] 자동 등록을 쓰면 `--ctl status` 에 앱이 보이고, 승인(`--ctl approve <id>`)했다.
- [ ] 앱 포트에 설정한 `health.url`이 런처에서 접근 가능하고 건강할 때 HTTP `200`을 반환한다.
- [ ] 스타터 사용 시 `stop-check.url`과 `shutdown.url`이 `/internal/launcher` 기본 경로와 일치한다.
- [ ] 긴 작업마다 `StopGuard`가 등록되어 있고, 바쁜 동안 이유와 `ready:false`가 반환된다.
- [ ] `update.lifecycleOperation`과 `lastLifecycleResult`를 표시해 재시작 대기·결과를 확인할 수 있다.
- [ ] `cancelLifecycle()`은 이 앱이 요청한 재시작에만 사용하며 관리자 중지 요청을 취소하려 하지 않는다.
- [ ] `app-api.allow-check`, `app-api.allow-apply`, `app-api.allow-restart`가 제품 정책에 맞게 설정되어 있다.
- [ ] 토큰은 서버에서만 사용하며 로그·브라우저 응답에 포함하지 않는다.
- [ ] 앱 관리자 화면은 권한 검사·CSRF·연결 실패·업데이트 중 재연결을 처리한다.

