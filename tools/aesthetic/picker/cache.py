import sys; from ev2 import *; from net import *
ck,name,out=sys.argv[1:4]; torch.set_num_threads(int(sys.argv[4]) if len(sys.argv)>4 else 4)
m=Picker(None,name);m.load_state_dict(torch.load(ck));m.eval();f=pairs(m);full=torch.tensor([[0.,0,1,1]])
d=torch.load('/tmp/t/d.pt',weights_only=False);import random;random.seed(0);tr=d['train'][:];random.shuffle(tr)
def one(u,a): C=cands(a);return dict(C=C,s=f(u,C),w=f(u,full))
with torch.no_grad():
    o=dict(hand=[one(u,w/h) for u,(w,h) in zip(hand,hs)],room=[one(u,4/3) for u in room],door=[one(door,.75)],
      va=[dict(one(u,W/H_),b=b,y=y,r=f(u,b)) for _,u,b,y,(W,H_) in tr[:100]],te=[dict(one(u,W/H_),b=b,y=y,r=f(u,b)) for _,u,b,y,(W,H_) in d['test']])
torch.save(o,out)
