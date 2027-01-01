import sys,os,time,numpy as np,torch; sys.path[:0]=['/tmp/a','/tmp/t']
from net import *; import litert_torch
m=Picker(None,sys.argv[2]);m.load_state_dict(torch.load(sys.argv[1]));m.eval();torch.manual_seed(0)
x=torch.randn(1,3,256,256);b=torch.sort(torch.rand(400,2,2),1).values.reshape(400,4)
litert_torch.convert(m,(x,b)).export(sys.argv[3])
from ai_edge_litert.interpreter import Interpreter
i=Interpreter(sys.argv[3],num_threads=1);i.allocate_tensors()
for q,v in zip(sorted(i.get_input_details(),key=lambda q:-len(q['shape'])),(x,b)): i.set_tensor(q['index'],v.numpy())
i.invoke();t=time.time();[i.invoke() for _ in range(5)];t=(time.time()-t)/5;o=i.get_tensor(i.get_output_details()[0]['index'])
print('MB',os.path.getsize(sys.argv[3])/1e6,'ms',t*1e3,'diff',np.abs(o-m(x,b).detach().numpy()).max(),o.shape)
