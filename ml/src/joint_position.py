"""双目标事后诊断。人工指定观察短语，不用线索产生模型预测。"""
import re
from statistics import mean

from context_rules import LABELS, BOUNDARY
from context_metrics import ratio

# 仅覆盖本轮开发集的语义线索。观察区间不是经过复核的证据标注。
CUES = (
    "定在迁移完成后首次向社会公布", "从未对外公开", "已随公开招募名单披露", "是否公开仍待确认",
    "取消首次发布，仍仅内部知悉", "首次公开从周一延至周二", "要到开幕时才首次公开",
    "早已在公众展览目录中亮相", "已在外网公示", "暂无确切答复", "该项目尚未披露",
    "去年已公布", "下周会正式发布", "证据相互矛盾", "找不到足以确认公开与否的记录",
    "未曾披露，公示计划也作废了", "将在冬季正式对外公布", "第一次测试时已经公开列名",
)
TURN = re.compile("但是|然而|不过|而|但|却|只是|并非")
SKIP = {"访客提问记录": "问答省略主语", "老师纠正": "跨句指代及历史披露",
        "档案员回答": "跨句问答省略", "街区地图": "至于依赖前文话题",
        "答辩前后": "答辩前后及延期的时间语境", "系统迁移": "依赖迁移完成时点"}


def describe(pair):
    text = pair[0]["text"]
    details = []
    for i, m in enumerate(pair):
        a, b = m["target_start"], m["target_end"]
        right = pair[1]["target_start"] if i == 0 else len(text)
        hits = [(text.index(s, b, right), s) for s in CUES if s in text[b:right]]
        if len(hits) != 1:
            raise ValueError("诊断短语缺失或歧义")
        start, cue = hits[0]
        left = max((x.end() for x in BOUNDARY.finditer(text, 0, a)), default=0)
        stop = BOUNDARY.search(text, b)
        end = stop.start() if stop else len(text)
        details.append(dict(name=m["target_surface"], status=m["disclosure"], clause=text[left:end],
                            cue=cue, cue_start=start, cue_end=start+len(cue), gap=start-b,
                            same_clause=start+len(cue) <= end, direction="后",
                            prior_negative=text[:a].endswith("尚未披露的项目")))
    return dict(id=pair[0]["source_sample_id"], text=text, targets=details, turn=TURN.findall(text),
                competing_states=details[0]["status"] != details[1]["status"],
                conflicting_evidence="证据相互矛盾" in text)


def position_stats(pairs):
    stats = []
    for pos in range(2):
        rows = [p[pos] for p in pairs]
        def accuracy(items):
            return ratio(sum(r["disclosure"] == r["prediction"] for r in items), len(items))
        stats.append(dict(accuracy=accuracy(rows),
                          classes={s: accuracy([r for r in rows if r["disclosure"] == s]) for s in LABELS},
                          mean_gold_score=mean(r["scores"][r["disclosure"]] for r in rows),
                          mean_top_score=mean(max(r["scores"].values()) for r in rows)))
    return stats


def swap(text, targets):
    """只接受两端都自足的白名单结构。整体移动，按位移计算新偏移。"""
    for prefix, reason in SKIP.items():
        if text.startswith(prefix):
            return None, reason
    layouts = {"志愿者咨询台记录，": "；", "展前核对结果：": "；", "作业简报中，": "，而", "对照记录：": "；"}
    for prefix, sep in layouts.items():
        if text.startswith(prefix) and text.endswith("。") and text.count(sep) == 1:
            left, right = text[len(prefix):-1].split(sep)
            if not (len(prefix) <= targets[0][0] < targets[0][1] <= len(prefix)+len(left)
                    and len(prefix)+len(left)+len(sep) <= targets[1][0] < targets[1][1] < len(text)):
                raise ValueError("目标越出完整分句")
            changed = prefix + right + sep + left + "。"
            shifts = (len(right)+len(sep), -len(left)-len(sep))
            return (changed, [(a+d, b+d) for (a, b), d in zip(targets, shifts, strict=True)]), None
    return None, "未确认分句独立性"


def rename(text, targets, names):
    """只替换指定名称，句内语义槽位保持原顺序。"""
    result, offsets, last = "", [], 0
    for (a, b), name in zip(targets, names, strict=True):
        result += text[last:a]
        offsets.append((len(result), len(result)+len(name)))
        result += name
        last = b
    return result+text[last:], offsets


def controls():
    clauses = ("已向社会公开", "尚未向公众披露", "定于明天首次公开", "是否公开仍待核实")
    for i, names in enumerate((("霁舟索引", "南汐星图"), ("藤屿译台", "雾岭谱仪"), ("池萤芯片", "墨河镜阵"),
                               ("荻塔图谱", "栖岚底座"), ("涟雾云桥", "岭灯算网"), ("曦杉方舟", "水瞳旋翼"),
                               ("霜泉图鉴", "蓬窗织机"), ("石榴镜台", "天井译码"))):
        a, b = i % 4, (i + int(i >= 4)) % 4
        text = f"对照记录：{names[0]}{clauses[a]}；{names[1]}{clauses[b]}。"
        yield f"control-{i+1}", text, [(text.index(n), text.index(n)+len(n)) for n in names], [LABELS[a], LABELS[b]]


def summarize(cases, method, variant):
    # 交换结果按原项目顺序返回，替名结果按语义槽位返回。
    same, changes = 0, [[], []]
    for case in cases:
        p = case["outputs"][method]
        for i, (before, after) in enumerate(zip(p["original"], p[variant], strict=True)):
            same += before["prediction"] == after["prediction"]
            s = case["expected"][i]
            changes[i].append({k: after["scores"][k]-before["scores"][k] for k in LABELS} |
                              {"expected": after["scores"][s]-before["scores"][s]})
    return dict(consistent=ratio(same, 2*len(cases)), changed=2*len(cases)-same,
                mean_delta_by_original_position=[{k: mean(x[k] for x in group) for k in (*LABELS, "expected")}
                                                 if group else None for group in changes])
