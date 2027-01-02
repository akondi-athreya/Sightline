import sys,time;sys.path[:0]=['/tmp/a','/tmp/t'];from middle_net import *
torch.manual_seed(0);torch.set_num_threads(4);D=[torch.load(f'/tmp/oi/{q}{p}.pt',weights_only=False) for q in('mid','midb','midn') for p in range(4)];f=[torch.cat([d['f'][i] for d in D]) for i in range(3)];M=torch.cat([d['m'] for d in D]).float()/255;d3=lambda m,k:F.max_pool2d(m[:,None],k,1,k//2)[:,0];M=1-d3(1-d3(M,7),5);M=F.avg_pool2d(F.pad(M[:,None],(1,1,1,1),mode='replicate'),3,1)[:,0];K=sum([d['k'] for d in D],[])
n=len(M);ix=torch.randperm(n);va,tr=ix[:500],ix[500:];net=Middle();E=int(sys.argv[1]);B=48;o=torch.optim.AdamW(net.parameters(),1e-3,weight_decay=1e-3);sc=torch.optim.lr_scheduler.OneCycleLR(o,3e-3,total_steps=E*(len(tr)//B)+1)
def get(i,fl): q=[a[i].float() for a in f];y=M[i]; return ([a.flip(3) for a in q],y.flip(2)) if fl else (q,y)
def iou(p,y): a=p>0;b=y>.5;return torch.where(y.sum((1,2))<1,(p.amax((1,2))<0).float(),(a&b).sum((1,2))/((a|b).sum((1,2))+1e-6))
t=time.time()
for e in range(E):
    net.train();P=tr[torch.randperm(len(tr))];L=0
    for s in range(len(tr)//B):
        q,y=get(P[s*B:s*B+B],torch.rand(1)<.5);q=[F.dropout2d(a*(1+.15*torch.randn(a.shape[0],a.shape[1],1,1)),.25) for a in q];p=net(q);g=p.sigmoid();l=F.binary_cross_entropy_with_logits(p,y);o.zero_grad();l.backward();o.step();sc.step();L+=float(l)
    net.eval()
    with torch.no_grad(): r=torch.cat([iou(net(get(va[i:i+64],0)[0]),M[va[i:i+64]]) for i in range(0,len(va),64)])
    print(e,round(L/(len(tr)//B),3),'IoU',{k:round(float(r[[j for j in range(len(va)) if K[va[j]]==k]].mean()),3) for k in('real','paste','branch','empty')},round(time.time()-t),flush=True);torch.save(net.state_dict(),'/tmp/a/mid4.pt')
