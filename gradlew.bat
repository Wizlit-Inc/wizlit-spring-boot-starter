@echo off
setlocal
call "%~dp0mvnw.cmd" test install -B
exit /b %ERRORLEVEL%
