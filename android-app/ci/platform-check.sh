#!/usr/bin/env bash
set -euo pipefail
[[ ${GITHUB_ACTIONS:-} == true && ${RUNNER_OS:-} == Linux && ${ANDROID_API:-} =~ ^(34|35)$ ]] || exit 2
sdk="${ANDROID_HOME:?}/cmdline-tools/latest/bin"
image="system-images;android-${ANDROID_API};google_apis;x86_64"
emulator="$ANDROID_HOME/emulator/emulator"
emulator_log="${RUNNER_TEMP:?}/phase2-emulator.log"
emulator_pid=''
quota_key=data_sync_fgs_timeout_duration
quota_ms=10000
saved_quota=''
saved_sync=''
export PATH="$ANDROID_HOME/platform-tools:$PATH" ANDROID_SERIAL=emulator-5554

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

finish() {
  local status=$?
  trap - EXIT
  set +e
  if (( status != 0 )); then
    printf '::group::Diagnóstico del AVD API %s (salida %d)\n' "$ANDROID_API" "$status"
    if [[ -s $emulator_log ]]; then cat -- "$emulator_log"; else printf 'El emulador no escribió en %s.\n' "$emulator_log"; fi
    timeout --kill-after=2s 5s adb devices -l
    printf '::endgroup::\n'
  fi
  if [[ -n $saved_sync ]]; then
    if [[ $saved_quota == null ]]; then
      timeout 5s adb shell device_config delete activity_manager "$quota_key"
    else
      timeout 5s adb shell device_config put activity_manager "$quota_key" "$saved_quota"
    fi
    timeout 5s adb shell device_config set_sync_disabled_for_tests "$saved_sync"
  fi
  if [[ -n $emulator_pid ]]; then kill "$emulator_pid" 2>/dev/null; fi
  exit "$status"
}

wait_for_boot() {
  local budget=$1 deadline=$((SECONDS + $1)) next_notice=$SECONDS completed package
  while (( SECONDS < deadline )); do
    if ! kill -0 "$emulator_pid" 2>/dev/null; then
      local status=0
      wait "$emulator_pid" || status=$?
      emulator_pid=''
      printf '::error::El emulador terminó antes de completar el arranque (salida %d).\n' "$status" >&2
      if (( status == 0 )); then return 1; fi
      return "$status"
    fi
    if completed=$(timeout --kill-after=2s 5s adb -s "$ANDROID_SERIAL" shell getprop sys.boot_completed 2>/dev/null) &&
       [[ ${completed%$'\r'} == 1 ]] &&
       package=$(timeout --kill-after=2s 5s adb -s "$ANDROID_SERIAL" shell pm path android 2>/dev/null) &&
       [[ $package == package:* ]]; then
      printf '%s listo: arranque completo y gestor de paquetes disponible.\n' "$ANDROID_SERIAL"
      return 0
    fi
    if (( SECONDS >= next_notice )); then
      printf 'Esperando a %s: sys.boot_completed=%s.\n' "$ANDROID_SERIAL" "${completed:-sin respuesta}"
      next_notice=$((SECONDS + 30))
    fi
    sleep 2
  done
  printf '::error::%s no estuvo listo en %d segundos.\n' "$ANDROID_SERIAL" "$budget" >&2
  return 124
}

if ! command -v xmllint >/dev/null || ! command -v setfacl >/dev/null; then
  sudo -n apt-get update -qq
  sudo -n apt-get install -y --no-install-recommends acl libxml2-utils
fi
shopt -s globstar nullglob
check_suite BackupScannerTest 7 app/build/test-results/testDebugUnitTest/TEST-*.xml

if [[ ! -c /dev/kvm ]]; then printf '%s\n' '::error::El runner no ofrece el dispositivo /dev/kvm.' >&2; exit 1; fi
if [[ ! -r /dev/kvm || ! -w /dev/kvm ]]; then sudo -n setfacl -m "u:$(id -un):rw" /dev/kvm; fi
if [[ ! -r /dev/kvm || ! -w /dev/kvm ]]; then printf '%s\n' '::error::El runner no puede leer y escribir /dev/kvm.' >&2; exit 1; fi
export ANDROID_USER_HOME="$HOME/.android"
export ANDROID_AVD_HOME="$HOME/.android/avd"
mkdir -p -- "$ANDROID_AVD_HOME"
"$sdk/sdkmanager" platform-tools emulator "$image"
"$emulator" -accel-check
printf 'no\n' | "$sdk/avdmanager" create avd --name phase2 --package "$image" --device pixel_2
if [[ ! -f "$ANDROID_AVD_HOME/phase2.ini" ]]; then
  printf '::error::avdmanager no creó %s/phase2.ini; no se iniciará el emulador.\n' "$ANDROID_AVD_HOME" >&2
  exit 1
fi
trap finish EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
timeout --kill-after=2s 30s adb start-server
"$emulator" -avd phase2 -port 5554 -accel on -no-window -no-audio -no-boot-anim \
  -gpu swiftshader_indirect -no-snapshot-load -no-snapshot-save -partition-size 4096 > "$emulator_log" 2>&1 &
emulator_pid=$!
wait_for_boot 720
[[ $(adb shell getprop ro.boot.qemu | tr -d '\r') == 1 || $(adb shell getprop ro.kernel.qemu | tr -d '\r') == 1 ]]
[[ $(adb shell getprop ro.build.version.sdk | tr -d '\r') == "$ANDROID_API" ]]
installed=$(adb shell pm list packages com.whatsapp)
[[ -z $installed ]]
[[ $(adb shell getprop ro.debuggable | tr -d '\r') == 1 && $(adb shell am get-current-user | tr -d '\r') == 0 ]] || {
  printf '%s\n' '::error::El fixture requiere un AVD depurable con usuario principal 0.' >&2
  exit 1
}
wait_for_adb_uid() {
  local expected=$1 deadline=$((SECONDS + 30)) uid
  while (( SECONDS < deadline )); do
    if uid=$(timeout --kill-after=2s 5s adb shell id -u 2>/dev/null) && [[ ${uid%$'\r'} == "$expected" ]]; then return 0; fi
    sleep 1
  done
  printf '::error::ADB no recuperó la conexión con UID %s.\n' "$expected" >&2
  return 1
}
fixture=Android/media/com.whatsapp/WhatsApp/Databases
fixture_file="/data/media/0/$fixture/msgstore-fixture.db.crypt15"
adb root
wait_for_adb_uid 0
adb shell "test ! -e '/data/media/0/$fixture' && mkdir -p '/sdcard/$fixture'"
if [[ $ANDROID_API == 35 ]]; then
  adb shell "truncate -s 67108864 '$fixture_file'"
else
  adb shell "printf abc > '$fixture_file'"
fi
adb shell "chown media_rw:media_rw '$fixture_file' && chmod 0660 '$fixture_file'"
adb unroot
wait_for_adb_uid 2000

configure_data_sync_quota() {
  local mode effective='' deadline
  mode=$(adb shell device_config get_sync_disabled_for_tests | tr -d '\r')
  saved_quota=$(adb shell device_config get activity_manager "$quota_key" | tr -d '\r')
  if [[ ! $mode =~ ^(none|persistent|until_reboot)$ || ! $saved_quota =~ ^(null|[0-9]+)$ ]]; then
    printf '%s\n' '::error::No se pudieron leer los ajustes originales de DeviceConfig.' >&2
    return 1
  fi
  saved_sync=$mode
  adb shell device_config set_sync_disabled_for_tests persistent
  adb shell device_config put activity_manager "$quota_key" "$quota_ms"
  if [[ $(adb shell device_config get_sync_disabled_for_tests | tr -d '\r') != persistent ||
        $(adb shell device_config get activity_manager "$quota_key" | tr -d '\r') != "$quota_ms" ]]; then
    printf '%s\n' '::error::DeviceConfig no conservó la cuota dataSync o el bloqueo de sincronización.' >&2
    return 1
  fi
  deadline=$((SECONDS + 30))
  while (( SECONDS < deadline )); do
    if effective=$(timeout 6s adb shell dumpsys -t 4 activity settings | tr -d '\r' |
        awk -F= -v key="$quota_key" '$1 ~ "^[[:space:]]*" key "$" {print $2}') && [[ $effective == "$quota_ms" ]]; then
      printf 'API 35: ActivityManager aplica %s=%s ms.\n' "$quota_key" "$effective"
      return 0
    fi
    sleep 1
  done
  printf '::error::ActivityManager no aplicó %s=%s ms (observado: %s).\n' "$quota_key" "$quota_ms" "${effective:-ausente}" >&2
  return 1
}
if [[ $ANDROID_API == 35 ]]; then configure_data_sync_quota; fi
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
gradle :app:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.phase2Disposable=true --no-daemon --no-configuration-cache
device_reports=(app/build/outputs/androidTest-results/connected/debug/**/TEST-*.xml)
check_suite ClientDeviceTest 4 "${device_reports[@]}"
check_suite AndroidPlatformTest 1 "${device_reports[@]}"