#!/bin/bash
# Toolchain setup: host gcc, JDK17 (Corretto), Android SDK 35, NDK r27c, Rust.
# Deterministic locations: /opt/jdk, /opt/android-sdk, /opt/android-ndk-r27c, /opt/cargo, /opt/rustup.
set -e

if ! command -v gcc >/dev/null 2>&1; then
    echo "[0/5] host gcc via apt..."
    sed -i 's|mirrors.aliyun.com|deb.debian.org|g' /etc/apt/sources.list /etc/apt/sources.list.d/* 2>/dev/null || true
    apt-get update -qq >/dev/null 2>&1 || true
    apt-get install -y --no-install-recommends gcc libc6-dev >/dev/null 2>&1
fi
gcc --version | head -1

echo "[1/5] JDK 17 (Corretto)..."
if [ ! -x /opt/jdk/bin/java ]; then
    python3 - <<'EOF'
import urllib.request, tarfile
urllib.request.urlretrieve("https://corretto.aws/downloads/latest/amazon-corretto-17-x64-linux-jdk.tar.gz", "/tmp/jdk.tar.gz")
tarfile.open("/tmp/jdk.tar.gz").extractall("/opt")
EOF
    ln -sfn "$(ls -d /opt/amazon-corretto-17* | head -1)" /opt/jdk
fi
export JAVA_HOME=/opt/jdk
export PATH=/opt/jdk/bin:$PATH
java -version 2>&1 | head -1

echo "[2/5] Android cmdline-tools + platform 35 + build-tools..."
python3 - <<'EOF'
import urllib.request, zipfile, os, stat
def extract_zip(url, dest):
    path = "/tmp/" + url.split("/")[-1]
    if not os.path.exists(path):
        urllib.request.urlretrieve(url, path)
    z = zipfile.ZipFile(path)
    for i in z.infolist():
        p = z.extract(i, dest)
        mode = i.external_attr >> 16
        if stat.S_ISLNK(mode):
            target = open(p).read()
            os.remove(p); os.symlink(target, p)
        elif mode:
            os.chmod(p, mode)
    z.close()
extract_zip("https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip",
            "/opt/android-sdk/cmdline-tools")
EOF
if [ ! -d /opt/android-sdk/cmdline-tools/latest ]; then
    mv /opt/android-sdk/cmdline-tools/cmdline-tools /opt/android-sdk/cmdline-tools/latest
fi
if [ ! -f /opt/android-sdk/platforms/android-35/android.jar ]; then
    yes | /opt/android-sdk/cmdline-tools/latest/bin/sdkmanager --sdk_root=/opt/android-sdk --licenses >/dev/null 2>&1 || true
    /opt/android-sdk/cmdline-tools/latest/bin/sdkmanager --sdk_root=/opt/android-sdk "platforms;android-35" "build-tools;35.0.0" > /opt/sdk_install.log 2>&1
fi
echo "sdk ok"

echo "[3/5] Rust..."
export CARGO_HOME=/opt/cargo
export RUSTUP_HOME=/opt/rustup
if [ ! -x /opt/cargo/bin/cargo ]; then
    python3 -c "import urllib.request; urllib.request.urlretrieve('https://static.rust-lang.org/rustup/dist/x86_64-unknown-linux-gnu/rustup-init', '/tmp/rustup-init')"
    chmod +x /tmp/rustup-init
    /tmp/rustup-init -y --profile minimal --default-toolchain stable --no-modify-path >/dev/null 2>&1
fi
export PATH=/opt/cargo/bin:$PATH
rustup target add aarch64-linux-android >/dev/null 2>&1
rustc --version

echo "[4/5] NDK r27c..."
if [ ! -d /opt/android-ndk-r27c ]; then
    python3 - <<'EOF'
import urllib.request, zipfile, os, stat
path = "/tmp/ndk.zip"
if not os.path.exists(path):
    urllib.request.urlretrieve("https://dl.google.com/android/repository/android-ndk-r27c-linux.zip", path)
z = zipfile.ZipFile(path)
for i in z.infolist():
    p = z.extract(i, "/opt")
    mode = i.external_attr >> 16
    if stat.S_ISLNK(mode):
        target = open(p).read()
        os.remove(p); os.symlink(target, p)
    elif mode:
        os.chmod(p, mode)
z.close()
EOF
fi

echo "[5/5] checks..."
ls /opt/android-ndk-r27c/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android28-clang
ls /opt/android-sdk/build-tools/35.0.0/aapt2 /opt/android-sdk/platforms/android-35/android.jar
echo SETUP_DONE