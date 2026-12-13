#!/usr/bin/env bash
# Runs inside Oracle GraalVM. Use the official plugin for the verified classpath and metadata.
set -euo pipefail
cd /tmp
cp -R /input/src /input/*.gradle.kts .
export GRAALVM_HOME="$JAVA_HOME" NATIVE_IMAGE_OPTIONS="-J-Xmx5g --parallelism=6"
tasks=(installDist katalystNative)
if [[ $2 == native ]]; then tasks+=(nativeCompile); fi
bash /wrapper/gradlew --no-daemon --max-workers=2 -Dorg.gradle.jvmargs=-Xmx768m \
    -Pkotlin.compiler.execution.strategy=in-process -Dmaven.repo.local=/m2 -Pengine="$1" "${tasks[@]}"
cp -R build/install/bench/lib /out/
# Use the installed script's exact classpath order for training and both JVM launches.
sed -n 's/^CLASSPATH=//p' build/install/bench/bin/bench | sed 's|[$]APP_HOME|/app|g' > /out/classpath
test -s /out/classpath
if [[ $2 == native ]]; then cp build/native/nativeCompile/bench /out/bench; fi
