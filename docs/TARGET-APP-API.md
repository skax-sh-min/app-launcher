# 타깃 앱 개발자를 위한 API 참조

런처가 관리할 앱이 구현하는 HTTP API와 앱 서버가 호출할 수 있는 런처 API를 설명한다.
기준은 [설계 문서](DESIGN.md) §5.2, §5.3, §6, §7.3, §7.6, §9.3이다.

> **구현 상태**: 설계 문서는 개정 중이며 런처 구현과 차이가 있다. 이 문서의 계약은 목표 설계이고,
> 확인된 차이는 [현재 구현과의 차이](#현재-구현과의-차이)에 적었다. 배포할 런처 버전에서도 확인해야 한다.
> 현재 Java 앱은 아래 연동 라이브러리를 사용할 수 있다. 예전 `http:` 백업 hook과
> `builtin:restore-sqlite`는 목표 설계의 API가 아니다.

## 1. 연동 범위

| 방향 | 기능 | 필수 여부 |
|---|---|---|
| 런처 → 앱 | 상태 확인(liveness) | 업데이트 사용 시 필수, 실행만 하는 앱은 선택 |
| 런처 → 앱 | 업데이트 전 정지 확인 | 선택. 긴 작업이 있으면 권장 |
| 런처 → 앱 | 정상 종료 | 선택. 특히 Windows에서 권장 |
| 앱 서버 → 런처 | 자기 앱의 업데이트 조회·확인·적용·취소 | 선택. 앱의 업데이트 화면에 사용 |
| 앱 서버 → 런처 | 자기 앱 재시작 요청 | 선택. LLM 등 설정 변경을 재시작으로 적용할 때 |

Java 앱은 이 문서의 계약을 직접 구현하는 대신 연동 라이브러리 `app-launcher-integration`을 쓸 수 있다 — jar 하나에
JDK 전용 클라이언트와 Spring Boot 자동 설정(스타터)이 함께 들어 있다([Java 앱 연동 가이드](JAVA-APP-INTEGRATION.md), [설계 문서](DESIGN.md) §9.5). 스타터는 정지 확인·종료 엔드포인트
(`/internal/launcher/stop-check`, `/internal/launcher/shutdown`)와 보호 규칙, 앱용 API 클라이언트를 제공하고 앱은 "지금 바쁜가"만
`StopGuard`로 알려 준다. 다른 언어·프레임워크의 앱은 아래 계약을 직접 구현한다.

앱이 구현하는 세 URL의 경로는 정해져 있지 않다. 운영자가 앱별 설정의 `health.url`,
`stop-check.url`, `shutdown.url`에 실제 주소를 적는다. 앱은 런처 없이도 실행할 수 있어야 한다.
`stop-check.url`과 `shutdown.url`은 앱 토큰을 싣고 가므로 같은 PC의 루프백 주소(`127.0.0.1`, `[::1]`, `localhost`)만
받는다 — 그 밖의 주소면 런처가 그 앱을 설정 오류로 등록하지 않는다. `health.url`은 다른 주소도 된다.

## Java 앱 연동 라이브러리

Java 앱은 아래 라이브러리로 HTTP 계약을 직접 구현하지 않아도 된다. 다른 언어·프레임워크 앱은
이 문서의 API 계약을 직접 구현한다.

| Maven artifact | 용도 |
|---|---|
| `com.applauncher:app-launcher-integration` | `com.applauncher.client` — JDK 전용 앱용 API 클라이언트, 런처 요청 인증, `StopGuard`. `com.applauncher.spring` — Spring Boot 3·4 MVC 자동 설정(정지 확인·종료 엔드포인트와 보안). 실행 의존성 없음 |

공개 Maven 저장소에는 아직 없다. `mvn package -DskipTests` 로 만든 jar 와 `integration/pom.xml` 두 파일을 앱 저장소의
파일 기반 Maven 저장소(`libs/maven/com/applauncher/app-launcher-integration/<버전>/` — pom 의 `<repositories>` 에
`file://${project.basedir}/libs/maven`)에 넣거나, 개발 중이면 `mvn install` 로 로컬 저장소에 넣는다. pom 에 부모·BOM 가져오기가 없어
두 파일 외에 받을 것이 없다. 현재 버전은 `0.1.0`이다. 아래는 의존성 예다.

```xml
<dependency>
    <groupId>com.applauncher</groupId>
    <artifactId>app-launcher-integration</artifactId>
    <version>0.1.0</version>
</dependency>
```

스타터를 쓰면 기본적으로 아래 앱 엔드포인트가 생성된다. 런처 설정의 URL도 이 주소와 일치시킨다.
여기서 `8080`은 **타깃 앱의 포트**다. 런처 자체 관리 API는 기본 `http://127.0.0.1:7070`이며
별도의 포트 설정을 사용한다.

```properties
stop-check.url=http://127.0.0.1:8080/internal/launcher/stop-check
shutdown.url=http://127.0.0.1:8080/internal/launcher/shutdown
```

각 작업마다 `StopGuard` 빈을 등록해 정지하면 안 되는 이유를 돌려준다. 여러 guard가 있으면
모두 확인하며, 첫 번째 바쁨 사유가 응답에 쓰인다. guard가 예외를 던져도 안전을 확인할 수 없는
상태이므로 런처에 `ready:false`를 반환한다.

```java
@Component
class IndexingStopGuard implements StopGuard {
    @Override
    public Optional<String> busyReason() {
        return indexing.running()
                ? Optional.of("문서 인덱싱 중")
                : Optional.empty();
    }
}
```

스타터는 `LauncherClient` 빈도 제공한다. 앱의 관리자 전용 서버 엔드포인트에서 주입해 사용하면
업데이트 UI가 런처와 직접 통신하지 않는다.

```java
LauncherClient.Status status = launcherClient.status(); // 30초 캐시
if (status.mode() == LauncherClient.Mode.OK && status.update() != null
        && status.update().available() && status.update().canApply()) {
    launcherClient.apply(status.update().latest());
}

// 사용자 동작에 연결할 호출
launcherClient.refresh(); // 캐시를 무시하고 상태를 다시 조회
launcherClient.check();   // 런처에 즉시 업데이트 확인 요청
launcherClient.cancel();  // 정지 확인 대기 중인 적용 요청 취소
launcherClient.restart(); // 설정 변경 적용 — 런처가 5초 뒤 이 앱을 재시작
```

`status()`와 `refresh()`는 `Mode`(`OFF`, `UNMANAGED`, `CONFIG_ERROR`, `UNREACHABLE`,
`OK`)를 통해 런처 연결 상태를 전달하며 런처에 연결하지 못해도 예외를 던지지 않는다.
`check()`·`apply()`·`cancel()`·`restart()`가 거절되거나 실패하면 `LauncherException`을 던진다.
주소는 루프백만 허용하며, 설정 오류가 있거나 런처로 실행되지 않은 경우 외부 요청을 하지 않는다.
`check()`는 최대 35초, `apply()`는 최대 40초까지 기다릴 수 있다.

앱 설정은 `app-launcher.*`를 사용한다. 비어 있는 URL·토큰·앱 ID는 런처가 전달한 환경변수로
대체되며, 앱 ID는 `LAUNCHER_APP_ID`, 이어서 `spring.application.name` 순으로 결정된다.
`app-launcher.url`과 `LAUNCHER_API_URL`은 앱의 정지 확인·종료 주소가 아니라 **런처 API의 기본 주소**다.
런처 설정의 `api.bind`·`api.port` 기본값은 각각 `127.0.0.1`·`7070`이다. 기본 설치라면 주소는
`http://127.0.0.1:7070`이고, 앱 실행 시에는 런처가 실제 bind 주소와 포트를 `LAUNCHER_API_URL`로 전달한다.
따라서 런처 포트를 변경했다면 환경변수를 우선 사용하거나 `app-launcher.url`에 실제 주소를 설정한다.

```properties
app-launcher.enabled=true
app-launcher.url=                         # 비면 LAUNCHER_API_URL
app-launcher.token=                       # 비면 LAUNCHER_APP_TOKEN
app-launcher.app-id=                      # 비면 LAUNCHER_APP_ID, 그 다음 spring.application.name
app-launcher.base-path=/internal/launcher
app-launcher.endpoints-enabled=true       # false면 앱 엔드포인트만 끄고 LauncherClient는 유지
```

`LauncherClient`는 런처 URL이 루프백이 아닐 때 토큰이 다른 호스트로 전송되지 않도록 호출을
거부한다. 스타터는 Spring Security가 있으면 자체 엔드포인트 경로만 처리하는 전용 보안 체인을
등록한다. 앱 자체 필터가 해당 경로를 차단하면 앱 쪽 필터에서도 `/internal/launcher/**`를
허용해야 한다. 화면이나 앱별 관리자 권한 검사는 스타터가 제공하지 않으므로 앱이 구현한다.

## 2. 실행 시 전달되는 환경변수

| 변수 | 의미 |
|---|---|
| `LAUNCHER_APP_ID` | 등록된 앱 ID. 앱용 API의 `{id}`로 사용 |
| `LAUNCHER_APP_VERSION` | 실행 중인 앱 버전. 정보용 |
| `LAUNCHER_API_URL` | 앱용 API의 기본 URL. `app-api.enabled=true`이고 업데이트가 활성화되었거나 `app-api.allow-restart=true`일 때 전달 |
| `LAUNCHER_APP_TOKEN` | 앱별 토큰. 앱용 API 호출과 정지 확인·종료 요청 인증에 사용 |

업데이트를 사용하지 않아도 `shutdown.url`이 설정되어 있거나 `app-api.allow-restart=true`이면 토큰이 전달된다.
정지 확인은 업데이트 사용 앱에만 적용된다. 환경변수가 없으면 런처 연동을 비활성화하거나
화면에 런처가 없다고 표시한다. 토큰은 앱 서버에서만 사용하고 브라우저, 로그, 오류 메시지에 노출하지 않는다.
관리자 토큰 `launcher.token`을 앱에 요구하지 않는다.

앱 토큰은 런처 재시작 후에도 유지된다. 운영자가 토큰을 교체하면 실행 중인 앱의 환경변수는
바뀌지 않으므로 새 토큰을 받도록 앱을 재시작해야 한다.

## 3. 런처 → 앱 API

### 공통 보안과 시간 제한

- 정지 확인과 종료 API는 직접 연결한 클라이언트가 루프백인지 확인하고 프록시를 거친 요청을
  거절한다. 단순히 `X-Forwarded-For` 같은 헤더만 신뢰해서는 안 된다.
- 두 API에서 `X-Launcher-Token`을 `LAUNCHER_APP_TOKEN`과 상수 시간으로 비교한다.
  앱 토큰이 설정되지 않았거나 연동이 꺼져 있으면 엔드포인트가 없는 것처럼 `404`를 반환한다.
  토큰이 틀렸거나 루프백 직접 연결이 아니거나 프록시를 거친 요청이면 `403`을 반환하고 동작하지 않는다.
- 상태 확인은 토큰 없이 응답해도 된다. 현재 구현은 토큰을 보내지 않으므로 인증 없는
  liveness URL이 필요하다.
- 정지 확인의 요청별 제한은 `health.timeout`(기본 3초)이고, 헤더뿐 아니라 본문까지 그 안에 보내야 한다. 전체 대기 시간인
  `stop-check.timeout`이나 종료 대기 시간인 `shutdown.timeout`과 다르다.

### 3.1 상태 확인

```http
GET {health.url}
```

| 응답 | 런처 판정 |
|---|---|
| HTTP `200` | 정상 |
| 그 외 상태 코드, 연결 실패, 시간 초과 | 실패 |

본문은 읽어 판정하지 않는다. `200 {"status":"DOWN"}`도 정상으로 간주되므로, 앱이
정상이 아닐 때는 `200`을 반환하지 않아야 한다. 시작 직후에는 `health.startup-timeout` 안에
첫 `200`이 필요하고, 실행 중에는 `health.interval`마다 확인한다. 연속 실패가
`health.failure-threshold`에 도달하면 `health.on-failure` 설정에 따라 처리한다.
새 버전의 업데이트 시험에도 이 URL을 사용한다.

업데이트하지 않는 앱에서 URL을 생략하면 `health.ready-delay` 동안 프로세스가 살아 있는지로
시작 완료를 판정하고, 이후에는 프로세스 생존만 확인한다.

### 3.2 업데이트 전 정지 확인

```http
GET {stop-check.url}?toVersion=0.5.7
X-Launcher-Token: <LAUNCHER_APP_TOKEN>
Accept: application/json
```

`toVersion`은 업데이트 대상 버전으로, 판단에 참고할 수 있는 정보다. 이미 쿼리 문자열이 있는
URL에는 `&toVersion=...`이 추가된다.

```http
HTTP/1.1 200 OK
Content-Type: application/json

{"ready": true}
```

```http
HTTP/1.1 200 OK
Content-Type: application/json

{"ready": false, "reason": "문서 인덱싱 중 (3개 남음)"}
```

| 필드 | 타입 | 설명 |
|---|---|---|
| `ready` | boolean | `true`일 때만 업데이트를 위해 정지해도 됨 |
| `reason` | string, 선택 | 대기 이유. 사람에게 보여줄 한 줄, 200자 이내 권장 |

2xx와 JSON의 불리언 `ready: true`가 모두 필요하다. `false`, 필드 누락·타입 오류,
잘못된 JSON, 2xx가 아닌 응답, 연결 실패, 시간 초과는 모두 정지 불가로 취급한다.
런처는 기본 10초 간격으로 다시 묻고, 기본 30분을 넘기면 `rejected`/`busy-timeout`으로
업데이트를 거절한다. `stop-check.timeout=0`이면 무제한이다.

이 요청은 **읽기 전용**이어야 한다. 호출할 때 백업하거나 새 작업을 막지 말고 반복 호출을
허용한다. `ready: true` 응답 뒤 실제 종료 전까지 새 작업이 시작될 수 있으므로 종료 시에도
진행 중인 작업을 정리해야 한다. 관리자의 일반 중지·재시작과 강제 업데이트는 이 확인을 건너뛴다.

### 3.3 정상 종료

```http
POST {shutdown.url}
X-Launcher-Token: <LAUNCHER_APP_TOKEN>
```

인증에 성공하면 `202 Accepted`를 **먼저 반환**하고, 응답이 전송된 뒤 비동기로 서버의 정상
종료를 시작한다. 요청 본문은 없다. 새 요청을 받지 않도록 정리하고 진행 중인 작업과 파일·DB를
안전하게 마무리한다. 정지 확인을 거치지 않은 관리자 중지에도 대응해야 한다.

런처는 프로세스가 종료되기를 `shutdown.timeout`(기본 30초) 동안 기다린다. 종료하지 않으면
프로세스 트리를 강제 종료한다. 종료 API가 없으면 Windows에서는 정상 종료를 보장할 수 없다.
응답 실패 시 현재 구현의 처리 방식은 아래 차이점을 참고한다.

## 4. 앱 서버 → 런처 앱용 API

### 인증 및 호출 원칙

기본 URL은 `LAUNCHER_API_URL`, `{id}`는 `LAUNCHER_APP_ID`를 사용하고 모든 요청에 다음
헤더를 넣는다. ID와 버전 등 경로·쿼리 값은 URL 인코딩한다.

```http
Authorization: Bearer <LAUNCHER_APP_TOKEN>
```

앱 토큰은 자기 앱의 업데이트 경로와 재시작 요청(4.5)에만 쓴다. 다른 앱이나 시작·중지 같은 관리 기능에는 쓸 수
없다. 앱 서버가 런처에 요청하고 브라우저는 앱 서버의 관리자 전용 API를 사용한다. 화면에서
적용·취소를 제공한다면 관리자 권한 검사와 CSRF 방어도 적용한다.

런처 연결 실패는 앱의 본래 기능에 영향을 주지 않게 별도 오류 상태로 표시한다. 조회는 짧은
타임아웃(예: 3초)과 짧은 서버 측 캐시(예: 30초)를 사용할 수 있다. 단, 즉시 확인과 적용 전
버전 재확인은 최대 30초까지 걸릴 수 있으므로 해당 요청의 타임아웃은 별도로 설정한다.

### 4.1 업데이트 상태 조회

```http
GET /apps/{id}/update
Authorization: Bearer <LAUNCHER_APP_TOKEN>
```

`200 OK` 예:

```json
{
  "appId": "rag-agent",
  "source": "github",
  "current": "0.5.6",
  "latest": "0.5.7",
  "available": true,
  "notes": "Release notes",
  "checkedAt": "2026-12-09T00:00:03Z",
  "checkError": null,
  "job": null,
  "lastResult": {
    "status": "ok",
    "version": "0.5.6",
    "from": "0.5.5",
    "reason": "",
    "at": "2026-12-01T00:10:00Z",
    "backup": "none",
    "restore": "none"
  },
  "canCheck": true,
  "canApply": false,
  "canRestart": false
}
```

| 필드 | 설명 |
|---|---|
| `appId`, `source` | 앱 ID, 업데이트 소스(`github`, `folder`, `none`) |
| `current`, `latest` | 현재·마지막으로 확인한 최신 버전. 아직 알 수 없으면 `null`일 수 있음 |
| `available` | 적용 가능한 새 버전이 있는지 |
| `notes` | 릴리즈 노트. 없으면 `null`; 화면에 출력할 때 안전하게 이스케이프 |
| `checkedAt`, `checkError` | 마지막 확인 시각(ISO-8601 UTC)과 오류. 없으면 `null` |
| `job` | 진행 중인 업데이트. 없으면 `null` |
| `lastResult` | 마지막 결과. 없으면 `null`; `status`는 `ok`, `rolled-back`, `rejected`, `interrupted` 등 |
| `canCheck`, `canApply` | 앱에 확인·적용을 허용하는 설정. 실제 동작 성공이나 업데이트 존재를 보장하지 않음 |
| `canRestart` | 앱에 재시작 요청을 허용하는 설정(`app-api.allow-restart`). 업데이트를 쓰지 않는 앱에도 나온다 |

정지 확인 대기 중 `job` 예:

```json
{
  "version": "0.5.7",
  "stage": "waiting-stop",
  "waitingSince": "2026-12-09T09:00:05Z",
  "waitReason": "문서 인덱싱 중 (3개 남음)",
  "waitDeadline": "2026-12-09T09:30:05Z"
}
```

무제한 대기면 `waitDeadline`은 `null`이다. 다른 단계에서는 대기 관련 필드가 없을 수 있다.
화면은 `waiting-stop`에서 이유를 표시하고 `canApply`가 참이면 취소 버튼을 제공할 수 있다. `reason`, 릴리즈 노트,
오류 메시지 등 외부 문자열은 HTML로 표시할 때 이스케이프한다.

### 4.2 즉시 업데이트 확인

```http
POST /apps/{id}/update/check
Authorization: Bearer <LAUNCHER_APP_TOKEN>
```

`app-api.allow-check=true`가 필요하다. 앱마다 수동 확인은 10초 간격으로 제한된다.
확인 완료 시 `200`, 30초 안에 완료되지 않으면 `202`를 반환한다. 응답은 `code`,
`message`, 현재 `update` 객체를 포함한다. `202`이면 나중에 상태 조회로 결과를 확인한다.
확인 결과에 오류가 있을 수 있으므로 상태 조회의 `checkError`도 확인한다.
버튼 권한 판정에는 상태 조회의 `canCheck`를 사용한다.

### 4.3 업데이트 적용

```http
POST /apps/{id}/update/apply?version=0.5.7
Authorization: Bearer <LAUNCHER_APP_TOKEN>
```

`app-api.allow-apply=true`가 필요하다. 상태 조회에서 확인한 `latest` 버전을 명시한다.
`202 Accepted`는 요청 접수이지 업데이트 성공이 아니다. 이후 앱이 종료되고 새 버전으로
기동될 수 있으므로 화면은 연결 끊김과 재연결을 처리하고, 다시 연결되면 `lastResult`를 조회해
성공·롤백·거절을 구분한다. 앱 토큰으로 `force=true`는 사용할 수 없다.

### 4.4 대기 중인 업데이트 취소

```http
POST /apps/{id}/update/cancel
Authorization: Bearer <LAUNCHER_APP_TOKEN>
```

`app-api.allow-apply=true`가 필요하다. `job.stage=waiting-stop`에서만 취소할 수 있다.
`202`는 취소 요청 접수이고, 최종 결과는 상태 조회의 `lastResult`에서 확인한다.
대기 단계가 아니면 `409`다.

### 4.5 앱 재시작 요청

```http
POST /apps/{id}/restart
Authorization: Bearer <LAUNCHER_APP_TOKEN>
```

LLM 연결 정보처럼 기동 시에만 읽는 설정을 바꾼 뒤, 앱이 **자기 자신의** 재시작을 요청한다.
런처 자신은 재시작하지 않으며 다른 앱에도 영향이 없다. `app-api.allow-restart=true`가 필요하고(기본 `false`),
업데이트를 쓰지 않는 앱(`update.source=none`)도 이 설정만으로 토큰과 `LAUNCHER_API_URL`을 받는다.

- 런처는 `202 Accepted`를 **먼저 반환**하고, **5초 뒤** 앱을 정상 종료(`shutdown.url`, 없으면 프로세스 종료)한 다음
  같은 버전으로 다시 띄운다. 그 사이 앱은 브라우저에 응답을 돌려주고 설정 저장 등을 마무리한다.
- 관리자 재시작과 같이 정지 확인(`stop-check.url`)은 묻지 않는다. 재시작 전에 끝내야 할 작업은 요청 전에 끝낸다.
- 재시작 루프를 막기 위해 앱 토큰 요청은 앱마다 30초 간격으로 제한된다(`429`/`too-many-restarts`).
- 업데이트 진행 중이면 `409`/`busy`. 화면은 연결 끊김 뒤 재연결을 처리하고, 버튼 표시는 상태 조회의 `canRestart`로 판정한다.

운영자 설정 예:

```properties
app-api.allow-restart=true
shutdown.url=http://127.0.0.1:8080/internal/launcher/shutdown
```

### 4.6 오류 응답

오류 본문은 보통 `{"code":"...","message":"..."}` 형식이다. `message`는 설명용이며
분기에는 HTTP 상태와 `code`를 사용한다.

| HTTP | 예시 `code` | 의미 |
|---|---|---|
| `400` | `bad-version`, `version-mismatch`, `force-not-allowed` | 버전 누락·불일치 또는 앱 토큰의 강제 적용 |
| `401` | `unauthorized` | 토큰이 없거나 유효하지 않음. 다른 앱 ID로 호출해도 발생할 수 있음 |
| `403` | `forbidden` | 해당 경로나 확인·적용·재시작 권한이 없음 |
| `404` | `unknown-app`, `not-found` | 앱 또는 경로가 없음 |
| `409` | `no-update-source`, `busy`, `dependency-not-running`, `not-newer`, `not-waiting` | 현재 상태에서는 요청할 수 없음 |
| `429` | `too-many-checks`, `too-many-restarts` | 확인·재시작 요청 간격 제한 |
| `503` | `check-failed` | 적용 전 버전 확인 실패 |

## 5. 등록 예와 체크리스트

다음은 앱 코드가 아니라 **운영자가 런처에 등록하는 설정**의 예다. URL 경로와 포트는 앱에
맞춰 바꾼다. 아래 `8080`은 앱의 HTTP 포트이며, 런처 관리 API의 기본 포트 `7070`과는 별개다.

```properties
id=my-app
home=C:/apps/my-app
health.url=http://127.0.0.1:8080/health
stop-check.url=http://127.0.0.1:8080/internal/launcher/stop-check
shutdown.url=http://127.0.0.1:8080/internal/launcher/shutdown
update.source=github
update.github.repo=owner/my-app
app-api.enabled=true
app-api.allow-check=true
app-api.allow-apply=false
backup.paths=data
```

- 실행 가능한 Java jar와 liveness를 준비한다. 업데이트에는 릴리즈 jar와 같은 이름의
  `.sha256` 파일도 필요하다.
- 긴 작업이 있으면 읽기 전용 정지 확인을, 정상 종료가 필요하면 종료 API를 구현한다.
- 백업이 필요하면 운영자가 `backup.paths`를 설정한다. 목표 설계에서는 런처가 앱 정지 후
  백업하고 롤백 시 복원한다. 앱에 백업 API를 요구하지 않는다.
- 업데이트 UI를 만들 때 앱 서버가 앱 토큰으로 호출하고, 권한·오류·비동기 완료·재연결을 처리한다.
- 설정 변경을 재시작으로 적용한다면 운영자가 `app-api.allow-restart=true`를 켜고, 앱은 저장 후 `POST /apps/{id}/restart`를 호출한다.

## 현재 구현과의 차이

이 절은 저장소의 현재 작업 트리를 기준으로 한 관찰이며 배포된 런처의 동작 보증이 아니다.
업데이트 절차 개정(정지 확인 · `backup.paths` 데이터 백업 · `cmd:` hook)은 현재 작업 트리에 구현되어 있다. 개정 전에 배포한
런처는 앱의 `http:` 백업 hook과 `builtin:restore-sqlite`를 쓸 수 있으므로, 배포된 런처 버전에서 확인한다.

| 항목 | 목표 설계 | 현재 작업 트리 |
|---|---|---|
| health 인증 | 모든 요청에 앱 토큰 헤더를 붙이며 health 인증은 선택 | health 요청에는 `X-Launcher-Token`을 보내지 않음 |
| 종료 응답 | 응답 코드와 관계없이 프로세스 종료를 기다림 | 2xx만 정상 종료 요청으로 인정. 그 외 응답·요청 실패 시 프로세스 종료를 시도 |
| 종료 HTTP 요청 제한 | 공통 요청 제한에 `health.timeout` 명시 | 종료 요청 자체는 5초(응답 전체). 프로세스 종료 대기는 별도의 `shutdown.timeout` |

따라서 앱은 health에 토큰을 필수로 요구하지 말고, 종료 API는 인증 후 빠르게 `202`를 반환하는
방식으로 구현한다. 실제 배포본의 업데이트·정지 확인 지원 여부는 해당 버전에서 확인한다.
