@echo off
rem Asks Windows for administrator rights (UAC), then runs the normal deploy script on the already built WAR.
net session >nul 2>&1
if %errorlevel% neq 0 (
  echo Asking for administrator rights... click YES in the Windows pop-up.
  powershell -NoProfile -Command "Start-Process -FilePath '%~f0' -Verb RunAs"
  exit /b
)
cd /d "%~dp0"
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0deploy-tomcat9.ps1" -SkipBuild
echo.
echo Done. Check the lines above for errors.
pause
