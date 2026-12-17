@echo off
rem Guided setup: a local browser wizard (127.0.0.1 only) that writes providers, plugins, MCP servers, roles and users, then
rem composes the command that starts jllm-web or jllm-cli with GraalJS from lib-ext. Stop it with Ctrl+C.
rem SQL stores: SQLite is bundled; the MySQL / PostgreSQL drivers come from lib-ext (setup or fetch-sql-driver.cmd fill it).
rem Arguments are passed on: run-setup.cmd [--no-browser] [--draft-dir DIR]
cd /d "%~dp0"
java -version 2>&1 | findstr /r /c:"version \"2[1-9]" /c:"version \"[3-9][0-9]" >nul || (echo Java 21 or newer is required & exit /b 1)
java -cp "jllm-setup.jar;lib-ext\*" org.kendar.llm.setup.SetupMain %*
