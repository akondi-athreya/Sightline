from ev2 import *; from things import things; from clipm import enc; import sys
T=np.load('teacher.npz');n=torch.load(sys.argv[1],weights_only=False);SKIP={61,62,64,66}   # chair, couch, bed, table
d=torch.load('/tmp/t/d.pt',weights_only=False);import random;random.seed(0);tr=d['train'][:];random.shuffle(tr)
def main(im):
    t=[r for r in things(im) if r[0]+0 not in SKIP];ar=lambda b:(b[2]-b[0])*(b[3]-b[1]);t=[r for r in t if ar(r[2])>=.008]
    if not t: return None
    m=max(t,key=lambda r:r[1]*ar(r[2])**.5);g=[r[2] for r in t if r[0]==m[0] and ar(r[2])>=.25*ar(m[2])];return [min(q[0] for q in g),min(q[1] for q in g),max(q[2] for q in g),max(q[3] for q in g)]
def inter(C,g): return (torch.minimum(C[:,2],torch.tensor(g[2]))-torch.maximum(C[:,0],torch.tensor(g[0]))).clamp(min=0)*(torch.minimum(C[:,3],torch.tensor(g[3]))-torch.maximum(C[:,1],torch.tensor(g[1]))).clamp(min=0)
def rule(C,g,full):
    ga=(g[2]-g[0])*(g[3]-g[1]);ba=(C[:,2]-C[:,0])*(C[:,3]-C[:,1]);i=inter(C,g);kept=i/ga;return .5*kept**2+.5*(i/ba/full).clamp(max=1)
def pick(q,g,W,full,wt=.5,s=.2):
    C=q['C'];ar=(C[:,2]-C[:,0])*(C[:,3]-C[:,1]);t=q['s'][:,0]+wt*q['s'][:,1]+s*ar.log()
    if W and g: t=t+W*rule(C,g,full)
    return int(t.argmax())
cf=[(0,.2),(.5,.2),(1,.2),(1,.35),(1.5,.25),(2,.35)]
im={('h',i):Image.open(f'coco/val2017/{H[j]}.jpg').convert('RGB') for i,j in enumerate(J)}
for s,D in(('train',tr[:100]),('test',d['test'])):
    for i,r in enumerate(D): im[(s,i)]=Image.open(f'/tmp/gaic/GAIC/images/{s}/{r[0]}').convert('RGB')
M={k:main(v) for k,v in im.items()};print('has a main thing',{s:np.mean([M[k] is not None for k in M if k[0]==s]).round(2) for s in('h','train','test')})
GA={k:[] for k in cf}
good_=[i for i in range(len(J)) if lab[i]==1]
for c in cf:
    P={s:[float((q.get('p') if 'p' in q else q.setdefault('p',people(q['C'],q['b'],q['y'])))[pick(q,M[(s,i)],*c)]) for i,q in enumerate(n[k])] for s,k in(('train','va'),('test','te'))}
    ks=[i for i in good_ if M[('h',i)] and .01<(M[('h',i)][2]-M[('h',i)][0])*(M[('h',i)][3]-M[('h',i)][1])<.2];cr=[];K=[];SH_=[];BA=[]
    for i in ks:
        q=n['hand'][i];k=pick(q,M[('h',i)],*c);b=q['C'][k];W,h=im[('h',i)].size;cr.append(im[('h',i)].crop((int(b[0]*W),int(b[1]*h),int(b[2]*W),int(b[3]*h))));g=M[('h',i)];x=float(inter(b[None],g));K.append(x/((g[2]-g[0])*(g[3]-g[1])));SH_.append(x/float((b[2]-b[0])*(b[3]-b[1])));BA.append(float((b[2]-b[0])*(b[3]-b[1])))
    w=enc(cr)@T['w']+T['b'];print(c,'VAL %.3f TEST %.3f'%(np.mean(P['train']),np.mean(P['test'])),f'| small things n={len(ks)} kept {np.mean(K):.2f} share {np.mean(SH_):.3f} box {np.mean(BA):.2f} clip {w.mean():.3f}')
