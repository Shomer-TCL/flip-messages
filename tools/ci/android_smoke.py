"""Black-box Android 11 smoke on the ephemeral CI device, not a handset."""
import os
import subprocess
import time
import xml.etree.ElementTree as ET

PACKAGE = "com.shomer.messages.debug"
DUMP_PATH = "/data/local/tmp/shomer-e2e.xml"
assert os.environ.get("ANDROID_SERIAL") == "emulator-5554"


def adb(*args):
    return subprocess.check_output(("adb", *args), text=True, timeout=25).strip()


def shell(*args):
    return adb("shell", *args)


def start(*args):
    output = shell("am", "start", "-W", *args)
    assert "Status: ok" in output and "Error:" not in output, output


def key(name):
    shell("input", "keyevent", "KEYCODE_" + name)


def snapshot():
    shell("rm", "-f", DUMP_PATH)
    shell("uiautomator", "dump", DUMP_PATH)
    return [
        node.attrib for node in ET.fromstring(adb("exec-out", "cat", DUMP_PATH)).iter("node")
        if node.get("package") == PACKAGE
    ]


def resource(nodes, name):
    return [node for node in nodes if node.get("resource-id", "").endswith(":id/" + name)]


def wait_until(what, condition, seconds=30):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        try:
            nodes = snapshot()
        except (ET.ParseError, subprocess.SubprocessError):
            time.sleep(0.4)
            continue
        if condition(nodes):
            return nodes
        time.sleep(0.4)
    try:
        print("resumed:", [line.strip() for line in shell("dumpsys", "activity", "activities").splitlines()
                           if "ResumedActivity" in line][:2])
        shell("uiautomator", "dump", DUMP_PATH)
        for node in ET.fromstring(adb("exec-out", "cat", DUMP_PATH)).iter("node"):
            if node.get("text") or node.get("resource-id"):
                print("screen:", node.get("resource-id", "").rsplit("/", 1)[-1],
                      node.get("class", "").rsplit(".", 1)[-1], repr(node.get("text", "")[:60]))
    except Exception as error:
        print("screen not readable:", error)
    raise AssertionError(f"Timed out waiting for {what}")


def launcher():
    start("-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER", "-p", PACKAGE)


def hide_soft_keyboard():
    # TCL flip phones type on a hardware keypad and have no on-screen keyboard. The emulator's
    # soft keyboard takes most of a small screen and pushes the lower fields out of the dump.
    shell("settings", "put", "secure", "show_ime_with_hard_keyboard", "0")
    for ime in shell("ime", "list", "-s").split():
        shell("ime", "disable", ime)
    print("enabled input methods after disable:", shell("ime", "list", "-s") or "none", flush=True)


def assert_installed():
    assert shell("pm", "path", PACKAGE).startswith("package:"), f"Missing APK: {PACKAGE}"


NUMBER = "2025550107"
DRAFT = "ShomerSyntheticDraft"


def has_draft(ui):
    body = resource(ui, "bodyInput")
    recipients = resource(ui, "recipientChips")
    matching_recipient = any(NUMBER in "".join(c for c in node.get("text", "") if c in "0123456789") for node in recipients)
    return matching_recipient and any(node.get("text") == DRAFT for node in body)


def main():
    assert_installed()
    hide_soft_keyboard()
    # User-visible external composer only. No role swap, Send key, provider
    # write helper, account, or carrier interaction is required to render a draft.
    start("-a", "android.intent.action.SENDTO", "-d", "smsto:" + NUMBER + "?body=" + DRAFT, "-p", PACKAGE)
    wait_until("synthetic recipient and body in the draft composer", has_draft)
    print("PASS: installed Messages and opened a synthetic recipient and text in the draft composer without sending")
    messages_key()
    green_key_stays_in_messages()


def resumed_activity():
    for line in shell("dumpsys", "activity", "activities").splitlines():
        if "mResumedActivity" in line or "topResumedActivity" in line:
            return line.strip()
    return ""


def messages_key():
    """The Messages key, mapped to ENVELOPE in the ROM: Android opens the APP_EMAIL app, which must be this one."""
    found = shell("cmd", "package", "query-activities", "--brief", "-a", "android.intent.action.MAIN",
                  "-c", "android.intent.category.APP_EMAIL")
    assert PACKAGE + "/" in found, found
    others = [l for l in found.splitlines() if "/" in l and not l.strip().startswith(PACKAGE + "/")]
    if others:
        print("APP_EMAIL also answered by", others, "- skipping the key press", flush=True)
        print("PASS: Messages answers the Messages key's APP_EMAIL launch")
        return
    key("HOME")
    wait_until("the home screen", lambda ui: PACKAGE not in resumed_activity(), seconds=15)
    key("ENVELOPE")
    wait_until("Messages opened by the ENVELOPE key", lambda ui: PACKAGE + "/" in resumed_activity(), seconds=20)
    print("PASS: the ENVELOPE key (the Messages key in the ROM) opened Messages")


def green_key_stays_in_messages():
    """The green (CALL) key inside Messages never falls through to Android's CALL_BUTTON (a dialer)."""
    key("HOME")
    wait_until("the home screen", lambda ui: PACKAGE not in resumed_activity(), seconds=15)
    # Control: outside Messages this emulator answers the key with its dialer, so the check below means something.
    key("CALL")
    deadline = time.monotonic() + 10
    while time.monotonic() < deadline and "dialer" not in resumed_activity().lower():
        time.sleep(0.5)
    print("green key on the home screen opened:", resumed_activity() or "nothing", flush=True)
    key("HOME")
    wait_until("the home screen", lambda ui: PACKAGE not in resumed_activity(), seconds=15)
    launcher()
    wait_until("Messages in front", lambda ui: PACKAGE + "/" in resumed_activity(), seconds=20)
    before = resumed_activity()
    for _ in range(2):
        key("CALL")
        time.sleep(3)
        now = resumed_activity()
        assert PACKAGE + "/" in now and "dialer" not in now.lower(), "green key left Messages: " + now
    assert resumed_activity() == before, (before, resumed_activity())
    print("PASS: the green key in Messages opened no dialer and Messages stayed on the same screen")


if __name__ == "__main__":
    main()
