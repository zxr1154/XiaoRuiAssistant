#!/usr/bin/env bash
set -euo pipefail

test_dir=.github/ota-e2e
update_dir=app/src/main/kotlin/io/github/mangi/eta/data/update
transport_path=$update_dir/OtaEmulatorHttpFixture.kt
certificate=d1eac42aa52ea61f364542b9f8207775aad0a6b44aa50f8e281086fdbcddd77d
published_sha=68b8dbbbd2d4e77003e640785ba129bbbc5aa69e07ad9438a9002b2aeb443191
published_url=https://github.com/zxr1154/XiaoRuiAssistant/releases/download/4.0.1-debug/XiaoRuiAssistant-v4.0.1-debug-336bac6.apk

restore_build_sources() {
  cp -- "$original/build.gradle.kts" app/build.gradle.kts
  cp -- "$original/AppUpdateChecker.kt" "$update_dir/AppUpdateChecker.kt"
  cp -- "$original/AppUpdateInstaller.kt" "$update_dir/AppUpdateInstaller.kt"
  rm -f -- "$transport_path"
}

verify_apk() {
  local apk=$1 version=$2 code=$3 badging signature
  badging=$("$build_tools/aapt2" dump badging "$apk")
  grep -Fq "name='io.github.mangi.xiaorui.assistant' versionCode='$code' versionName='$version'" <<<"$badging"
  grep -Fq "native-code: 'arm64-v8a'" <<<"$badging"
  signature=$("$build_tools/apksigner" verify --print-certs --verbose "$apk")
  grep -Fq 'Verified using v2 scheme (APK Signature Scheme v2): true' <<<"$signature"
  grep -Fq "certificate SHA-256 digest: $certificate" <<<"$signature"
  grep -E '^(package:|native-code:)' <<<"$badging"
  grep -F "certificate SHA-256 digest: $certificate" <<<"$signature"
  sha256sum "$apk"
}

build_apks() {
  mkdir -p -- "$OTA_EVIDENCE_DIR"
  test ! -e "$transport_path"
  git diff --quiet HEAD
  original=$(mktemp -d -- "$RUNNER_TEMP/ota-source.XXXXXX")
  cp -- app/build.gradle.kts "$update_dir/AppUpdateChecker.kt" "$update_dir/AppUpdateInstaller.kt" "$original/"
  trap restore_build_sources EXIT

  # Compile the update payload before introducing any test-only transport.
  python3 - <<'PY'
from pathlib import Path

path = Path("app/build.gradle.kts")
source = path.read_text()
for old, new in (
    ("        versionCode = 2026120401\n", "        versionCode = 2026120402\n"),
    ('        versionName = "4.0.1"\n', '        versionName = "4.0.2"\n'),
):
    if source.count(old) != 1:
        raise SystemExit(f"Expected one shipping version declaration: {old.strip()}")
    source = source.replace(old, new)
path.write_text(source)
PY
  [[ $(git diff --name-only HEAD) == app/build.gradle.kts ]]
  bash ./gradlew --no-configuration-cache :app:assembleDebug
  cp -- app/build/outputs/apk/debug/XiaoRuiAssistant-v4.0.2-debug.apk "$OTA_CANDIDATE_APK"

  # The installed test build keeps the original metadata and all OTA/UI code.
  cp -- "$original/build.gradle.kts" app/build.gradle.kts
  cp -- "$test_dir/FixtureTransport.kt" "$transport_path"
  python3 - <<'PY'
from pathlib import Path

root = Path("app/src/main/kotlin/io/github/mangi/eta/data/update")
needle = "    private val client = OkHttpClient.Builder()\n"
for name in ("AppUpdateChecker.kt", "AppUpdateInstaller.kt"):
    path = root / name
    source = path.read_text()
    if source.count(needle) != 1:
        raise SystemExit(f"Expected one OkHttp client in {path}")
    path.write_text(source.replace(needle, needle + "        .addInterceptor(OtaEmulatorHttpFixture)\n"))
PY
  bash ./gradlew --no-configuration-cache :app:assembleDebug
  cp -- app/build/outputs/apk/debug/XiaoRuiAssistant-v4.0.1-debug.apk "$OTA_CURRENT_APK"

  build_tools=
  local directory
  while IFS= read -r directory; do
    if [[ -x "$directory/aapt2" && -x "$directory/apksigner" ]]; then
      build_tools=$directory
    fi
  done < <(printf '%s\n' "$ANDROID_HOME"/build-tools/* | sort -V)
  if [[ -z $build_tools ]]; then
    printf '%s\n' 'Android build tools with aapt2 and apksigner were not found.' >&2
    return 1
  fi
  {
    verify_apk "$OTA_CANDIDATE_APK" 4.0.2-debug 2026120402
    verify_apk "$OTA_CURRENT_APK" 4.0.1-debug 2026120401

    if curl --fail --silent --show-error --location --proto '=https' --proto-redir '=https' \
        --retry 2 --connect-timeout 15 --max-time 90 --output "$OTA_PUBLISHED_APK" "$published_url"; then
      printf '%s  %s\n' "$published_sha" "$OTA_PUBLISHED_APK" | sha256sum --check
      verify_apk "$OTA_PUBLISHED_APK" 4.0.1-debug+336bac6 2026120401
    else
      rm -f -- "$OTA_PUBLISHED_APK"
      printf '%s\n' 'Published APK was unavailable for the optional baseline check.'
    fi
  } | tee "$OTA_EVIDENCE_DIR/apk-verification.txt"
}

stop_fixture() {
  kill "$fixture_pid" 2>/dev/null || true
  wait "$fixture_pid" 2>/dev/null || true
}

run_emulator_test() {
  mkdir -p -- "$OTA_EVIDENCE_DIR"
  node "$test_dir/server.cjs" "$OTA_CANDIDATE_APK" >"$OTA_EVIDENCE_DIR/fixture.log" 2>&1 &
  fixture_pid=$!
  trap stop_fixture EXIT

  local url='http://127.0.0.1:17751/repos/zxr1154/XiaoRuiAssistant/releases?per_page=100&page=1'
  local header='X-Xiaorui-Ota-Host: api.github.com'
  for attempt in {1..15}; do
    if curl --fail --silent --max-time 2 --header "$header" "$url" >"$OTA_EVIDENCE_DIR/fixture-metadata.json"; then
      break
    fi
    sleep 1
  done
  test -s "$OTA_EVIDENCE_DIR/fixture-metadata.json"

  local abi
  abi=$(adb shell getprop ro.product.cpu.abilist | tr -d '\r')
  printf 'Android ABI list: %s\n' "$abi" | tee "$OTA_EVIDENCE_DIR/emulator.txt"
  grep -Eq '(^|,)arm64-v8a(,|$)' <<<"$abi"
  adb shell input keyevent KEYCODE_WAKEUP
  adb shell wm dismiss-keyguard
  python3 "$test_dir/android-ui.py" 2>&1 | tee "$OTA_EVIDENCE_DIR/android-ui.log"
}

case "${1:-}" in
  build) build_apks ;;
  run) run_emulator_test ;;
  *) printf '%s\n' 'Usage: prepare-and-build.sh {build|run}' >&2; exit 2 ;;
esac
