#!/bin/sh
set -eu
cd "$(dirname "$0")"

# Tự động thêm đường dẫn Java 17 nếu có trên máy
if [ -d "/usr/local/opt/openjdk@17/bin" ]; then
    export PATH="/usr/local/opt/openjdk@17/bin:$PATH"
elif [ -d "/opt/homebrew/opt/openjdk@17/bin" ]; then
    export PATH="/opt/homebrew/opt/openjdk@17/bin:$PATH"
elif [ -n "${JAVA_HOME:-}" ] && [ -d "$JAVA_HOME/bin" ]; then
    export PATH="$JAVA_HOME/bin:$PATH"
fi

mkdir -p build/classes build/test-classes dist
find src/main/java -name '*.java' -print > build/sources.txt
javac --release 17 -encoding UTF-8 -d build/classes @build/sources.txt
if [ -d src/main/resources ]; then cp -R src/main/resources/. build/classes/; fi
PYTHONPATH=tools python3 -S tools/headless.py
jar --create --file dist/PBE-Client.jar --main-class pbe.Main -C build/classes .
if [ "$#" -gt 0 ] && [ "$1" = test ]; then
  find src/test/java -name '*.java' -print > build/test-sources.txt
  javac --release 17 -encoding UTF-8 -cp build/classes -d build/test-classes @build/test-sources.txt
  java -Dfile.encoding=UTF-8 -Djava.awt.headless=true -cp build/classes:build/test-classes pbe.Tests
  java -Dfile.encoding=UTF-8 -Djava.awt.headless=true -cp build/classes:build/test-classes pbe.ProxyTests
  java -Dfile.encoding=UTF-8 -Djava.awt.headless=true -cp build/classes:build/test-classes pbe.LegacyTests
  java -Dfile.encoding=UTF-8 -Djava.awt.headless=true -cp build/classes:build/test-classes pbe.AutoReconnectTests
  java -Dfile.encoding=UTF-8 -Djava.awt.headless=true -cp build/classes:build/test-classes pbe.legacy.PkRecoveryTests
  java -Dfile.encoding=UTF-8 -Djava.awt.headless=true -cp build/classes:build/test-classes pbe.legacy.RemapTests
  java -Dfile.encoding=UTF-8 -Djava.awt.headless=true -cp build/classes:build/test-classes pbe.legacy.Auto50Tests
  java -Dfile.encoding=UTF-8 -Djava.awt.headless=true -cp build/classes:build/test-classes pbe.legacy.GearTests
  java -Dfile.encoding=UTF-8 -Djava.awt.headless=true -cp build/classes:build/test-classes pbe.legacy.DailyQuestTests
  java -Dfile.encoding=UTF-8 -Djava.awt.headless=true -cp build/classes:build/test-classes pbe.legacy.CaveTests
  java -Dfile.encoding=UTF-8 -Djava.awt.headless=true -cp build/classes:build/test-classes pbe.HeadlessCliTests
fi
