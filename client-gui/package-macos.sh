#!/bin/sh
set -eu
cd "$(dirname "$0")"
sh build.sh
mkdir -p release
if [ -e release/PBEClient.app ]; then
  echo "release/PBEClient.app already exists; move it aside before packaging again."
  exit 1
fi
jpackage --type app-image --name PBEClient --input dist --main-jar PBE-Client.jar \
  --dest release --app-version 1.2.0 --vendor "PBE Desktop" \
  --add-modules java.desktop,java.logging --java-options "-Dfile.encoding=UTF-8"
