import urllib.request, io, zipfile, json, datetime as dt, concurrent.futures as cf
B="https://s3-ap-northeast-1.amazonaws.com/data.binance.vision/data/spot"
def get(u):
    for n in range(3):
        try: return zipfile.ZipFile(io.BytesIO(urllib.request.urlopen(u,timeout=30).read()))
        except urllib.error.HTTPError as e:
            if e.code in(403,404): return None
        except Exception: pass
    return None
def rows(z):
    out=[]
    if z:
        for l in z.read(z.namelist()[0]).decode().splitlines():
            c=l.split(',')
            if not c[0].isdigit(): continue
            t=int(c[0]); t=t//1000 if t>1e14 else t
            out.append([t//1000,*map(float,c[1:6])])
    return out
def series(s):
    u=[]; y,m=2024,11
    while (y,m)<(2026,12): u.append(f"{B}/monthly/klines/{s}/15m/{s}-15m-{y}-{m:02d}.zip"); y,m=(y+1,1) if m==12 else (y,m+1)
    u+=[f"{B}/daily/klines/{s}/15m/{s}-15m-2026-12-{d:02d}.zip" for d in range(1,22)]
    with cf.ThreadPoolExecutor(6) as p: r=list(p.map(lambda x:(x,rows(get(x))),u))
    miss=[x.split('15m-')[1] for x,v in r if not v]
    d={k[0]:k for _,v in r for k in v}; ks=sorted(d)
    json.dump([d[k] for k in ks],open(f"{s}.json","w"))
    f=lambda t:dt.datetime.fromtimestamp(t,dt.timezone.utc).isoformat()
    print(s,len(ks),f(ks[0]) if ks else '',f(ks[-1]) if ks else '','missing files:',miss, 'gaps:',sum(1 for a,b in zip(ks,ks[1:]) if b-a!=900))

import sys
for c in sys.argv[1:]: series(c+"USDT")
