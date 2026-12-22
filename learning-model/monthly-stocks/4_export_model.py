# Trains the live model on every finished date and writes it as JSON; also writes test vectors for the Java port.
import warnings; warnings.filterwarnings('ignore')
import json; from run import *
last=T-1; tr=(di+HOLD+1<=last)&~np.isnan(y); K=3; ms=[GBM(seed=k).fit(X[tr],y[tr]) for k in range(K)]
trees=[{'f':[int(a) for F,_ in t for a in F],'a':[int(a) for _,A in t for a in A],'v':[round(float(q)/K,8) for q in v]} for m in ms for t,v in m.T]
json.dump({'trainedOn':f'{days[di[tr].min()].date()} to {days[di[tr].max()].date()}','rows':int(tr.sum()),'features':FN,'trees':trees},open('model.json','w'),separators=(',',':'))
P=np.mean([m.predict(X) for m in ms],0); mom=X[:,FN.index('mom12_1')]
import csv
w=csv.writer(open('truth.csv','w'))
for t in np.unique(di)[-250::25]:
    m=di==t; s=si[m]; w.writerow([str(days[t].date()),'WINNERS']+list(sy[s[np.argsort(-np.nan_to_num(mom[m],nan=-9),kind='stable')][:60]])); w.writerow([str(days[t].date()),'MODEL']+list(sy[s[np.argsort(-P[m],kind='stable')][:60]]))
# day-by-day truth for the winners rule and the average stock, start week 0 of 2022
te=(yr>=2022); R,_=port(mom.copy(),te&~np.isnan(mom)|te,offs=[0]) if False else port(np.nan_to_num(mom,nan=-9),te,offs=[0]); r=R[0]; r.index=[str(days[i].date()) for i in r.index]; r.to_csv('truth_run.csv')
print(len(trees),'trees',os.path.getsize('model.json')//1024,'KB',r.tail(2))
