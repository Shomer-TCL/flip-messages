"""Real release entry points on disposable emulator; no network or outbound SMS."""
import sys, time, re
from pathlib import Path
sys.path.insert(0,str(Path(__file__).resolve().parents[1]/"ci"))
import android_smoke as s
s.PACKAGE="com.shomer.messages"

def run():
    assert s.shell("getprop","ro.kernel.qemu")=="1"
    s.hide_soft_keyboard()
    s.become_the_sms_app()
    # AOSP emulator reports touch phone. Match the existing hardware-keypad
    # fixture used by the already verified native softkey group.
    s.soft_key_bar("always")
    s.open_list()
    assert s.labels()==("Options","New msg"),s.labels()
    # Existing release's native delivery journey, through emulator modem only.
    s.key("HOME")
    for number, body in (("2025550111","ProfileSynthetic Alpha"),("2025550122","ProfileSynthetic Beta"),("2025550111","ProfileSynthetic Gamma")):
        # s.receive() uses a nonexported MarkReadReceiver; avoid direct broadcast
        # and simply emu-inject and verify persisted provider delivery.
        s.adb("emu","sms","send",number,body)
        s.wait_for("synthetic SMS in provider", lambda:body in s.shell("content","query","--uri","content://sms","--projection","body"),seconds=35)
    s.open_list()
    s.wait_for("seed conversations visible",lambda:"ProfileSynthetic" in s.on_screen(),seconds=35)
    for i in range(4):
        # A fresh cold process, actual list, existing thread, draft entry, real search.
        pid=s.shell("pidof",s.PACKAGE)
        assert re.fullmatch(r"[0-9]+",pid),pid
        s.shell("kill","-USR1",pid)
        time.sleep(2)
        s.shell("am","force-stop",s.PACKAGE)
        s.open_list()
        s.wait_for("fixture list",lambda:"ProfileSynthetic" in s.on_screen(),seconds=30)
        s.open_chat()
        s.wait_for("existing message in thread",lambda:"ProfileSynthetic" in s.on_screen(),seconds=30)
        s.shell("input","text","TestDraft")
        s.box_is("TestDraft")
        s.menu("Clear text")
        s.box_is("")
        s.key("BACK")
        s.open_list()
        s.key("SOFT_LEFT")
        time.sleep(1)
        s.dpad_to("Search",exact=True)
        s.wait_for("search activity",lambda:"SearchActivity" in s.resumed_activity())
        s.shell("input","text","ProfileSynthetic")
        s.wait_for("search returned fixture",lambda:"ProfileSynthetic" in s.on_screen() and bool(s.resource(s.screen_nodes(),"resultList")),seconds=35)
        # Verify result content, not merely the typed query.
        s.wait_for("matching message",lambda:"Gamma" in s.on_screen() or "Beta" in s.on_screen() or "Alpha" in s.on_screen(),seconds=35)
        s.key("BACK")
        s.open_list()
        s.draft_entry()
        # Never press Send. Exit using actual Back. Reopen list next iteration.
        s.key("BACK")
        s.open_list()
        print(f"PASS: journey {i+1}: list / existing thread / unsent draft / search / external composer",flush=True)
    s.shot("capture-final")
    # ProfileSaver flush is handled by the shell immediately after this.
run()
