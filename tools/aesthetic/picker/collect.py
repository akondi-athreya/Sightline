import sys,csv,random,json,collections,os,subprocess
from concurrent.futures import ThreadPoolExecutor
sys.path.insert(0,'/tmp/a');from pick import names,want
s,N,out=sys.argv[1],int(sys.argv[2]),sys.argv[3];R='/tmp/oi/'
lab=collections.defaultdict(set)
for r in csv.DictReader(open(f'{R}{s}-annotations-human-imagelabels.csv')):
    if r['Confidence']=='1': lab[r['ImageID']].add(names.get(r['LabelName']))
box=collections.defaultdict(set)
for r in csv.DictReader(open(f'{R}{s}-annotations-bbox.csv')): box[r['ImageID']].add(names.get(r['LabelName']))
info={r['ImageID']:r for r in csv.DictReader(open(f'{R}{s}-images-with-rotation.csv'))}
P={'Person','Man','Woman','Girl','Boy','Human face','Human body','Human head'}
rnd=random.Random(7);used=set();M=[]
for k in sorted(want,key=lambda k:len([1 for v in lab.values() if v&set(want[k])])):
    w=set(want[k]);c=sorted(i for i,v in lab.items() if v&w and i not in used and info.get(i,{}).get('Rotation')=='0.0' and (k in('people','street','food','temple','night','vehicle') or not (v|box[i])&P))
    by=collections.defaultdict(list)
    for i in c: by[sorted(lab[i]&w)[0]].append(i)
    for v in by.values(): rnd.shuffle(v)
    g=[]
    while len(g)<N and any(by.values()):
        for n in sorted(by):
            if by[n] and len(g)<N: g.append(by[n].pop())
    used|=set(g);M+=[dict(id=i,kind=k,labels=sorted(lab[i]&w),author=info[i]['Author'],page=info[i]['OriginalLandingURL'],licence=info[i]['License']) for i in g]
os.makedirs(out,exist_ok=True)
def get(m):
    f=f"{out}/{m['id']}.jpg"
    if not os.path.exists(f): subprocess.run(['curl','-sSf','-m','30','--retry','2','-o',f,f"https://open-images-dataset.s3.amazonaws.com/{s}/{m['id']}.jpg"])
    return os.path.exists(f)
with ThreadPoolExecutor(16) as e: ok=list(e.map(get,M))
M=[m for m,o in zip(M,ok) if o];json.dump(M,open(out+'.json','w'));print(len(M),collections.Counter(m['kind'] for m in M))
