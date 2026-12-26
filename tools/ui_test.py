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
sh('settings','put','system','accelerometer_rotation','0'); sh('settings','put','global','heads_up_notifications_enabled','0')
sh('dumpsys','deviceidle','whitelist','+'+PK)
sh('am','start','-n',PK+'/.MainActivity'); time.sleep(6); shot('00-start')
tap(sys.argv[1],wait=10); shot('01-pion')
print([(t,d,b) for t,d,b in nodes() if t or d])
tap('Połączeni'); shot('02-osoby'); swipe(500,1100,500,1101,50,1)
tap('Głośność rozmowy'); shot('03-glosnosc'); swipe(300,1100,300,1101,50,1)
swipe(800,1000,300,1000,300); shot('04-tryb'); time.sleep(2.5); shot('05-zrodlo')
swipe(900,2200,300,2200,300); shot('06-szum-lista'); time.sleep(2.5)
tap('Redukcja'); shot('07-szum'); swipe(300,2200,900,2200,300,2.5); swipe(300,2200,900,2200,300,2.5)
swipe(700,1800,300,1800,300,1); shot('08-zoom')
tap('Timer startu: wciśnij na sygnał 1'); shot('09-timer1'); tap('Wyłącz timer'); tap('Timer startu: wciśnij na sygnał 3'); shot('10-timer3')
tap('Sygnał 2:00'); shot('11-sync')
tap('Nagrywanie start',wait=4); shot('12-nagrywa'); tap('Notatka głosowa',wait=5); shot('13-notatka'); tap('Notatka głosowa',wait=2.5); shot('14-karta')
tap('Nagranie'); shot('15-karta2'); tap('Zapisz'); 
for r,n in((1,'poziom'),(3,'poziom-odwr')):
    sh('settings','put','system','user_rotation',str(r)); time.sleep(3); shot(f'2{r}-{n}')
    tap('Połączeni'); shot(f'2{r}-{n}-osoby'); 
    swipe(1100,700,1100,701,50,1); tap('Głośność rozmowy'); shot(f'2{r}-{n}-glosnosc'); swipe(1100,700,1100,701,50,1)
    if r==1: swipe(2250,300,2250,800,300)
    else: swipe(90,300,90,800,300)
    shot(f'2{r}-{n}-tryby'); time.sleep(2)
    if r==1:
        tap('Notatka głosowa',wait=5); tap('Notatka głosowa',wait=2.5); shot('21-karta'); tap('Porzuć')
sh('settings','put','system','user_rotation','0'); time.sleep(3)
tap('Wyłącz timer'); shot('30-pion')
# koniec odliczania: 1 min + sygnał 0:30/0:15
tap('Timer startu: wciśnij na sygnał 1'); time.sleep(30); tap('Sygnał 0:15',wait=.5); time.sleep(6); shot('31-ostatnie10'); time.sleep(6); shot('32-po-starcie')
for i in range(5): swipe(800,1000,300,1000,300,2)
shot('33-ustawienia-tryb'); tap('Ustawienia',wait=3); shot('40-ustawienia'); tap('Dźwięk i notatki',wait=3); swipe(500,1900,500,500,300,2); shot('41-notatki')
tap('Kolejka'); shot('42-kolejka'); tap('Zamknij'); sh('input','keyevent','4'); time.sleep(2); tap('Wygląd',wait=2); shot('43-wyglad'); tap('Kolor akcentu'); tap('Szałwia',wait=3); shot('44-szalwia')
sh('input','keyevent','4'); time.sleep(1); sh('input','keyevent','4'); time.sleep(3); shot('45-pion-szalwia')
sh('am','force-stop',PK); sh('am','start','-n',PK+'/.MainActivity'); time.sleep(5); shot('50-start')
print([(t,d) for t,d,_ in nodes() if t or d])
tap('Zakończ',wait=1)
tap('Jestem zawodnikiem',wait=2); shot('51-dolacz')
for r in ('Twoje','Imię','np.'): 
    pass
E=[b for t,d,b in nodes()]
import re as _r
sh('uiautomator','dump','/sdcard/u.xml'); x=sh('cat','/sdcard/u.xml')
ed=[list(map(int,_r.findall(r'\d+',m))) for m in _r.findall(r'class="android.widget.EditText"[^>]*?bounds="([^"]+)"',x)]
for b,v in zip(ed,('Iza','ABCD')):
    sh('input','tap',str((b[0]+b[2])//2),str((b[1]+b[3])//2)); time.sleep(1); sh('input','text',v)
sh('input','keyevent','111'); time.sleep(1); tap('Połącz z trenerem',wait=6); shot('52-zawodnik')
tap('Głośniej'); tap('Głośnik'); sh('input','tap','540','1200'); time.sleep(1.5); shot('53-zawodnik-wyciszony')
sh('settings','put','system','user_rotation','1'); time.sleep(4); shot('54-zawodnik-poziom')
