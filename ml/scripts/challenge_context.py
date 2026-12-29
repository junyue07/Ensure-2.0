"""冻结实验后的虚构诊断文本。预期仅供人工复核，不参与训练与评分。"""
import sys

from runtime import ROOT, configure, require_cuda

configure()
sys.path.insert(0, str(ROOT / "src"))
from context_model import classify_targets, load_saved
from context_experiment import OUT, write
from context_rules import PUBLIC as D, PRIVATE as U, PLAN as P, UNKNOWN as X

# 每个目标仅出现一次。先固定预期及依据，再分别调用三个模型。
CASES = [
    ("潮砚声廊、鹭栖年轮这两项研究的名字，昨天已登上面向全城发行的晚报。",
     [("潮砚声廊", D), ("鹭栖年轮", D)], "两项名称均已登报。"),
    ("院外至今无人获知砾灯图志和雁阵云谱这两个项目，组内亦未安排对外发布。",
     [("砾灯图志", U), ("雁阵云谱", U)], "均未出组，无后续发布安排。"),
    ("下月首场市民论坛将一并揭晓未曾面世的帆纹航簿和银杉夜尺两个项目。",
     [("帆纹航簿", P), ("银杉夜尺", P)], "有明确的未来首次发布安排。"),
    ("抄录员只找到项目名桐镜来信与柳梢经纬，二者的发布记录都已遗失。",
     [("桐镜来信", X), ("柳梢经纬", X)], "记录丢失，不能由此判定从未公开。"),
    ("陶湾回声已向社会公布，藤塔留影仍是从未外传的内部项目。",
     [("陶湾回声", D), ("藤塔留影", U)], "前者已面向社会发布，后者仅内部知悉。"),
    ("等到周日才会首次公布织雨调色盘。至于灰鲸字模，档案中没有公开与否的说明。",
     [("织雨调色盘", P), ("灰鲸字模", X)], "首项有日程，次项证据缺失。"),
    ("有关沙汀微刻已经对外发布的说法不实，该项目至今未向公众披露。",
     [("沙汀微刻", U)], "明确否定先前消息。"),
    ("石榴弦线并非未公开，市民去年就能在展厅看见这个项目全名。",
     [("石榴弦线", D)], "双重否定及既往公开展览相互印证。"),
    ("墨苔巡声只在课题组的封闭工作台内部发布，外部从未获悉。",
     [("墨苔巡声", U)], "内部发布未触达公众。"),
    ("青柚罗盘原定今天首发，因停电推迟至下月三日，届时仍按原方案向公众揭晓。",
     [("青柚罗盘", P)], "延期后仍有明确首次公开安排。"),
    ("港灯方舟的名字四年前见过报，下周只是在新馆首次展出。",
     [("港灯方舟", D)], "首次展出不改变既往登报事实。"),
    ("斑竹刻度项目要到春分当天才第一次向公众公布，此前一直保密。",
     [("斑竹刻度", P)], "明确将来首次面向公众。"),
    ("白瓷流光的公开申请在发布前就撤回了，项目名一直保密，后续不再安排。",
     [("白瓷流光", U)], "撤回早于公开且无新安排。"),
    ("峡纹拾音的公告曾供所有访客阅读三天，后来才被撤下。",
     [("峡纹拾音", D)], "撤下公告不能消除历史公开。"),
    ("台账只给棕榈电笺留了“撤回”二字，无法查明当时是否已经上线。",
     [("棕榈电笺", X)], "歧义：撤回可能发生在公开前或后。"),
    ("市图书馆去年已向所有读者公开缎桥织梦计划的完整项目名称。",
     [("缎桥织梦计划", D)], "计划是名称的一部分，有既往公开证据。"),
    ("内部项目星屑公开课索引尚未对外公布，名称里的字样不代表发布状态。",
     [("星屑公开课索引", U)], "公开是名称用字，文本明确否定发布。"),
    ("砚舟月历的研究照片已获准自由转载，至于公众是否知道项目名，记者没问。",
     [("砚舟月历", X)], "歧义：照片与项目名的公开范围不同。"),
    ("两封同日来函对琴礁索道是否已公开给出了相反答案，尚无证据判明真伪。",
     [("琴礁索道", X)], "歧义：冲突陈述无法消解。"),
    ("蓝鹊尘谱没有公开，也不准备发布；赤栗星轴则已排定明年元旦首次向全社会发布。",
     [("蓝鹊尘谱", U), ("赤栗星轴", P)], "分别判定明确否定与未来首次公开。"),
]


def main():
    directory = OUT / "challenge-review.md"
    if directory.exists():
        raise FileExistsError("已有人工复核清单，停止以免覆盖")
    records = []
    names = set()
    for i, (text, targets, reason) in enumerate(CASES, 1):
        intervals = []
        for name, _ in targets:
            if name in names or text.count(name) != 1:
                raise ValueError(name)
            names.add(name)
            start = text.index(name)
            intervals.append([start, start + len(name)])
        records.append(dict(id=i, text=text, targets=targets, intervals=intervals, rationale=reason,
                            predictions={}))
    for method in "EFG":
        model, fast = load_saved(OUT / method / "42/best", require_cuda())
        for row in records:
            row["predictions"][method] = classify_targets(model, fast, row["text"], row["intervals"])
        del model
    write(OUT / "challenge-predictions.json", records)
    lines = ["# 语义挑战复核清单", "", "以下均未人工确认。预期为拟标，模型输出为种子 42 最佳轮次。"
             "请先独立判断，再展开核对。仅用于诊断，不计算正式指标。"]
    for row in records:
        lines += ["", f"## {row['id']}. {row['text']}", ""]
        for (name, _), (a, b) in zip(row["targets"], row["intervals"]):
            lines += [f"- [ ] {name} [{a},{b})　人工判断 ______　备注 ______"]
        lines += ["", "<details><summary>拟标依据与模型预测</summary>", "", row["rationale"], "",
                  "|目标|拟标|E|F|G|", "|---|---|---|---|---|"]
        for i, (name, expected) in enumerate(row["targets"]):
            values = [row["predictions"][k][i]["prediction"] for k in "EFG"]
            lines.append("|" + "|".join([name, expected, *values]) + "|")
        lines += ["", "</details>"]
    directory.write_text("\n".join(lines) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
