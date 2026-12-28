"""Presses the Messages key (65, as the ROM's key layout sends it) in Phone and Contacts and looks at what opened."""
import re,subprocess,sys,time
import xml.etree.ElementTree as ET
out=sys.argv[1]; n=0; bad=[]
MSG,PH,CO='com.shomer.messages','com.shomer.phone','com.shomer.contacts'
def sh(c,t=90): return subprocess.run(['adb','shell',c],capture_output=True,text=True,timeout=t).stdout
def key(*ks):
    for k in ks: sh(f"input keyevent {k if str(k).isdigit() else 'KEYCODE_'+k}"); time.sleep(.6)
def start(a): sh('am start -W -f 0x10008000 '+a); time.sleep(3)
def pic(name):
    global n; n+=1
    open(f'{out}/{n:02d}-{name}.png','wb').write(subprocess.run(['adb','exec-out','screencap','-p'],capture_output=True,timeout=60).stdout)
def focus():
    f=[l for l in sh('dumpsys window').splitlines() if 'mCurrentFocus' in l]
    m=re.search(r'(com\.\S+?)/(\S+?)}',f[-1]) if f else None
    return m.group(1)+'/'+m.group(2).split('.')[-1] if m else (f[-1].strip() if f else '')
def tree():
    for _ in range(4):
        r=sh('rm -f /sdcard/u.xml; uiautomator dump /sdcard/u.xml >/dev/null 2>&1; cat /sdcard/u.xml')
        try: return ET.fromstring(r[r.index('<?xml'):].strip())
        except Exception: time.sleep(1)
    return ET.Element('none')
def texts(e): return [x.get('text') for x in e.iter('node') if x.get('text')]
def focused(): return [t for e in tree().iter('node') if e.get('focused')=='true' for t in texts(e)]
def goto(word,how='DPAD_DOWN',tries=14):
    for _ in range(tries):
        if any(word in t for t in focused()): return True
        key(how)
    bad.append(f'could not reach {word}'); print('NOT REACHED',word,focused()); return False
def view(id):
    for e in tree().iter('node'):
        if e.get('resource-id')==f'{MSG}:id/{id}': return e
def check(name,ok,what): print(('ok  ' if ok else 'BAD '),name,'|',what,flush=True); ok or bad.append(name)
def chat(name,who,box=''):
    """Messages must be on the chat with this person or number, with the cursor in the box holding this text."""
    time.sleep(3); f=focus(); t=view('threadTitle'); b=view('composeInput'); pic(name)
    title=t.get('text') if t is not None else ''; body=b.get('text') if b is not None else None
    typed=body if body is not None else ''
    good=f==MSG+'/ThreadActivity' and who in title and b is not None and b.get('focused')=='true' and (box in typed if box else 'words' not in typed)
    check(name,good,f"{f} title={title!r} box={body!r} cursor={b is not None and b.get('focused')}")
def press(name,who,box=''): pic(name+'-before'); sh('input keyevent 65'); chat(name,who,box)
def at(name,want,also=''):
    time.sleep(2.5); f=focus(); pic(name); t=texts(tree()); check(name,want in f and any(also in x for x in t+['']) if also else want in f,f'{f} {t[:8]}')
def dial(keys): start(f'-a android.intent.action.DIAL -p {PH}'); key(*keys)
phone=f'-n {PH}/.activities.MainActivity'; people=f'-n {CO}/.activities.MainActivity'
D=[9,7,9,12,12,12,7,8,12,12]; N='2025550155'
def step(f):
    try: f()
    except Exception as e: bad.append(f'{f.__name__}: {e!r}'); print('BAD',f.__name__,repr(e))

print(sh('cmd package query-activities --brief -a android.intent.action.MAIN -c android.intent.category.APP_EMAIL'))
sh('logcat -c; logcat -b crash -c')
def dialed(name,box=''): dial(D); press(name,N,box)
def listed(name): key('BACK'); at(name,MSG+'/MainActivity')
def same_number():
    sh('am force-stop '+MSG); dialed('typed'); listed('typed-back')
    dialed('typed-second-time'); sh("input text 'draft%swords'"); time.sleep(2); key('HOME')
    dialed('typed-third-time-draft-kept','draft words'); listed('typed-third-time-one-back')
    dialed('typed-fourth-time-draft-kept','draft words')
def pick(word):
    """An entry of an open menu: the list itself holds the focus, its entry is the selected one."""
    for _ in range(12):
        if any(e.get('selected')=='true' and any(word in t for t in texts(e)) for e in tree().iter('node')): break
        key('DPAD_DOWN')
    else: bad.append('menu '+word); print('NOT IN MENU',word)
    key('DPAD_CENTER'); time.sleep(2)
def shows(yes,no=''): t=texts(tree()); return any(yes in x for x in t) and not (no and any(no in x for x in t))
def tab(yes,no=''):
    # Contacts arrows move within a grid row until its edge; if restored to its
    # toolbar, Right moves between toolbar buttons rather than switching tabs.
    # Enter the visible list/pager first, then allow a bounded full tab walk.
    if shows(yes,no): return True
    key('DPAD_DOWN')
    for _ in range(18):
        if shows(yes,no): return True
        key('DPAD_RIGHT'); time.sleep(1.5)
    bad.append('tab '+yes); print('TAB NOT FOUND',yes); return False
def phone_nothing(): start(phone); key('DPAD_UP','DPAD_UP','DPAD_UP'); pic('phone-nothing-picked-before'); print(focused()); sh('input keyevent 65'); at('phone-nothing-picked',MSG+'/MainActivity')
def phone_menu(): start(phone); goto('Berel'); key('MENU'); pic('phone-menu-open-before'); sh('input keyevent 65'); at('phone-menu-open',MSG+'/MainActivity')
def phone_favorites():
    start(phone); key('MENU'); pick('Favorites'); check('favorites-page',shows('Berel','Aaron'),texts(tree())); goto('Berel'); press('phone-favorites-row','Berel')
def groups_tab():
    start(people)
    if not tab('Family') or not goto('Family'):
        raise AssertionError('Synthetic Family group not reached; refusing unrelated Messages-key press')
    pic('contacts-groups-tab-before'); sh('input keyevent 65'); at('contacts-groups-tab',MSG+'/MainActivity')
def contacts_search():
    start(people)
    if not tab('Chaim'): raise AssertionError('Synthetic Contacts tab not reached')
    key('SEARCH'); sh('input text dov'); time.sleep(2)
    if not goto('Dovid'): raise AssertionError('Synthetic search result not focused')
    press('contacts-search-row','Dovid')
def editing():
    start(f'-a android.intent.action.INSERT -t vnd.android.cursor.dir/contact -p {CO}'); sh('input text Nathan'); time.sleep(1); pic('contact-editing-before')
    sh('input keyevent 65'); at('contact-editing',MSG+'/MainActivity')
    for _ in range(3):
        key('BACK'); time.sleep(1)
        if CO in focus(): break
    at('contact-editing-back',CO,'Nathan')
def in_call():
    subprocess.run(['adb','emu','gsm','call','2025550188'],timeout=30); time.sleep(6); key('CALL'); time.sleep(4); pic('call-before')
    dialed('call-dialpad-typed','draft words')
    live=[l.strip() for l in sh('dumpsys telephony.registry').splitlines() if 'mCallState=' in l]; check('call-still-on',any('mCallState=2' in l for l in live),live)
    subprocess.run(['adb','emu','gsm','cancel','2025550188'],timeout=30)
for f in (same_number,phone_nothing,phone_menu,phone_favorites,groups_tab,contacts_search,editing,in_call): step(f)
print('numbers Messages wrote to:\n'+sh('sqlite3 /data/data/com.android.providers.telephony/databases/mmssms.db "select _id,address from canonical_addresses"'))
crash=sh('logcat -d -b crash'); print('crashes:',crash or 'none')
print('BAD:',bad); sys.exit(bool(bad or MSG in crash or PH in crash or CO in crash))
