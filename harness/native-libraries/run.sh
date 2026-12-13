#!/usr/bin/env bash
# Publish to the same isolated repository first.
set -euo pipefail
cd "$(dirname "$0")"
: "${NATIVE_M2:?Set NATIVE_M2 to the isolated local Maven repository}"

# MaxMind's public test data, from a fixed commit.
export GEO_DATABASE="$PWD/build/GeoIP2-City-Test.mmdb"
mkdir -p build
[ -f "$GEO_DATABASE" ] || curl --fail --silent --show-error --location --retry 3 --output "$GEO_DATABASE" \
  https://raw.githubusercontent.com/maxmind/MaxMind-DB/1b0113ab55f0428c00fe30b9709742ac52f4e9cc/test-data/GeoIP2-City-Test.mmdb
echo "1394af009121820d43b620fea19fc4b6f09141698091c00f70f225a982389035  $GEO_DATABASE" | shasum -a 256 -c -

../../gradlew --no-daemon "-Dmaven.repo.local=$NATIVE_M2" -p . :app:installDist :app:nativeCompile
python3 verify.py app/build app
