"""只以首次交付及原文位图计算成对结果。复用 14C 计分，再独立按码点计数。"""
from collections import Counter
from freeze import HOME, BASE, read, lines, require, sha, SEALED
from plan import OLD, mapping
import score
from counts import unique, totals

FIRST = HOME/"first"
AUDIT = HOME/"lab/status/education/audit"


def compare_field(field, ref, text):
    # 只要可见位置因对齐方式不同，就不能把该提及归入成功遮蔽。
    mask = (1 << len(text))-1
    for e in ref["entities"]:
        mask &= ~((1<<e["end"])-(1<<e["start"]))
    sizes = {(m & mask).bit_count() for m in field["masks"]}
    visible = next(iter(sizes)) if len(sizes)==1 else (0 if field["kind"]=="hidden" else None)
    return mask.bit_count(), visible


def distinct(field,e):
    bits = (1<<e["end"])-(1<<e["start"])
    return len({m & bits for m in field["masks"]})<=1


def paired(tag, pages, by_id, audit, offline, inputs, gold, baseline):
    index = unique(pages,tag)
    require(index.keys()==by_id.keys() and len(index)==60,"资源覆盖或唯一性异常")
    items = []
    for key,ref in by_id.items():
        req,obs = index[key]
        uid = ref["id"]
        require(baseline[tag,key]["id"]==uid==inputs[key]["id"],"映射不一致")
        row = score.field_record(tag,key,req,obs,ref,audit,offline[uid],gold[uid])
        row["chars"],row["readable"] = compare_field(obs,ref,inputs[key]["text"])
        for e in row["entities"]:
            if not distinct(obs,e):
                e["result"]="unknown"
        row["transition"] = baseline[tag,key]["kind"] in ("normal","fallback") and row["kind"] in ("original","changed")
        row["exposed"] = any(e["type"]=="PROJECT" and e["target"]=="protect"
                             and e["result"] in ("partial","full") for e in row["entities"])
        items.append(row)
    data = score.summarize(items)
    data.update(changed=sum(r["transition"] for r in items),
                cost=sum(r["transition"] and r["exposed"] for r in items),
                readable=sum(r["readable"] or 0 for r in items),
                measured=sum(r["chars"] for r in items if r["readable"] is not None),
                nonentity=sum(r["chars"] for r in items))
    recount(tag,pages,audit,by_id,data,inputs)
    return data,items


def recount(tag,pages,audit,expected,data,inputs):
    found = {"protect":[], "keep":[]}
    known = visible = 0
    for page in pages:
        if page["tag"]!=tag:
            continue
        for key,field in page["fields"].items():
            es = expected[key]["entities"]
            non = set(range(len(inputs[key]["text"])))
            for e in es:
                span = set(range(e["start"],e["end"]))
                non -= span
                if e["type"]!="PROJECT":
                    continue
                kind = field["kind"]
                if kind=="hidden":
                    row = audit.get(page["request"],{})
                    detail = next((v for v in row.get("details",[]) if v["ordinal"]==field["ordinal"]),None)
                    if not detail or detail["action"]!="HIDE":
                        kind="unknown"
                    else:
                        kind="fallback" if detail["cause"] not in ("STRICT","POLICY","EMPTY","DENIED","FIELD_HIDDEN") else "normal"
                elif field["masks"]:
                    choices = {frozenset(i for i in span if (m>>i)&1) for m in field["masks"]}
                    value = next(iter(choices))
                    kind = "unknown" if len(choices)!=1 else "masked" if not value else "full" if value==span else "partial"
                found[e[tag]].append(dict(result=kind,rid=key))
            chars = {sum((m>>i)&1 for i in non) for m in field["masks"]}
            if len(chars)==1 or field["kind"]=="hidden":
                known+=len(non)
                visible+=next(iter(chars),0)
    for k,rows in found.items():
        require(totals(rows)==data["groups"][k]["all"] and len(rows)==read(BASE/"plan.json")[tag][k],"项目复算差异")
    require((known,visible)==(data["measured"],data["readable"]),"非实体复算差异")


def calculate():
    finish = read(FIRST/"finish.json")
    for p,h in finish.items():
        require(sha(FIRST/p)==h,"首轮记录变化")
    baseline = {(r["stage"],r["rid"]):r for r in lines(BASE/"results/observations.jsonl")}
    expected = read(BASE/"expected.json")
    gold = {r["id"]: r["entities"] for r in lines(SEALED/"gold.jsonl")}
    offline = {r["id"]:r["bio"] for r in lines(OLD/"predictions.jsonl")}
    pages = [read(p) for p in sorted(FIRST.glob("?-??.json"))]
    audit = {}
    for p in AUDIT.glob("*.jsonl"):
        for r in lines(p):
            require(r["id"] not in audit,"重复审计")
            audit[r["id"]] = r
    require(len(pages)==30 and len(baseline)==120,"请求或基线数量不符")
    summary,records = {},[]
    for tag in "AB":
        data,items = paired(tag,pages,expected,audit,offline,mapping(),gold,baseline)
        subset = [r for r in pages if r["tag"]==tag]
        data.update(requests=len(subset),counts=read(FIRST/(tag+".json")),
                    http=Counter(str(r["status"]) for r in subset),tls=Counter(r["tls"] or "missing" for r in subset))
        summary[tag] = data
        records.extend(items)
    return summary,records
