# Walk-forward: train on earlier dates only, trade the next year. Run "build" (2016-2021) first; "final" (2022-2026) once.
import sys,numpy as np,pandas as pd,os; from model import *; from concurrent.futures import ProcessPoolExecutor
D=os.path.dirname(os.path.abspath(__file__))+'/'; Z=np.load(D+'px.npz'); o,h,l,c,v,raw,eq=[Z[k] for k in('o','h','l','c','v','raw','eq')]; days=pd.to_datetime(Z['d']); sy=Z['s']
HOLD=20; STEP=5; UNI=300
def roll(a,n,f): return getattr(pd.DataFrame(a).rolling(n,min_periods=int(n*.8)),f)().values
cf=pd.DataFrame(c).ffill(limit=5).values; of=np.where(np.isnan(o),cf,o)
def past(n): x=np.full_like(cf,np.nan); x[n:]=cf[n:]/cf[:-n]-1; return x
r1=past(1); med=roll(np.nan_to_num(v),60,'median'); hi=roll(np.where(np.isnan(h),cf,h),250,'max'); ma=lambda n:roll(cf,n,'mean')
up=roll(np.clip(r1,0,None),14,'mean'); dn=roll(-np.clip(r1,None,0),14,'mean'); on=of[1:]/cf[:-1]-1; on=np.vstack([np.full((1,on.shape[1]),np.nan),on]); intr=cf/of-1
F={'ret5':past(5),'ret21':past(21),'ret63':past(63),'ret126':past(126),'mom12_1':np.vstack([np.full((21,cf.shape[1]),np.nan),past(231)[:-21]]),'vol21':roll(r1,21,'std'),'vol126':roll(r1,126,'std'),
 'off_high':cf/hi-1,'ma50':cf/ma(50)-1,'ma200':cf/ma(200)-1,'rsi':up/(up+dn),'volratio':roll(np.nan_to_num(v),5,'mean')/med,'size':med,'illiq':roll(np.abs(r1)/np.where(v>0,v,np.nan),60,'mean'),'maxday':roll(r1,21,'max'),
 'overnight':roll(on,60,'mean'),'intraday':roll(intr,60,'mean'),'range':roll((h-l)/c,21,'mean')}
FN=list(F); T=len(days); isetf=np.zeros(len(sy),bool)
seen=np.cumsum(~np.isnan(c),0); ok=(seen>=260)&(raw>20)&eq&~isetf&(roll((~np.isnan(c)).astype(float),20,'mean')>.95)
# buy at the next day's open; value later = last price known (a stock that stops trading keeps its last price)
buyp=np.full_like(o,np.nan); buyp[:-1]=np.where(np.isnan(o[1:]),np.nan,o[1:]); fullc=pd.DataFrame(c).ffill().values; fo=np.where(np.isnan(o),fullc,o)
fwd=np.full_like(o,np.nan); fwd[:-HOLD-1]=fo[HOLD+1:]/buyp[:-HOLD-1]-1
def cs(x): r=pd.DataFrame(x).rank(axis=1,pct=True).values; return r-.5
dates=np.arange(265,T-1,STEP); rows=[]
def build():
    X=[];y=[];di=[];si=[];fr=[]
    for t in dates:
        m=np.where(ok[t],med[t],np.nan); q=np.argsort(-np.nan_to_num(m,nan=-1))[:UNI]; q=q[(m[q]>0)&~np.isnan(buyp[t,q])]
        X.append(np.column_stack([pd.Series(F[k][t,q]).rank(pct=True).values-.5 for k in FN])); fr.append(fwd[t,q]); y.append(pd.Series(fwd[t,q]).rank(pct=True).values-.5); di.append(np.full(len(q),t)); si.append(q)
    return np.vstack(X),np.concatenate(y),np.concatenate(di),np.concatenate(si),np.concatenate(fr)
X,y,di,si,fr=build(); yr=days.year.values[di]
def one(Y):
    first=di[yr==Y].min(); tr=(di+HOLD+1<first)&~np.isnan(y); te=yr==Y; out={}
    out['gbm']=np.mean([GBM(seed=k).fit(X[tr],y[tr]).predict(X[te]) for k in range(3)],0); m=GBM().fit(X[tr],y[tr]); out['ridge']=Ridge().fit(X[tr],y[tr]).predict(X[te]); return Y,out,m.gain/m.gain.sum()
def port(score,te,N=20,buf=40,val=12500,offs=range(4)):
    """N equal trades, held in 20-day steps; keep a stock while it stays in the top buf. Mean of 4 start weeks. Monthly results after costs."""
    ch=lambda val:(min(20,.001*val)*2*1.18+val*(.002+.00015+2*1.18*.0000317)+23.6)/val+.002     # charges + 0.1% slippage each way
    res=[];turn=[];D0=np.unique(di[te])
    for k in offs:
        held=set();r=[];ix=[]
        for t in D0[k::HOLD//STEP]:
            m=te&(di==t); s=si[m]; z=score[m]; f=fr[m]
            if np.isnan(f).all(): continue
            order=s[np.argsort(-z,kind='stable')]; rank={a:i for i,a in enumerate(order)}; keep=[a for a in held if rank.get(a,9999)<buf]; keep=sorted(keep,key=lambda a:rank[a])[:N]; new=[a for a in order if a not in keep][:N-len(keep)]; H=set(keep)|set(new)
            fm=dict(zip(s,f)); g=np.nanmean([fm[a] for a in H]); tv=len(new)/N; r.append((g,g-tv*ch(val),g-tv*ch(50000),np.nanmean(f))); ix.append(t); turn.append(tv); held=H
        res.append(pd.DataFrame(r,index=ix,columns=['gross','net12k','net50k','avg']))
    return res,np.mean(turn)
def line(n,score,te,**k):
    R,tv=port(score,te,**k); a=lambda q:np.mean([((1+r[q]).prod()**(252/HOLD/len(r))-1)*100 for r in R]); ex=pd.concat([(r.net12k-r.avg) for r in R]); one=[(r.net12k-r.avg) for r in R]; t=np.mean([e.mean()/(e.std()/len(e)**.5) for e in one])
    dd=np.mean([((1+r.net12k).cumprod()/(1+r.net12k).cumprod().cummax()-1).min()*100 for r in R])
    by={}
    for e in one:
        for i,q in e.items(): by.setdefault(days[i].year,[]).append(q)
    print(f'{n:26} a year: gross {a("gross"):+5.1f}%  net {a("net12k"):+5.1f}% (50k trades {a("net50k"):+5.1f}%)  average stock {a("avg"):+5.1f}%  | beats it by {ex.mean()*100:+.2f}%/20d t={t:+.1f}  worst fall {dd:.0f}%  new {tv*100:.0f}%/20d | by year '+' '.join(f'{Y%100}:{np.mean(q)*100:+.1f}' for Y,q in sorted(by.items())),flush=True)
def go(Y0,Y1):
    te=(yr>=Y0)&(yr<=Y1); P={k:np.full(len(y),np.nan) for k in('gbm','ridge')}; G=0
    with ProcessPoolExecutor(4) as ex:
        for Y,out,g in ex.map(one,range(Y0,Y1+1)):
            for k in out: P[k][yr==Y]=out[k]
            G=G+g
    P['mix']=P['gbm']/np.nanstd(P['gbm'])+P['ridge']/np.nanstd(P['ridge'])
    P['12-month momentum']=X[:,FN.index('mom12_1')]; P['near 52-week high']=X[:,FN.index('off_high')]; P['low volatility']=-X[:,FN.index('vol126')]
    print(f'{Y0}-{Y1}: {te.sum()} stock-weeks, {len(np.unique(di[te]))} dates')
    for k in P:
        s=pd.DataFrame({'a':P[k][te],'b':y[te],'d':di[te]}).dropna(); ic=s.groupby('d').apply(lambda q:q.a.corr(q.b)); line(k,np.nan_to_num(P[k],nan=-9),te); print(f'{"":26} rank correlation {ic.mean():+.3f}, positive on {100*(ic>0).mean():.0f}% of dates')
    r=np.random.default_rng(0); line('random 20',r.random(len(y)),te)
    b=np.flatnonzero(sy=='NIFTYBEES')
    if len(b): t=np.flatnonzero((days.year>=Y0)&(days.year<=Y1)&~np.isnan(c[:,b[0]])); print(f'NIFTY 50 fund: {((c[t[-1],b[0]]/c[t[0],b[0]])**(252/len(t))-1)*100:+.1f}% a year')
    print('what the trees use most:',', '.join(f'{FN[i]} {G[i]/(Y1-Y0+1)*100:.0f}%' for i in np.argsort(-G)[:8]))
if __name__=='__main__': go(*((2016,2021) if sys.argv[1]=='build' else (2022,2026)))
