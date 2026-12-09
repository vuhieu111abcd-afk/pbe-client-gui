@echo off
setlocal
cd /d "%~dp0"

set "JAVA_BIN=java"
if exist "C:\tools\jdk\bin\java.exe" set "JAVA_BIN=C:\tools\jdk\bin\java.exe"

if not defined PBE_XMX set "PBE_XMX=256m"
"%JAVA_BIN%" -Dfile.encoding=UTF-8 -Djava.awt.headless=true -XX:+UseSerialGC -Xss512k -Xms16m -Xmx%PBE_XMX% -XX:MinHeapFreeRatio=10 -XX:MaxHeapFreeRatio=25 -XX:TieredStopAtLevel=1 -XX:ReservedCodeCacheSize=48m -XX:-UsePerfData -jar dist\PBE-Client.jar %*
if errorlevel 1 pause
