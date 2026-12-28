# 타깃 앱 개발자를 위한 API 참조

런처가 관리할 앱이 구현하는 HTTP API와 앱 서버가 호출할 수 있는 런처 API를 설명한다.
기준은 [설계 문서](DESIGN.md) §5.2, §5.3, §6, §7.3, §7.6, §9.3이다.

> **구현 상태**: 이 문서의 계약은 런처에 구현되어 있다(정지 확인 · 런처의 데이터 백업 · `cmd:` hook 포함). 설계와 다르게
> 구현된 종료 응답 처리는 [§3.3](#33-정상-종료)에 적었다. 예전 `http:` 백업 hook과 `builtin:restore-sqlite`는 없앴다 — 지금 런처는
> 그런 설정을 설정 오류로 거절한다. 배포된 런처가 개정 전 버전이면 그 버전에서 확인한다.

## 1. 연동 범위

| 방향 | 기능 | 필수 여부 |
|---|---|---|
| 런처 → 앱 | 상태 확인(liveness) | 업데이트 사용 시 필수, 실행만 하는 앱은 선택 |
| 런처 → 앱 | 업데이트 전 정지 확인 | 선택. 긴 작업이 있으면 권장 |
| 런처 → 앱 | 정상 종료 | 선택. 특히 Windows에서 권장 |
| 앱 서버 → 런처 | 자기 앱의 업데이트 조회·확인·적용·취소 | 선택. 앱의 업데이트 화면에 사용 |
| 앱 서버 → 런처 | 자기 앱 재시작 요청 | 선택. LLM 등 설정 변경을 재시작으로 적용할 때 |
| 앱 → 런처 | 스스로 등록(4.7) | 선택. 런처 설정 파일을 사람이 쓰지 않을 때 |

Java 앱은 이 문서의 계약을 직접 구현하는 대신 연동 라이브러리 `app-launcher-integration`을 쓸 수 있다 — jar 하나에
JDK 전용 클라이언트와 Spring Boot 자동 설정(스타터)이 함께 들어 있다([Java 앱 연동 가이드](JAVA-APP-INTEGRATION.md), [설계 문서](DESIGN.md) §9.5). 스타터는 정지 확인·종료 엔드포인트
(`/internal/launcher/stop-check`, `/internal/launcher/shutdown`)와 보호 규칙, 앱용 API 클라이언트를 제공하고 앱은 "지금 바쁜가"만
`StopGuard`로 알려 준다. 라이브러리를 받는 방법, 설정(`app-launcher.*`), 코드 예는 Java 앱 연동 가이드에 있다.
다른 언어·프레임워크의 앱은 아래 계약을 직접 구현한다.

앱이 구현하는 세 URL의 경로는 정해져 있지 않다. 운영자가 앱별 설정의 `health.url`,
`stop-check.url`, `shutdown.url`에 실제 주소를 적는다. 앱은 런처 없이도 실행할 수 있어야 한다.
`stop-check.url`과 `shutdown.url`은 앱 토큰을 싣고 가므로 같은 PC의 루프백 주소(`127.0.0.1`, `[::1]`, `localhost`)만
받는다 — 그 밖의 주소면 런처가 그 앱을 설정 오류로 등록하지 않는다. `health.url`은 다른 주소도 된다. 예외는 같은 서브넷의 다른 PC 에서
스스로 등록한 원격 앱(4.7)으로, `health.url`·`shutdown.url` 이 그 앱의 PC 주소다.

## 2. 실행 시 전달되는 환경변수

| 변수 | 의미 |
|---|---|
| `LAUNCHER_APP_ID` | 등록된 앱 ID. 앱용 API의 `{id}`로 사용 |
| `LAUNCHER_APP_VERSION` | 실행 중인 앱 버전. 정보용 |
| `LAUNCHER_API_URL` | 앱용 API의 기본 URL. `app-api.enabled=true`이고 업데이트가 활성화되었거나 `app-api.allow-restart=true`일 때 전달. 런처의 실제 bind 주소와 포트로 만든다(기본 `http://127.0.0.1:7070`, `api.bind`가 `0.0.0.0`이면 `127.0.0.1`). 앱 자신의 포트나 정지 확인·종료 주소와는 별개다 |
| `LAUNCHER_APP_TOKEN` | 앱별 토큰. 앱용 API 호출과 정지 확인·종료 요청 인증에 사용 |
| `LAUNCHER_LIFECYCLE_URL` | 종료 예고(4.8)를 보낼 런처 주소. 토큰을 받는 모든 앱에 전달(`LAUNCHER_API_URL` 과 같은 값). `LAUNCHER_API_URL` 과 따로 두는 것은, 그 값이 있으면 앱용 API 를 쓸 수 있다는 뜻이기 때문이다 |

업데이트를 사용하지 않아도 `shutdown.url`이 설정되어 있거나 `app-api.allow-restart=true`이면 토큰이 전달된다.
정지 확인은 업데이트 사용 앱에만 적용된다. 환경변수가 없으면 런처 연동을 비활성화하거나
화면에 런처가 없다고 표시한다. 토큰은 앱 서버에서만 사용하고 브라우저, 로그, 오류 메시지에 노출하지 않는다.
관리자 토큰 `launcher.token`을 앱에 요구하지 않는다.

앱 토큰은 런처 재시작 후에도 유지된다. 운영자가 토큰을 교체하면 실행 중인 앱의 환경변수는
바뀌지 않으므로 새 토큰을 받도록 앱을 재시작해야 한다.

## 3. 런처 → 앱 API

### 공통 보안과 시간 제한

- 정지 확인과 종료 API는 직접 연결한 클라이언트가 루프백인지 확인하고 프록시를 거친 요청을
  거절한다. 단순히 `X-Forwarded-For` 같은 헤더만 신뢰해서는 안 된다. 다른 PC 의 런처에 스스로 등록한 앱(4.7)은 그 런처의 주소에서 온
  요청도 받는다.
- 두 API에서 `X-Launcher-Token`을 `LAUNCHER_APP_TOKEN`과 상수 시간으로 비교한다.
  앱 토큰이 설정되지 않았거나 연동이 꺼져 있으면 엔드포인트가 없는 것처럼 `404`를 반환한다.
  토큰이 틀렸거나 루프백 직접 연결이 아니거나 프록시를 거친 요청이면 `403`을 반환하고 동작하지 않는다.
- 런처는 상태 확인에 토큰을 보내지 않는다. `health.url`은 인증 없이 응답해야 한다.
- 정지 확인의 요청별 제한은 `health.timeout`(기본 3초)이고, 헤더뿐 아니라 본문까지 그 안에 보내야 한다. 전체 대기 시간인
  `stop-check.timeout`이나 종료 대기 시간인 `shutdown.timeout`과 다르다. 종료 요청은 응답 전체를 5초 안에 보내야 한다.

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
진행 중인 작업을 정리해야 한다. 관리자의 일반 중지·재시작도 먼저 이 확인을 기다리며,
관리자 토큰의 `force=true` 요청과 런처 자체 종료만 확인을 건너뛴다.

### 3.3 정상 종료

```http
POST {shutdown.url}
X-Launcher-Token: <LAUNCHER_APP_TOKEN>
```

인증에 성공하면 `202 Accepted`를 **먼저 반환**하고, 응답이 전송된 뒤 비동기로 서버의 정상
종료를 시작한다. 요청 본문은 없다. 새 요청을 받지 않도록 정리하고 진행 중인 작업과 파일·DB를
안전하게 마무리한다. 정지 확인을 거치지 않은 관리자 중지에도 대응해야 한다. 같은 요청이 다시 와도
`202`를 돌려주되 종료는 한 번만 시작한다.

런처는 프로세스가 종료되기를 `shutdown.timeout`(기본 30초) 동안 기다린다. 종료하지 않으면
프로세스 트리를 강제 종료한다. 종료 API가 없으면 Windows에서는 정상 종료를 보장할 수 없다.

런처는 2xx 응답만 종료 요청이 받아들여진 것으로 본다. 그 외 응답이거나 5초 안에 응답 전체가 오지 않으면 곧바로 프로세스
종료를 시도한 뒤 같은 방식으로 `shutdown.timeout`을 기다린다. 설계는 응답과 관계없이 앱이 스스로 끝나기를 기다리는 것이었으나
구현이 이렇게 달라졌다. 따라서 종료 API는 인증 후 곧바로 `202`를 반환하고 종료 작업은 그 뒤에 한다.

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

`app-api.allow-apply=true`가 필요하다. 상태 조회에서 확인한 `latest` 버전을 명시한다. 런처가 알고 있는 최신 버전과 다르면 소스를 다시 확인하지만, 마지막 확인이 10초 안이면 다시 확인하지 않고 `400`/`version-mismatch`로 답한다.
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
  같은 버전으로 다시 띄운다. 그 사이 앱은 브라우저에 응답을 돌려주고 설정 저장 등을 마무리한다. 그 5초 사이에 관리자가
  앱을 멈췄거나 업데이트가 시작됐으면 재시작하지 않는다(런처 로그에만 남는다).
- `stop-check.url`이 설정되어 있으면 5초 뒤에 먼저 정지 가능 여부를 반복 확인한다. `ready:false`, 연결 실패, 응답 오류는
  기다림으로 처리한다. 시간 초과나 취소 때 재시작하지 않고 앱은 계속 실행한다.
- 관리자 토큰은 `?force=true`로 정지 확인을 건너뛸 수 있다. 앱 토큰의 `force=true`는 `400`/`force-not-allowed`다.
- 대기 중 상태는 `GET /apps/{id}/update`의 `lifecycleOperation`에, 취소는
  `POST /apps/{id}/lifecycle/cancel`에 나타난다. 앱 토큰은 자기 토큰으로 요청한 재시작만 취소할 수 있고,
  관리자가 요청한 중지·재시작은 관리자 토큰으로만 취소할 수 있다.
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
| `409` | `no-update-source`, `busy`, `dependency-not-running`, `not-newer`, `not-waiting`, `locked`, `not-approved`, `remote-app` | 현재 상태에서는 요청할 수 없음(`busy`: 업데이트·중지·재시작 작업 중, `locked`: 다른 런처가 이 앱을 관리한다, `not-approved`: 스스로 등록한 앱이 아직 승인 전, `remote-app`: 다른 PC 의 앱이라 런처가 띄우거나 업데이트하지 않는다) |
| `429` | `too-many-checks`, `too-many-restarts` | 확인·재시작 요청 간격 제한 |
| `500` | `internal` | 런처 내부 오류. `message` 에는 런처 로그에서 찾을 참조 번호만 있다 |
| `503` | `check-failed` | 적용 전 버전 확인 실패 |

### 4.7 런처에 스스로 등록

런처 밖에서 실행된 앱이 같은 PC(또는 같은 서브넷의 PC)의 런처에 스스로 등록한다. Java 앱은 연동 라이브러리가 해 준다
([Java 앱 연동 가이드](JAVA-APP-INTEGRATION.md) 3.4). 다른 언어의 앱은 아래 계약대로 보낸다. 설계는 [설계 문서](DESIGN.md) §9.6.

```http
POST /register
Content-Type: application/json
```

- **토큰이 없다.** 런처는 대신 요청이 이 PC(루프백 · 이 PC 의 IP) 또는 런처 PC 와 같은 서브넷에서 왔는지 보고, `Origin` 헤더가 있는
  요청(브라우저)과 JSON 이 아닌 본문, 64KB 넘는 본문을 거절한다. 런처가 띄운 앱(`LAUNCHER_APP_TOKEN` 이 있다)은 보내지 않는다.
- 앱이 준비된 뒤(요청을 받을 수 있을 때) 한 번 보낸다. 연결이 안 되면 런처가 없는 것이다 — 간격을 늘리며(Java 라이브러리는 1·2·4·8분)
  다시 보내고, 정해진 횟수(Java 라이브러리는 처음 포함 5회)에서 그만둔다. 런처 없이 실행되는 앱이 끝없이 시도하지 않게.
  `429`·`5xx` 도 다시 보낸다. 그 밖의 답을 받으면 멈춘다.
- 앱 화면에 [런처 접속] 버튼을 둔다면 같은 요청을 한 번 더 보내면 된다 — 별도 API 는 없다. 이미 감시 중이면 `409 already-running` 이다.

같은 PC 의 런처에 보내는 본문:

```json
{
  "id": "my-app",
  "pid": 12345,
  "version": "1.2.3",
  "home": "C:/apps/my-app",
  "jar": "C:/apps/my-app/my-app-1.2.3.jar",
  "javaBin": "C:/Program Files/Java/jdk-21/bin/java.exe",
  "javaOpts": ["-Xmx1g"],
  "args": ["--server.port=8080"],
  "env": { "DATA_DIR": "C:/apps/my-app/data" },
  "healthUrl": "http://127.0.0.1:8080/health",
  "stopCheckUrl": "http://127.0.0.1:8080/internal/launcher/stop-check",
  "shutdownUrl": "http://127.0.0.1:8080/internal/launcher/shutdown",
  "github": { "repo": "owner/my-app", "asset": "my-app-{version}.jar", "apply": "manual" }
}
```

- `home` 은 작업 폴더, `jar` 는 `java -jar` 로 실행한 jar 의 절대 경로다. 런처는 나중에 `home` 에서
  `{javaBin} {javaOpts} -jar {jar} {args}` 로 앱을 다시 띄운다. `env` 는 다시 띄울 때도 줄 환경변수만 싣는다. `github` 은 선택이다.
- 런처는 `apps/<id>.properties` 를 만들고(`approved=false`) `pid` 의 프로세스에 붙는다. 관리자가 승인하기 전에는 감시와 종료만 한다.

같은 서브넷의 다른 PC 의 런처(런처가 `register.remote=true` 일 때)에는 `id` · `version` · `home` · `healthUrl` · `shutdownUrl` ·
`github` 만 보낸다. 런처는 URL 의 호스트를 요청이 온 주소로 바꿔 적고, 감시와 정상 종료 요청만 한다. 앱은 런처 PC 에서 닿는 주소로
열려 있어야 하고, 정지 확인·종료·상태 확인은 그 런처 주소에서 온 요청에 답한다.

응답:

```json
201 {"result":"registered","appId":"my-app","token":"<앱 토큰>","apiUrl":null,"approved":false,"remote":false,
     "state":"starting","warnings":[]}
```

| HTTP · `result`/`code` | 뜻 |
|---|---|
| `201 registered` | 새로 등록했다. `token` 이 이 프로세스의 앱 토큰이다 |
| `200 adopted` | 이미 등록된 앱 — 이 프로세스에 다시 붙었다. 새 `token`. 운영자가 쓴 설정도 런처가 띄울 jar 와 같은 jar 로 실행했으면 붙는다 |
| `200 known` | `enabled=false` 이거나, 운영자가 쓴 설정인데 다른 jar 로 실행했다 — 런처는 이 프로세스를 감시하지 않는다. `token` 없음 |
| `400 bad-request` | 본문의 값이 잘못됐거나 설정 파일로 옮길 수 없다 |
| `403 register-disabled` · `remote-disabled` · `not-local` · `browser` | 런처가 등록을 받지 않는다 / 다른 PC 의 등록을 받지 않는다 / 서브넷 밖 / 브라우저발 |
| `409 id-taken` · `home-taken` · `jar-mismatch` · `already-running` · `updating` · `config-error` | 같은 id·폴더의 다른 등록, 런처가 띄우는 jar 와 다름, 이미 감시 중, 업데이트 중, 그 앱 설정 오류 |
| `415` · `413` | JSON 이 아님 · 64KB 초과 |
| `429 too-many-registrations` | 1분에 새 등록 5개 상한 |

- `token` 은 메모리에만 두고 `LAUNCHER_APP_TOKEN` 처럼 쓴다 — 정지 확인·종료 요청의 `X-Launcher-Token` 확인과 앱용 API 호출.
- `apiUrl` 은 앱용 API 를 쓸 수 있는 앱(업데이트 설정이 있거나 `app-api.allow-restart=true`)에만 온다 — `LAUNCHER_API_URL` 처럼 쓴다.
- 원격 앱(`"remote": true`)의 토큰은 `GET /apps/{id}/update` 와 종료 예고(4.8)만 부를 수 있다(그 밖은 `403`).
- 종료 예고는 등록 요청을 보낸 런처 주소로 보낸다(`apiUrl` 이 없는 앱도).

### 4.8 종료 예고 · 생존 알림

앱이 **스스로** 끝날 때(사람이 창을 닫음, SIGTERM, 앱의 종료 명령) 런처에 미리 알린다. 런처는 알림을 힌트로만 쓰고 직접 확인한
뒤 상태를 바꾼다 — 같은 PC 면 프로세스가 끝나기를, 다른 PC 면 상태 확인이 실패하기를 `shutdown.timeout` 동안 기다린다. 확인되면
크래시가 아니라 `STOPPED`("the app shut itself down")가 되고 다시 띄우지 않는다. 설계는 [설계 문서](DESIGN.md) §9.8.

```http
POST /apps/{id}/lifecycle
Authorization: Bearer <LAUNCHER_APP_TOKEN>
Content-Type: application/json

{"event":"stopping","pid":12345,"reason":"context-closed"}
```

- 주소: `LAUNCHER_API_URL`, 없으면 `LAUNCHER_LIFECYCLE_URL`. 스스로 등록한 앱은 등록한 런처 주소. 토큰은 그 앱의 앱 토큰이다 — 앱용 API
  를 쓰지 않는 앱의 토큰, 원격 앱의 조회 전용 토큰도 된다. 관리자 토큰은 `403`.
- `pid`: 이 프로세스의 pid. 같은 PC 의 앱은 필수(없으면 `400`). 원격 앱은 보내지 않아도 된다. `reason`: 보이기용(200자까지).
- 보내지 않는다: 준비 전(기동 실패는 크래시다), 런처가 종료를 요청했을 때(3.3 — 런처가 이미 안다), 토큰이 없을 때.
- 한 번만, 짧게(연결 300ms, 전체 2초) 보내고 다시 하지 않는다. 종료를 늦추지 않는 것이 먼저다 — 못 보내도 런처의 평소 감시가 잡는다.

| 응답 | 뜻 |
|---|---|
| `202 accepted` | 받았다. 런처가 확인한다 (`already noted` — 이미 받음) |
| `202 ignored` | 받았지만 할 일이 없다 — 런처가 멈추는 중·업데이트 중이거나 감시하지 않는 상태 |
| `400 bad-event` · `bad-request` | 모르는 `event` · `pid` 없음 |
| `401` | 이 앱의 토큰이 아니다(토큰 교체 뒤의 옛 토큰 포함) |
| `409 pid-mismatch` | 런처가 감시하는 프로세스가 아니다 — 무시했다 |
| `404` | 이 경로가 없는 옛 런처 — 보내지 않아도 된다 |

- 런처가 종료 코드를 알면(런처가 띄운 프로세스) 코드가 이긴다 — 0 이 아니면 예고가 있어도 크래시다.

**생존 알림** — 같은 경로로 몇 분마다(Java 라이브러리는 5분 ±20%) 보낸다. 런처가 감시를 멈춘(`OFFLINE`) 앱이 다시 답하게 됐을 때 감시를
다시 시작하게 한다. 감시 중인 앱에는 아무 일도 하지 않는다 — 상태 확인을 대신하지 않는다.

```json
{"event":"alive","pid":12345}
```

| 응답 | 뜻 · 앱이 할 일 |
|---|---|
| `200 monitored` | 감시 중이다 |
| `202 checking` | 감시를 멈춘 앱이다 — 런처가 상태 확인을 한 번 하고, 답하면 다시 감시한다 |
| `200 not-monitored` | 멈춘(`STOPPED`) 앱이다 — 사람의 뜻이라 바꾸지 않는다 |
| `409 pid-mismatch` | 런처가 쥔 프로세스가 아니다 |
| `401` | 런처가 이 토큰을 모른다 — 스스로 등록한 앱이면 등록 요청(4.7)을 처음부터 다시 보낸다. 런처가 띄운 앱이면 그만둔다 |
| `404` · `400 bad-event` | 생존 알림을 모르는 런처 — 그만둔다 |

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
  `.sha256` 파일도 필요하다. 운영자가 `update.signature.public-key`를 설정했다면 그 체크섬 파일의 Ed25519 서명
  `<jar>.sha256.sig`도 함께 올린다(만드는 방법은 [설계 문서](DESIGN.md) §7.8).
- 긴 작업이 있으면 읽기 전용 정지 확인을, 정상 종료가 필요하면 종료 API를 구현한다.
- 백업이 필요하면 운영자가 `backup.paths`를 설정한다. 런처가 앱을 멈춘 뒤 백업하고 롤백 때
  복원한다. 앱에 백업 API를 요구하지 않는다.
- 업데이트 UI를 만들 때 앱 서버가 앱 토큰으로 호출하고, 권한·오류·비동기 완료·재연결을 처리한다.
- 설정 변경을 재시작으로 적용한다면 운영자가 `app-api.allow-restart=true`를 켜고, 앱은 저장 후 `POST /apps/{id}/restart`를 호출한다.
