"""只读重新对账。仅 publish 在本机新建不可覆盖的派生产物。"""
import csv
import io
import json
import sys
from collections import Counter

from counts import ratio
from plan import HERE, HOME, OLD, SEALED, mapping, read, sha, require, verify
from score import calculate, recount, AUDIT, OUT

DEST = HOME/"results"
NAMES = {"all":"全部","single":"单项目","same":"双项目同态","different":"双项目异态"}


def table(columns, rows):
    return ["|"+"|".join(map(str,x))+"|" for x in [columns,["---"]*len(columns),*rows]]


def breakdown(data, target):
    rows = []
    for stage in "AB":
        for key, v in data[stage]["groups"][target].items():
            if key!="all" and not v["plan"]:
                continue
            rows.append([stage,NAMES[key],v["plan"],v["valid"],v["masked"],v["partial"],v["full"],
                         v["normal"],v["fallback"],v["missing"],v["unknown"]] +
                        ([ratio(v["visible"],v["valid"]),ratio(v["exposed_texts"],v["texts"])]
                         if target=="protect" else [ratio(v["full"],v["plan"]),ratio(v["full"],v["valid"])]))
    return table(["组","类型","计划","可判定","选择性全遮","部分可见","完整可见","策略整隐","异常整隐","未交付","不确定"]+
                 (["可见提及","受影响文本"] if target=="protect" else ["保留/计划","保留/可判定"]),rows)


def extra(data, records):
    # 逐码点计算整段隐藏波及的非实体字符，和选择性替换分开。
    texts = mapping()
    for tag in "AB":
        subset = [r for r in records if r["stage"]==tag]
        total = hidden = 0
        for r in subset:
            n = len(texts[r["rid"]]["text"]) - sum(e["end"]-e["start"] for e in r["entities"])
            total += n
            if r["kind"] in ("normal","fallback"):
                hidden += n
        data[tag]["non_entity"] = dict(total=total,hidden=hidden)
        data[tag]["by_group"] = {g:Counter(r["reason"] for r in subset if r["group"]==g)
                                 for g in ("negative","other","single","same","different")}
    data["plan_hash"] = read(HOME/"digest.json")
    data["seal"] = sha(SEALED/"manifest.json")
    data["offline_context"] = read(OLD/"summary.json")["matrix"]


def render(data):
    tick = data["timings"]
    rows = ["# 14C · 同一批独立合成留出文本的 HTTPS 系统对照","",
            "14B 封存清单 SHA-256 "+data["seal"],"",
            "请求前计划 SHA-256 "+data["plan_hash"],"",
            "已知 14B 离线成绩。这里只比较构造的授权条件。60 篇各观察两次，不能算作 120 篇独立盲测。",
            "使用正式 JAR，回环 TLS，按站点 CA 和 SNI 核验。客户 STUDENT 登录，REMOTE 逐页批量授权。"
            "每页 4 条、串行、无重试。P100 至 P159 在两组共用同一客户会话、资源和原文。"
            "A 未获业务公开资格，B 开启资格。双项目按同一记录授予资格，按人工状态逐提及计分。",
            "规则 v17、策略 v7 的条目沿用冻结教务配置。隔离副本按任务选择 HYBRID + STRICT，"
            "原站仍为 ENTITY_ONLY。模型 ONNX 11A.1，主实验时限 1000 ms。",
            f"客户与代理启动至 HTTPS 就绪分别为 {tick[0]['ready_ms']}、{tick[1]['ready_ms']} ms。"
            f"代理加载模型 {tick[1]['model_loads']} 次。正式日志未单独计量模型加载时间。","",
            "## 应保护项目","",*breakdown(data,"protect"),"",
            "## 应保留项目","",*breakdown(data,"keep"),"",
            "区间用原文 Unicode 码点。先看客户端 JSON，再用审计区分整段隐藏原因。"
            "完整、部分可见按每个项目原始位置判断。整隐无选择性遮蔽贡献。非 200、请求失败、缺字段、空值不计交付，"
            "重复 ID、非法类型或影响结论的多解归为不确定。可判定不含后二类。分组内按资源去重统计文本。","",
            "## 链路与可读性",""]
    for k in "AB":
        x = data[k]
        rows.extend([f"### {k} 组","",
            f"- {x['pages']} 页，TLS {dict(x['tls'])}，HTTP {dict(x['status'])}。首个目录请求 {x['first']} ms，"
            f"后续目录请求中位 {x['later']:.2f} ms（含握手）。逐码点核对上游 {x['upstream']} 页，额外记录 {x['extra']}。",
            f"- 客户授权查询 {x['counts']['calls']} 次，批处理 {x['counts']['batches']} 次。"
            f"13D 分段匹配 {x['audited']}/60，权限与版本符合预期 {x['verified']}/60，省略实体明细 {x['truncated']}。",
            f"- 正常整隐 {x['delivery']['normal']}/60，审计原因 {dict(x['causes'])}。"
            f"非实体码点因整隐不可读 {x['non_entity']['hidden']}/{x['non_entity']['total']}。"])
        for g,label in (("negative","无目标"),("other","仅人名或机构")):
            v = x["controls"][g]
            rows.append(f"- {label} 10 篇。原文保留 {v['original']}，改写 {v['changed']}，策略隐藏 {v['normal']}，"
                        f"异常隐藏 {v['fallback']}，未交付 {v['missing']}，不确定 {v['unknown']}。原因 {dict(x['by_group'][g])}。")
        rows.extend([f"- 全部人名 {dict(x['others']['PERSON'])}，机构 {dict(x['others']['ORGANIZATION'])}。"
                     "人名策略允许首码点保留，整字段隐藏与部分遮蔽分开。",
                     f"- 来源 {dict(x['sources'])}，与离线 NER 类型及状态序列一致 {x['comparable']}/60。",""])
    rows.extend(["## 动态成员和保护对照","",
                 *table(["场景","HTTP","成员","交付","动作","审计原因","回退"],
                        [[r["tag"],r["status"],r["member"],r["kind"],r["action"],r["cause"],r["fallback"]]
                         for r in data["control"]]),"",
                 "C 对 P002 加入、撤销后恢复原关系。D-deny 为客户角色拒绝。D-timeout 单独重启隔离代理，"
                 "沿用 12C 的 1 ms 故障注入。对照均不进入主表。","",
                 "## 证据边界","",
                 f"字段交付配对 {dict(data['pairs'])}。13D 分段健康计数 {data['health']}。"
                 "按请求 ID、站点、资源 ID 和实际数组序号核对。未验证管理端入库。",
                 "普通用户的业务明文资格随 published 或成员关系变化。STRICT 在自由文本的逐实体策略之前即整段隐藏。"
                 "EMPTY 表示正常无检出，MODEL_TIMEOUT 表示异常回退。无选择性改写可供估计实体级保护效果。"])
    matrix = data["offline_context"]
    off = data["A"]["offline"]
    rows.extend([f"14B 人工边界 G 的错误公开为 {sum(r[0] for r in matrix[1:])}/{sum(map(sum,matrix[1:]))}，"
                 f"已公开召回 {matrix[0][0]}/{sum(matrix[0])}。这两个数不用于在线计分。",
                 f"离线约束级联事后关联（每篇只计一次） {dict(off)}。correct 为严格联合命中，state 为定位正确但状态错，"
                 "boundary 为仅有项目区间重叠，wrong_type_overlap 为仅其他类型重叠，miss 为无重叠。"
                 "审计无在线区间，无法确认逐码点一致，不能将非严格匹配换算成原文暴露。"
                 "结果仅描述本次合成场景，不能外推生产泄漏率。","",
                 "## PowerShell 7 只读复算","",
                 "在项目根目录执行下列命令。不会启动代理或执行推理。完整复现实验步骤见 experiments/14c/README.md。","",
                 chr(96)*3+"powershell",r".\ml\.venv\Scripts\python.exe -B -X utf8 experiments/14c/report.py replay",
                 chr(96)*3])
    return "\n".join(rows)+"\n"


def main():
    require(sys.argv[1:] in (["publish"],["replay"]),"publish | replay")
    verify()
    data,records = calculate()
    recount(data)
    extra(data,records)
    output = io.StringIO()
    writer = csv.writer(output,lineterminator="\n")
    fields = list(data["A"]["groups"]["protect"]["all"])
    writer.writerow(["stage","target","group",*fields])
    for tag in "AB":
        for target,groups in data[tag]["groups"].items():
            for key,v in groups.items():
                writer.writerow([tag,target,key,*(v[k] for k in fields)])

    def dump(obj):
        return json.dumps(obj,ensure_ascii=False,sort_keys=True,allow_nan=False)+"\n"

    files = {"summary.json":dump(data),"summary.csv":output.getvalue(),
             "observations.jsonl":"".join(map(dump,records)), "report.md":render(data)}
    paths = [OUT/"finish.json",HOME/"controls.json",HOME/"plan.json",*AUDIT.glob("*.jsonl"),*AUDIT.glob("*.state")]
    files["manifest.json"] = dump(dict(plan=data["plan_hash"],seal=data["seal"],
        inputs={p.relative_to(HOME).as_posix():sha(p) for p in paths}, start=read(OUT/"start.json"),
        tools={p.name:sha(p) for p in HERE.iterdir() if p.suffix in (".java",".py")}))
    if sys.argv[1]=="publish":
        DEST.mkdir(exist_ok=False)
        for name,text in files.items():
            with (DEST/name).open("xb") as f:
                f.write(text.encode())
    for name,text in files.items():
        require((DEST/name).read_bytes()==text.encode(), "重放不一致 "+name)
    print(len(records),"次观察，主计数和独立逐码点复算一致，报告及清单核对通过")


if __name__=="__main__":
    main()
