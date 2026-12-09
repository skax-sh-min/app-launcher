#!/bin/sh
# app-launcher wrapper: ./launcher.sh run | ctl status | validate ...
# Runs the newest app-launcher-<version>.jar next to this file, with this folder as --home unless one is given.
# (app-launcher-client-*.jar and app-launcher-spring-boot-starter-*.jar are libraries for apps, not the launcher.)
HERE=$(cd "$(dirname "$0")" && pwd)
JAR=$(ls "$HERE"/app-launcher-[0-9]*.jar 2>/dev/null | grep -v -- '-sources\.jar$' | sort -V | tail -n 1)
if [ -z "$JAR" ]; then
  echo "app-launcher-<version>.jar not found in $HERE" >&2
  exit 1
fi
JAVA=java
[ -n "$JAVA_HOME" ] && JAVA="$JAVA_HOME/bin/java"
for a in "$@"; do
  [ "$a" = "--home" ] && exec "$JAVA" -jar "$JAR" "$@"
done
exec "$JAVA" -jar "$JAR" "$@" --home "$HERE"
