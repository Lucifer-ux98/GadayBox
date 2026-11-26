@echo off
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0build-apk.ps1"
if errorlevel 1 (
  echo.
  echo Build failed. Read the message above.
) else (
  start "" "%~dp0output"
)
pause
