"""08D 分组与切分。所有约束先求闭包，分配过程不读取人工复核状态。"""
from collections import Counter, defaultdict
from dataclasses import dataclass
from random import Random

from checks import check_row, normalize, pattern, require

ALGORITHM = "08D-components-v1"
RELATIONS = ("source", "family", "contrast", "rewrite", "project_id", "project_name",
             "raw_text", "normalized_text", "template")


@dataclass(frozen=True)
class Sample:
    batch: str
    row: dict
    meta: dict
    status: str

    @property
    def uid(self):
        return self.row["id"]


def relations(item):
    """局部编号按批次限定。正文、模板骨架、项目名和全局样本引用不受此限制。"""
    row, meta = item.row, item.meta
    for label, field in (("source", "source_id"), ("family", "family"), ("contrast", "contrast")):
        yield label, (item.batch, meta[field])
    yield "rewrite", item.uid
    if meta["rewrite_of"]:
        yield "rewrite", meta["rewrite_of"]
    for name, local_id in meta["project_ids"].items():
        yield "project_id", (item.batch, local_id)
        yield "project_name", normalize(name)
    yield "raw_text", row["text"]
    yield "normalized_text", normalize(row["text"])
    yield "template", pattern(row)


def components(samples):
    """用最小样本 ID 标识连通分量，同时保留每类关联的共享键数量用于诊断。"""
    parent = {s.uid: s.uid for s in samples}
    require(len(parent) == len(samples), "候选 ID 重复")

    def root(uid):
        while parent[uid] != uid:
            parent[uid] = parent[parent[uid]]
            uid = parent[uid]
        return uid

    first, shared = {}, set()
    for s in samples:
        check_row(s.row)
        require(s.uid == s.meta["id"] and s.row["group"] == s.meta["source_id"], "元数据不对应")
        require(s.meta["rewrite_of"] is None or s.meta["rewrite_of"] in parent, "改写指向未知样本")
        names = {e["surface"] for e in s.row["entities"] if e["type"] == "PROJECT"}
        require(names == set(s.meta["project_ids"]), "项目与标注不一致")
        for key in relations(s):
            other = first.setdefault(key, s.uid)
            if other != s.uid:
                shared.add(key)
                a, b = root(other), root(s.uid)
                parent[max(a, b)] = min(a, b)

    groups = defaultdict(list)
    for uid in sorted(parent):
        groups[root(uid)].append(uid)
    reasons = defaultdict(Counter)
    for key in sorted(shared):
        reasons[root(first[key])][key[0]] += 1
    return dict(groups), {k: dict(reasons[k]) for k in groups}


def features(item):
    yield "samples"
    yield item.batch
    yield item.meta["category"]
    yield item.batch + "/" + item.meta["category"]
    for e in item.row["entities"]:
        yield e["type"]
        if e["type"] == "PROJECT":
            yield e["disclosure"]


def plan(samples, seed):
    groups, reasons = components(samples)
    index = {s.uid: s for s in samples}
    vectors = {g: Counter(key for uid in ids for key in features(index[uid])) for g, ids in groups.items()}
    total = sum(vectors.values(), Counter())
    order = sorted(groups)
    rng = Random(seed)
    rng.shuffle(order)
    n = len(samples)

    # 子集和保留每种可达样本数的一种完整分组组合。无可行解时严禁拆组。
    reachable = {0: ()}
    for g in order:
        for size, chosen in list(reachable.items()):
            reachable.setdefault(size + len(groups[g]), chosen + (g,))
    feasible = [size for size in reachable if 0 < size < n and 15 * n <= 100 * size <= 25 * n]
    if not feasible:
        largest = sorted(groups, key=lambda g: -len(groups[g]))[:3]
        details = [(g, len(groups[g]), reasons[g]) for g in largest]
        nearest = sorted(reachable, key=lambda size: abs(5 * size - n))[:5]
        raise ValueError(f"无法在开发集占比 15% 至 25% 内切分。共 {n} 条，{len(groups)} 组，"
                         f"最接近目标的可达条数 {nearest}，最大组、规模和关联原因 {details}")

    # 完整组为最小单位，最小化相对 20% 目标的加权平方误差，优先总量、来源与类别。
    weights = {key: 1 for key in sorted(total)}
    weights["samples"] = 12
    for s in samples:
        weights[s.batch] = weights[s.meta["category"]] = 3

    def score(counts):
        return sum(w * ((5 * counts[key] - total[key]) / total[key]) ** 2 for key, w in weights.items())

    best = min((reachable[size] for size in feasible),
               key=lambda selected: score(sum((vectors[g] for g in selected), Counter())))
    loss = score(sum((vectors[g] for g in best), Counter()))
    for _ in range(512):
        rng.shuffle(order)
        counts = Counter()
        for i, g in enumerate(order):
            counts.update(vectors[g])
            if counts["samples"] > max(feasible):
                break
            if counts["samples"] in feasible and (value := score(counts)) < loss:
                loss, best = value, tuple(order[:i + 1])

    # 保留可行性，尝试用一个整组替换另一个整组以进一步平衡分布。
    chosen = set(best)
    while True:
        counts = sum((vectors[g] for g in sorted(chosen)), Counter())
        improved = None
        for old in sorted(chosen):
            for new in sorted(set(groups) - chosen):
                trial = counts - vectors[old] + vectors[new]
                if trial["samples"] in feasible and (value := score(trial)) < loss:
                    loss, improved = value, (old, new)
        if improved is None:
            break
        old, new = improved
        chosen.remove(old)
        chosen.add(new)

    assignments = {uid: dict(batch=index[uid].batch, group=g, split="dev" if g in chosen else "train")
                   for g, ids in groups.items() for uid in ids}
    return assignments, reasons


def audit(samples, assignments):
    """在隔离 revise 前检查全部边，不能因中间节点隔离而漏掉间接关联。"""
    sides = {name: defaultdict(set) for name in ("train", "dev")}
    require(set(assignments) == {s.uid for s in samples}, "分配结果未覆盖候选")
    for s in samples:
        entry = assignments[s.uid]
        require(entry["batch"] == s.batch and entry["split"] in sides, "批次或集合不符")
        table = sides[entry["split"]]
        table["component"].add(entry["group"])
        for kind, key in relations(s):
            table[kind].add(key)
    overlaps = {key: len(sides["train"][key] & sides["dev"][key]) for key in (*RELATIONS, "component")}
    require(not any(overlaps.values()), f"存在跨集合关联 {overlaps}")
    return overlaps
