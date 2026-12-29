#!/usr/bin/env bash
set -euo pipefail

cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.."
export LC_ALL=C
export JAVA_HOME="${JAVA_HOME:?Set JAVA_HOME to JDK 17 or newer}"
export PATH="$JAVA_HOME/bin:$PATH"
build_dir="$PWD/build"
deps="$build_dir/dependencies"
mkdir -p "$deps"

dependency() {
  local relative="$1" output="$2" expected="$3"
  if [[ ! -f "$output" ]]; then
    curl --fail --silent --show-error --location --output "$output.download" \
      "https://repo.maven.apache.org/maven2/$relative"
    mv "$output.download" "$output"
  fi
  printf '%s  %s\n' "$expected" "$output" | shasum -a 256 --check --status
}

nano="$deps/nanohttpd.jar"
dependency org/nanohttpd/nanohttpd/2.3.1/nanohttpd-2.3.1.jar "$nano" \
  de864c47818157141a24c9acb36df0c47d7bf15b7ff48c90610f3eb4e5df0e58

if [[ "${1:-apk}" == test ]]; then
  json="$deps/json.jar"
  dependency org/json/json/20240303/json-20240303.jar "$json" \
    3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed
  npm --prefix frontend run build
  mkdir -p "$build_dir/test"
  javac -encoding UTF-8 -cp "$nano:$json" -d "$build_dir/test" \
    android/src/main/java/local/meetingroom/RoomServer.java tests/RoomServerTest.java
  java -cp "$build_dir/test:$nano:$json" local.meetingroom.RoomServerTest
  exit
fi

if [[ "${1:-apk}" != apk ]]; then
  echo "Usage: scripts/build.sh [apk|test]" >&2
  exit 2
fi

sdk="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
platform="$sdk/platforms/android-36/android.jar"
tools="$sdk/build-tools/36.0.0"
if [[ ! -f "$platform" || ! -x "$tools/aapt2" ]]; then
  echo "Set ANDROID_SDK_ROOT to an SDK with platforms;android-36 and build-tools;36.0.0" >&2
  exit 2
fi

jmdns_version=3.6.5
jmdns="$deps/jmdns-$jmdns_version.jar"
slf4j="$deps/slf4j-api.jar"
logging="$deps/slf4j-nop.jar"
zxing="$deps/zxing.jar"
dependency "org/jmdns/jmdns/$jmdns_version/jmdns-$jmdns_version.jar" "$jmdns" \
  d20cff6ee19a30c0f3ad7c0a0fe74652f0d0d7293e987d726989cdef66ae08af
dependency org/slf4j/slf4j-api/2.0.17/slf4j-api-2.0.17.jar "$slf4j" \
  7b751d952061954d5abfed7181c1f645d336091b679891591d63329c622eb832
dependency org/slf4j/slf4j-nop/2.0.17/slf4j-nop-2.0.17.jar "$logging" \
  3716f83649ec66161a2edefd4f49df34d1dd1c51cdcf941996c6987260f0a829
dependency com/google/zxing/core/3.5.4/core-3.5.4.jar "$zxing" \
  71de5d89341b5fcf5dd89da7f44e84d825d0e084cdf3ec77c9abe26b0f0ceb13

npm --prefix frontend run build
out="$(mktemp -d "$build_dir/apk.XXXXXX")"
trap 'rm -rf -- "$out"' EXIT
mkdir -p "$out/classes" "$out/dex" "$out/assets/web" "$out/assets/licenses"
cp -R frontend/dist/. "$out/assets/web/"
for name in react react-dom scheduler; do
  cp "frontend/node_modules/$name/LICENSE" "$out/assets/licenses/$name.txt"
done
unzip -p "$nano" LICENSE.txt > "$out/assets/licenses/nanohttpd.txt"
unzip -p "$slf4j" META-INF/LICENSE.txt > "$out/assets/licenses/slf4j.txt"
cp LICENSE "$out/assets/licenses/kaihei.txt"
cp android/licenses/apache-2.0.txt "$out/assets/licenses/apache-2.0-jmdns-zxing.txt"

javac -encoding UTF-8 --release 8 -cp "$platform:$nano:$jmdns:$slf4j:$zxing" \
  -sourcepath android/src/main/java -d "$out/classes" android/src/main/java/local/meetingroom/*.java
jar --create --file "$out/app.jar" -C "$out/classes" .
"$tools/d8" --lib "$platform" --min-api 26 --output "$out/dex" \
  "$out/app.jar" "$nano" "$jmdns" "$slf4j" "$logging" "$zxing"
"$tools/aapt2" compile --dir android/src/main/res -o "$out/resources.zip"
"$tools/aapt2" link -I "$platform" --manifest android/src/main/AndroidManifest.xml \
  -A "$out/assets" -o "$out/unsigned.apk" "$out/resources.zip"
mkdir -p "$out/services/META-INF/services"
unzip -p "$logging" META-INF/services/org.slf4j.spi.SLF4JServiceProvider \
  > "$out/services/META-INF/services/org.slf4j.spi.SLF4JServiceProvider"
(cd "$out/dex" && zip -q "$out/unsigned.apk" classes*.dex)
(cd "$out/services" && zip -q "$out/unsigned.apk" META-INF/services/org.slf4j.spi.SLF4JServiceProvider)
"$tools/zipalign" -f -p 4 "$out/unsigned.apk" "$out/aligned.apk"

key="$build_dir/debug.keystore"
if [[ ! -f "$key" ]]; then
  keytool -genkeypair -keystore "$key" -storepass android -keypass android \
    -alias androiddebugkey -dname 'CN=Android Debug,O=Android,C=US' -keyalg RSA -keysize 2048 -validity 10000
fi
"$tools/apksigner" sign --ks "$key" --ks-pass pass:android --key-pass pass:android \
  --out "$build_dir/meeting-room-debug.apk" "$out/aligned.apk"
"$tools/apksigner" verify "$build_dir/meeting-room-debug.apk"
