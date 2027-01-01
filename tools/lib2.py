import subprocess, re, time, os, sys, base64, json
import xml.etree.ElementTree as ET
A='pl.trener.nawodzie'; B='pl.trener.nawodzie.b'; NS='pl.trener.nawodzie'; VD='/sdcard/Movies/TrenerNaWodzie'
os.makedirs('shots',exist_ok=True)
def cmd(*a,t=90):
    try: return subprocess.run(a,capture_output=True,text=True,timeout=t,errors='replace').stdout
    except subprocess.TimeoutExpired: return ''
def sh(*a,t=60): return cmd('adb','shell',*a,t=t)
def log(*a): print(time.strftime('%H:%M:%S'),*a,flush=True)
def nodes():
    """zawartość ekranu; okno systemu „… isn't responding” zamykamy przyciskiem Wait"""
    for _ in range(4):
        N=nodes1(); w=[b for t,d,b in N if t=='Wait']
        if not w or not any("responding" in t for t,_,_ in N): return N
        b=w[0]; log('zamykam okno systemu:',[t for t,_,_ in N if 'responding' in t][0]); sh('input','tap',str((b[0]+b[2])//2),str((b[1]+b[3])//2)); time.sleep(6)
    return N
def nodes1():
    for _ in range(3):
        sh('rm','-f','/sdcard/u.xml'); sh('uiautomator','dump','/sdcard/u.xml'); x=sh('cat','/sdcard/u.xml')
        try: return [(n.get('text') or '',n.get('content-desc') or '',list(map(int,re.findall(r'\d+',n.get('bounds'))))) for n in ET.fromstring(x[x.index('<'):]).iter('node')]
        except Exception: time.sleep(1.5)
    return []
def find(q,N=None):
    for t,d,b in (N if N is not None else nodes()):
        if t.lower().startswith(q.lower()) or d.lower().startswith(q.lower()): return (b[0]+b[2])//2,(b[1]+b[3])//2,t or d
    return None
C={}
def tap(q,long=False,wait=1.2,quiet=False):
    p=find(q)
    if p: C[q]=p
    elif q in C: p=C[q]; log('  (z pamieci)',q)
    else:
        if not quiet: log('!! brak',q,texts()[:30])
        return False
    sh('input','swipe',*map(str,(p[0],p[1],p[0],p[1],900 if long else 60))); time.sleep(wait); return True
def texts(): return [t or d for t,d,_ in nodes() if t or d]
def has(q): return any(q.lower() in t.lower() for t in texts())
def img(n,f,w=0.42):
    if not os.path.exists(f): return
    cmd('ffmpeg','-loglevel','error','-y','-i',f,'-vf',f'scale=iw*{w}:-2','-q:v','6','/tmp/_s.jpg'); print('IMG',n,base64.b64encode(open('/tmp/_s.jpg','rb').read()).decode(),flush=True)
def scr(n):
    open('/tmp/s.png','wb').write(subprocess.run(['adb','exec-out','screencap','-p'],capture_output=True).stdout); img(n,'/tmp/s.png')
def setp(pk,**kw):
    f=f'/data/data/{pk}/shared_prefs/{pk}_preferences.xml'; sh('am','force-stop',pk); time.sleep(1.2); x=sh('cat',f)
    if '</map>' not in x: x="<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n</map>"
    for k,v in kw.items():
        x=re.sub(r'\n?[ \t]*<(string|boolean|int|long|float) name="%s"[^>]*?(/>|>.*?</string>)'%re.escape(k),'',x,flags=re.S)
        if v is None: continue
        e=f'<boolean name="{k}" value="{str(v).lower()}" />' if isinstance(v,bool) else f'<int name="{k}" value="{v}" />' if isinstance(v,int) else f'<string name="{k}">{v}</string>'
        x=x.replace('</map>','    '+e+'\n</map>')
    open('/tmp/p.xml','w').write(x); cmd('adb','push','/tmp/p.xml','/data/local/tmp/p.xml'); sh(f'cat /data/local/tmp/p.xml > {f}')
def getp(pk,k):
    x=sh('cat',f'/data/data/{pk}/shared_prefs/{pk}_preferences.xml')
    m=re.search(r'name="%s"[^>]*?(?:value="([^"]*)"|>(.*?)</string>)'%re.escape(k),x,flags=re.S); return (m.group(1) or m.group(2) or '').replace('&quot;','"') if m else None
def start(pk,act='MainActivity',*ex): sh('am','start','-n',f'{pk}/{NS}.{act}',*ex)
def pid(pk): 
    for l in sh('ps','-A','-o','PID,NAME').splitlines():
        p=l.split()
        if len(p)==2 and p[1]==pk: return p[0]
    return ''
def emu(*a): cmd('adb','emu',*a)
def rot(x,y): emu('sensor','set','acceleration',f'{x}:{y}:0'); time.sleep(4)
def films(): return set(f for f in sh('ls',VD).split() if f.endswith('.mp4'))
def boot():
    cmd('adb','root'); time.sleep(5); cmd('adb','wait-for-device')
    lg=open('full.txt','w'); subprocess.Popen(['adb','logcat','-v','time'],stdout=lg)
    sh('settings','put','global','hide_error_dialogs','1'); sh('settings','put','system','accelerometer_rotation','1'); time.sleep(30); sh('settings','put','secure','immersive_mode_confirmations','confirmed')
    sh('settings','put','global','heads_up_notifications_enabled','0'); sh('settings','put','system','screen_off_timeout','1800000')
    for p in (A,B): sh('dumpsys','deviceidle','whitelist','+'+p)
    rot(0,9.81)
def coach(pk=A,wait=9): start(pk); time.sleep(4); tap('Jestem trenerem',wait=wait)
def probe(f):
    log('   ffprobe:',cmd('ffprobe','-v','error','-show_entries','stream=codec_type,width,height,start_time,duration,nb_frames','-of','csv=p=0',f).replace('\n',' | '))
    e=subprocess.run(['ffmpeg','-hide_banner','-v','error','-i',f,'-f','null','-'],capture_output=True,text=True).stderr; log('   bledy dekodowania:',len(e.splitlines()),e[:200].replace('\n',' '))
