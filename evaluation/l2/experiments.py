import csv
import hashlib
import json
import random
from concurrent.futures import ThreadPoolExecutor
from itertools import product
from pathlib import Path
import catboost
from catboost import CatBoostRanker, Pool
import train as t

F = t.FEATURES
SEEDS = (42, 101, 2026)
GROUPS = {name:F[i:i+4] for i,name in zip(range(0,16,4), ("L1","title","text","positions"))}
BASE = dict(depth=6, learning_rate=.05, l2_leaf_reg=3, iterations=700, early_stopping_rounds=75,
            eval_metric=t.METRIC, loss_function="YetiRank", use_best_model=True, thread_count=3,
            allow_writing_files=False, verbose=False, task_type="CPU")


def plans():
    for seed in SEEDS:
        yield "base", seed, {}, [], 100
        yield "pair", seed, {"loss_function":"PairLogit"}, [], 100
        for depth,lr,reg in product((4,5,6), (.05,.1), (3,10)):
            if (depth,lr,reg) != (6,.05,3):
                yield f"grid_{depth}_{lr}_{reg}", seed, dict(depth=depth,learning_rate=lr,l2_leaf_reg=reg), [], 100
        for pct in (20,40,60,80):
            yield f"curve_{pct}", seed, {}, [], pct
        for name,drop in GROUPS.items():
            yield "group_"+name, seed, {}, drop, 100
        for name in F:
            yield "drop_"+name, seed, {}, [name], 100


def table(path, rows):
    with path.open("w",encoding="utf-8",newline="") as f:
        writer = csv.DictWriter(f,fieldnames=list(rows[0]))
        writer.writeheader()
        writer.writerows(rows)


def pool(rows, names):
    cols = [F.index(name) for name in names]
    return Pool([[x[i] for i in cols] for _,_,x in rows], label=[r[1] for r in rows],
                group_id=[r[0] for r in rows], feature_names=names, thread_count=2)


def fit(root, data, plan):
    name,seed,changes,drop,pct = plan
    folder = root/name/str(seed)
    folder.mkdir(parents=True,exist_ok=True)
    if (folder/"result.json").exists() and (folder/"model.cbm").exists():
        return json.loads((folder/"result.json").read_text())
    queries = sorted({r[0] for r in data["train"]})
    random.Random(seed).shuffle(queries)
    ids = set(queries[:len(queries)*pct//100])
    features = [f for f in F if f not in drop]
    train = pool([r for r in data["train"] if r[0] in ids],features)
    val = pool(data["validation"],features)
    model = CatBoostRanker(**(BASE | changes), random_seed=seed)
    model.fit(train,eval_set=val)
    pred = model.predict(val,thread_count=2)
    result = dict(name=name,seed=seed,queries=len(ids),trees=model.tree_count_,
                  **t.scores(data["validation"],pred))
    model.save_model(str(folder/"model.cbm"))
    t.save(folder/"history.json",model.get_evals_result())
    t.save(folder/"result.json",result)
    return result


def main():
    data = t.load_data()
    jobs = list(plans())
    manifest = dict(version=1, features=F, settings=BASE, plans=jobs, catboost=catboost.__version__,
                    data=hashlib.sha256(t.DATA.read_bytes()).hexdigest())
    uid = hashlib.sha256(json.dumps(manifest,sort_keys=True).encode()).hexdigest()[:12]
    root = t.RUNS/("study_"+uid)
    root.mkdir(exist_ok=True)
    print(root, len(jobs), "fits",flush=True)
    t.save(root/"manifest.json",manifest)
    with ThreadPoolExecutor(max_workers=3) as executor:
        results = []
        for n, result in enumerate(executor.map(lambda job:fit(root,data,job),jobs),1):
            results.append(result)
            print(n, result["name"],result["seed"],round(result["ndcg10"],5),flush=True)
    table(root/"fits.csv",results)
    from study_report import report
    report(root, data, results)


if __name__=="__main__":
    main()
