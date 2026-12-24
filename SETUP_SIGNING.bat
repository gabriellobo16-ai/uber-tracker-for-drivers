@echo off
setlocal
cd /d "%~dp0"
set "KEY=signing\update-key.p12"

if exist "%KEY%" (
  echo Using the update key you already have.
  goto copy
)

set "KEYTOOL="
if exist "%ProgramFiles%\Android\Android Studio\jbr\bin\keytool.exe" set "KEYTOOL=%ProgramFiles%\Android\Android Studio\jbr\bin\keytool.exe"
if not defined KEYTOOL if defined JAVA_HOME if exist "%JAVA_HOME%\bin\keytool.exe" set "KEYTOOL=%JAVA_HOME%\bin\keytool.exe"
if not defined KEYTOOL for /f "delims=" %%K in ('where keytool 2^>nul') do if not defined KEYTOOL set "KEYTOOL=%%K"
if not defined KEYTOOL (
  echo Java was not found. Install Android Studio, then run this again.
  pause
  exit /b 1
)

if not exist signing mkdir signing
"%KEYTOOL%" -genkeypair -keystore "%KEY%" -storetype PKCS12 -storepass ubertracker -alias update -keyalg RSA -keysize 2048 -validity 10950 -dname "CN=Uber Tracker for Drivers"
if errorlevel 1 (
  echo The key could not be created.
  pause
  exit /b 1
)

:copy
powershell -NoProfile -Command "[Convert]::ToBase64String([IO.File]::ReadAllBytes((Resolve-Path 'signing\update-key.p12'))) | Set-Clipboard"
if errorlevel 1 (
  echo The key could not be copied to the clipboard.
  pause
  exit /b 1
)
echo.
echo Done. The secret is on your clipboard.
echo In your GitHub repo open Settings, Secrets and variables, Actions, New repository secret.
echo   Name:   UPDATE_KEY_BASE64
echo   Secret: paste
echo.
echo Back up signing\update-key.p12 somewhere safe and never share it.
echo Without it, future updates cannot install over the app.
pause
