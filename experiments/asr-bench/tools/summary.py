import json,sys,os,re,glob
b=os.path.dirname(os.path.abspath(__file__))+'/..'; exec(open(b+'/score.py').read().split("def rep(")[0].replace("b=sys.argv[1]; ",""))
_n=n; T={'mr':'mister','mrs':'missus','dr':'doctor'}
def n(s): return [T.get(x,x) for x in _n(s)] # Whisper writes Mr., the references MISTER
def q(v,p):
    v=sorted(x for x in v if x is not None); return round(v[min(len(v)-1,int(p*len(v)))]) if v else None
for f in sorted(glob.glob(sys.argv[1]+'/results/*.json')):
    if os.path.basename(f).startswith('ort-'): continue
    d=json.load(open(f)); C=[c for c in d['clips'] if c['clip'][0]=='u']; W={}
    for k in('wide','g711'):
        e=w=0
        for c in C:
            u,kk=c['clip'].split('-')
            if kk==k: a=n(R[u]['text']); e+=ed(a,n(c['text'])); w+=len(a)
        W[k]=f'{e}/{w}={100*e/w:.1f}%' if w else None
    s=[c['text'] for c in d['clips'] if c['clip']=='silence60']; busy=[c for c in C if c['busyMs'] is not None]
    print(json.dumps(dict(engine=d['engine'],dev=d['device'],clips=len(C),wer=W,delay50=q([c['finalDelayMs'] for c in C],.5),delay95=q([c['finalDelayMs'] for c in C],.95),
      first50=q([c['firstTextMs'] for c in C],.5),rtf=round(sum(c['busyMs'] for c in busy)/1000/sum(c['sec'] for c in busy),3) if busy else None,
      loadMs=round(d.get('loadMs',-1)),pssStartMB=d['pssAtStartKb']//1024,peakPssMB=d.get('peakPssKb',0)//1024,before=d['before'],after=d.get('after'),
      empty=sum(not c['text'].strip() for c in C),silence=s,maxLag=q([c['maxLagMs'] for c in C],1),clipErrors=sum(bool(c['errors']) for c in d['clips']),errors=[str(x)[:300] for x in d['errors']])))
