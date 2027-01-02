# a growing or living thing cut out along its edge, near the middle of a real outdoor view. usage: paste.py split backgrounds.json out N
import sys,csv,json,random,os,subprocess,io,zipfile,collections,numpy as np
from PIL import Image,ImageFilter,ImageDraw
from concurrent.futures import ThreadPoolExecutor
sys.path.insert(0,'/tmp/a');from pick import names
s,bg,out,N=sys.argv[1],sys.argv[2],sys.argv[3],int(sys.argv[4]);rnd=random.Random(31)
K={'Flower','Rose','Lily','Common sunflower','Houseplant','Plant','Tree','Butterfly','Bird','Sparrow','Parrot','Moths and butterflies','Mushroom','Dragonfly','Insect','Squirrel','Cat','Dog','Owl','Flowerpot','Coffee cup','Bottle','Maple','Fruit','Orange','Lemon','Strawberry'}
Z={}
for h in'0123456789abcdef':
    p=f'/tmp/oi/{s}-masks-{h}.zip'
    if os.path.exists(p): Z[h]=zipfile.ZipFile(p)
T={r['ImageID'] for r in []}
R=[r for r in csv.DictReader(open(f'/tmp/oi/{s}-annotations-object-segmentation.csv')) if names.get(r['LabelName']) in K and r['ImageID'][0] in Z and min(float(r['BoxXMin']),float(r['BoxYMin']))>.01 and max(float(r['BoxXMax']),float(r['BoxYMax']))<.99 and (float(r['BoxXMax'])-float(r['BoxXMin']))*(float(r['BoxYMax'])-float(r['BoxYMin']))>.08]
c=collections.defaultdict(list);rnd.shuffle(R);[c[names[r['LabelName']]].append(r) for r in R];q=[]
while len(q)<N*1.2 and any(c.values()):
    for k in sorted(c):
        if c[k]: q.append(c[k].pop())
M=json.load(open(bg));d=bg[:-5];M=[m for m in M if m['kind'] in('view','building','street','flower','temple')];rnd.shuffle(M)
os.makedirs(out+'_src',exist_ok=True);os.makedirs(out,exist_ok=True)
def get(r):
    f=f"{out}_src/{r['ImageID']}.jpg"
    if not os.path.exists(f): subprocess.run(['curl','-sSf','-m','30','-o',f,f"https://open-images-dataset.s3.amazonaws.com/{s}/{r['ImageID']}.jpg"])
with ThreadPoolExecutor(16) as e: list(e.map(get,q))
L=[]
for r in q:
    i=r['ImageID']
    try: im=Image.open(f'{out}_src/{i}.jpg').convert('RGB');mk=Image.open(io.BytesIO(Z[i[0]].read(r['MaskPath']))).convert('L').resize(im.size)
    except Exception: continue
    bb=mk.point(lambda v:255*(v>127)).getbbox()
    if not bb: continue
    im=im.crop(bb);mk=mk.crop(bb).filter(ImageFilter.GaussianBlur(1));hh=rnd.uniform(.24,.5)*1024;k=min(hh/im.height,440/im.width);z=(int(im.width*k),int(im.height*k));im=im.resize(z,1);mk=mk.resize(z,1)
    b=Image.open(f"{d}/{M[len(L)%len(M)]['id']}.jpg").convert('RGB');W,H=b.size;h=min(H,W/.75)*rnd.uniform(.75,1);w=.75*h;x=rnd.uniform(0,W-w);y=rnd.uniform(0,H-h);b=b.crop((int(x),int(y),int(x+w),int(y+h))).resize((768,1024),3)
    px=int(384+rnd.gauss(0,55)-z[0]/2);py=int(512+rnd.gauss(0,80)-z[1]/2);px=min(max(px,0),768-z[0]);py=min(max(py,0),1024-z[1]);b.paste(im,(px,py),mk)
    j=f'c_{len(L)}';b.save(f'{out}/{j}.jpg',quality=92);L.append(dict(id=j,kind='aimed',labels=[names[r['LabelName']]],box=[px/768,py/1024,(px+z[0])/768,(py+z[1])/1024],author='',page='',licence=''))
    if len(L)==N: break
json.dump(L,open(out+'.json','w'));print(len(Z),len(L),collections.Counter(m['labels'][0] for m in L))
S=Image.new('RGB',(1560,900));[S.paste(Image.open(f"{out}/{m['id']}.jpg").resize((108,144)),(n%14*111,n//14*147)) for n,m in enumerate(L[:84])];S.save(out+'_sheet.jpg')
