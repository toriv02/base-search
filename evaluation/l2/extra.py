import argparse
import csv
import hashlib
import json
import random
from collections import defaultdict

import label

ROOT = label.ROOT
WORK = ROOT/'work'
OUT = WORK/'extra'
SOURCE = ROOT/'research/missing_validation.csv'
MODEL = ROOT/'runs/study_26dc36cab5bf/grid_6_0.1_10/42/model.cbm'


def key(r):
    return r['qid'], r['docid']


def targets():
    with SOURCE.open(encoding='utf-8-sig', newline='') as f:
        rows = list(csv.DictReader(f))
    pairs = {key(r): (float(r['l1_rank']), int(r['l2_rank'])) for r in rows}
    if len(rows) != 138 or len(pairs) != 138 or len({q for q,_ in pairs}) != 44:
        raise ValueError('Unexpected supplemental list')
    return pairs


def validate(pool, split='validation', expected=None):
    original = [r for r in label.rows(WORK/'qrels.tsv') if r['split']==split]
    known = set(map(key, original))
    if expected is None:
        if split == 'test':
            info = json.loads((WORK/'extra_test/manifest.json').read_text(encoding='utf-8'))
            if info['model_sha256'] != hashlib.sha256(MODEL.read_bytes()).hexdigest():
                raise ValueError('Frozen model changed')
            expected = set(map(key, info['missing']))
        else:
            expected = set(targets())
    if len(original) != 1350 or len(known) != 1350 or known & expected:
        raise ValueError('Original judgments changed')
    if len(pool) != len(expected) or set(map(key, pool)) != expected:
        raise ValueError('Supplement does not match missing top-10 pairs')
    if any(d['split'] != split or not d['text'].strip() for d in pool):
        raise ValueError('Invalid split or empty text')
    first = '_'.join(key(original[0]))
    entry = json.loads((WORK/'audit'/(first+'.json')).read_text(encoding='utf-8'))
    if entry['model'] != label.MODEL:
        raise ValueError('Unexpected original judge')
    return original, entry['digest']


def prepare(split='validation'):
    from catboost import CatBoostRanker
    import train
    manifest = json.loads((ROOT/'research/manifest.json').read_text())
    if hashlib.sha256(train.DATA.read_bytes()).hexdigest() != manifest['data']:
        raise ValueError('Features differ from the research run')
    model = CatBoostRanker().load_model(str(MODEL))
    if model.feature_names_ != train.FEATURES or model.tree_count_ != 399:
        raise ValueError('Wrong model schema')
    queries = {r['qid']:r for r in label.rows(ROOT/'queries.tsv') if r['split']==split}
    groups = defaultdict(list)
    for r in train.read_table(train.DATA):
        if r['split']==split:
            groups[r['qid']].append(r)
    if len(queries) != 45 or groups.keys() != queries.keys():
        raise ValueError('Unexpected query groups')
    missing = {}
    for qid, rows in groups.items():
        if (len(rows) != 100 or len(set(map(key,rows))) != 100
                or any(float(r['l1_rank']) != i for i,r in enumerate(rows,1))
                or any(not r['relevance'] for r in rows[:10])):
            raise ValueError(qid)
        pred = model.predict([[float(r[k]) for k in train.FEATURES] for r in rows], thread_count=2)
        for rank, i in enumerate(sorted(range(100),key=lambda j:-pred[j])[:10],1):
            if not rows[i]['relevance']:
                missing[key(rows[i])] = (float(rows[i]['l1_rank']),rank)
    if split == 'validation' and missing != targets():
        raise ValueError('Top-10 mismatch')
    pool = []
    with (label.INDEX/'documents.bin.idx').open('rb') as idx, (label.INDEX/'documents.bin').open('rb') as docs:
        for qid, docid in sorted(missing):
            q = queries[qid]
            ext,title,body,lang = label.article(idx,docs,docid)
            pool.append(dict(**q,docid=docid,title=title,external=ext,lang=lang,
                             text=label.passages(body,q['query'])))
    random.Random(42).shuffle(pool)
    validate(pool,split,set(missing))
    out = OUT if split == 'validation' else WORK/'extra_test'
    out.mkdir(exist_ok=True)
    path = out/'pool.jsonl'
    content = ''.join(json.dumps(d,ensure_ascii=False)+'\n' for d in pool)
    if path.exists():
        if path.read_text(encoding='utf-8') != content:
            raise ValueError('Existing supplement differs. Preserve the previous queue.')
    if split == 'test':
        info = dict(model_sha256=hashlib.sha256(MODEL.read_bytes()).hexdigest(),
                    features_sha256=manifest['data'], trees=model.tree_count_,
                    missing=[dict(qid=q,docid=d,l1_rank=a,l2_rank=b) for (q,d),(a,b) in missing.items()])
        meta = out/'manifest.json'
        if meta.exists() and json.loads(meta.read_text()) != info:
            raise ValueError('Frozen test manifest changed')
        if not meta.exists():
            label.atomic(meta,json.dumps(info,indent=2))
    if not path.exists():
        label.atomic(path,content)
    print('Verified 45',split,'queries. Ready:',len(pool),'pairs for',len({q for q,_ in missing}),'queries.')


if __name__=='__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--split', choices=['validation','test'], default='validation')
    prepare(parser.parse_args().split)
