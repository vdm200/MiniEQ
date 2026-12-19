#!/bin/bash
# Build MiniEQ.apk without Gradle: cargo (NDK) + javac + d8 + aapt2 + zipalign + apksigner.
set -e
cd "$(dirname "$0")"
ROOT=$(pwd)
export JAVA_HOME=/opt/jdk
SDK=/opt/android-sdk
BT=$SDK/build-tools/35.0.0
PLATFORM=$SDK/platforms/android-35/android.jar
NDK=/opt/android-ndk-r27c
TC=$NDK/toolchains/llvm/prebuilt/linux-x86_64
export CARGO_HOME=/opt/cargo
export RUSTUP_HOME=/opt/rustup
export PATH=/opt/cargo/bin:$JAVA_HOME/bin:$BT:$TC/bin:$PATH
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER=$TC/bin/aarch64-linux-android28-clang
export AR_aarch64_linux_android=$TC/bin/llvm-ar

echo "== Rust (android arm64) =="
(cd rust && cargo build --release --target aarch64-linux-android)
SO=rust/target/aarch64-linux-android/release/libeqfit.so
"$TC/bin/llvm-strip" --strip-all "$SO"

echo "== Rust host tests =="
(cd rust && cargo test)

echo "== Fit report (host) =="
(cd rust && cargo run --release --bin fitreport -- "$ROOT/app/assets/preset.json" 48000 8192 96) > "$ROOT/fit_report.json"

rm -rf build
mkdir -p build/classes build/dex build/gen

echo "== Resources (aapt2, generates R.java) =="
"$BT/aapt2" compile --dir app/res -o build/res.zip
"$BT/aapt2" link -o build/base.apk -I "$PLATFORM" --manifest app/AndroidManifest.xml \
    -R build/res.zip -A app/assets --min-sdk-version 28 --target-sdk-version 35 \
    --version-code 2 --version-name 1.1 --auto-add-overlay --java build/gen

echo "== Java + dex =="
javac -encoding UTF-8 -source 8 -target 8 -classpath "$PLATFORM" -d build/classes \
    $(find app/src build/gen -name '*.java')
"$BT/d8" --release --lib "$PLATFORM" --min-api 28 --output build/dex $(find build/classes -name '*.class')

python3 - <<'EOF'
import zipfile
z = zipfile.ZipFile("build/base.apk", "a", zipfile.ZIP_DEFLATED)
z.write("build/dex/classes.dex", "classes.dex")
z.write("rust/target/aarch64-linux-android/release/libeqfit.so", "lib/arm64-v8a/libeqfit.so")
z.close()
EOF

"$BT/zipalign" -f 4 build/base.apk build/aligned.apk

if [ ! -f keystore.jks ]; then
    keytool -genkeypair -keystore keystore.jks -alias minieq -keyalg RSA -keysize 2048 \
        -validity 10000 -storepass android -keypass android -dname "CN=MiniEQ, O=eqmini, C=RU"
fi
"$BT/apksigner" sign --ks keystore.jks --ks-pass pass:android --key-pass pass:android \
    --out "$ROOT/MiniEQ.apk" build/aligned.apk
"$BT/apksigner" verify "$ROOT/MiniEQ.apk" && echo "signature OK"
ls -la "$ROOT/MiniEQ.apk"
echo BUILD_OK