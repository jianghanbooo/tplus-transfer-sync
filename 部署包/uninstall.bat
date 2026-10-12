@echo off
echo ============================================
echo   TplusSync Service Uninstall
echo ============================================
echo.

set "APP_DIR=%~dp0"
set "APP_DIR=%APP_DIR:~0,-1%"

echo Stopping service...
"%APP_DIR%\nssm\nssm.exe" stop TplusSync
echo.

echo Removing service...
"%APP_DIR%\nssm\nssm.exe" remove TplusSync confirm
echo.

echo ============================================
echo   Uninstall Done!
echo ============================================
echo.
pause
