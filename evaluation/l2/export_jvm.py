import hashlib
import io
import json
import struct
import tempfile
from pathlib import Path
from catboost import CatBoostRanker
from extra import ROOT, MODEL
from train import FEATURES

SOURCE_SHA = "5e9b754b687f04474f6968f01747199b4d5937c17875cf15673a3ab9862c5c15"


def export(source=MODEL):
    if hashlib.sha256(source.read_bytes()).hexdigest() != SOURCE_SHA:
        raise ValueError("Expected the frozen seed 42 CBM")
    model = CatBoostRanker().load_model(str(source))
    if model.feature_names_ != FEATURES or model.tree_count_ != 399 or model.get_scale_and_bias() != (1., 0.):
        raise ValueError("Unexpected model")
    with tempfile.TemporaryDirectory() as tmp:
        path = Path(tmp)/"model.json"
        model.save_model(str(path), format="json")
        trees = json.loads(path.read_text(encoding="utf8"))["oblivious_trees"]
    out = io.BytesIO()
    out.write(b"L2V1")
    out.write(struct.pack(">II", len(FEATURES), len(trees)))
    for name in FEATURES:
        out.write(struct.pack(">H", len(name)) + name.encode("ascii"))
    for tree in trees:
        splits = tree["splits"] or []
        leaves = tree["leaf_values"]
        if len(leaves) != 1 << len(splits) or len(splits) > 6:
            raise ValueError("Unsupported tree")
        out.write(bytes([len(splits)]))
        for split in splits:
            if split["split_type"] != "FloatFeature":
                raise ValueError("Only numeric splits are supported")
            out.write(struct.pack(">Bf", split["float_feature_index"], split["border"]))
        out.write(struct.pack(f">{len(leaves)}d", *leaves))
    dest = ROOT.parents[1]/"src/main/resources/ranking/yetirank.cbtrees"
    dest.parent.mkdir(parents=True, exist_ok=True)
    payload = out.getvalue()
    dest.write_bytes(payload)
    print(dest, len(payload), hashlib.sha256(payload).hexdigest())


if __name__ == "__main__":
    export()
