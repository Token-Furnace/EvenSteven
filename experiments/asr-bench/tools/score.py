import json,re,sys,glob,os
b=sys.argv[1]; R=json.load(open(b+'/refs.json'))
def n(s): return re.sub(r"[^a-z0-9' ]",' ',s.lower().replace('-',' ')).split()
def ed(a,h):
    p=list(range(len(h)+1))
    for i,x in enumerate(a,1):
        q=[i]
        for j,y in enumerate(h,1): q.append(min(p[j]+1,q[-1]+1,p[j-1]+(x!=y)))
        p=q
    return p[-1]
def rep(name,H,rtf=''):
    for k in('wide','g711'):
        e=w=c=emp=0
        for u,r in R.items():
            h=H.get(f'{u}-{k}')
            if h is None: continue
            a=n(r['text']); c+=1; e+=ed(a,n(h)); w+=len(a); emp+=not h.strip()
        print(name,k,'files',c,'words',w,'WER %.1f%%'%(100*e/w if w else -1),'empty',emp,rtf)
m=json.load(open(b+'/moon.json')); H={k:v for k,v in m.items() if isinstance(v,dict)}
rep('moonshine',{k:v['text'] for k,v in H.items()},'proc/audio %.2f'%(sum(v['proc_s'] for v in H.values())/sum(v['sec'] for v in H.values())))
P={};rt=[]
for f in glob.glob(b+'/run/from-builder/out/p-*.log'):
    s=open(f).read(); t=re.search(r'"text": "(.*?)", "',s); P[os.path.basename(f)[2:-4]]=t[1] if t else ''
    q=re.search(r'\(RTF\).*= *([\d.]+)',s) or re.search(r'RTF.*?([\d.]+)\s*$',s,re.M); q and rt.append(float(q[1]))
rep('parakeet',P,'medianRTF %s'%(sorted(rt)[len(rt)//2] if rt else None))
N={};rt=[]
for k in('wide','g711'):
    s=open(f'{b}/out1/nemotron-{k}.log').read(); cur=None
    for l in s.splitlines():
        q=re.match(r'^(?:.*/)?(u\d\d-\w+)\.wav',l.strip()); 
        if q: cur=q[1]
        t=re.search(r'"text": "(.*?)", "',l)
        if t and cur: N[cur]=t[1]
        q=re.search(r'(?:RTF|Real time factor).*?= *([\d.]+)\s*$',l); q and rt.append(float(q[1]))
rep('nemotron',N,'medianRTF %s'%(sorted(rt)[len(rt)//2] if rt else None))
json.dump({'P':P,'N':N},open(b+'/hyps.json','w'),indent=1)
