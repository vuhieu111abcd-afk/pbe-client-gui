@echo off
setlocal
cd /d "%~dp0"

set "JAVA_BIN=java"
if exist "C:\tools\jdk\bin\java.exe" set "JAVA_BIN=C:\tools\jdk\bin\java.exe"

"%JAVA_BIN%" -Dfile.encoding=UTF-8 -Djava.awt.headless=true -XX:+UseSerialGC -Xss512k -Xms16m -jar dist\PBE-Client.jar %*
if errorlevel 1 pause
