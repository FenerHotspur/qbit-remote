@echo off
chcp 65001 >nul
cd /d "%~dp0"
rem Same toolchain as the other Projelerim apps: Unity's bundled Android SDK + OpenJDK
set "UA=C:\Program Files\Unity\Hub\Editor\6000.6.9f1\Editor\Data\PlaybackEngines\AndroidPlayer"
set "SDK=%UA%\SDK"
set "ADB=%SDK%\platform-tools\adb.exe"
if not defined JAVA_HOME if exist "%UA%\OpenJDK\bin\java.exe" set "JAVA_HOME=%UA%\OpenJDK"
if not defined JAVA_HOME if exist "C:\Program Files\Android\Android Studio\jbr\bin\java.exe" set "JAVA_HOME=C:\Program Files\Android\Android Studio\jbr"
if not exist "%SDK%" set "SDK=%LOCALAPPDATA%\Android\Sdk"
if not exist test mkdir test
set "LOG=%cd%\test\build_log.txt"
echo === %DATE% %TIME% === > "%LOG%"
set CSDK=34
if not exist "%SDK%\platforms\android-34" for /f "delims=" %%d in ('dir /b /ad "%SDK%\platforms" 2^>nul') do set "CSDK=%%d"
set CSDK=%CSDK:android-=%
set BT=
for /f "delims=" %%d in ('dir /b /ad "%SDK%\build-tools" 2^>nul') do set "BT=%%d"
echo JAVA_HOME=%JAVA_HOME% SDK=%SDK% compileSdk=%CSDK% buildTools=%BT% >> "%LOG%"
set "SDKP=%SDK:\=/%"
echo sdk.dir=%SDKP%> local.properties
echo Building qBit Remote... (log: test\build_log.txt)
call gradlew.bat --no-daemon assembleRelease -Pcsdk=%CSDK% -Pbtools=%BT% >> "%LOG%" 2>&1
if errorlevel 1 (echo BUILD FAILED >> "%LOG%" & echo === BITTI === >> "%LOG%" & echo BUILD FAILED - see test\build_log.txt & timeout /t 8 >nul & exit /b 1)
if not exist release mkdir release
copy /y app\build\outputs\apk\release\app-release.apk release\qBitRemote.apk >nul
echo BUILD OK >> "%LOG%"
if exist "%ADB%" (
  "%ADB%" devices | findstr /r /c:"	device$" >nul && "%ADB%" install -r release\qBitRemote.apk >> "%LOG%" 2>&1
)
echo === BITTI === >> "%LOG%"
echo Done: release\qBitRemote.apk
timeout /t 8 >nul
