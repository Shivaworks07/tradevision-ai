# NSE daily price files, 2012 to now: equity rows only, one small csv per day. Skips days already done and holidays.
import datetime as dt, io, os, zipfile, csv, subprocess, sys, time
from concurrent.futures import ThreadPoolExecutor
D=os.path.dirname(os.path.abspath(__file__))+'/bhav/'; N='https://nsearchives.nseindia.com/content/'
def one(d):
    f=f'{D}{d}.csv'
    if os.path.exists(f): return 'have'
    new=d>=dt.date(2024,7,8)
    u=N+(f'cm/BhavCopy_NSE_CM_0_0_0_{d:%Y%m%d}_F_0000.csv.zip' if new else f'historical/EQUITIES/{d:%Y}/{d:%b}'.upper().replace('HISTORICAL/EQUITIES','historical/EQUITIES')+f"/cm{d:%d}{d:%b}".replace(f'{d:%b}',f'{d:%b}'.upper())+f'{d:%Y}bhav.csv.zip')
    for t in range(4):
        r=subprocess.run(['curl','-s','-m','25','-A','Mozilla/5.0','-w','%{http_code}','-o',f+'.zip',u],capture_output=True,text=True).stdout
        if r=='404':
            if os.path.exists(f+'.zip'): os.remove(f+'.zip')
            return 'holiday'
        if r=='200':
            try:
                z=zipfile.ZipFile(f+'.zip'); rows=csv.DictReader(io.StringIO(z.read(z.namelist()[0]).decode('utf8','replace')))
                k=('TckrSymb','SctySrs','OpnPric','HghPric','LwPric','ClsPric','PrvsClsgPric','TtlTradgVol','TtlTrfVal','ISIN') if new else ('SYMBOL','SERIES','OPEN','HIGH','LOW','CLOSE','PREVCLOSE','TOTTRDQTY','TOTTRDVAL','ISIN')
                out=[','.join(x.get(c,'') or '' for c in k) for x in rows if x[k[1]].strip() in ('EQ','BE','BZ')]
                if len(out)<500: return f'short {d}'
                open(f,'w').write('\n'.join(out)); os.remove(f+'.zip'); return 'ok'
            except Exception as e: err=str(e)
        time.sleep(2*(t+1))
    return f'fail {d} {r}'
a=dt.date(2012,1,1); days=[a+dt.timedelta(i) for i in range((dt.date(2026,12,21)-a).days+1)]; days=[d for d in days if d.weekday()<5]
from collections import Counter
c=Counter(); t0=time.time()
with ThreadPoolExecutor(5) as ex:
    for i,r in enumerate(ex.map(one,days)):
        c[r.split()[0]]+=1
        if r.split()[0] in('fail','short'): print(r,flush=True)
        if i%500==0: print(i,dict(c),round(time.time()-t0),flush=True)
print('done',dict(c),round(time.time()-t0))
