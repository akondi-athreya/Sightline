# what a phone sees when someone points it at one living or growing thing: an upright view cut from a wide photo,
# the thing near (not exactly in) the middle. usage: aim.py split out N
import sys,csv,json,random,os,subprocess,collections,numpy as np
from PIL import Image
from concurrent.futures import ThreadPoolExecutor
sys.path.insert(0,'/tmp/a');from pick import names
s,out,N=sys.argv[1],sys.argv[2],int(sys.argv[3]);rnd=random.Random(12);R='/tmp/oi/'
K={'Flower','Rose','Lily','Sunflower','Common sunflower','Tree','Plant','Houseplant','Butterfly','Bird','Insect','Bee','Dragonfly','Mushroom','Fruit','Apple','Orange','Lemon','Grape','Squirrel','Palm tree','Maple','Willow','Sparrow','Parrot','Snail','Lizard','Caterpillar','Spider','Moths and butterflies','Beetle','Ladybug'}
P={'Person','Man','Woman','Girl','Boy','Human face','Human body','Human head','Human hand'}
used=set() if s=='validation' else {m['id'] for m in json.load(open('/tmp/oi/T.json'))}
rot={r['ImageID'] for r in csv.DictReader(open(f'{R}{s}-images-with-rotation.csv')) if r['Rotation']=='0.0'}
B=collections.defaultdict(list)
for r in csv.DictReader(open(f'{R}{s}-annotations-bbox.csv')): B[r['ImageID']].append((names.get(r['LabelName']),[float(r[k]) for k in('XMin','YMin','XMax','YMax')],r['IsGroupOf']+r['IsDepiction']+r['IsTruncated']))
c=collections.defaultdict(list)
for i,b in B.items():
    if i in used or i not in rot or any(q[0] in P for q in b): continue
    k=[q for q in b if q[0] in K];u={tuple(q[1]) for q in k}
    if len(u)!=1 or k[0][2]!='000': continue
    a=k[0][1];A=(a[2]-a[0])*(a[3]-a[1])
    if .03<A<.3: c['Plant' if k[0][0] in('Houseplant',) else k[0][0]].append((i,a))
for v in c.values(): rnd.shuffle(v)
g=[]
while len(g)<N*1.6 and any(c.values()):
    for k in sorted(c):
        if c[k]: i,a=c[k].pop();g.append((k,i,a))
os.makedirs(out+'_src',exist_ok=True);os.makedirs(out,exist_ok=True)
def get(t):
    f=f'{out}_src/{t[1]}.jpg'
    if not os.path.exists(f): subprocess.run(['curl','-sSf','-m','30','-o',f,f'https://open-images-dataset.s3.amazonaws.com/{s}/{t[1]}.jpg'])
    return os.path.exists(f)
with ThreadPoolExecutor(16) as e: ok=list(e.map(get,g))
L=[]
for (k,i,a),o in zip(g,ok):
    if not o or len(L)==N: continue
    im=Image.open(f'{out}_src/{i}.jpg').convert('RGB');W,H=im.size;x0,y0,x1,y1=a[0]*W,a[1]*H,a[2]*W,a[3]*H;done=False
    for _ in range(30):
        h=max((y1-y0)/rnd.uniform(.25,.6),(x1-x0)/.6/.75);w=.75*h
        if h>H or w>W: h=min(H,W/.75);w=.75*h
        if (x1-x0)>.75*w or (y1-y0)>.7*h: continue
        x=(x0+x1)/2-w*(.5+rnd.gauss(0,.07));y=(y0+y1)/2-h*(.5+rnd.gauss(0,.09))
        if x<0 or y<0 or x+w>W or y+h>H or x>x0 or y>y0 or x+w<x1 or y+h<y1: continue
        done=True;break
    if not done: continue
    v=im.crop((int(x),int(y),int(x+w),int(y+h))).resize((768,1024),3);b=[(x0-x)/w,(y0-y)/h,(x1-x)/w,(y1-y)/h]
    q=np.asarray(v.convert('L').resize((96,128),3),'f');gy,gx=np.gradient(q);e=np.hypot(gx,gy).reshape(16,8,12,8).mean((1,3));l=q.reshape(16,8,12,8).mean((1,3));op=float(((e<3)&(l>120)).mean())
    v.save(f'{out}/a_{i}.jpg',quality=92);L.append(dict(id='a_'+i,kind='aim',labels=[k],box=b,open=op,author='',page='',licence=''))
json.dump(L,open(out+'.json','w'));print(len(L),collections.Counter(m['labels'][0] for m in L),'open bg',sum(m['open']>.2 for m in L))
from PIL import ImageDraw
S=Image.new('RGB',(1560,1000))
for j,m in enumerate(L[:91]):
    t=Image.open(f"{out}/{m['id']}.jpg").resize((108,144));b=m['box'];ImageDraw.Draw(t).rectangle((b[0]*108,b[1]*144,b[2]*108,b[3]*144),outline='red');S.paste(t,(j%14*111,j//14*147))
S.save(out+'_sheet.jpg')
