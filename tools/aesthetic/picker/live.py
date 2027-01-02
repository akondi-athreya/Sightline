from aimr import *;import tfl;from PIL import ImageEnhance,ImageFilter;from lab_D import y
import sys
fn=tfl.load('/tmp/oi/L3.tflite',1);V=pickle.load(open('/tmp/oi/seen.pkl','rb'));D=json.load(open('/tmp/oi/D.json'));G=[m for i,m in enumerate(D) if y(i)==1 and m['kind'] in('flower','view','building','street','thing','pet','food','temple')][int(sys.argv[2])::8]
def ph(im,k=1.):
    W,H=im.size;h=min(H,W/.75)*k;w=.75*h;x=(W-w)/2;y0=(H-h)/2;return im.crop((int(x),int(y0),int(x+w),int(y0+h)))
mode=sys.argv[1];f={'as is':lambda i:i,'phone shape':ph,'pale':lambda i:ImageEnhance.Contrast(ImageEnhance.Color(ph(i)).enhance(.7)).enhance(.8),'blur':lambda i:ph(i).resize((256,341)).filter(ImageFilter.GaussianBlur(1)),'dark':lambda i:ImageEnhance.Brightness(ph(i)).enhance(.65)}[mode]
w=[]
for m in G:
    im=f(Image.open(f"/tmp/oi/D/{m['id']}.jpg").convert('RGB'));C,s=look(fn,im);i,a=dec(C,s,seen(im),mode!='as is',ad=16);w.append((s[a,1],i is not None))
w=np.array(w);print(f"{mode:12} n={len(w)} worth 10/50 {np.percentile(w[:,0],[10,50]).round(2)} box at .7 {w[:,1].mean():.2f}, worth over .5 {(w[:,0]>.5).mean():.2f}")
