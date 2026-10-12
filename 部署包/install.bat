@echo off
echo ============================================
echo   TplusSync Service Install
echo ============================================
echo.

set "APP_DIR=%~dp0"
set "APP_DIR=%APP_DIR:~0,-1%"

echo APP_DIR: %APP_DIR%
echo JAR: %APP_DIR%\integration-1.0.0.jar
echo NSSM: %APP_DIR%\nssm\nssm.exe
echo.

if not exist "%APP_DIR%\integration-1.0.0.jar" (
    echo [ERROR] integration-1.0.0.jar not found
    pause
    exit /b 1
)

if not exist "%APP_DIR%\nssm\nssm.exe" (
    echo [ERROR] nssm\nssm.exe not found
    pause
    exit /b 1
)

echo Stopping existing service...
"%APP_DIR%\nssm\nssm.exe" stop TplusSync >nul 2>&1
"%APP_DIR%\nssm\nssm.exe" remove TplusSync confirm >nul 2>&1
echo.

echo Installing service...
"%APP_DIR%\nssm\nssm.exe" install TplusSync java -Dfile.encoding=UTF-8 -jar "%APP_DIR%\integration-1.0.0.jar"

echo Setting AppDirectory...
"%APP_DIR%\nssm\nssm.exe" set TplusSync AppDirectory "%APP_DIR%"

echo Setting AutoStart...
"%APP_DIR%\nssm\nssm.exe" set TplusSync Start SERVICE_AUTO_START

echo Setting stdout log...
"%APP_DIR%\nssm\nssm.exe" set TplusSync AppStdout "%APP_DIR%\logs\stdout.log"
"%APP_DIR%\nssm\nssm.exe" set TplusSync AppStderr "%APP_DIR%\logs\stderr.log"

echo.
echo Starting service...
"%APP_DIR%\nssm\nssm.exe" start TplusSync

echo.
echo ============================================
echo   Install Done!
echo ============================================
echo.
echo Service:  TplusSync
echo WorkDir:  %APP_DIR%
echo LogDir:   %APP_DIR%\logs\
echo DataDir:  %APP_DIR%\data\
echo.
pause
