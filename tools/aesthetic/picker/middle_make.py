# pictures of one thing near the middle of an upright view, with its outline; features of the frozen model are kept
import sys,json,random,io,zipfile,math,glob,numpy as np,torch
sys.path[:0]=['/tmp/a','/tmp/t'];from PIL import Image,ImageFilter,ImageDraw
from net import *
p,P=int(sys.argv[1]),4;torch.set_num_threads(1);rnd=random.Random(100+p);R=json.load(open('/tmp/oi/V.json'))[p::P]
Z={h:zipfile.ZipFile(f'/tmp/oi/validation-masks-{h}.zip') for h in'0123456789abcdef'}
FD=sorted(glob.glob('/tmp/oi/FD_src/*.jpg'));BG=FD+[f"/tmp/oi/U/{m['id']}.jpg" for m in json.load(open('/tmp/oi/U.json')) if m['kind'] in('view','building','street','flower','temple','room','clutter','chair_shelf','food')]
def view(f):
    b=Image.open(f).convert('RGB');W,H=b.size;h=min(H,W/.75)*rnd.uniform(.6,1);w=.75*h;x=rnd.uniform(0,W-w);y=rnd.uniform(0,H-h);return b.crop((int(x),int(y),int(x+w),int(y+h))).resize((384,512),2)
def camo(im,mk,b,x,y,a):
    c=np.asarray(im,'f');q=np.asarray(b.crop((x,y,x+im.width,y+im.height)),'f');w=np.asarray(mk)>127
    if w.sum()<20: return im
    m0,m1=c[w].mean(0),q.reshape(-1,3).mean(0);return Image.fromarray(np.clip(c+(m1-m0)*a+rnd.uniform(0,22),0,255).astype('u1'))
def put(im,mk):
    z=rnd.uniform(.22,.68)*512;k=min(z/im.height,rnd.uniform(.4,.72)*384/im.width);s=(max(8,int(im.width*k)),max(8,int(im.height*k)));im=im.resize(s,1);mk=mk.resize(s,1);b=view(rnd.choice(BG if rnd.random()<.6 else FD))
    x=int(192+rnd.gauss(0,30)-s[0]/2);y=int(256+rnd.gauss(0,44)-s[1]/2);x=min(max(x,0),384-s[0]);y=min(max(y,0),512-s[1])
    if rnd.random()<.5: im=camo(im,mk,b,x,y,rnd.uniform(.5,1))
    b.paste(im,(x,y),mk);M=Image.new('L',(384,512));M.paste(mk,(x,y));return b,M
def branch():
    W,H=340,460;im=Image.new('RGB',(W,H));mk=Image.new('L',(W,H));t=Image.open(rnd.choice(FD)).convert('RGB');tw=min(t.size);n=rnd.randint(4,9);bend=rnd.uniform(-60,60);side=rnd.choice([1,2]);L=rnd.uniform(70,150)
    a=rnd.randint(70,150);col=np.array([a*rnd.uniform(.55,1),a*rnd.uniform(1,1.3),a*rnd.uniform(.3,.7)])
    st=[(W/2+bend*math.sin(i/20*3.1),40+(H-80)*i/20) for i in range(21)];ImageDraw.Draw(im).line(st,fill=tuple(int(c*1.15) for c in col),width=5);ImageDraw.Draw(mk).line(st,fill=255,width=5)
    for i in range(n):
        y=50+(H-110)*i/max(1,n-1);x=W/2+bend*math.sin((y-40)/(H-80)*3.1)
        for sgn in((-1,1) if side==2 else ((-1)**i,)):
            l=L*rnd.uniform(.7,1.2)*(.6+.5*i/n);w=l*rnd.uniform(.35,.6);e=int(l)+4;leaf=Image.new('L',(e,e));u=np.linspace(0,1,24);pts=[(l*a_,e/2-w/2*math.sin(math.pi*a_**.8)) for a_ in u]+[(l*a_,e/2+w/2*math.sin(math.pi*a_**.8)) for a_ in u[::-1]];ImageDraw.Draw(leaf).polygon(pts,fill=255)
            x0=rnd.randint(0,t.width-tw//3);y0=rnd.randint(0,t.height-tw//3);g=np.asarray(t.crop((x0,y0,x0+tw//3,y0+tw//3)).resize((e,e)).convert('L'),'f');g=(g-g.mean())/(g.std()+5);tex=Image.fromarray(np.clip(col*(1+rnd.uniform(-.12,.12))+g[...,None]*14,0,255).astype('u1'));ImageDraw.Draw(tex).line([(0,e/2),(l,e/2)],fill=tuple(int(min(255,c*1.25)) for c in col),width=2)
            an=rnd.uniform(-10,45);an=an if sgn<0 else 180-an;big=Image.new('L',(2*e,2*e));big.paste(leaf,(e,e//2));bt=Image.new('RGB',(2*e,2*e));bt.paste(tex,(e,e//2));r1=big.rotate(180+an if 0 else an+180,center=(e,e));r2=bt.rotate(an+180,center=(e,e));im.paste(r2,(int(x-e),int(y-e)),r1);mk.paste(255,(int(x-e),int(y-e)),r1)
    bb=mk.getbbox();return im.crop(bb),mk.crop(bb).filter(ImageFilter.GaussianBlur(1))
def samples():
    for r in R:
        i=r['ImageID']
        try: im=Image.open(f'/tmp/oi/V/{i}.jpg').convert('RGB');mk=Image.open(io.BytesIO(Z[i[0]].read(r['MaskPath']))).convert('L').resize(im.size)
        except Exception: continue
        bb=mk.point(lambda v:255*(v>127)).getbbox()
        if not bb: continue
        W,H=im.size
        for _ in range(15):
            h=max((bb[3]-bb[1])/rnd.uniform(.25,.75),(bb[2]-bb[0])/.72/.75);w=.75*h;x=(bb[0]+bb[2])/2-w*(.5+rnd.gauss(0,.08));y=(bb[1]+bb[3])/2-h*(.5+rnd.gauss(0,.1))
            if h<=H and w<=W and 0<=x<=W-w and 0<=y<=H-h: q=(int(x),int(y),int(x+w),int(y+h));yield 'real',im.crop(q).resize((384,512),2),mk.crop(q).resize((384,512),2);break
        yield ('paste',*put(im.crop(bb),mk.crop(bb).filter(ImageFilter.GaussianBlur(1))))
        if rnd.random()<.35: yield ('branch',*put(*branch()))
m=Picker(None);m.load_state_dict(torch.load('/tmp/a/L3.4'));m.eval();mu=torch.tensor([.485,.456,.406])[:,None,None];sd=torch.tensor([.229,.224,.225])[:,None,None]
F=[[],[],[]];M=[];K=[];buf=[];S=[]
def flush():
    with torch.no_grad(): f=m.b(torch.stack(buf))
    for a,b in zip(F,f): a.append(b.half())
    buf.clear()
lim=int(sys.argv[2])
for k,im,mk in samples():
    if rnd.random()<.3: im=im.filter(ImageFilter.GaussianBlur(rnd.uniform(.5,2)))
    if rnd.random()<.5: im=im.transpose(0);mk=mk.transpose(0)
    a=im.resize((256,256),2);M.append(np.asarray(mk.resize((32,32),4)));K.append(k);buf.append((torch.from_numpy(np.array(a)).permute(2,0,1)/255.*rnd.uniform(.75,1.2)).clamp(0,1).sub(mu).div(sd))
    if len(S)<24 and p==0 and k!='real' or len(S)<8 and p==0: z=im.resize((120,160));z.paste((255,0,0),(0,0),mk.resize((120,160)).filter(ImageFilter.FIND_EDGES));S.append(z)
    if len(buf)==16: flush()
    if len(M)>=lim: break
if buf: flush()
torch.save(dict(f=[torch.cat(a) for a in F],m=torch.from_numpy(np.stack(M)),k=K),f'/tmp/oi/mid{p}.pt');print(len(M),[tuple(a[0].shape) for a in F])
if p==0:
    s=Image.new('RGB',(12*122,324));[s.paste(z,(j%12*122,j//12*162)) for j,z in enumerate(S)];s.save('/tmp/oi/mid.png')
