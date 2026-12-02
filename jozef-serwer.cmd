@echo off
rem Starts the backend of Jozef's phone app and opens it in the browser.
rem Closing this window stops the server (so never use -WindowStyle Hidden here: it hides this very window). Works next to the desktop Jozef.
setlocal
set "HERE=%~dp0"
set "JAR=%HERE%build\libs\jozef-0.0.1.jar"
if not exist "%JAR%" goto :nojar

set "JAVA="
if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" set "JAVA=%JAVA_HOME%\bin\java.exe"
if not defined JAVA if exist "%USERPROFILE%\.jdks\graalvm-jdk-21.0.7\bin\java.exe" set "JAVA=%USERPROFILE%\.jdks\graalvm-jdk-21.0.7\bin\java.exe"
if not defined JAVA for %%J in (java.exe) do set "JAVA=%%~$PATH:J"
if not defined JAVA goto :nojava

set "URL=%JOZEF_SERVER_URL%"
if not defined URL if defined JOZEF_SERVER_PORT set "URL=http://localhost:%JOZEF_SERVER_PORT%"
if not defined URL set "URL=http://localhost:8787"

cd /d "%HERE%"
title Jozef - serwer
echo Aplikacja Jozefa: %URL%
echo Zamknij to okno, zeby zatrzymac serwer.
start "" /b powershell -NoProfile -Command "Start-Sleep 5; Start-Process $env:URL"
"%JAVA%" -Xmx512m -Dfile.encoding=UTF-8 -jar "%JAR%" --server
pause
goto :eof

:nojar
echo Nie znaleziono %JAR%
echo Zbuduj Jozefa: gradlew.bat bootJar
pause
goto :eof

:nojava
echo Nie znaleziono Javy 21. Zainstaluj JDK 21 albo ustaw JAVA_HOME.
pause
goto :eof
