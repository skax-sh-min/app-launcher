@echo off
REM ASCII ONLY - do not add Korean text to this file. cmd.exe tracks a byte
REM offset while decoding it, and DBCS characters make that offset drift so
REM comment fragments get executed as commands. This happens even when the
REM file encoding matches the console code page.
REM
REM Runs the launcher from an already built jar, in the foreground, without
REM installing it: copies the newest launcher\target\app-launcher-X.Y.Z.jar to
REM run\app-launcher.jar and runs "app-launcher.jar --run --home run". Pass -b
REM to build first, or -cb to clean and build first; the build runs the tests
REM unless -st is added (-DskipTests). --home DIR uses another launcher home
REM (relative to the project root, or absolute). Works from any folder,
REM including a double-click in Explorer: it moves to the project root first.
REM
REM The first run creates the home layout with --install (launcher.properties,
REM apps\, logs\). Put the app configurations in <home>\apps\<id>.properties;
REM the management API listens on 127.0.0.1:7070 unless launcher.properties
REM says otherwise. Ctrl+C stops the launcher; with on-shutdown=leave-running
REM (the default) the apps keep running and the next start adopts them.
REM Running a copy keeps launcher\target free, so "mvnw clean" works while the
REM launcher runs.
REM
REM No parenthesized blocks below on purpose: a path such as
REM "C:\Program Files (x86)\..." would end a block at its ")".
chcp 65001 >nul
setlocal EnableExtensions

set "BUILD_MODE="
set "SKIP_TESTS="
set "HOME_DIR="
:parse_args
if "%~1"=="" goto :args_done
if /i "%~1"=="-h" goto :help
if /i "%~1"=="--help" goto :help
if /i "%~1"=="-b" goto :opt_build
if /i "%~1"=="--build" goto :opt_build
if /i "%~1"=="-cb" goto :opt_clean
if /i "%~1"=="--clean-build" goto :opt_clean
if /i "%~1"=="-st" goto :opt_skip
if /i "%~1"=="--skip-test" goto :opt_skip
if /i "%~1"=="--skip-tests" goto :opt_skip
if /i "%~1"=="--home" goto :opt_home
goto :bad_args
:opt_build
if defined BUILD_MODE goto :bad_args
set "BUILD_MODE=build"
goto :next_arg
:opt_clean
if defined BUILD_MODE goto :bad_args
set "BUILD_MODE=clean"
goto :next_arg
:opt_skip
if defined SKIP_TESTS goto :bad_args
set "SKIP_TESTS=1"
goto :next_arg
:opt_home
if defined HOME_DIR goto :bad_args
if "%~2"=="" goto :bad_args
set "HOME_DIR=%~2"
REM the folder name is the second argument: drop the option here, the name below
shift /1
:next_arg
REM shift /1 keeps %0: %~dp0 below must still be this script
shift /1
goto :parse_args

:args_done
REM -st only changes how the jar is built, so it needs -b or -cb.
if defined SKIP_TESTS if not defined BUILD_MODE goto :skip_needs_build
REM project root = the folder above this script
cd /d "%~dp0.."
if not defined HOME_DIR set "HOME_DIR=run"
for %%H in ("%HOME_DIR%") do set "HOME_DIR=%%~fH"
set "RUN_JAR=%HOME_DIR%\app-launcher.jar"
REM the same Java as launcher.cmd: JAVA_HOME if set, else java on PATH (Java 21+)
set "JAVA=java"
if defined JAVA_HOME set "JAVA=%JAVA_HOME%\bin\java"

echo =======================================================
echo working directory: %CD%
echo launcher home:     %HOME_DIR%

if not defined BUILD_MODE goto :find_jar
REM The project's Maven wrapper builds: it pins the Maven version
REM (.mvn\wrapper\maven-wrapper.properties). Java 21 is still needed.
REM -pl launcher: only the launcher module - the integration library is for apps.
if exist "mvnw.cmd" goto :build
echo ERROR: mvnw.cmd not found at %CD% - the Maven wrapper is missing.
set "EXIT_CODE=1"
goto :end
:build
set "MVN_GOALS=package"
if "%BUILD_MODE%"=="clean" set "MVN_GOALS=clean package"
set "MVN_ARGS=-pl launcher"
if defined SKIP_TESTS set "MVN_ARGS=-pl launcher -DskipTests"
REM a full path: with NoDefaultCurrentDirectoryInExePath set, cmd.exe does not
REM look in the current folder for a bare "mvnw.cmd"
call "%CD%\mvnw.cmd" %MVN_GOALS% %MVN_ARGS%
if errorlevel 1 goto :build_failed

:find_jar
set "JAR_NAME="
if not defined BUILD_MODE goto :newest_jar
REM Maven records the version of the jar just built, even if an older
REM version in launcher\target has a newer timestamp.
if exist "launcher\target\maven-archiver\pom.properties" for /f "tokens=1,* delims==" %%A in ('findstr /b /c:"version=" "launcher\target\maven-archiver\pom.properties"') do set "JAR_NAME=app-launcher-%%B.jar"
if not defined JAR_NAME goto :no_version
if not exist "launcher\target\%JAR_NAME%" goto :built_missing
goto :jar_found
:newest_jar
REM /o:d lists oldest first, so the last match is the newest build.
for /f "delims=" %%f in ('dir /b /o:d "launcher\target\app-launcher-*.jar" 2^>nul') do set "JAR_NAME=%%f"

:jar_found
REM No build output, but a previously copied <home>\app-launcher.jar exists: run
REM that one instead of failing. This is the "mvnw clean, then start again
REM without rebuilding" case - the copy would have nothing to copy from.
set "SKIP_COPY="
if defined JAR_NAME goto :copy
if not exist "%RUN_JAR%" goto :no_jar
echo.
echo NOTICE: no app-launcher-*.jar under %CD%\launcher\target
echo         running the existing %RUN_JAR% instead (no copy).
echo         To run the latest build, stop and run: %~nx0 -b
echo.
REM timeout fails when stdin is redirected; fall back to ping.
timeout /t 3 /nobreak >nul 2>&1 || ping -n 4 127.0.0.1 >nul 2>&1
set "SKIP_COPY=1"
set "JAR_NAME=app-launcher.jar (existing)"

:copy
echo JAR_NAME=%JAR_NAME%
if defined SKIP_COPY goto :prepare_home
REM "cp" is not a Windows command; "copy" does not create the target folder.
if not exist "%HOME_DIR%" mkdir "%HOME_DIR%"
copy /Y "launcher\target\%JAR_NAME%" "%RUN_JAR%" >nul
if errorlevel 1 goto :copy_failed

:prepare_home
REM First run: create launcher.properties, apps\ and logs\ (--install never
REM replaces existing files).
if exist "%HOME_DIR%\launcher.properties" goto :start
"%JAVA%" -jar "%RUN_JAR%" --install --home "%HOME_DIR%"
if errorlevel 1 goto :install_failed

:start
echo =======================================================
echo Starting... %JAR_NAME%
echo   apps:  %HOME_DIR%\apps\^<id^>.properties
echo   stop:  Ctrl+C - the apps keep running unless on-shutdown=stop-apps
echo =======================================================

REM -D must precede -jar, otherwise it is passed to the launcher and ignored.
REM stdout/stderr.encoding are what actually control console+redirect output
REM on JDK 19+; file.encoding alone does not.
set "JAVA_ENC=-Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8"

"%JAVA%" %JAVA_ENC% -jar "%RUN_JAR%" --run --home "%HOME_DIR%"
set "EXIT_CODE=%ERRORLEVEL%"

echo =======================================================
echo Done.
echo =======================================================
goto :end

:build_failed
echo ERROR: build failed; the launcher will not start.
set "EXIT_CODE=1"
goto :end

:no_version
echo ERROR: cannot determine the built jar version (launcher\target\maven-archiver\pom.properties).
set "EXIT_CODE=1"
goto :end

:built_missing
echo ERROR: built jar not found: launcher\target\%JAR_NAME%
set "EXIT_CODE=1"
goto :end

:no_jar
echo ERROR: no app-launcher-*.jar under %CD%\launcher\target and no %RUN_JAR% - build it first: %~nx0 -b
set "EXIT_CODE=1"
goto :end

:copy_failed
echo ERROR: failed to copy the jar. A running launcher may be locking %RUN_JAR%.
set "EXIT_CODE=1"
goto :end

:install_failed
echo ERROR: could not create the launcher home %HOME_DIR%.
set "EXIT_CODE=1"
goto :end

:end
pause
if not defined EXIT_CODE set "EXIT_CODE=0"
endlocal & exit /b %EXIT_CODE%

:help
echo Usage: %~nx0 [OPTIONS]
echo   -b,  --build        Build the launcher with mvnw package, then run it.
echo   -cb, --clean-build  Build with mvnw clean package, then run it.
echo   -st, --skip-test    Add -DskipTests to the build (skip the tests). Needs -b or -cb.
echo                       --skip-tests is accepted too.
echo                       Without it the build runs the tests.
echo   --home DIR          Launcher home to run in. Default: run, under the project root.
echo   -h,  --help         Show this help.
echo   No option: run the newest built jar (or the copy in the home).
echo   Example: %~nx0 -cb -st
endlocal & exit /b 0

:skip_needs_build
echo ERROR: -st/--skip-test only applies to a build - add -b or -cb. 1>&2
endlocal & exit /b 1

:bad_args
echo ERROR: unknown or conflicting options. Use --help for usage. 1>&2
endlocal & exit /b 1
