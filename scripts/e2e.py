#!/usr/bin/env python3
"""Drives the real TV app and the real phone app on one emulator, the way people would.

    python3 scripts/e2e.py <tv-debug.apk> <phone-debug.apk> <output folder> [<tv-releaseTest.apk> <phone-releaseTest.apk>]
    python3 scripts/e2e.py --tv <tv-releaseTest.apk> <output folder>
    python3 scripts/e2e.py --streaming <rtc-debug-androidTest.apk>

Checks each step on the screen and saves screenshots. Needs adb and a running emulator.
The second part of the first form, with the release builds, needs Android 11 or later.
The second form is for a TV emulator, and uses nothing but the buttons of a TV remote.
The third form runs the streaming tests. On your own device, ./gradlew :rtc:connectedDebugAndroidTest does the same.
"""
import pathlib, re, struct, subprocess, sys, time
import xml.etree.ElementTree as ET

TV, PHONE = "com.videomirror.tv", "com.videomirror.remote"
CODE = "BCDF"
ON_TV = sys.argv[1] == "--tv"
ONLY_STREAMING = sys.argv[1] == "--streaming"
out = pathlib.Path("." if ONLY_STREAMING else sys.argv[3]); out.mkdir(parents=True, exist_ok=True)
started = time.time()


def log(text):
    print(f"[{time.time() - started:6.1f}s] {text}", flush=True)


def adb(*args, check=True, binary=False, timeout=120):
    r = subprocess.run(["adb", *args], capture_output=True, timeout=timeout)
    if check and r.returncode != 0:
        raise RuntimeError(f"adb {' '.join(args)}: {r.stderr.decode()[:500]}")
    return r.stdout if binary else r.stdout.decode(errors="replace")


def install(*args):
    """Now and then a test device hangs here, and works on the next try."""
    for again in (True, True, False):
        try:
            # Copying the file first takes longer, but old Androids hang less often that way.
            return adb("install", "--no-streaming", "-t", *args, timeout=120)
        except subprocess.TimeoutExpired:
            if not again:
                raise
            log("the device hangs while installing, trying again")
            adb("reconnect", "device", check=False, timeout=30)
            adb("wait-for-device", timeout=60)


def sh(command, **kw):
    return adb("shell", command, **kw)


API = int(sh("getprop ro.build.version.sdk"))


def wait_for_wifi():
    """The picture never goes over mobile data, so nothing works until the test device is on its simulated Wi-Fi."""
    for _ in range(4):
        end = time.time() + 45
        while time.time() < end:
            # Older and newer Androids word it differently.
            if re.search(r"ni\{(\[type: )?(WIFI|ETHERNET)[^{}]*?\bCONNECTED", sh("dumpsys connectivity", check=False)):
                log("ok: Wi-Fi")
                return
            time.sleep(1)
        log("no Wi-Fi yet, so switching it off and on")
        sh("svc wifi disable")
        time.sleep(3)
        sh("svc wifi enable")
    log(sh("ip addr; dumpsys connectivity | head -40", check=False))
    sys.exit("the test device doesn't get onto its Wi-Fi")


class Node:
    def __init__(self, e, display):
        self.text, self.desc = e.get("text", ""), e.get("content-desc", "")
        self.id, self.display = e.get("resource-id", "").split("/")[-1], display
        l, t, r, b = map(int, re.findall(r"-?\d+", e.get("bounds", "[0,0][0,0]")))
        self.x, self.y = (l + r) // 2, (t + b) // 2

    def __repr__(self):
        return f"{self.id}:{self.text or self.desc!r}"


def screen(display=None):
    """Everything on the screen now. With a second screen, 0 is the main one and anything else the second."""
    flags = "--windows --compressed" if display == 0 else "--compressed"
    sh("rm -f /sdcard/ui.xml", check=False)
    sh(f"uiautomator dump {flags} /sdcard/ui.xml", check=False)
    text = sh("cat /sdcard/ui.xml", check=False)
    try:
        root = ET.fromstring(text[text.index("<"):])
    except (ValueError, ET.ParseError):
        return []
    if display == 0:
        return [Node(e, 0) for d in root.iter("display") if d.get("id") == "0" for e in d.iter("node")]
    # Android lists no windows for simulated screens, but it does show the active window wherever that is.
    return [Node(e, display or 0) for e in root.iter("node")]


def find(nodes, text=None, id=None):
    for n in nodes:
        if (id is None or n.id == id) and (text is None or text in n.text or text in n.desc):
            return n
    return None


def wait(text=None, id=None, seconds=40, display=None, gone=False, active=False):
    what = f"{'no ' if gone else ''}{text or id}"
    end = time.time() + seconds
    nodes = []
    if display and not active:
        sh(f"input -d {display} tap 270 330")  # An empty spot, to make this screen the active one.
    while time.time() < end:
        nodes = screen(display)
        n = find(nodes, text, id)
        if nodes and (n is None) == gone:
            log(f"ok: {what}")
            return n
        time.sleep(0.4)
    shot("failed")
    raise AssertionError(f"never saw {what}. On the screen: {nodes}")


def until(what, test, seconds=20):
    end = time.time() + seconds
    while time.time() < end:
        if test():
            log(f"ok: {what}")
            return
        time.sleep(0.4)
    shot("failed")
    raise AssertionError(f"never: {what}")


def tap(n):
    sh(f"input {'-d %d ' % n.display if n.display else ''}tap {n.x} {n.y}")


def shot(name):
    (out / f"{name}.png").write_bytes(adb("exec-out", "screencap", "-p", binary=True))


def heard(line, since, seconds=40):
    """Waits for a line in the app's log."""
    end = time.time() + seconds
    while time.time() < end:
        if line in sh(f"logcat -d -s VideoMirror:I -T '{since}'", check=False):
            log(f"ok: log says {line!r}")
            return
        time.sleep(0.4)
    shot("failed")
    raise AssertionError(f"log never said {line!r}")


def now():
    return sh("date +'%m-%d %H:%M:%S.000'").strip()


def name_device(name):
    """Both apps introduce themselves with the device's name, and read it when they start."""
    subprocess.run(["adb", "shell", f"settings put global device_name \"{name}\""], check=True)


def press(key):
    """Presses a button on the TV remote."""
    if sh("settings get global overlay_display_devices").strip() not in ("null", ""):
        sh("input -d 0 tap 960 20")  # Keys only reach the screen that was touched last.
        time.sleep(1)
    sh(f"input -d 0 keyevent {key}")


def look():
    """The colors of the TV's picture, on a coarse grid around its middle. Leaves out the top, where the second screen is."""
    raw = adb("exec-out", "screencap", binary=True)
    width, height = struct.unpack_from("<II", raw)
    pixels = len(raw) - width * height * 4
    sh("uiautomator dump --windows /sdcard/video.xml", check=False)
    video = next(Node(e, 0) for e in ET.fromstring(sh("cat /sdcard/video.xml")).iter("node") if e.get("resource-id", "").endswith("id/video"))
    return {(x, y): tuple(raw[pixels + (y * width + video.x + x) * 4:][:3]) for x in range(-720, 721, 40) for y in range(height // 2, height * 9 // 10, 40)}


def difference(a, b):
    return sum(abs(p - q) for k in a for p, q in zip(a[k], b[k])) / len(a) / 3


def start_tv(extra=""):
    sh(f"am start -W -n {TV}/.TestTvActivity --es code {CODE} {extra}")


def front():
    """Which camera the phone app used last. Only debug builds let anyone look."""
    return 'name="front" value="true"' in sh(f"run-as {PHONE} cat shared_prefs/camera.xml", check=False)


def allow():
    """Says yes to Android's question about the camera or the microphone."""
    tap(wait(id="permission_allow_foreground_only_button" if API >= 30 else "permission_allow_button"))


def listening():
    """Whether the phone app is using the microphone right now."""
    said = sh(f"cmd appops get {PHONE} RECORD_AUDIO", check=False).strip()
    if "(running)" in said:
        return True
    # Older Androids don't say that, but give two spans, such as +1m5s20ms. While it's in use, both count from
    # the start. Afterwards, one is the time since the end and the other how long it was in use.
    unit = {"d": 86_400_000, "h": 3_600_000, "m": 60_000, "s": 1_000, "ms": 1}
    ms = {what: sum(int(n) * unit[u] for n, u in re.findall(r"(\d+)(ms|[dhms])", span)) for what, span in re.findall(r"\b(time|duration)=\+?(\w+)", said)}
    return "time" in ms and "duration" in ms and abs(ms["time"] - ms["duration"]) < 50


def microphone(on, when=""):
    # Android 7 doesn't say how long the microphone is in use. There, only the streaming tests check it.
    if API >= 28:
        until(f"the microphone is {'on' if on else 'off'}{when}", lambda: listening() == on)


def awake():
    """Whether an app keeps the screen on."""
    return "SCREEN_BRIGHT_WAKE_LOCK" in sh("dumpsys power")


def touchscreen():
    """The input device behind the main screen, for gestures that need more than one finger."""
    found = {}
    for device in sh("su 0 getevent -pl").split("add device ")[1:]:
        path, name = re.search(r"/dev/input/\S+", device), re.search(r'name:\s+"(.*)"', device)
        reach = re.search(r"ABS_MT_POSITION_Y.*max (\d+)", device)
        if path and reach:
            found[name.group(1) if name else ""] = (path.group(0), int(reach.group(1)))
    assert found, "no touchscreen"
    # Newer emulators have one for every screen they could have.
    return found.get("virtio_input_multi_touch_1") or next(iter(found.values()))


def spread():
    """Two fingers that move apart, around the middle of the screen."""
    path, reach = touchscreen()
    middle, near, step = reach // 2, reach * 21 // 1000, reach * 10 // 1000
    # As a touchscreen reports it: slot 47, finger 57, pressure 58, position 53 and 54, "that's all for now" 0.
    script = f"""
e() {{ sendevent {path} $1 $2 $3; }}
e 3 47 0; e 3 57 101; e 3 58 1024; e 3 53 {middle}; e 3 54 {middle - near}
e 3 47 1; e 3 57 102; e 3 58 1024; e 3 53 {middle}; e 3 54 {middle + near}
e 1 330 1; e 0 0 0
i=0
while [ $i -lt 14 ]; do
  i=$((i+1))
  e 3 47 0; e 3 54 $(({middle - near}-i*{step})); e 3 47 1; e 3 54 $(({middle + near}+i*{step})); e 0 0 0
done
e 3 47 0; e 3 57 4294967295; e 3 47 1; e 3 57 4294967295; e 1 330 0; e 0 0 0
"""
    file = out / "spread.sh"
    file.write_text(script)
    adb("push", str(file), "/data/local/tmp/spread.sh")
    sh("su 0 sh /data/local/tmp/spread.sh")


def zoom_in_and_out():
    spread()
    try:
        zoom = wait(id="zoom", seconds=15)
    except AssertionError:
        log(f"touchscreen: {touchscreen()}")
        log(sh(f"dumpsys gfxinfo {PHONE} | head -30", check=False))
        raise
    assert float(zoom.text.rstrip("×")) > 1.05, f"zoomed only {zoom.text}"
    log(f"zoomed {zoom.text}")
    shot("phone-zoomed")
    tap(zoom)
    wait(id="zoom", gone=True)


def wall(up):
    """Lets the two apps find each other and talk, but blocks picture and sound, as some guest networks do."""
    change = "-I" if up else "-D"
    # Each rule goes above the one before it.
    for rule in ("-j DROP", *(f"-p {p} --{side} 8772 -j ACCEPT" for p in ("tcp", "udp") for side in ("sport", "dport"))):
        sh(f"su 0 iptables {change} INPUT -i lo ! -s 127.0.0.1 {rule}")
    sh(f"su 0 ip6tables {change} INPUT -i lo -j DROP")


def size(density):
    sh("wm size 1080x1920")
    sh(f"wm density {density}")
    time.sleep(2)


def phone_side():
    """The phone app on the main screen, with the TV app running behind it."""
    log("--- phone app")
    size(320)
    name_device("Living room TV")
    start_tv("--ez stay true")
    wait(id="code")
    address = re.search(r"\d+\.\d+\.\d+\.\d+", wait(id="address").text).group(0)
    time.sleep(1)
    name_device("Ana's phone")
    shot("tv-1-lobby")

    size(440)
    sh(f"am start -W -n {PHONE}/com.videomirror.phone.HomeActivity")
    wait(text="Tap to connect with the code")
    shot("phone-1-home")

    log("look around")
    tap(wait(id="about"))
    wait(text="Your camera stays at home")
    shot("phone-about")
    sh("input keyevent BACK")
    tap(wait(id="scan"))
    tap(wait(id="permission_deny_button"))
    wait(text="VM Camera needs the camera")
    shot("phone-scan-refused")
    sh("input keyevent BACK")

    log("pair, and allow the camera this time")
    tap(wait(text="Tap to connect with the code"))
    wait(text="Code for")
    time.sleep(1)
    shot("phone-2-code")
    sh("input text XXXX")
    wait(text="not the code")
    shot("phone-3-wrong-code")
    sh(f"input text {CODE}")
    allow()
    wait(text="Connected", id="status")
    wait(text="Only you can see this")
    time.sleep(2)
    shot("phone-4-ready")

    t = now()
    tap(wait(id="start"))
    wait(text="Send the sound too?")
    shot("phone-sound")
    tap(wait(text="With sound"))
    allow()
    wait(text="On the TV now")
    heard("picture is upright", t)
    shot("phone-5-live")
    assert awake(), "the screen must stay on while the camera is on"
    # It was allowed only after the phone had connected, as it is for everyone the first time.
    microphone(True)

    log("switch camera, there and back")
    for back in (True, False):
        tap(wait(id="flip"))
        until(f"{'back' if back else 'front'} camera", lambda: front() != back)
        wait(text="On the TV now")

    log("zoom with two fingers, and back with a tap")
    zoom_in_and_out()
    # Older Androids take too long between two taps to make it a double tap.
    if API >= 33:
        sh("input tap 540 800; sleep 0.05; input tap 540 800")
        until("back camera, by double tap", lambda: not front())
        zoom_in_and_out()

    log("sound off and on")
    tap(wait(id="sound"))
    wait(text="Turn sound on")
    microphone(False)
    tap(wait(id="sound"))
    wait(text="Turn sound off")
    microphone(True)

    log("picture settings")
    tap(wait(id="more"))
    wait(text="Mirror the selfie camera")
    time.sleep(1)
    shot("phone-6-settings")
    sh("input keyevent BACK")

    log("sideways and back")
    t = now()
    adb("emu", "rotate", check=False)
    heard("picture is wide", t)
    time.sleep(2)
    wait(text="On the TV now")
    shot("phone-7-sideways")
    for _ in range(3):
        t = now()
        adb("emu", "rotate", check=False)
        time.sleep(2)
    heard("picture is upright", t)

    log("leave the app and come back")
    t = now()
    sh("input keyevent HOME")
    microphone(False, " while the app is away")
    time.sleep(3)
    sh(f"am start -n {PHONE}/com.videomirror.phone.HomeActivity")
    wait(text="On the TV now")
    heard("picture", t)
    microphone(True, " again")

    log("stop, close, and connect again without a code")
    tap(wait(id="start"))
    wait(text="Only you can see this")
    microphone(False)
    t = now()
    tap(wait(id="close"))
    heard("seat empty", t)
    wait(text="Ready to connect")
    until("the screen may switch off again", lambda: not awake())
    shot("phone-8-paired")
    tap(wait(id="scan"))
    wait(text="Point the camera at the QR code")
    time.sleep(3)
    shot("phone-scan")
    sh("input keyevent BACK")
    tap(wait(text="Ready to connect"))
    wait(text="Connected", id="status")
    time.sleep(2)
    assert not listening(), "the microphone must stay off until Start"

    log("connect by typing the address, with large text")
    tap(wait(id="close"))
    sh("settings put system font_scale 1.5")
    wait(text="Ready to connect")
    time.sleep(1)
    shot("phone-large-home")
    tap(wait(id="type_address"))
    wait(id="address")
    sh("input text 10.0")
    tap(wait(id="button1"))
    wait(text="four numbers with dots")
    assert find(screen(), id="address"), "the field must stay in view above the keyboard"
    shot("phone-large-address")
    sh("input keyevent DEL DEL DEL DEL")
    sh(f"input text {address}")
    tap(wait(id="button1"))
    wait(text="Connected", id="status")
    time.sleep(2)
    shot("phone-large-camera")
    sh("settings put system font_scale 1.0")
    time.sleep(2)
    wait(text="Connected", id="status")

    log("a Wi-Fi that lets the phone find the TV but blocks the picture")
    tap(wait(id="close"))
    tv = wait(text="Ready to connect")
    wall(True)
    try:
        tap(tv)
        wait(text="This Wi-Fi keeps your devices apart", seconds=60)
        shot("phone-blocked")
    finally:
        wall(False)
    tap(wait(id="button1"))
    wait(text="Connected", id="status")

    log("the TV app closes")
    sh(f"am force-stop {TV}")
    wait(text="Reconnecting")
    start_tv("--ez stay true")
    time.sleep(2)
    sh(f"am start -n {PHONE}/com.videomirror.phone.HomeActivity")
    wait(text="Connected", id="status")


def tv_side(gradle_port=18772):
    """The release builds, as people get them: the TV app on the main screen, the phone app on a small second one."""
    log("--- TV app, release builds")
    for app in (TV, PHONE):
        sh(f"am force-stop {app}")
        adb("uninstall", app, check=False)
    for app in sys.argv[4:6]:
        install("-g", app)
    size(320)
    sh("settings put global overlay_display_devices 540x960/220")
    time.sleep(4)
    ids = [int(i) for i in re.findall(r"mDisplayId=(\d+)", sh("dumpsys display"))]
    second = max(ids)
    assert second > 0, f"no second screen: {ids}"
    name_device("Living room TV")
    sh(f"am start -W -n {TV}/.TvActivity")
    code = wait(text="Code: ", display=0).desc.replace("Code:", "").replace(" ", "")
    address = re.search(r"\d+\.\d+\.\d+\.\d+", wait(id="address", display=0).text).group(0)
    name_device("Ana's phone")
    # The same link that the QR code holds.
    sh(f"am start -W --display {second} -a android.intent.action.VIEW -d VIDEOMIRROR://{address}/{code} -n {PHONE}/com.videomirror.phone.HomeActivity")
    wait(text="is connected", display=0)
    shot("tv-2-connected")
    t = now()
    tap(wait(id="start", display=second))
    tap(wait(text="Picture only", display=second))
    heard("picture", t)
    time.sleep(1.5)
    shot("tv-3-live")
    assert not listening(), "picture only means that the microphone stays off"
    press("DPAD_CENTER")
    time.sleep(1.5)
    shot("tv-4-filled")

    log("mirrored, and then not")
    time.sleep(6)  # The notes on the picture go away by themselves.
    before = look()
    tap(wait(id="more", display=second))
    tap(wait(id="mirror", display=second, active=True))
    sh(f"input -d {second} keyevent BACK")
    time.sleep(3)
    after = look()
    shot("tv-4-not-mirrored")
    same, flipped = difference(before, after), difference({(-x, y): c for (x, y), c in before.items()}, after)
    log(f"compared with before: {same:.0f}, with its mirror image: {flipped:.0f}")
    assert flipped < same * 0.75, "the picture on the TV must flip"

    log("a second phone takes over")
    adb("forward", f"tcp:{gradle_port}", "tcp:8772")
    ben = subprocess.Popen(["./gradlew", "-q", ":core:fakePhone", f"--args=127.0.0.1 {gradle_port} {code}"])
    wait(text="Ben's phone is connected", seconds=150, display=0)
    shot("tv-5-second-phone")
    wait(text="Ben's phone is on the TV now", display=second)
    assert ben.wait(60) == 0, "the second phone had trouble"
    t = now()
    wait(id="code", display=0)
    tap(wait(text="Reconnect", display=second))
    wait(text="is connected", display=0)
    tap(wait(id="start", display=second))
    heard("picture", t)

    log("the phone vanishes")
    t = now()
    sh(f"am force-stop {PHONE}")
    heard("seat held", t)
    wait(text="Lost ", display=0)
    shot("tv-6-lost")
    heard("seat empty", t, seconds=45)
    wait(id="code", display=0)

    log("back leaves the app")
    sh("settings delete global overlay_display_devices")
    time.sleep(3)
    wait(id="code")
    sh("input keyevent BACK")
    wait(id="code", gone=True)


def remote_only(port=18772):
    """The TV app on a real TV system, where the only way to do anything is the remote."""
    log("--- TV app on a TV")
    name_device("Living room TV")
    # The way the TV's own home screen starts apps.
    sh(f"monkey -p {TV} -c android.intent.category.LEANBACK_LAUNCHER 1")
    code = wait(text="Code: ", seconds=90).desc
    wait(text="Living room TV", id="address")
    time.sleep(2)
    shot("tv-lobby")

    def visit():
        adb("forward", f"tcp:{port}", "tcp:8772")
        letters = code.replace("Code:", "").replace(" ", "")
        return subprocess.Popen(["./gradlew", "-q", ":core:fakePhone", f"--args=127.0.0.1 {port} {letters}"])

    log("Back asks first, then disconnects the phone")
    t = now()
    ben = visit()
    wait(text="Ben's phone is connected", seconds=120)
    shot("tv-connected")
    assert awake(), "the TV must stay on while a phone is connected"
    sh("input keyevent BACK")
    wait(text="Press Back again")
    sh("input keyevent BACK")
    heard("seat empty", t)
    wait(id="code")
    until("the TV may rest again", lambda: not awake())
    ben.wait(60)

    log("forget all phones, with the arrows and OK")
    wait(text="Forget paired phones")
    sh("input keyevent DPAD_CENTER")
    time.sleep(1)
    assert not find(screen(), "Forget all paired phones?"), "OK alone must not open the question"
    sh("input keyevent DPAD_UP")
    time.sleep(1)
    shot("tv-forget")
    sh("input keyevent DPAD_CENTER")
    wait(text="Forget all paired phones?")
    time.sleep(1)
    shot("tv-forget-question")
    # It starts on Cancel, the harmless one.
    sh("input keyevent DPAD_CENTER")
    wait(text="Forget all paired phones?", gone=True)
    assert wait(text="Code: ").desc == code, "Cancel must change nothing"
    sh("input keyevent DPAD_CENTER")
    wait(text="Forget all paired phones?")
    sh("input keyevent DPAD_RIGHT")
    time.sleep(1)
    shot("tv-forget-yes")
    sh("input keyevent DPAD_CENTER")
    wait(text="Forget paired phones", gone=True)
    fresh = wait(text="Code: ").desc
    assert fresh != code, "the code must change"

    log("Back leaves the app, and the code is still the same afterwards")
    sh("input keyevent HOME")
    time.sleep(3)
    sh(f"monkey -p {TV} -c android.intent.category.LEANBACK_LAUNCHER 1")
    assert wait(text="Code: ").desc == fresh, "the code must stay while someone may be typing it"
    sh("input keyevent BACK")
    wait(id="code", gone=True)


def streaming_tests(apk):
    """The tests in rtc/src/androidTest: the real camera, video and network, without the screens of the apps."""
    install(apk)
    report = sh("am instrument -w com.videomirror.rtc.test/androidx.test.runner.AndroidJUnitRunner", check=False, timeout=900)
    print(report)
    if not re.search(r"^OK \([1-9]\d* tests?\)", report, re.M):
        sys.exit("the streaming tests failed")


def main():
    wait_for_wifi()
    if ONLY_STREAMING:
        return streaming_tests(sys.argv[2])
    for app in (TV, PHONE):
        adb("uninstall", app, check=False)
    for app in sys.argv[2:3] if ON_TV else sys.argv[1:3]:
        install(app)
    sh("logcat -c", check=False)
    sh("settings put global window_animation_scale 0")
    sh("settings put secure immersive_mode_confirmations confirmed")
    # The test device is slow, and pop-ups about its own launcher would steal the taps. Crashes and
    # hangs of these apps are found in the log instead.
    sh("settings put global hide_error_dialogs 1")
    # In the first part the TV app runs behind the phone app, where newer Androids would freeze it.
    sh("settings put global cached_apps_freezer disabled")
    failure = None
    try:
        if ON_TV:
            remote_only()
        else:
            phone_side()
            # Screens beyond the first can only be driven since Android 11.
            if API >= 30 and len(sys.argv) > 5:
                tv_side()
    except (AssertionError, RuntimeError) as e:
        failure = e
    log_text = sh("logcat -d", check=False)
    (out / "logcat.txt").write_text(log_text)
    crashes = re.findall(r"FATAL EXCEPTION[^\n]*\n(?:[^\n]*\n){0,12}|ANR in com\.videomirror[^\n]*\n(?:[^\n]*\n){0,4}|Fatal signal[^\n]*", log_text)
    crashes = [c for c in crashes if "videomirror" in c]
    for c in crashes[:3]:
        log("CRASH:\n" + c)
    # For crashes in native code, the reason is in the crash dump.
    for reason in re.findall(r"Abort message: [^\n]*", log_text)[:3]:
        log(reason)
    if failure:
        log("the microphone: " + sh(f"cmd appops get {PHONE} RECORD_AUDIO", check=False).strip())
        said = [l for l in log_text.splitlines() if re.search(r"VideoMirror|WebRtcAudio|org\.webrtc", l) and not re.search(r"Renderer|CameraStatistics", l)]
        log("what the apps logged last:\n" + "\n".join(l[:220] for l in said[-60:]))
        log(f"FAILED: {failure}")
    if failure or crashes:
        sys.exit(1)
    log("everything passed")


main()
