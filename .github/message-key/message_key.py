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
D=[9,7,9,12,12,12,7,8,12,12]                      # 2025550155
def step(f):
    try: f()
    except Exception as e: bad.append(f'{f.__name__}: {e!r}'); print('BAD',f.__name__,repr(e))

print(sh('cmd package query-activities --brief -a android.intent.action.MAIN -c android.intent.category.APP_EMAIL'))
sh('logcat -c; logcat -b crash -c')
def dialpad():
    sh('am force-stop '+MSG); dial(D); press('dialpad-typed-messages-not-running','555-0155'); key('BACK'); at('dialpad-typed-back',PH)
def dialpad_contact(): dial([9,10,14,10,12]); goto('Berel'); press('dialpad-contact-unread-chat','Berel')
def dialpad_two():
    dial([9,9,14,13,13]); goto('Aaron'); pic('dialpad-two-numbers-before'); sh('input keyevent 65'); at('dialpad-two-numbers-choice',PH,'0109')
    goto('0109'); key('DPAD_CENTER'); chat('dialpad-two-numbers-second','Aaron')
def dialpad_empty(): dial([]); sh('input keyevent 65'); at('dialpad-empty',MSG+'/MainActivity')
def dialpad_code(): dial([17,8,7,7,18]); sh('input keyevent 65'); at('dialpad-code',PH)
def calls():
    start(phone); sh('input keyevent 65'); at('calls-nothing-picked',MSG+'/MainActivity')
    start(phone); goto('Berel'); press('calls-row','Berel'); key('BACK'); at('calls-row-back',PH+'/MainActivity')
    start(phone); goto('0199'); press('calls-unknown-number','555-0199')
    start(phone); goto('Dovid'); key('DPAD_CENTER'); time.sleep(1); press('calls-open-row','Dovid')
def phone_contacts():
    start(phone); key('MENU'); goto('Contacts'); key('DPAD_CENTER'); time.sleep(2); goto('Chaim'); press('phone-contacts-row','Chaim')
    sh("input text 'draft%swords'"); time.sleep(2); pic('draft-typed'); key('HOME')
def phone_favorites(): start(phone); key('MENU'); goto('Favorites'); key('DPAD_CENTER'); time.sleep(2); goto('Berel'); press('phone-favorites-row','Berel')
def phone_search(): start(phone); key('MENU'); goto('Contacts'); key('DPAD_CENTER'); time.sleep(2); key('SEARCH'); sh('input text dov'); time.sleep(2); goto('Dovid'); press('phone-search-row','Dovid')
def menu_open(): start(phone); goto('Berel'); key('MENU'); sh('input keyevent 65'); at('phone-menu-open',MSG+'/MainActivity')
def contacts():
    start(people); goto('Chaim'); press('contacts-row-draft-kept','Chaim','draft words'); key('BACK'); at('contacts-row-back',CO+'/MainActivity')
    start(people); goto('Aaron'); sh('input keyevent 65'); at('contacts-two-numbers-choice',CO,'0109'); goto('0109'); key('DPAD_CENTER'); chat('contacts-two-numbers-second','Aaron')
def contacts_favorites(): start(people); goto('Aaron'); key('DPAD_RIGHT'); time.sleep(2); goto('Berel'); press('contacts-favorites-row','Berel')
def contacts_group():
    start(people); goto('Aaron'); key('DPAD_RIGHT','DPAD_RIGHT'); time.sleep(2); goto('Family'); sh('input keyevent 65'); at('contacts-groups-tab',MSG+'/MainActivity')
    start(people); goto('Aaron'); key('DPAD_RIGHT','DPAD_RIGHT'); time.sleep(2); goto('Family'); key('DPAD_CENTER'); time.sleep(2); goto('Dovid'); press('contacts-group-row','Dovid')
def contacts_search(): start(people); key('SEARCH'); sh('input text dov'); time.sleep(2); goto('Dovid'); press('contacts-search-row','Dovid')
def contact_page():
    page=f'-a android.intent.action.VIEW -d content://com.android.contacts/contacts/%d -p {CO}'
    start(page%1); goto('0109'); press('contact-page-second-number','Aaron'); start(page%4); press('contact-page','Dovid')
def editing():
    start(f'-a android.intent.action.INSERT -t vnd.android.cursor.dir/contact -p {CO}'); sh('input text Nathan'); time.sleep(1); pic('contact-editing-before')
    sh('input keyevent 65'); at('contact-editing',MSG+'/MainActivity'); key('BACK'); at('contact-editing-back',CO,'Nathan')
def in_call():
    subprocess.run(['adb','emu','gsm','call','2025550188'],timeout=30); time.sleep(6); key('CALL'); time.sleep(4); pic('call-before')
    sh('input keyevent 65'); at('call-screen',MSG+'/MainActivity')
    dial(D); press('call-dialpad-typed','555-0155')
    live=[l.strip() for l in sh('dumpsys telephony.registry').splitlines() if 'mCallState=' in l]; check('call-still-on',any('mCallState=2' in l for l in live),live)
    subprocess.run(['adb','emu','gsm','cancel','2025550188'],timeout=30); time.sleep(4)
def blocked():
    comps=[MSG+'/com.shomer.messages.ui.MessageKeyActivity',MSG+'/com.shomer.messages.ui.MainActivity']
    for c in comps: print(sh('pm disable '+c))
    sh('cmd package suspend '+MSG); start(phone); goto('Berel'); sh('input keyevent 65'); at('messages-blocked',PH)
    sh('cmd package unsuspend '+MSG); [sh('pm enable '+c) for c in comps]; key('HOME'); sh('input keyevent 65'); at('home-screen',MSG+'/MainActivity')
for f in (dialpad,dialpad_contact,dialpad_two,dialpad_empty,dialpad_code,calls,phone_contacts,phone_favorites,phone_search,menu_open,contacts,contacts_favorites,contacts_group,contacts_search,contact_page,editing,in_call,blocked): step(f)
print('numbers Messages wrote to:\n'+sh('sqlite3 /data/data/com.android.providers.telephony/databases/mmssms.db "select _id,address from canonical_addresses"'))
crash=sh('logcat -d -b crash'); print('crashes:',crash or 'none')
print('BAD:',bad); sys.exit(bool(bad or MSG in crash or PH in crash or CO in crash))
