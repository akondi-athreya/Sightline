from net import *
class Middle(nn.Module):
    """Outline of the thing in the middle of the view, 32 x 32, from what the picker already sees."""
    def __init__(s,d=48):
        super().__init__();s.a=nn.Conv2d(40,d,1);s.b=nn.Conv2d(112,d,1);s.c=nn.Conv2d(960,d,1)
        bl=lambda i:nn.Sequential(nn.Conv2d(i,d,3,padding=1),nn.BatchNorm2d(d),nn.ReLU(),nn.Conv2d(d,d,3,padding=2,dilation=2),nn.BatchNorm2d(d),nn.ReLU())
        s.g=bl(d+3);s.h=bl(2*d+3);s.k=bl(2*d+3);s.o=nn.Conv2d(d,1,1)
    def pos(s,n,x):
        v=(torch.arange(n,device=x.device,dtype=x.dtype)+.5)/n-.5;Y=v[None,None,:,None].expand(x.shape[0],1,n,n);X=v[None,None,None,:].expand(x.shape[0],1,n,n);return torch.cat([X,Y,torch.exp(-12*(X*X+Y*Y))],1)
    def forward(s,f):
        u=lambda x,n:F.interpolate(x,size=(n,n),mode='bilinear',align_corners=False)
        c=s.c(f[2]);c=s.g(torch.cat([c,s.pos(8,c)],1));b=s.b(f[1]);b=s.h(torch.cat([b,u(c,16),s.pos(16,b)],1));a=s.a(f[0]);a=s.k(torch.cat([a,u(b,32),s.pos(32,a)],1));return s.o(a)[:,0]
