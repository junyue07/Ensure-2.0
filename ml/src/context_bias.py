"""仅训练集的句式、用词和近邻证据诊断，所有频次均按提及去重。"""
import re
from collections import Counter, defaultdict

from context_data import by_source, lengths, position
from context_rules import (LABELS, PUBLIC, PRIVATE, UNKNOWN, PLAN, DOUBT, POSITIVE, NEGATIVE,
                           FUTURE, DOUBLE, CANCEL, classify)
from context_metrics import ratio

VOCAB = ("公开", "已公开", "已经公开", "首次", "第一次", "内部", "内部发布", "对外公开", "公布", "公示",
         "披露", "公众", "社会", "发布", "计划", "拟于", "延期", "撤回", "公告", "项目", "名称", "代号",
         "确认", "记录", "核实", "消息", "安排", "日期", "说明", "成果", "数据", "未知", "矛盾")
NEG = ("尚未", "从未", "未曾", "仍未", "还没", "没有", "否认", "并非", "并非未公开", "并非从未",
       "并未", "不详", "无法", "是否", "取消", "作废", "误传", "不公开", "未公开", "不代表")
TIME = ("此前", "目前", "已经", "迄今", "至今", "上期", "去年", "上月", "明天", "下周", "下月",
        "将", "拟", "原定", "定于", "首次", "第一次", "曾经", "届时", "今后", "过去", "尚未")
CUES = {PUBLIC: (POSITIVE, DOUBLE), PRIVATE: (NEGATIVE,), PLAN: (FUTURE,), UNKNOWN: (DOUBT,)}
MASK = "□"


def top(counter):
    return dict(sorted(counter.items(), key=lambda p: (-p[1], p[0]))[:15])


def features(items):
    """items 为 (提及, 同长度文本)；不跨越标点或掩码拼接 n-gram。"""
    grams = {2: Counter(), 3: Counter()}
    around, edge = Counter(), Counter()
    for m, text in items:
        a, b = m["target_start"], m["target_end"]
        left, right = text[:a], text[b:]
        edge.update({side + token for side, s in (("前/", left[-12:]), ("后/", right[:12]))
                     for token in re.findall(r"[\w]{2,6}", s)})
        for n, counts in grams.items():
            counts.update({word[i:i+n] for word in re.findall(r"[\w]+", text)
                           for i in range(len(word)-n+1)})
        around.update({side + token for side, s in (("前/", left[-12:]), ("后/", right[:12]))
                       for token in VOCAB + NEG + TIME if token in s})

    def counts(vocab):
        return {term: sum(term in t for _, t in items) for term in vocab}

    return dict(n=len(items), words=counts(VOCAB), negation=counts(NEG), time=counts(TIME),
                nearby_fragments=top(edge),
                bigrams=top(grams[2]), trigrams=top(grams[3]), nearby=top(around),
                first_or_first_time=sum("首次" in t or "第一次" in t for _, t in items),
                first_or_plan=sum("首次" in t or "计划" in t for _, t in items))


def distance(m, hidden):
    # 未标注决定性证据，用最近的同状态候选短语到目标边界的间隔作为代理距离。
    a, b = m["target_start"], m["target_end"]
    matches = (match for expr in CUES[m["disclosure"]] for match in expr.finditer(hidden))
    return min((max(a-hit.end(), hit.start()-b) for hit in matches
                if (hit.end() <= a or hit.start() >= b) and MASK not in hit.group()), default=None)


def shortcut(items, key):
    """仅量化分组集中度。单例不进入重复组指标，分组查表不用于预测。"""
    buckets = defaultdict(Counter)
    for m in items:
        buckets[key(m)][m["disclosure"]] += 1
    repeated = [v for v in buckets.values() if v.total() > 1]
    return dict(groups=len(buckets), repeated_groups=len(repeated),
                single_status_groups=sum(len(v) == 1 for v in repeated),
                repeated_majority_share=ratio(sum(max(v.values()) for v in repeated),
                                              sum(v.total() for v in repeated)))


def analyze(train, source, families):
    if not train or any(m["split"] != "train" for m in train):
        raise ValueError("偏差分析仅允许训练集")
    by_mode = defaultdict(list)
    skeletons, gaps = {}, defaultdict(list)
    groups = by_source(train)
    for group in groups:
        raw = group[0]["text"]
        hidden = list(raw)
        for m in group:
            a, b = m["target_start"], m["target_end"]
            hidden[a:b] = MASK * (b-a)
        hidden = "".join(hidden)
        for m in group:
            a, b = m["target_start"], m["target_end"]
            by_mode["visible"].append((m, raw))
            by_mode["hide_target"].append((m, raw[:a] + MASK*(b-a) + raw[b:]))
            by_mode["hide_all"].append((m, hidden))
            gaps[m["disclosure"]].append(distance(m, hidden))
            skeleton = raw
            for e in reversed(source[m["source_sample_id"]]["entities"]):
                tag = "TARGET" if e["start"] == a else e["type"]
                skeleton = skeleton[:e["start"]] + f"<{tag}>" + skeleton[e["end"]:]
            skeletons[m["mention_id"]] = skeleton

    def profile(items):
        return {s: features([(m, t) for m, t in items if m["disclosure"] == s]) for s in LABELS}

    profiles = {}
    for name, items in by_mode.items():
        profiles[name] = {"all": profile(items)}
        for batch in ("batch-01", "batch-02"):
            profiles[name][batch] = profile([(m, t) for m, t in items if m["batch"] == batch])
        profiles[name]["single"] = profile([(m, t) for m, t in items
                                             if len([e for e in source[m["source_sample_id"]]["entities"]
                                                     if e["type"] == "PROJECT"]) == 1])
    nearest = {}
    for s, values in gaps.items():
        matched = [x for x in values if x is not None]
        nearest[s] = dict(**lengths(matched), missing=len(values)-len(matched),
                          beyond20=sum(x > 20 for x in matched))
    templates = {}
    for s in LABELS:
        subset = [m for m in train if m["disclosure"] == s]
        skeleton = Counter(skeletons[m["mention_id"]] for m in subset)
        family = Counter((m["batch"], families[m["source_sample_id"]]) for m in subset)
        templates[s] = dict(mentions=len(subset), skeletons=len(skeleton), largest=max(skeleton.values()),
                            families=len(family), largest_family=max(family.values()))
    conflicts = Counter()
    for group in groups:
        text = group[0]["text"]
        flags = (bool(POSITIVE.search(text)), bool(NEGATIVE.search(text)), bool(FUTURE.search(text)))
        conflicts["multiple_cue_types"] += sum(flags) > 1
        conflicts["opposing_cues"] += flags[0] and flags[1]
        conflicts["future_with_cancellation"] += flags[2] and bool(CANCEL.search(text))
        conflicts["different_labels"] += len({m["disclosure"] for m in group}) > 1
    internal = {}
    for word in ("内部", "内部发布", "对外公开", "并非未公开"):
        hits = [(m, t) for m, t in by_mode["hide_all"] if word in t]
        internal[word] = dict(mentions=len(hits), truth=Counter(m["disclosure"] for m, _ in hits),
                              full_sentence_as_public=sum(classify(m["text"]) == PUBLIC for m, _ in hits))
    return dict(profiles=profiles, nearest_cue=nearest, templates=templates, conflicts=conflicts,
                cues=internal, plan_in_target=Counter(m["disclosure"] for m in train
                                                     if "计划" in m["target_surface"]),
                concentration=dict(name=shortcut(train, lambda m: m["target_surface"]),
                                   position=shortcut(train, position),
                                   skeleton=shortcut(train, lambda m: skeletons[m["mention_id"]]),
                                   family=shortcut(train, lambda m: (m["batch"], families[m["source_sample_id"]]))))
