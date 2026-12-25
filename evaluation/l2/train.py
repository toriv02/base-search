import argparse
import csv
import hashlib
import importlib.metadata as packages
import json
import math
import os
import tempfile
import time
from collections import Counter
from itertools import groupby
from pathlib import Path

ROOT = Path(__file__).resolve().parent
DATA = ROOT / "work" / "features.tsv"
RUNS = ROOT / "runs"
FEATURES = """bm25_raw proximity l1_score l1_rank title_bm25 title_match exact_title
title_length document_length query_coverage tf_sum idf_coverage min_distance
first_match_position exact_phrase first_100_coverage""".split()
METRIC = "NDCG:top=10;type=Exp;hints=skip_train~false"


def read_table(path):
    with path.open(encoding="utf-8-sig", newline="") as f:
        yield from csv.DictReader(f, delimiter="\t")


def load_data():
    queries = list(read_table(ROOT / "queries.tsv"))
    splits = {r["qid"]: r["split"] for r in queries}
    if len(splits) != len(queries) or Counter(splits.values()) != {"train":210, "validation":45, "test":45}:
        raise ValueError("Unexpected query split")
    labels = {}
    for r in read_table(ROOT / "work/qrels.tsv"):
        key = r["qid"], r["docid"]
        if key in labels or splits[key[0]] != r["split"] or r["relevance"] not in {"0","1","2","3"}:
            raise ValueError(f"Invalid qrels: {key}")
        labels[key] = r["relevance"]
    data = {"train": [], "validation": []}
    seen = set()
    for qid, group in groupby(read_table(DATA), lambda r: r["qid"]):
        rows = list(group)
        if qid in seen or len(rows) != 100 or len({r["docid"] for r in rows}) != 100:
            raise ValueError(f"Invalid group: {qid}")
        seen.add(qid)
        split = splits[qid]
        selected = []
        for rank, r in enumerate(rows, 1):
            if list(r) != ["qid","docid","split","relevance",*FEATURES]:
                raise ValueError("Unexpected features.tsv schema")
            key = qid, r["docid"]
            if r["split"] != split or r["relevance"] != labels.pop(key, ""):
                raise ValueError(f"Inconsistent labels: {key}")
            x = [float(r[name]) for name in FEATURES]
            if not all(map(math.isfinite, x)) or x[3] != rank:
                raise ValueError(f"Invalid features: {key}")
            if r["relevance"] != "":
                selected.append((qid, int(r["relevance"]), x))
        if len(selected) != 30:
            raise ValueError(f"Expected 30 labels: {qid}")
        if split in data:
            data[split].extend(selected)
    if seen != set(splits) or labels:
        raise ValueError("Incomplete dataset")
    print("30,000 candidates checked. Train: 6300, validation: 1350. Test held out.")
    return data


def scores(rows, predictions):
    def dcg(values):
        return sum((2**v - 1) / math.log2(i+2) for i,v in enumerate(values[:10]))
    stats = []
    for _, group in groupby(zip(rows, predictions, strict=True), lambda pair: pair[0][0]):
        grades = [row[1] for row,_ in sorted(group, key=lambda pair: -pair[1])]
        ideal = dcg(sorted(grades, reverse=True))
        hits = [i for i,v in enumerate(grades[:10], 1) if v >= 2]
        stats.append((dcg(grades)/ideal if ideal else 0, 1/hits[0] if hits else 0, len(hits)/10))
    return {k: sum(v)/len(v) for k,v in zip(("ndcg10","mrr10","precision10"), zip(*stats))}


def save(path, value):
    tmp = path.with_suffix(".tmp")
    tmp.write_text(json.dumps(value, indent=2, allow_nan=False), encoding="utf-8")
    tmp.replace(path)


class History:
    def __init__(self, folder):
        from tensorboard.summary.writer.event_file_writer import EventFileWriter
        self.writer = EventFileWriter(str(folder), flush_secs=2)


    def __deepcopy__(self, memo):
        return self

    def emit(self, step, values):
        from tensorboard.compat.proto.event_pb2 import Event
        from tensorboard.compat.proto.summary_pb2 import Summary
        items = [Summary.Value(tag=k, simple_value=v) for k,v in values.items()]
        self.writer.add_event(Event(wall_time=time.time(), step=step, summary=Summary(value=items)))

    def after_iteration(self, info):
        values = {}
        for source, name in (("learn","train"), ("validation","validation")):
            for key, series in info.metrics.get(source, {}).items():
                metric = key.split(":")[0]
                if metric in ("NDCG","PairLogit") and len(series):
                    tag = "ndcg10" if metric == "NDCG" else "pairlogit"
                    values[f"{tag}/{name}"] = float(series[-1])
        self.emit(info.iteration, values)
        return True


def plot(folder, rows, title, ylabel):
    import matplotlib
    matplotlib.use("Agg")
    from matplotlib import pyplot as plt
    fig, ax = plt.subplots(figsize=(9,5))
    for name, values in rows.items():
        ax.plot(range(1,len(values)+1), values, label=name)
    ax.set(title=title, xlabel="Iteration", ylabel=ylabel)
    ax.grid(alpha=.2)
    ax.legend()
    fig.tight_layout()
    fig.savefig(folder / (ylabel+".png"), dpi=160)
    plt.close(fig)


def curves(folder, loss, results):
    series = {}
    for source, name in (("learn","train"), ("validation","validation")):
        for k, values in results[source].items():
            metric = k.split(":")[0]
            if metric in ("NDCG","PairLogit"):
                series[f"{metric}/{name}"] = list(values)
    with (folder/"history.csv").open("w", newline="") as f:
        out = csv.writer(f)
        out.writerow(["iteration", *series])
        for i, row in enumerate(zip(*series.values(), strict=True), 1):
            out.writerow([i, *row])
    for metric, label in (("NDCG","NDCG@10"),("PairLogit","PairLogit")):
        part = {k.split("/")[1]:v for k,v in series.items() if k.startswith(metric+"/")}
        if part:
            plot(folder, part, loss, label)


def params(config, loss, folder):
    return dict(config, loss_function=loss, task_type="CPU", eval_metric=METRIC,
                custom_metric=["PairLogit"] if loss != "PairLogit" else [],
                train_dir=str(folder/"state"), save_snapshot=True, snapshot_file="training.cbsnapshot",
                use_best_model=True, verbose=25)


def check(pools, config, losses):
    from catboost import CatBoostRanker
    from tensorboard.backend.event_processing.event_accumulator import EventAccumulator
    with tempfile.TemporaryDirectory(dir=ROOT/"work") as tmp:
        folder = Path(tmp)
        for loss in losses:
            CatBoostRanker(**params(config, loss, folder))
        history = History(folder)
        history.emit(1, {"check":1.0})
        history.writer.close()
        if EventAccumulator(tmp).Reload().Scalars("check")[0].value != 1.0:
            raise ValueError("TensorBoard event mismatch")
        plot(folder, {"check":[0,1]}, "Check", "check")
    print("OK: CatBoost pools, model constructors, TensorBoard events and PNG. No training.")


def train(data, pools, config, losses, resume):
    from catboost import CatBoostRanker
    manifest = dict(features=FEATURES, config=config, losses=losses, metric=METRIC,
                    data_sha256=hashlib.sha256(DATA.read_bytes()).hexdigest(),
                    versions={p: packages.version(p) for p in ("catboost","numpy","matplotlib","tensorboard")})
    RUNS.mkdir(exist_ok=True)
    latest = RUNS/"latest.json"
    if resume:
        if not latest.exists():
            raise SystemExit("No previous run. Use l2.cmd train")
        run = RUNS/json.loads(latest.read_text())["run"]
        if json.loads((run/"config.json").read_text()) != manifest:
            raise SystemExit("Config, package versions or data changed. Start a new run.")
    else:
        run = RUNS/time.strftime("%Y%m%d-%H%M%S")
        run.mkdir()
        save(run/"config.json", manifest)
        save(latest, {"run":run.name})
    print("Run:", run)
    val = data["validation"]
    comparison = {"L1": scores(val, [r[2][2] for r in val])}
    for loss in losses:
        folder = run/loss
        folder.mkdir(exist_ok=True)
        result = folder/"metrics.json"
        model_file = folder/"model.cbm"
        if result.exists() and model_file.exists():
            comparison[loss] = json.loads(result.read_text())
            continue
        (folder/"state").mkdir(exist_ok=True)
        model = CatBoostRanker(**params(config, loss, folder))
        history = History(folder)
        try:
            print("Training", loss)
            model.fit(pools["train"], eval_set=pools["validation"], callbacks=[history])
            model.save_model(str(model_file))
            metrics = scores(val, model.predict(pools["validation"]))
            metrics["trees"] = int(model.tree_count_)
            history.emit(model.tree_count_, {"best/"+k:v for k,v in metrics.items()})
            curves(folder, loss, model.get_evals_result())
            comparison[loss] = metrics
            save(result, metrics)
            print(loss, metrics)
        finally:
            history.writer.close()
    winner = max(losses, key=lambda k: comparison[k]["ndcg10"])
    save(run/"validation.json", {"validation":comparison, "best_model":winner+"/model.cbm"})
    print("Validation:", comparison)
    print("Best CatBoost model:", run/winner/"model.cbm")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("action", choices=["check","train"])
    parser.add_argument("--resume", action="store_true")
    args = parser.parse_args()
    data = load_data()
    from catboost import Pool
    pools = {}
    for split, rows in data.items():
        groups, labels, features = zip(*rows)
        pools[split] = Pool(list(features), label=list(labels), group_id=list(groups),
                            feature_names=FEATURES, thread_count=4)
    config = json.loads((ROOT/"train.json").read_text())
    losses = config.pop("losses")
    if args.action == "check":
        check(pools, config, losses)
    else:
        train(data, pools, config, losses, args.resume)


if __name__ == "__main__":
    try:
        main()
    except ModuleNotFoundError as error:
        raise SystemExit(f"{error}. Run l2.cmd setup.")
    except KeyboardInterrupt:
        raise SystemExit("Interrupted. Run l2.cmd train --resume.")
