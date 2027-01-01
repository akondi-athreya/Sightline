import sys
src=open('thing2.py').read(); exec(src[:src.index("cf=[")].replace("SKIP={61,62,64,66}","SKIP={61,62,64,66,0}"))
from net import *; m=Picker(None);m.load_state_dict(torch.load('L2.pt'));m.eval();fn=pairs(m);r=np.random.default_rng(0)
def real():
    P=[]
    for f in [f'coco/val2017/{H[i]}.jpg' for i in range(320)]+sorted(glob.glob('lounge/**/color/*.*',recursive=True))+['looks/00.png']:
        im=Image.open(f).convert('RGB');g=np.asarray(im.convert('L'),'f');W,h=im.size
        for _ in range(12):
            w=int(W*r.uniform(.25,.4));hh=int(w*4/3)
            if hh>=h: continue
            x,y=int(r.integers(0,W-w)),int(r.integers(0,h-hh));q=g[y:y+hh,x:x+w];e=np.abs(np.diff(q,axis=0)).mean()+np.abs(np.diff(q,axis=1)).mean();mn=q.mean()
            if 50<mn<225: P.append((e+q.std()*.15,f,(x,y,x+w,y+hh)))
    P.sort();o=[];used=set()
    for e,f,b in P:
        if f in used: continue
        used.add(f);o.append(Image.open(f).convert('RGB').crop(b).resize((600,800),3))
        if len(o)==48: break
    return o
def made():
    o=[]
    for _ in range(48):
        c=r.uniform(70,225)+r.normal(0,10,3);y,x=np.mgrid[0:800,0:600]/800.;a=r.uniform(0,6.3);g=(np.cos(a)*x+np.sin(a)*y)*r.uniform(0,60)-((x-.4)**2+(y-.5)**2)*r.uniform(0,60)
        o.append(Image.fromarray(np.clip(c+g[...,None]+r.normal(0,r.uniform(1,7),(800,600,3)),0,255).astype('u1')))
    return o
def run(im):
    W,h=im.size;u=torch.from_numpy(np.array(im.resize((256,256),2))).permute(2,0,1);C=cands(W/h)
    with torch.no_grad(): q={'C':C,'s':fn(u,C)}
    t=things(im);p=[a for a in t if a[0]==0 and (a[2][2]-a[2][0])*(a[2][3]-a[2][1])>=.008];i=pick(q,None if p else main(im),1,.35);return float(q['s'][i,1]),bool(p),C[i].tolist(),im
def rep(n,L):
    L=list(map(run,L));w=np.array([a[0] for a in L]);p=np.array([a[1] for a in L]);yes=np.where(p,w>=-1,w>=-.1);print(f'{n:22} n={len(L)} box shown {yes.mean():.2f} false/any person {p.mean():.2f} worth 10/50/90/max {np.percentile(w,[10,50,90,100]).round(2)}',flush=True);return L
def centred(frac):
    bases=real_w;o=[]
    for k in [x for x in J[lab==1]][:70]:
        t=Image.open(f'coco/val2017/{H[k]}.jpg').convert('RGB');a=things(t,.5)
        if not a: continue
        W,h=t.size;b=max(a,key=lambda q:(q[2][2]-q[2][0])*(q[2][3]-q[2][1]))[2];t=t.crop((int(b[0]*W),int(b[1]*h),int(b[2]*W),int(b[3]*h)));s=min(frac*800/t.height,420/t.width);t=t.resize((int(t.width*s),int(t.height*s)));w=bases[len(o)%len(bases)].copy();w.paste(t,(300-t.width//2,440-t.height//2));o.append(w)
        if len(o)==30: break
    return o
if __name__=='__main__':
    real_w=real();A=rep('real plain patches',real_w);B=rep('made-up walls',made());rep('one thing, centred .5',centred(.5))
    a=json.load(open('annotations/instances_val2017.json'));cat={c['name']:c['id'] for c in a['categories']};by={}
    for q in a['annotations']: by.setdefault(q['image_id'],[]).append(q)
    def ims(c,n=40): return [f'coco/val2017/{k:012}.jpg' for k,v in sorted(by.items()) if any(q['category_id']==cat[c] for q in v) and not any(q['category_id']==1 for q in v)][:n]
    X={}
    for c in('bottle','laptop','vase','cat'): X[c]=rep(c+', nobody',[Image.open(f).convert('RGB') for f in ims(c)])
    s=Image.new('RGB',(12*125,4*165))
    for k,(w,p,b,im) in enumerate(sorted(A,key=lambda q:-q[0])[:48]): s.paste(im.resize((120,160)),(k%12*125,k//12*165))
    s.save('walls.jpg')
