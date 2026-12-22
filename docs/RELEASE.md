# 릴리즈와 배포

새 버전을 만들어 GitHub 릴리즈로 게시하는 방법과, 그 릴리즈를 운영자·앱 개발자가 받아 쓰는 길을 정리합니다. 설치와 서비스 등록은 [INSTALLATION.md](INSTALLATION.md), 앱 쪽 연동은 [JAVA-APP-INTEGRATION.md](JAVA-APP-INTEGRATION.md)에 있습니다.

- [릴리즈가 쓰이는 길](#릴리즈가-쓰이는-길)
- [릴리즈가 갖춰야 할 모양](#릴리즈가-갖춰야-할-모양)
- [스크립트로 릴리즈하기](#스크립트로-릴리즈하기) — 상황별 네 가지 경우
- [게시 확인](#게시-확인)
- [릴리즈를 받아 쓰기](#릴리즈를-받아-쓰기)
- [문제가 생겼을 때](#문제가-생겼을-때)
- [수작업 릴리즈](#수작업-릴리즈) — 스크립트를 쓸 수 없을 때
- [릴리즈 전 로컬에서 띄워 보기](#릴리즈-전-로컬에서-띄워-보기) — `run_by_jar`

## 릴리즈가 쓰이는 길

```
이 PC: 빌드·검증 → 커밋·태그 vX.Y.Z → 푸시 → GitHub 릴리즈 게시
                                  (설치 ZIP · 런처 jar · 콘솔 jar + .sha256 · 연동 라이브러리 jar · pom · SHA256SUMS)
                                                        │
               ┌────────────────────────────────────────┼────────────────────────────────────────┐
운영자: 설치 ZIP 을 풀고 --install (새 설치)       설치된 런처: 콘솔 jar 를         앱 개발자: 연동 jar + pom 을 앱 저장소의
       또는 서비스를 멈추고 런처 jar 만 바꾼 뒤    보통의 앱 업데이트로 받는다      libs/maven/ 에 넣고 의존성 버전을 올린다
       다시 시작 (업그레이드)
```

- **릴리즈는 이 PC 에서 만듭니다.** GitHub Actions 는 쓰지 않습니다(빌드 비용이 들지 않고 비밀이 GitHub 에 올라가지 않습니다). 도구는 `scripts/release.sh`(Linux · macOS · Git Bash)와 `scripts\release.cmd`(Windows — Git for Windows 의 bash 로 같은 스크립트를 실행)입니다.
- **런처는 자기 자신을 업데이트하지 않습니다**([DESIGN §1.3](DESIGN.md)). 이 저장소의 릴리즈는 사람이 받아 설치합니다. app-launcher 가 GitHub 릴리즈를 보고 교체하는 것은 런처에 등록된 **앱**의 릴리즈이고, 그 모양은 [DESIGN §7.8](DESIGN.md)·[TARGET-APP-API.md](TARGET-APP-API.md)를 따릅니다 — 이 문서와 섞지 마세요.
- **웹 관리 화면(콘솔)은 런처가 띄우는 앱 하나입니다**([DESIGN §9.7](DESIGN.md)). 설치 ZIP 에 들어 있고, 설치된 콘솔은 이 저장소의 릴리즈를 업데이트 소스로 보므로(`update.source=github`) 콘솔 jar 와 그 `.sha256` 이 바로 앱 릴리즈의 모양(§7.8)을 따릅니다. 게시하면 각 런처의 콘솔에 새 버전이 보이고, 적용은 운영자가 합니다(`update.apply=manual`).
- **런처와 연동 라이브러리는 같은 버전 번호로 함께 나갑니다.** 둘 사이의 약속은 HTTP 계약이고 필드 추가만 하므로([DESIGN §9.5](DESIGN.md) 호환) 서로 다른 버전끼리도 동작하지만, 릴리즈 번호는 하나로 둡니다.

## 릴리즈가 갖춰야 할 모양

스크립트는 이 모양을 지켜 만들고 검증합니다. 수작업이라면 하나하나 확인해야 합니다.

| 항목 | 규칙 |
|---|---|
| 태그 | `vX.Y.Z` — 예: `v0.2.0`, 릴리즈 커밋에 붙입니다 |
| pom 버전 | 다섯 곳이 모두 `X.Y.Z`: `pom.xml`, `launcher/pom.xml`·`console/pom.xml`·`dist/pom.xml` 의 `<parent>`, `integration/pom.xml`(부모를 상속하지 않아 따로 적혀 있습니다). 스크립트가 함께 바꾸고, 다섯이 다르면 시작하지 않습니다 |
| 첨부 파일 1 | `app-launcher-X.Y.Z-install.zip` — `launcher.cmd`, `launcher.sh`, `app-launcher-X.Y.Z.jar`, `console/versions/X.Y.Z/app-launcher-console-X.Y.Z.jar`(콘솔의 버전 배치 그대로 — `--install` 이 `console/current.txt` 와 `apps/console.properties` 를 씁니다). 새로 설치할 때 받는 파일. `dist` 모듈이 만듭니다 |
| 첨부 파일 2 | `app-launcher-X.Y.Z.jar` — 런처만. 업그레이드 때 이것만 바꿉니다. 매니페스트의 `Implementation-Version` 이 `X.Y.Z` 여야 합니다(`--version` 과 `GET /launcher` 가 보이는 값) |
| 첨부 파일 3 | `app-launcher-console-X.Y.Z.jar` — 웹 관리 화면. 설치된 콘솔이 업데이트로 받는 파일. 매니페스트의 `Implementation-Version` 과 jar **루트**의 `META-INF/build-info.properties` 의 `build.version` 이 `X.Y.Z` 여야 합니다 — 런처의 업데이트가 이 값을 검증합니다(`update.verify.build-info`) |
| 첨부 파일 4 | `app-launcher-console-X.Y.Z.jar.sha256` — 위 jar 의 체크섬(`sha256sum` 형식). 런처의 GitHub 업데이트 소스는 jar 옆에 이 파일이 없으면 그 릴리즈를 받지 않습니다 |
| 첨부 파일 5 | `app-launcher-integration-X.Y.Z.jar` — 앱에 넣는 연동 라이브러리 |
| 첨부 파일 6 | `app-launcher-integration-X.Y.Z.pom` — `integration/pom.xml` 을 파일 기반 Maven 저장소에 맞는 이름으로 바꾼 것. 부모 pom 이 없어야 합니다(앱이 이 두 파일만으로 빌드되게, [DESIGN §9.5](DESIGN.md)) |
| 첨부 파일 7 | `SHA256SUMS` — `sha256sum` 형식(`<해시 64자>  <파일 이름>`, 줄 끝 LF), 위 여섯 파일 |
| 상태 | **게시됨** — 초안(draft)도, 시험판(pre-release)도 아니어야 합니다. `-SNAPSHOT` 버전은 내보내지 않습니다([DESIGN §9.5](DESIGN.md)) |

## 스크립트로 릴리즈하기

아래 예시는 pom 버전이 `0.2.0-SNAPSHOT` 일 때 `0.2.0` 을 릴리즈합니다 — 첫 릴리즈가 바로 이 경우입니다. 명령은 저장소 루트에서 실행합니다.

| 환경 | 명령 |
|---|---|
| Windows (cmd · PowerShell) | `scripts\release.cmd [옵션]` |
| Linux · macOS · Git Bash | `sh scripts/release.sh [옵션]` — 아래 예시의 `scripts\release.cmd` 를 이것으로 바꿔 읽으세요 |

| 옵션 | 뜻 |
|---|---|
| `X.Y.Z` | 릴리즈할 버전. 생략하면 pom 버전에서 `-SNAPSHOT` 을 뗀 값입니다 |
| `--build-only` | 빌드·검증만 하고 끝냅니다. pom 은 되돌리고 git 은 건드리지 않습니다 |
| `--no-publish` | 커밋·태그까지 로컬에서만 하고, 푸시·게시 명령은 출력만 합니다 |
| `--pr` | `main` 이 PR 만 받을 때 — 릴리즈 브랜치로 PR 을 열고 릴리즈는 초안으로 둡니다 |
| `-st`, `--skip-test` | 테스트를 건너뜁니다(`-DskipTests`). `--skip-tests` 도 받습니다 |
| `--next X.Y.Z-SNAPSHOT` | 릴리즈 뒤 이어 갈 개발 버전. 릴리즈 버전보다 높아야 합니다. 기본은 patch + 1 |
| `--notes-file F` | 릴리즈 노트를 파일 F 에서 읽습니다(상대 경로는 실행한 폴더 기준). `--no-publish` 가 출력하는 명령에도 들어갑니다. 기본은 GitHub 가 병합된 작업으로 만듭니다 |

`--next`·`--notes-file` 은 값이 꼭 있어야 합니다 — 값 없이 주면(맨 끝에 두거나 바로 다른 옵션이 오면) 아무것도 바꾸지 않고 멈춥니다.
| `-h`, `--help` | 사용법 — 스크립트 머리말 전체가 나옵니다 |

환경변수 `RELEASE_MVN`·`RELEASE_GH`(명령 이름이나 경로)로 바꿀 수 있고, Windows 에서는 `RELEASE_BASH` 로 쓸 bash 를 정할 수 있습니다. Maven 은 `RELEASE_MVN` → 프로젝트의 `./mvnw` → `PATH` 의 `mvn` 순으로 고르고, Java 21 이상이어야 합니다.

**스크립트는 시작하자마자 두 가지를 확인하고, 하나라도 어긋나면 아무것도 하지 않고 멈춥니다**(`--build-only` 포함, 모든 경우).
- 지금 브랜치가 `main` 이어야 합니다. 다른 브랜치에서 릴리즈하는 옵션(`--any-branch`)과 환경변수(`RELEASE_BRANCH`)는 없앴습니다.
- 커밋되지 않은 것이 없어야 합니다 — 수정·스테이징된 파일, 새 파일(무시 목록의 `target/` 등은 제외), 진행 중인 merge·rebase·cherry-pick·revert·bisect. 그런 파일은 빌드에는 들어가지만 릴리즈 커밋에는 없어서, 태그로 같은 결과물을 다시 만들 수 없게 됩니다. stash 가 남아 있으면 알려만 줍니다.

### 어느 경우인가

| | **gh 있음** (`gh auth status` 가 로그인됨) | **gh 없음** |
|---|---|---|
| **`main` 에 직접 push 가능** | [경우 1](#경우-1--main-직접-push--gh-있음) — 명령 하나로 게시까지 | [경우 2](#경우-2--main-직접-push--gh-없음) — 푸시와 게시를 손으로 |
| **`main` 은 PR 로만 받음** | [경우 3](#경우-3--main-은-pr-만--gh-있음) — PR 병합 뒤 게시 명령 하나 | [경우 4](#경우-4--main-은-pr-만--gh-없음) — 푸시·PR·게시를 손으로 |

- **gh 확인:** `gh auth status` 가 `Logged in to github.com` 을 출력하면 "gh 있음"입니다. 설치는 `winget install GitHub.cli`, 로그인은 `gh auth login`(처음 한 번)입니다.
- **`main` 이 PR 만 받는지 확인:** GitHub 저장소의 *Settings → Branches*(또는 *Rules*)에서 `main` 에 "Require a pull request before merging" 이 켜져 있으면 PR 만 받습니다. 모르겠으면 경우 1·2 로 해 보세요. 푸시가 거절되면 원격에는 아무것도 올라가지 않으니, [스크립트가 멈췄을 때](#스크립트가-멈췄을-때)의 "`main` 푸시가 거절됨" 줄을 따라 PR 로 이어 가면 됩니다.

### 모든 경우에 공통 — 시작 전 준비

1. 최신 `main` 에서 시작하고, 작업 트리가 깨끗해야 합니다(새 파일도 없어야 합니다 — 스크립트가 거절합니다):
   ```bash
   git switch main
   git pull
   git status          # "nothing to commit, working tree clean"
   ```
2. pom 버전을 확인합니다. `0.2.0-SNAPSHOT` 이면 스크립트는 `-SNAPSHOT` 을 뗀 `0.2.0` 을 릴리즈하고, 끝나면 다섯 pom 을 `0.2.1-SNAPSHOT` 으로 올려 둡니다. 다른 버전으로 하려면 `scripts\release.cmd 0.3.0` 처럼 버전을 줍니다.

   **첫 릴리즈는 `0.2.0` 입니다**(`0.1.x` 는 내보내지 않았습니다 — 웹 관리 화면을 더하면서 `0.2.0` 으로 올렸습니다). pom 이 `0.2.0-SNAPSHOT` 이므로 버전 없이 `scripts\release.cmd` 로 실행하면 됩니다. pom 이 `-SNAPSHOT` 이 아닌 릴리즈 버전 그대로라면 그 버전을 꼭 적어야 하고(예: `scripts\release.cmd 0.3.0`), 스크립트는 릴리즈 커밋 없이 **현재 커밋**에 태그를 붙인 뒤 다음 SNAPSHOT 으로 올립니다.
3. 문서의 버전 표기를 확인합니다. README · [JAVA-APP-INTEGRATION.md](JAVA-APP-INTEGRATION.md) · [INSTALLATION.md](INSTALLATION.md) · `examples/app-launcher-winsw.xml` 의 의존성 예시와 파일 이름(`0.2.0` 등)은 스크립트가 바꾸지 않습니다. 새 버전을 안내하려면 릴리즈 전에 따로 커밋해 둡니다.
4. (선택) 먼저 시험 빌드를 해 봅니다. git 은 건드리지 않고 `target\release\` 에 릴리즈 파일만 만듭니다:
   ```bash
   scripts\release.cmd --build-only
   ```

**스크립트가 묻는 질문은 세 번이고, 모두 `y` 로 답합니다.** 다른 답은 전부 "아니오"이며, 그때까지 한 일을 되돌리고 멈춥니다.

| 언제 | 질문 | 뜻 |
|---|---|---|
| 빌드 전 | `Make a release now? (…)` | 괄호 안이 이번 실행이 할 일입니다 — 푸시·게시 여부를 확인하세요 |
| 빌드 전 | `Release version 0.2.0 (tag v0.2.0; …) - is this the right version?` | 버전·태그·다음 SNAPSHOT 확인. pom 이 이미 그 버전이면 "no release commit" 이라고 덧붙습니다 |
| 빌드·검증 뒤, 커밋 전 | `Commit, tag …?` / `Create branch release/0.2.0 …?` | 여기서 `y` 를 해야 git 에 커밋이 생깁니다 |

빌드는 두 모듈의 테스트를 전부 돌립니다 — 진짜 자식 프로세스를 띄우는 시나리오 테스트(`@Tag("scenario")`)까지 포함해 1~2분 걸립니다. 방금 같은 커밋으로 테스트를 다 돌렸다면 `-st` 를 붙여 건너뛸 수 있습니다(예: `scripts\release.cmd -st`).

릴리즈 파일은 `target\release\` 에 일곱 개(`app-launcher-0.2.0-install.zip`, `app-launcher-0.2.0.jar`, `app-launcher-console-0.2.0.jar`, `app-launcher-console-0.2.0.jar.sha256`, `app-launcher-integration-0.2.0.jar`, `app-launcher-integration-0.2.0.pom`, `SHA256SUMS`)로 남습니다. **게시가 끝날 때까지 `mvnw clean` 을 하지 마세요** — 손으로 올려야 할 때 이 파일들이 필요합니다.

### 경우 1 — main 직접 push + gh 있음

1. 실행합니다:
   ```bash
   scripts\release.cmd
   ```
2. 질문 셋에 `y`.
3. 스크립트가 나머지를 다 합니다: `main` 에 `release: v0.2.0` 커밋 → 태그 `v0.2.0` → `chore: begin 0.2.1-SNAPSHOT` 커밋 → `main` 과 태그 푸시 → 초안 릴리즈에 일곱 파일 업로드 → 게시. 마지막 줄이 `release: published v0.2.0: …` 이면 끝입니다.
4. [게시 확인](#게시-확인)으로 갑니다.

### 경우 2 — main 직접 push + gh 없음

1. 로컬에서 커밋·태그까지만 하도록 실행합니다:
   ```bash
   scripts\release.cmd --no-publish
   ```
2. 질문 셋에 `y`. 로컬 `main` 에 커밋 둘(pom 이 이미 릴리즈 버전이었으면 하나)과 태그 `v0.2.0` 이 생기고, 스크립트가 남은 명령을 출력하고 멈춥니다. 출력되는 `gh …` 명령은 gh 가 없으니 건너뜁니다.
3. 푸시합니다:
   ```bash
   git push origin main
   git push origin v0.2.0
   ```
4. GitHub 에서 게시합니다 — 저장소의 *Releases → Draft a new release*:
   1. *Choose a tag* 에서 방금 푸시한 `v0.2.0` 을 고릅니다(새 태그를 만들지 마세요).
   2. 제목은 `0.2.0`, *Generate release notes* 를 누릅니다.
   3. `target\release\` 의 일곱 파일을 끌어다 놓고, **업로드가 모두 끝날 때까지** 기다립니다. 업로드가 실패하면 [웹에서 파일 업로드가 실패할 때](#웹에서-파일-업로드가-실패할-때).
   4. *Set as a pre-release* 는 체크하지 않은 채 *Publish release*.
5. [게시 확인](#게시-확인)으로 갑니다.

### 경우 3 — main 은 PR 만 + gh 있음

1. PR 모드로 실행합니다:
   ```bash
   scripts\release.cmd --pr
   ```
2. 질문 셋에 `y`. 스크립트가 하는 일: 새 브랜치 `release/0.2.0` 에 커밋 둘과 태그 `v0.2.0` → 브랜치와 태그 푸시 → **초안** 릴리즈에 일곱 파일 업로드 → `release/0.2.0` → `main` PR 생성 → 로컬은 `main` 으로 돌아옵니다. **이 시점의 릴리즈는 초안이라 아직 아무에게도 보이지 않습니다.**
3. 출력된 PR 을 GitHub 에서 열어 **"Create a merge commit"** 으로 병합합니다. 병합 버튼 옆 ▾ 에서 고르고, *Squash and merge* 나 *Rebase and merge* 는 쓰지 않습니다(태그가 붙은 커밋이 `main` 이력에서 빠집니다). 이 항목이 없으면 *Settings → General → Pull Requests* 에서 "Allow merge commits" 를 켜야 합니다.
4. 병합된 뒤 릴리즈를 게시합니다:
   ```bash
   gh release edit v0.2.0 --draft=false
   ```
5. 로컬을 정리합니다:
   ```bash
   git switch main
   git pull
   git branch -d release/0.2.0
   git push origin --delete release/0.2.0     # PR 화면에서 "Delete branch" 를 눌렀다면 생략
   ```
   **`release/0.2.0` 브랜치는 지워야 합니다** — 남아 있으면 같은 버전으로 `--pr` 을 다시 실행할 때 스크립트가 거절합니다(다음 버전에는 영향 없음).
6. [게시 확인](#게시-확인)으로 갑니다.

### 경우 4 — main 은 PR 만 + gh 없음

1. PR 모드 + 로컬 전용으로 실행합니다:
   ```bash
   scripts\release.cmd --pr --no-publish
   ```
2. 질문 셋에 `y`. 로컬에 브랜치 `release/0.2.0`(커밋 둘)과 태그 `v0.2.0` 이 생기고, 로컬은 `main` 으로 돌아옵니다(`main` 은 그대로). 출력되는 `gh …` 명령은 건너뜁니다.
3. 브랜치와 태그를 푸시합니다:
   ```bash
   git push origin release/0.2.0
   git push origin v0.2.0
   ```
4. GitHub 에서 PR 을 만듭니다: 저장소 첫 화면의 *Compare & pull request*(또는 *Pull requests → New pull request*, base `main` ← compare `release/0.2.0`). 제목은 `release: v0.2.0`.
5. PR 을 **"Create a merge commit"** 으로 병합합니다(경우 3 의 3번과 같은 주의).
6. 병합된 뒤 릴리즈를 게시합니다 — 경우 2 의 4번과 같습니다(*Releases → Draft a new release* → 태그 `v0.2.0` → 일곱 파일 업로드 → *Publish release*). 이 경우는 병합 뒤에 릴리즈를 처음 만드므로 초안 단계를 거칠 필요가 없습니다.
7. 로컬을 정리합니다 — 경우 3 의 5번과 같습니다.
8. [게시 확인](#게시-확인)으로 갑니다.

## 게시 확인

릴리즈 페이지의 `v0.2.0` 이 **Latest** 표시를 달고 있고 일곱 파일이 붙어 있어야 합니다. API 로는 다음과 같이 확인합니다:

```bash
curl -s https://api.github.com/repos/skax-sh-min/app-launcher/releases/latest
# "tag_name": "v0.2.0" 이고, 첨부 파일 일곱이 모두 "state": "uploaded"
```

받은 파일이 올린 파일과 같은지 확인하려면 일곱 파일을 한 폴더에 받아 체크섬을 대조하고, 설치 ZIP 의 런처가 새 버전을 말하는지 봅니다:

```bash
sha256sum -c SHA256SUMS                          # 여섯 줄 모두 OK
unzip -q app-launcher-0.2.0-install.zip -d try && sh try/launcher.sh --version    # app-launcher 0.2.0
```
```powershell
# Windows PowerShell — 해시를 SHA256SUMS 의 값과 비교
Get-FileHash app-launcher-0.2.0-install.zip, app-launcher-0.2.0.jar, app-launcher-console-0.2.0.jar, app-launcher-console-0.2.0.jar.sha256, app-launcher-integration-0.2.0.jar, app-launcher-integration-0.2.0.pom
```

## 릴리즈를 받아 쓰기

| 누가 | 무엇을 | 방법 |
|---|---|---|
| 운영자 — 새 설치 | `app-launcher-X.Y.Z-install.zip` | 설치 폴더에 풀고 `launcher.cmd --install` / `./launcher.sh --install` — [INSTALLATION.md §2](INSTALLATION.md) |
| 운영자 — 콘솔 업데이트 | (자동으로 보임) | 설치된 콘솔이 이 릴리즈를 새 버전으로 봅니다. 콘솔 화면(콘솔 앱의 업데이트 탭) 또는 `--ctl update apply console` 로 적용합니다 — 보통의 앱 업데이트(trial · 롤백 포함). 0.2.0 전에 설치한 곳은 [INSTALLATION.md §10.1](INSTALLATION.md) 대로 콘솔을 더합니다 |
| 운영자 — 업그레이드 | `app-launcher-X.Y.Z.jar` | 런처 서비스를 멈추고 → 새 jar 를 설치 폴더에 두고(옛 jar 는 지워도 되고 남겨도 됩니다 — 아래) → 서비스를 시작합니다. 기본 `on-shutdown=leave-running` 이면 앱은 그동안 계속 돌고, 새 런처가 다시 붙습니다([DESIGN §5.4](DESIGN.md)). Windows 의 WinSW 서비스는 앱도 함께 끝냅니다([INSTALLATION.md §8.1](INSTALLATION.md)) |
| 앱 개발자 | `app-launcher-integration-X.Y.Z.jar` + `.pom` | 앱 저장소의 `libs/maven/com/applauncher/app-launcher-integration/X.Y.Z/` 에 두 파일을 넣고 의존성 버전을 올립니다 — [JAVA-APP-INTEGRATION.md §2](JAVA-APP-INTEGRATION.md) |

- `launcher.cmd`·`launcher.sh` 는 폴더의 `app-launcher-*.jar` 중 **버전이 가장 높은 것**을 실행합니다(`0.10.0` > `0.9.0`, `1.2.0` > `1.2.0-SNAPSHOT`). 옛 jar 를 남겨 두면 새 jar 를 지우는 것만으로 되돌릴 수 있지만, 무엇이 도는지 헷갈리지 않게 정리해 두는 편이 낫습니다.
- systemd 예제는 `launcher.sh` 를 실행하므로 고칠 것이 없습니다. WinSW 는 `app-launcher.xml` 의 jar 버전을 새 버전으로 바꿉니다. 서비스가 `app-launcher.jar` 라는 고정 이름을 쓰는 옛 배치면, 새 jar 를 그 이름으로 바꿔 덮어씁니다.
- 런처 설정(`launcher.properties`, `apps/*.properties`)과 토큰은 업그레이드로 바뀌지 않습니다. 새 버전에서 설정 키가 바뀌었으면 릴리즈 노트에 적고, 교체 뒤 `--validate` 로 확인합니다.

## 문제가 생겼을 때

### 스크립트가 멈췄을 때

| 상황 | 상태 | 할 일 |
|---|---|---|
| 빌드 전 질문에서 아니오 · 사전 점검 실패(`releases are made from 'main' only` · `uncommitted work` · `… is in progress` · `behind origin` · `tag … already exists` · `branch release/… already exists` · `the poms do not agree` 등) | **아무것도 바뀌지 않음** | 메시지의 원인을 고치고 처음부터 다시 실행합니다(다른 브랜치면 `git switch main`, 커밋 안 된 것은 커밋하거나 `git stash -u`, 뒤처짐은 `git pull`, 남은 `release/…` 브랜치는 경우 3 의 5번처럼 삭제, pom 버전이 다르면 다섯 곳을 맞춰 커밋) |
| 빌드·테스트·검증 실패, 또는 커밋 전 질문에서 아니오 | 다섯 pom 이 되돌려짐, git 불변 | 원인을 고치고 다시 실행합니다. 검증 실패(`not releasing`)는 메시지에 어느 파일의 무엇이 틀렸는지 나옵니다 |
| 경우 1·2 에서 `git push origin main` 이 거절됨(보호된 `main`) | 로컬 `main` 에 커밋 + 태그, 원격은 그대로 | `git branch release/0.2.0` 뒤 `git push origin release/0.2.0 v0.2.0` → 경우 4 의 4번부터 이어서 합니다. 병합 뒤 `git pull` 하면 로컬 `main` 이 원격과 맞춰집니다 |
| 경우 1·3 에서 `creating the draft release failed` | 브랜치·태그는 푸시됨 | 스크립트가 출력한 `gh release create …` 를 다시 실행하거나, 경우 2 의 4번처럼 웹에서 만듭니다 |
| 경우 1 에서 `… was created with its files but not published` | 초안이 있음 | `gh release edit v0.2.0 --draft=false` 또는 GitHub *Releases* 의 초안에서 *Publish release* |

### 웹에서 파일 업로드가 실패할 때

크기 때문은 아닙니다 — GitHub 릴리즈 첨부 파일의 한도는 파일당 2GiB 이고, 이 릴리즈에서 큰 것은 콘솔 jar 와 설치 ZIP(각 40MB 안팎)입니다. 흔한 원인은 다음과 같습니다.

| 원인 | 할 일 |
|---|---|
| 회사 프록시·보안 장비가 jar·zip 업로드를 막음(실행 파일 형식이라 걸리기도 합니다) | 다른 네트워크에서 올리거나, 아래처럼 `gh` 로 올립니다 |
| 앞선 시도의 초안에 실패한 같은 이름의 파일이 남아 있음 | *Releases* 에서 `v0.2.0` 초안을 열어 오류 표시가 있는 파일을 ✕ 로 지우고 다시 올리거나, 초안을 지우고 새로 만듭니다 |
| 업로드가 끝나기 전에 *Publish* 를 누름 · 브라우저 확장 프로그램 | 다른 브라우저나 시크릿 창으로 다시 시도합니다 |

웹 대신 GitHub CLI 로 올리면 실패할 때 서버의 오류 메시지가 그대로 보입니다. 태그는 이미 푸시돼 있어야 합니다:

```bash
# 릴리즈가 아직 없을 때 — 만들고 파일을 올리고 바로 게시
gh release create v0.2.0 target/release/* --title 0.2.0 --generate-notes --verify-tag

# 초안이 이미 있을 때 — 파일만 (덮어써서) 올리고 게시
gh release upload v0.2.0 target/release/* --clobber
gh release edit v0.2.0 --draft=false
```

### 잘못된 릴리즈를 게시했을 때

| 상황 | 할 일 |
|---|---|
| 로컬에서 태그만 붙임, 푸시 전 | `git tag -d v0.2.0` 후 고쳐서 다시 태그 |
| 태그는 푸시했고 릴리즈는 게시 전 | GitHub에서 초안 삭제 → `git push origin :refs/tags/v0.2.0`, `git tag -d v0.2.0` → 다시 릴리즈 |
| 이미 게시함 | **태그를 옮기거나 파일을 바꿔치기하지 마세요** — 운영자가 이미 설치했거나, 앱 저장소가 jar·pom 을 동봉했고 각 PC 의 `~/.m2` 에 사본이 남아 있을 수 있습니다. 같은 이름에 다른 내용이 생기면 어느 빌드가 어느 라이브러리로 만들어졌는지 알 수 없게 됩니다([DESIGN §9.5](DESIGN.md)). 고친 `0.2.1` 을 새로 게시하고, 잘못된 릴리즈는 게시 취소하거나 삭제해 더는 받지 않게 합니다 |

## 수작업 릴리즈

스크립트를 쓸 수 없을 때 같은 일을 손으로 하는 순서입니다. pom 버전이 `0.2.0-SNAPSHOT` 일 때 `0.2.0` 을 릴리즈하며, 저장소 루트에서 실행합니다.

**1. 준비** — 최신 `main` 에서, 작업 트리가 깨끗해야 합니다:

```bash
git switch main && git pull
git status          # "nothing to commit, working tree clean" 이어야 함
```

**2. 릴리즈 버전 설정** — 다섯 pom 의 버전을 `0.2.0-SNAPSHOT` 에서 `0.2.0` 로 바꿉니다. 다른 `<version>`(JUnit, Spring, 플러그인)은 건드리지 않습니다.

| 파일 | 바꿀 줄 |
|---|---|
| `pom.xml` | `<artifactId>app-launcher-parent</artifactId>` 바로 다음 줄 |
| `launcher/pom.xml` | `<parent>` 안의 `<artifactId>app-launcher-parent</artifactId>` 바로 다음 줄 |
| `console/pom.xml` | `<parent>` 안의 `<artifactId>app-launcher-parent</artifactId>` 바로 다음 줄 |
| `dist/pom.xml` | `<parent>` 안의 `<artifactId>app-launcher-parent</artifactId>` 바로 다음 줄 |
| `integration/pom.xml` | `<artifactId>app-launcher-integration</artifactId>` 바로 다음 줄 |

pom 이 이미 릴리즈 버전(`-SNAPSHOT` 없음)이면 이 단계와 5단계의 릴리즈 커밋을 건너뜁니다.

**3. 테스트 포함 빌드**

```bash
./mvnw clean package          # Windows: mvnw.cmd clean package — 모든 모듈, 시나리오 테스트 포함
```

런처 jar 에 올바른 버전과 시작 클래스가, 콘솔 jar 루트에 올바른 build-info 가, 설치 ZIP 에 네 파일이 들어갔는지 확인합니다:

```bash
# Linux / macOS / Git Bash
unzip -p launcher/target/app-launcher-0.2.0.jar META-INF/MANIFEST.MF | grep -E 'Implementation-Version|Main-Class'
#   Implementation-Version: 0.2.0 / Main-Class: com.applauncher.Main
unzip -p console/target/app-launcher-console-0.2.0.jar META-INF/build-info.properties | grep build.version   # build.version=0.2.0
unzip -l dist/target/app-launcher-0.2.0-install.zip
#   launcher.cmd, launcher.sh, app-launcher-0.2.0.jar, console/versions/0.2.0/app-launcher-console-0.2.0.jar
```
```bat
:: Windows 10 이상 cmd
tar -xOf launcher\target\app-launcher-0.2.0.jar META-INF/MANIFEST.MF | findstr "Implementation-Version Main-Class"
tar -xOf console\target\app-launcher-console-0.2.0.jar META-INF/build-info.properties | findstr build.version
tar -tf dist\target\app-launcher-0.2.0-install.zip
```

**4. 릴리즈 파일 모으기와 체크섬** — 파일 이름에 경로가 붙지 않도록 `target/release` 안에서 만듭니다:

```bash
# Linux / Git Bash   (macOS: sha256sum 대신 shasum -a 256)
mkdir -p target/release
cp dist/target/app-launcher-0.2.0-install.zip launcher/target/app-launcher-0.2.0.jar \
   console/target/app-launcher-console-0.2.0.jar integration/target/app-launcher-integration-0.2.0.jar target/release/
cp integration/pom.xml target/release/app-launcher-integration-0.2.0.pom
cd target/release
sha256sum app-launcher-console-0.2.0.jar > app-launcher-console-0.2.0.jar.sha256
sha256sum app-launcher-0.2.0-install.zip app-launcher-0.2.0.jar app-launcher-console-0.2.0.jar \
   app-launcher-console-0.2.0.jar.sha256 app-launcher-integration-0.2.0.jar app-launcher-integration-0.2.0.pom > SHA256SUMS
cd ../..
```
```powershell
# Git Bash 없는 Windows PowerShell — SHA256SUMS 를 LF 줄 끝으로 씁니다(CRLF 면 sha256sum -c 가 파일을 못 찾습니다)
New-Item -ItemType Directory -Force target\release | Out-Null
Copy-Item dist\target\app-launcher-0.2.0-install.zip, launcher\target\app-launcher-0.2.0.jar, console\target\app-launcher-console-0.2.0.jar, integration\target\app-launcher-integration-0.2.0.jar target\release\
Copy-Item integration\pom.xml target\release\app-launcher-integration-0.2.0.pom
$c = 'app-launcher-console-0.2.0.jar'
[IO.File]::WriteAllText("$PWD\target\release\$c.sha256", ('{0}  {1}' -f (Get-FileHash "target\release\$c" -Algorithm SHA256).Hash.ToLower(), $c) + "`n")
$lines = Get-ChildItem target\release -File | Where-Object Name -ne 'SHA256SUMS' | Sort-Object Name |
    ForEach-Object { '{0}  {1}' -f (Get-FileHash $_.FullName -Algorithm SHA256).Hash.ToLower(), $_.Name }
[IO.File]::WriteAllText("$PWD\target\release\SHA256SUMS", ($lines -join "`n") + "`n")
```

**5. 커밋·태그, 그리고 개발 이어가기**

```bash
git commit -am "release: v0.2.0"              # 이 커밋의 다섯 pom 은 0.2.0
git tag -a v0.2.0 -m "Release 0.2.0"

# 이제 다섯 pom 을 0.2.1-SNAPSHOT 으로 바꿉니다 — 안 바꾸면 이후 main 에서 만든 빌드가 계속 0.2.0 이라고 자처합니다
git commit -am "chore: begin 0.2.1-SNAPSHOT"
```

> `main` 이 풀 리퀘스트로만 받는다면, 릴리즈 커밋을 브랜치에 만들어 머지하고, **`0.2.0` 이 들어 있는 머지된 커밋**에 태그를 붙인 뒤, 버전 올리기는 두 번째 풀 리퀘스트로 하세요.

**6. 푸시**

```bash
git push origin main
git push origin v0.2.0
```

**7. GitHub 에서 게시** — *Releases → Draft a new release*: 이미 푸시한 태그 `v0.2.0` 을 고르고, 제목은 `0.2.0`, *Generate release notes* 로 릴리즈 노트를 만든 뒤(필요하면 고칩니다), `target/release/` 의 일곱 파일을 끌어다 놓고, **모든 업로드가 끝날 때까지 기다린** 다음, *pre-release* 는 체크하지 않은 채 *Publish release* 를 누릅니다.

**8. 확인** — [게시 확인](#게시-확인)과 같습니다.

## 릴리즈 전 로컬에서 띄워 보기

`scripts\run_by_jar.cmd`(Linux · macOS 는 `sh scripts/run_by_jar.sh`)는 빌드한 런처를 설치 없이 포그라운드로 띄웁니다. `launcher\target\app-launcher-X.Y.Z.jar` 중 가장 새것을 런처 home 의 `app-launcher.jar` 로 복사해 `--run` 으로 실행합니다. 복사본을 실행하므로 런처가 도는 동안에도 `mvnw clean` 할 수 있습니다.

| 옵션 | 뜻 |
|---|---|
| (없음) | 이미 빌드한 jar 를 실행합니다. 빌드 결과가 없으면 home 에 복사해 둔 jar 로 실행합니다 |
| `-b`, `--build` | `mvnw package -pl launcher` 로 빌드한 뒤 실행합니다 |
| `-cb`, `--clean-build` | `mvnw clean package -pl launcher` 로 빌드한 뒤 실행합니다 |
| `-st`, `--skip-test` | 빌드에 `-DskipTests` 를 더합니다. `-b` 또는 `-cb` 와 함께만 씁니다(`--skip-tests` 도 받습니다) |
| `--home DIR` | 런처 home. 기본은 프로젝트 루트의 `run`(`.gitignore` 대상)입니다 |
| `-h`, `--help` | 사용법 |

```bat
scripts\run_by_jar.cmd -cb -st
```

- 처음 실행하면 home 에 `launcher.properties`, `apps\`, `logs\` 를 만듭니다(`--install`). 띄워 볼 앱의 설정을 `run\apps\<id>.properties` 에 두고 다시 실행합니다.
- 다른 터미널에서 상태를 봅니다: `java -jar run\app-launcher.jar --ctl --home run status`.
- 관리 API 는 기본 `127.0.0.1:7070` 입니다. 같은 PC 에 런처 서비스가 이미 돌고 있으면 `run\launcher.properties` 의 `api.port` 를 바꾸고, 그 서비스가 관리하는 앱 home 은 등록하지 마세요 — 앱 잠금 때문에 `locked-by-other-launcher` 로 보입니다([DESIGN §5.5](DESIGN.md)).
- `Ctrl+C` 로 런처를 멈춥니다. 기본 `on-shutdown=leave-running` 이면 Windows 에서는 띄운 앱이 계속 돌고, 다음 실행이 다시 붙습니다(Linux·macOS 는 터미널이 앱에도 신호를 보내 함께 끝납니다). Windows 에서 앱까지 내리려면 먼저 `--ctl --home run stop --all` 을 실행합니다.
