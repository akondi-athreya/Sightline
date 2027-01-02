import json,sys,numpy as np
BR=[]  # one box per look of the clip, drawn by eye
B={m['id']:m['box'] for m in json.load(open('/tmp/oi/AIMT.json'))};B.update({f'k_{i}':b for i,b in enumerate(BR)})
for t in sys.argv[1:]:
    Z={}
    for l in open(t):
        p=l.rstrip('\n').split('\t')
        if p[0] not in B: continue
        b=B[p[0]];a=[float(x) for x in p[6:10]];i=max(0,min(a[2],b[2])-max(a[0],b[0]))*max(0,min(a[3],b[3])-max(a[1],b[1]))/((b[2]-b[0])*(b[3]-b[1]));Z.setdefault(p[0][0],[]).append((p[2]!='',i>.9,i>.8,p[2]!='' and i>.8))
    print(t,{k:(len(v),*np.mean(v,0).round(2).tolist()) for k,v in Z.items()},'(by itself, whole, mostly, by itself and mostly)')
