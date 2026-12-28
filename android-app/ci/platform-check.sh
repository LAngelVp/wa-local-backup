#!/usr/bin/env bash
set -euo pipefail
[[ ${GITHUB_ACTIONS:-} == true && ${RUNNER_OS:-} == Linux && ${ANDROID_API:-} =~ ^(34|35)$ ]] || exit 2
sdk="${ANDROID_HOME:?}/cmdline-tools/latest/bin"
image="system-images;android-${ANDROID_API};google_apis;x86_64"
export PATH="$ANDROID_HOME/platform-tools:$PATH" ANDROID_SERIAL=emulator-5554
if [[ ! -r /dev/kvm || ! -w /dev/kvm ]]; then sudo -n setfacl -m "u:$(id -un):rw" /dev/kvm; fi
if ! command -v xmllint >/dev/null; then
  sudo -n apt-get update -qq
  sudo -n apt-get install -y --no-install-recommends libxml2-utils
fi
"$sdk/sdkmanager" 'platforms;android-35' 'build-tools;34.0.0' platform-tools emulator "$image"
printf 'no\n' | "$sdk/avdmanager" create avd --name phase2 --package "$image" --device pixel_2
"$ANDROID_HOME/emulator/emulator" -avd phase2 -port 5554 -accel on -no-window -gpu swiftshader -no-snapshot -no-audio -no-boot-anim -partition-size 4096 > "$RUNNER_TEMP/phase2-emulator.log" 2>&1 &
emulator_pid=$!
trap 'kill "$emulator_pid" 2>/dev/null || true' EXIT
timeout 180 adb wait-for-device
boot_deadline=$((SECONDS + 360))
until [[ $(adb shell getprop sys.boot_completed | tr -d '\r') == 1 ]]; do
  (( SECONDS < boot_deadline )) && kill -0 "$emulator_pid" || exit 1
  sleep 2
done
[[ $(adb shell getprop ro.boot.qemu | tr -d '\r') == 1 || $(adb shell getprop ro.kernel.qemu | tr -d '\r') == 1 ]]
[[ $(adb shell getprop ro.build.version.sdk | tr -d '\r') == "$ANDROID_API" ]]
installed=$(adb shell pm list packages com.whatsapp)
[[ -z $installed ]]
fixture=/sdcard/Android/media/com.whatsapp/WhatsApp/Databases
adb shell "test ! -e '$fixture' && mkdir -p '$fixture'"
if [[ $ANDROID_API == 35 ]]; then
  adb shell "truncate -s 805306368 '$fixture/msgstore-fixture.db.crypt15'"
  adb shell device_config put activity_manager data_sync_fgs_timeout_duration 1500
  [[ $(adb shell device_config get activity_manager data_sync_fgs_timeout_duration | tr -d '\r') == 1500 ]]
else
  adb shell "printf abc > '$fixture/msgstore-fixture.db.crypt15'"
fi
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
gradle :app:testDebugUnitTest :app:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.phase2Disposable=true --no-daemon --no-configuration-cache
check_suite() {
  local suite=$1 expected=$2 report selector total=0 passed=0
  shift 2
  selector="//testcase[@classname='dev.appmovilback.backup.$suite']"
  for report in "$@"; do
    local count successes
    count=$(xmllint --nonet --xpath "count($selector)" "$report")
    successes=$(xmllint --nonet --xpath "count($selector[not(failure or error or skipped)])" "$report")
    total=$((total + count)); passed=$((passed + successes))
  done
  if (( total != expected || passed != expected )); then
    printf 'Evidencia incompleta de %s: %d correctas de %d esperadas.\n' "$suite" "$passed" "$expected" >&2
    return 1
  fi
  printf '%s: %d pruebas correctas.\n' "$suite" "$passed"
}
shopt -s globstar nullglob
device_reports=(app/build/outputs/androidTest-results/connected/debug/**/TEST-*.xml)
check_suite BackupScannerTest 7 app/build/test-results/testDebugUnitTest/TEST-*.xml
check_suite ClientDeviceTest 4 "${device_reports[@]}"
check_suite AndroidPlatformTest 1 "${device_reports[@]}"