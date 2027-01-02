import numpy as np,random,glob,os,json,zipfile,io,sys,time,torch
from clipm import *
from concurrent.futures import ThreadPoolExecutor
random.seed(1);PATCH=[];T=np.load('teacher2.npz');hs=set(json.load(open('handset.json')))
A=[f for f in sorted(glob.glob('eva/EVA_together/*.jpg'))]+[f for f in sorted(glob.glob('coco/val2017/*.jpg')) if os.path.basename(f)[:-4] not in hs]
random.shuffle(A);A=A[:3300]+sorted(glob.glob('/tmp/oi/D/*.jpg'))+sorted(glob.glob('/tmp/oi/U/*.jpg'))+PATCH
random.shuffle(A)
def box(W,H):
    while 1:
        r=random.choice([.75,.8,1,.5625,.75,1.33]);a=random.uniform(.1,.9);h=(a*W*H/r)**.5;w=h*r
        if w<=W and h<=H: x=random.uniform(0,W-w);y=random.uniform(0,H-h);return (x,y,x+w,y+h)
def view(f):
    try:
        im=Image.open(f).convert('RGB');W,H=im.size
        if min(W,H)<200: return None
        if random.random()<.65:   # the upright 3:4 picture a phone camera gives
            k=random.uniform(.6,1);h=min(H,W/.75)*k;w=h*.75;x=random.uniform(0,W-w);y=random.uniform(0,H-h);im=im.crop((int(x),int(y),int(x+w),int(y+h)))
        W,H=im.size;B=[(0,0,W,H)]+[box(W,H) for _ in range(4)]
        return np.asarray(im.resize((256,256),2)),[im.crop(tuple(map(int,b))).resize((224,224),3) for b in B],np.array(B)/[W,H,W,H],f
    except Exception as e: print(f,e);return None
X=[];BB=[];Y=[];F=[];t=time.time()
with ThreadPoolExecutor(3) as ex:
    for k in range(0,len(A),24):
        r=[q for q in ex.map(view,A[k:k+24]) if q]
        e=enc([c for q in r for c in q[1]]);s=e@T['w']+T['b'];j=0
        for q in r: X.append(q[0]);BB.append(q[2]);F.append(q[3]);Y.append(s[j:j+5]);j+=5
        if k%480==0: print(len(X),len(A),int(time.time()-t),flush=True)
        if k%4800==0 or k+24>=len(A): torch.save({'x':torch.from_numpy(np.stack(X)).permute(0,3,1,2),'b':torch.tensor(np.stack(BB),dtype=torch.float32),'y':torch.tensor(np.stack(Y)),'f':F},'v2.tmp');os.replace('v2.tmp','views2.pt')
print('done')
