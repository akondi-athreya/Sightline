import sys; from ev2 import *
o=torch.load(sys.argv[1],weights_only=False)
def choose(q,wt,size):
    C=q['C'];ar=(C[:,2]-C[:,0])*(C[:,3]-C[:,1]);return int((q['s'][:,0]+wt*q['s'][:,1]+size*ar.log()).argmax()),ar
def G(k,wt,size):
    P=[];A=[];R=[]
    for q in o[k]:
        if 'p' not in q: q['p']=people(q['C'],q['b'],q['y'])
        i,ar=choose(q,wt,size);P.append(float(q['p'][i]));A.append(float(ar[i]));R.append(spearmanr(q['r'][:,0]+wt*q['r'][:,1],q['y'])[0])
    return np.mean(R),np.mean(P),np.mean(A)
def gate(wt,size,mode):
    def v(q): i,_=choose(q,wt,size);b=float(q['s'][i,1]);w=float(q['w'][0,1]);return dict(box=b,whole=w,mean=(b+w)/2)[mode]
    h=np.array([v(q) for q in o['hand']]);r=np.array([v(q) for q in o['room']]);t=J>=160
    q=np.sort(h[~t&(lab==1)]);c=q[int(.15*len(q))]
    return f'AUC tune {auc(lab[~t],h[~t]):.3f} test {auc(lab[t],h[t]):.3f} cut {c:.2f}: no to dull {(h[t&(lab==0)]<c).mean():.2f} rooms {(r<c).mean():.2f} door {v(o["door"][0]):.2f}; yes to good {(h[t&(lab==1)]>=c).mean():.2f}'
for size in(.4,.2):
    for wt in(0,.15,.3,.5,.8): print(size,wt,'VAL srcc %.3f pick %.3f area %.2f'%G('va',wt,size),'| TEST srcc %.3f pick %.3f area %.2f'%G('te',wt,size))
for mode in('box','whole','mean'): print(mode,gate(.3,.4,mode))
