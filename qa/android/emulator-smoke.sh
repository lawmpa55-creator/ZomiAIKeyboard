#!/usr/bin/env bash
set -euo pipefail
root="$(pwd)"
mkdir -p qa-evidence
exec > >(tee qa-evidence/setup.log) 2>&1
qa="$(mktemp -d)"
trap 'adb emu kill >/dev/null 2>&1 || true; rm -rf "$qa"' EXIT
# The runner installs the SDK under ANDROID_HOME but need not put its tools on PATH.
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/usr/local/lib/android/sdk}}"
tools_bin="$sdk/cmdline-tools/latest/bin"
if [[ ! -x "$tools_bin/sdkmanager" ]]; then
  shopt -s nullglob
  managers=("$sdk"/cmdline-tools/*/bin/sdkmanager "$sdk"/tools/bin/sdkmanager)
  for manager in "${managers[@]}"; do
    if [[ -x "$manager" ]]; then tools_bin="${manager%/*}"; break; fi
  done
fi
if [[ ! -x "$tools_bin/sdkmanager" ]]; then
  printf 'Android SDK command-line tools not found under %s\n' "$sdk" >&2
  exit 1
fi
export ANDROID_HOME="$sdk" ANDROID_SDK_ROOT="$sdk"
export PATH="$tools_bin:$sdk/platform-tools:$sdk/emulator:$PATH"
"$tools_bin/sdkmanager" --sdk_root="$sdk" 'platform-tools' 'emulator' 'platforms;android-35' 'build-tools;35.0.0' 'system-images;android-35;google_apis;x86_64'
echo no | "$tools_bin/avdmanager" create avd -f -n ZomiQA -k 'system-images;android-35;google_apis;x86_64'
sudo chmod a+rw /dev/kvm
sudo apt-get update -qq
sudo apt-get install -y -qq pulseaudio pulseaudio-utils
pulseaudio --start --exit-idle-time=-1
pactl load-module module-null-sink sink_name=zomi_qa
pactl set-default-source zomi_qa.monitor
export PULSE_SOURCE=zomi_qa.monitor
emulator -avd ZomiQA -no-window -no-boot-anim -no-snapshot -gpu swiftshader_indirect -allow-host-audio >qa-evidence/emulator.log 2>&1 &
timeout 180 adb wait-for-device
for attempt in $(seq 1 90); do
  if adb shell getprop sys.boot_completed 2>/dev/null | grep -q 1; then break; fi
  if [ "$attempt" -eq 90 ]; then echo "Android never finished booting"; exit 1; fi
  sleep 2
done
bt="$sdk/build-tools/35.0.0"
platform="$sdk/platforms/android-35/android.jar"
mkdir -p "$qa/classes" "$qa/dex"
javac --release 8 -cp "$platform" -d "$qa/classes" qa/android/Main.java
"$bt/d8" --min-api 23 --lib "$platform" --output "$qa/dex" "$qa/classes/com/zomiai/qatarget/Main.class"
"$bt/aapt2" link -I "$platform" --manifest qa/android/AndroidManifest.xml -o "$qa/raw.apk"
zip -j "$qa/raw.apk" "$qa/dex/classes.dex"
"$bt/zipalign" -f 4 "$qa/raw.apk" "$qa/aligned.apk"
keytool -genkeypair -keyalg RSA -keysize 2048 -validity 2 -alias qa -dname 'CN=Local Android QA' -keystore "$qa/local.jks" -storepass android -keypass android
"$bt/apksigner" sign --ks "$qa/local.jks" --ks-pass pass:android --out "$qa/qa.apk" "$qa/aligned.apk"
apk="$(find "$root/app/build/outputs/apk/debugNoMinify/" -name '*.apk' -print -quit)"
test -n "$apk"
adb install "$apk"
adb install "$qa/qa.apk"
adb shell pm grant com.zomiai.keyboard.debug android.permission.RECORD_AUDIO
adb shell settings put secure show_ime_with_hard_keyboard 1
adb shell wm dismiss-keyguard || true
svc="$(adb shell ime list -a -s | tr -d '\r' | grep '^com.zomiai.keyboard.debug/' | head -1)"
test -n "$svc"
adb shell ime enable "$svc"
adb shell ime set "$svc"
adb shell am start -n com.zomiai.qatarget/.Main
sleep 6
adb exec-out screencap -p >qa-evidence/keyboard.png
adb shell dumpsys input_method >qa-evidence/input-method.txt
grep -Fq "$svc" qa-evidence/input-method.txt
adb logcat -d -s AndroidRuntime >qa-evidence/app-crashes.txt
if grep -q 'Process: com.zomiai.keyboard.debug,' qa-evidence/app-crashes.txt; then exit 1; fi
printf '%s\n' 'Installed and opened for QA. Typing and Gemini mic insertion are separate release gates.' | tee qa-evidence/status.txt
