@echo off
chcp 65001 >nul
setlocal EnableExtensions
pushd "%~dp0" || exit /b 1

rem --- Target selection: build.cmd [lite|debug|full|test] ---
set "TARGET=%~1"
if "%TARGET%"=="" set "TARGET=lite"
set "TASK="
set "APK_REL="

if /i "%TARGET%"=="lite" (
    set "TASK=assembleLiteRelease"
    set "APK_REL=app\build\outputs\apk\lite\release\app-lite-release.apk"
) else if /i "%TARGET%"=="debug" (
    set "TASK=assembleLiteDebug"
    set "APK_REL=app\build\outputs\apk\lite\debug\app-lite-debug.apk"
) else if /i "%TARGET%"=="full" (
    set "TASK=assembleFullRelease"
    set "APK_REL=app\build\outputs\apk\full\release\app-full-release.apk"
    if not exist "app\src\full\assets\models\Kim_Vocal_2.onnx" (
        echo [WARN] Missing Full models under app\src\full\assets\models\. See app\src\full\assets\models\README.md.
    )
) else if /i "%TARGET%"=="test" (
    set "TASK=testLiteDebugUnitTest"
) else (
    echo Usage: build.cmd [lite^|debug^|full^|test] [extra gradle args...]
    popd
    exit /b 1
)

rem --- Auto-detect JAVA_HOME (prefer JDK 17) ---
if not defined JAVA_HOME goto find_java
if not exist "%JAVA_HOME%\bin\java.exe" goto find_java
goto java_ok

:find_java
set "JAVA_CAND="
for /d %%D in ("%USERPROFILE%\.gradle\jdks\eclipse_adoptium-17*") do (
    if not defined JAVA_CAND if exist "%%~D\bin\java.exe" set "JAVA_CAND=%%~D"
)
if not defined JAVA_CAND (
    for /d %%D in ("%USERPROFILE%\.gradle\jdks\*") do (
        if not defined JAVA_CAND if exist "%%~D\bin\java.exe" set "JAVA_CAND=%%~D"
    )
)
if not defined JAVA_CAND if exist "%ProgramFiles%\Android\Android Studio\jbr\bin\java.exe" (
    set "JAVA_CAND=%ProgramFiles%\Android\Android Studio\jbr"
)
if not defined JAVA_CAND (
    for /d %%D in ("%ProgramFiles%\Eclipse Adoptium\jdk-17*" "%ProgramFiles%\Java\jdk-17*" "%USERPROFILE%\.jdks\*") do (
        if not defined JAVA_CAND if exist "%%~D\bin\java.exe" set "JAVA_CAND=%%~D"
    )
)
if defined JAVA_CAND (
    set "JAVA_HOME=%JAVA_CAND%"
    set "PATH=%JAVA_CAND%\bin;%PATH%"
) else (
    where java.exe >nul 2>&1
    if errorlevel 1 (
        echo [ERROR] JDK 17 not found. Install JDK 17 or set JAVA_HOME.
        popd
        exit /b 1
    )
)

:java_ok
if defined JAVA_HOME set "PATH=%JAVA_HOME%\bin;%PATH%"

rem --- Auto-detect ANDROID_HOME ---
if not defined ANDROID_HOME (
    if defined ANDROID_SDK_ROOT (
        set "ANDROID_HOME=%ANDROID_SDK_ROOT%"
    ) else if exist "%LOCALAPPDATA%\Android\Sdk" (
        set "ANDROID_HOME=%LOCALAPPDATA%\Android\Sdk"
    ) else if exist "C:\Android\Sdk" (
        set "ANDROID_HOME=C:\Android\Sdk"
    )
)
if defined ANDROID_HOME (
    if not defined ANDROID_SDK_ROOT set "ANDROID_SDK_ROOT=%ANDROID_HOME%"
) else (
    echo [WARN] ANDROID_HOME not found; Gradle will rely on local.properties if present.
)

echo === VocalTrace-Android Build: %TARGET% (%TASK%) ===
if defined JAVA_HOME echo JAVA_HOME=%JAVA_HOME%
if defined ANDROID_HOME echo ANDROID_HOME=%ANDROID_HOME%

call "%~dp0gradlew.bat" %TASK% --no-daemon %2 %3 %4 %5
set "RC=%ERRORLEVEL%"
if not "%RC%"=="0" (
    echo [FAIL] Gradle exited with code %RC%.
    popd
    exit /b %RC%
)

if defined APK_REL (
    if exist "%APK_REL%" (
        for %%F in ("%APK_REL%") do (
            echo [OK] APK: %%~fF ^(%%~zF bytes^)
        )
    ) else (
        echo [WARN] Build succeeded but expected APK not found: %APK_REL%
    )
) else (
    echo [OK] Unit tests passed.
)

popd
exit /b 0
