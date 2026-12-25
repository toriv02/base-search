import argparse
import hashlib
import json
from collections import defaultdict
import math
import numpy as np
from catboost import CatBoostRanker
import extra
import label
import train

METRICS = ('ndcg10', 'mrr10', 'precision10', 'map10')


def judgments(path, split):
    rows = label.rows(path)
    result = {extra.key(r): int(r['relevance']) for r in rows}
    if (len(result) != len(rows) or any(r['split'] != split for r in rows)
            or not set(result.values()) <= set(range(4))):
        raise ValueError(f'Invalid labels in {path}')
    return result


def metrics(top, known):
    def dcg(grades):
        return sum((2**g-1)/math.log2(i+2) for i,g in enumerate(grades[:10]))
    ideal = dcg(sorted(known, reverse=True))
    hits = [i for i,g in enumerate(top, 1) if g >= 2]
    total = min(10, sum(g >= 2 for g in known))
    return (dcg(top)/ideal if ideal else 0, 1/hits[0] if hits else 0, len(hits)/10,
            sum(n/i for n,i in enumerate(hits,1))/total if total else 0)


def chart(path, result, diff):
    import matplotlib
    matplotlib.use('Agg')
    import matplotlib.pyplot as plt
    fig,(ax,changes)=plt.subplots(1,2,figsize=(12,4.5),layout='constrained')
    for name,offset,color in [('L1',-.19,'#536e88'),('L2',.19,'#087868')]:
        bars=ax.bar(np.arange(4)+offset,[result[name][m] for m in METRICS],.37,
                    label=name,color=color)
        ax.bar_label(bars,fmt='%.3f',padding=3,fontsize=9)
    ax.set_xticks(range(4),['nDCG@10','MRR@10','P@10','MAP@10'])
    ax.set_ylim(0,1)
    ax.set_title('Качество первой десятки')
    ax.legend(ncol=2,loc='upper left')
    values=np.sort(diff)
    changes.bar(np.arange(len(values)),values,color=np.where(values<0,'#c4523b','#087868'))
    changes.axhline(0,color='#334455',lw=.8)
    changes.set(title='Изменение nDCG@10 по запросам',xticks=[],
                xlabel='Каждый столбец соответствует одному запросу')
    for axis in (ax,changes):
        axis.spines[['top','right']].set_visible(False)
        axis.set_axisbelow(True)
        axis.grid(axis='y',alpha=.2)
    fig.suptitle('Тестовая выборка   /   45 запросов   /   100 кандидатов на запрос',fontweight='bold')
    fig.savefig(path,dpi=160)
    plt.close(fig)


def main(split):
    folder = extra.OUT if split == 'validation' else extra.WORK/'extra_test'
    if split == 'test':
        info = json.loads((folder/'manifest.json').read_text())
        if (hashlib.sha256(extra.MODEL.read_bytes()).hexdigest() != info['model_sha256']
                or hashlib.sha256(train.DATA.read_bytes()).hexdigest() != info['features_sha256']):
            raise ValueError('Frozen model or features changed')
        targets = {extra.key(r):(r['l1_rank'],r['l2_rank']) for r in info['missing']}
        if len(targets)!=127 or info['trees']!=399:
            raise ValueError('Unexpected test manifest')
    else:
        targets = extra.targets()
    grades = judgments(folder/(split+'.tsv'),split)
    new = judgments(folder/'qrels.tsv',split)
    old = {extra.key(r): int(r['relevance']) for r in label.rows(extra.WORK/'qrels.tsv')
           if r['split']==split}
    if len(old)!=1350 or len(grades)!=1350+len(targets) or grades != old | new or set(new)!=set(targets):
        raise ValueError('Merged labels do not match original and supplemental judgments')
    queries = {r['qid']:r['query'] for r in label.rows(extra.ROOT/'queries.tsv') if r['split']==split}
    model = CatBoostRanker().load_model(str(extra.MODEL))
    if model.feature_names_ != train.FEATURES or model.tree_count_!=399:
        raise ValueError('Feature schema mismatch')
    groups = defaultdict(list)
    for r in train.read_table(train.DATA):
        if r['split']==split:
            groups[r['qid']].append(r)
    if len(groups)!=45 or groups.keys()!=queries.keys():
        raise ValueError('Expected 45 queries')
    records, covered, promoted = [], set(), {}
    for qid,rows in groups.items():
        keys = [extra.key(r) for r in rows]
        if len(set(keys))!=100 or [float(r['l1_rank']) for r in rows]!=list(range(1,101)):
            raise ValueError(qid)
        known = [grades[k] for k in keys if k in grades]
        covered.update(k for k in keys if k in grades)
        pred = model.predict([[float(r[f]) for f in train.FEATURES] for r in rows],thread_count=2)
        order = sorted(range(100),key=lambda i:-pred[i])
        record = dict(qid=qid,query=queries[qid],judged=len(known))
        for name,indices in [('L1',range(10)),('L2',order[:10])]:
            top = [keys[i] for i in indices]
            if name=='L2':
                promoted.update({keys[i]:(i+1,rank) for rank,i in enumerate(indices,1) if keys[i] not in old})
            elif not set(top)<=old.keys():
                raise ValueError('Missing L1 labels')
            values = metrics([grades[k] for k in top],known)
            record.update({name+'_'+m:v for m,v in zip(METRICS,values)})
        record['delta'] = record['L2_ndcg10']-record['L1_ndcg10']
        records.append(record)
    if promoted!=targets or covered!=set(grades):
        raise ValueError('Candidate pool or top ten changed')
    result = {name:{m:float(np.mean([r[name+'_'+m] for r in records])) for m in METRICS}
              for name in ('L1','L2')}
    diff = np.array([r['delta'] for r in records])
    draws = np.random.default_rng(42).choice(diff,(10000,len(diff))).mean(axis=1)
    result.update(model=extra.MODEL.relative_to(extra.ROOT).as_posix(),judged=len(grades),
                  queries=len(records),wins=int(sum(diff>1e-10)),losses=int(sum(diff< -1e-10)),
                  ties=int(sum(abs(diff)<=1e-10)),delta_ci95=np.quantile(draws,[.025,.975]).tolist())
    out = extra.ROOT/'research'
    label.table(out/(split+'_top100.tsv'),' '.join(records[0]),records)
    train.save(out/(split+'_top100.json'),result)
    if split=='test':
        chart(out/'test_top100.png',result,diff)
    print(result)
    ordered = sorted(records,key=lambda r:r['delta'])
    for r in ordered[:3]+ordered[-3:]:
        print(r['query'], round(r['L1_ndcg10'],4),round(r['L2_ndcg10'],4))


if __name__=='__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--split',choices=['validation','test'],default='validation')
    main(parser.parse_args().split)
