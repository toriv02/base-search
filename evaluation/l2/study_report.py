from collections import defaultdict
import json
import numpy as np
from catboost import CatBoostRanker
from experiments import F, SEEDS, GROUPS, table, pool, t
import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt


def load(root, name, seed):
    return CatBoostRanker().load_model(str(root/name/str(seed)/"model.cbm"))


def ndcg(grades, scores):
    order = np.argsort(-scores, axis=1, kind="stable")[:,:10]
    discounts = 1 / np.log2(np.arange(2,12))
    gains = 2.**grades-1
    ideal = np.sort(gains,axis=1)[:,::-1][:,:10] @ discounts
    return (np.take_along_axis(gains, order, axis=1) @ discounts) / np.where(ideal>0,ideal,1)


def explain(root, rows, groups):
    x = np.array([r[2] for r in rows])
    y = np.array([r[1] for r in rows]).reshape(-1,30)
    val = pool(rows,F)
    permutations, shap, importance = [], [], []
    rng = np.random.default_rng(42)
    repeats = 20
    indices = rng.random((repeats,len(y),30)).argsort(axis=2) + np.arange(len(y))[None,:,None]*30
    batch = np.tile(x,(repeats,1))
    for seed in SEEDS:
        m = load(root,"base",seed)
        raw = m.predict(x,thread_count=4)
        ref = ndcg(y,raw.reshape(-1,30)).mean()
        assert abs(ref-groups["base"][seed]["ndcg10"]) < 1e-8
        importance.append(m.get_feature_importance(val,type="LossFunctionChange",thread_count=4))
        phi = m.get_feature_importance(val,type="ShapValues",thread_count=4)
        np.testing.assert_allclose(phi.sum(axis=1),raw,atol=1e-6)
        shap.append(abs(phi[:,:-1]).mean(axis=0))
        deltas = []
        for j in range(len(F)):
            batch[:,j] = x[indices.ravel(),j]
            pred = m.predict(batch,thread_count=4).reshape(repeats,-1,30)
            deltas.append([ref-ndcg(y,p).mean() for p in pred])
            batch[:,j] = np.tile(x[:,j],repeats)
        permutations.append(deltas)
    out = []
    for i,name in enumerate(F):
        diffs = [groups["base"][s]["ndcg10"]-groups["drop_"+name][s]["ndcg10"] for s in SEEDS]
        perm = np.array(permutations)[:,i,:]
        out.append(dict(feature=name, ablation=np.mean(diffs),positive_seeds=sum(v>0 for v in diffs),
                        permutation=perm.mean(),perm_sd=perm.std(),mean_abs_shap=np.mean(shap,axis=0)[i],
                        loss_change=np.mean(importance,axis=0)[i]))
    table(root/"features.csv",out)
    return out


def compare(root, val, winner):
    x = np.array([r[2] for r in val])
    y = np.array([r[1] for r in val]).reshape(-1,30)
    ids = [r[0] for r in val[::30]]
    names = {r["qid"]: r["query"] for r in t.read_table(t.ROOT/"queries.tsv")}
    scores = {"L1":ndcg(y,x[:,2].reshape(-1,30))}
    for name in dict.fromkeys(("pair","base",winner)):
        scores[name] = np.mean([ndcg(y,load(root,name,s).predict(x,thread_count=3).reshape(-1,30))
                                for s in SEEDS],axis=0)
    delta = scores[winner]-scores["L1"]
    table(root/"queries.csv",[dict(qid=q,query=names[q],**{k:v[i] for k,v in scores.items()},
                                   delta=delta[i]) for i,q in enumerate(ids)])
    draws = np.random.default_rng(42).integers(0,len(ids),size=(10000,len(ids)))
    stats = {}
    for ref in ("L1","base","pair"):
        diff = scores[winner]-scores[ref]
        ci = np.quantile(diff[draws].mean(axis=1),[.025,.975])
        stats[ref] = dict(delta=float(diff.mean()),interval=ci.tolist(),
                          wins=int((diff>1e-10).sum()),losses=int((diff< -1e-10).sum()))
    model = load(root,winner,42)
    candidates = defaultdict(list)
    for r in t.read_table(t.DATA):
        if r["split"]=="validation":
            candidates[r["qid"]].append(r)
    missing = []
    for q in ids:
        rows = candidates[q]
        pred = model.predict([[float(r[k]) for k in F] for r in rows],thread_count=2)
        for rank,j in enumerate(np.argsort(-pred,kind="stable")[:10],1):
            if not rows[j]["relevance"]:
                missing.append(dict(qid=q,docid=rows[j]["docid"],l1_rank=rows[j]["l1_rank"],l2_rank=rank))
    if missing:
        table(root/"missing_validation.csv",missing)
    stats["missing"] = len(missing)
    stats["affected_queries"] = len({r["qid"] for r in missing})
    return stats


def charts(root, summary, importance, baseline, winner):
    plt.rcParams.update({"font.size":10,"axes.spines.top":False,"axes.spines.right":False,
                         "axes.edgecolor":"#b3c0cf","text.color":"#182e46","axes.titleweight":"bold"})
    def bars(ax, names, values, title):
        y = np.arange(len(values))
        ax.barh(y,values,color=["#167c75" if v>0 else "#c35b42" for v in values])
        ax.set_yticks(y,names)
        ax.axvline(0,color="#244568",lw=.8)
        ax.set_title(title,loc="left",pad=12)
        ax.grid(axis="x",alpha=.15)
        ax.set_axisbelow(True)
        ax.margins(x=.12)
    for file, keys, titles in [
        ("ablation",["ablation","permutation"],["Убрали признак и переобучили","Перемешали внутри запроса"]),
        ("importance",["mean_abs_shap","loss_change"],["Средний модуль SHAP","CatBoost · LossFunctionChange"])]:
        fig, axes = plt.subplots(1,2,figsize=(13,6.5),layout="constrained")
        for ax,key,title in zip(axes,keys,titles):
            rows = sorted(importance,key=lambda r:r[key])
            bars(ax,[r["feature"] for r in rows],[r[key] for r in rows],title)
            ax.set_xlabel("Падение nDCG@10" if file=="ablation" else key)
        fig.suptitle("YetiRank   /   45 запросов валидации   /   среднее по трём запускам")
        fig.savefig(root/(file+".png"),dpi=165)
        plt.close(fig)
    fig, axes = plt.subplots(2,2,figsize=(12,8),layout="constrained")
    ax = axes[0,0]
    names = ["pair","base",winner]
    v = [baseline["ndcg10"]]+[summary[n]["ndcg10"] for n in names]
    ax.bar(["L1","PairLogit","YetiRank","Подбор"],v,color=["#91acc1","#52799c","#29557b","#167c75"])
    for i,y in enumerate(v):
        ax.text(i,y+.014,f"{y:.4f}",ha="center")
    ax.set_ylim(0,.8)
    ax.set_title("Качество на валидации · nDCG@10")
    ax = axes[0,1]
    group_delta = [summary["base"]["ndcg10"]-summary["group_"+g]["ndcg10"] for g in GROUPS]
    bars(ax,["L1","Заголовок","Текст","Позиции"],group_delta,"Падение nDCG@10 без группы")
    ax = axes[1,0]
    runs = [summary[f"curve_{p}"] for p in (20,40,60,80)]+[summary["base"]]
    ax.errorbar([42,84,126,168,210],[r["ndcg10"] for r in runs],
                yerr=[r["sd"] for r in runs],fmt="o-",capsize=4,color="#167c75")
    ax.set(xticks=[42,84,126,168,210],xlabel="Обучающих запросов",ylabel="nDCG@10")
    ax.set_title("Размер выборки · среднее ± стандартное отклонение")
    ax.grid(alpha=.2)
    ax = axes[1,1]
    grid = sorted([k for k in summary if k.startswith("grid_")]+["base"],key=lambda k:summary[k]["ndcg10"])
    ax.scatter([summary[k]["ndcg10"] for k in grid], range(len(grid)),color="#167c75")
    ax.set_yticks(range(len(grid)),[k.replace("grid_","").replace("_"," / ") for k in grid],fontsize=8)
    ax.set_title("Глубина / шаг / L2-регуляризация")
    ax.set_xlabel("nDCG@10")
    ax.grid(axis="x",alpha=.2)
    fig.savefig(root/"validation.png",dpi=160)
    plt.close(fig)


def report(root,data,results):
    groups = defaultdict(dict)
    for r in results:
        groups[r["name"]][r["seed"]] = r
    summary = {}
    for name,byseed in groups.items():
        assert set(byseed)==set(SEEDS)
        avg = {k:float(np.mean([r[k] for r in byseed.values()])) for k in ("ndcg10","mrr10","precision10")}
        summary[name] = dict(name=name,**avg,sd=float(np.std([r["ndcg10"] for r in byseed.values()],ddof=1)))
    table(root/"summary.csv",list(summary.values()))
    val = data["validation"]
    baseline = t.scores(val,[r[2][2] for r in val])
    winner = max((k for k in groups if k=="base" or k.startswith("grid_")),key=lambda k:summary[k]["ndcg10"])
    print("Best mean YetiRank",winner,summary[winner])
    importance = explain(root,val,groups)
    comparison = compare(root,val,winner)
    t.save(root/"comparison.json",dict(baseline=baseline,winner=winner,paired=comparison))
    charts(root,summary,importance,baseline,winner)
    for name in dict.fromkeys(["base","pair",winner]):
        for seed in SEEDS:
            folder = root/name/str(seed)
            history = json.loads((folder/"history.json").read_text())
            log = t.History(folder)
            try:
                for i in range(len(next(iter(history["validation"].values())))):
                    log.emit(i+1,{split+"/"+k:v[i] for split,metrics in history.items() for k,v in metrics.items()})
            finally:
                log.writer.close()
    print("Study complete",root)
