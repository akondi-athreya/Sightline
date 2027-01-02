import numpy as np,torch
from ai_edge_litert.interpreter import Interpreter
def load(f,n=2):
    I=Interpreter(f,num_threads=n);I.allocate_tensors();a,b=sorted(I.get_input_details(),key=lambda q:-len(q['shape']));o=I.get_output_details()[0]['index']
    def one(x,B):
        m=len(B);q=np.concatenate([B,np.repeat(B[-1:],400-m,0)]).astype('f');I.set_tensor(a['index'],x.astype('f'));I.set_tensor(b['index'],q);I.invoke();return I.get_tensor(o)[:m].copy()
    mu=np.array([.485,.456,.406],'f')[:,None,None];sd=np.array([.229,.224,.225],'f')[:,None,None]
    def fn(u,C):
        C=C.numpy();x=((u.numpy()/255.-mu)/sd)[None];return torch.from_numpy((one(x,C)+one(x[...,::-1].copy(),np.stack([1-C[:,2],C[:,1],1-C[:,0],C[:,3]],1)))/2)
    return fn
