@echo off
setlocal
cd /d "%~dp0"
echo Building Uber Tracker for Drivers. The first build downloads libraries and can take several minutes.

if not defined ANDROID_HOME if exist "%LOCALAPPDATA%\Android\Sdk" set "ANDROID_HOME=%LOCALAPPDATA%\Android\Sdk"
if not defined ANDROID_HOME if not exist local.properties (
  echo.
  echo Android SDK not found. Install Android Studio, open it once, then run this again.
  pause
  exit /b 1
)

rem Android Studio's own Java is new enough for Gradle 9, so prefer it.
if exist "%ProgramFiles%\Android\Android Studio\jbr\bin\java.exe" set "JAVA_HOME=%ProgramFiles%\Android\Android Studio\jbr"

call gradlew.bat testDebugUnitTest assembleDebug --console=plain > build-log.txt 2>&1
if errorlevel 1 (
  echo.
  echo The build failed. The details are in build-log.txt in this folder.
  pause
  exit /b 1
)
echo.
echo Done. Your app is at app\build\outputs\apk\debug\app-debug.apk
explorer "app\build\outputs\apk\debug"
pause
