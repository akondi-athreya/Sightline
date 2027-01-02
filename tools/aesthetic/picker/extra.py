# small lone things in a wide view, and bare patches (walls, sky, floor)
import sys,csv,random,json,collections,os,subprocess,numpy as np
from concurrent.futures import ThreadPoolExecutor
from PIL import Image
sys.path.insert(0,'/tmp/a');from pick import names
s,N,out=sys.argv[1],int(sys.argv[2]),sys.argv[3];R='/tmp/oi/'
M=json.load(open(out+'.json'));have={m['id'] for m in M}
K={'Bottle','Vase','Mug','Coffee cup','Wine glass','Teapot','Flowerpot','Cat','Dog','Bird','Toy','Teddy bear','Guitar','Bicycle','Lamp','Houseplant','Apple','Orange','Cake','Handbag','Hat','Candle','Statue','Sculpture','Clock','Camera','Duck','Motorcycle','Football'}
P={'Person','Man','Woman','Girl','Boy','Human face','Human body','Human head','Human hand','Human arm'}
info={r['ImageID']:r for r in csv.DictReader(open(f'{R}{s}-images-with-rotation.csv'))}
B=collections.defaultdict(list)
for r in csv.DictReader(open(f'{R}{s}-annotations-bbox.csv')): B[r['ImageID']].append((names.get(r['LabelName']),*[float(r[k]) for k in('XMin','YMin','XMax','YMax')],r['IsGroupOf']+r['IsDepiction']+r['IsTruncated']))
c=[]
for i,b in B.items():
    if i in have or info.get(i,{}).get('Rotation')!='0.0' or any(q[0] in P for q in b): continue
    k=[q for q in b if q[0] in K and q[5]=='000']
    if len(k)==1 and .015<=(k[0][3]-k[0][1])*(k[0][4]-k[0][2])<=.09: c.append((k[0][0],i,k[0][1:5]))
random.Random(3).shuffle(c);cnt=collections.Counter();g=[]
for k,i,b in c:
    if len(g)<N and cnt[k]<max(4,N//12): cnt[k]+=1;g.append((k,i,b))
def get(t):
    f=f'{out}/{t[1]}.jpg'
    if not os.path.exists(f): subprocess.run(['curl','-sSf','-m','30','-o',f,f'https://open-images-dataset.s3.amazonaws.com/{s}/{t[1]}.jpg'])
    return os.path.exists(f)
with ThreadPoolExecutor(16) as e: ok=list(e.map(get,g))
M+=[dict(id=i,kind='small_thing',labels=[k],box=b,author=info[i]['Author'],page=info[i]['OriginalLandingURL'],licence=info[i]['License']) for (k,i,b),o in zip(g,ok) if o]
n=0
for m in [m for m in M if m['kind'] in('wall_floor','room','view','building','chair_shelf','flower')]:
    im=Image.open(f"{out}/{m['id']}.jpg").convert('RGB');W,H=im.size;w=int(.34*min(W,H)*1);h=int(w*4/3);best=None
    if h>=H: continue
    a=np.asarray(im.convert('L').resize((W//4,H//4)),'f');gy,gx=np.gradient(a);e=np.hypot(gx,gy)
    for y in range(0,H-h,h//3):
        for x in range(0,W-w,w//3):
            q=e[y//4:(y+h)//4,x//4:(x+w)//4];v=np.percentile(q,98)
            l=a[y//4:(y+h)//4,x//4:(x+w)//4].mean()
            if 25<l<248 and (best is None or v<best[0]): best=(v,x,y)
    if best and best[0]<9 and n<N:
        i='p_'+m['id'];im.crop((best[1],best[2],best[1]+w,best[2]+h)).resize((768,1024),3).save(f'{out}/{i}.jpg',quality=95);M.append(dict(id=i,kind='bare_patch',labels=[],author=m['author'],page=m['page'],licence=m['licence']));n+=1
json.dump(M,open(out+'.json','w'));print(len(g),n,cnt)
