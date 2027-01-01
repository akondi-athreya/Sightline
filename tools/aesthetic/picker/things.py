import numpy as np
from ai_edge_litert.interpreter import Interpreter
i=Interpreter('/tmp/a/ed_int8.tflite',num_threads=3);i.allocate_tensors();I=i.get_input_details()[0]['index'];O=[o['index'] for o in i.get_output_details()]
def anchors():
    o=[]
    for l in range(3,8):
        s=2**l;n=int(np.ceil(320/s))
        c=(np.arange(n)+.5)*s;yy,xx=np.meshgrid(c,c,indexing='ij');L=[]
        for oc in range(3):
            for ax,ay in((1,1),(1.4,.7),(.7,1.4)):
                b=3.0*s*2**(oc/3);L.append(np.stack([yy,xx,np.full_like(yy,b*ay),np.full_like(yy,b*ax)],-1))
        o.append(np.stack(L,2).reshape(-1,4))
    return np.concatenate(o)
A=anchors()
def things(im,cut=.4):
    i.set_tensor(I,np.asarray(im.convert('RGB').resize((320,320),2),'u1')[None]);i.invoke();s=i.get_tensor(O[0])[0];b=i.get_tensor(O[1])[0];c=s.argmax(1);v=s.max(1);k=np.where(v>=cut)[0];k=k[np.argsort(-v[k])];o=[]
    cy=b[:,0]*A[:,2]+A[:,0];cx=b[:,1]*A[:,3]+A[:,1];h=np.exp(b[:,2])*A[:,2];w=np.exp(b[:,3])*A[:,3];B=np.stack([cx-w/2,cy-h/2,cx+w/2,cy+h/2],1).clip(0,320)/320
    for q in k:
        if all(iou(B[q],r[2])<.5 for r in o): o.append((int(c[q]),float(v[q]),B[q].tolist()))
    return o
def iou(a,b):
    w=max(0,min(a[2],b[2])-max(a[0],b[0]))*max(0,min(a[3],b[3])-max(a[1],b[1]));return w/((a[2]-a[0])*(a[3]-a[1])+(b[2]-b[0])*(b[3]-b[1])-w)
