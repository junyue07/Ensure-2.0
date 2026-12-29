"""10A 固定词表。只依据训练集和标注规范制定，不读取元数据或项目名单。"""
import re
from collections import Counter

LABELS = ("DISCLOSED", "UNDISCLOSED", "PLANNED", "UNKNOWN")
PUBLIC, PRIVATE, PLAN, UNKNOWN = LABELS
# 先识别否定结构，避免把否定结构内部的“公开”当成另一条肯定证据。
DOUBLE = re.compile(r"并非(?:从未|未|没有)(?:对外)?(?:公开|公布|披露)|并没有一直保密")
NEGATIVE = re.compile(r"(?:尚未|还未|仍未|并未|从未|从来没|没有|还没|未曾|未|没|不)"
                      r"(?:向(?:社会|公众|外界)|面向公众|对外|正式)?(?:公开|公布|披露|公示|发布|上线|外传)"
                      r"|仅限内部|只(?:在|有|供)内部|内部(?:发布|试发|传阅|交流)|外界至今不知|没有再安排发布")
POSITIVE = re.compile(r"(?:已经|早就|早已|已|曾经|曾|此前|去年|上期|上月).{0,9}?"
                      r"(?:公开|公布|公示|披露|对外发布|向公众发布|列名|刊登|免费发放)"
                      r"|公开过|公布过|公开导览册|公示已经结束|公众可查")
FUTURE = re.compile(r"(?:定于|拟于|拟在|拟向|将|计划|排定|下周|下月|明天|明早|下期|下季|下半年|改在|"
                    r"周[一二三四五六日]|届时|按约|首次|第一次).{0,12}?"
                    r"(?:公开|公布|公示|披露|对外发布|向公众亮相|向社会发布|面向公众发布|给公众看)")
CANCEL = re.compile(r"取消|作废|不再安排|上线前撤回|已撤回")
DOUBT = re.compile(r"是否|有没有|不详|矛盾|相反|无法|不能确定|不清楚|不确定|无从|未核实|无确证|"
                   r"缺页|未记录|没有填写|尚待|待确认|未知|未提及|说法不一|不一致|未填")
BOUNDARY = re.compile(r"[，,；;。！？!?：:\n]|然而|但是|不过|而|但|却")


def majority(train):
    if not train or any(r["split"] != "train" for r in train):
        raise ValueError("多数类只允许读取训练集")
    counts = Counter(r["disclosure"] for r in train)
    return max(LABELS, key=counts.__getitem__)


def classify(text):
    """存疑或多重肯否证据回退 UNKNOWN。有效未来计划可与目前未公开并存。"""
    if DOUBT.search(text):
        return UNKNOWN
    double = bool(DOUBLE.search(text))
    rest = DOUBLE.sub(" ", text)
    negative = bool(NEGATIVE.search(rest))
    positive = double or bool(POSITIVE.search(NEGATIVE.sub(" ", rest)))
    future = FUTURE.search(rest) and not CANCEL.search(rest.replace("而非取消", ""))
    if positive:
        return UNKNOWN if negative or future else PUBLIC
    if future:
        return PLAN
    return PRIVATE if negative else UNKNOWN


def contexts(text, start, end):
    """前后各 20 个码点；分句只在目标外部找边界，留占位防止两侧拼出新词。"""
    left, right = text[:start], text[end:]
    window = left[-20:] + " " + right[:20]
    clause = BOUNDARY.split(left)[-1] + " " + BOUNDARY.split(right, maxsplit=1)[0]
    return window, clause


def predict(text, start, end, common):
    window, clause = contexts(text, start, end)
    return dict(A=common, B=classify(text), C=classify(window), D=classify(clause))
