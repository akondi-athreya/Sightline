# the app's whole decision in Python, with the model's answers kept so that rules can be tried quickly
import sys,json,pickle,os;sys.path[:0]=['/tmp/a','/tmp/t']
import torch;torch.set_num_threads(2)
from ev2 import *;from net import *;from things import things
FURN={61,62,64,66};HOUSE={69,71,72,73,74,75,76,77,78,79,80,81,9,10,12,13}
def ar(b):return (b[2]-b[0])*(b[3]-b[1])
def together(t):
    t=[b for b in t if ar(b)>=.008]
    if not t: return None
    m=max(map(ar,t));g=[b for b in t if ar(b)>=.25*m];return [min(q[0] for q in g),min(q[1] for q in g),max(q[2] for q in g),max(q[3] for q in g)]
def seen(im):
    t=things(im);p=together([a[2] for a in t if a[0]==0]);q=[a for a in t if a[0]!=0 and a[0] not in FURN];th=None
    if q: m=max(q,key=lambda r:r[1]*ar(r[2])**.5);th=together([a[2] for a in q if a[0]==m[0]])
    return dict(person=p,thing=th,subjects=[a[2] for a in q if a[1]>=.5 and a[0] not in HOUSE])
VIS=(1/6,0,5/6,1)
def cv(asp):
    if not .74<asp<.76: return cands(asp)
    o=[];vw=VIS[2]-VIS[0]
    for sh_ in SH:
        r=sh_/asp;widest=min(vw*.98,.86*r,.98,.98*r);nar=min(max(.4,.36*r),widest)
        for s in range(4):
            w=widest+(nar-widest)*s/3;h=w/r;lx=max(.01,VIS[0]-.3*w);hx=min(.99,VIS[2]+.3*w)-w;ly=max(.01,-.3*h);hy=min(.99,1+.3*h)-h
            o+=[(x,y,x+w,y+h) for a in range(5) for c in range(5) for x in[lx+(hx-lx)*c/4] for y in[ly+(hy-ly)*a/4]]
            if widest-nar<.01: break
    return torch.tensor(o,dtype=torch.float32)
def look(fn,im):
    W,h=im.size;u=torch.from_numpy(np.array(im.resize((256,256),2))).permute(2,0,1);C=cv(W/h)
    with torch.no_grad(): return C.numpy(),fn(u,C).numpy()
def sh(C,g): return np.clip(np.minimum(C[:,2],g[2])-np.maximum(C[:,0],g[0]),0,None)*np.clip(np.minimum(C[:,3],g[3])-np.maximum(C[:,1],g[1]),0,None)
def decide(C,s,v,TW=1.,EN=.35,SW=.2,WW=.5,cut=-.1,subj=-.7,pers=-1.,second=False,share=.1):
    A=(C[:,2]-C[:,0])*(C[:,3]-C[:,1]);t=s[:,0]+WW*s[:,1]+SW*np.log(A);p=v['person'];p=p if p and p[2]-p[0]>.02 and p[3]-p[1]>.02 and (p[2]-p[0]<.95 or p[3]-p[1]<.95) else None;g=v['thing']
    if p: w=sh(C,p)/ar(p);t=t+2*(w**2)   # stand-in for PersonRules
    elif g and ar(g)>0: i=sh(C,g);w=i/ar(g);t=t+TW*(.5*w*w+.5*np.minimum(1,i/A/EN))
    isub=np.zeros(len(C),bool)
    for q in v['subjects']:
        if ar(q)>0: i=sh(C,q);isub|=(i>.85*ar(q))&(i>=share*A)
    k=int(t.argmax());need=pers if p else subj if isub[k] else cut
    if s[k,1]>=need: return k,k
    if second and not p:
        ok=np.where(isub&(s[:,1]>=subj)|(s[:,1]>=cut) if second==2 else isub&(s[:,1]>=subj))[0]
        if len(ok): return int(ok[t[ok].argmax()]),k
    return None,k
def sets():
    from lab_D import y
    D=json.load(open('/tmp/oi/D.json'));L=json.load(open('/tmp/oi/DL.json'));U=json.load(open('/tmp/oi/U.json'))
    o=[('D',m['kind'],y(i),f"/tmp/oi/D/{m['id']}.jpg",None) for i,m in enumerate(D)]+[('L','lone_thing',1,f"/tmp/oi/DL/{m['id']}.jpg",m['box']) for m in L]
    o+=[('C','coco',int(i in good),f'/tmp/a/coco/val2017/{H[i]}.jpg',None) for i in sorted(dull+good) if i<160]+[('R','lounge',0,f,None) for f in sorted(glob.glob('/tmp/a/lounge/**/color/*.*',recursive=True))]
    return o
if __name__=='__main__':
    ck,out=sys.argv[1:3];import tfl;fn=tfl.load(ck);S=sets();R=[]
    V=pickle.load(open('/tmp/oi/seen.pkl','rb')) if os.path.exists('/tmp/oi/seen.pkl') else {}
    for q in S:
        im=Image.open(q[3]).convert('RGB')
        if q[3] not in V: V[q[3]]=seen(im)
        R.append((*q,*look(fn,im),V[q[3]]))
    pickle.dump(V,open('/tmp/oi/seen.pkl','wb'));d=torch.load('/tmp/t/d.pt',weights_only=False);import random;random.seed(0);tr=d['train'][:];random.shuffle(tr);G=[]
    for n,u,b,yy,(W,h) in tr[:100]:
        C=cands(W/h)
        with torch.no_grad(): s=fn(u,C)
        f=f'/tmp/gaic/GAIC/images/train/{n}'
        if f not in V: V[f]=seen(Image.open(f).convert('RGB'))
        G.append((C.numpy(),s.numpy(),V[f],people(C,b,yy).numpy()))
    pickle.dump(V,open('/tmp/oi/seen.pkl','wb'));pickle.dump((R,G),open(out,'wb'))
