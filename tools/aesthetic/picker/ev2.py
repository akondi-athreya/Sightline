import sys,json,numpy as np,torch,glob; sys.path[:0]=['/tmp/a','/tmp/t']
from PIL import Image; from labels import *; from sklearn.metrics import roc_auc_score as auc; from scipy.stats import spearmanr
mu=torch.tensor([.485,.456,.406])[:,None,None];sd=torch.tensor([.229,.224,.225])[:,None,None]
nz=lambda u:((u/255.-mu)/sd)[None]
load=lambda f:torch.from_numpy(np.array(Image.open(f).convert('RGB').resize((256,256),2))).permute(2,0,1)
SH=[.75,.8,1,.5625]; EDGE=.01
def cands(asp,minw=.4,minh=.36,sizes=4,steps=5):
    o=[]
    for sh in SH:
        r=sh/asp;widest=min(.98,.86*r,.98,.98*r);nar=min(max(minw,minh*r),widest)
        for s in range(sizes):
            w=widest+(nar-widest)*s/(sizes-1);h=w/r
            for a in range(steps):
                for c in range(steps):
                    def pl(d,v): lo=max(EDGE,-d*.3);hi=min(1-EDGE,1+d*.3)-d;return lo+(hi-lo)*v/(steps-1)
                    x=pl(w,c);y=pl(h,a);o.append((x,y,x+w,y+h))
            if widest-nar<.01: break
    return torch.tensor(o,dtype=torch.float32)
def iou(A,B):
    w=(torch.minimum(A[:,None,2],B[None,:,2])-torch.maximum(A[:,None,0],B[None,:,0])).clamp(min=0);h=(torch.minimum(A[:,None,3],B[None,:,3])-torch.maximum(A[:,None,1],B[None,:,1])).clamp(min=0);i=w*h
    ar=lambda q:(q[:,2]-q[:,0])*(q[:,3]-q[:,1]);return i/(ar(A)[:,None]+ar(B)[None]-i)
def people(C,b,y):
    t=iou(C,b).topk(4,1);w=t.values**8;return (w*y[t.indices]).sum(1)/w.sum(1)
hand=[load(f'/tmp/a/coco/val2017/{H[i]}.jpg') for i in dull+good]; hs=[Image.open(f'/tmp/a/coco/val2017/{H[i]}.jpg').size for i in dull+good]
room=[load(f) for f in sorted(glob.glob('/tmp/a/lounge/**/*.*',recursive=True)) if 'depth' not in f and f[-3:] in('jpg','png')]; door=load('/tmp/a/looks/00.png')
lab=np.r_[np.zeros(len(dull)),np.ones(len(good))];J=np.array(dull+good)
def pairs(f):  # both ways round
    def g(u,b): 
        m=torch.stack([1-b[:,2],b[:,1],1-b[:,0],b[:,3]],1); return (f(nz(u),b)+f(nz(u.flip(2)),m))/2
    return g
def gate(f,wt=1.,size=.4):
    """worth of the box that would be drawn"""
    f=pairs(f)
    def one(u,a):
        C=cands(a);s=f(u,C);ar=((C[:,2]-C[:,0])*(C[:,3]-C[:,1])).log();k=int((s[:,0]+wt*s[:,1]+size*ar).argmax());whole=f(u,torch.tensor([[0.,0,1,1]]))[0,1];return float(s[k,1]),float(whole)
    with torch.no_grad():
        h=np.array([one(u,w/hh) for u,(w,hh) in zip(hand,hs)]);r=np.array([one(u,4/3) for u in room]);d=one(door,.75)
    o={}
    for n,c in(('box',lambda q:q[...,0]),('whole',lambda q:q[...,1]),('mean',lambda q:q.mean(-1))):
        s=c(h);rr=c(r);t=J>=160;o[n]=dict(tune=auc(lab[~t],s[~t]),test=auc(lab[t],s[t]),room=auc(np.r_[np.zeros(len(rr)),np.ones(int((lab*t).sum()))],np.r_[rr,s[t&(lab==1)]]),door=float(c(np.array(d))))
        # cut-off chosen on the tune half only
        q=np.sort(s[~t&(lab==1)])[int(.2*(lab[~t]==1).sum())];o[n].update(cut=q,dull_no=(s[t&(lab==0)]<q).mean(),good_yes=(s[t&(lab==1)]>=q).mean(),room_no=(rr<q).mean())
    return o
def gaic(f,D,wt=0.,size=.4):
    f=pairs(f);R=[];P=[];B=[];Sz=[]
    with torch.no_grad():
        for _,u,b,y,(W,H_) in D:
            s=f(u,b);s=s[:,0]+wt*s[:,1];R.append(spearmanr(s,y)[0]);C=cands(W/H_);p=people(C,b,y);s=f(u,C);ar=(C[:,2]-C[:,0])*(C[:,3]-C[:,1]);k=int((s[:,0]+wt*s[:,1]+size*ar.log()).argmax());P.append(float(p[k]));B.append(float(p.max()));Sz.append(float(ar[k]))
    return dict(srcc=np.mean(R),app_pick=np.mean(P),best=np.mean(B),area=np.mean(Sz))
