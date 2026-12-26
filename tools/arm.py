from lib import *
# notatka z dźwiękiem w kolejce (jak po nagraniu)
subprocess.run(['adb','root']); time.sleep(4); D='/data/data/'+PK+'/files/notes'; ID='1798270327000'
def cp(a,b): subprocess.run(['adb','push',a,b],capture_output=True)
own=sh('stat','-c','%u','/data/data/'+PK).strip()
def inject(i,what,dest):
    sh('mkdir','-p',D); cp('/tmp/n.pcm',f'{D}/{i}.pcm'); cp('/tmp/n.m4a',f'{D}/{i}.m4a'); open('/tmp/n.json','w').write('{"what":"%s","dest":"%s","tries":0,"error":"","ms":5000}'%(what,dest)); cp('/tmp/n.json',f'{D}/{i}.json')
    sh('chown','-R',f'{own}:{own}','/data/data/'+PK+'/files'); sh('restorecon','-R','/data/data/'+PK+'/files')
inject(ID,'text','obsidian'); inject('1798270387000','both','all')
prep(); shot('60-arm')
for i in range(4): swipe(800,1000,300,1000,300,2)
shot('60b'); tap('Ustawienia',wait=3); tap('Dźwięk i notatki',wait=3); swipe(500,1900,500,500,300,2); shot('63'); tap('Kolejka',wait=2); shot('64-kolejka'); tap('Zamknij')
tap('Folder w Obsidianie',wait=2); folder(); shot('64b-folder')
tap('Rozpoznawanie mowy',wait=2); shot('64c'); tap('Także przez dane',wait=10); shot('65-pobieranie')
for i in range(50):
    x=[t for t,d,_ in nodes() if t.startswith(('Pobier','Pobrany','Sprawdz','Niepobr','Czeka','Pusta'))]; print(i,x,flush=True)
    if any(t.startswith('Pobrany') for t in x) and any(t.startswith('Pusta') for t in x): break
    if any(t.startswith('Niepobr') for t in x) and i>3: break
    time.sleep(10)
shot('66-koniec'); tap('Kolejka',wait=2); shot('67')
print(sh('ls','-lR','/sdcard/Documents')); print(sh('for f in /sdcard/Documents/Magazyn/NotatkiZWody/*.md /sdcard/Documents/TrenerNaWodzie/Notatki/*.txt; do echo "== $f"; cat "$f"; done'))
