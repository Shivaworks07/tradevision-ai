# Daily files -> adjusted price tables (days x stocks), kept as numpy. Renamed companies are joined; splits and bonuses adjusted.
import glob,os,csv,datetime as dt,numpy as np,pandas as pd
D=os.path.dirname(os.path.abspath(__file__))+'/'
ren={}
for r in csv.reader(open(D+'e.csv',encoding='utf8',errors='replace')):
    if len(r)>=4 and r[1].strip()!=r[2].strip():
        try: ren.setdefault(r[1].strip(),[]).append((dt.datetime.strptime(r[3].strip(),'%d-%b-%Y').date(),r[2].strip()))
        except ValueError: pass
def now(s,d):
    for _ in range(8):
        n=[x for x in ren.get(s,[]) if x[0]>d]
        if not n: return s
        d,s=min(n)
    return s
fr=[]
for f in sorted(glob.glob(D+'bhav/*.csv')):
    d=dt.date.fromisoformat(os.path.basename(f)[:10]); x=pd.read_csv(f,header=None,names=['s','ser','o','h','l','c','p','q','v','isin'],dtype={'s':str,'ser':str,'isin':str},keep_default_na=False,na_values=[''])
    x['s']=[now(a.strip(),d) for a in x.s]; x['d']=d; x['ser']=np.where(x['isin'].astype(str).str.startswith(('INE','IN9')),x.ser,'FUND'); fr.append(x.drop(columns='isin'))
x=pd.concat(fr); x=x[(x.c>0)&(x.o>0)].sort_values('v').drop_duplicates(['d','s'],keep='last')
P={k:x.pivot(index='d',columns='s',values=k).astype('float32') for k in('o','h','l','c','p','v')}
P['eq']=x.assign(e=(x.ser=='EQ')).pivot(index='d',columns='s',values='e').fillna(False).astype(bool)
C,O,PC=P['c'],P['o'],P['p']; last=C.ffill().shift()
g=(O/last).values                                   # overnight move against the real last close
R=np.array([1/2,1/5,1/10,1/3,1/4,2/3,3/4,3/5,2/5,4/5,5/6,1/6,1/20,1/8,5/7,2/7,1/7,1/11,1/21,1/9,1/16,3/8,4/7,1/100,1/50,1/15,1/25,1/12,1/13,1/26,1/40])
fac=np.ones_like(g)
near=np.abs(g[:,:,None]/R-1).argmin(2) if False else None
cand=np.argwhere((g<.86)&(g>0))
hits=[]
for i,j in cand:
    k=np.abs(g[i,j]/R-1).argmin(); 
    if abs(g[i,j]/R[k]-1)<.07 and g[i,j]<.71 and R[k]<.7: fac[i,j]=R[k]; hits.append((C.index[i],C.columns[j],round(float(g[i,j]),3),round(R[k],3)))
for i,j in np.argwhere(g>1.9):                      # reverse splits
    m=round(g[i,j]); 
    if abs(g[i,j]/m-1)<.07: fac[i,j]=m; hits.append((C.index[i],C.columns[j],round(float(g[i,j]),3),m))
adj=np.cumprod(fac[::-1],0)[::-1]; adj=np.vstack([adj[1:],np.ones((1,adj.shape[1]))]).astype('float32')   # multiply earlier prices
np.savez(D+'px.npz',o=O.values*adj,h=P['h'].values*adj,l=P['l'].values*adj,c=C.values*adj,v=P['v'].values,raw=C.values,eq=P['eq'].values,d=np.array([str(i) for i in C.index]),s=np.array(C.columns,dtype=str))
print('days',len(C),'stocks',C.shape[1],'splits/bonuses found',len(hits))
for s in('RELIANCE','NIFTYBEES','IRCTC','INFY','YESBANK'): print(s,[h[0:1]+h[2:] for h in hits if h[1]==s],'first',C[s].dropna().index[0],'last',C[s].dropna().index[-1])
i=C.index.get_loc(dt.date(2017,9,7)) if dt.date(2017,9,7) in C.index else None
if i: print('RELIANCE bonus day: prev close',C['RELIANCE'].iloc[i-1],'file prevclose',PC['RELIANCE'].iloc[i],'open',O['RELIANCE'].iloc[i])
