import numpy as np
NB=32
class GBM:
    """Small gradient-boosted trees on features already ranked to -0.5..0.5. Squared error, depth 3."""
    def __init__(s,trees=150,lr=.05,depth=3,leaf=1000,sub=.5,l2=50,seed=0): s.__dict__.update(trees=trees,lr=lr,depth=depth,leaf=leaf,sub=sub,l2=l2,seed=seed)
    @staticmethod
    def bin(X): return np.clip(((np.nan_to_num(X)+.5)*NB).astype(np.int16),0,NB-1).astype(np.uint8)
    def fit(s,X,y):
        B=s.bin(X); n,f=B.shape; rng=np.random.default_rng(s.seed); s.b=y.mean(); p=np.full(n,s.b); s.T=[]; s.gain=np.zeros(f)
        for _ in range(s.trees):
            idx=np.flatnonzero(rng.random(n)<s.sub); fs=rng.choice(f,max(1,int(f*.7)),replace=False); r=(y-p)[idx]; Bi=B[idx]; node=np.zeros(len(idx),int); tree=[]
            for d in range(s.depth):
                k=2**d; best=[(-1.,0,NB)]*k; tot=np.bincount(node,r,k); cnt=np.bincount(node,minlength=k); par=tot**2/(cnt+s.l2)
                for j in fs:
                    c=node*NB+Bi[:,j]; g=np.bincount(c,r,k*NB).reshape(k,NB).cumsum(1)[:,:-1]; m=np.bincount(c,minlength=k*NB).reshape(k,NB).cumsum(1)[:,:-1]
                    q=g**2/(m+s.l2)+(tot[:,None]-g)**2/(cnt[:,None]-m+s.l2)-par[:,None]; q[(m<s.leaf)|(cnt[:,None]-m<s.leaf)]=-1; a=q.argmax(1)
                    for t in range(k):
                        if q[t,a[t]]>best[t][0]: best[t]=(q[t,a[t]],j,a[t])
                for q,j,a in best:
                    if q>0: s.gain[j]+=q
                F=np.array([b[1] for b in best]); A=np.array([b[2] for b in best]); tree.append((F,A)); node=node*2+(Bi[np.arange(len(node)),F[node]]>A[node])
            k=2**s.depth; v=s.lr*np.bincount(node,r,k)/(np.bincount(node,minlength=k)+s.l2); s.T.append((tree,v)); p+=s._t(B,tree,v)
        return s
    @staticmethod
    def _t(B,tree,v):
        n=np.zeros(len(B),int); i=np.arange(len(B))
        for F,A in tree: n=n*2+(B[i,F[n]]>A[n])
        return v[n]
    def predict(s,X): B=s.bin(X); return s.b+sum(s._t(B,t,v) for t,v in s.T)
class Ridge:
    def __init__(s,l=.02): s.l=l
    def fit(s,X,y): X=np.nan_to_num(X); s.w=np.linalg.solve(X.T@X+s.l*len(X)*np.eye(X.shape[1])/12,X.T@(y-y.mean())); return s
    def predict(s,X): return np.nan_to_num(X)@s.w
if __name__=='__main__':
    import time
    r=np.random.default_rng(1); X=r.random((150000,18))-.5; y=.1*X[:,0]+.4*(X[:,1]>0)*(X[:,2])+r.normal(0,1,150000); t=time.time(); m=GBM().fit(X[:100000],y[:100000]); q=m.predict(X[100000:]); print('time',round(time.time()-t,1),'corr with truth',np.corrcoef(q,.1*X[100000:,0]+.4*(X[100000:,1]>0)*X[100000:,2])[0,1].round(3),'top',m.gain.argsort()[::-1][:3])
    y0=r.normal(0,1,150000); m=GBM().fit(X[:100000],y0[:100000]); print('pure noise: corr out of sample',np.corrcoef(m.predict(X[100000:]),y0[100000:])[0,1].round(4))
