from lib import *
prep(); shot('60-arm'); note(); shot('61-karta'); tap('Wybierz folder'); folder(); time.sleep(3); shot('62')
for i in range(5): swipe(800,1000,300,1000,300,2)
tap('Ustawienia',wait=3); tap('Dźwięk i notatki',wait=3); swipe(500,1900,500,500,300,2); shot('63'); tap('Kolejka',wait=2); shot('64-kolejka'); tap('Zamknij')
tap('Rozpoznawanie mowy',wait=2); tap('Także przez dane',wait=10); shot('65-pobieranie')
for i in range(60):
    x=[t for t,d,_ in nodes() if t.startswith(('Pobier','Pobrany','Sprawdz','Niepobr','Czeka','Pusta'))]; print(i,x,flush=True)
    if any(t.startswith('Pobrany') for t in x) and any(t.startswith('Pusta') for t in x): break
    time.sleep(10)
shot('66-koniec'); tap('Kolejka',wait=2); shot('67')
print(sh('ls','-lR','/sdcard/Documents')); print(sh('sh','-c','"cat /sdcard/Documents/Magazyn/NotatkiZWody/*.md"'))
