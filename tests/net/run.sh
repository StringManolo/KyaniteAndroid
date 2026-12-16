#!/bin/sh
# Compiles the pure-Java network code (no Android classes) with the desktop JDK and runs its checks.
#   sh tests/net/run.sh
set -e
cd "$(dirname "$0")/../.."
OUT="$(mktemp -d)"
JAVAC="${JAVAC:-javac}"
command -v "$JAVAC" >/dev/null 2>&1 || JAVAC="java -m jdk.compiler/com.sun.tools.javac.Main"
$JAVAC -source 8 -target 8 -Xlint:all,-options -d "$OUT" \
  app/src/main/java/io/github/stringmanolo/KyaniteAndroid/net/*.java tests/net/*.java
java -cp "$OUT" DnsCheck && java -cp "$OUT" RulesCheck && java -cp "$OUT" MitmCheck && java -cp "$OUT" InboundCheck
rm -rf "$OUT"
