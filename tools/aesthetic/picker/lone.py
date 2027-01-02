# one real thing, cut out along its edge, standing small in front of a bare wall (with a table edge below)
import sys,csv,json,zipfile,random,os,subprocess,io,numpy as np
from PIL import Image,ImageFilter
sys.path.insert(0,'/tmp/a');from pick import names
s,src,out,N=sys.argv[1],sys.argv[2],sys.argv[3],int(sys.argv[4]);rnd=random.Random(9)
K={'Bottle','Vase','Coffee cup','Mug','Teapot','Cat','Dog','Teddy bear','Flowerpot','Houseplant','Lamp','Guitar','Wine glass','Toy','Handbag','Apple','Bird'}
Z={h:zipfile.ZipFile(f'/tmp/oi/{s}-masks-{h}.zip') for h in'01'}
R=[r for r in csv.DictReader(open(f'/tmp/oi/{s}-annotations-object-segmentation.csv')) if names.get(r['LabelName']) in K and r['ImageID'][0] in'01' and min(float(r['BoxXMin']),float(r['BoxYMin']))>.03 and max(float(r['BoxXMax']),float(r['BoxYMax']))<.97 and (float(r['BoxXMax'])-float(r['BoxXMin']))*(float(r['BoxYMax'])-float(r['BoxYMin']))>.12]
rnd.shuffle(R);cnt={};q=[]
for r in R:
    n=names[r['LabelName']]
    if cnt.get(n,0)<max(3,N//10) and len(q)<N*1.3: cnt[n]=cnt.get(n,0)+1;q.append(r)
M=json.load(open(src+'.json'));W=[]
for m in M:
    if m['kind'] not in('wall_floor','room','building','chair_shelf','bare_patch','thing'): continue
    im=Image.open(f"{src}/{m['id']}.jpg").convert('RGB');w,h=im.size;pw=int(.34*min(w,h));ph=int(pw*4/3);a=np.asarray(im.convert('L').resize((w//4,h//4)),'f');gy,gx=np.gradient(a);e=np.hypot(gx,gy);b=None
    for y in range(0,max(1,h-ph),ph//3):
        for x in range(0,max(1,w-pw),pw//3):
            z=e[y//4:(y+ph)//4,x//4:(x+pw)//4];l=a[y//4:(y+ph)//4,x//4:(x+pw)//4].mean()
            if z.size and 50<l<235 and (b is None or np.percentile(z,98)<b[0]): b=(np.percentile(z,98),x,y)
    if b and b[0]<7: W.append(im.crop((b[1],b[2],b[1]+pw,b[2]+ph)).resize((768,1024),3).filter(ImageFilter.GaussianBlur(3)))
os.makedirs(out,exist_ok=True);os.makedirs(out+'_src',exist_ok=True);L=[];g=np.random.default_rng(4)
for r in q:
    i=r['ImageID'];f=f'{out}_src/{i}.jpg'
    if not os.path.exists(f): subprocess.run(['curl','-sSf','-m','30','-o',f,f'https://open-images-dataset.s3.amazonaws.com/{s}/{i}.jpg'])
    try: im=Image.open(f).convert('RGB');mk=Image.open(io.BytesIO(Z[i[0]].read(r['MaskPath']))).convert('L').resize(im.size)
    except Exception: continue
    bb=mk.point(lambda v:255*(v>127)).getbbox()
    if not bb: continue
    im=im.crop(bb);mk=mk.crop(bb).filter(ImageFilter.GaussianBlur(1));hh=rnd.choice([.2,.28,.36])*1024;k=min(hh/im.height,420/im.width);sz=(int(im.width*k),int(im.height*k));im=im.resize(sz,1);mk=mk.resize(sz,1)
    b=W[len(L)%len(W)].copy();ty=rnd.randint(620,820);t=np.asarray(W[(len(L)*7+3)%len(W)].resize((768,1024-ty)),'f')*rnd.uniform(.55,.8);x=rnd.randint(40,728-sz[0]);y=ty+rnd.randint(10,60)-sz[1]
    b.paste(Image.fromarray(t.astype('u1')),(0,ty));b.paste(im,(x,y),mk);b=Image.fromarray(np.clip(np.asarray(b,'f')+g.normal(0,3,(1024,768,3)),0,255).astype('u1'))
    j=f'l_{len(L)}';b.save(f'{out}/{j}.jpg',quality=92);L.append(dict(id=j,kind='lone_thing',labels=[names[r['LabelName']]],box=[x/768,y/1024,(x+sz[0])/768,(y+sz[1])/1024]))
    if len(L)==N: break
json.dump(L,open(out+'.json','w'));print(len(W),'walls',len(L))
S=Image.new('RGB',(1560,810));[S.paste(Image.open(f"{out}/{m['id']}.jpg").resize((117,156)),(n%13*120,n//13*160)) for n,m in enumerate(L[:65])];S.save(out+'_sheet.jpg')
