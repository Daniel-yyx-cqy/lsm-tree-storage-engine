#!/bin/sh
set -eu
cd "$(dirname "$0")/.."

"${MVN:-mvn}" -B -ntp test-compile \
  org.apache.maven.plugins:maven-dependency-plugin:3.8.1:build-classpath \
  -Dmdep.outputFile=target/index-classpath

exec "${JAVA_HOME:+$JAVA_HOME/bin/}java" \
  --add-opens java.base/java.nio=ALL-UNNAMED \
  --add-exports java.base/jdk.internal.ref=ALL-UNNAMED \
  --add-exports java.base/sun.nio.ch=ALL-UNNAMED \
  -cp "target/classes:target/test-classes:$(cat target/index-classpath)" \
  org.openjdk.jmh.Main BlockIndexBenchmark -foe true -rf csv -rff target/index-jmh.csv "$@"
