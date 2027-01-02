import gzip,struct,sys,numpy as np
from PIL import Image
def read(f):
    b=gzip.open(f);d=b''
    try:
        while 1:
            c=b.read(1<<20)
            if not c: break
            d+=c
    except EOFError: pass
    p=4;F=[]
    while p<len(d):
        k=d[p];p+=1
        if k==1:
            t,z,w,h=struct.unpack('>qfHH',d[p:p+16]);p+=16;g=np.frombuffer(d[p:p+w*h],'u1').reshape(h,w);p+=w*h;s=d[p];p+=1+16*s;F.append(dict(t=t,z=z,g=g,look=None))
        elif k==2:
            n,=struct.unpack('>i',d[p:p+4]);p+=4;c=np.frombuffer(d[p:p+3*n],'u1');p+=3*n;s=d[p];p+=1;b=struct.unpack('>4f',d[p:p+16]) if s else None;p+=16*s;q=int(n**.5);F[-1]['look']=(c.reshape(q,q,3) if n else None,b)
        else: print('bad',k,p);break
    return F
if __name__=='__main__':
    F=read(sys.argv[1]);t0=F[0]['t'];print(len(F),F[0]['g'].shape,(F[-1]['t']-t0)/1e3,'s zoom',min(f['z'] for f in F),max(f['z'] for f in F));L=[f for f in F if f['look']];print('looks',len(L))
    from things import things
    for f in L: 
        im=Image.fromarray(f['look'][0]) if f['look'][0] is not None else None
        print(round((f['t']-t0)/1e3,1),'z',round(f['z'],2),f['look'][0].shape if im else None,f['look'][1] and np.round(f['look'][1],2),[(a[0],round(a[1],2)) for a in things(im)][:5] if im else '')
    S=Image.new('RGB',(1500,820))
    for j,f in enumerate(F[::max(1,len(F)//20)][:20]): S.paste(Image.fromarray(f['g']).resize((150,200)),(j%10*150,j//10*202))
    for j,f in enumerate(L[:20]): S.paste(Image.fromarray(f['look'][0]).resize((150,200)),(j%10*150,410+j//10*202))
    S.save('/tmp/priv/sheet.png')
