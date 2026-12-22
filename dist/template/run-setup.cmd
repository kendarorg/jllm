@echo off
rem see run-setup.ps1
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0run-setup.ps1" %*
exit /b %errorlevel%
