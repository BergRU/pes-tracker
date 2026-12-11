#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-only
# Сборка APK «Пёс-трекер» без Gradle: aapt, javac (-source 8), dalvik-exchange (dx), zipalign, apksigner.
# Пакеты Ubuntu / Debian: aapt dalvik-exchange zipalign apksigner openjdk-17-jdk-headless
# Запуск: bash build.sh  (на Windows — из WSL)
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
cd "$HERE"

# android.jar (API 34): скачивается один раз, сумма SHA-256 сверяется
AJ_URL="https://raw.githubusercontent.com/Sable/android-platforms/master/android-34/android.jar"
AJ_SHA="6cea1df3efb77103ac3e2beb9bf4718964b0e0869ab16d39d29d5cbae1c147ad"
AJ="${ANDROID_JAR:-$HERE/.sdk/android-34.jar}"   # ANDROID_JAR — свой путь к уже скачанному файлу
mkdir -p .sdk
[ -f "$AJ" ] || curl -fsSL --max-time 300 -o "$AJ" "$AJ_URL"
echo "$AJ_SHA  $AJ" | sha256sum -c --quiet - || { echo "android.jar: сумма не сошлась" >&2; exit 1; }

# Leaflet 1.9.4 (BSD-2) лежит в assets/leaflet
[ -f assets/leaflet/leaflet.js ] || { echo "нет assets/leaflet/leaflet.js" >&2; exit 1; }

B="$HERE/build"
rm -rf "$B/gen" "$B/obj" "$B/dex" "$B/test" "$B"/*.apk
mkdir -p "$B/gen" "$B/obj" "$B/dex" "$B/test"
VN="$(sed -n 's/.*android:versionName="\([^"]*\)".*/\1/p' AndroidManifest.xml)"

# 1. тест разбора протокола — на компьютере, до сборки
javac -nowarn -encoding UTF-8 -d "$B/test" src/io/github/bergru/pestracker/Proto.java src/io/github/bergru/pestracker/Mesh.java tests/MeshTest.java
java -cp "$B/test" io.github.bergru.pestracker.MeshTest > "$B/test.log" || { cat "$B/test.log"; echo "тест разбора не прошёл" >&2; exit 1; }
tail -1 "$B/test.log"

# 2. R.java, компиляция, dex
aapt package -f -m -J "$B/gen" -M AndroidManifest.xml -S res -I "$AJ"
find src "$B/gen" -name '*.java' > "$B/sources.txt"
if ! javac -nowarn -encoding UTF-8 -source 8 -target 8 -bootclasspath "$AJ" -classpath "$AJ" -d "$B/obj" @"$B/sources.txt" 2> "$B/javac.log"; then
  grep -v "JAVA_TOOL_OPTIONS" "$B/javac.log"; echo "javac: ошибка" >&2; exit 1
fi
dalvik-exchange --dex --min-sdk-version=24 --output="$B/dex/classes.dex" "$B/obj"

# 3. пакет, выравнивание, подпись
aapt package -f -M AndroidManifest.xml -S res -A assets -I "$AJ" -F "$B/app.unaligned.apk" --version-name "$VN"
(cd "$B/dex" && aapt add "$B/app.unaligned.apk" classes.dex >/dev/null)
zipalign -f -p 4 "$B/app.unaligned.apk" "$B/app.aligned.apk"

# ключ подписи создаётся при первой сборке. Не в git. Потеряешь — обновление не встанет поверх, только переустановка.
KS="$HERE/meshdog-release.keystore"; PASS="$HERE/keystore.pass"
if [ ! -f "$KS" ]; then
  if [ ! -s "$PASS" ]; then (umask 077; head -c 24 /dev/urandom | base64 | tr -d '/+=\n' > "$PASS"); fi
  keytool -genkeypair -keystore "$KS" -storetype PKCS12 -storepass:file "$PASS" -keypass:file "$PASS" -alias meshdog \
    -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Pes-tracker" >/dev/null
  echo "создан новый ключ подписи: $KS (пароль — $PASS); сохрани оба в надёжное место"
fi
OUT="$HERE/PesTracker-$VN.apk"
apksigner sign --ks "$KS" --ks-pass "file:$PASS" --ks-key-alias meshdog --out "$OUT" "$B/app.aligned.apk"
apksigner verify "$OUT"
rm -f "$OUT.idsig"
echo "готово: $OUT ($(du -k "$OUT" | cut -f1) КБ), sha256 $(sha256sum "$OUT" | cut -c1-16)…"
