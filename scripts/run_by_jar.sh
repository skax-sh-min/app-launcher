#!/bin/sh
set -e

# run_by_jar.cmd 의 Linux·macOS 판.
# 설치 없이, 빌드한 런처 jar 를 포그라운드로 실행한다: launcher/target/app-launcher-X.Y.Z.jar 중 가장 새것을
# run/app-launcher.jar 로 복사하고 "app-launcher.jar --run --home run" 으로 띄운다.
# -b 는 빌드 후 실행, -cb 는 클린 빌드 후 실행한다. 빌드는 테스트를 수행하고, -st 를 더하면 -DskipTests 로 건너뛴다.
# --home DIR 은 다른 런처 home 을 쓴다(프로젝트 루트 기준 상대 경로 또는 절대 경로).
#
# 처음 실행하면 --install 로 home 의 기본 구조(launcher.properties, apps/, logs/)를 만든다. 앱 설정은
# <home>/apps/<id>.properties 에 둔다. 관리 API 는 launcher.properties 가 바꾸지 않는 한 127.0.0.1:7070 이다.
# Ctrl+C 로 런처를 멈춘다 — on-shutdown=leave-running(기본)이면 앱은 계속 돌고 다음 기동 때 다시 붙는다.

# 도움말은 Maven 이나 빌드 결과 없이도 볼 수 있다.
usage() {
  echo "사용법: $(basename "$0") [옵션]"
  echo "  -b,  --build        mvnw package 로 런처를 빌드한 뒤 실행"
  echo "  -cb, --clean-build  mvnw clean package 로 빌드한 뒤 실행"
  echo "  -st, --skip-test    빌드에 -DskipTests 를 더한다(테스트를 건너뜀). -b 또는 -cb 와 함께 쓴다"
  echo "                      (--skip-tests 도 받는다) 없으면 빌드가 테스트를 수행한다"
  echo "  --home DIR          런처 home 폴더. 기본: 프로젝트 루트의 run"
  echo "  -h,  --help         도움말 표시"
  echo "  옵션 없음: 가장 최근에 빌드한 jar(없으면 home 에 복사해 둔 jar) 실행"
  echo "  예: $(basename "$0") -cb -st"
}
BUILD_MODE=""
SKIP_TESTS=""
HOME_DIR=""
while [ "$#" -gt 0 ]; do
  case "$1" in
    -b|--build|-cb|--clean-build)
      if [ -n "$BUILD_MODE" ]; then
        echo "오류: -b 와 -cb 는 하나만 지정하세요. --help 로 사용법을 확인하세요." >&2
        exit 1
      fi
      case "$1" in -b|--build) BUILD_MODE=build ;; *) BUILD_MODE=clean ;; esac
      ;;
    -st|--skip-test|--skip-tests)
      if [ -n "$SKIP_TESTS" ]; then
        echo "오류: -st 를 두 번 지정했습니다. --help 로 사용법을 확인하세요." >&2
        exit 1
      fi
      SKIP_TESTS=1
      ;;
    --home)
      if [ -n "$HOME_DIR" ] || [ "$#" -lt 2 ] || [ -z "$2" ]; then
        echo "오류: --home 에는 폴더를 하나 지정하세요. --help 로 사용법을 확인하세요." >&2
        exit 1
      fi
      HOME_DIR="$2"
      shift
      ;;
    -h|--help) usage; exit 0 ;;
    *)
      echo "오류: 알 수 없는 옵션입니다: $1. --help 로 사용법을 확인하세요." >&2
      exit 1
      ;;
  esac
  shift
done
# -st 는 빌드 방법만 바꾸므로 빌드 옵션 없이 쓰면 아무 뜻이 없다 — 조용히 무시하지 않고 알린다.
if [ -n "$SKIP_TESTS" ] && [ -z "$BUILD_MODE" ]; then
  echo "오류: -st/--skip-test 는 빌드할 때만 쓸 수 있습니다. -b 또는 -cb 를 함께 지정하세요." >&2
  exit 1
fi

SCRIPT_DIR=$(CDPATH= cd "$(dirname "$0")" && pwd)
cd "$SCRIPT_DIR/.."

[ -n "$HOME_DIR" ] || HOME_DIR="run"
case "$HOME_DIR" in /*) ;; *) HOME_DIR="$(pwd)/$HOME_DIR" ;; esac
RUN_JAR="$HOME_DIR/app-launcher.jar"
# launcher.sh 와 같은 Java: JAVA_HOME 이 있으면 그것, 없으면 PATH 의 java (Java 21 이상)
JAVA=java
[ -z "$JAVA_HOME" ] || JAVA="$JAVA_HOME/bin/java"

echo "======================================================="
echo "현재 경로: $(pwd)"
echo "런처 home: $HOME_DIR"

# .cmd 의 `chcp 65001` 대응. Java 18+ 는 file.encoding 이 UTF-8 이지만 콘솔 출력 인코딩은
# 로케일을 따르므로, 로케일이 비어 있으면(cron/CI 등 비대화형 셸) 한글이 깨진다.
if [ -z "$LANG" ] && [ -z "$LC_ALL" ]; then
  LANG=ko_KR.UTF-8
  export LANG
fi

if [ -n "$BUILD_MODE" ]; then
  # 빌드는 프로젝트의 Maven Wrapper 로 한다 — Maven 버전이 .mvn/wrapper/maven-wrapper.properties 에 고정돼 PC 마다 같다.
  # git 이 mvnw 를 실행 권한 없이 들고 있을 수 있어 ./mvnw 대신 sh 로 부른다. Java 21 은 여전히 필요하다(JAVA_HOME 또는 PATH).
  # -pl launcher: 런처 모듈만 빌드한다 — 연동 라이브러리(integration)는 앱이 쓰는 것이다.
  if [ ! -f ./mvnw ]; then
    echo "오류: Maven Wrapper(./mvnw)를 찾을 수 없습니다. 프로젝트 루트에서 실행하고 있는지 확인하세요." >&2
    exit 1
  fi
  MVN_ARGS="-pl launcher"
  [ -z "$SKIP_TESTS" ] || MVN_ARGS="-pl launcher -DskipTests"
  # MVN_ARGS 는 공백으로 나뉜 단어들이라 일부러 따옴표 없이 펼친다.
  if [ "$BUILD_MODE" = clean ]; then
    sh ./mvnw clean package $MVN_ARGS
  else
    sh ./mvnw package $MVN_ARGS
  fi
fi

# launcher/target 에서 실행할 jar 를 찾는다. 빌드했으면 Maven 이 기록한 그 버전, 아니면 가장 최근 것.
if [ -n "$BUILD_MODE" ]; then
  if [ ! -f launcher/target/maven-archiver/pom.properties ]; then
    echo "오류: 빌드한 jar 의 버전 정보를 찾을 수 없습니다(launcher/target/maven-archiver/pom.properties)." >&2
    exit 1
  fi
  VERSION=$(sed -n 's/^version=//p' launcher/target/maven-archiver/pom.properties | tr -d '\r')
  JAR_PATH="launcher/target/app-launcher-$VERSION.jar"
  if [ -z "$VERSION" ] || [ ! -f "$JAR_PATH" ]; then
    echo "오류: 빌드한 jar 를 찾을 수 없습니다: $JAR_PATH" >&2
    exit 1
  fi
else
  JAR_PATH=$(ls -t launcher/target/app-launcher-*.jar 2>/dev/null | head -1 || true)
fi

SKIP_COPY=""
if [ -z "$JAR_PATH" ]; then
  if [ -f "$RUN_JAR" ]; then
    # 빌드 산출물은 없지만 예전에 복사해 둔 것이 있다 — mvnw clean 후 재빌드 없이 다시 띄우는 경우다.
    # 없는 파일을 복사하려다 죽는 것보다 있는 것으로 도는 편이 낫고, 대신 최신이 아님을 알린다.
    echo ""
    echo "알림: launcher/target/app-launcher-*.jar 파일이 없습니다."
    echo "      이미 있는 $RUN_JAR 로 진행합니다 (복사하지 않음)."
    echo "      최신 빌드로 실행하려면 중단 후 $(basename "$0") -b 로 실행하세요."
    echo ""
    sleep 3
    SKIP_COPY=1
  else
    echo "오류: launcher/target/app-launcher-*.jar 도 $RUN_JAR 도 없습니다. 먼저 빌드하세요: $(basename "$0") -b" >&2
    exit 1
  fi
fi

if [ -n "$JAR_PATH" ]; then
  echo "JAR_NAME=$(basename "$JAR_PATH")"
else
  echo "JAR_NAME=$(basename "$RUN_JAR") (기존)"
fi

# 버전 없는 고정 경로(<home>/app-launcher.jar)로 복사한 뒤 그것을 실행한다. 실행 중에도 launcher/target 을 지우고
# 다시 빌드할 수 있다 — 실행 파일과 빌드 산출물이 분리되므로 mvnw clean 이 돌아가는 런처를 건드리지 않는다.
# 버전은 파일 이름이 아니라 jar 의 매니페스트에서 읽으므로(--version, GET /launcher) 이름을 바꿔도 그대로 보인다.
if [ -z "$SKIP_COPY" ]; then
  mkdir -p "$HOME_DIR"
  cp "$JAR_PATH" "$RUN_JAR"
fi

# 처음 실행: launcher.properties, apps/, logs/ 를 만든다(--install 은 있는 파일을 덮어쓰지 않는다).
if [ ! -f "$HOME_DIR/launcher.properties" ]; then
  "$JAVA" -jar "$RUN_JAR" --install --home "$HOME_DIR"
fi

echo "======================================================="
echo "Starting... $(basename "$RUN_JAR")"
echo "  앱 설정: $HOME_DIR/apps/<id>.properties"
echo "  멈추기:  Ctrl+C — on-shutdown=stop-apps 가 아니면 앱은 계속 돈다"
echo "======================================================="

"$JAVA" -jar "$RUN_JAR" --run --home "$HOME_DIR"
# target/ 의 jar 를 복사 없이 그대로 실행하려면 위 줄 대신 아래를 사용하세요.
# "$JAVA" -jar "$JAR_PATH" --run --home "$HOME_DIR"
# run.log 파일에 로그를 남기고 싶다면 아래를 사용하세요(런처 자신의 로그는 <home>/logs/ 에도 남는다).
# "$JAVA" -jar "$RUN_JAR" --run --home "$HOME_DIR" >> run.log 2>&1

echo "======================================================="
echo "Done."
echo "======================================================="
