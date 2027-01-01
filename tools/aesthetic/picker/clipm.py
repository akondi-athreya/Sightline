import gzip,html,re,numpy as np,onnxruntime as ort,functools
from PIL import Image
mu=np.array([.48145466,.4578275,.40821073],'f');sd=np.array([.26862954,.26130258,.27577711],'f')
@functools.lru_cache
def sess(n): return ort.InferenceSession(f'/tmp/a/{n}.onnx')
def enc(ims):
    x=np.stack([((np.asarray(i.resize((224,224),3),'f')/255-mu)/sd).transpose(2,0,1) for i in ims]); return norm(sess('clip').run(None,{'image':x})[0])
def norm(e): return e/np.linalg.norm(e,axis=-1,keepdims=True)
def b2u():
    bs=list(range(33,127))+list(range(161,173))+list(range(174,256));cs=bs[:];n=0
    for b in range(256):
        if b not in bs: bs.append(b);cs.append(256+n);n+=1
    return dict(zip(bs,map(chr,cs)))
@functools.lru_cache
def tok():
    m=gzip.open('/tmp/a/bpe.gz').read().decode().split('\n')[1:49152-256-2+1];m=[tuple(x.split()) for x in m]
    v=list(b2u().values());v=v+[x+'</w>' for x in v]+[''.join(x) for x in m]+['<s>','<e>']
    return dict(zip(v,range(len(v)))),dict(zip(m,range(len(m))))
def ids(t):
    V,R=tok();o=[49406];B=b2u()
    for w in re.findall(r"[a-z]+|[0-9]|[^\sa-z0-9]+",t.lower()):
        w=[B[c] for c in w.encode()];w[-1]+='</w>'
        while len(w)>1:
            p=min(zip(w,w[1:]),key=lambda q:R.get(q,1e9))
            if p not in R: break
            n=[];i=0
            while i<len(w):
                if i<len(w)-1 and (w[i],w[i+1])==p: n.append(w[i]+w[i+1]);i+=2
                else: n.append(w[i]);i+=1
            w=n
        o+=[V[x] for x in w]
    o.append(49407);return o+[0]*(77-len(o))
def text(ts):
    s=sess('text');i=s.get_inputs()[0]; x=np.array([ids(t) for t in ts],dtype={'tensor(int64)':'i8','tensor(int32)':'i4'}[i.type]); return norm(s.run(None,{i.name:x})[0])
