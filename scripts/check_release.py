#!/usr/bin/env python3
"""Checks the release builds for things that stores and TVs insist on, and the install files in apk/.
Run it after assembleRelease."""
import glob, os, re, struct, subprocess, sys, zipfile

APPS = (("tv", "com.videomirror.tv"), ("phone", "com.videomirror.remote"))
# Belongs to VideoMirror's signing key. TVs and phones refuse updates that are signed with another one.
CERTIFICATE = "f9fd3c0b312abe2856221407a7aadce84725741131bcdc33b798051b06b3e65a"

tools = sorted(glob.glob(os.path.join(os.environ["ANDROID_HOME"], "build-tools", "*")), key=lambda p: [int(x) for x in re.findall(r"\d+", os.path.basename(p))])[-1]
failures = 0


def check(what, ok, detail=""):
    global failures
    failures += not ok
    print(("ok    " if ok else "FAIL  ") + what + (f" ({detail})" if detail else ""))


def run(tool, *args):
    return subprocess.run([os.path.join(tools, tool), *args], capture_output=True, text=True).stdout


def certificate(apk):
    """The SHA-256 of the certificate that an app is signed with, or None if the signature is missing or wrong."""
    r = subprocess.run([os.path.join(tools, "apksigner"), "verify", "--print-certs", "--min-sdk-version", "24", apk], capture_output=True, text=True)
    found = re.search(r"certificate SHA-256 digest: ([0-9a-f]{64})", r.stdout)
    return found.group(1) if r.returncode == 0 and found else None


def contents(apk):
    with zipfile.ZipFile(apk) as z:
        # Names the commit it was built from, so it's different every time.
        return {i.filename: i.CRC for i in z.infolist() if i.filename != "META-INF/version-control-info.textproto"}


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


for app, package in APPS:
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
    if not apk.endswith("-unsigned.apk"):
        check("signed with VideoMirror's key", certificate(apk) == CERTIFICATE)

    # What people download. It only changes with a release, so it may be older than this code.
    file = f"apk/videomirror-{app}.apk"
    print(f"\n{file}: {os.path.getsize(file) / 1e6:.1f} MB")
    badging = run("aapt2", "dump", "badging", file)
    check("package name", f"name='{package}'" in badging)
    check("signed with VideoMirror's key", certificate(file) == CERTIFICATE)
    ours, theirs = contents(apk), contents(file)
    different = sorted(n for n in ours.keys() | theirs.keys() if ours.get(n) != theirs.get(n))
    version = re.search(r"versionName='([^']+)'", badging)
    print(f"      version {version and version.group(1)}, " + (f"differs from this build in {len(different)} files, such as {', '.join(different[:4])}" if different else "the same as this build"))

sys.exit(1 if failures else 0)
