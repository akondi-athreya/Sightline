import sys,csv,json,random,os,subprocess,collections;sys.path.insert(0,'/tmp/a');from pick import names
from concurrent.futures import ThreadPoolExecutor
ex={m['id'][2:] for m in json.load(open('/tmp/oi/AD.json'))}
import glob
for d in('CD_src','DL_src'): ex|={os.path.basename(f)[:-4] for f in glob.glob(f'/tmp/oi/{d}/*')}
R=[r for r in csv.DictReader(open('/tmp/oi/validation-annotations-object-segmentation.csv')) if r['ImageID'] not in ex and min(float(r['BoxXMin']),float(r['BoxYMin']))>.005 and max(float(r['BoxXMax']),float(r['BoxYMax']))<.995 and (float(r['BoxXMax'])-float(r['BoxXMin']))*(float(r['BoxYMax'])-float(r['BoxYMin']))>.05]
by=collections.defaultdict(list);random.seed(1);random.shuffle(R);ids=set();Q=[]
for r in R:
    if r['ImageID'] in ids: continue
    k=names.get(r['LabelName'])
    if len(by[k])<60: by[k].append(r);ids.add(r['ImageID']);Q.append(r)
random.shuffle(Q);Q=Q[:3600];print(len(R),len(Q),len(by));os.makedirs('/tmp/oi/V',exist_ok=True)
def g(r):
    f=f"/tmp/oi/V/{r['ImageID']}.jpg"
    if not os.path.exists(f): subprocess.run(['curl','-sSf','-m','30','-o',f,f"https://open-images-dataset.s3.amazonaws.com/validation/{r['ImageID']}.jpg"])
    return os.path.exists(f)
with ThreadPoolExecutor(32) as e: ok=list(e.map(g,Q))
json.dump([r for r,o in zip(Q,ok) if o],open('/tmp/oi/V.json','w'));print(sum(ok))
