from app import *;import itertools
def score(f,**k):
    R,G=pickle.load(open(f,'rb')) if isinstance(f,str) else f;o={};Z={}
    for (st,kd,y,fn,box,C,s,v) in R:
        i,a=decide(C,s,v,**k)
        if y is not None: Z.setdefault((st,y),[]).append((i is not None)==bool(y))
        if box:
            b=C[a if i is None else i][None];x=sh(b,box)[0];Z.setdefault('whole',[]).append(x/ar(box)>.9);Z.setdefault('share',[]).append(x/ar(b[0]));Z.setdefault('area',[]).append(ar(b[0]))
    Z['gaic']=[q[3][decide(*q[:3],**k)[1]] for q in G];return {('good ' if n[1] else 'dull ')+n[0] if isinstance(n,tuple) else n:round(float(np.mean(v)),3) for n,v in Z.items()}
if __name__=='__main__':
    f=pickle.load(open(sys.argv[1],'rb'))
    for k in [dict(),dict(second=True),dict(TW=1.5,second=True),dict(TW=2,second=True),dict(TW=2,EN=.5,second=True),dict(TW=3,second=True),dict(second=2)]: print(k,score(f,**k))
