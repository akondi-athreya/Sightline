import sys,json,pickle,os
from app import *;import tfl,clip
part=sys.argv[1];o=[];fn=tfl.load('/tmp/oi/L3.tflite',2)
if part=='clip':
    BR=[]  # one box per look of the clip, drawn by eye
    L=[f for f in clip.read('/path/to/a/clip.slc') if f['look']]
    for f,b in zip(L,BR): c=f['look'][0];im=Image.fromarray(c);C=cv(.75);o.append(('clip','creeper',None,'',b,C.numpy(),fn(torch.from_numpy(c.copy()).permute(2,0,1),C).numpy(),seen(im)))
else:
    for m in json.load(open(f'/tmp/oi/{part}.json')): im=Image.open(f"/tmp/oi/{part}/{m['id']}.jpg").convert('RGB');C,s=look(fn,im);o.append((part,m['kind'],None,m['id'],m['box'],C,s,seen(im)))
pickle.dump(o,open(f'/tmp/oi/p_{part}.pkl','wb'))
