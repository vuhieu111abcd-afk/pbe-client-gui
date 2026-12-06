#!/bin/sh
set -eu
cd "$(dirname "$0")"

# Tự động tìm Java 17 trên hệ thống (Homebrew, JAVA_HOME, macOS java_home, PATH)
JAVA=""
if [ -x "/usr/local/opt/openjdk@17/bin/java" ]; then
    JAVA="/usr/local/opt/openjdk@17/bin/java"
elif [ -x "/opt/homebrew/opt/openjdk@17/bin/java" ]; then
    JAVA="/opt/homebrew/opt/openjdk@17/bin/java"
elif [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ]; then
    JAVA="$JAVA_HOME/bin/java"
else
    JH="$(/usr/libexec/java_home -v 17+ 2>/dev/null || true)"
    if [ -n "$JH" ] && [ -x "$JH/bin/java" ]; then
        JAVA="$JH/bin/java"
    elif command -v java >/dev/null 2>&1 && java -version >/dev/null 2>&1; then
        JAVA="java"
    fi
fi

if [ -z "$JAVA" ]; then
    echo "Lỗi: Không tìm thấy Java 17 Runtime trên máy."
    echo "Vui lòng cài đặt OpenJDK 17 (ví dụ: brew install openjdk@17)."
    exit 1
fi

# Có thể đổi trần heap: PBE_XMX=400m ./run-headless.sh  (mặc định 512m cho VPS 1GB: cộng thêm Metaspace/thread/native ~150-200MB và OS ~150-200MB vẫn còn dư chống OOM)
# MALLOC_ARENA_MAX giảm phân mảnh bộ nhớ native của glibc khi nhiều thread.
MALLOC_ARENA_MAX=2 exec "$JAVA" -Dfile.encoding=UTF-8 \
             -Djava.awt.headless=true \
             -XX:+UseSerialGC \
             -Xss512k \
             -Xms16m \
             -Xmx"${PBE_XMX:-512m}" \
             -XX:MinHeapFreeRatio=10 \
             -XX:MaxHeapFreeRatio=25 \
             -XX:TieredStopAtLevel=1 \
             -XX:ReservedCodeCacheSize=48m \
             -XX:-UsePerfData \
             -jar dist/PBE-Client.jar "$@"
