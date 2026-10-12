#!/bin/sh
set -eu
cd "$(dirname "$0")"
mkdir -p build/classes build/test-classes dist
find src/main/java -name '*.java' -print > build/sources.txt
javac --release 17 -encoding UTF-8 -d build/classes @build/sources.txt
if [ -d src/main/resources ]; then cp -R src/main/resources/. build/classes/; fi
python3 tools/headless.py
jar --create --file dist/PBE-Client.jar --main-class pbe.Main -C build/classes .
if [ "$#" -gt 0 ] && [ "$1" = test ]; then
  find src/test/java -name '*.java' -print > build/test-sources.txt
  javac --release 17 -encoding UTF-8 -cp build/classes -d build/test-classes @build/test-sources.txt
  java -Dfile.encoding=UTF-8 -Djava.awt.headless=true -cp build/classes:build/test-classes pbe.Tests
  java -Dfile.encoding=UTF-8 -Djava.awt.headless=true -cp build/classes:build/test-classes pbe.LegacyTests
  java -Dfile.encoding=UTF-8 -Djava.awt.headless=true -cp build/classes:build/test-classes pbe.HeadlessCliTests
fi
