import io,contextlib
src=open('walls.py').read(); exec(src[:src.index("if __name__")])
NO={0,61,62,64,66,9,11,12,13,69,71,72,73,74,75,76,77,78,79,80,81}
def run2(im):
    W,h=im.size;u=torch.from_numpy(np.array(im.resize((256,256),2))).permute(2,0,1);C=cands(W/h)
    with torch.no_grad(): q={'C':C,'s':fn(u,C)}
    t=things(im);p=[a for a in t if a[0]==0 and (a[2][2]-a[2][0])*(a[2][3]-a[2][1])>=.008];g=main(im);i=pick(q,None if p else g,1,.35);b=C[i].tolist()
    S=0.;n=0
    for a in t:
        if a[0] in NO or a[1]<.5: continue
        g=a[2];x=max(0,min(b[2],g[2])-max(b[0],g[0]))*max(0,min(b[3],g[3])-max(b[1],g[1]));ga=(g[2]-g[0])*(g[3]-g[1])
        if x/ga>.85: S=max(S,x/((b[2]-b[0])*(b[3]-b[1])))
    return float(q['s'][i,1]),bool(p),S
L=lambda fs:[Image.open(f).convert('RGB') for f in fs]
a=json.load(open('annotations/instances_val2017.json'));cat={c['name']:c['id'] for c in a['categories']};by={}
for q in a['annotations']: by.setdefault(q['image_id'],[]).append(q)
ims=lambda c,n=40:[f'coco/val2017/{k:012}.jpg' for k,v in sorted(by.items()) if any(q['category_id']==cat[c] for q in v) and not any(q['category_id']==1 for q in v)][:n]
hi=L([f'coco/val2017/{H[j]}.jpg' for j in J]);rw=real();real_w=rw;t=J>=160
G={'tune dull':[hi[i] for i in np.where(~t&(lab==0))[0]],'tune good':[hi[i] for i in np.where(~t&(lab==1))[0]],'TEST dull':[hi[i] for i in np.where(t&(lab==0))[0]],'TEST good':[hi[i] for i in np.where(t&(lab==1))[0]],'rooms':L([f for f in sorted(glob.glob('lounge/**/*.*',recursive=True)) if 'depth' not in f and f[-3:] in('jpg','png')]),'plain':rw,'made walls':made(),'one thing .5':centred(.5),'one thing .3':centred(.3),**{c:L(ims(c)) for c in('bottle','vase','cat','laptop')}}
R={k:np.array([run2(i) for i in v]) for k,v in G.items()};import pickle;pickle.dump(R,open('subj.pkl','wb'))
for cut in(-.1,-.4,-.7,-1.):
  for sh in((9,) if cut==-.1 else(.1,.2)): print(cut,sh,' '.join(f'{k}:{np.where((r[:,1]>0),r[:,0]>=-1,(r[:,0]>=-.1)|((r[:,2]>=sh)&(r[:,0]>=cut))).mean():.2f}' for k,r in R.items()))
