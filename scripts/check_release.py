#!/usr/bin/env python3
"""Checks the release builds for things that stores and TVs insist on. Run it after assembleRelease."""
import glob, os, re, struct, subprocess, sys, zipfile

tools = sorted(glob.glob(os.path.join(os.environ["ANDROID_HOME"], "build-tools", "*")), key=lambda p: [int(x) for x in re.findall(r"\d+", os.path.basename(p))])[-1]
failures = 0


def check(what, ok, detail=""):
    global failures
    failures += not ok
    print(("ok    " if ok else "FAIL  ") + what + (f" ({detail})" if detail else ""))


def run(tool, *args):
    return subprocess.run([os.path.join(tools, tool), *args], capture_output=True, text=True).stdout


def page_size(data):
    """The alignment that a native library was built for. Phones with 16 KB pages need at least 16384."""
    is64 = data[4] == 2
    offset, size, count = (struct.unpack_from("<Q", data, 32)[0], *struct.unpack_from("<HH", data, 54)) if is64 else (struct.unpack_from("<I", data, 28)[0], *struct.unpack_from("<HH", data, 42))
    aligns = []
    for i in range(count):
        at = offset + i * size
        if struct.unpack_from("<I", data, at)[0] == 1:  # PT_LOAD
            aligns.append(struct.unpack_from("<Q", data, at + 48)[0] if is64 else struct.unpack_from("<I", data, at + 28)[0])
    return min(aligns)


for app, package in (("tv", "com.videomirror.tv"), ("phone", "com.videomirror.remote")):
    apk = next(p for p in glob.glob(f"{app}/build/outputs/apk/release/*.apk"))
    badging = run("aapt2", "dump", "badging", apk)
    permissions = set(re.findall(r"uses-permission: name='([^']+)'", badging))
    print(f"\n{app}: {os.path.getsize(apk) / 1e6:.1f} MB")
    check("package name", f"name='{package}'" in badging)
    check("runs from Android 7", "minSdkVersion:'24'" in badging or "sdkVersion:'24'" in badging)
    check("targets Android 16", "targetSdkVersion:'36'" in badging)
    names = zipfile.ZipFile(apk).namelist()
    abis = {n.split("/")[1] for n in names if n.startswith("lib/")}
    check("32 and 64 bit", abis == {"arm64-v8a", "armeabi-v7a"}, ", ".join(sorted(abis)))
    with zipfile.ZipFile(apk) as z:
        for n in names:
            if n.startswith("lib/arm64-v8a/"):
                check(f"16 KB pages: {os.path.basename(n)}", page_size(z.read(n)) >= 16384)
    camera, mic = "android.permission.CAMERA", "android.permission.RECORD_AUDIO"
    if app == "tv":
        check("shows up on TV home screens", "leanback-launchable-activity" in badging)
        check("has a banner", re.search(r"banner='[^']+'", badging) is not None)
        check("doesn't ask for a camera or microphone", not permissions & {camera, mic})
        check("doesn't need a touchscreen", "uses-feature-not-required: name='android.hardware.touchscreen'" in badging)
    else:
        check("asks for the camera and microphone", {camera, mic} <= permissions)
        check("isn't limited to TVs", "android.software.leanback" not in badging)
    odd = {p for p in permissions if p.split(".")[-1] not in ("INTERNET", "ACCESS_NETWORK_STATE", "ACCESS_WIFI_STATE", "CHANGE_WIFI_MULTICAST_STATE", "WAKE_LOCK", "CAMERA", "RECORD_AUDIO", "DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")}
    check("no unexpected permissions", not odd, ", ".join(sorted(odd)))

sys.exit(1 if failures else 0)
