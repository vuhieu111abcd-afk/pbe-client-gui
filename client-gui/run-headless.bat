@echo off
setlocal
cd /d "%~dp0"

set "JAVA_BIN=java"
if exist "C:\tools\jdk\bin\java.exe" set "JAVA_BIN=C:\tools\jdk\bin\java.exe"

"%JAVA_BIN%" -Dfile.encoding=UTF-8 -Djava.awt.headless=true -XX:+UseG1GC -XX:MaxGCPauseMillis=100 -Xss192k -Xms16m -Xmx256m -XX:MinHeapFreeRatio=10 -XX:MaxHeapFreeRatio=30 -XX:ReservedCodeCacheSize=48m -XX:-UsePerfData -jar dist\PBE-Client.jar %*
if errorlevel 1 pause
