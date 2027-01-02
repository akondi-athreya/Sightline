import json,glob,random
src=open('teach2.py').read();i=src.index("r=np.random.default_rng(0)");pre=src[:src.index("E=[]")]+"E=np.load('/tmp/oi/D_emb.npz')['e']\n"+src[src.index("Y=[y(i)"):src.index("print('good'")]+src[src.index("import torch,"):i].replace("float(a),float(b)","float(a.detach()),float(b.detach())")
exec(pre)
from labels import *;random.seed(0)
H_=json.load(open('handset.json'));tun=[(i,l) for L_,l in((dull,0),(good,1)) for i in L_ if i<160];tst=[(i,l) for L_,l in((dull,0),(good,1)) for i in L_ if i>=160]
ec=lambda q:np.concatenate([enc([Image.open(f'coco/val2017/{H[i]}.jpg').convert('RGB') for i,_ in q[p:p+32]]) for p in range(0,len(q),32)])
# bare patches from the practice photos only
def patches(fs,n):
    o=[]
    for f in fs:
        im=Image.open(f).convert('RGB');W,H2=im.size;w=int(.34*min(W,H2));h=int(w*4/3);a=np.asarray(im.convert('L').resize((W//4,H2//4)),'f');gy,gx=np.gradient(a);e=np.hypot(gx,gy);b=None
        for y0 in range(0,H2-h,h//3):
            for x in range(0,W-w,w//3):
                v=np.percentile(e[y0//4:(y0+h)//4,x//4:(x+w)//4],98)
                if b is None or v<b[0]: b=(v,x,y0)
        if b and b[0]<9: o.append(im.crop((b[1],b[2],b[1]+w,b[2]+h)))
        if len(o)==n: break
    return o
U=json.load(open('/tmp/oi/U.json'));random.shuffle(U);P=patches([f"/tmp/oi/U/{m['id']}.jpg" for m in U if m['kind'] in('wall_floor','building','chair_shelf','thing')],120)
Ep=np.concatenate([enc(P[p:p+32]) for p in range(0,len(P),32)]);Et=ec(tun);Es=ec(tst);yt=np.array([l for _,l in tun]);ys=np.array([l for _,l in tst])
Xa=np.concatenate([E[k],Et,Ep]);Ya=np.r_[Y[k],yt,np.zeros(len(Ep))];n=k.sum();base=lambda e:e@T['w']+T['b']
r=np.random.default_rng(1);ix=r.permutation(len(Xa));F5=np.array_split(ix,5)
print('old teacher: coco test',auc(ys,base(Es)),'patches max',np.sort(base(Ep))[-5:])
for lam in(.003,.001,.0005,.0002,.0001,.00003):
    p=np.zeros(len(Xa))
    for h in F5: t=np.setdiff1d(ix,h);dw,a,b=fit(Xa[t],Ya[t],lam);p[h]=base(Xa[h])*a+Xa[h]@dw+b
    dw,a,b=fit(Xa,Ya,lam);q=p[:n];print(lam,f'OI cv {auc(Y[k],q):.4f} acc {((q>0)==Y[k]).mean():.3f} patches<0 {(p[-len(Ep):]<0).mean():.2f} coco test {auc(ys,base(Es)*a+Es@dw+b):.4f} a {a:.2f} sd {p.std():.2f}')
lam=float(sys.argv[1]) if (sys:=__import__('sys')).argv[1:] else .0003
dw,a,b=fit(Xa,Ya,lam);w=T['w']*a+dw;s=(Xa@w+b).std();np.savez('teacher2.npz',w=(w/s).astype('f'),b=np.float32(b/s));print('scale',s)
