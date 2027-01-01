@echo off
setlocal
set "JAVA_HOME=C:\Android\jdk\jdk-17.0.21.1+2"
set "ANDROID_HOME=C:\Android\sdk"
set "ANDROID_SDK_ROOT=C:\Android\sdk"
set "GRADLE_USER_HOME=C:\Android\.gradle"
set "PATH=%JAVA_HOME%\bin;C:\Android\gradle\gradle-8.9\bin;%PATH%"

cd /d "%~dp0"
call gradle assembleDebug --console=plain
if %errorlevel% neq 0 (
    echo.
    echo [HATA] APK derleme basarisiz oldu.
    pause
    exit /b %errorlevel%
)
echo.
echo [BASARILI] APK olusturuldu:
echo %~dp0app\build\outputs\apk\debug\app-debug.apk
pause
