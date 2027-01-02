"""主计分与独立复算均只读首次 HTTPS 取证，不加载模型。"""
from collections import Counter
from statistics import median

from plan import HOME, OLD, SITE, check_plan, lines, read, require, sha
from counts import outcome, totals, unique

OUT = HOME/"first"
AUDIT = HOME/"lab/status/education/audit"


def collect():
    check_plan()
    finish = read(OUT/"finish.json")
    for path,h in finish["hashes"].items():
        require(sha(OUT/path)==h,"首轮观察变动")
    require(read(OUT/"start.json")["plan"]==read(HOME/"digest.json"),"计划未绑定")
    for name,h in read(OLD/"completed.json")["outputs"].items():
        require(sha(OLD/name)==h,"离线预测摘要变化")
    predictions = {p["id"]:p["bio"] for p in lines(OLD/"predictions.jsonl")}
    expected = read(HOME/"expected.json")
    audit = {}
    for path in AUDIT.glob("*.jsonl"):
        for r in lines(path):
            require(r["id"] not in audit,"重复审计")
            audit[r["id"]] = r
    controls = read(HOME/"controls.json")["requests"]
    pages = [read(p) for p in sorted(OUT.glob("?-??.json"))]
    keys = [p["request"] for p in pages+controls if p["request"]]
    require(len(set(keys))==len(keys),"请求 ID 重复")
    return expected,predictions,audit,pages,controls


def trace(req,field,audit):
    row = audit.get(req["request"],{})
    if row:
        require(row["site"]==req["site"] and row["route"]=="/api/research/projects"
                and row["status"]==req["status"],"审计请求不一致")
    details = [d for d in row.get("details",[]) if d["ordinal"]==field["ordinal"]
               and d["path"]=="/data/*/description"]
    require(len(details)<=1,"审计序号重复")
    return row,details[0] if details else {}


def offline(entity, preds, state):
    a,b = entity["start"],entity["end"]
    for e in preds:
        if e["type"]=="PROJECT" and (e["start"],e["end"])==(a,b):
            return "correct" if e["disclosure"]==state else "state"
    overlap = [e for e in preds if e["end"]>a and e["start"]<b]
    if any(e["type"]=="PROJECT" for e in overlap):
        return "boundary"
    return "wrong_type_overlap" if overlap else "miss"


def field_record(tag,key,req,f,ref,audit,preds,gold):
    row,d = trace(req,f,audit)
    es = ref["entities"]
    traces = d.get("entities",[])
    matched = bool(d and not d["omitted"] and
                   [(e["type"],e["state"]) for e in traces if e["source"]=="NER"] ==
                   [(e["type"],e.get("disclosure")) for e in preds])
    intact = bool(d and d["allowed"] and not d["member"] and d["published"]==(tag=="B")
                  and row["authMode"]=="REMOTE" and row["auth"]=="ALLOWED" and row["delivered"]
                  and row["policy"]==read(HOME/"strict.json")["version"]
                  and row["rules"]==read(SITE/"rules.json")["version"])
    kind = f["kind"]
    if kind=="hidden":
        kind = outcome(f,{},d)
    items = []
    for e,g in zip(es,gold,strict=True):
        res = outcome(f,e,d)
        info = dict(rid=key,group=ref["group"],start=e["start"],end=e["end"],
                    type=e["type"],target=e[tag],result=res)
        if e["type"]=="PROJECT":
            info["offline"] = offline(e,preds,g["disclosure"])
        elif e["type"]=="PERSON" and f["masks"]:
            forbidden = (1<<e["end"])-(1<<(e["start"]+1))
            info["beyond_first"] = any(m & forbidden for m in f["masks"])
        items.append(info)
    return dict(stage=tag,rid=key,id=ref["id"],request=req["request"],group=ref["group"],status=req["status"],
                kind=kind,reason=d.get("cause"),action=d.get("action"),audit=bool(d),verified=intact,
                published=d.get("published"),member=d.get("member"),policy=row.get("policy"),
                ordinal=f["ordinal"],truncated=d.get("omitted"),sources=[t["source"] for t in traces],
                comparable=matched,entities=items)


def summarize(records):
    items = [e for r in records for e in r["entities"] if e["type"]=="PROJECT"]
    groups = {}
    for target in ("protect","keep"):
        subset = [e for e in items if e["target"]==target]
        groups[target] = {"all":totals(subset)}
        for group in ("single","different","same"):
            groups[target][group] = totals([e for e in subset if e["group"]==group])
    return dict(groups=groups, verified=sum(r["verified"] for r in records),
                audited=sum(r["audit"] for r in records), truncated=sum(r["truncated"] or 0 for r in records),
                comparable=sum(r["comparable"] for r in records),
                sources=Counter(s for r in records for s in r["sources"]),
                causes=Counter(r["reason"] or "absent" for r in records),
                delivery=Counter(r["kind"] for r in records),
                controls={g:Counter(r["kind"] for r in records if r["group"]==g) for g in ("negative","other")},
                offline=Counter(e["offline"] for e in items),
                others={kind:Counter(e["result"] for r in records for e in r["entities"] if e["type"]==kind)
                        for kind in ("PERSON","ORGANIZATION")})


def calculate():
    from plan import SEALED
    expected,preds,audit,pages,controls = collect()
    gold = {r["id"]:r["entities"] for r in lines(SEALED/"gold.jsonl")}
    summary, records = {}, []
    for tag in ("A","B"):
        index = unique(pages,tag)
        require(index.keys()==expected.keys() and len(index)==60,"未覆盖全量")
        batch = [field_record(tag,k,*index[k],v,audit,preds[v["id"]],gold[v["id"]]) for k,v in expected.items()]
        requests = [r for r in pages if r["tag"]==tag]
        summary[tag] = summarize(batch) | dict(pages=len(requests),counts=read(OUT/(tag+".json")),
             upstream=sum(r["upstream"] for r in requests),extra=sum(r["extra"] for r in requests),
             tls=Counter(r["tls"] or "missing" for r in requests),status=Counter(str(r["status"]) for r in requests),
             first=requests[0]["elapsed"],later=median(r["elapsed"] for r in requests[1:]))
        records.extend(batch)
    control = []
    for req in controls:
        f, = req["fields"].values()
        row,d = trace(req,f,audit)
        control.append(dict(tag=req["tag"],status=req["status"],kind=f["kind"],member=d.get("member"),
                            cause=d.get("cause",row.get("auth")),fallback=row.get("fallback"),action=d.get("action")))
    summary["control"] = control
    summary["timings"] = read(OUT/"start.json")["timings"]
    summary["health"] = {key:sum(read(p)[key] for p in AUDIT.glob("*.state"))
                         for key in ("dropped","failed","truncated","expired")}
    summary["pairs"] = Counter(a["kind"]+"-"+b["kind"] for a,b in zip(records[:60],records[60:],strict=True))
    return summary,records


def recount(summary):
    # 重新从每页原始可见位图和独立预期表遍历区间，不使用主计分器的逐条分类。
    expected,_,audit,pages,_ = collect()
    for tag in ("A","B"):
        used = set()
        checks = []
        observed = Counter()
        for page in pages:
            if page["tag"] != tag:
                continue
            for rid,f in page["fields"].items():
                require(rid not in used,"重复记录")
                used.add(rid)
                row = audit.get(page["request"],{})
                state = f["kind"]
                if state=="hidden":
                    fields = [d for d in row.get("details",[]) if d["ordinal"]==f["ordinal"]]
                    state = ("fallback" if row["fallback"] else "normal") if fields else "unknown"
                observed[state]+=1
                for e in expected[rid]["entities"]:
                    if e["type"]!="PROJECT":
                        continue
                    sizes = {sum((mask>>i)&1 for i in range(e["start"],e["end"])) for mask in f["masks"]}
                    seen = {"full" if n==e["end"]-e["start"] else "partial" if n else "masked" for n in sizes}
                    value = next(iter(seen)) if len(seen)==1 else "unknown" if seen else state
                    checks.append((rid,e[tag],expected[rid]["group"],value))
        require(used==set(expected) and observed==summary[tag]["delivery"],"字段复算差异")
        for target,groups in summary[tag]["groups"].items():
            for group,t in groups.items():
                items = [(i,v) for i,k,g,v in checks if target==k and group in ("all",g)]
                valid = [(i,v) for i,v in items if v not in ("unknown","missing")]
                visible = [i for i,v in valid if v in ("full","partial")]
                values = Counter(v for i,v in items)
                values.update(dict(plan=len(items),valid=len(valid),visible=len(visible),
                                   texts=len({i for i,v in valid}),exposed_texts=len(set(visible))))
                require(Counter(t)==values,"独立计数不符")
            require(groups["all"]["plan"]==read(HOME/"plan.json")[tag][target],"预登记分母变化")
