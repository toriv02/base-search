import csv, json, base64, math, sys, random
csv.field_size_limit(2**31 - 1)
from pathlib import Path
from collections import defaultdict
P=Path(__file__).resolve().parent

def read(name):
    with (P/name).open(encoding='utf-8-sig', newline='') as f:
        return list(csv.DictReader(f, delimiter='\t'))

def prepare():
    queries={r['qid']:r['query'] for r in read('queries.tsv')}
    rows=read('candidates_encoded.tsv')
    random.Random(42).shuffle(rows)
    with (P/'candidates.jsonl').open('w',encoding='utf-8') as f:
        for r in rows:
            d={k:r[k] for k in ('qid','docid','lang')}
            d['query']=queries[r['qid']]
            for k in ('title','text'): d[k]=base64.b64decode(r[k+'_b64']).decode('utf-8')
            f.write(json.dumps(d,ensure_ascii=False)+'\n')
    print(f'{len(rows)} pairs; send candidates.jsonl for labeling')

def evaluate():
    queries=read('queries.tsv'); pool={(r['qid'],r['docid']) for r in read('candidates_encoded.tsv')}
    labels={}
    for r in read('qrels.tsv'):
        key=r['qid'],r['docid']; v=int(r['relevance'])
        if key in labels or v not in (0,1): raise ValueError(f'Invalid label: {r}')
        labels[key]=v
    if set(labels)!=pool: raise ValueError(f'Missing {len(pool-set(labels))}, extra {len(set(labels)-pool)} labels')
    runs=defaultdict(list)
    for r in read('runs.tsv'):
        runs[r['qid'],int(r['weight'])].append((int(r['rank']),r['docid']))
    def metrics(q,w):
        rel=[labels[q,d] for _,d in sorted(runs[q,w])]
        n=sum(v for (qid,d),v in labels.items() if qid==q)
        dcg=sum(v/math.log2(i+2) for i,v in enumerate(rel))
        ideal=sum(1/math.log2(i+2) for i in range(min(n,10)))
        return (dcg/ideal if ideal else 0, next((1/(i+1) for i,v in enumerate(rel) if v),0), sum(v*sum(rel[:i+1])/(i+1) for i,v in enumerate(rel))/min(n,10) if n else 0,sum(rel)/10)
    def avg(split,w):
        vals=[metrics(r['qid'],w) for r in queries if r['split']==split]
        return tuple(sum(col)/len(vals) for col in zip(*vals))
    best=max(range(11),key=lambda w:(avg('validation',w)[0],w))
    with (P/'results.csv').open('w',newline='',encoding='utf-8') as f:
        out=csv.writer(f);out.writerow(['split','bm25','proximity','ndcg@10','mrr@10','map@10','precision@10'])
        for split,weights in [('validation',range(11)),('test',sorted({best,9,10},reverse=True))]:
            for w in weights:
                row=[split,w/10,(10-w)/10,*avg(split,w)];out.writerow(row);print(row)
    print(f'Selected on validation: BM25={best/10}, proximity={(10-best)/10}')
    print('Queries with no pooled relevant documents:', [r['qid'] for r in queries if not any(v for (q,d),v in labels.items() if q==r['qid'])])
    # Dependency-free SVG chart of validation results.
    pts=' '.join(f'{60+48*i},{320-260*avg("validation",10-i)[0]}' for i in range(11))
    svg=['<svg xmlns="http://www.w3.org/2000/svg" width="600" height="390" viewBox="0 0 600 390"><rect width="600" height="390" fill="white"/><text x="60" y="25" font-size="17">Validation nDCG@10</text>']
    for i in range(6):
        y=320-52*i;svg.append(f'<path d="M60 {y}H540" stroke="#ddd"/><text x="20" y="{y+4}" font-size="12">{i/5:.1f}</text>')
    for i in range(11): svg.append(f'<text x="{60+48*i}" y="340" text-anchor="middle" font-size="12">{i/10:.1f}</text>')
    svg.append(f'<polyline points="{pts}" fill="none" stroke="#2459a6" stroke-width="3"/><text x="300" y="370" text-anchor="middle">Proximity weight</text></svg>')
    (P/'validation.svg').write_text(''.join(svg),encoding='utf-8')

if __name__=='__main__':
    if len(sys.argv)!=2 or sys.argv[1] not in ('prepare','evaluate'): sys.exit('Usage: python evaluation/experiment.py prepare|evaluate')
    {'prepare':prepare,'evaluate':evaluate}[sys.argv[1]]()
