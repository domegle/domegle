#!/usr/bin/env bash
# Build computer.iroh:iroh-android from the pj8912/iroh-ffi fork and publish it
# to the local Maven repo, where settings.gradle.kts already looks for it.
#
# Only needed if you want the fork's extra protocols (gossip, router) - the app
# as written uses endpoints, tickets, ALPNs and bi-streams, all of which the
# Maven Central release already provides.
#
# Prerequisites this machine does NOT currently have:
#   sdkmanager "ndk;27.2.12479018" "platforms;android-34"
#   rustup target add aarch64-linux-android armv7-linux-androideabi \
#                     x86_64-linux-android i686-linux-android
#   cargo install cargo-ndk cargo-make
set -euo pipefail

REPO="${IROH_FFI_REPO:-$HOME/src/iroh-ffi}"
ANDROID_HOME="${ANDROID_HOME:?set ANDROID_HOME}"
NDK="${ANDROID_NDK_HOME:?set ANDROID_NDK_HOME to <sdk>/ndk/<version>}"

if [ ! -d "$REPO" ]; then
    git clone https://github.com/pj8912/iroh-ffi "$REPO"
fi
cd "$REPO"

# 1. Kotlin bindings + the desktop cdylib the bindgen reads its metadata from.
cargo make bindgen-kotlin

# 2. Per-ABI shared libraries into the AAR's jniLibs source set.
cargo ndk \
    -t arm64-v8a -t armeabi-v7a -t x86_64 -t x86 \
    -o kotlin/android/src/main/jniLibs \
    --platform 24 \
    build --release

# 3. Publish the JAR + AAR locally as computer.iroh:iroh / iroh-android.
cd kotlin
./gradlew :lib:publishToMavenLocal :android:publishToMavenLocal

echo
echo "Published to ~/.m2/repository/computer/iroh/."
echo "Rebuild the app; mavenLocal() takes precedence over Maven Central."
