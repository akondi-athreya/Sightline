import runpy,sys,io,contextlib
with contextlib.redirect_stdout(io.StringIO()): g=runpy.run_path('/tmp/a/judge.py')
combo=g['c'];Z=g['z'];enc=g['enc']
import pickle,numpy as np
p=lambda k:None
# everything is linear in the normalised embedding: worth = e@w+b
e0=g['al'];A=np.c_[e0,np.ones(len(e0))];y=combo(e0)
w=sum(0*0 for _ in[0])
base=combo(np.zeros((1,512),'f'));w=(combo(np.eye(512,dtype='f'))-base);s=y.std()
np.savez('teacher.npz',w=(w/s).astype('f'),b=np.float32((base[0]-0)/s)); t=np.load('teacher.npz'); print(np.abs(e0@t['w']+t['b']-y/s).max())
