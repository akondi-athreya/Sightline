import torch,timm,torch.nn as nn,torch.nn.functional as F

P=7
def weights(lo,hi,n,p=P,s=2):
    """Bilinear sampling matrix (N,p,n): pools [lo,hi] (0..1) of an axis with n cells into p bins. Plain math, so it exports."""
    t=(torch.arange(p*s,device=lo.device,dtype=lo.dtype)+.5)/(p*s)
    c=(lo[:,None]+(hi-lo)[:,None]*t)*n-.5
    g=torch.arange(n,device=lo.device,dtype=lo.dtype)
    w=(1-(c.clamp(0,n-1)[...,None]-g).abs()).clamp(min=0)
    return w.reshape(-1,p,s,n).mean(2)
class Picker(nn.Module):
    """One look at the picture; for each box: how well it is framed (rank) and whether it is worth a photo (worth)."""
    def __init__(s,ckpt=None,name='mobilenetv3_large_100',dim=40):
        super().__init__(); s.b=timm.create_model(name,pretrained=False,features_only=True,out_indices=(2,3,4))
        if ckpt: q=s.b.load_state_dict(torch.load(ckpt,weights_only=False),strict=False); assert not q.missing_keys
        c=s.b.feature_info.channels(); s.r=nn.Conv2d(sum(c),dim,1)
        s.h=nn.Sequential(nn.Linear(dim*2*P*P+4,256),nn.ReLU(),nn.Dropout(.3),nn.Linear(256,1))
        s.q=nn.Conv2d(c[2]+c[1],128,1); s.w=nn.Sequential(nn.Linear(128*9+4,256),nn.ReLU(),nn.Dropout(.2),nn.Linear(256,1))
    def forward(s,x,box):
        f=s.b(x); n=f[1].shape[-1]; up=F.interpolate(f[2],size=(n,n),mode='bilinear',align_corners=False)
        g=F.relu(s.q(torch.cat([f[1],up],1)))[0]
        f=s.r(torch.cat([F.adaptive_avg_pool2d(f[0],n) if f[0].shape[-1]!=n else f[0],f[1],up],1))[0]
        def pool(f,p):
            wx=weights(box[:,0],box[:,2],n,p,14//p if p==7 else 4); wy=weights(box[:,1],box[:,3],n,p,14//p if p==7 else 4)
            r=torch.einsum('cyx,nix->ncyi',f,wx); return torch.einsum('ncyi,njy->ncji',r,wy)
        c=(torch.arange(n,device=box.device,dtype=box.dtype)+.5)/n
        ix=((c>=box[:,0:1])&(c<=box[:,2:3])).to(f.dtype); iy=((c>=box[:,1:2])&(c<=box[:,3:4])).to(f.dtype)
        out=f[None]*(1-iy[:,None,:,None]*ix[:,None,None,:]); z=torch.zeros_like(box[:1,0]); W=weights(z,z+1,n)[0]
        rod=torch.einsum('ncyx,ix->ncyi',out,W); rod=torch.einsum('ncyi,jy->ncji',rod,W)
        rank=s.h(torch.cat([pool(f,P).flatten(1),rod.flatten(1),box],1))[:,0]
        worth=s.w(torch.cat([pool(g,3).flatten(1),box],1))[:,0]
        return torch.stack([rank,worth],1)
