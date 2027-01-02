import csv,collections,random,sys,json
names={r[0]:r[1] for r in csv.reader(open('/tmp/oi/oidv7-class-descriptions.csv'))}
want={'food':['Food','Dish','Dessert','Fruit'],'street':['Street','Town','Market','Alley'],'temple':['Temple','Hindu temple','Place of worship','Shrine'],'pet':['Cat','Dog'],'people':['Person','Man','Woman','Girl','Boy'],'view':['Mountain','Beach','Lake','Sunset','Landscape'],'flower':['Flower','Houseplant'],'thing':['Bottle','Cup','Coffee cup','Vase','Laptop','Shoe','Toy','Guitar','Lamp'],'building':['Building','House','Skyscraper','Tower'],'vehicle':['Car','Motorcycle','Bicycle','Auto rickshaw'],'night':['Night','Christmas lights','Neon'],'room':['Living room','Kitchen','Bedroom','Office'],'chair_shelf':['Chair','Shelf','Bookcase','Couch'],'wall_floor':['Wall','Floor','Plaster','Concrete','Asphalt','Tile','Ceiling'],'clutter':['Cable','Waste','Electrical wiring','Box','Paper','Whiteboard']}
if __name__=='__main__':
  for s in('test','validation'):
    c=collections.Counter()
    for r in csv.DictReader(open(f'/tmp/oi/{s}-annotations-human-imagelabels.csv')):
        if r['Confidence']=='1': c[names.get(r['LabelName'])]+=1
    print(s,{k:{n:c[n] for n in v} for k,v in want.items()})
