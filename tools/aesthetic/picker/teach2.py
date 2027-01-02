import json,numpy as np,collections
from clipm import *;from lab_D import y;from sklearn.metrics import roc_auc_score as auc
M=json.load(open('/tmp/oi/D.json'));T=np.load('teacher.npz')
E=[]
for p in range(0,len(M),32): E.append(enc([Image.open(f"/tmp/oi/D/{m['id']}.jpg").convert('RGB') for m in M[p:p+32]]))
E=np.concatenate(E);np.savez('/tmp/oi/D_emb.npz',e=E)
Y=[y(i) for i in range(len(M))];k=np.array([v is not None for v in Y]);Y=np.array([v or 0 for v in Y]);s=E@T['w']+T['b'];K=np.array([m['kind'] for m in M])
print('good',Y[k].sum(),'dull',(1-Y[k]).sum(),'AUC old teacher',auc(Y[k],s[k]))
for q in sorted(set(K)): j=k&(K==q);print(q,np.median(s[j&(Y==1)]).round(2),np.median(s[j&(Y==0)]).round(2),'good>-.1',(s[j&(Y==1)]>-.1).mean().round(2),'dull<',(s[j&(Y==0)]<-.1).mean().round(2))
import torch,torch.nn.functional as F
def fit(e,y,lam):
    dw=torch.zeros(512,requires_grad=True);a=torch.ones(1,requires_grad=True);b=torch.zeros(1,requires_grad=True);e=torch.tensor(e);y=torch.tensor(y,dtype=torch.float32);b0=e@torch.tensor(T['w'])+float(T['b']);o=torch.optim.LBFGS([dw,a,b],max_iter=200)
    def c(): o.zero_grad();l=F.binary_cross_entropy_with_logits(b0*a+e@dw+b,y)+lam*(dw**2).sum();l.backward();return l
    o.step(c);return dw.detach().numpy(),float(a),float(b)
r=np.random.default_rng(0);ix=np.where(k)[0];r.shuffle(ix);f=np.array_split(ix,5)
for lam in(.3,.1,.03,.01,.003,.001):
    p=np.zeros(len(Y))
    for h in f:
        t=np.setdiff1d(ix,h);dw,a,b=fit(E[t],Y[t],lam);p[h]=s[h]*a+E[h]@dw+b
    print(lam,'cv auc',round(auc(Y[ix],p[ix]),4),'acc',((p[ix]>0)==Y[ix]).mean().round(3))
