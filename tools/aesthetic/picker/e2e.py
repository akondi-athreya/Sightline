import sys; src=open('thing2.py').read(); exec(src[:src.index("cf=[")].replace("SKIP={61,62,64,66}","SKIP={61,62,64,66,0}"))
from net import *
def app(q,im,W=1,full=.35):
    t=things(im);p=[r[2] for r in t if r[0]==0 and (r[2][2]-r[2][0])*(r[2][3]-r[2][1])>=.008]
    return float(q['s'][pick(q,None if p else main(im),W,full)][1]),bool(p)
him=[Image.open(f'coco/val2017/{H[i]}.jpg').convert('RGB') for i in dull+good];rf=[Image.open(f).convert('RGB') for f in sorted(glob.glob('lounge/**/*.*',recursive=True)) if 'depth' not in f and f[-3:] in('jpg','png')]
h=[app(q,i) for q,i in zip(n['hand'],him)];r=[app(q,i) for q,i in zip(n['room'],rf)];dr=app(n['door'][0],Image.open('looks/00.png'));t=J>=160
v=np.array([a[0] for a in h]);rv=np.array([a[0] for a in r]);print('AUC tune',auc(lab[~t],v[~t]),'test',auc(lab[t],v[t]),'persons seen',sum(a[1] for a in h),sum(a[1] for a in r),'door',dr)
for c in(-.4,-.3,-.2,-.1,0,.1,.2): print(c,'tune no/yes %.2f %.2f'%((v[~t&(lab==0)]<c).mean(),(v[~t&(lab==1)]>=c).mean()),'TEST no/yes %.2f %.2f'%((v[t&(lab==0)]<c).mean(),(v[t&(lab==1)]>=c).mean()),'rooms no %.2f'%(rv<c).mean())
# people snapshots
m=Picker(None);m.load_state_dict(torch.load(sys.argv[1].replace('.c','.pt')));m.eval()
a=json.load(open('annotations/instances_val2017.json'));sz={x['id']:x['width']*x['height'] for x in a['images']};big=[q['image_id'] for q in a['annotations'] if q['category_id']==1 and .1<q['area']/sz[q['image_id']]<.5]
with torch.no_grad(): w=np.array([float(m(nz(load(f'coco/val2017/{k:012}.jpg')),torch.tensor([[0.,0,1,1]]))[0,1]) for k in sorted(set(big))[:150]])
print('people photos worth pct 5 10 25 50',np.percentile(w,[5,10,25,50]).round(2))
