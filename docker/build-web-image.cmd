@echo off
rem see build-web-image.ps1
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0build-web-image.ps1" %*
exit /b %errorlevel%
