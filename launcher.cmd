@echo off
rem app-launcher wrapper: launcher.cmd --run ^| --ctl status ^| --validate ...
rem Runs the newest app-launcher-<version>.jar next to this file, with this folder as --home unless one is given.
rem "Newest" goes by version, not by name: 0.10.0 is newer than 0.9.0, and 1.2.0 is newer than 1.2.0-SNAPSHOT.
rem (app-launcher-integration-*.jar is the library for apps, not the launcher; -sources/-javadoc jars are skipped.)
setlocal
set "HERE=%~dp0"
set "JAR="
set "BEST="
for /f "delims=" %%f in ('dir /b "%HERE%app-launcher-*.jar" 2^>nul ^| findstr /r /i "^app-launcher-[0-9]" ^| findstr /v /i /e /c:"-sources.jar" /c:"-javadoc.jar"') do call :consider "%%f"
if not defined JAR (
  echo app-launcher-^<version^>.jar not found in %HERE%
  exit /b 1
)
set "JAVA=java"
if defined JAVA_HOME set "JAVA=%JAVA_HOME%\bin\java"
echo %* | findstr /c:"--home" >nul
if errorlevel 1 (
  "%JAVA%" -jar "%JAR%" %* --home "%HERE:~0,-1%"
) else (
  "%JAVA%" -jar "%JAR%" %*
)
exit /b %ERRORLEVEL%

:consider
rem app-launcher-X.Y.Z[.W][-QUALIFIER].jar -> a sort key: every number padded to 9 digits, then 1 for a release
rem and 0 for a qualified version. Keys of equal length compare like the versions they stand for.
set "NAME=%~1"
set "V=%NAME:~13,-4%"
set "NUM=" & set "Q="
for /f "tokens=1* delims=-" %%a in ("%V%") do set "NUM=%%a" & set "Q=%%b"
set "P1=" & set "P2=" & set "P3=" & set "P4="
for /f "tokens=1-4 delims=." %%a in ("%NUM%") do set "P1=%%a" & set "P2=%%b" & set "P3=%%c" & set "P4=%%d"
set "P1=000000000%P1%" & set "P2=000000000%P2%" & set "P3=000000000%P3%" & set "P4=000000000%P4%"
set "R=1"
if defined Q set "R=0"
set "KEY=%P1:~-9%.%P2:~-9%.%P3:~-9%.%P4:~-9%.%R%"
if defined BEST if not "%KEY%" GTR "%BEST%" exit /b 0
set "BEST=%KEY%"
set "JAR=%HERE%%NAME%"
exit /b 0
