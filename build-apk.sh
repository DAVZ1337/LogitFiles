#!/bin/bash
# Compila LogitFiles.apk en local (arm64) sin Gradle: Rust + javac + aapt2 + d8.
set -e
# Rutas: se pueden cambiar con variables de entorno.
ROOT=$(cd "$(dirname "$0")" && pwd)
export JAVA_HOME=${JAVA_HOME:-$HOME/workspace/tools/jdk-17.0.21.1+2}
export PATH=$JAVA_HOME/bin:$HOME/.cargo/bin:$PATH
ANDROID_SDK=${ANDROID_SDK:-$HOME/workspace/android-sdk}
NDK=${NDK:-$HOME/workspace/tools/android-ndk-r27c}
BT=$ANDROID_SDK/build-tools/35.0.0
AJAR=$ANDROID_SDK/platforms/android-35/android.jar
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER=${CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER:-$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android29-clang}
OUT=$ROOT/build
: "${LOGITFILES_STOREPASS:?Exporta la contraseña de tu clave de firma}"
export LOGITFILES_STOREPASS
mkdir -p "$ROOT/signing"

# 1) Núcleo Rust para Android arm64
cd "$ROOT/rust"
cargo build --release --target aarch64-linux-android
SO=target/aarch64-linux-android/release/liblogitfiles_core.so
"$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip" "$SO" || true

# 2) Clave de firma propia (se genera una vez y se reutiliza siempre)
if [ ! -f "$ROOT/signing/logitfiles.keystore" ]; then
  keytool -genkeypair -keystore "$ROOT/signing/logitfiles.keystore" \
    -storepass:env LOGITFILES_STOREPASS -keypass:env LOGITFILES_STOREPASS \
    -alias logitfiles -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=LogitFiles, O=DAVZ1337"
fi

# 3) Recursos y manifiesto
rm -rf "$OUT"; mkdir -p "$OUT/res" "$OUT/gen" "$OUT/classes" "$OUT/dex" "$OUT/lib/arm64-v8a" "$OUT/shizuku"
# Dependencias Shizuku 13.1.5 (AAR oficiales de Maven Central en vendor/):
# se extrae classes.jar de cada AAR y entra en el dex como una librería más.
SHIZUKU_JARS=""
for aar in api provider aidl shared; do
  unzip -p "$ROOT/vendor/shizuku/$aar-13.1.5.aar" classes.jar > "$OUT/shizuku/$aar.jar"
  SHIZUKU_JARS="$SHIZUKU_JARS:$OUT/shizuku/$aar.jar"
done
SHIZUKU_JARS="$SHIZUKU_JARS:$ROOT/vendor/shizuku/annotation-1.3.0.jar"
$BT/aapt2 compile --dir "$ROOT/android/app/src/main/res" -o "$OUT/res.zip"
# CLAVE: --min-sdk-version/--target-sdk-version; sin esto Android moderno rechaza el APK
$BT/aapt2 link -o "$OUT/base.apk" -I "$AJAR" \
  --manifest "$ROOT/android/app/src/main/AndroidManifest.xml" \
  --java "$OUT/gen" --version-code 11 --version-name 1.9 \
  --min-sdk-version 29 --target-sdk-version 35 "$OUT/res.zip"

# 4) AIDL del UserService de Shizuku + Java -> dex
$BT/aidl -I"$ROOT/android/app/src/main/aidl" -o"$OUT/gen" \
  "$ROOT/android/app/src/main/aidl/com/davz1337/logitfiles/IPrivService.aidl"
javac -source 11 -target 11 -encoding UTF-8 -cp "$AJAR$SHIZUKU_JARS" -d "$OUT/classes" \
  "$ROOT"/android/app/src/main/java/com/davz1337/logitfiles/*.java \
  $(find "$OUT/gen" -name '*.java')
cd "$OUT/classes" && jar cf "$OUT/app.jar" .
$BT/d8 --lib "$AJAR" --min-api 29 --output "$OUT/dex" "$OUT/app.jar" \
  "$OUT/shizuku/api.jar" "$OUT/shizuku/provider.jar" \
  "$OUT/shizuku/aidl.jar" "$OUT/shizuku/shared.jar" \
  "$ROOT/vendor/shizuku/annotation-1.3.0.jar"

# 5) Empaquetar, alinear y firmar
cp "$OUT/base.apk" "$OUT/unsigned.apk"
cp "$OUT/dex/classes.dex" "$OUT/"
cp "$ROOT/rust/$SO" "$OUT/lib/arm64-v8a/"
cd "$OUT" && zip -q unsigned.apk classes.dex && zip -q -0 -r unsigned.apk lib
# -P 16: librerías nativas alineadas a 16 KB
$BT/zipalign -f -P 16 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
$BT/apksigner sign --ks "$ROOT/signing/logitfiles.keystore" \
  --ks-pass env:LOGITFILES_STOREPASS --key-pass env:LOGITFILES_STOREPASS \
  --ks-key-alias logitfiles \
  --min-sdk-version 29 --v1-signing-enabled true \
  --v2-signing-enabled true --v3-signing-enabled true \
  --out "$OUT/LogitFiles.apk" "$OUT/aligned.apk"
echo APK_OK
