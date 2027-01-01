"""14A 离线复核。没有训练、推理或封存入口。"""
import argparse
import base64
from pathlib import Path
from collections import Counter
from hashlib import sha256
import re

import checks
from holdout_history import audit, references, KINDS
from holdout_lock import HOME, ROOT, DATA, SCHEMA, BATCH, require, verify, immutable, encode, read, sha

STATES = ("DISCLOSED","UNDISCLOSED","PLANNED","UNKNOWN")
GROUPS = ("single","different","same","other","negative")
TAGS = dict(zip("DULQ", STATES)) | {"P":"PERSON", "N":"ORGANIZATION"}


def parse(line):
    parts, entities, cursor = [], [], 0
    for m in re.finditer(r"〔([DULQPN]):([^〔〕]+)〕", line):
        parts.append(line[cursor:m.start()])
        start = sum(map(len,parts))
        surface, tag = m[2], TAGS[m[1]]
        entity = dict(type=tag, surface=surface, start=start, end=start+len(surface))
        if tag in STATES:
            entity.update(type="PROJECT",disclosure=tag)
        entities.append(entity)
        parts.append(surface)
        cursor = m.end()
    text = "".join(parts) + line[cursor:]
    require(not any(x in text for x in ("〔","〕","[E1]","[/E1]","[MASK]")), "拟标或保留符号错误")
    uid = sha256((BATCH + "\n" + text).encode()).hexdigest()[:20]
    row = dict(id=uid,group=uid,text=text,entities=entities)
    validate(row)
    return row


def validate(row):
    checks.check_row(row)
    text = row["text"]
    for e in row["entities"]:
        require(e["type"] in KINDS, "仅三种 NER 实体")
        a,b = (len(text[:e[k]].encode("utf-16-le")) for k in ("start","end"))
        require(text.encode("utf-16-le")[a:b].decode("utf-16-le")==e["surface"], "UTF-16 转换失败")


def distribution(rows, proposed=False):
    groups, status, pairs, types = Counter(), Counter(), Counter(), Counter()
    for row in rows:
        validate(row)
        types.update(e["type"] for e in row["entities"])
        states = [e["disclosure"] for e in row["entities"] if e["type"]=="PROJECT"]
        status.update(states)
        if len(states)==2:
            pairs["/".join(states)] += 1
            groups["same" if states[0]==states[1] else "different"] += 1
        elif len(states)==1:
            groups["single"] += 1
        elif states:
            groups["multiple"] += 1
        else:
            groups["other" if row["entities"] else "negative"] += 1
    if proposed:
        require(groups == dict(zip(GROUPS,(24,12,4,10,10))) and status == dict.fromkeys(STATES,14)
                and pairs == {a+"/"+b:1 for a in STATES for b in STATES}, "拟标配额有误")
    return dict(groups=groups, status=status, pairs=pairs, types=types,
                positions=[Counter({s:sum(n for k,n in pairs.items() if k.split("/")[i]==s)
                                    for s in STATES}) for i in (0,1)])


def lengths(rows):
    # 只读取本地 tokenizer.json。没有 ONNX、PyTorch 或联网加载路径。
    from tokenizers import Tokenizer
    ner, ctx = [Tokenizer.from_file(str(ROOT/"models"/name/"tokenizer.json")) for name in ("ner","context")]
    for t,size in ((ner,21128),(ctx,21130)):
        t.no_truncation()
        t.no_padding()
        require(t.get_vocab_size()==size, "词表不一致")
    require([ctx.token_to_id(k) for k in ("[E1]","[MASK]","[/E1]")]==[21128,103,21129], "标记 ID")
    sizes, targets, issues = [], [], []
    for row in rows:
        text = row["text"]
        tokens = ner.encode(text)
        sizes.append(len(tokens.ids))
        if sizes[-1]>128:
            issues.append((row["id"],"NER length"))
        for e in row["entities"]:
            a,b = e["start"],e["end"]
            spans = [(u,v) for u,v in tokens.offsets if u<b and v>a]
            if not spans or spans[0][0]!=a or spans[-1][1]!=b:
                issues.append((row["id"],"token boundary",a,b))
            if e["type"]=="PROJECT":
                ids = ctx.encode(text[:a]+"[E1][MASK][/E1]"+text[b:]).ids
                targets.append(len(ids))
                if len(ids)>128 or not any(ids[i:i+3]==[21128,103,21129] for i in range(len(ids))):
                    issues.append((row["id"],"G marker/length"))
    return dict(ner=sizes, context=targets, issues=issues)


def source():
    rows = sorted((parse(line) for line in (HOME/"source.txt").read_text(encoding="utf8").splitlines()),
                  key=lambda x:x["id"])
    require(len({r["id"] for r in rows})==len(rows), "重复文本或 ID")
    return rows


def export():
    rows = source()
    counts = distribution(rows, True)
    frozen = verify()
    history = references()
    require(not {d["id"].split(":",1)[-1] for d in history[0]} & {r["id"] for r in rows}, "历史 ID 冲突")
    isolation = audit(rows,history)
    tokens = lengths(rows)
    blob = b"".join(map(encode,rows))
    print(counts, "最大长度",max(tokens["ner"]),max(tokens["context"]),tokens["issues"])
    print(isolation["stats"],"冲突",isolation["conflicts"][:15],"缺失",isolation["missing"])
    return rows,blob,frozen,isolation,tokens


def build():
    rows, blob, frozen, isolation, tokens = export()
    require(not tokens["issues"], "分词异常，请裁定")
    require(not isolation["conflicts"], "发现历史关联，禁止直接发布候选")
    digest = sha256(blob).hexdigest()
    manifest = dict(batch=BATCH, schema=SCHEMA, candidates_sha256=digest,
                    freeze=sha(HOME/"freeze.json"), source=sha(HOME/"source.txt"),
                    isolation=sha256(encode(isolation)).hexdigest(), distribution=distribution(rows),
                    lengths=tokens)
    immutable(HOME/"candidates.jsonl", blob)
    immutable(HOME/"isolation.json", encode(isolation))
    immutable(HOME/"manifest.json", encode(manifest))
    # 候选正文不插入 HTML 或脚本，页面初始化时校验实际字节。
    page = (DATA/"blind.html").read_text("utf8").replace("@@PAYLOAD@@",base64.b64encode(blob).decode())
    for key, value in (("HASH",digest),("BATCH",BATCH),("VERSION",SCHEMA)):
        page = page.replace("@@"+key+"@@",value)
    immutable(HOME/"review-14a.html",page.encode())
    print("候选",len(rows),digest,"历史待核对",frozen["missing"]+isolation["missing"])


def check_progress(data, rows, digest):
    require(isinstance(data,dict) and set(data)=={"schema","batch","candidates_sha256","records"}
            and data["schema"]==SCHEMA and data["batch"]==BATCH and data["candidates_sha256"]==digest,
            "复核版本、批次或候选摘要不符")
    records = data["records"]
    require(isinstance(records,list) and len(records)==len(rows), "记录数量不符")
    index = {row["id"]:row for row in rows}
    result = dict(confirmed=0,pending=0,conflict=0,modified=0,changed_after_first=0)
    final = []
    for item in records:
        require(isinstance(item,dict) and set(item)=={"id","status","initial","draft","note"}
                and isinstance(item["id"],str) and item["id"] in index, "缺失、重复或未知 ID")
        row = index.pop(item["id"])
        status = item["status"]
        require(status in ("confirmed","pending","conflict") and isinstance(item["note"],str)
                and len(item["note"].encode("utf-16-le"))<=3000, "状态或备注不合法")
        item["note"].encode("utf8")
        for key in ("initial","draft"):
            if item[key] is not None:
                validate(dict(row,entities=item[key]))
        require(item["initial"] is None or item["draft"] is not None or status=="conflict", "清空标注须保留待裁定")
        result[status] += 1
        if status=="confirmed":
            require(item["initial"] is not None and item["draft"] is not None, "确认前需先初判")
            result["modified"] += int(row["entities"]!=item["draft"])
            result["changed_after_first"] += int(item["initial"]!=item["draft"])
            final.append(dict(row,entities=item["draft"]))
    require(not index, "缺少记录")
    return result, final


def ready(counts, total, compatible, isolation, issues):
    return (total>0 and counts["confirmed"]==total and counts["conflict"]==counts["pending"]==0
            and compatible and not isolation["missing"] and not isolation["conflicts"] and not issues)


def check(path):
    lock = verify()
    m = read(HOME/"manifest.json")
    rows = source()
    digest = sha(HOME/"candidates.jsonl")
    require(m["schema"]==SCHEMA and m["batch"]==BATCH and m["freeze"]==sha(HOME/"freeze.json")
            and m["source"]==sha(HOME/"source.txt") and m["isolation"]==sha(HOME/"isolation.json")
            and digest==m["candidates_sha256"]==sha256(b"".join(map(encode,rows))).hexdigest()
            and distribution(rows,True)==m["distribution"], "候选版本或摘要变化")
    if path is None:
        counts = dict(confirmed=0,pending=len(rows),conflict=0,modified=0,changed_after_first=0)
        final = []
        print("未导入个人复核；显示候选初始状态")
    else:
        counts,final = check_progress(read(path),rows,digest)
    print("已确认 {confirmed} · 待复核 {pending} · 待裁定 {conflict} · 修改拟标 {modified} · 初判后修正 {changed_after_first}".format(**counts))
    isolation = read(HOME/"isolation.json")
    issues = m["lengths"]["issues"]
    if len(final)==len(rows):
        print("最终人工分布", distribution(final))
        current = references()
        require(isolation["sources"]==current[1], "隔离检查来源版本变化")
        isolation = audit(final,current)
        issues = lengths(final)["issues"]
        print("隔离冲突",isolation["conflicts"],"分词问题",issues)
    permitted = ready(counts,len(rows),not lock["missing"],isolation,issues)
    print("具备人工封存条件，尚未封存" if permitted else "不具备封存条件", "· 禁止直接进入正式评测")
    return permitted


if __name__=="__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("action",choices=["build","check"])
    parser.add_argument("progress",type=Path,nargs="?")
    args=parser.parse_args()
    try:
        if args.action=="build":
            require(args.progress is None, "构建不接受复核文件")
            build()
        elif not check(args.progress):
            raise SystemExit(2)
    except (ValueError, OSError, KeyError, TypeError, IndexError) as error:
        print("拒绝封存，禁止正式评测。",error)
        raise SystemExit(1)
