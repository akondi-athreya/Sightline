from app import *
DV=pickle.load(open('/tmp/oi/L3.pkl','rb'));S={k:pickle.load(open(f'/tmp/oi/p_{k}.pkl','rb')) for k in('clip','AD','CD')}
def dec(C,s,v,asp34,aw=0,ad=0,sz=.3,TW=4.,cut=.7,subj=.2,pers=0.,SW=.2):
    vw=2/3 if asp34 else 1.;A=(C[:,2]-C[:,0])*(C[:,3]-C[:,1]);r=(.5-sz*vw/2,.5-sz/2,.5+sz*vw/2,.5+sz/2);k=sh(C,r)/ar(r);dx=((C[:,0]+C[:,2])/2-.5)/vw;dy=(C[:,1]+C[:,3])/2-.5
    b=aw*k**2-ad*(dx**2+dy**2);s2=s.copy();s2[:,0]+=b;i,a=decide(C,s2,v,TW=TW,cut=cut,subj=subj,pers=pers,second=True,SW=SW);return i,a
def res(**k):
    o={}
    for n,L in S.items():
        q=[(dec(C,s,v,True,**k)[1],C,b) for *_,b,C,s,v in L];w=[float(sh(C[a][None],b)[0]/ar(b)) for a,C,b in q];o[n]=(round(np.mean(np.array(w)>.9),2),round(np.mean(w),2),round(np.mean([ar(C[a]) for a,C,b in q]),2))
    Z={}
    for st,kd,y,f,bx,C,s,v in DV[0]:
        if y is None: continue
        Z.setdefault(('good' if y else 'dull')+st,[]).append((dec(C,s,v,st=='L',**k)[0] is not None)==bool(y))
    o.update({a:round(np.mean(b),2) for a,b in Z.items()});o['gaic']=round(np.mean([q[3][dec(*q[:3],False,**k)[1]] for q in DV[1]]),3);return o
if __name__=='__main__':
    for k in [{}]+[dict(aw=a,ad=d,sz=z) for a,d,z in((1,0,.3),(2,0,.3),(4,0,.3),(0,4,.3),(0,8,.3),(0,16,.3),(0,30,.3),(2,8,.3),(2,8,.45),(4,8,.45),(2,16,.45))]: print(k,res(**k))
