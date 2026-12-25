@echo off
title Save to CINEMOOD
if "%~1"=="" (
  echo Drop video file(s) onto this icon to copy them into the cube memory.
  echo.
  pause
  exit /b
)
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0..\push-to-cube.ps1" %*
echo.
pause
