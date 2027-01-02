import sys,struct,numpy as np
from ai_edge_litert.interpreter import Interpreter
I=Interpreter('/tmp/oi/L4.tflite',num_threads=4);I.allocate_tensors();a,b=sorted(I.get_input_details(),key=lambda q:-len(q['shape']));O=sorted(I.get_output_details(),key=lambda q:len(q['shape']));o,mid=O[0]['index'],O[1]['index'];s=sys.stdin.buffer
while 1:
    h=s.read(4)
    if len(h)<4: break
    n,=struct.unpack('>i',h);p=np.frombuffer(s.read(4*196608),'>f4').reshape(1,3,256,256).astype('f');B=np.frombuffer(s.read(16*n),'>f4').reshape(-1,4).astype('f');R=[]
    I.set_tensor(a['index'],p)
    for k in range(0,n,400):
        q=B[k:k+400];m=len(q);q=np.concatenate([q,np.repeat(q[-1:],400-m,0)]);I.set_tensor(b['index'],q);I.invoke();R.append(I.get_tensor(o)[:m].copy())
    sys.stdout.buffer.write(np.concatenate(R).astype('>f4').tobytes());sys.stdout.buffer.write(I.get_tensor(mid).astype('>f4').tobytes());sys.stdout.buffer.flush()
