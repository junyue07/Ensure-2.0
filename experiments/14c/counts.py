"""独立的 HTTPS 可见性分母。按提及统计，另算涉及的原始文本数。"""
from collections import Counter
from delivery import category
from plan import require

KEYS = ("masked","partial","full","normal","fallback","missing","unknown")


def ratio(n,d):
    return f"{n}/{d}" if d else "不适用"


def outcome(field, entity, detail):
    state = category(field,entity)
    if state!="hidden":
        return state
    if not detail or detail["action"]!="HIDE":
        return "unknown"
    return "normal" if detail["cause"] in ("STRICT","EMPTY","FIELD_HIDDEN","POLICY","DENIED") else "fallback"


def totals(items):
    counts = Counter(row["result"] for row in items)
    require(not counts.keys()-set(KEYS),"意外分类")
    visible = [r for r in items if r["result"] in ("partial","full")]
    valid = [r for r in items if r["result"] not in ("missing","unknown")]
    return dict(plan=len(items),valid=len(valid),visible=len(visible),
                exposed_texts=len({r["rid"] for r in visible}), texts=len({r["rid"] for r in valid}),
                **{k:counts[k] for k in KEYS})


def unique(requests, stage):
    result = {}
    for req in requests:
        if req["tag"]==stage:
            for rid, obs in req["fields"].items():
                require(rid not in result,"重复资源")
                result[rid] = req,obs
    return result
