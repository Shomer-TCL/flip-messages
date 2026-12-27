"""One look at every main screen in Light and Dark on a running 240x320 Android 11 emulator (adb on PATH).
theme_pics.py <package> <plan.json> <outdir>
plan.json: {"setup": ["adb shell line", ...],
            "screens": [{"name": "main", "start": "am start -W -n pkg/.Main", "keys": ["DPAD_DOWN", "sleep 1", "sh:<shell line>", "tap:<text regex>"]}, ...]}
For each mode: cmd uimode night no|yes, app force-stopped, every screen opened, keys sent, a PNG saved as <mode>-<name>.png.
Fails if the app crashed, or a screen that should show the app shows something else ("other": true turns that off)."""
import re,json,subprocess,sys,time,os
pkg,plan,out=sys.argv[1:4]; P=json.load(open(plan)); os.makedirs(out,exist_ok=True)
def sh(c): return subprocess.run(['adb','shell',c],capture_output=True,text=True,timeout=90).stdout
bad=[]
def tap(text):  # opens the item with this text, moving down the list until it is there
    for n in range(14):
        x=sh('uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; cat /sdcard/ui.xml')
        m=re.search('text="'+text+'"[^>]*bounds="\\[(\\d+),(\\d+)\\]\\[(\\d+),(\\d+)\\]"',x)
        if m:
            a,b,c,d=map(int,m.groups())
            if (b+d)//2<285: sh(f'input tap {(a+c)//2} {(b+d)//2}'); time.sleep(1); return
        sh('input keyevent KEYCODE_DPAD_DOWN'); time.sleep(.4)
    bad.append('nothing to tap: '+text)
for c in P.get('setup',[]): print('$',c,sh(c)[:200])
for mode,yn in (('light','no'),('dark','yes')):
    sh('cmd uimode night '+yn); time.sleep(2); sh('am force-stop '+pkg); sh('logcat -c')
    for s in P['screens']:
        if s.get('start'): print(sh(s['start'])[-160:]); time.sleep(2)
        for k in s.get('keys',[]):
            if k.startswith('sleep '): time.sleep(float(k[6:]))
            elif k.startswith('sh:'): sh(k[3:])
            elif k.startswith('tap:'): tap(k[4:])
            else: sh('input keyevent '+(k if k.isdigit() else 'KEYCODE_'+k)); time.sleep(.5)
        time.sleep(1); f=f"{out}/{mode}-{s['name']}.png"
        open(f,'wb').write(subprocess.run(['adb','exec-out','screencap','-p'],capture_output=True,timeout=60).stdout)
        foc=[l.strip() for l in sh('dumpsys window').splitlines() if 'mCurrentFocus' in l]
        print(mode,s['name'],foc[-1:])
        if not s.get('other') and pkg not in ' '.join(foc): bad.append(f"{mode} {s['name']}: {foc}")
    log=sh('logcat -d -b crash'); 
    if pkg in log: bad.append(mode+' CRASH\n'+log[:2500])
print('PROBLEMS:' if bad else 'no crash, every screen opened',*bad,sep='\n'); sys.exit(bool(bad))
