from lib import *
prep(); shot('01-pion'); tap('Głośność rozmowy'); shot('03-glosnosc'); swipe(300,1100,300,1101,50,1)
note(); shot('14-karta'); tap('Nagranie'); tap('Oba miejsca'); shot('15-karta2'); tap('Wybierz folder'); folder(); shot('16-po-folderze'); time.sleep(5)
print(sh('ls','-R','/sdcard/Documents')); print(sh('sh','-c','"cat /sdcard/Documents/Magazyn/NotatkiZWody/*.md"'))
sh('input','tap','400','1000'); sh('input','tap','400','1000'); time.sleep(1.5); shot('17-podwojne')
tap('Timer startu: wciśnij na sygnał 3')
for x,n in((9.81,'A'),(-9.81,'B')):
    rot(x,0); shot(f'2{n}-poziom'); tap('Połączeni'); shot(f'2{n}-osoby'); swipe(1100,700,1100,701,50,1.5); tap('Głośność rozmowy'); shot(f'2{n}-glosnosc'); swipe(1100,700,1100,701,50,1.5)
    X=2250 if n=='A' else 90
    swipe(X,300,X,800,300); shot(f'2{n}-tryb'); time.sleep(2.5); swipe(X,800,X,300,300); time.sleep(2.5)
    Z=2250-420 if n=='A' else 90+420
    swipe(Z,500,Z,800,700); time.sleep(1); shot(f'2{n}-zoom-w-dol')
    tap('Nagrywanie start',wait=4); shot(f'2{n}-nagrywa'); tap('Nagrywanie start',wait=4)
    note(4); shot(f'2{n}-karta'); tap('Porzuć')
rot(0,9.81)
for i in range(5): swipe(800,1000,300,1000,300,2)
shot('33-tryb-koncowy'); tap('Ustawienia',wait=3); tap('Dźwięk i notatki',wait=3); swipe(500,1900,500,500,300,2); shot('41-notatki'); tap('Rozpoznawanie mowy',wait=2); shot('42-model')
sh('am','force-stop',PK); sh('am','start','-n',PK+'/.MainActivity'); time.sleep(5); tap('Jestem zawodnikiem',wait=2)
sh('input','text','Iza'); time.sleep(1); sh('input','keyevent','61'); sh('input','text','ABCD'); time.sleep(1); sh('input','keyevent','111'); tap('Połącz z trenerem',wait=6); shot('52-zawodnik'); rot(9.81,0); shot('54-zawodnik-poziom')
