"""只在本机比较留出文本与可见的历史材料。不得用历史模型预测来拟标。"""
from collections import defaultdict
from difflib import SequenceMatcher
import re

from checks import normalize, pattern, THRESHOLD
from holdout_lock import ROOT, read, lines, sha

KINDS = ("PERSON", "ORGANIZATION", "PROJECT")


def references():
    docs, files, missing = [], {}, []

    def source(path):
        if not (ROOT/path).is_file():
            missing.append(path)
            return False
        files[path] = sha(ROOT/path)
        return True

    def add(category, uid, text, entities=()):
        docs.append(dict(category=category, id=category+":"+str(uid), text=text,
                         entities=sorted(entities, key=lambda e:e["start"])))

    def projects(category, uid, text, spans):
        add(category, uid, text, [dict(start=a, end=b, surface=text[a:b], type="PROJECT") for a,b in spans])

    for name in ("batch-01", "batch-02", "pilot"):
        path = "dataset/" + ("pilot.jsonl" if name=="pilot" else name+"/candidates.jsonl")
        if source(path):
            for row in lines(ROOT/path):
                add(name, row["id"], row["text"], row["entities"])
    path = "ml/runs/context-10b/challenge-predictions.json"
    if source(path):
        for row in read(ROOT/path):
            projects("10B", row["id"], row["text"], row["intervals"])
    path = "ml/runs/joint-10c/diagnostics/pending.json"
    if source(path):
        for row in read(ROOT/path):
            for variant, (text, spans) in row["variants"].items():
                projects("10C", str(row["id"])+"/"+variant, text, spans)
    path = "ml/tests/fixtures/java-parity.json"
    if source(path):
        for case in read(ROOT/path)["cases"]:
            add("11A", case["id"], case["ner"]["text"], case["entities"])

    # 演示源码并非标注集。取静态字面量，并用可知实体补骨架，另对文件全文做名称查重。
    vocabulary = {e["surface"]: e["type"] for row in docs for e in row["entities"]}
    known = re.compile("|".join(map(re.escape, sorted(vocabulary, key=len, reverse=True))))
    found, whole = set(), {}
    for glob in ("ensure-*/src/**/*.java", "ensure-*/src/**/education.json", "ensure-ui/src/Lab.vue",
                 "examples/education-server/src/**/*.java", "scripts/*demo.py", "ml/scripts/*.py",
                 "ml/tests/*.py", "docs/*.md", "README.md"):
        for path in sorted(ROOT.glob(glob)):
            key = path.relative_to(ROOT).as_posix()
            if not source(key):
                continue
            raw = path.read_text(encoding="utf-8-sig")
            # 进度日志不断追加，只取预登记时已经存在的 13D 及以前部分。
            if key=="docs/progress.md":
                raw = raw[raw.index("## 13D "):]
                from hashlib import sha256
                files[key] = sha256(raw.encode()).hexdigest()
            whole[key] = normalize(raw)
            for match in re.finditer(r"""["'「\x60]([^"'\x60」\r\n]{4,300})["'」\x60]""", raw):
                text = match[1]
                if text in found or not re.search("[一-鿿]", text):
                    continue
                # 排除无关日志、控件和代码片段。
                if not (known.search(text) or re.search("项目|公开|工程|课题|实验室|计划|大学|老师|研究院|学院|会议", text)):
                    continue
                found.add(text)
                add("literal", key+"@"+str(match.start()), text,
                    [dict(surface=m[0], type=vocabulary[m[0]], start=m.start(), end=m.end())
                     for m in known.finditer(text)])
    if not found:
        missing.append("demo literals")
    return docs, files, missing, whole


def similarity(a,b):
    return max(SequenceMatcher(None, x, y, autojunk=False).ratio() for x,y in ((a,b),(b,a)))


def audit(rows, history):
    docs, files, missing, whole = history
    stats = {}
    hits, nearest = [], []
    history_index = []
    for d in docs:
        category = d["category"]
        if category not in stats:
            stats[category] = dict(count=0, raw=0, normalized=0, skeleton=0, **dict.fromkeys(KINDS,0))
        stats[category]["count"] += 1
        history_index.append((d, normalize(d["text"]), pattern(d)))
    names = defaultdict(set)
    for r in rows:
        for e in r["entities"]:
            names[e["type"]].add(normalize(e["surface"]))
    for d, _, _ in history_index:
        for e in d["entities"]:
            if normalize(e["surface"]) in names[e["type"]]:
                stats[d["category"]][e["type"]] += 1
                hits.append((d["id"],e["type"]))
    # 静态源码中缺少标准边界时，按完整名称子串保守提示。
    for kind, values in names.items():
        for name in sorted(values):
            for path, raw in whole.items():
                if name in raw:
                    hits.append((path,kind))
    for i, r in enumerate(rows):
        a, sk = normalize(r["text"]), pattern(r)
        best = (-1, "")
        for d,b,other in history_index:
            s = stats[d["category"]]
            for key, same in (("raw",r["text"]==d["text"]),("normalized",a==b),("skeleton",sk==other)):
                if same:
                    s[key] += 1
                    hits.append((r["id"],d["id"],key))
            if 2*min(len(a),len(b))/(len(a)+len(b)) >= min(THRESHOLD,best[0]):
                score = similarity(a,b)
                best = max(best, (score,d["id"]))
                if score >= THRESHOLD:
                    hits.append((r["id"],d["id"],"near",score))
        nearest.append(dict(id=r["id"], reference=best[1], score=round(best[0],5),
                            reason="规范化原文双向 SequenceMatcher 最大比率"))
        for old in rows[:i]:
            score = similarity(a,normalize(old["text"]))
            if a == normalize(old["text"]) or sk==pattern(old) or score>=THRESHOLD:
                hits.append((r["id"],old["id"],"within",score))
    return dict(sources=files, missing=missing, stats=stats, conflicts=hits, nearest=nearest,
                scope="非标注源码为静态字面量及已知实体近似骨架。未穷尽动态拼接、未存档演示、私有文件、语义近改写。")
