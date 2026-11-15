@echo off
setlocal
cd /d "%~dp0"

set "JAVA_BIN=java"
if exist "C:\tools\jdk\bin\java.exe" set "JAVA_BIN=C:\tools\jdk\bin\java.exe"

"%JAVA_BIN%" -Dfile.encoding=UTF-8 -jar dist\PBE-Client.jar %*
if errorlevel 1 pause
