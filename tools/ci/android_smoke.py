"""Black-box Android 11 smoke on the ephemeral CI device, not a handset."""
import os
import re
import subprocess
import sqlite3
import tempfile
import json
import time
import xml.etree.ElementTree as ET

PACKAGE = os.environ.get("SHOMER_TARGET_PACKAGE", "com.shomer.messages.debug")
assert PACKAGE in ("com.shomer.messages", "com.shomer.messages.debug")
DUMP_PATH = "/data/local/tmp/shomer-e2e.xml"
SHOTS = os.path.join(os.environ.get("RUNNER_TEMP", "/tmp"), "shots")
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


def ui_tree():
    return ET.fromstring(adb("exec-out", f"rm -f {DUMP_PATH} && uiautomator dump {DUMP_PATH} >/dev/null && cat {DUMP_PATH}"))


def snapshot():
    return [
        node.attrib for node in ui_tree().iter("node")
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


def last_parts():
    """Only what comes after the long whitelist walk, for a quick round. Not enough for a release."""
    assert_installed()
    hide_soft_keyboard()
    become_the_sms_app()
    subprocess.check_output(("adb", "root"), timeout=30)
    subprocess.check_output(("adb", "wait-for-device"), timeout=60)
    time.sleep(3)
    for turn in range(3):
        receive("2025550111", f"Listed one says {turn}", heard=True)
        receive("2025550122", f"Unlisted one says {turn}", heard=True)
    open_filter_screen()
    asked("New password")
    type_password(PASSWORD)
    asked("Type it again")
    type_password(PASSWORD)
    filter_menu_visible()
    for mode in ("on", "off", "on"):  # off again before saving, so that the file says so
        if mode == "off":
            dpad_to("Which chats to show")
            dpad_to("All chats (off)")
            time.sleep(2)
            save_settings_file()
            filter_screen()
            continue
        dpad_to("Which chats to show")
        dpad_to("Only the whitelist")
        dpad_to("Start empty")
        time.sleep(2)
    time.sleep(2)
    filter_screen("ChatFilterListActivity")
    add_number("2025550111")
    each_on_its_own(a_settings_file, clearing_the_data)


def each_on_its_own(*parts):
    failed = []
    for part in parts:
        try:
            part()
        except Exception as problem:  # go on, so that one round tells about all of them
            failed.append(part.__name__)
            print("Error:", part.__name__, repr(problem)[:1500], flush=True)
            if os.path.exists(os.path.join(SHOTS, "failed.png")):
                os.replace(os.path.join(SHOTS, "failed.png"), os.path.join(SHOTS, f"failed-{part.__name__}.png"))
    assert not failed, failed


def main():
    if os.environ.get("ONLY_THE_KEYS") == "true":
        return keys_round()
    if os.environ.get("ONLY_THE_LAST_PARTS") == "true":
        return last_parts()
    shard = os.environ.get("SHOMER_SMOKE_SHARD", "")
    if shard:
        return run_shard(shard)
    assert_installed()
    hide_soft_keyboard()
    draft_entry()
    messages_key()
    green_key_stays_in_messages()
    back_after_notifications()
    list_opens_every_time()
    root_emulator()
    the_keys()
    whitelist_password()
    protected_keywords()
    scheduled_reply_editor()
    whitelist_and_blacklist()
    each_on_its_own(the_chats_own_menu, a_settings_file, clearing_the_data)


def root_emulator():
    subprocess.check_output(("adb", "root"), timeout=30)
    subprocess.check_output(("adb", "wait-for-device"), timeout=60)
    time.sleep(3)


def draft_entry():
    # User-visible external composer only. No role swap, Send key, provider
    # write helper, account, or carrier interaction is required to render a draft.
    start("-a", "android.intent.action.SENDTO", "-d", "smsto:" + NUMBER + "?body=" + DRAFT, "-p", PACKAGE)
    wait_until("synthetic recipient and body in the draft composer", has_draft)
    print("PASS: installed Messages and opened a synthetic recipient and text in the draft composer without sending")


def document_share():
    """Actual cross-UID URI grant plus production share entry; no transmission."""
    if PACKAGE != "com.shomer.messages":
        return
    assert shell("pm", "path", "com.shomer.attachmentfixture").startswith("package:")
    start("-n", "com.shomer.attachmentfixture/.ShareActivity")
    wait_until("real share recipient picker", lambda nodes: any("New number" in n.get("text", "") for n in nodes))
    dpad_to("New number", first="DPAD_UP")
    wait_until("PDF staged in real external composer", lambda nodes:
        any("fixture.pdf" in n.get("text", "") for n in resource(nodes, "attachChip")))
    key("HOME")
    start("-n", "com.shomer.attachmentfixture/.ShareActivity", "--ez", "multiple", "true")
    wait_until("real multiple-share recipient picker", lambda nodes: any("New number" in n.get("text", "") for n in nodes))
    dpad_to("New number", first="DPAD_UP")
    wait_until("two documents staged via SEND_MULTIPLE", lambda nodes:
        any("2" in n.get("text", "") for n in resource(nodes, "attachChip")))
    root_emulator()
    import hashlib
    pdf = b"%PDF-1.4\n%SHOMER-SYNTHETIC-SHARE\n%%EOF"
    doc = bytes([80, 75, 3, 4, 0, 65, 0, 66, 67])
    stored = shell("sha256sum", "/data/data/" + PACKAGE + "/files/parts/*")
    assert hashlib.sha256(pdf).hexdigest() in stored, stored
    assert hashlib.sha256(doc).hexdigest() in stored, stored
    print("PASS: separate external app shared a PDF and mixed documents, exact stored bytes", flush=True)

def init_password():
    open_filter_screen()
    asked("New password")
    type_password(PASSWORD)
    asked("Type it again")
    type_password(PASSWORD)
    filter_menu_visible()


def fresh_rooted_sms():
    become_the_sms_app()
    root_emulator()


def keys_fixture(*parts):
    fresh_rooted_sms()
    # A real incoming SMS supplies the chat and clipboard source.
    key("HOME")
    receive("2025550111", "Listed one says 0", heard=True)
    the_keys(*parts)


def basic_whitelist():
    filter_screen()
    dpad_to("Which chats to show")
    dpad_to("Only the whitelist")
    dpad_to("Start empty")
    filter_screen("ChatFilterListActivity")
    add_number("2025550111")
    add_number("2025550144")


def blacklist_fixture():
    fresh_rooted_sms()
    init_password()
    basic_whitelist()
    # Recreate actual hidden history and authorization transition before the
    # existing blacklist checks. Do not seed via the database.
    filter_screen()
    dpad_to("Allow verification codes")
    key("HOME")
    receive("2025550122", "Unlisted one says hello", heard=False)
    receive("72645", "Your verification code is 775533", heard=False)
    filter_screen()
    dpad_to("Which chats to show")
    dpad_to("All chats (off)")
    shown = list_texts()
    assert "Unlisted one" in shown and "775533" in shown, shown
    blacklist_and_write()


def backup_fixture():
    fresh_rooted_sms()
    init_password()
    key("HOME")
    for turn in range(3):
        receive("2025550111", f"Listed one says {turn}", heard=True)
        receive("2025550122", f"Unlisted one says {turn}", heard=True)
    # OFF is initially a default, not a stored preference. Exercise the same
    # actual ON -> OFF -> save -> ON transition as the serial walk so the
    # backup genuinely contains an explicit conflicting OFF setting.
    basic_whitelist()
    filter_screen()
    dpad_to("Which chats to show")
    dpad_to("All chats (off)")
    wait_for("persisted filter off", lambda: '"chat_filter_mode">off' in list_file())
    save_settings_file()
    # Test a real appearance difference, not merely reapplying defaults.
    app_settings("Appearance", "Theme", "Shomer Dark")
    wait_for("changed theme before restoring the file", lambda: '"theme">shomer' in list_file())
    filter_screen()
    dpad_to("Which chats to show")
    dpad_to("Only the whitelist")
    wait_for("persisted whitelist", lambda: '"chat_filter_mode">whitelist' in list_file())
    each_on_its_own(the_chats_own_menu, a_settings_file, clearing_the_data)


def run_shard(shard):
    assert_installed()
    hide_soft_keyboard()
    started = time.monotonic()
    if shard == "auto-reply":
        auto_reply_delivery()
    elif shard == "incoming-stress":
        incoming_sms_stress()
    elif shard == "launch":
        draft_entry()
        messages_key()
        green_key_stays_in_messages()
        back_after_notifications()
        document_share()
    elif shard == "reopen":
        # clear_cards explicitly invokes a non-exported receiver; root is
        # essential only on this disposable emulator, never on a real phone.
        fresh_rooted_sms()
        key("HOME")
        for turn, number in enumerate(("2025550111", "2025550122", "2025550111", "2025550133", "2025550111")):
            receive(number, f"SyntheticReopen{turn}", heard=True)
        list_opens_every_time()
    elif shard == "menu":
        keys_fixture(chat_list_soft_keys, the_menu_in_a_chat)
    elif shard == "hide":
        keys_fixture(hide_conversation_roundtrip)
    elif shard == "keys":
        keys_fixture(short_and_long_ok, pasting_from_the_menu, a_new_message, ok_with_the_shomer_keyboard)
    elif shard in ("password-initial", "password-changes", "password-lockout", "keywords", "schedules"):
        fresh_rooted_sms()
        if shard == "password-initial":
            password_initial()
        else:
            init_password()
            if shard == "password-changes":
                password_changes()
            elif shard == "password-lockout":
                password_lockout()
            elif shard == "keywords":
                protected_keywords()
            else:
                scheduled_reply_editor()
    elif shard in ("whitelist-projection", "whitelist-restoration"):
        fresh_rooted_sms()
        init_password()
        whitelist_arrivals()
        if shard == "whitelist-projection":
            whitelist_projection()
        else:
            whitelist_restore_visibility()
    elif shard == "blacklist":
        blacklist_fixture()
    elif shard == "backup":
        backup_fixture()
    else:
        raise AssertionError("Unknown mandatory shard: " + shard)
    print(f"PASS: complete shard {shard} in {time.monotonic() - started:.1f}s", flush=True)


# Only the fresh AOSP Android 11 CI emulator is permitted to reach these
# helpers. All destinations are reserved synthetic North American fictional
# subscriber numbers, never personal contacts or a real carrier connection.
AUTO_NUMBERS = {"removed": "2025550111", "normal": "2025550144",
                "blacklisted": "2025550122", "schedule": "2025550133",
                "cancel": "2025550155", "disable": "2025550166",
                "asleep": "2025550177", "evicted": "2025550188"}
AUTO_NORMAL = "SyntheticAutoNormal"
AUTO_BLOCKED = "SyntheticAutoBlocked"
AUTO_SCHEDULED = "SyntheticAutoScheduled"


def assert_auto_emulator(root_required=True):
    assert os.environ.get("ANDROID_SERIAL") == "emulator-5554"
    assert shell("getprop", "ro.kernel.qemu") == "1", "Never run auto-reply transport QA on a handset"
    assert shell("getprop", "ro.build.version.sdk") == "30"
    if root_required:
        assert shell("id").startswith("uid=0("), "Need root on disposable AOSP emulator"
    assert all(re.fullmatch(r"20255501[0-9]{2}", n) for n in AUTO_NUMBERS.values())


def set_auto_fixture(**settings):
    """Seed only explicit test preferences, never SMS rows, ledger, or transport.
    Stop the fresh emulator app to make its real SharedPreferences reload the
    fixture. The native filter UI and SMS_DELIVER path remain real."""
    assert_auto_emulator()
    path = f"/data/data/{PACKAGE}/shared_prefs/{PACKAGE}_preferences.xml"
    shell("am", "force-stop", PACKAGE)
    prefs = ET.fromstring(shell("cat", path))
    for name, value in settings.items():
        assert name.startswith("ar_") or name in ("chat_filter_mode", "chat_blacklist"), name
        for node in list(prefs):
            if node.get("name") == name:
                prefs.remove(node)
        if isinstance(value, bool):
            ET.SubElement(prefs, "boolean", {"name": name, "value": str(value).lower()})
        elif isinstance(value, set):
            node = ET.SubElement(prefs, "set", {"name": name})
            for member in sorted(value):
                assert member in AUTO_NUMBERS.values(), member
                ET.SubElement(node, "string").text = member
        else:
            ET.SubElement(prefs, "string", {"name": name}).text = str(value)
    with tempfile.NamedTemporaryFile(suffix=".xml") as fixture:
        fixture.write(ET.tostring(prefs, encoding="utf-8", xml_declaration=True))
        fixture.flush()
        remote = "/data/local/tmp/auto-reply-fixture.xml"
        adb("push", fixture.name, remote)
        # Preserve the original file's owner, mode, and SELinux label.
        shell(f"cat {remote} > {path} && rm -f {remote}")
    # Explicit activity start clears the force-stopped flag before incoming broadcasts.
    launcher()
    wait_for("app restarted using synthetic auto-reply configuration",
             lambda: ".ui.MainActivity" in resumed_activity() and
                     "Opening Messages storage" not in on_screen(), seconds=60)
    key("HOME")


def auto_pref(name):
    root = ET.fromstring(list_file())
    node = next((n for n in root if n.get("name") == name), None)
    if node is None:
        return None
    if node.tag == "set":
        return {child.text for child in node}
    return node.get("value") if node.tag == "boolean" else node.text


def incoming_sms_stress():
    """Real AOSP modem delivery, synthetic only, no outgoing/carrier network."""
    import concurrent.futures
    import threading
    fresh_rooted_sms()
    assert auto_pref("ar_enabled") not in ("true", True)
    assert auto_pref("ar_blocked_enabled") not in ("true", True)
    prefix = "ShomerSyntheticIngress"
    count = 160
    expected = {prefix + str(i) for i in range(count)}
    started = threading.Event()

    def inject():
        for i in range(count):
            # NANP reserved fictional numbers; emulator modem only.
            adb("emu", "sms", "send", "20255501%02d" % (20 + i % 12), prefix + str(i))
            if i == 15:
                started.set()
            time.sleep(.025)

    with concurrent.futures.ThreadPoolExecutor(max_workers=1) as pool:
        work = pool.submit(inject)
        assert started.wait(30), "synthetic modem injection did not start"
        wait_for("first list row during ingress", lambda: prefix in list_texts(), seconds=40)
        for _ in range(3):
            key("DPAD_DOWN")
            key("DPAD_UP")
            assert ".ui.MainActivity" in resumed_activity()
        key("DPAD_CENTER")
        wait_for("chat responds during incoming burst", lambda: ".ui.ThreadActivity" in resumed_activity()
                 and any(prefix in n.get("text", "") for n in screen_nodes()), seconds=35)
        key("BACK")
        wait_for("chat list still responds during ingress", lambda: ".ui.MainActivity" in resumed_activity())
        work.result(timeout=100)

    def exact_local():
        rows = room_snapshot("SELECT body,telephonyId FROM messages WHERE isMine=0 AND body LIKE ?", (prefix+"%",))
        return rows if len(rows) == count and {body for body,_ in rows} == expected else None
    rows = wait_for("all 160 exact private arrivals", exact_local, seconds=100)
    out = shell("content", "query", "--uri", "content://sms", "--projection", "_id:body:type")
    native = {}
    for line in out.splitlines():
        match = re.match(r"Row: \d+ _id=(\d+), body=(" + prefix + r"\d+), type=1$", line)
        if match:
            body = match.group(2)
            assert body not in native, "duplicate provider row " + body
            native[body] = int(match.group(1))
    assert set(native) == expected, (len(native), len(expected))
    assert all(native[body] == provider for body,provider in rows), "exact provider link missing"
    wait_for("durable ingress queue drained", lambda: room_snapshot(
        "SELECT COUNT(*) FROM incoming_events WHERE kind=1", ()) == [(0,)], seconds=30)
    assert ".ui.MainActivity" in resumed_activity()
    print("PASS: 160 synthetic modem arrivals, exact native/private links, keypad chat remains responsive", flush=True)


def provider_sms(number):
    """Exact platform rows, no logcat guesses or body-substring count."""
    assert number in AUTO_NUMBERS.values(), number
    out = shell("content", "query", "--uri", "content://sms",
                "--projection", "_id:address:body:type:sub_id")
    rows = []
    for line in out.splitlines():
        match = re.match(r"Row: \d+ _id=(\d+), address=([^,]+), body=(.*), type=(\d+), sub_id=(\d+|-\d+)$", line)
        if not match:
            continue
        row_id, address, body, typ, line_id = match.groups()
        if re.sub(r"\D", "", address).endswith(number):
            rows.append((int(row_id), body, int(typ), int(line_id)))
    return rows


def room_snapshot(query, args):
    """Read Android Room's durable records without a test-only send hook.
    A copied WAL may race a checkpoint; retry transient snapshot errors."""
    path = f"/data/data/{PACKAGE}/databases/dsms.db"
    # The binaries shipped with AOSP images vary; use a host stdlib SQLite
    # snapshot instead of assuming the emulator contains sqlite3.
    for attempt in range(4):
        try:
            with tempfile.TemporaryDirectory() as temp:
                db = os.path.join(temp, "dsms.db")
                for suffix in ("", "-wal"):
                    if suffix and shell(f"test -f {path}{suffix} && echo yes || echo no") != "yes":
                        continue
                    with open(db + suffix, "wb") as target:
                        subprocess.run(("adb", "exec-out", "cat", path + suffix),
                                       stdout=target, stderr=subprocess.PIPE, timeout=15, check=True)
                with sqlite3.connect(db) as connection:
                    return connection.execute(query, args).fetchall()
        except (sqlite3.Error, subprocess.SubprocessError):
            if attempt == 3:
                raise
            time.sleep(.25)


def room_auto_rows(number):
    assert number in AUTO_NUMBERS.values()
    query = """
      SELECT m.id, m.body, m.address, m.subId, m.automatedReply,
             m.blockedAutoReply, m.policyRevoked,
             d.target, d.handoffState, d.providerId, d.sent
        FROM messages AS m LEFT JOIN outgoing_dispatch AS d ON d.messageId=m.id
       WHERE m.isMine=1 AND replace(replace(m.address,'+',''),' ','') LIKE ?
       ORDER BY m.id, d.target
    """
    return room_snapshot(query, ("%" + number,))


def room_received(number, body):
    return bool(room_snapshot("""
        SELECT id FROM messages WHERE isMine=0 AND body=?
        AND replace(replace(address,'+',''),' ','') LIKE ?
    """, (body, "%" + number)))


def incoming_line(number, text):
    row = wait_for("real provider receipt for " + text,
                    lambda: next((row for row in provider_sms(number)
                                  if row[1] == text and row[2] == 1), None))
    return row[3]


def expect_auto_reply(label, number, incoming, body, blocked):
    line_id = incoming_line(number, incoming)
    assert line_id >= 0, "emulator did not identify the receiving SIM"
    def evidence():
        for row in room_auto_rows(number):
            msg_id, message, address, pin, automatic, blocked_flag, revoked, target, state, provider_id, sent = row
            if message != body:
                continue
            if automatic != 1 or blocked_flag != int(blocked) or revoked != 0 or state not in (1, 2):
                continue
            if not target or not re.sub(r"\D", "", target).endswith(number) or pin != line_id or not provider_id:
                continue
            platform = next((p for p in provider_sms(number)
                             if p[0] == provider_id and p[1] == body and p[2] in (2, 4, 5, 6)
                             and p[3] == pin), None)
            if platform:
                return (msg_id, provider_id, state, platform[2], sent)
        return None
    proof = wait_for(label + " exact automated dispatch handoff + matching platform row", evidence, seconds=45)
    rows = [r for r in room_auto_rows(number) if r[1] == body]
    assert len(rows) == 1, f"{label}: duplicate auto reply rows {rows}"
    print("PASS:", label, "exact account-independent recipient + original SIM, blocked channel =", blocked,
          "room id/provider id/handoff/provider type/framework sent =", proof,
          "(provider type 2 = sent; handoff alone is not delivery)", flush=True)


def assert_auto_silent(number, description):
    assert not room_auto_rows(number), f"{description}: an unexpected Room outgoing row was created"
    assert not [p for p in provider_sms(number) if p[2] != 1], f"{description}: unexpected provider outgoing row"
    print("PASS:", description, "no Room queue or platform outgoing row", flush=True)


def app_pid():
    pids = shell(f"pidof {PACKAGE} || true").split()
    # This test addresses exactly the app's main process, never another UID
    # or a similarly prefixed process. Multiple identities are ambiguous.
    assert not pids or len(pids) == 1 and pids[0].isdigit(), pids
    return int(pids[0]) if pids else None


def exact_auto_source(number, body):
    rows = room_snapshot("""
        SELECT id, convoId, subId FROM messages WHERE isMine=0 AND body=?
        AND replace(replace(address,'+',''),' ','') LIKE ?
    """, (body, "%" + number))
    assert len(rows) <= 1, "duplicate exact inbound source"
    return rows[0] if rows else None


def opaque_ticket(source_id, convo_id):
    path = f"/data/data/{PACKAGE}/shared_prefs/auto_reply_tickets.xml"
    raw = shell(f"if test -f {path}; then cat {path}; fi")
    if not raw:
        return None
    node = ET.fromstring(raw).find(f"./string[@name='source_{source_id}']")
    if node is None:
        return None
    fields = node.text.split(":")
    assert len(fields) == 10, "unexpected auto-reply ticket schema"
    assert re.fullmatch(r"[0-9a-f-]{36}", fields[0]), "ticket nonce missing"
    assert int(fields[1]) == source_id and int(fields[2]) == convo_id
    assert re.fullmatch(r"[0-9a-f]{64}", fields[3]) and re.fullmatch(r"[0-9a-f]{64}", fields[4])
    assert fields[5] == "0" and all(re.fullmatch(r"-?\d+", f) for f in fields[6:]), "not an ordinary opaque ticket"
    assert int(fields[7]) == 15_000, "wrong test delay"
    return int(fields[6]) + int(fields[7])


def delayed_reply_survives_eviction():
    """A non-force-stop process loss must leave the exact private alarm able
    to wake the app once. No activity launch or artificial due broadcast
    after eviction; the Android alarm must be the admission path."""
    assert_auto_emulator()
    set_auto_fixture(ar_delay_seconds="15")
    number, text = AUTO_NUMBERS["evicted"], "SyntheticEvictedDelay"
    key("HOME")
    wait_for("app backgrounded before eviction", lambda: PACKAGE not in resumed_activity())
    old_pid = wait_for("live original app process", app_pid)
    adb("emu", "sms", "send", number, text)
    receiving_line = incoming_line(number, text)
    source_id, convo_id, source_line = wait_for("exact source in Room before eviction",
                                               lambda: exact_auto_source(number, text))
    assert receiving_line == source_line and source_line >= 0
    due = wait_for("durable private opaque ticket for exact source",
                   lambda: opaque_ticket(source_id, convo_id), seconds=6)
    # The alarm is registered immediately after synchronous ticket commit.
    # Avoid relying on hidden PendingIntent formatting across AOSP releases.
    wait_for("system alarm knows the auto-reply receiver action",
             lambda: "com.shomer.messages.AUTO_REPLY_DUE" in shell("dumpsys", "alarm"), seconds=4)
    assert not room_auto_rows(number), "reply queued before its delayed ticket was due"
    def before_due():
        uptime = float(shell("cat", "/proc/uptime").split()[0])
        return int(uptime * 1000) < due - 1500
    assert before_due(), "CI too slow to isolate process eviction before the due alarm"
    assert app_pid() == old_pid, "original app process changed before the controlled eviction"

    # Normal ActivityManager kill is preferable, but a recent receiver/
    # bounded wake lock can make the process temporarily non-killable by AM.
    # On this disposable, guarded qemu only, follow up with an exact PID TERM.
    shell("am", "kill", PACKAGE)
    for _ in range(3):
        if app_pid() != old_pid:
            break
        time.sleep(.15)
    if app_pid() == old_pid:
        assert_auto_emulator()
        cmdline = shell("cat", f"/proc/{old_pid}/cmdline").split("\x00", 1)[0]
        assert cmdline == PACKAGE and app_pid() == old_pid, "refuse to signal a non-exact app PID"
        assert before_due(), "CI too slow to evict safely before the theoretical due time"
        shell("kill", "-TERM", str(old_pid))
    wait_for("old process disappeared without force-stop", lambda: app_pid() != old_pid, seconds=4)
    assert before_due(), "old process did not exit before the alarm could fire"
    assert opaque_ticket(source_id, convo_id) == due, "one-shot ticket was lost before the alarm"
    assert not room_auto_rows(number), "old process handed off before the eviction"
    # No launcher(), app activity, or receiver invocation from this point.
    new_pid = wait_for("system wakes a new app process", lambda: (p if (p := app_pid()) and p != old_pid else None),
                       seconds=35)
    assert new_pid != old_pid
    expect_auto_reply("delayed reply survives exact process eviction", number, text, AUTO_SCHEDULED, blocked=False)
    wait_for("single-use ticket consumed", lambda: opaque_ticket(source_id, convo_id) is None, seconds=5)
    time.sleep(2)
    assert len(room_auto_rows(number)) == 1, "private alarm after eviction dispatched twice"
    print("PASS: alarm restarted process", old_pid, "->", new_pid,
          "and consumed the exact private one-use ticket", flush=True)


def auto_reply_delivery():
    # Check the virtual-device identity before changing the SMS role or rooting.
    assert_auto_emulator(root_required=False)
    fresh_rooted_sms()
    assert_auto_emulator()
    init_password()
    basic_whitelist()
    # The history was visible before removing its number. Its first message
    # cannot consume the auto-reply ledger because both channels default off.
    key("HOME")
    receive(AUTO_NUMBERS["removed"], "SyntheticPreviouslyListed", heard=True)
    set_auto_fixture(ar_enabled=False, ar_message=AUTO_NORMAL, ar_mode="always",
                     ar_frequency="every", ar_delay_seconds="1",
                     ar_blocked_enabled=True, ar_blocked_message=AUTO_BLOCKED,
                     ar_blocked_frequency="every", ar_blocked_delay_seconds="1",
                     ar_schedules="[]")
    # Actual password-protected whitelist removal, not a seeded filtered flag.
    filter_screen("ChatFilterListActivity")
    def removed_is_listed():
        return any(re.sub(r"\D", "", n).endswith(AUTO_NUMBERS["removed"])
                   for n in (auto_pref("chat_whitelist") or set()))
    assert removed_is_listed(), "the test must remove a previously listed recipient"
    dpad_to("0111")
    dpad_to("Remove from whitelist")
    wait_for("removed whitelist entry stored", lambda: not removed_is_listed())
    key("HOME")
    receive(AUTO_NUMBERS["removed"], "SyntheticAfterRemoval", heard=False)
    expect_auto_reply("removed-whitelist chat uses blocked auto-reply with normal channel disabled", AUTO_NUMBERS["removed"],
                      "SyntheticAfterRemoval", AUTO_BLOCKED, blocked=True)
    # Now enable the separate normal channel for its own proof; the blocked-only
    # case above exactly matches the owner's reported everyday setup.
    set_auto_fixture(ar_enabled=True)
    receive(AUTO_NUMBERS["normal"], "SyntheticStillWhitelisted", heard=True)
    expect_auto_reply("still-whitelisted chat uses normal auto-reply", AUTO_NUMBERS["normal"],
                      "SyntheticStillWhitelisted", AUTO_NORMAL, blocked=False)
    # An incoming repeat within the loop floor may not generate a new queue.
    receive(AUTO_NUMBERS["removed"], "SyntheticRepeatAfterAutoReply", heard=False)
    time.sleep(3)
    assert len(room_auto_rows(AUTO_NUMBERS["removed"])) == 1, "blocked loop/dedup sent a second reply"

    # All-day scheduled normal reply must not override the independent blocked
    # message. Only prefs are seeded; live classification/receiver/transport run.
    schedule = json.dumps([{"s": "00:00", "e": "23:59", "m": AUTO_SCHEDULED}])
    set_auto_fixture(chat_filter_mode="blacklist", chat_blacklist={AUTO_NUMBERS["blacklisted"], AUTO_NUMBERS["disable"]},
                     ar_schedules=schedule, ar_delay_seconds="1", ar_blocked_delay_seconds="1")
    receive(AUTO_NUMBERS["blacklisted"], "SyntheticBlacklistedArrival", heard=False)
    expect_auto_reply("blacklisted chat uses blocked auto-reply", AUTO_NUMBERS["blacklisted"],
                      "SyntheticBlacklistedArrival", AUTO_BLOCKED, blocked=True)
    receive(AUTO_NUMBERS["schedule"], "SyntheticScheduledArrival", heard=True)
    expect_auto_reply("allowed chat uses active scheduled normal reply", AUTO_NUMBERS["schedule"],
                      "SyntheticScheduledArrival", AUTO_SCHEDULED, blocked=False)

    # The newer incoming OTP vetoes the waiting normal reply. Inject both
    # through the emulator's modem and prove no queue or provider outgoing row.
    set_auto_fixture(ar_delay_seconds="12", ar_blocked_delay_seconds="18")
    number = AUTO_NUMBERS["cancel"]
    adb("emu", "sms", "send", number, "SyntheticPendingNormal")
    incoming_line(number, "SyntheticPendingNormal")
    wait_for("first normal source committed in Room", lambda: room_received(number, "SyntheticPendingNormal"))
    time.sleep(.8)
    adb("emu", "sms", "send", number, "Your verification code is 654321")
    incoming_line(number, "Your verification code is 654321")
    wait_for("newer verification source committed in Room", lambda: room_received(number, "Your verification code is 654321"))
    time.sleep(15)
    assert_auto_silent(number, "newer verification message cancels an in-flight normal delay")

    # Disable the blocked channel via its actual settings switch while a
    # blocked reply is delayed. Never edit preferences out of process here.
    app_settings("Auto-reply")
    dpad_to("Enable blocked-chat reply", press=False)
    assert auto_pref("ar_blocked_enabled") == "true", "blocked reply was not enabled"
    number = AUTO_NUMBERS["disable"]
    adb("emu", "sms", "send", number, "SyntheticPendingBlocked")
    incoming_line(number, "SyntheticPendingBlocked")
    wait_for("first blocked source committed in Room", lambda: room_received(number, "SyntheticPendingBlocked"))
    time.sleep(.8)
    key("DPAD_CENTER")
    wait_for("blocked auto-reply disabled during delay",
             lambda: auto_pref("ar_blocked_enabled") == "false", seconds=10)
    time.sleep(21)
    assert_auto_silent(number, "disabling blocked channel cancels its in-flight delay")

    # A 12-second normal delay survives leaving the UI and turning off the
    # screen. Do not force-stop: the system and app must run their real
    # one-shot callback / wake lifecycle with the original recipient.
    key("HOME")
    number = AUTO_NUMBERS["asleep"]
    adb("emu", "sms", "send", number, "SyntheticBackgroundDelay")
    incoming_line(number, "SyntheticBackgroundDelay")
    wait_for("background-delayed source committed", lambda: room_received(number, "SyntheticBackgroundDelay"))
    try:
        key("SLEEP")
        def display_asleep():
            power = shell("dumpsys", "power")
            return "mWakefulness=Asleep" in power or "mWakefulness=Dozing" in power
        wait_for("emulator display asleep during auto-reply delay", display_asleep, seconds=8)
        expect_auto_reply("normal delayed reply reaches handoff with screen off",
                          number, "SyntheticBackgroundDelay", AUTO_SCHEDULED, blocked=False)
        assert len(room_auto_rows(number)) == 1, "both delayed callbacks sent"
    finally:
        key("WAKEUP")
        shell("wm", "dismiss-keyguard")
    delayed_reply_survives_eviction()
    print("PASS: native Android 11 auto-reply receive/route/schedule/cancellation/background/eviction transport regression", flush=True)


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


def keys_round():
    """Only the soft keys and OK, for a quick round. Not enough for a release."""
    assert_installed()
    hide_soft_keyboard()
    become_the_sms_app()
    subprocess.check_output(("adb", "root"), timeout=30)
    subprocess.check_output(("adb", "wait-for-device"), timeout=60)
    time.sleep(3)
    receive("2025550111", "Listed one says 0", heard=True)
    the_keys()


def the_keys(*parts):
    """The soft keys, "Clear text", and OK in the text box: without a keyboard, then with the ROM's own."""
    shell("pm", "grant", PACKAGE, "android.permission.RECORD_AUDIO")
    soft_key_bar("always")  # Messages takes this emulator for a touch phone, which has no soft keys
    try:
        each_on_its_own(*(parts or (chat_list_soft_keys, the_menu_in_a_chat, hide_conversation_roundtrip,
                                   short_and_long_ok, pasting_from_the_menu, a_new_message,
                                   ok_with_the_shomer_keyboard)))
    finally:
        soft_key_bar(None)
        hide_soft_keyboard()


def soft_key_bar(mode):
    """The setting "Soft key bar", written while Messages is stopped; None takes it out again."""
    shell("am", "force-stop", PACKAGE)
    time.sleep(1)
    path = f"/data/data/{PACKAGE}/shared_prefs/{PACKAGE}_preferences.xml"
    lines = [l for l in shell("cat", path).splitlines() if 'name="softkey_mode"' not in l]
    if mode:
        lines.insert(lines.index("</map>"), f'    <string name="softkey_mode">{mode}</string>')
    local = os.path.join(os.environ.get("RUNNER_TEMP", "/tmp"), "prefs.xml")
    with open(local, "w", encoding="utf-8") as out:
        out.write("\n".join(lines) + "\n")
    adb("push", local, "/data/local/tmp/prefs.xml")
    shell(f"cat /data/local/tmp/prefs.xml > {path}")  # keeps the file's owner


def labels():
    nodes = screen_nodes()
    return tuple(" ".join(n.get("text", "") for n in resource(nodes, name)) for name in ("softLeft", "softRight"))


def pop_up():
    """Every row of the pop-up in front, walked with the arrows (it is taller than the screen)."""
    seen = []
    for _ in range(30):
        now = highlighted()
        if now in seen:
            break
        seen.append(now)
        key("DPAD_DOWN")
        time.sleep(0.3)
    return seen


def box(name="composeInput"):
    """The text box's own text; the grey hint of an empty one counts as nothing."""
    found = resource(screen_nodes(), name)
    if not found:
        return None  # a pop-up is still in front
    text = found[0].get("text", "")
    return "" if text == "Message" else text


def box_is(wanted, name="composeInput"):
    try:
        wait_for(f"{wanted!r} in the text box", lambda: box(name) == wanted, seconds=8)
    except AssertionError:
        raise AssertionError(f"the text box holds {box(name)!r}, not {wanted!r}")
    time.sleep(1)
    assert box(name) == wanted, f"the text box went on to {box(name)!r}"


def chat_list_soft_keys():
    open_list()
    assert labels() == ("Options", "New msg"), labels()
    shot("keys-01-chat-list")
    key("SOFT_LEFT")
    time.sleep(2)
    rows = pop_up()
    assert ".ui.MainActivity" in resumed_activity() and "Settings" in " ".join(rows), rows
    shot("keys-02-chat-list-options")
    key("BACK")
    time.sleep(1)
    key("SOFT_RIGHT")
    wait_for("the new message screen", lambda: ".ui.ComposeActivity" in resumed_activity())
    print("PASS: in the chat list the left soft key is Options and the right one is New msg", flush=True)


def open_chat():
    """The chat of 0111 with the cursor in an empty text box."""
    open_list()
    dpad_to("0111")
    wait_for("the chat", lambda: ".ui.ThreadActivity" in resumed_activity())
    time.sleep(2)
    for _ in range(12):
        if resource(screen_nodes(), "composeInput")[0].get("focused") == "true":
            break
        key("DPAD_DOWN")
        time.sleep(0.4)
    if box():
        key("SOFT_LEFT")
        time.sleep(1.5)
        dpad_to("Clear text")
    box_is("")


def menu(entry, press=True):
    key("SOFT_LEFT")
    time.sleep(1.5)
    return dpad_to(entry, press)


def assert_hide_beside_archive(rows):
    """Hide is a top-level conversation action, immediately after Archive."""
    captions = [row.strip() for row in rows]
    assert "Archive" in captions and "Hide conversation" in captions and "Notifications" in captions, rows
    assert captions.index("Hide conversation") == captions.index("Archive") + 1, rows
    assert captions.index("Notifications") > captions.index("Hide conversation"), rows


def the_menu_in_a_chat():
    open_chat()
    assert labels() == ("Menu", "Send"), labels()
    key("SOFT_LEFT")
    time.sleep(1.5)
    empty = pop_up()
    key("BACK")
    time.sleep(1)
    print("the chat's menu, nothing typed:", empty, flush=True)
    for wanted in ("Attach", "Record audio", "Pin", "Archive", "Remind", "Schedule", "unread", "Delete"):
        assert any(wanted in row for row in empty), f"{wanted!r} is not in the menu: {empty}"
    assert "Clear text" not in empty and "Undo clear" not in empty, empty
    assert_hide_beside_archive(empty)
    shell("input", "text", "first")
    key("DPAD_CENTER")
    shell("input", "text", "second")
    box_is("first\nsecond")
    shot("keys-03-chat-typed")
    key("SOFT_LEFT")
    time.sleep(1.5)
    shot("keys-04-chat-menu")
    typed = pop_up()
    print("the chat's menu, with text:", typed, flush=True)
    assert typed.count("Clear text") == 1 and set(empty) <= set(typed), (empty, typed)
    dpad_to("Clear text")
    shot("keys-05-cleared")
    box_is("")
    menu("Undo clear", press=False)
    shot("keys-06-undo")
    key("DPAD_CENTER")
    box_is("first\nsecond")
    menu("Clear text")
    box_is("")
    shell("input", "text", "x")
    key("DEL")
    box_is("")
    key("SOFT_LEFT")
    time.sleep(1.5)
    after = pop_up()
    assert "Undo clear" not in after and "Clear text" not in after, after
    dpad_to("Attach")
    time.sleep(1)
    assert "Camera" in " ".join(pop_up()), "Attach did not open the list of things to attach: " + on_screen()
    key("BACK")
    time.sleep(1)
    for _ in range(3):  # to the messages: the same key, the same name
        if resource(screen_nodes(), "composeInput")[0].get("focused") != "true":
            break
        key("DPAD_UP")
        time.sleep(0.6)
    assert labels()[0] == "Menu", labels()
    shot("keys-07-on-a-message")
    key("SOFT_LEFT")
    time.sleep(1.5)
    assert set(pop_up()) == set(after), "the menu is another one while a message is highlighted"
    key("BACK")
    print("PASS: the left soft key in a chat is Menu, with Attach and all options; Clear text empties the box and "
          "can be undone", flush=True)


def hide_conversation_roundtrip():
    """Use real menu actions and incoming synthetic SMS in the disposable Android 11 device."""
    number = "2025550167"
    suffix = number[-4:]
    body = "HideMenuSyntheticOnly"
    key("HOME")
    receive(number, body, heard=True)
    shown = list_texts()
    assert suffix in shown and body in shown, "synthetic chat missing before Hide: " + shown
    search("HideMenuSynthetic", "hide-menu-01-before-search", wants=body)

    hold_ok(suffix)
    assert_hide_beside_archive(pop_up())
    dpad_to("Hide conversation", exact=True)
    wait_for("the hide confirmation", lambda: "Hide this conversation?" in on_screen())
    # Confirmation buttons are horizontal. The physical Back key is an
    # independent cancel action; prove dismissal before reopening the list.
    key("BACK")
    wait_for("hide confirmation dismissed by Back", lambda:
        ".ui.MainActivity" in resumed_activity() and "Hide this conversation?" not in on_screen())
    shown = list_texts()
    assert suffix in shown and body in shown, "Cancel hid the chat: " + shown

    hold_ok(suffix)
    dpad_to("Hide conversation", exact=True)
    wait_for("the hide confirmation", lambda: "Hide this conversation?" in on_screen())
    dpad_to("Hide", exact=True)
    wait_for("the regular list returns after hiding", lambda:
        ".ui.MainActivity" in resumed_activity() and
        bool(resource(screen_nodes(), "convoList")) and "Hide this conversation?" not in on_screen())
    shown = list_texts()
    assert "0111" in shown, "the ordinary control chat disappeared with the hidden chat: " + shown
    assert suffix not in shown and body not in shown, "hidden chat still in regular inbox: " + shown
    search(body, "hide-menu-02-hidden-body-search")
    search(suffix, "hide-menu-03-hidden-number-search")

    app_settings("Blocked & hidden", "Hidden chats")
    wait_for("the hidden conversation in Settings", lambda:
        ".ui.settings.HiddenConversationsActivity" in resumed_activity() and suffix in on_screen())
    dpad_to(suffix)
    dpad_to("Open", exact=True)
    wait_for("the original hidden chat opens", lambda:
        ".ui.ThreadActivity" in resumed_activity() and body in on_screen())
    key("BACK")
    wait_for("back to the hidden chat list", lambda:
        ".ui.settings.HiddenConversationsActivity" in resumed_activity() and suffix in on_screen())
    dpad_to(suffix)
    dpad_to("Unhide", exact=True)
    wait_for("the hidden-list row is removed", lambda:
        ".ui.settings.HiddenConversationsActivity" in resumed_activity() and
        suffix not in on_screen() and body not in on_screen())
    shown = list_texts()
    assert suffix in shown and body in shown, "Unhide did not restore the original chat: " + shown
    search("HideMenuSynthetic", "hide-menu-04-restored-search", wants=body)
    print("PASS: Hide beside Archive in both menus; confirmation cancel, normal list/search exclusion, "
          "hidden chat opens in Settings, and Unhide restores the original chat and search", flush=True)


def hold_center(picture):
    """The OK key held for four seconds, repeats and all, then let go.

    No keyboard of this emulator has an OK key to hold, and 'input keyevent --longpress' lets go at once.
    Android's own monkey plays a list of key events at their recorded times.
    """
    lines = ["type= raw events", "count= 1", "speed= 1.0", "start data >>"]
    lines += [f"DispatchKey(1000,{1000 + after},0,23,{turn},0,0,0)" for turn, after in enumerate((0, 500, 1000, 2000, 3000))]
    lines += ["DispatchKey(1000,5000,1,23,0,0,0,0)"]
    local = os.path.join(os.environ.get("RUNNER_TEMP", "/tmp"), "hold.txt")
    with open(local, "w", encoding="ascii") as out:
        out.write("\n".join(lines) + "\n")
    adb("push", local, "/data/local/tmp/hold.txt")
    player = subprocess.Popen(("adb", "shell", "monkey", "-p", PACKAGE, "-v", "-v", "-f", "/data/local/tmp/hold.txt", "1"),
                              stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    time.sleep(3.5)
    shot(picture)
    said = player.communicate(timeout=30)[0]
    print("held OK:", " / ".join(said.split("\n"))[-600:], flush=True)
    assert player.returncode == 0, said


def staged(name="attachmentRow"):
    return bool(resource(screen_nodes(), name))


def a_voice_note_and_nothing_else(before, picture):
    assert not staged(), "something is attached already"
    hold_center(picture)
    wait_for("the voice note to be attached", staged, seconds=10)
    assert box() == before, f"holding OK changed the text from {before!r} to {box()!r}"


def short_and_long_ok():
    open_chat()
    key("DPAD_CENTER")
    box_is("\n")
    shell("input", "text", "one")
    for _ in range(3):  # quick presses, each its own line
        key("DPAD_CENTER")
    shell("input", "text", "two")
    box_is("\none\n\n\ntwo")
    key("DPAD_LEFT")  # in the middle of the text
    key("DPAD_CENTER")
    box_is("\none\n\n\ntw\no")
    assert not staged(), "a short OK attached something"
    print("PASS: without a keyboard a short OK makes one new line where the cursor is", flush=True)
    a_voice_note_and_nothing_else("\none\n\n\ntw\no", "keys-08-holding-ok")
    shot("keys-09-voice-note")
    print("PASS: holding OK attached a voice note and left the text alone", flush=True)
    menu("Discard draft")
    box_is("")
    assert not staged(), "the voice note is still there"


def pasting_from_the_menu():
    """Copy a message, then paste it from the chat's menu into the middle of what is being written."""
    open_chat()
    message = resource(screen_nodes(), "body")[-1]
    copied = message["text"]
    left, top, right, bottom = (int(v) for v in message["bounds"].replace("][", ",").strip("[]").split(","))
    x, y = str((left + right) // 2), str((top + bottom) // 2)
    shell("input", "swipe", x, y, x, y, "1200")  # a long touch: the message's own menu
    time.sleep(1.5)
    dpad_to("Copy")
    time.sleep(1)
    open_chat()
    shell("input", "text", "ab")
    key("DPAD_LEFT")
    menu("Paste: " + copied, press=False)
    shot("keys-16-paste-row")
    key("DPAD_CENTER")
    box_is("a" + copied + "b")
    shot("keys-17-pasted")
    menu("Clear text")
    box_is("")
    print("PASS: Paste in the chat's menu shows the copied text and puts it where the cursor is", flush=True)


def a_new_message():
    key("HOME")
    start("-f", "0x18000000", "-a", "android.intent.action.SENDTO", "-d", "smsto:2025550107?body=start", "-p", PACKAGE)
    wait_for("the composer", lambda: "start" in on_screen())
    tap(resource(screen_nodes(), "bodyInput")[0])
    time.sleep(1)
    assert labels() == ("Menu", "Send"), labels()
    key("MOVE_END")
    key("DPAD_CENTER")
    shell("input", "text", "more")
    box_is("start\nmore", "bodyInput")
    key("SOFT_LEFT")
    time.sleep(1.5)
    shot("keys-10-new-message-menu")
    dpad_to("Clear text")
    box_is("", "bodyInput")
    menu("Undo clear")
    box_is("start\nmore", "bodyInput")
    menu("Clear text")
    box_is("", "bodyInput")
    shell("am", "force-stop", PACKAGE)
    print("PASS: the new message screen has the same Menu, Clear text and OK", flush=True)


KEYBOARD = "com.shomer.keyboard/io.github.sspanak.tt9.ime.TraditionalT9"


def ok_with_the_shomer_keyboard():
    """The ROM's own T9 keyboard: a short OK is the keyboard's, a held one is not."""
    # As released if this image takes it, else the copy without the ARM voice code.
    for apk in (os.environ["SHOMER_KEYBOARD_RELEASED"], os.environ["SHOMER_KEYBOARD_APK"]):
        done = subprocess.run(("adb", "install", "-r", apk), text=True, capture_output=True, timeout=90)
        print("installing", os.path.basename(apk), ":", (done.stdout + done.stderr).strip()[-300:], flush=True)
        if done.returncode == 0:
            break
    assert done.returncode == 0, "the keyboard could not be installed"
    try:
        # Android lists a keyboard only a moment after its install; before that it is "unknown" and stays off
        wait_for("Android to list the keyboard", lambda: KEYBOARD in shell("ime", "list", "-a", "-s").split())
        shell("ime", "enable", KEYBOARD)
        shell("ime", "set", KEYBOARD)
        wait_for("the keyboard to be the one in use",
                 lambda: shell("settings", "get", "secure", "default_input_method").strip() == KEYBOARD)
        open_chat()
        # the first word waits for the keyboard's dictionary to load
        for _ in range(12):
            shell("input", "keyevent", "KEYCODE_4", "KEYCODE_3")
            time.sleep(5)
            word = box()
            print("the keyboard wrote", repr(word), flush=True)
            if re.fullmatch(r"[A-Za-z]{2}", word):
                break
            shot("keys-11-keyboard-starting")
            menu("Clear text") if word else None
        assert re.fullmatch(r"[A-Za-z]{2}", word), "the keyboard wrote no word: " + repr(word)
        shot("keys-12-keyboard-word")
        key("DPAD_CENTER")
        time.sleep(2)
        taken = box()
        shot("keys-13-keyboard-word-taken")
        assert taken.rstrip(" ") == word, f"OK on the word {word!r} left {taken!r}"
        key("DPAD_CENTER")
        box_is(taken + "\n")
        print("PASS: with the Shomer keyboard OK takes the word, and the next OK is one new line", flush=True)
        shell("input", "keyevent", "KEYCODE_4", "KEYCODE_3")
        time.sleep(2)
        typing = box()
        assert len(typing) == len(taken) + 3, repr(typing)
        a_voice_note_and_nothing_else(typing, "keys-14-keyboard-holding-ok")
        shot("keys-15-keyboard-after-hold")
        # had the hold taken the word, this OK would now be a new line
        key("DPAD_CENTER")
        time.sleep(2)
        assert box().rstrip(" ") == typing, f"after the hold OK gave {box()!r}, not the word of {typing!r}"
        print("PASS: with the Shomer keyboard holding OK records, takes no word and adds no line", flush=True)
        shell("input", "keyevent", "KEYCODE_4", "KEYCODE_3")
        time.sleep(2)
        menu("Clear text")
        box_is("")
        shell("input", "keyevent", "KEYCODE_4")
        time.sleep(2)
        assert len(box()) == 1, "the cleared word came back: " + repr(box())
        print("PASS: the keyboard forgets its half-typed word on Clear text", flush=True)
        menu("Discard draft")
        box_is("")
    finally:
        adb("uninstall", "com.shomer.keyboard")


def screen_nodes():
    """Every node on the screen, the notification shade included."""
    return [node.attrib for node in ui_tree().iter("node")]


def wait_for(what, condition, seconds=30):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        try:
            found = condition()
        except (ET.ParseError, subprocess.SubprocessError):
            found = None
        if found:
            return found
        time.sleep(0.4)
    shot("failed")
    raise AssertionError(f"Timed out waiting for {what}; in front: {resumed_activity()}; shown: " + repr(
        [n.get("text") for n in screen_nodes() if n.get("text")][:20]))


def tap(node):
    left, top, right, bottom = (int(v) for v in node["bounds"].replace("][", ",").strip("[]").split(","))
    shell("input", "tap", str((left + right) // 2), str((top + bottom) // 2))


def chat_screens():
    """How many chat screens Android holds, on top of each other or in other tasks."""
    return sum(1 for line in shell("dumpsys", "activity", "activities").splitlines()
               if line.strip().startswith("* Hist") and ".ui.ThreadActivity" in line)


def become_the_sms_app():
    shell("cmd", "role", "add-role-holder", "android.app.role.SMS", PACKAGE)
    for permission in ("READ_CONTACTS", "READ_PHONE_STATE"):
        shell("pm", "grant", PACKAGE, "android.permission." + permission)
    shell("dumpsys", "deviceidle", "whitelist", "+" + PACKAGE)
    launcher()

    def list_shown():
        # First start: the soft key set-up may come up once; Back skips it.
        if "SoftkeyConfigActivity" in resumed_activity():
            key("BACK")
            time.sleep(1)
        return ".ui.MainActivity" in resumed_activity() and any(
            n.get("resource-id", "").endswith(":id/convoList") for n in screen_nodes())
    wait_for("the chat list as the default SMS app", list_shown, seconds=60)
    print("PASS: Messages is the default SMS app and shows its chat list", flush=True)


def open_from_notification(number, text):
    """A text comes in from the network; its notification is opened from the shade."""
    adb("emu", "sms", "send", number, text)
    shell("cmd", "statusbar", "expand-notifications")
    node = wait_for("the notification of " + text, lambda: next(
        (n for n in screen_nodes() if text in n.get("text", "")), None))
    tap(node)
    wait_for("the chat opened by the notification", lambda: ".ui.ThreadActivity" in resumed_activity() and any(
        n.get("package") == PACKAGE and text in n.get("text", "") for n in screen_nodes()))
    time.sleep(2)  # read marking


def back_after_notifications():
    """Owner's report: after opening chats from notifications, Back walked through every old chat screen."""
    shell("am", "force-stop", PACKAGE)  # the draft composer of the first check is still open
    become_the_sms_app()
    key("HOME")
    wait_for("the home screen", lambda: PACKAGE not in resumed_activity())
    for turn, number in enumerate(("2025550111", "2025550122", "2025550111", "2025550133")):
        open_from_notification(number, f"SyntheticText{turn}")
        print("chat screens open after notification", turn + 1, ":", chat_screens(), flush=True)
        key("HOME")  # leave the app without closing the chat, as with the red key
        wait_for("the home screen", lambda: PACKAGE not in resumed_activity())
    open_from_notification("2025550111", "SyntheticLast")
    held = chat_screens()
    key("BACK")
    time.sleep(2)
    first = resumed_activity()
    key("BACK")
    time.sleep(2)
    second = resumed_activity()
    print("chat screens:", held, "| after Back:", first, "| after Back again:", second, flush=True)
    assert held == 1, f"{held} chat screens are stacked"
    assert ".ui.MainActivity" in first, "Back did not land on the chat list: " + first
    assert PACKAGE not in second, "a second Back did not leave the app: " + second
    print("PASS: five chats opened from notifications; one Back left the chat, one more left the app")


def shot(name):
    os.makedirs(SHOTS, exist_ok=True)
    with open(os.path.join(SHOTS, name + ".png"), "wb") as out:
        subprocess.run(("adb", "exec-out", "screencap", "-p"), stdout=out, timeout=25, check=True)


def highlighted(root=None):
    """All texts inside the row the D-pad is on."""
    if root is None:
        root = ui_tree()
    for wanted in ("selected", "focused"):
        rows = [n for n in root.iter("node") if n.get(wanted) == "true" and n.get("package") == PACKAGE
                and not n.get("class", "").endswith(("ListView", "RecyclerView"))]
        if rows:
            return " | ".join(n.get("text") for n in rows[-1].iter("node") if n.get("text"))
    return ""


def dpad_to(text, press=True, first="DPAD_DOWN", exact=False):
    """Only arrows and OK, as on the phone."""
    seen = []
    previous = None
    unchanged = 0
    last_direction = None
    reversed_at_boundary = False
    directions = [first] * 25 + [("DPAD_UP" if first == "DPAD_DOWN" else "DPAD_DOWN")] * 25
    while directions:
        direction = directions.pop(0)
        try:
            root = ui_tree()
            now = highlighted(root)
            signature = tuple(tuple(sorted(n.attrib.items())) for n in root.iter("node")
                              if n.get("package") == PACKAGE)
        except (ET.ParseError, subprocess.SubprocessError):
            now, signature = "", None
        if signature and signature == previous and direction == last_direction:
            unchanged += 1
        else:
            unchanged = 0
        previous = signature
        # Two consecutive arrows that did not change anything in the app tree
        # establish an edge, so seek the other direction rather than sending
        # 25 redundant arrows. The opposite direction retains its full budget.
        if unchanged >= 2 and not reversed_at_boundary and now not in ("Cancel", "Not now"):
            direction = "DPAD_UP" if direction == "DPAD_DOWN" else "DPAD_DOWN"
            directions = [direction] * 25
            reversed_at_boundary = True
            unchanged = 0
        seen.append(now)
        if (now == text) if exact else (text in now):
            if press:
                key("DPAD_CENTER")
                time.sleep(1)
            return now
        # In a dialog Down lands on the first button; the others are beside it.
        # Still on Cancel after Right: it is the only button, so go back up through the choices.
        if now in ("Cancel", "Not now") and direction == "DPAD_DOWN":
            if seen.count(now) > 1:
                directions = ["DPAD_UP"] * 25
                direction = "DPAD_UP"
            else:
                direction = "DPAD_RIGHT"
        key(direction)
        last_direction = direction
        time.sleep(0.3)
    shot("failed")
    raise AssertionError(f"the arrows never reached {text!r}; they reached {sorted(set(seen))}")


PASSWORD = "2580"
ASKS = "Whitelist password"
# Words that are on the locked screens themselves, never on the pop-up in front of them.
INSIDE = ("Which chats to show", "Add a number or contact", "Change password",
          "Nothing here", "Blocked keywords", "Add keyword")


def open_filter_screen(name="ChatFilterActivity", *extras):
    # From the home screen, so that no earlier one of these screens is still unlocked.
    # A task of its own each time: Android would else only bring an older one of these to the front.
    key("HOME")
    wait_for("the home screen", lambda: PACKAGE not in resumed_activity())
    time.sleep(1)
    start("-f", "0x18000000", "-n", PACKAGE + "/com.shomer.messages.ui.settings." + name, *extras)
    wait_for(name, lambda: name in resumed_activity())


def type_password(text):
    """On the keys, then OK. The field has the cursor from the start."""
    shell("input", "text", text)
    shown = on_screen()
    assert text not in shown, "the password can be read on the screen: " + shown
    key("DPAD_CENTER")


def asked(title=ASKS):
    wait_for(title, lambda: title in on_screen())
    shown = on_screen()
    for word in INSIDE:
        assert word not in shown, f"{word!r} shows before the password: {shown}"


def note(text):
    wait_for(text, lambda: text in on_screen())


def filter_menu_visible():
    """Check the actual unlocked list, even when Change password is focused.
    The extra keyword row can scroll the first mode label off the Flip 2 screen.
    Never accept the activity title (also present in the password dialog) alone.
    """
    def visible():
        shown = on_screen()
        return ("ChatFilterActivity" in resumed_activity()
                and ASKS not in shown and "Wrong password" not in shown
                and "Type it again" not in shown and "New password" not in shown
                and any(label in shown for label in
                        ("Which chats to show", "Blocked keywords", "Change password")))
    wait_for("unlocked whitelist and blacklist menu", visible)


def filter_screen(name="ChatFilterActivity", *extras, password=None):
    """Opens one of the locked screens, as every time with the password."""
    open_filter_screen(name, *extras)
    asked()
    type_password(password or PASSWORD)
    wait_for("the screen behind the password", lambda: ASKS not in on_screen() and "Checking" not in on_screen()
             and name in resumed_activity())
    time.sleep(1)


def closed():
    wait_for("the settings to close", lambda: "ChatFilter" not in resumed_activity())


def change_password(old, new, *pictures):
    dpad_to("Change password")
    note(ASKS)
    type_password(old)
    note("New password")
    if pictures:
        shot(pictures[0])
    type_password(new)
    note("Type it again")
    type_password(new)
    wait_for("the change", lambda: "Type it again" not in on_screen() and "Saving" not in on_screen())
    filter_menu_visible()


def whitelist_password():
    """All original password checks, in sequence in the serial walk."""
    password_initial()
    password_changes()
    password_lockout()


def password_initial():
    """First setup, wrong/right password, process restart, and sleep."""
    open_filter_screen()
    asked("New password")
    shot("password-1-first")
    key("BACK")
    closed()
    for name in ("ChatFilterListActivity", "ChatFilterActivity"):
        open_filter_screen(name)
        asked("New password")
    type_password("12")
    note("Too short")
    shell("input", "keyevent", "KEYCODE_DEL", "KEYCODE_DEL")
    type_password("2580")
    asked("Type it again")
    shot("password-2-again")
    type_password("2581")
    note("not the same")
    asked("New password")
    shot("password-3-not-the-same")
    type_password("2580")
    asked("Type it again")
    type_password("2580")
    filter_menu_visible()
    shot("password-4-set")
    print("PASS: the first opening asks for a new password twice; too short, not the same and Back set nothing", flush=True)

    open_filter_screen()
    asked()
    shot("password-5-asks")
    type_password("1111")
    note("Wrong password")
    shot("password-6-wrong")
    key("BACK")
    closed()
    for name in ("ChatFilterListActivity", "ChatFilterActivity"):
        open_filter_screen(name)
        asked()
    dpad_to("Cancel")
    closed()
    shell("am", "force-stop", PACKAGE)
    open_filter_screen()
    asked()
    type_password("2580")
    filter_menu_visible()
    print("PASS: asked again after leaving and after the app was stopped; a wrong one does not open, the right one does", flush=True)

    key("SLEEP")
    time.sleep(3)
    key("WAKEUP")
    shell("wm", "dismiss-keyguard")
    time.sleep(3)
    shown = on_screen()
    for word in INSIDE:
        assert word not in shown, "still open after the screen went off: " + shown
    print("PASS: the screen going off locks the settings", flush=True)


def password_changes():
    filter_screen()
    dpad_to("Change password")
    note(ASKS)
    shot("password-7-change-asks-present")
    type_password("9999")
    note("Wrong password")
    key("BACK")
    filter_menu_visible()
    dpad_to("Change password")
    note(ASKS)
    type_password("2580")
    note("New password")
    key("BACK")
    filter_screen()  # still the old one: an unfinished change changed nothing
    change_password("2580", "3691", "password-8-change-new")
    open_filter_screen()
    asked()
    type_password("2580")
    note("Wrong password")
    type_password("3691")
    filter_menu_visible()
    print("PASS: the password changes only after the present one; the old one is refused afterwards", flush=True)

    dpad_to("Change password")
    note(ASKS)
    type_password("3691")
    note("New password")
    dpad_to("Use letters")
    note("Use digits")
    shot("password-9-letters")
    type_password("shomer7")
    note("Type it again")
    type_password("shomer7")
    filter_menu_visible()
    open_filter_screen()
    asked()
    note("Use digits")
    type_password("shomer7")
    filter_menu_visible()
    change_with_digits()
    print("PASS: a password with letters works, and the field then starts with letters", flush=True)
    assert_password_storage()


def assert_password_storage():
    kept = shell("cat", f"/data/data/{PACKAGE}/shared_prefs/chat_filter_lock.xml")
    assert "hash" in kept and "salt" in kept and "2580" not in kept.replace("rounds", ""), kept
    found = shell(f"grep -rl shomer7 /data/data/{PACKAGE} || true")
    assert not found, "the password is written down in " + found
    log = adb("logcat", "-d")
    assert "shomer7" not in "".join(l for l in log.splitlines(True) if "input" not in l), "the password is in the log"
    print("PASS: the app's files hold only a salted hash, and the log holds no password", flush=True)


def password_lockout():
    open_filter_screen()
    asked()
    for turn in range(5):
        type_password(f"000{turn}")
        note("Wrong password" if turn < 4 else "Too many wrong tries")
        time.sleep(0.5)
    shot("password-10-wait")
    shell("am", "force-stop", PACKAGE)
    open_filter_screen()
    note("Too many wrong tries")
    type_password("2580")
    time.sleep(2)
    shown = on_screen()
    assert not any(word in shown for word in INSIDE), "the right password opened during the wait"
    wait_for("the end of the wait", lambda: "Too many wrong tries" not in on_screen(), seconds=60)
    key("BACK")
    closed()
    filter_screen()
    print("PASS: five wrong tries bring a wait that outlives the app; afterwards the right one opens", flush=True)
    assert_password_storage()


def protected_keywords():
    """Keyword management uses the same password, not the old unprotected list."""
    keyword = "SyntheticProtectedKeyword"
    app_settings("Blocked & hidden")
    # Both remaining items fit on the Flip 2; the old rule editor is gone.
    shown = on_screen()
    assert "Blocked words" not in shown and "Blocked keywords" not in shown, shown

    app_settings("Whitelist and blacklist")
    asked()
    type_password(PASSWORD)
    filter_menu_visible()
    dpad_to("Blocked keywords")
    wait_for("keyword editor inside the unlocked group",
             lambda: "KeywordsActivity" in resumed_activity() and "Add keyword" in on_screen())
    assert ASKS not in on_screen(), "a second password was required inside the same protected group"
    assert keyword not in on_screen(), "the synthetic rule must not exist before this test"
    added = False
    try:
        dpad_to("Add keyword")
        shell("input", "text", keyword)
        dpad_to("Add")
        added = True
        note(keyword)
        dpad_to(keyword)
        dpad_to("Case sensitive: off")
        wait_for("changed keyword case option", lambda: keyword in on_screen() and "Aa" in on_screen())

        # Root can explicitly start a non-exported activity in this disposable
        # emulator; even this route must not reveal its rule without the password.
        open_filter_screen("KeywordsActivity")
        asked()
        assert keyword not in on_screen(), "the rule appeared before authentication"
        type_password("9999")
        note("Wrong password")
        assert keyword not in on_screen(), "an incorrect password revealed the rule"
        key("BACK")
        wait_for("keyword screen closed", lambda: "KeywordsActivity" not in resumed_activity())
        filter_screen("KeywordsActivity")
        note(keyword)
        assert "Aa" in on_screen(), "the authenticated rule did not retain its setting"
    finally:
        if added:
            # Remove exactly our fixture and leave the original filter mode and
            # rules unchanged for the remaining smoke suite.
            if "KeywordsActivity" not in resumed_activity() or keyword not in on_screen():
                filter_screen("KeywordsActivity")
            if keyword in on_screen():
                dpad_to(keyword)
                dpad_to("Remove")
                note("Remove keyword")
                dpad_to("Remove")
                wait_for("synthetic keyword removed", lambda:
                         "KeywordsActivity" in resumed_activity() and "Add keyword" in on_screen()
                         and keyword not in on_screen())
    print("PASS: blocked keywords are password-protected; normal add/edit/remove and direct launch work", flush=True)


def scheduled_reply_editor():
    """Use only D-pad navigation and type solely the synthetic reply message."""
    fixture = "SyntheticScheduleReply"

    def open_manager():
        app_settings("Auto-reply", "Scheduled replies")
        note("Add a schedule")

    def focused_step(field):
        for node in screen_nodes():
            if node.get("package") == PACKAGE and node.get("focused") == "true":
                desc = node.get("content-desc", "")
                if desc.startswith(field + ":"):
                    return desc
        return None

    def adjust_step(field):
        for _ in range(5):
            before = focused_step(field)
            if before:
                break
            key("DPAD_DOWN")
            time.sleep(.3)
        else:
            raise AssertionError("Picker did not focus " + field + ": " + on_screen())
        key("DPAD_RIGHT")
        def changed():
            current = focused_step(field)
            return current and current != before
        wait_for("changed " + field + " by Right", changed)
        key("DPAD_CENTER")

    open_manager()
    assert fixture not in on_screen(), "synthetic schedule already exists"
    dpad_to("Add a schedule")
    dpad_to("Repeat: Daily", press=False, first="DPAD_UP")
    dpad_to("Start time")
    adjust_step("Hour")
    dpad_to("Repeat: Daily", press=False, first="DPAD_UP")
    dpad_to("End time")
    adjust_step("Minute")
    dpad_to("Repeat: Daily", press=False, first="DPAD_UP")

    dpad_to("Repeat")
    for choice in ("Daily", "Selected days (weekly)", "Once", "Monthly"):
        dpad_to(choice, press=False)
    dpad_to("Once", first="DPAD_UP")
    note("Start date")
    adjust_step("Day")
    dpad_to("Repeat: Once", press=False, first="DPAD_UP")

    dpad_to("Repeat")
    dpad_to("Selected days (weekly)")
    note("Days of the week")
    # At least one of Sunday and Monday was not the default selected day.
    dpad_to("Sunday")
    dpad_to("Monday")
    dpad_to("OK")
    dpad_to("Repeat: Selected days (weekly)", press=False, first="DPAD_UP")

    dpad_to("Repeat")
    dpad_to("Monthly")
    note("Day of month")
    adjust_step("Day")
    dpad_to("Repeat: Monthly", press=False, first="DPAD_UP")
    dpad_to("Reply message")
    shell("input", "text", fixture)
    wait_for("typed schedule message in its native editor", lambda:
             any(n.get("class", "").endswith("EditText") and n.get("text") == fixture
                 for n in screen_nodes()))
    dpad_to("OK", exact=True)
    dpad_to("Reply message: " + fixture, press=False)
    dpad_to("Save")
    wait_for("saved monthly schedule", lambda: fixture in on_screen() and "Monthly" in on_screen())
    # Close the manager and re-enter settings: the schedule is persisted, not
    # merely a dialog draft. Then edit and remove exactly our synthetic rule.
    key("BACK")
    open_manager()
    note(fixture)
    dpad_to(fixture)
    note("Edit schedule")
    dpad_to("Repeat")
    dpad_to("Daily")
    dpad_to("Repeat: Daily", press=False, first="DPAD_UP")
    dpad_to("Save")
    wait_for("edited schedule", lambda: fixture in on_screen() and "Daily" in on_screen())
    dpad_to(fixture)
    dpad_to("Delete schedule")
    note("Delete this scheduled reply?")
    dpad_to("Delete schedule")
    wait_for("removed schedule", lambda: "Add a schedule" in on_screen() and fixture not in on_screen())
    print("PASS: native auto-reply recurrence editor, D-pad time/date fields, save, edit and delete", flush=True)


def change_with_digits():
    dpad_to("Change password")
    note(ASKS)
    type_password("shomer7")
    note("New password")
    dpad_to("Use digits")
    note("Use letters")
    type_password(PASSWORD)
    note("Type it again")
    type_password(PASSWORD)
    filter_menu_visible()


def shade():
    """Texts of this app's notifications that Android holds."""
    dump = shell("dumpsys", "notification", "--noredact")
    return dump[:dump.find("mArchive")] if "mArchive" in dump else dump


def message_cards():
    """Every notification of this app that Android shows now, as one text ('' when there is none)."""
    return "\n".join(part for part in shade().split("NotificationRecord(")[1:] if "pkg=" + PACKAGE + " " in part)


def clear_cards():
    """Mark everything read, as the notification's own button does. With several unread chats the
    card carries only a count, which would hide whether the next text rang."""
    shell("am", "broadcast", "-n", PACKAGE + "/com.shomer.messages.notify.MarkReadReceiver", "--el", "convo_id", "-2")
    wait_for("no notification left", lambda: not message_cards())


def receive(number, text, heard, clear=True, projected=None):
    if clear:
        clear_cards()
    adb("emu", "sms", "send", number, text)
    if heard:
        expected = text if projected is None else projected
        wait_for("the notification of " + expected, lambda: expected in message_cards())
        if projected is not None:
            cards = message_cards()
            assert text not in cards and "Your verification code is" not in cards, "raw filtered notification: " + cards[:1500]
    else:
        wait_for("the text in the store of " + text, lambda: text in shell(
            "content", "query", "--uri", "content://sms", "--projection", "body"), seconds=30)
        time.sleep(4)
        assert not message_cards(), "a filtered chat made a notification: " + message_cards()[:1500]
    print("PASS:", "rang" if heard else "stayed silent", "-", repr(text), "from", number, flush=True)


def open_list():
    """The chat list, once it has been read from the storage."""
    launcher()
    wait_for("the chat list", lambda: ".ui.MainActivity" in resumed_activity())
    wait_for("the chats to be read", lambda: "Opening Messages storage" not in on_screen(), seconds=60)
    time.sleep(3)


def list_opens_every_time(times=60):
    """A new chat list in a Messages that is already running must never stay on the opening line."""
    stuck = 0
    for number in range(times):
        # 0x10008000: a new task without the old screens, so the list is made anew in the same process.
        start("-f", "0x10008000", "-n", PACKAGE + "/com.shomer.messages.ui.MainActivity")
        time.sleep(1)
        shown = on_screen()
        if "Opening Messages storage" in shown:
            time.sleep(4)
            shown = on_screen()
        if "Opening Messages storage" in shown:
            stuck += 1
            print(f"stuck on opening the storage, time {number + 1}", flush=True)
            shot("stuck-opening")
    assert stuck == 0, f"the chat list stayed on 'Opening Messages storage' {stuck} of {times} times"
    print(f"PASS: the chat list opened {times} of {times} times in a running Messages", flush=True)


def list_texts():
    """Every text of the whole list: the small screen shows only a few rows at a time."""
    open_list()
    seen = [on_screen()]
    for _ in range(5):
        shell("input", "keyevent", "KEYCODE_DPAD_DOWN", "KEYCODE_DPAD_DOWN")
        time.sleep(0.5)
        seen.append(on_screen())
    shell("input", "keyevent", *["KEYCODE_DPAD_UP"] * 14)
    time.sleep(1)
    return " | ".join(seen)


ADD_ROW = "Add number"
NO_RESULTS = "No results"


def on_screen():
    return " | ".join(n.get("text") for n in screen_nodes() if n.get("text") and n.get("package") == PACKAGE)


def assert_nothing_unlisted(shown):
    for word in ("0122", "Unlisted", "0144", "stranger", "Big sale"):
        assert word not in shown, f"{word!r} shows although it is not on the whitelist: {shown}"


def add_number(number, *pictures):
    """Types a number into the whitelist, as one would on the keypad."""
    dpad_to("Add a number or contact")
    shell("input", "text", number)
    time.sleep(1)
    if pictures:
        shot(pictures[0])
    dpad_to(ADD_ROW)
    if pictures:
        shot(pictures[1])
    dpad_to("Save")
    time.sleep(2)
    assert number[-4:] in on_screen(), "not on the list: " + on_screen()


def search(term, picture, wants=None):
    start("-f", "0x18000000", "-n", PACKAGE + "/com.shomer.messages.ui.SearchActivity", "--es", "query", f"'{term}'")
    wait_for("the search", lambda: "SearchActivity" in resumed_activity())
    if wants:
        wait_for(wants + " in the search", lambda: wants in on_screen())
    else:
        wait_for("an empty search", lambda: NO_RESULTS in on_screen())
    shot(picture)
    if term in ("Listed", "hello"):
        assert_nothing_unlisted(on_screen())


def whitelist_and_blacklist():
    whitelist_arrivals()
    whitelist_projection()
    whitelist_restore_visibility()
    blacklist_and_write()


def whitelist_arrivals():
    filter_screen()
    shot("filter-1-off")
    dpad_to("Which chats to show")
    shot("filter-2-modes")
    dpad_to("Only the whitelist")
    shot("filter-3-empty-whitelist")
    dpad_to("Start empty")
    time.sleep(2)
    shot("filter-4-whitelist-on")
    filter_screen("ChatFilterListActivity")
    shot("filter-5-list-empty")
    assert "Add from my chats" not in on_screen(), "the pick list of all chats is offered while the whitelist is on"
    add_number("2025550111", "filter-6-type-number", "filter-7-number-chosen")
    shot("filter-8-list")
    key("HOME")
    receive("2025550111", "Listed one says hello", heard=True)
    receive("2025550122", "Unlisted one says hello", heard=False)
    receive("2025550144", "A stranger wants to sell you something", heard=False)
    extended_code_body = ("Your verification code for Example is (692480), in order to finish signing in. "
                          "PRIVATE_FOOTER: never forward this text. Reference number 873621.")
    receive("72645", extended_code_body, heard=True, projected="692480")
    assert "PRIVATE_FOOTER" not in message_cards() and "873621" not in message_cards(), message_cards()[:1500]
    receive("72645", "Your verification code is 481920", heard=True, projected="481920")
    # Two chats unread, one of them the code's: one card with the count, and a filtered text does not add to it.
    adb("emu", "sms", "send", "2025550111", "Listed one again")
    wait_for("the card with the count", lambda: "2 new messages" in message_cards())
    adb("emu", "sms", "send", "2025550122", "Unlisted one again")
    time.sleep(8)
    assert "2 new messages" in message_cards(), message_cards()[:1500]
    shell("cmd", "statusbar", "expand-notifications")
    time.sleep(2)
    shot("filter-8b-count-card")
    shell("cmd", "statusbar", "collapse")
    print("PASS: the count card counts the listed chat and the code, not the filtered text", flush=True)
    receive("72645", "Big sale at our store today", heard=False)


def whitelist_projection():
    shown = list_texts()
    shot("filter-9-main")
    assert "Listed one" in shown and "481920" in shown, shown
    assert_nothing_unlisted(shown)

    search("Listed", "filter-10-search-listed", wants="Listed one says hello")
    search("hello", "filter-10b-search-hello", wants="Listed one says hello")
    search("0122", "filter-10c-search-number")
    search("stranger", "filter-10d-search-text")
    search("Big sale", "filter-10e-search-code-sender")
    search("692480", "filter-10e-search-extended-code", wants="692480")
    assert "PRIVATE_FOOTER" not in on_screen() and "873621" not in on_screen(), on_screen()
    search("PRIVATE_FOOTER", "filter-10e-search-hidden-code-footer")
    search("873621", "filter-10e-search-hidden-reference")
    search("481920", "filter-10e-search-code-only", wants="481920")
    assert "Your verification code is" not in on_screen(), on_screen()
    search("verification", "filter-10e-search-code-prose")
    print("PASS: search finds the listed chat and the exact admitted code, but no filtered message prose", flush=True)

    filter_screen()
    shot("filter-10f-settings")
    shown = on_screen()
    for _ in range(8):
        key("DPAD_DOWN")
    shown += on_screen()
    assert "Allow verification codes" in shown and "Filtered chats" not in shown, shown
    assert_nothing_unlisted(shown)
    # No -W: this screen closes itself before it draws, and -W would wait for a drawing that never comes.
    output = shell("am", "start", "-f", "0x18000000", "-n", PACKAGE + "/com.shomer.messages.ui.settings.FilteredChatsActivity")
    assert "Starting:" in output and "Error" not in output, output
    time.sleep(3)
    assert "FilteredChatsActivity" not in resumed_activity(), "Filtered chats opened while the whitelist is on"
    print("PASS: the settings do not name the unlisted chats and Filtered chats does not open", flush=True)

    open_list()
    dpad_to("481920")
    wait_for("the chat with the code", lambda: ".ui.ThreadActivity" in resumed_activity() and "481920" in on_screen())
    shot("filter-10g-code-chat")
    assert_nothing_unlisted(on_screen())
    assert "Your verification code is" not in on_screen() and "PRIVATE_FOOTER" not in on_screen(), on_screen()
    key("BACK")
    print("PASS: the chat of the code's sender shows only the code and not its other text", flush=True)


def whitelist_restore_visibility():
    filter_screen("ChatFilterListActivity")
    add_number("72645")
    add_number("2025550144")
    shown = list_texts()
    shot("filter-10h-after-adding")
    assert "stranger" in shown and "Big sale" in shown, "the added chats did not come back: " + shown
    assert "0122" not in shown, shown
    dpad_to("Big sale")
    wait_for("the whole chat of the added sender", lambda: "Big sale" in on_screen() and
             "Your verification code is 481920" in on_screen())
    shot("filter-10i-whole-chat")
    key("BACK")
    print("PASS: after adding the numbers both chats show again, with every text that came in meanwhile", flush=True)
    filter_screen("ChatFilterListActivity")
    dpad_to("72645")
    dpad_to("Remove from whitelist")
    time.sleep(2)
    filter_screen()
    dpad_to("Allow verification codes")
    time.sleep(1)
    key("HOME")
    receive("72645", "Your verification code is 775533", heard=False)
    shown = list_texts()
    shot("filter-10j-codes-off")
    assert "72645" not in shown and "775533" not in shown and "481920" not in shown, "codes are off but show: " + shown
    filter_screen()
    dpad_to("Which chats to show")
    dpad_to("All chats (off)")
    time.sleep(2)
    shown = list_texts()
    shot("filter-10k-whitelist-off")
    for word in ("Unlisted one", "stranger", "775533", "Listed one"):
        assert word in shown, f"{word!r} did not come back with the whitelist off: {shown}"
    save_settings_file()  # it says: whitelist off
    print("PASS: with the whitelist off every chat is back, with the texts that came in meanwhile", flush=True)


def blacklist_and_write():
    filter_screen()
    dpad_to("Which chats to show")
    dpad_to("All but the blacklist")
    time.sleep(2)
    shot("filter-11-blacklist-on")
    shown = list_texts()
    assert "Unlisted one" in shown and "775533" in shown, "chats did not come back: " + shown
    key("HOME")
    receive("2025550122", "Nobody is blacklisted yet", heard=True)
    filter_screen("ChatFilterListActivity", "--ez", "whitelist", "false")
    dpad_to("Add from my chats")
    dpad_to("0122")
    dpad_to("Add")
    time.sleep(2)
    shot("filter-12-blacklist")
    key("HOME")
    receive("2025550122", "Now blacklisted", heard=False)
    receive("2025550133", "Not on the blacklist", heard=True)
    shown = list_texts()
    assert "0122" not in shown, "a blacklisted chat is in the main list: " + shown
    filter_screen("FilteredChatsActivity")
    shot("filter-13-filtered-chats")
    assert "Now blacklisted" in on_screen(), on_screen()
    launcher()
    time.sleep(2)
    blocked = shell("content", "query", "--uri", "content://com.android.blockednumber/blocked")
    assert "No result" in blocked, "the phone's own block list was touched: " + blocked
    print("PASS: whitelist, codes, filtered chats and blacklist mode, by arrows and OK; the phone's block list is untouched")
    writing_to_an_unlisted_number()


def writing_to_an_unlisted_number():
    filter_screen()
    dpad_to("Which chats to show")
    dpad_to("Only the whitelist")
    time.sleep(2)
    start("-f", "0x18000000", "-a", "android.intent.action.SENDTO", "-d", "smsto:2025550155?body=Writing-first", "-p", PACKAGE)
    wait_for("the composer", lambda: "Writing-first" in on_screen())
    # This emulator counts as a touch phone without soft keys, so Messages shows a Send button
    # instead of its soft-key bar; on the Flip 2 the right soft key sends.
    tap(wait_for("the Send button", lambda: [n for n in screen_nodes() if n.get("text") == "Send"])[0])
    # A send is now denied, not silently queued behind a whitelist-add prompt.
    # Wait for the admission attempt to settle back into an editable draft.
    time.sleep(4)
    wait_for("the original blocked draft to remain editable", lambda:
        ".ui.ComposeActivity" in resumed_activity() and any(
            n.get("text") == "Writing-first" and n.get("enabled") == "true"
            for n in resource(snapshot(), "bodyInput")), seconds=60)
    shot("filter-14-writing-blocked-draft")
    assert "Writing-first" not in shell("content", "query", "--uri", "content://sms",
                                          "--projection", "body"), "blocked draft entered the SMS provider"
    shown = list_texts()
    assert "0155" not in shown and "Writing-first" not in shown, shown
    filter_screen("ChatFilterListActivity")
    add_number("2025550155")
    # Authorization changed, but the rejected draft must not spontaneously send.
    time.sleep(4)
    assert "Writing-first" not in shell("content", "query", "--uri", "content://sms",
                                          "--projection", "body"), "adding the number replayed the draft"
    print("PASS: sending to an unlisted number preserves the editable draft, never queues SMS, and is not replayed by adding the number")


def app_settings(*rows):
    key("HOME")
    start("-f", "0x10008000", "-n", PACKAGE + "/com.shomer.messages.ui.settings.SettingsActivity")
    time.sleep(2)
    for row in rows:
        dpad_to(row)
        time.sleep(2)


def save_settings_file():
    app_settings("Backup & restore", "Save settings")
    time.sleep(3)
    shot("password-11-settings-file-saved")
    print("the settings file:", on_screen(), flush=True)


def key_devices():
    """The emulator's keyboards that have an Enter key (it is an OK key for Messages)."""
    found, device = [], None
    for line in shell("getevent", "-pl").splitlines():
        if "add device" in line:
            device = line.split(":")[-1].strip()
        elif device and re.search(r"\bKEY_ENTER\b", line) and device not in found:
            found.append(device)
    return found


def hold_ok(chat):
    """OK held for a second and a half, on a chat of the list; says how it was done.

    Not with 'input keyevent --longpress': it sends down, repeat and up at once, and a row counts the time itself.
    """
    def chat_menu():
        return ".ui.MainActivity" in resumed_activity() and "Pin" in on_screen().split(" | ")

    for device in key_devices():
        open_list()
        dpad_to(chat, press=False)
        shell(f"sendevent {device} 1 28 1; sendevent {device} 0 0 0; sleep 1.5; "
              f"sendevent {device} 1 28 0; sendevent {device} 0 0 0")
        time.sleep(2)
        if chat_menu():
            print("PASS: the chat's menu opened by HOLDING THE OK / ENTER KEY on", device, flush=True)
            return
        print("holding Enter on", device, "gave", resumed_activity(), on_screen()[:200], flush=True)
    # Fallback only: a finger held on the chat. It does not prove the key.
    open_list()
    x1, y1, x2, y2 = map(int, re.findall(r"\d+", next(
        n.get("bounds") for n in screen_nodes() if chat in (n.get("text") or ""))))
    x, y = str((x1 + x2) // 2), str((y1 + y2) // 2)
    shell("input", "swipe", x, y, x, y, "1500")
    time.sleep(2)
    print("FALLBACK: the chat's menu opened by a finger held on it, not by the key", flush=True)
    assert chat_menu(), "no way of holding opened the chat's menu: " + on_screen()


def chat_menu_entry(chat, entry):
    """Holds OK on a chat, Notifications, the entry."""
    hold_ok(chat)
    dpad_to("Notifications")
    dpad_to(entry)


def list_file():
    return shell("cat", f"/data/data/{PACKAGE}/shared_prefs/{PACKAGE}_preferences.xml")


def the_chats_own_menu():
    """A chat's own menu does not get around the password."""
    before = list_file()
    assert '"chat_filter_mode">whitelist' in before, before[:3000]
    chat_menu_entry("0111", "Remove from whitelist")
    dpad_to("Remove")
    note(ASKS)
    shot("password-12-chat-menu")
    type_password("1111")
    note("Wrong password")
    key("BACK")
    time.sleep(1)
    assert "2025550111" in list_file().split("chat_whitelist")[1].split("</set>")[0], "removed without the password"
    chat_menu_entry("0111", "Remove from whitelist")
    dpad_to("Remove")
    note(ASKS)
    type_password(PASSWORD)
    time.sleep(3)
    assert "2025550111" not in list_file().split("chat_whitelist")[1].split("</set>")[0], "not removed with the password"
    print("PASS: a chat's own menu changes the whitelist only with the password", flush=True)


def whitelisted():
    return sorted(re.findall(r"<string>(.*?)</string>", list_file().split('"chat_whitelist"')[1].split("</set>")[0]))


def a_settings_file():
    listed = whitelisted()
    assert listed, "nothing on the whitelist to lose"
    # Without Android's file picker, as on a phone that has none, Messages lists its own saved files.
    # Music and Gallery offer themselves for any file too. The type is quoted for the phone's shell.
    installed = re.findall(r"package:(\S+)", shell("pm", "list", "packages"))
    pickers = {p for p in installed if re.search(r"documentsui|gallery|music|soundpicker", p)}
    for action in ("OPEN_DOCUMENT", "GET_CONTENT"):
        pickers |= set(re.findall(r"([\w.]+)/[\w.$]+", shell(
            f"cmd package query-activities --brief -a android.intent.action.{action} "
            "-c android.intent.category.OPENABLE -t '*/*'"))) & set(installed)
    pickers.discard(PACKAGE)
    print("file pickers switched off for this:", sorted(pickers), flush=True)
    for picker in pickers:
        shell("pm", "disable-user", "--user", "0", picker)
    saved = shell("cat /sdcard/Download/Messages/Settings/nova-settings-*.json")
    assert re.search(r'chat_filter_mode"[^}]{0,60}"off"', saved), "the file does not say 'off': " + saved[:3000]
    app_settings("Backup & restore", "Restore settings")
    note("nova-settings")
    dpad_to("nova-settings")
    # The parent list also has a Restore row. Do not accept it as the
    # confirmation button; wait until the chosen file's confirmation exists.
    note("Put back the settings from")
    dpad_to("Restore", exact=True, press=False)
    assert "Put back the settings from" in on_screen(), "Restore focus lost the exact file confirmation"
    key("DPAD_CENTER")
    def protected_restore_feedback():
        shown = on_screen()
        return "blacklist" in shown and "left unchanged" in shown
    try:
        wait_for("completed settings restore with protected options notice", protected_restore_feedback, seconds=60)
    except AssertionError:
        # Separate a failed restore from a missing acknowledgement; never
        # replace the required protected-options notice with a disk-only check.
        state = ET.fromstring(list_file())
        print("restore durable theme/mode:", [(n.get("name"), n.text) for n in state
              if n.get("name") in ("theme", "chat_filter_mode")], flush=True)
        raise
    shot("password-13-settings-file-restored")
    print("after restoring the settings file:", on_screen(), flush=True)
    assert '"chat_filter_mode">whitelist' in list_file(), "a settings file turned the whitelist off"
    assert whitelisted() == listed, f"a settings file changed the whitelist: {listed} -> {whitelisted()}"
    # The appearance setting is restored durably while the protected-settings
    # notice stays on screen; acknowledge it before the activity redraws.
    import json
    saved_theme = json.loads(saved)["prefs"].get("theme", {}).get("v")
    if saved_theme is not None:
        assert f'"theme">{saved_theme}<' in list_file(), "saved appearance was not restored"
    dpad_to("OK", exact=True)
    if saved_theme is not None:
        wait_for("saved theme stays applied after acknowledgement",
                 lambda: f'"theme">{saved_theme}<' in list_file())
    for picker in pickers:
        shell("pm", "enable", picker)
    print("PASS: a settings file that says 'off' does not turn the whitelist off", flush=True)


def texts_in_android():
    return shell("content", "query", "--uri", "content://sms", "--projection", "_id").count("Row:")


def clearing_the_data():
    """Not a feature: what Android's own 'Clear data' does to the lock, for the owner to know."""
    before = texts_in_android()
    assert before > 5, before
    print("clear data:", shell("pm", "clear", PACKAGE))
    time.sleep(3)
    open_filter_screen()
    asked("New password")
    print("FACT: after clearing the data the password is gone and a new one is asked for", flush=True)
    print("FACT: texts in Android's own store before and after:", before, texts_in_android(), flush=True)
    print("FACT: SMS app after clearing:", shell("settings", "get", "secure", "sms_default_application").strip(), flush=True)
    assert texts_in_android() == before, "texts were lost"
    become_the_sms_app()
    time.sleep(8)
    shown = list_texts()
    shot("password-14-after-clear-data")
    assert "0122" in shown, "the unlisted chat did not come back: " + shown
    print("FACT: after clearing the data every chat shows, the unlisted ones too: the whitelist is gone", flush=True)


if __name__ == "__main__":
    main()
