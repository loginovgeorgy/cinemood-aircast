@echo off
title Cast to CINEMOOD
if "%~1"=="" (
  echo Drop a video file onto this icon to cast it to the cube.
  echo.
  pause
  exit /b
)
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0..\cast.ps1" "%~1"
echo.
echo (Playback stopped. You can close this window.)
pause
