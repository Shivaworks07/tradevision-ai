# The same test made harder: stops fill at the open when the price gaps through, vanished companies stay in, and a real account with slots.
import warnings; warnings.filterwarnings('ignore')
from study import *; import study
d,fe,cost,hz=load('stockD'); hz=pd.Timedelta(days=95); H=60
px={}
for f in glob.glob(L+'/stk/*.csv'):
    a=pd.read_csv(f,header=None).values; px[os.path.basename(f)[:-4]]=(pd.to_datetime(a[:,0],unit='s'),a[:,1],a[:,2],a[:,3],a[:,4])
SL=.001; ch=lambda v:(min(20,.001*v)*2*1.18+v*(.002+.00015+2*1.18*.0000317)+23.6)/v+2*SL
out=np.full((len(d),3),np.nan)
for s,g in d.groupby('s'):
    t,o,h,l,c=px[s]; i=t.searchsorted(g.t.values)+1; n=len(c)
    for ix,k,r in zip(g.index,i,g.risk.values):
        if k>=n: continue
        e=o[k]; st=e*(1-r); tg=e*(1+1.5*r); m=min(n,k+H); x=None
        for j in range(k,m):
            if j>k and o[j]<=st: x=o[j];break
            if l[j]<=st: x=st;break
            if j>k and o[j]>=tg: x=o[j];break
            if h[j]>=tg: x=tg;break
        if x is None: j=m-1; x=c[j]
        out[ix]=(x/e-1,j-k+1,t[j].value)
d['g']=out[:,0]; d['bars']=out[:,1]; d['xt']=pd.to_datetime(out[:,2]); d=d[~d.g.isna()].reset_index(drop=True); d['pct']=(d.g-ch(12500))*100; d['R']=d.pct/100/d.risk; d['win']=d.g>1.4*d.risk
X=d[fe].values.astype(float); y=np.clip(d.pct.values,*np.percentile(d.pct,[1,99])); edges=pd.date_range('2016-01-01','2027-01-01',freq='6MS'); jobs=[];ix=[]
for i,(a,b) in enumerate(zip(edges[:-1],edges[1:])):
    tr=np.flatnonzero((d.t<a-hz).values); te=np.flatnonzero(((d.t>=a)&(d.t<b)).values)
    if len(te): jobs.append((X[tr],y[tr],X[te],i*10,max(200,len(tr)//150))); ix.append(te)
p=np.full(len(d),np.nan)
with ProcessPoolExecutor(4) as ex:
    for te,o in zip(ix,ex.map(job,jobs)): p[te]=o
d['p']=p
for a,b in zip(ix[:-1],ix[1:]):
    for z in(.2,.1): d.loc[b,f'k{int(z*100)}']=p[b]>np.quantile(p[a],1-z)
e=d[(d.t>='2016-07-01')].copy()
def ln(n,q): by=q.groupby(q.t.dt.year).pct.mean(); print(f'{n:30} {len(q):6} calls  profit {(q.pct>0).mean()*100:3.0f}%  avg {q.pct.mean():+.2f}% {q.R.mean():+.3f}R t={tstat(q.pct,q.t,"Q"):+.1f} days {q.bars.mean():.0f} | '+' '.join(f'{str(a)[2:]}:{v:+.1f}' for a,v in by.items()))
ln('every call',e); ln('70%+ confidence',e[e.conf>=70]); ln('model best 20%',e[e.k20==True]); ln('model best 10%',e[e.k10==True])
d.to_pickle(L+'/hard.pkl')
