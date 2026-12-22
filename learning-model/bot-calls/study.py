# Can a model that keeps relearning pick the better calls? Walk-forward: always trained on calls that had already finished.
import sys,json,glob,os,warnings; warnings.filterwarnings('ignore')
import numpy as np,pandas as pd; from concurrent.futures import ProcessPoolExecutor
L=os.path.dirname(os.path.abspath(__file__)); sys.path.insert(0,L+'/../monthly-stocks'); from model import GBM
C=['s','t','rA','rB','risk','fwd','win','bars','conf','bull','bear','net','atr','rsi','macd','vol','pat','stopatr','r1','r5','r20','r60','rw','m20','m50','m100','offhi','offlo','cpos']; F=C[8:]
def load(k):
    d=pd.read_csv(f'{L}/out/{k}.csv',header=None,names=C); d['t']=pd.to_datetime(d.t,unit='ms')
    if k.startswith('stock'):
        P={os.path.basename(f)[:-4]:pd.read_csv(f,header=None,index_col=0)[4] for f in glob.glob(L+'/stk/*.csv')}; c=pd.DataFrame(P); Q=pd.DataFrame({os.path.basename(f)[:-4]:pd.read_csv(f,header=None,index_col=0)[6] for f in glob.glob(L+'/stk/*.csv')}).fillna(0)>0; c=c.sort_index(); Q=Q.reindex(c.index).fillna(False); c.index=pd.to_datetime(c.index,unit='s'); Q.index=c.index
        M=pd.DataFrame({f'mk{n}':(c.pct_change(n,fill_method=None).clip(-.9,3)).where(Q).mean(axis=1) for n in(1,5,20,60)}); M['breadth']=(c>c.rolling(50,min_periods=40).mean()).where(Q).astype(float).mean(axis=1); cost=.0062+.002; hz=pd.Timedelta(days=16 if k=='stock' else 92)
        b=(c.pct_change(1,fill_method=None)).where(Q).mean(axis=1); M['mkvol']=b.rolling(20).std()
    else:
        m={'c15m':1,'c30m':2,'c1h':4,'c4h':16}[k]; c={}
        for f in glob.glob(L+'/multi/*USDT.json'):
            a=np.array(json.load(open(f))); x=pd.Series(a[:,4],pd.to_datetime(a[:,0],unit='s')); c[os.path.basename(f)[:-9]]=x.resample(f'{15*m}min').last()
        c=pd.DataFrame(c); M=pd.DataFrame({f'mk{n}':c.pct_change(n,fill_method=None).mean(axis=1) for n in(1,5,20,60)}); M['breadth']=(c>c.rolling(50).mean()).mean(axis=1)
        for n in(5,20,60,200): M[f'btc{n}']=c['BTC'].pct_change(n,fill_method=None)
        M['mkvol']=c['BTC'].pct_change(fill_method=None).rolling(50).std(); cost=.003; hz=pd.Timedelta(minutes=15*m*25)
    d=d.join(M,on='t'); d['rel20']=d.r20-d.mk20; d['rel60']=d.r60-d.mk60; d['hour']=d.t.dt.hour; d['dow']=d.t.dt.dayofweek
    return d.sort_values('t').reset_index(drop=True),F+list(M.columns)+['rel20','rel60','hour','dow'],cost,hz
def trans(tr,te):
    q=np.linspace(0,1,33)[1:-1]; E=[np.unique(np.nanquantile(tr[:,j],q)) for j in range(tr.shape[1])]
    g=lambda X:np.column_stack([(np.searchsorted(E[j],X[:,j],side='right')+.5)/33-.5 for j in range(X.shape[1])]); return g(tr),g(te)
def job(a):
    Xt,y,Xe,s,leaf=a; A,B=trans(Xt,Xe); return np.mean([GBM(trees=120,lr=.05,depth=3,leaf=leaf,seed=s+k).fit(A,y).predict(B) for k in range(2)],0)
def tstat(x,t,freq): m=x.groupby(t.dt.to_period(freq)).agg(['sum','count']); mu=x.mean(); r=m['sum']-mu*m['count']; return mu/(np.sqrt((r**2).sum())/len(x))
def run(k):
    d,fe,cost,hz=load(k); st=k.startswith('stock'); d['pct']=(d.rA*d.risk-cost)*100; d['R']=d.rA-cost/d.risk; X=d[fe].values.astype(float); y=np.clip(d.pct.values,*np.nanpercentile(d.pct,[1,99])); step='QS'
    edges=pd.date_range('2016-01-01' if st else '2025-11-01','2027-01-01' if st else '2027-01-01',freq='6MS' if st else '2MS'); jobs=[];ix=[]
    for i,(a,b) in enumerate(zip(edges[:-1],edges[1:])):
        tr=np.flatnonzero((d.t<a-hz).values); te=np.flatnonzero(((d.t>=a)&(d.t<b)).values)
        if len(te)==0 or len(tr)<3000: continue
        if len(tr)>200000: tr=np.random.default_rng(i).choice(tr,200000,replace=False)
        jobs.append((X[tr],y[tr],X[te],i*10,max(200,len(tr)//150))); ix.append(te)
    p=np.full(len(d),np.nan)
    with ProcessPoolExecutor(4) as ex:
        for te,o in zip(ix,ex.map(job,jobs)): p[te]=o
    d['p']=p; e=d[~np.isnan(p)].copy(); fr='M' if st else 'W'
    print(f'\n== {k}: {len(d)} buy calls, {len(e)} judged on unseen time ({e.t.min().date()} to {e.t.max().date()}), costs {cost*100:.2f}%')
    def ln(n,q):
        if len(q)<30: return print(f'  {n:34} only {len(q)}')
        by=q.groupby(q.t.dt.year if st else q.t.dt.to_period('Q')).pct.mean(); print(f'  {n:34} {len(q):6} calls  reached target {q.win.mean()*100:4.0f}%  in profit {(q.pct>0).mean()*100:4.0f}%  avg {q.pct.mean():+.3f}% {q.R.mean():+.3f}R  t={tstat(q.pct,q.t,fr):+.1f} | '+' '.join(f'{str(a)[2:]}:{v:+.2f}' for a,v in by.items()))
    ln('every call 55%+',e); ln('calls of 70%+ confidence',e[e.conf>=70]); ln('calls of 80%+ confidence',e[e.conf>=80])
    # the bar comes from earlier predictions only: top x% of the scores of the period before
    for z in(.5,.2,.1,.05):
        keep=np.zeros(len(d),bool)
        for a,b in zip(ix[:-1],ix[1:]): keep[b]=p[b]>np.quantile(p[a],1-z)
        ln(f'model: best {int(z*100)}% of calls',d[keep])
    if st:
        dd=d[~np.isnan(p)].copy(); dd['rk']=dd.groupby('t').p.rank(ascending=False,method='first'); dd['rc']=dd.groupby('t').conf.rank(ascending=False,method='first'); up=dd.mk60>0
        ln('best 5 each day by model',dd[dd.rk<=5]); ln('best 5 each day by confidence',dd[dd.rc<=5]); ln('best 5 by model, market rising',dd[(dd.rk<=5)&up]); ln('every call, market rising',dd[up])
        g=dd[dd.rk<=5].groupby('t').pct.mean()-dd.groupby('t').pct.mean(); g=g.reset_index(); print('  model top 5 minus all calls of the same day: %+.3f%% t=%+.1f'%(g.pct.mean(),tstat(g.pct,g.t,'Q')))
        z=dd[dd.rk<=5]; print('  top 5 by model held 20 days instead: %+.2f%% after costs; all calls %+.2f%%'%(z.fwd.mean()*100-cost*100,dd.fwd.mean()*100-cost*100)); print('  average days held',z.bars.mean().round(1))
    ln('model expects a profit',e[e.p>0]); ln('model: worst 20%',e[e.p<e.p.quantile(.2)])
    print('  rank correlation of score and result: %+.3f'%e[['p','pct']].corr(method='spearman').iloc[0,1]); d[['s','t','pct','R','p','conf','fwd','risk','win']].to_pickle(f'{L}/pred_{k}.pkl')
if __name__=='__main__':
    for k in sys.argv[1:]: run(k)
