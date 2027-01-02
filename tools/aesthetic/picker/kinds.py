import sys,json,importlib,numpy as np,collections
d,tsv,lab=sys.argv[1:4];M=json.load(open(d+'.json'));L=importlib.import_module(lab)
R={}
for l in open(tsv):
    p=l.rstrip('\n').split('\t');b=lambda q:[float(x) for x in q] if q[0] else None;R[p[0]]=(p[1]=='true',b(p[2:6]),b(p[6:10]))
ix=collections.Counter();T=collections.defaultdict(list)
for m in M:
    j=ix[m['kind']];ix[m['kind']]+=1;k=m['kind'];y=1 if j in L.G.get(k,[]) else 0 if j in L.D.get(k,[]) else None
    per,s,a=R[m['id']];T[k].append((y,per,s,a,m.get('box'),j))
pc=lambda v:f'{100*np.mean(v):4.0f}% of {len(v):3}' if len(v) else '      -    '
def row(k,Q):
    g=[q[2] is not None for q in Q if q[0]==1];u=[q[2] is None for q in Q if q[0]==0];A=[(q[3][2]-q[3][0])*(q[3][3]-q[3][1]) for q in Q if q[3]]
    e=''
    B=[(q[3],q[4]) for q in Q if q[4] and q[3]]
    if B:
        v=[]
        for f,b in B:
            x=max(0,min(f[2],b[2])-max(f[0],b[0]))*max(0,min(f[3],b[3])-max(f[1],b[1]));v.append((x/((b[2]-b[0])*(b[3]-b[1]))>.85,x/((f[2]-f[0])*(f[3]-f[1]))))
        e=f' thing whole {np.mean([x[0] for x in v]):.2f} share {np.median([x[1] for x in v]):.2f}'
    print(f'{k:12} good shown {pc(g)} | dull refused {pc(u)} | person seen {np.mean([q[1] for q in Q]):.2f} | box size {np.median(A):.2f} big>.6 {np.mean(np.array(A)>.6):.2f}{e}')
for k in sorted(T): row(k,T[k])
row('ALL',[q for v in T.values() for q in v])
if len(sys.argv)>4:
    for k in sorted(T): print(k,'missed',[q[5] for q in T[k] if q[0]==1 and q[2] is None],'wrongly shown',[q[5] for q in T[k] if q[0]==0 and q[2]],'person',[q[5] for q in T[k] if q[1]] if k not in('people','vehicle','street','temple','food','night') else '')
