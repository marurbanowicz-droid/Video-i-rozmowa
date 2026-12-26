import subprocess, re, time, os, sys
import xml.etree.ElementTree as ET
O='shots'; os.makedirs(O,exist_ok=True); PK='pl.trener.nawodzie'
def sh(*a,t=60):
    try: return subprocess.run(['adb','shell',*a],capture_output=True,text=True,timeout=t).stdout
    except subprocess.TimeoutExpired: return ''
def shot(n):
    with open(f'{O}/{n}.png','wb') as f: f.write(subprocess.run(['adb','exec-out','screencap','-p'],capture_output=True).stdout)
    print('shot',n,'pid',sh('pidof',PK).strip(),flush=True)
def nodes():
    for _ in range(3):
        N=nodes0()
        w=[b for t,d,b in N if t=='Wait']
        if not w or not any("responding" in t for t,_,_ in N): return N
        b=w[0]; print('zamykam okno systemu',flush=True); sh('input','tap',str((b[0]+b[2])//2),str((b[1]+b[3])//2)); time.sleep(5)
    return N
def nodes0():
    for _ in range(1):
        sh('rm','-f','/sdcard/u.xml'); sh('uiautomator','dump','/sdcard/u.xml'); x=sh('cat','/sdcard/u.xml')
        try: return [(n.get('text') or '',n.get('content-desc') or '',list(map(int,re.findall(r'\d+',n.get('bounds'))))) for n in ET.fromstring(x[x.index('<'):]).iter('node')]
        except Exception as e: time.sleep(1)
    return []
C={}
FIX={'Wyłącz timer':(850,312),'Sygnał 2:00':(686,312),'Sygnał 0:15':(686,312)}
def tap(q,long=False,wait=1.2):
    N=nodes()
    for t,d,b in N: C[(t,d)]=b
    if not N:
        if q in FIX: x,y=FIX[q]; sh('input','tap',str(x),str(y)); time.sleep(wait); print('fix',q); return True
        N=[(t,d,b) for (t,d),b in C.items()]; print('cache',q)
    for t,d,b in N:
        if t.lower().startswith(q.lower()) or d.lower().startswith(q.lower()):
            x,y=(b[0]+b[2])//2,(b[1]+b[3])//2
            sh('input','swipe',*map(str,(x,y,x,y,900 if long else 60))); time.sleep(wait); return True
    print('!! brak',q,[ (t,d) for t,d,_ in nodes() if t or d][:40],flush=True); return False
def swipe(x1,y1,x2,y2,ms=250,wait=0): sh('input','swipe',*map(str,(x1,y1,x2,y2,ms))); time.sleep(wait)

def emu(*a): subprocess.run(['adb','emu',*a],capture_output=True)
def rot(x,y): emu('sensor','set','acceleration',f'{x}:{y}:0'); time.sleep(4)
def say(): pass
def prep():
    sh('settings','put','global','hide_error_dialogs','1'); sh('settings','put','system','accelerometer_rotation','1'); time.sleep(20); sh('settings','put','secure','immersive_mode_confirmations','confirmed')
    sh('settings','put','global','heads_up_notifications_enabled','0'); sh('dumpsys','deviceidle','whitelist','+'+PK)
    sh('cmd','overlay','enable','com.android.internal.display.cutout.emulation.hole'); time.sleep(3)
    sh('mkdir','-p','/sdcard/Documents/Magazyn/NotatkiZWody'); rot(0,9.81)
    sh('am','start','-n',PK+'/.MainActivity'); time.sleep(6); nodes(); shot('00'); tap('Jestem trenerem',wait=12); tap('Wyciszono wszystko')
def note(sec=8):
    tap('Notatka głosowa',wait=1); say(); time.sleep(sec); tap('Notatka głosowa',wait=2.5)
def wtap(q,sec=60,wait=2):
    t0=time.time()
    while time.time()-t0<sec:
        for t,d,b in nodes():
            if t.lower().startswith(q.lower()) or d.lower().startswith(q.lower()):
                sh('input','tap',str((b[0]+b[2])//2),str((b[1]+b[3])//2)); time.sleep(wait); return True
        time.sleep(2)
    print('!! nie ma',q,[t for t,d,_ in nodes() if t][:25],flush=True); return False
def folder():
    for q in ('Documents','Magazyn','NotatkiZWody'): wtap(q,90,3); shot('sys-'+q)
    wtap('Use this folder',40); wtap('Allow',40,5)
