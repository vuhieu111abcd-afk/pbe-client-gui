@echo off
cd /d "%~dp0"
java -Dfile.encoding=UTF-8 -jar dist\PBE-Client.jar %*
if errorlevel 1 pause
