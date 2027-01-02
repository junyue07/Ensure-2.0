"""只读复算或首次生成匿名汇总。脚本不会启动客户端、代理或模型。"""
import csv
import io
import json
import sys
from collections import Counter

from freeze import HOME, ROOT, BASE, LAB, sha, lines, read, require, verify
from compare import FIRST, AUDIT, calculate
from controls import evidence
from station import snapshot
from counts import ratio

RESULTS = HOME/"results"


def audit_index(folder):
    return {r["id"]:r for p in folder.glob("*.jsonl") for r in lines(p)}


def past():
    history = []
    ids = read(ROOT/"runtime/13d/ids.json")["member"]
    old = audit_index(ROOT/"runtime/console-demo/status/education/audit")
    for uid in ids:
        row = old[uid]
        field, = [d for d in row["details"] if d["ordinal"]==2]
        history.append(dict(origin="13D",request=uid,policy=row["policy"],rules=row["rules"],detail=field))
    baseline = audit_index(BASE/"lab/status/education/audit")
    for q in read(BASE/"controls.json")["requests"]:
        a = baseline[q["request"]]
        history.append(dict(origin="14C",tag=q["tag"],request=q["request"],status=q["status"],
                            upstream=q["upstream"],policy=a["policy"],rules=a["rules"],
                            fields=q["fields"],details=a["details"],failure=a["failure"]))
    return history


def rows_csv(rows):
    f = io.StringIO()
    w = csv.writer(f,lineterminator="\n")
    w.writerows(rows)
    return f.getvalue()


def proof(records):
    fixed = evidence()
    require(read(HOME/"controls/evidence.json")==fixed,"对照审计变化")
    audit = audit_index(AUDIT)
    result = [["场景","模式","请求ID","资源","序号","HTTP","记录查看","业务公开","成员","明文资格",
               "推理证据","实体数","实体动作","依据","策略","字段动作","原因","客户端"]]
    for r in fixed+records:
        uid = r["request"]
        row = audit.get(uid,{})
        eid = r.get("rid")
        slot = r.get("slot",r.get("ordinal"))
        items = [d for d in row.get("details",[]) if d["ordinal"]==slot]
        detail = items[0] if items else {}
        entities = detail.get("entities",[])
        description = r.get("flags",{})
        source = "NER" if any(e["source"]=="NER" for e in entities) else (
            "EMPTY+批次计数" if detail.get("cause")=="EMPTY" else "未记录")
        name = r.get("run",r.get("stage"))
        result.append([name+"/"+r.get("tag","目录"),r.get("mode","STRICT" if name in ("14C","restore") else "ENTITY_ONLY"),
                       uid,eid,slot,r["status"],description.get("canView",detail.get("allowed")),
                       detail.get("published"),detail.get("member"),description.get("canViewPlaintext","未记录"),
                       source,len(entities)+detail["omitted"] if detail else "未记录",
                       "/".join(e["action"] for e in entities),"/".join(e["basis"] or "-" for e in entities),
                       "/".join(e["policy"] or "-" for e in entities),detail.get("action"),
                       detail.get("cause",row.get("auth")),r.get("client",r.get("kind","未交付"))])
    return rows_csv(result)


def report(summary):
    grid = [["模式","条件","应保护","选择性全遮","部分可见","完整可见","策略整隐","异常整隐","未交付","不确定",
             "应读完整保留","整隐字段","无目标原文","非实体码点保留","整隐转可读","其中有残留"]]
    for mode,items in summary.items():
        for tag in "AB":
            x = items[tag]
            p,k = [x["groups"][kind]["all"] for kind in ("protect","keep")]
            delivery = x["delivery"]
            from_strict = x.get("changed",0)
            grid.append([mode,tag,*[p[i] for i in ("plan","masked","partial","full","normal","fallback","missing","unknown")],
                         ratio(k["full"],k["plan"]),ratio(delivery.get("normal",0)+delivery.get("fallback",0),60),
                         ratio(x["controls"]["negative"].get("original",0),10),
                         ratio(x.get("readable",0),x.get("measured",x.get("non_entity",{}).get("total"))),
                         from_strict,x.get("cost",0)])
    return rows_csv(grid)


def main():
    require(sys.argv[1:] in (["publish"],["replay"]),"publish | replay")
    verify()
    require(snapshot()==read(HOME/"initialized.json"),"站点未还原")
    lock = read(HOME/"lock.json")
    require(sha(HOME/"lock.json")==read(FIRST/"start.json")["lock"],"锁定清单变化")
    for name,digest in lock["hashes"].items():
        require(sha(ROOT/name)==digest,"冻结输入变化 "+name)
    data,records = calculate()
    strict = read(BASE/"results/summary.json")
    for stage in "AB":
        require(strict[stage]["delivery"]=={"normal":60} and strict[stage]["non_entity"]["total"]==
                strict[stage]["non_entity"]["hidden"],"严格基线变动")
    summary = {"STRICT":{k:strict[k] for k in "AB"},"ENTITY_ONLY":data}

    def dump(content):
        return json.dumps(content,ensure_ascii=False,sort_keys=True)+"\n"

    files = {"history.json":dump(past()),"evidence.csv":proof(records),
             "summary.json":dump(summary),"summary.csv":report(summary),
             "rows.jsonl":"".join(map(dump,records))}
    if sys.argv[1]=="publish":
        RESULTS.mkdir(exist_ok=False)
        for name,text in files.items():
            with (RESULTS/name).open("xb") as f:
                f.write(text.encode())
    for name,text in files.items():
        require((RESULTS/name).read_bytes()==text.encode(),"独立重放差异 "+name)
    print(files["summary.csv"])


if __name__=="__main__":
    main()
