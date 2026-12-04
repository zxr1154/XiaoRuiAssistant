#!/usr/bin/env python3
"""Drive the OTA UI on one CI emulator, stopping before system install confirmation."""

import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET


PACKAGE = "io.github.mangi.xiaorui.assistant"
MAIN_ACTIVITY = f"{PACKAGE}/io.github.mangi.eta.ui.MainActivity"
VERSION_CODE = "2026120401"
CANDIDATE_VERSION = "4.0.2-debug"
SETTINGS = "com.android.settings"
INSTALLERS = {"com.android.packageinstaller", "com.google.android.packageinstaller"}
DRAWER_LABELS = ("Conversation history", "会话历史", "對話記錄", "對話歷史", "会话记录")
SETTINGS_LABELS = ("Settings", "设置", "設定")
SETTINGS_TITLES = ("set up", "Settings", "设置", "設定", "LLM providers", "模型提供商", "模型供應商")
CHECK_UPDATE = ("Check for updates", "检查更新", "檢查更新")
UPDATE_AVAILABLE = ("Update available", "发现新版本", "發現新版本")
DOWNLOAD = ("Download and install", "下载并安装", "下載並安裝")
ALLOW_SOURCE = (
    "Allow from this source", "允许来自此来源的应用", "允许来自此来源", "允許來自此來源",
    "允許來自這個來源", "允許從這個來源", "允许从此来源安装", "允許從這個來源安裝",
)
APP_LABEL = ("XiaoRuiAssistant", "XiaoRui Assistant", "小瑞助手", "小瑞的助手")
INSTALL = ("Install", "Update", "Install update", "安装", "更新", "安裝", "升级", "升級")
CANCEL = ("Cancel", "取消")
WAIT_FOR_APP = ("Wait", "等待")


def adb_call(*args, timeout=35, check=True):
    result = subprocess.run(["adb", *args], capture_output=True, timeout=timeout)
    if check and result.returncode:
        raise RuntimeError(result.stderr.decode(errors="replace").strip() or f"adb {args[0]} failed")
    return result.stdout


class Device:
    def __init__(self, serial):
        self.serial = serial

    def adb(self, *args, **kwargs):
        return adb_call("-s", self.serial, *args, **kwargs)

    def shell(self, *args, **kwargs):
        return self.adb("shell", *args, **kwargs).decode(errors="replace")

    def ui(self):
        # dumps may fail while animations run. Remove the previous scratch XML first.
        scratch = "/data/local/tmp/xiaorui-ota-ui.xml"
        self.shell("rm", "-f", scratch)
        status = self.shell("uiautomator", "dump", scratch, timeout=18, check=False)
        if scratch not in status:
            return None, status.encode()
        output = self.adb("exec-out", "cat", scratch, check=False)
        start, end = output.find(b"<?xml"), output.find(b"</hierarchy>")
        if start == -1 or end == -1:
            return None, output
        xml = output[start:end + len(b"</hierarchy>")]
        try:
            return ET.fromstring(xml), xml
        except ET.ParseError:
            return None, output

    def tap(self, node):
        x0, y0, x1, y1 = bounds(node)
        if x1 <= x0 or y1 <= y0:
            raise RuntimeError("Refusing to tap a UI element with empty bounds")
        self.shell("input", "tap", str((x0 + x1) // 2), str((y0 + y1) // 2))

    def screenshot(self, path):
        png = self.adb("exec-out", "screencap", "-p")
        if not png.startswith(b"\x89PNG\r\n\x1a\n"):
            raise RuntimeError("ADB returned an invalid screen capture")
        path.write_bytes(png)


def normalize(text):
    return " ".join(text.replace("\u200e", "").replace("\u200f", "").split()).casefold()


def node_labels(node):
    return [normalize(node.get(key, "")) for key in ("text", "content-desc")]


def bounds(node):
    coordinates = re.findall(r"-?\d+", node.get("bounds", ""))
    return tuple(map(int, coordinates)) if len(coordinates) == 4 else (0, 0, 0, 0)


def visible(node):
    x0, y0, x1, y1 = bounds(node)
    return x1 > x0 and y1 > y0 and node.get("enabled", "true") == "true"


def find_node(tree, labels, packages=None, *, require_click=False):
    wanted = set(map(normalize, labels))
    parents = {child: parent for parent in tree.iter() for child in parent}
    for node in tree.iter("node"):
        if (packages and node.get("package") not in packages) or not visible(node):
            continue
        if not wanted.intersection(node_labels(node)):
            continue
        if not require_click:
            return node
        target = node
        while target is not None and target.get("package") == node.get("package"):
            if target.get("clickable") == "true" and visible(target):
                return target
            target = parents.get(target)
    return None


def wait_for_unresponsive_app(device, tree):
    notices = (label for node in tree.iter("node")
               if node.get("package") == "android" for label in node_labels(node))
    if not any(
        any(normalize(app) in notice for app in APP_LABEL) and
        any(marker in notice for marker in ("isn't responding", "is not responding", "未响应", "沒有回應"))
        for notice in notices
    ):
        return False
    wait = find_node(tree, WAIT_FOR_APP, {"android"}, require_click=True)
    if wait is None:
        return False
    print("Android reported that XiaoRuiAssistant was not responding; waiting for it to recover", flush=True)
    device.tap(wait)
    time.sleep(3)
    return True


def wait_for(device, description, predicate, timeout=45):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            tree, xml = device.ui()
        except subprocess.TimeoutExpired:
            continue
        if tree is not None:
            if wait_for_unresponsive_app(device, tree):
                continue
            found = predicate(tree)
            if found is not None:
                return found, xml
        time.sleep(0.7)
    raise RuntimeError(f"Timed out waiting for {description}")


def version_code(device):
    packages = device.shell("dumpsys", "package", PACKAGE)
    match = re.search(r"\bversionCode=(\d+)\b", packages)
    if not match:
        raise RuntimeError("Could not read XiaoRuiAssistant versionCode from package manager")
    return match.group(1)


def verify_old_version(device, evidence_path):
    actual = version_code(device)
    evidence_path.write_text(actual + "\n", encoding="utf-8")
    if actual != VERSION_CODE:
        raise RuntimeError(f"Expected installed 4.0.1 versionCode {VERSION_CODE}, found {actual}")


def open_settings(device):
    def home(tree):
        permission_deny = next((
            node for node in tree.iter("node")
            if node.get("resource-id", "").endswith(":id/permission_deny_button") and visible(node)
        ), None)
        if permission_deny is not None:
            # This test has no need for notifications or other startup permission prompts.
            device.tap(permission_deny)
            return None
        return find_node(tree, DRAWER_LABELS, {PACKAGE}, require_click=True)

    def drawer_settings(tree):
        return find_node(tree, SETTINGS_LABELS, {PACKAGE}, require_click=True)

    def drawer_or_settings(tree):
        settings = drawer_settings(tree)
        if settings is not None:
            return "settings", settings
        drawer = home(tree)
        return ("drawer", drawer) if drawer is not None else None

    for attempt in range(3):
        (screen, target), _ = wait_for(device, "XiaoRuiAssistant home or conversation drawer", drawer_or_settings, 75)
        if screen == "settings":
            settings = target
            break
        # Wait for the initial Android composition and transitions to settle before tapping.
        time.sleep(2)
        device.tap(target)
        try:
            settings, _ = wait_for(device, "Settings in the conversation drawer", drawer_settings, 30)
            break
        except RuntimeError:
            if attempt == 2:
                raise
    device.tap(settings)
    wait_for(device, "XiaoRuiAssistant settings page", lambda tree: find_node(tree, SETTINGS_TITLES, {PACKAGE}))


def open_update_check(device):
    width, height = map(int, re.findall(r"(\d+)x(\d+)", device.shell("wm", "size"))[-1])
    for _ in range(15):
        try:
            tree, _ = device.ui()
        except subprocess.TimeoutExpired:
            continue
        node = find_node(tree, CHECK_UPDATE, {PACKAGE}, require_click=True) if tree is not None else None
        if node is not None:
            device.tap(node)
            return
        # The About group is a row near the end of the Settings LazyColumn.
        device.shell("input", "swipe", str(width // 2), str(height * 8 // 10),
                     str(width // 2), str(height * 2 // 10), "360")
        time.sleep(0.3)
    raise RuntimeError("Check for updates was not reachable in the Settings About group")


def discovery(tree):
    if find_node(tree, UPDATE_AVAILABLE, {PACKAGE}) is None:
        return None
    version_shown = any(
        node.get("package") == PACKAGE and any(CANDIDATE_VERSION in value for value in node_labels(node))
        for node in tree.iter("node")
    )
    return find_node(tree, DOWNLOAD, {PACKAGE}, require_click=True) if version_shown else None


def source_toggle(tree):
    label = find_node(tree, ALLOW_SOURCE, {SETTINGS})
    if label is None:
        return None
    target = find_node(tree, ALLOW_SOURCE, {SETTINGS}, require_click=True)
    switches = [node for node in tree.iter("node") if node.get("package") == SETTINGS
                and (node.get("class", "").endswith("Switch") or node.get("resource-id", "").endswith("switch_widget"))
                and visible(node)]
    if label.get("checkable") == "true":
        switch = label
    elif target is not None and target.get("checkable") == "true":
        # Android 14 Settings exposes this switch as a checkable View around the label.
        switch = target
    elif len(switches) == 1:
        switch = switches[0]
    else:
        return None
    return switch, target if target is not None else switch


def allow_installation(device, evidence):
    (switch, target), xml = wait_for(device, "Android Settings Allow from this source", source_toggle, 120)
    if switch.get("checked") != "false":
        raise RuntimeError("Unknown-source installation was already enabled before exercising the permission UI")
    (evidence / "02-unknown-source-before.xml").write_bytes(xml)
    device.tap(target)

    def checked(tree):
        pair = source_toggle(tree)
        return pair if pair is not None and pair[0].get("checked") == "true" else None

    _, xml = wait_for(device, "the enabled unknown-source switch", checked)
    (evidence / "02-unknown-source-allowed.xml").write_bytes(xml)
    device.screenshot(evidence / "02-unknown-source-allowed.png")
    device.shell("input", "keyevent", "KEYCODE_BACK")


def installer_confirmation(tree):
    for installer in INSTALLERS:
        # Standard dialog buttons may carry the android: resource namespace, but belong to the installer window.
        ready = find_node(tree, INSTALL, {installer}, require_click=True)
        cancel = find_node(tree, CANCEL, {installer}, require_click=True)
        if ready is not None and cancel is not None:
            return installer
    return None


def verify_cached_apk(device, candidate, evidence):
    with candidate.open("rb") as source:
        expected = hashlib.file_digest(source, "sha256").hexdigest()
    folder = "cache/app_updates/verified"
    names = device.shell("run-as", PACKAGE, "ls", "-1", folder).splitlines()
    packages = [name for name in names if re.fullmatch(r"xiaorui-update-[a-zA-Z0-9_-]+\.apk", name)]
    if len(packages) != 1:
        raise RuntimeError(f"Expected one verified OTA APK in app cache, found {len(packages)}")
    checksum = device.shell("run-as", PACKAGE, "sha256sum", f"{folder}/{packages[0]}").split()[0]
    (evidence / "verified-apk-sha256.txt").write_text(f"fixture {expected}\ncache   {checksum}\n", encoding="utf-8")
    if checksum.casefold() != expected:
        raise RuntimeError("Cached, verified OTA APK SHA-256 differs from the signed fixture")


def choose_emulator():
    serial = os.environ.get("ANDROID_SERIAL", "")
    if not serial:
        devices = adb_call("devices").decode().splitlines()
        emulators = [line.split()[0] for line in devices if re.fullmatch(r"emulator-\d+\s+device", line.strip())]
        if len(emulators) != 1:
            raise RuntimeError("Expected exactly one online Android emulator")
        serial = emulators[0]
    if not re.fullmatch(r"emulator-\d+", serial):
        raise RuntimeError("The OTA UI test targets an emulator, not a physical ADB device")
    device = Device(serial)
    if device.shell("getprop", "sys.boot_completed").strip() != "1":
        raise RuntimeError(f"Android emulator {serial} is not finished booting")
    return device


def main():
    evidence = Path(os.environ["OTA_EVIDENCE_DIR"])
    evidence.mkdir(parents=True, exist_ok=True)
    current = Path(os.environ["OTA_CURRENT_APK"])
    candidate = os.environ.get("OTA_CANDIDATE_APK")
    published = os.environ.get("OTA_PUBLISHED_APK")
    device = None
    stages = []

    def stage(message):
        print(message, flush=True)
        stages.append(message)
        (evidence / "stages.json").write_text(json.dumps(stages, indent=2) + "\n", encoding="utf-8")

    try:
        device = choose_emulator()
        if published and Path(published).is_file():
            device.adb("install", "-r", str(Path(published).resolve()), timeout=180)
            verify_old_version(device, evidence / "version-published.txt")
            stage(f"Verified the published 4.0.1 APK installs with versionCode {VERSION_CODE}")
        device.adb("install", "-r", str(current.resolve(strict=True)), timeout=180)
        verify_old_version(device, evidence / "version-before.txt")
        stage(f"Installed fixture 4.0.1 with versionCode {VERSION_CODE} on {device.serial}")
        # Limit first-open UI latency on the disposable guest without changing the APK.
        compiled = device.shell("cmd", "package", "compile", "-m", "speed", "-f", PACKAGE,
                                timeout=150, check=False)
        (evidence / "device-compile.txt").write_text(compiled, encoding="utf-8")
        device.shell("input", "keyevent", "KEYCODE_WAKEUP", check=False)
        device.shell("wm", "dismiss-keyguard", check=False)
        launch = device.shell("am", "start", "-W", "-n", MAIN_ACTIVITY)
        (evidence / "launch.txt").write_text(launch, encoding="utf-8")
        open_settings(device)
        open_update_check(device)
        stage("Opened the app's Settings > About > Check for updates")

        download, xml = wait_for(device, f"the {CANDIDATE_VERSION} update dialog", discovery, 60)
        (evidence / "01-update-discovered.xml").write_bytes(xml)
        device.screenshot(evidence / "01-update-discovered.png")
        stage(f"Observed the {CANDIDATE_VERSION} update dialog and its Download and install button")
        device.tap(download)

        allow_installation(device, evidence)
        stage("Enabled Allow from this source in Android Settings and returned using Back")

        installer, xml = wait_for(device, "the system package installer confirmation dialog", installer_confirmation, 75)
        (evidence / "03-install-confirmation.xml").write_bytes(xml)
        device.screenshot(evidence / "03-install-confirmation.png")
        stage(f"Observed both confirmation and Cancel on the system package installer ({installer})")
        if candidate:
            verify_cached_apk(device, Path(candidate), evidence)
            stage("Verified that the app's cached APK SHA-256 matches the runner's signed candidate")
        verify_old_version(device, evidence / "version-after.txt")
        stage(f"Stopped at confirmation without tapping Install or Update; versionCode remains {VERSION_CODE}")
    except (RuntimeError, TimeoutError, OSError, subprocess.SubprocessError, ValueError) as error:
        stage(f"FAILED: {error}")
        if device is not None:
            try:
                _, xml = device.ui()
                (evidence / "failure-ui.xml").write_bytes(xml)
                device.screenshot(evidence / "failure.png")
            except (RuntimeError, OSError, subprocess.SubprocessError):
                pass
        raise
    finally:
        if device is not None:
            for name, args in (
                ("window.txt", ("shell", "dumpsys", "window")),
                ("activity.txt", ("shell", "dumpsys", "activity", "activities")),
                ("logcat.txt", ("logcat", "-d", "-t", "1200", "-v", "threadtime")),
                ("anr-events.txt", ("logcat", "-b", "events", "-d", "-s", "am_anr")),
            ):
                try:
                    (evidence / name).write_bytes(device.adb(*args, check=False))
                except (OSError, subprocess.SubprocessError):
                    pass


if __name__ == "__main__":
    try:
        main()
    except Exception as failure:
        print(f"OTA UI test failed: {failure}", file=sys.stderr)
        sys.exit(1)
