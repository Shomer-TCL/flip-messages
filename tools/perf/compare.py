"""Exact retained R8 release versus shipped Messages; disposable Android 11 only."""
import hashlib, json, os, pathlib, re, statistics, subprocess, sys, time, zipfile
sys.path.insert(0,str(pathlib.Path(__file__).resolve().parents[1]/"ci"))
import android_smoke as s
from filter_profile import filter_profile
s.PACKAGE="com.shomer.messages"
P=s.PACKAGE
OUT=pathlib.Path(os.environ["RUNNER_TEMP"])/"profile-comparison"
OUT.mkdir(exist_ok=True)
BASE=pathlib.Path(sys.argv[1]); CAND=pathlib.Path(sys.argv[2])
assert hashlib.sha256(BASE.read_bytes()).hexdigest()=="62317b10ee0f510a69471286c02cd2afe6915921a1b84787a228b2989624f69a"
assert s.shell("getprop","ro.kernel.qemu")=="1" and s.shell("getprop","ro.build.version.sdk")=="30"
# Natural first launch uses the shipped old APK and exact test-signed candidate.
# Controlled DM arms use the same throwaway certificate for both, with byte
# equality for every non-signature APK member (including all DEX/profile inputs).
def payload(path):
    with zipfile.ZipFile(path) as z:
        return {n:hashlib.sha256(z.read(n)).hexdigest() for n in z.namelist()
                if not re.match(r"^META-INF/(?:MANIFEST[.]MF|[^/]+[.](?:SF|RSA|DSA|EC))$",n,re.I)}
def signer(path):
    tool=sorted(pathlib.Path(os.environ["ANDROID_HOME"],"build-tools").glob("*/apksigner"),
                key=lambda x:tuple(map(int,re.findall(r"\d+",x.parent.name))))[-1]
    out=subprocess.check_output([str(tool),"verify","--print-certs",str(path)],text=True)
    cert=re.findall(r"certificate SHA-256 digest:\s*([a-fA-F0-9]+)",out)
    assert len(cert)==1, out
    return tool,cert[0].lower()
OLD_DM=pathlib.Path(os.environ["RUNNER_TEMP"])/"old-dm-test.apk"
NEW_DM=pathlib.Path(os.environ["RUNNER_TEMP"])/"new-dm-test.apk"
tool,_=signer(CAND)
key=pathlib.Path(os.environ["RUNNER_TEMP"])/"r8-benchmark-test.jks"
subprocess.run(["keytool","-genkeypair","-keystore",str(key),"-storepass","throwaway","-keypass","throwaway","-alias","test","-dname","CN=Benchmark","-keyalg","RSA","-validity","2"],check=True)
for original,target in ((BASE,OLD_DM),(CAND,NEW_DM)):
    subprocess.run([str(tool),"sign","--ks",str(key),"--ks-key-alias","test",
                    "--ks-pass","pass:throwaway","--key-pass","pass:throwaway","--out",str(target),str(original)],check=True)
    assert payload(original)==payload(target),"Controlled APK payload differs"
assert signer(OLD_DM)[1]==signer(NEW_DM)[1],"Controlled APK signers differ"
print("Controlled DM old/candidate test certificates match; both APK payloads identical to pinned sources",flush=True)
ACT=P+"/com.shomer.messages.ui.MainActivity"
records=[]
install_modes={}
def dm(apk,name):
    path=OUT/(name+".dm")
    with zipfile.ZipFile(apk) as z, zipfile.ZipFile(path,"w",compression=zipfile.ZIP_DEFLATED) as w:
        for src,dest in (("assets/dexopt/baseline.prof","primary.prof"),("assets/dexopt/baseline.profm","primary.profm")):
            d=z.read(src); assert len(d)>0;w.writestr(dest,d)
    return path

def install(apk,profile,name):
    subprocess.run(["adb","uninstall",P],stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
    if profile:
        # install-multiple requires the dex metadata stem to match the APK stem.
        d=OUT/name;d.mkdir(exist_ok=True)
        target=d/"base.apk";target.write_bytes(apk.read_bytes())
        md=dm(apk,name);(d/"base.dm").write_bytes(md.read_bytes())
        assert "Success" in s.adb("install-multiple",str(target),str(d/"base.dm"))
        target.unlink();(d/"base.dm").unlink();d.rmdir()
    else: assert "Success" in s.adb("install",str(apk))
    s.shell("cmd","role","add-role-holder","android.app.role.SMS",P)
    for perm in ("READ_CONTACTS","READ_PHONE_STATE"):s.shell("pm","grant",P,"android.permission."+perm)
    # No Activity or ProfileInstaller broadcast is started on APK-only arms.
    # Verify role grant through actual gate disappearance after measured launch.
    s.shell("am","force-stop",P)
    if not profile:
        s.shell("dumpsys","deviceidle","whitelist","-"+P)
    if profile:
        # Both arms get their own packaged baseline profile installed in exactly
        # the same way; never compare no-profile with speed-profile.
        result=s.shell("am","broadcast","-a","androidx.profileinstaller.action.SKIP_FILE","-e","EXTRA_SKIP_FILE_OPERATION","WRITE_SKIP_FILE","-n",P+"/androidx.profileinstaller.ProfileInstallReceiver")
        assert "result=10" in result,result
        s.shell("am","force-stop",P)
    dump=s.shell("dumpsys","package","dexopt")
    match=re.search(r"(?ms)^\s*\["+re.escape(P)+r"\]\s*\n.*?(?=^\s*\[|\Z)",dump)
    assert match, "missing package dexopt status"
    status=match.group(0)
    (OUT/(name+"-dexopt.txt")).write_text(status)
    mode=re.findall(r"\[status=([^\]]+)\]\s+\[reason=([^\]]+)\]",status)
    assert len(mode)==1, status
    compiler,reason=mode[0]
    # APK-only is the ordinary package install path as shipped by the Store.
    # Android 11 can report speed-profile even without an accompanying DM;
    # the real reason and profile file sizes distinguish that case.
    sizes={}
    for kind,path in (("current",f"/data/misc/profiles/cur/0/{P}/primary.prof"),("reference",f"/data/misc/profiles/ref/{P}/primary.prof")):
        sizes[kind]=s.shell("sh","-c",f"'if [ -e {path} ]; then stat -c %s {path}; else echo missing; fi'")
        assert sizes[kind]=="missing" or sizes[kind].isdigit(),sizes
    actual={"compiler":compiler,"reason":reason,"profile_bytes":sizes,"dm_supplied":profile}
    install_modes[name]=actual
    (OUT/"install-modes.json").write_text(json.dumps(install_modes,indent=2))
    print(f"{name}: {actual}",flush=True)
    comparable=next((v for k,v in install_modes.items() if k!=name and v["dm_supplied"]==profile),None)
    if comparable:
        matched=(compiler,reason)==(comparable["compiler"],comparable["reason"])
        if profile:
            assert matched,(actual,comparable)
        else:
            actual["comparable_compiler"]=matched
            (OUT/"install-modes.json").write_text(json.dumps(install_modes,indent=2))
            if not matched:print("APK-only modes differ; natural observations are descriptive only, no speedup claim",flush=True)
    if profile:
        assert compiler=="speed-profile" and reason=="install-dm",status
        base_path=s.shell("pm","path",P).removeprefix("package:")
        ref=f"/data/misc/profiles/ref/{P}/primary.prof"
        assert s.shell("test","-s",ref)==""  # root, must exist and be nonempty
        dump=s.shell("profman","--dump-classes-and-methods","--profile-file="+ref,"--apk="+base_path)
        assert dump.strip(), "Missing actual profile contents"
        (OUT/(name+"-installed-profile.txt")).write_text(dump+"\n")
        original=filter_profile(dump.splitlines())
        (OUT/(name+"-installed-first-party.txt")).write_text("\n".join(original)+"\n")
        print(f"{name}: installed profile has {len(dump.splitlines())} rules, including {sum('->' in rule for rule in original)} first-party methods; R8 is not expected to add new first-party rules",flush=True)
    else:assert not reason.endswith("-dm"),status
    return status

def cold_launch(first=False):
    s.shell("am","force-stop",P)
    s.wait_for("process exited before cold launch",lambda:not s.shell("sh","-c",f"'pidof {P} || true'"),seconds=10)
    prompts=[]
    start=time.monotonic()
    output=s.shell("am","start","-W","-n",ACT)
    m=re.search(r"TotalTime:\s*(\d+)",output)
    assert m and "Status: ok" in output,output
    # Time to initial display (Android am) and coarse content readiness
    # measured independently; accessibility dump time is included only in latter.
    def ready():
        activity=s.resumed_activity()
        nodes=s.screen_nodes()
        texts={n.get("text","").casefold() for n in nodes}
        if "SoftkeyConfigActivity" in activity:
            assert first, (activity,prompts)
            if "softkey-setup-back" in prompts:return False
            prompts.append("softkey-setup-back")
            s.key("BACK")
            return False
        # Source MainActivity.runOnboardingChain: battery dialog is noncancelable;
        # tapping Later is the actual explicit button and starts softkey setup.
        # Do not prewarm or bypass the measured first launch.
        if "reliable notifications" in texts:
            assert first,prompts
            if "battery-later" in prompts:return False
            later=[n for n in nodes if n.get("package")==P and n.get("text","").casefold()=="later" and n.get("enabled")=="true"]
            assert len(later)==1,later
            prompts.append("battery-later")
            s.tap(later[0])
            return False
        # Role and runtime permissions must already be granted by install().
        # Fail if the real app still shows its default-SMS gate.
        assert not s.resource(nodes,"gateButton"),"SMS role not granted: gate shown"
        empty=[n for n in s.resource(nodes,"emptyLabel") if n.get("text")=="No conversations yet"]
        visible=bool(s.resource(nodes,"convoList")) or (first and bool(empty))
        return ".ui.MainActivity" in activity and visible and not any("Opening Messages storage" in n.get("text","") for n in nodes)
    s.wait_for("actual list content ready",ready,seconds=90 if first else 60)
    return int(m.group(1)),int((time.monotonic()-start)*1000),prompts

def seed():
    # clear stock SMS provider on rooted disposable emulator only; prevents
    # carry-over from previous arm. New role app receives entirely synthetic fixture.
    s.key("HOME")
    for i in range(8):
        n="20255501"+str(11+i%4)
        body=f"ProfileSynthetic {i:02d}"
        s.adb("emu","sms","send",n,body)
        s.wait_for("seed provider row",lambda:body in s.shell("content","query","--uri","content://sms","--projection","body"),seconds=35)
    s.open_list()
    s.wait_for("fixture rendered",lambda:"ProfileSynthetic" in s.on_screen(),seconds=35)

def pss():
    dump=s.shell("dumpsys","meminfo",P)
    m=re.search(r"TOTAL PSS:\s*(\d+)",dump)
    if not m:m=re.search(r"(?m)^\s*TOTAL\s+(\d+)",dump)
    return int(m.group(1)) if m else None

def one(label,apk,profile,arm):
    s.shell("am","force-stop",P)
    s.shell("content","delete","--uri","content://sms")
    install(apk,profile,arm)
    if not profile:
        initial,ready,prompts=cold_launch(first=True)
        item=dict(arm=label,mode="apk-only",iteration=1,initial_display_ms=initial,list_ready_wall_ms=ready,readiness_includes_onboarding=True,onboarding=prompts,actual_install=install_modes[arm])
        records.append(item)
        print(item,flush=True)
        if label=="candidate":
            assert prompts==records[0]["onboarding"],(prompts,records[0])
        return
    # Match the existing native fixture and measured capture: grant role /
    # battery exemption and complete onboarding BEFORE steady-state timings.
    # ProfileInstaller already skipped and verified on these matched DM arms.
    s.become_the_sms_app()
    s.soft_key_bar("always")
    s.open_list()
    assert s.labels()==("Options","New msg"),s.labels()
    seed()
    for n in range(6):
        initial,ready,prompts=cold_launch()
        assert not prompts
        s.wait_for("list fixture retained",lambda:"ProfileSynthetic" in s.on_screen())
        time.sleep(1)
        rss=pss()
        s.dpad_to("0111",press=False)
        wait_start=time.monotonic()
        s.key("DPAD_CENTER")
        s.wait_for("thread with fixture",lambda:".ui.ThreadActivity" in s.resumed_activity() and "ProfileSynthetic" in s.on_screen())
        thread_wall=int((time.monotonic()-wait_start)*1000)
        time.sleep(1)
        thread_rss=pss()
        records.append(dict(arm=label,mode="speed-profile",block=arm,iteration=n+1,initial_display_ms=initial,list_ready_wall_ms=ready,thread_ready_wall_ms=thread_wall,pss_kib=rss,thread_pss_kib=thread_rss))
        print(records[-1],flush=True)
        (OUT/"results.json").write_text(json.dumps(records,indent=2))
    # Saved fixture / actual external composer functionality before uninstall.
    s.draft_entry()
    s.key("BACK")
    s.open_list()

s.shell("svc","data","disable");s.shell("svc","wifi","disable")
s.shell("wm","size","240x320");s.shell("wm","density","160")
s.hide_soft_keyboard()
for label,apk,profile,arm in (("base",BASE,False,"base-apk-only"),("candidate",CAND,False,"candidate-apk-only"),
    ("base",OLD_DM,True,"A1"),("candidate",NEW_DM,True,"B1"),("candidate",NEW_DM,True,"B2"),("base",OLD_DM,True,"A2")):
    one(label,apk,profile,arm)
    (OUT/"results.json").write_text(json.dumps(records,indent=2))
assert all((OUT/(block+"-installed-profile.txt")).stat().st_size>0 for block in ("A1","B1","B2","A2")),"Missing actual installed profile verification"
summary={}
for label in ("base","candidate"):
    rows=[r for r in records if r["arm"]==label and r["mode"]=="speed-profile"]
    assert len(rows)==12,(label,len(rows))
    assert all(r["pss_kib"] is not None and r["thread_pss_kib"] is not None for r in rows), "Missing PSS readings"
    summary[label]={k:statistics.median(r[k] for r in rows if r[k] is not None) for k in ("initial_display_ms","list_ready_wall_ms","thread_ready_wall_ms","pss_kib","thread_pss_kib") if any(r[k] is not None for r in rows)}
apk_only=[r for r in records if r["mode"]=="apk-only"]
assert len(apk_only)==2
summary["apk_only"]={"observations":apk_only,"comparable_compiler":install_modes["candidate-apk-only"]["comparable_compiler"],
                     "interpretation":"Single natural first-launch observations; no speedup claim (different signing/possible compiler mode)."}
(OUT/"summary.json").write_text(json.dumps(summary,indent=2))
print("Directional emulator medians (ABBA; UI dump wall time is coarse):",summary,flush=True)
