# One account, limited slots, buys at the next open. A slot freed during a day is used from the next open. Idle money earns nothing.
import numpy as np,pandas as pd,os,sys,warnings; warnings.filterwarnings('ignore')
L=os.path.dirname(os.path.abspath(__file__)); d=pd.read_pickle(L+'/hard.pkl'); Z=np.load(L+'/../monthly-stocks/px.npz'); days=pd.to_datetime(Z['d']); sy=list(Z['s']); C=pd.DataFrame(Z['c']).ffill().values; O=np.where(np.isnan(Z['o']),C,Z['o']); col={s:i for i,s in enumerate(sy)}
d['di']=days.searchsorted(d.t.values); d['xi']=days.searchsorted(d.xt.values); d['ci']=d.s.map(col)
ch=lambda v:(min(20,.001*v)*2*1.18+v*(.002+.00015+2*1.18*.0000317)+23.6)+v*.002
def sim(q,rank,slots=15,a='2016-07-01',b='2026-12-21',seed=0,start=250000,offs=0):
    i0,i1=days.searchsorted(pd.Timestamp(a))+offs,days.searchsorted(pd.Timestamp(b)); by={k:g for k,g in q.groupby('di')}; rng=np.random.default_rng(seed); cash=start; pos={}; eq=[];n=0;w=0;use=[]
    for i in range(i0,i1):
        for s in [s for s,(sh,xi,xv,pd_) in pos.items() if xi<i]: sh,xi,xv,pd_=pos.pop(s); cash+=xv; n+=1; w+=xv>pd_
        E=cash+sum(sh*C[i,s] for s,(sh,_,_,_) in pos.items()); g=by.get(i-1)
        if g is not None and len(pos)<slots:
            z=g[rank].values if rank!='rand' else rng.random(len(g))
            for j in np.argsort(-z,kind='stable'):
                if len(pos)>=slots: break
                r=g.iloc[j]; s=int(r.ci)
                if s in pos: continue
                v=min(E/slots,cash)
                if v<3000: break
                e=O[i,s]
                if not e>0: continue
                pos[s]=(v/e,int(r.xi),v*(1+r.g)-ch(v),v); cash-=v
        E=cash+sum(sh*C[i,s] for s,(sh,_,_,_) in pos.items()); eq.append(E); use.append(1-cash/E)
    e=np.array(eq); y=(i1-i0)/248; yr=pd.Series(e,days[i0:i1]).groupby(days[i0:i1].year).last(); yr=(yr/yr.shift().fillna(start)-1)*100
    return (e[-1]/start)**(1/y)*100-100,(e/np.maximum.accumulate(e)-1).min()*100,n/y,w/max(n,1)*100,np.mean(use)*100,yr
def show(n,*a,**k):
    R=[sim(*a,offs=o,**k) for o in(0,7,14)]; m=[np.mean([r[j] for r in R]) for j in range(5)]; print(f'{n:34} {m[0]:+5.1f}% a year (starts: {" ".join(f"{r[0]:+.0f}" for r in R)})  worst fall {m[1]:.0f}%  {m[2]:.0f} trades/yr  won {m[3]:.0f}%  money used {m[4]:.0f}% | '+' '.join(f'{str(y)[2:]}:{v:+.0f}' for y,v in R[0][5].items()),flush=True)
if __name__=='__main__':
    show('bot today: 70%+, highest first',d[d.conf>=70],'conf'); show('60%+ calls, random choice',d[d.conf>=60],'rand')
    show('any call, model picks the order',d,'p'); show('model best 20%',d[d.k20==True],'p'); show('model best 10%',d[d.k10==True],'p')
    show('70%+ AND model best 20%',d[(d.k20==True)&(d.conf>=70)],'p'); show('model best 10%, random choice',d[d.k10==True],'rand')
    i0,i1=days.searchsorted(pd.Timestamp('2016-07-01')),len(days)-1; b=C[:,col['NIFTYBEES']]; f=b[i0:i1]; print('NIFTY 50 fund %+.1f%% a year, worst fall %.0f%%'%(((f[-1]/f[0])**(248/(i1-i0))-1)*100,(f/np.maximum.accumulate(f)-1).min()*100), ' '.join(f'{y%100}:{v:+.0f}' for y,v in ((lambda s:(s/s.shift().fillna(f[0])-1)*100)(pd.Series(f,days[i0:i1]).groupby(days[i0:i1].year).last())).items()))
