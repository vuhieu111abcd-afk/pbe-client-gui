#!/bin/sh
set -eu
cd "$(dirname "$0")"
exec java -Dfile.encoding=UTF-8 \
          -Djava.awt.headless=true \
          -XX:+UseSerialGC \
          -Xss256k \
          -Xms16m \
          -jar dist/PBE-Client.jar "$@"
