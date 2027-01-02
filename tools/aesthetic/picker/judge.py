import numpy as np,torch,glob,os,csv,collections
from clipm import *; from labels import *
from sklearn.linear_model import Ridge,LogisticRegression
from sklearn.model_selection import cross_val_predict
from sklearn.metrics import roc_auc_score as auc
from scipy.stats import spearmanr
D={k:np.load(f'emb_{k}.npz') for k in('clip','gaic','eva','coco')}
for k in D: D[k]={'f':D[k]['f'],'e':norm(D[k]['e']),'n':D[k]['n']}
ix={os.path.basename(f)[:-4]:i for i,f in enumerate(D['coco']['f'])}
I=np.array([ix[h] for h in H]); E=D['coco']['e'][I];N=D['coco']['n'][I]
V=collections.defaultdict(list)
for r in csv.DictReader(open('/home/user/kang-gnak/eva-dataset/data/votes_filtered.csv'),delimiter='='): V[r['image_id']].append(float(r['score']))
y=np.array([np.mean(V.get(os.path.basename(f)[:-4],[np.nan])) for f in D['eva']['f']]);m=~np.isnan(y)
P=text(['a beautiful photograph','an aesthetic, well composed photo','a stunning professional photograph','a striking photo of an interesting subject','a picturesque view'])
Q=text(['a boring snapshot','a dull photo of an ordinary room','an accidental photo of nothing','a messy, cluttered snapshot','a plain wall, floor or door','a low quality phone picture'])
h=torch.load('head.pth',weights_only=True);W=h['weight'].numpy()[0]
L=[Image.open(f).convert('RGB') for f in sorted(glob.glob('lounge/**/*.*',recursive=True)) if 'depth' not in f and f[-3:] in('jpg','png')];Le=enc(L);print('room frames',len(L))
R=Ridge(alpha=1).fit(D['eva']['e'][m],y[m])
S={'laion':lambda e:e@W,'zero':lambda e:(e@P.T).mean(1)-(e@Q.T).mean(1),'eva':lambda e:R.predict(e)}
cv=cross_val_predict(Ridge(alpha=1),D['eva']['e'][m],y[m],cv=5)
print('EVA srcc: eva-ridge(cv)',spearmanr(cv,y[m])[0],'zero',spearmanr(S['zero'](D['eva']['e'][m]),y[m])[0])
def st(s): return s
lab=np.r_[np.zeros(len(dull)),np.ones(len(good))];J=np.array(dull+good)
def rep(n,s,room):
    print(f'{n:12} AUC dull/good: tune {auc(lab[J<160],s[J][J<160]):.3f} test {auc(lab[J>=160],s[J][J>=160]):.3f} room/good {auc(np.r_[np.zeros(len(room)),np.ones(len(good))],np.r_[room,s[good]]):.3f}' if room is not None else f'{n:12} tune {auc(lab[J<160],s[J][J<160]):.3f} test {auc(lab[J>=160],s[J][J>=160]):.3f}')
rep('nima(app)',N,None)
al=D['coco']['e'];z={}
for k,f in S.items():
    a,b=f(al).mean(),f(al).std(); z[k]=(lambda f,a,b:lambda e:(f(e)-a)/b)(f,a,b); rep(k,z[k](E),z[k](Le)); print('   doorway z',z[k](D['clip']['e']))
c=lambda e:z['zero'](e)+z['eva'](e)+.5*z['laion'](e); rep('combo',c(E),c(Le)); print(c(D['clip']['e']))
