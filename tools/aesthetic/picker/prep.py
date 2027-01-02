# photos -> what the phone hands the picking code: 256 px colour and the detector's finds
import sys,json,os
sys.argv_=sys.argv[:];from things import things;from PIL import Image
NAMES="person bicycle car motorcycle airplane bus train truck boat traffic_light fire_hydrant ? stop_sign parking_meter bench bird cat dog horse sheep cow elephant bear zebra giraffe ? backpack umbrella ? ? handbag tie suitcase frisbee skis snowboard sports_ball kite baseball_bat baseball_glove skateboard surfboard tennis_racket bottle ? wine_glass cup fork knife spoon bowl banana apple sandwich orange broccoli carrot hot_dog pizza donut cake chair couch potted_plant bed ? dining_table ? ? toilet ? tv laptop mouse remote keyboard cell_phone microwave oven toaster sink refrigerator ? book clock vase scissors teddy_bear hair_drier toothbrush".split()
d=sys.argv[1];o=d+'_app';os.makedirs(o+'/small',exist_ok=True);os.makedirs(o+'/things',exist_ok=True)
for m in json.load(open(d+'.json')):
    im=Image.open(f"{d}/{m['id']}.jpg").convert('RGB');W,H=im.size
    open(f"{o}/small/{m['id']}_{W}x{H}.rgb",'wb').write(im.resize((256,256),2).tobytes())
    open(f"{o}/things/{m['id']}.tsv",'w').write('\n'.join('\t'.join([NAMES[c].replace('_',' '),str(s),*map(str,b)]) for c,s,b in things(im)[:20]))
