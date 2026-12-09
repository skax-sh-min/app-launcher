@echo off
rem app-launcher wrapper: launcher.cmd run ^| ctl status ^| validate ...
rem Runs the newest app-launcher-<version>.jar next to this file, with this folder as --home unless one is given.
rem (app-launcher-client-*.jar and app-launcher-spring-boot-starter-*.jar are libraries for apps, not the launcher.)
setlocal
set "HERE=%~dp0"
set "JAR="
for /f "delims=" %%f in ('dir /b /o:n "%HERE%app-launcher-*.jar" 2^>nul ^| findstr /r /i "^app-launcher-[0-9]"') do set "JAR=%HERE%%%f"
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
