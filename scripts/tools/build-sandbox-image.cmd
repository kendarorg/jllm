@echo off
rem see build-sandbox-image.ps1
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0build-sandbox-image.ps1" %*
exit /b %errorlevel%
