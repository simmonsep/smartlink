@echo off
setlocal enabledelayedexpansion
title SmartLink capacity test - load generator

echo ==========================================================
echo   SmartLink capacity test  (this machine = load generator)
echo ==========================================================
echo.

rem ---------------------------------------------------------------------------
rem 1) Locate a JDK 21. The runner uses virtual threads, so 21 is mandatory.
rem    Order: a "jdk" folder next to this file, then JAVA_HOME, then the usual
rem    install locations, then PATH.
rem ---------------------------------------------------------------------------
set "JAVA_EXE="

if exist "%~dp0jdk\bin\java.exe" set "JAVA_EXE=%~dp0jdk\bin\java.exe"

if not defined JAVA_EXE if defined JAVA_HOME (
  if "%JAVA_HOME:~-1%"=="\" set "JAVA_HOME=%JAVA_HOME:~0,-1%"
  if exist "%JAVA_HOME%\bin\java.exe" set "JAVA_EXE=%JAVA_HOME%\bin\java.exe"
)

if not defined JAVA_EXE (
  for /d %%d in ("C:\Program Files\Eclipse Adoptium\jdk-21*") do if exist "%%d\bin\java.exe" set "JAVA_EXE=%%d\bin\java.exe"
)
if not defined JAVA_EXE (
  for /d %%d in ("C:\Program Files\Java\jdk-21*") do if exist "%%d\bin\java.exe" set "JAVA_EXE=%%d\bin\java.exe"
)
if not defined JAVA_EXE (
  for /d %%d in ("C:\Program Files\Microsoft\jdk-21*") do if exist "%%d\bin\java.exe" set "JAVA_EXE=%%d\bin\java.exe"
)
if not defined JAVA_EXE (
  where java >nul 2>&1 && set "JAVA_EXE=java"
)
if not defined JAVA_EXE goto :no_java
if /i not "%JAVA_EXE%"=="java" if not exist "%JAVA_EXE%" goto :no_java

rem Version check without nested quoting: write the banner to a file, then look for a 21+ banner.
"%JAVA_EXE%" -version 2>"%TEMP%\smartlink_java_version.txt"
set "JAVA_VER="
for /f "usebackq delims=" %%l in ("%TEMP%\smartlink_java_version.txt") do if not defined JAVA_VER set "JAVA_VER=%%l"
rem A 21+ banner looks like: openjdk version "21.0.13.1" 2026-11-17 LTS
rem A Java 8 banner looks like: java version "1.8.0_341" and must not match.
findstr /c:" 21." /c:" 22." /c:" 23." /c:" 24." /c:" 25." "%TEMP%\smartlink_java_version.txt" >nul 2>&1
if errorlevel 1 goto :old_java

echo [1/4] %JAVA_VER%
echo       using %JAVA_EXE%
goto :ask

:no_java
echo [1/4] ERROR: no Java found.
echo.
echo   Install JDK 21 from:
echo     https://adoptium.net/temurin/releases/?version=21
echo   Windows / x64 / .msi, then CLOSE this window and double-click again.
echo.
pause
exit /b 1

:old_java
echo [1/4] ERROR: Java %JAVA_VER% is too old, JDK 21 is required.
echo.
echo   Found: %JAVA_EXE%
echo   Reported: %JAVA_VER%
echo   Install JDK 21 from https://adoptium.net/temurin/releases/?version=21
echo   If another Java is already installed, point JAVA_HOME at the JDK 21 folder
echo   and run this again.
echo.
pause
exit /b 1

rem ---------------------------------------------------------------------------
rem 2) Ask for the target
rem ---------------------------------------------------------------------------
:ask
if "%~1"=="" (
  set /p "SERVER_IP=Server IP of machine A, e.g. 172.20.10.3: "
) else (
  set SERVER_IP=%~1
)
if "%~2"=="" (
  set /p "SHORT_CODE=Short code to hammer, e.g. cap1796197883: "
) else (
  set SHORT_CODE=%~2
)
set "PORT=18083"
set "DURATION=45"
set "WARMUP=10"

echo.
echo [2/4] Target: http://!SERVER_IP!:!PORT!/!SHORT_CODE!
echo       %DURATION%s per step, %WARMUP%s warmup, steps 20/50/100/200 threads
echo.

rem ---------------------------------------------------------------------------
rem 3) Connectivity: ask the application, not just the network
rem ---------------------------------------------------------------------------
echo [3/4] Checking connectivity...
powershell -NoProfile -Command "try { $r = Invoke-WebRequest -Uri 'http://!SERVER_IP!:!PORT!/actuator/health' -TimeoutSec 8 -UseBasicParsing; Write-Host ('      OK, health HTTP ' + $r.StatusCode) } catch { Write-Host ('      FAILED: ' + $_.Exception.Message); exit 1 }"
if errorlevel 1 goto :unreachable

rem ---------------------------------------------------------------------------
rem 4) Run
rem ---------------------------------------------------------------------------
set "STAMP=%DATE:~0,4%%DATE:~5,2%%DATE:~8,2%-%TIME:~0,2%%TIME:~3,2%"
set "STAMP=%STAMP: =0%"
set "OUTDIR=%~dp0results-%STAMP%"
mkdir "%OUTDIR%" 2>nul
echo [4/4] Results: %OUTDIR%
echo.

echo ---- step A: generator ceiling (nearly free endpoint) ----
"%JAVA_EXE%" "%~dp0LoadRunner.java" "http://!SERVER_IP!:!PORT!/actuator/health" 32 %DURATION% %WARMUP% "%OUTDIR%\generator-ceiling.jtl" generator-ceiling 200
echo.

echo ---- step B: capacity curve (20 / 50 / 100 / 200 threads) ----
for %%T in (20 50 100 200) do (
  echo ---- threads %%T ----
  "%JAVA_EXE%" "%~dp0LoadRunner.java" "http://!SERVER_IP!:!PORT!/!SHORT_CODE!" %%T %DURATION% %WARMUP% "%OUTDIR%\redirect-%%Tt.jtl" redirect-%%Tt 302
  echo.
)

echo ==========================================================
echo   Done. Results in:
echo   %OUTDIR%
echo.
echo   Copy that whole folder back to machine A
echo   (WeChat / QQ file transfer or a USB stick).
echo ==========================================================
echo.
pause
exit /b 0

:unreachable
echo.
echo [diagnose] Connectivity failed. Pinging the server first:
echo.
ping -n 4 !SERVER_IP!
echo.
echo   If the ping timed out:
echo     - Are both machines on the SAME network (same Wi-Fi / hotspot)?
echo     - Same hotspot but still no ping? The hotspot may isolate clients.
echo       Try another hotspot, or share the phone over USB to one machine.
echo   If the ping replied but the HTTP check failed:
echo     - Is the instance still running on machine A? (docker ps, smartlink-cap)
echo     - Is port 18083 allowed through machine A's firewall?
echo   If the IP changed:
echo     - Re-run scripts/capacity-prepare.sh on machine A, use the new address.
echo.
pause
exit /b 1
