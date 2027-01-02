import sys,os,time,numpy as np,torch; sys.path[:0]=['/tmp/a','/tmp/t']
from middle_net import *; import litert_torch
class Both(nn.Module):
    """One look: marks for 400 boxes, and the outline of whatever is in the middle."""
    def __init__(s,a,b): super().__init__();s.p=a;s.m=b;s.keep=None;a.b.register_forward_hook(lambda m,i,o:setattr(s,'keep',o))
    def forward(s,x,box): r=s.p(x,box);return r,s.m(s.keep).sigmoid()
a=Picker(None);a.load_state_dict(torch.load(sys.argv[1]));b=Middle();b.load_state_dict(torch.load(sys.argv[2]));m=Both(a,b).eval();torch.manual_seed(0)
x=torch.randn(1,3,256,256);b=torch.sort(torch.rand(400,2,2),1).values.reshape(400,4)
litert_torch.convert(m,(x,b)).export(sys.argv[3])
from ai_edge_litert.interpreter import Interpreter
w=[v.detach().numpy() for v in m(x,b)]
for f in(sys.argv[3],sys.argv[4]):
    i=Interpreter(f,num_threads=1);i.allocate_tensors()
    for q,v in zip(sorted(i.get_input_details(),key=lambda q:-len(q['shape'])),(x,b)): i.set_tensor(q['index'],v.numpy())
    i.invoke();t=time.time();[i.invoke() for _ in range(8)];t=(time.time()-t)/8;O=i.get_output_details()
    print(os.path.getsize(f)/1e6,'MB',round(t*1e3),'ms',[(o['name'],o['shape'].tolist(),float(np.abs(i.get_tensor(o['index'])-w[len(o['shape'])-2]).max())) for o in O])
