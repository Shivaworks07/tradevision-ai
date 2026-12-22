import numpy as np,pandas as pd,sys,os
Z=np.load(sys.argv[1]); out=sys.argv[2]; o,h,l,c,v,raw,eq=[Z[k] for k in('o','h','l','c','v','raw','eq')]; d=pd.to_datetime(Z['d']); sy=Z['s']
med=pd.DataFrame(np.nan_to_num(v)).rolling(60,min_periods=48).median().values; m=np.where(eq&(raw>20),med,-1); r=pd.DataFrame(-m).rank(axis=1,method='first').values; liq=(r<=300)&(m>0)
n=0
for j in np.flatnonzero(liq.any(0)):
    k=~np.isnan(c[:,j])
    if k.sum()<270: continue
    pd.DataFrame({'t':(d[k].values.astype('datetime64[s]').astype('int64')),'o':o[k,j],'h':h[k,j],'l':l[k,j],'c':c[k,j],'v':v[k,j]/c[k,j],'q':liq[k,j].astype(int)}).to_csv(f'{out}/{sy[j]}.csv',index=False,header=False); n+=1
print(n,'stocks')
