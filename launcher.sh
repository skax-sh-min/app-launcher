#!/bin/sh
# app-launcher wrapper: ./launcher.sh --run | --ctl status | --validate ...
# Runs the newest app-launcher-<version>.jar next to this file, with this folder as --home unless one is given.
# "Newest" goes by version: 0.10.0 is newer than 0.9.0, and 1.2.0 is newer than 1.2.0-SNAPSHOT (sort -V gets the
# latter wrong: it drops ".jar" and puts the longer 1.2.0-SNAPSHOT last). Each name becomes a key - every number
# padded to 9 digits, then 1 for a release and 0 for a qualified version - and the largest key wins.
# (app-launcher-integration-*.jar is the library for apps, not the launcher; -sources/-javadoc jars are skipped.)
HERE=$(cd "$(dirname "$0")" && pwd)
JAR=$(ls "$HERE"/app-launcher-[0-9]*.jar 2>/dev/null | grep -v -e '-sources\.jar$' -e '-javadoc\.jar$' |
  awk '{
    v = $0; sub(/^.*\/app-launcher-/, "", v); sub(/\.jar$/, "", v)
    q = index(v, "-"); release = (q == 0) ? 1 : 0; if (q) v = substr(v, 1, q - 1)
    split(v, p, ".")
    printf "%09d.%09d.%09d.%09d.%d\t%s\n", p[1], p[2], p[3], p[4], release, $0
  }' | LC_ALL=C sort | tail -n 1 | cut -f2-)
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
