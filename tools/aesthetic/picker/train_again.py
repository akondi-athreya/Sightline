import sys,time,random; sys.path[:0]=['/tmp/a','/tmp/t']
from net import *; from ev2 import *
random.seed(0);torch.manual_seed(1);torch.set_num_threads(4)
name,ck,out,E,nv=sys.argv[1],sys.argv[2],sys.argv[3],int(sys.argv[4]),int(sys.argv[5])
d=torch.load('/tmp/t/d.pt',weights_only=False);tr=d['train'][:];random.shuffle(tr);va,tr=tr[:100],tr[100:]
V=torch.load('/tmp/a/views2.pt',weights_only=False);X_=torch.load('/tmp/oi/extra.pt',weights_only=False);V={k:torch.cat([V[k],X_[k],X_[k]]) for k in('x','b','y')};n=len(V['x']);vv=range(300);vt=list(range(300,n))
m=Picker(None,name);m.load_state_dict(torch.load('L2.pt'));o=torch.optim.AdamW([{'params':m.b.parameters()},{'params':[p for k,p in m.named_parameters() if not k.startswith('b.')]}],lr=1e-4,weight_decay=1e-3)
per=len(tr)+nv;st=E*per//8;sch=torch.optim.lr_scheduler.OneCycleLR(o,[1e-4,5e-4],total_steps=st+2,pct_start=.1)
def flip(x,b): return x.flip(2),torch.stack([1-b[:,2],b[:,1],1-b[:,0],b[:,3]],1)
def window(x,b,y):
    """A phone-like upright window of the photo that still holds whole rated crops."""
    for _ in range(6):
        w=random.uniform(.55,1);h=random.uniform(.7,1);l=random.uniform(0,1-w);t=random.uniform(0,1-h)
        k=(b[:,0]>=l-.01)&(b[:,1]>=t-.01)&(b[:,2]<=l+w+.01)&(b[:,3]<=t+h+.01)
        if k.sum()>=10:
            X=x[:,int(t*256):int((t+h)*256),int(l*256):int((l+w)*256)]
            return F.interpolate(X[None],size=(256,256),mode='bilinear',align_corners=False)[0],((b[k]-torch.tensor([l,t,l,t]))/torch.tensor([w,h,w,h])).clamp(0,1),y[k]
    return x,b,y
t0=time.time();best=-9
for e in range(E):
    m.train();[q.eval() for q in m.b.modules() if isinstance(q,nn.BatchNorm2d)]
    jobs=[(0,i) for i in range(len(tr))]+[(1,i) for i in random.sample(vt,min(nv,len(vt)))];random.shuffle(jobs);L=[0,0];c=[0,0]
    for s,(k,i) in enumerate(jobs):
        if k==0: _,x,b,y,_=tr[i];x=x/255.
        else: x=V['x'][i]/255.;b=V['b'][i];y=V['y'][i]
        if k==0 and random.random()<.4: x,b,y=window(x,b,y)
        if random.random()<.5: x,b=flip(x,b)
        x=(x*random.uniform(.75,1.2)).clamp(0,1)
        if k==0: q=torch.randperm(len(y))[:64];b,y=b[q],(y[q]-2.95)/.8
        p=m(((x-mu)/sd)[None],b)[:,k]
        g=p[:,None]-p[None];w=(y[:,None]>y[None]+(.15 if k==0 else .3)).float();l=F.smooth_l1_loss(p,y)+(1 if k==0 else .3)*(F.softplus(-g)*w).sum()/w.sum().clamp(min=1)
        (l/8).backward();L[k]+=float(l.detach());c[k]+=1
        if s%8==7: nn.utils.clip_grad_norm_(m.parameters(),1.);o.step();o.zero_grad();sch.step()
    m.eval()
    with torch.no_grad(): a=torch.cat([m(nz(V['x'][i]),V['b'][i])[:,1] for i in vv]);b=torch.cat([V['y'][i] for i in vv])
    G=gaic(m,va);print(f'e{e} loss {L[0]/c[0]:.3f} {L[1]/max(c[1],1):.3f} VAL gaic {G["srcc"]:.3f} pick {G["app_pick"]:.3f} worth r {np.corrcoef(a,b)[0,1]:.3f} {time.time()-t0:.0f}s',flush=True)
    torch.save(m.state_dict(),out+f'.{e}')
