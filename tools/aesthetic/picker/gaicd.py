import glob,os,torch,numpy as np
from PIL import Image
from concurrent.futures import ThreadPoolExecutor
R='/tmp/gaic/GAIC/'
def one(p):
    im=Image.open(p).convert('RGB'); W,H=im.size; b=[];y=[]
    for l in open(R+'annotations/'+os.path.basename(p)[:-4]+'.txt'):
        v=list(map(float,l.split()))
        if len(v)<5 or v[4]<1: continue
        b.append([v[1]/W,v[0]/H,v[3]/W,v[2]/H]); y.append(v[4])
    return os.path.basename(p),torch.from_numpy(np.array(im.resize((256,256),2))).permute(2,0,1),torch.tensor(b).clamp(0,1),torch.tensor(y),(W,H)
def load(s):
    with ThreadPoolExecutor(4) as e: return list(e.map(one,sorted(glob.glob(R+f'images/{s}/*.jpg'))))
if __name__=='__main__': torch.save({'train':load('train'),'test':load('test')},'/tmp/t/d.pt')
