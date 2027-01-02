import torch
import json,random,numpy as np
from clipm import *
random.seed(5);T=np.load('teacher2.npz');L=json.load(open('/tmp/oi/VL.json'));X=[];B=[];Y=[];F=[]
def add(im,bs,f):
    W,H=im.size;X.append(np.asarray(im.resize((256,256),2)));B.append(bs);F.append(f);Y.append(enc([im.crop((int(b[0]*W),int(b[1]*H),int(b[2]*W),int(b[3]*H))) for b in bs])@T['w']+T['b'])
def rb(cx=None,cy=None):
    w=random.uniform(.4,.95);h=random.uniform(.38,.95);x=random.uniform(0,1-w) if cx is None else min(max(cx-w*random.uniform(.3,.7),0),1-w);y=random.uniform(0,1-h) if cy is None else min(max(cy-h*random.uniform(.3,.7),0),1-h);return [x,y,x+w,y+h]
for m in L:
    b=m['box'];c=((b[0]+b[2])/2,(b[1]+b[3])/2);add(Image.open(f"/tmp/oi/VL/{m['id']}.jpg").convert('RGB'),[rb(*c),rb(*c),rb(),rb(),[0,0,1,1]],m['id'])
g=np.random.default_rng(8)
for k in range(120):  # bare walls, real ones cut from above the thing, and made-up ones
    if k%2: im=Image.open(f"/tmp/oi/VL/{random.choice(L)['id']}.jpg").convert('RGB').crop((0,0,768,400)).resize((600,800))
    else:
        c=g.uniform(70,225)+g.normal(0,10,3);y,x=np.mgrid[0:800,0:600]/800.;a=g.uniform(0,6.3);im=Image.fromarray(np.clip(c+((np.cos(a)*x+np.sin(a)*y)*g.uniform(0,60))[...,None]+g.normal(0,g.uniform(1,7),(800,600,3)),0,255).astype('u1'))
    add(im,[rb(),rb(),rb(),rb(),[0,0,1,1]],'wall')
Y=np.stack(Y);print('things',Y[:len(L)].mean(0),'walls',Y[len(L):].mean(0))
torch.save({'x':torch.from_numpy(np.stack(X)).permute(0,3,1,2),'b':torch.tensor(np.array(B),dtype=torch.float32),'y':torch.tensor(Y),'f':F},'/tmp/oi/extra.pt')
