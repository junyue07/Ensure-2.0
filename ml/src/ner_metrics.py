"""按样本、类别和原文半开区间进行严格实体匹配。"""
from ner_data import TYPES


def counts(truth, pred):
    tp = len(truth & pred)
    return dict(tp=tp, fp=len(pred - truth), fn=len(truth - pred), support=len(truth),
                precision=tp / len(pred) if pred else 0.0,
                recall=tp / len(truth) if truth else 0.0,
                f1=2 * tp / (len(truth) + len(pred)) if truth or pred else 0.0)


def score(truth, pred):
    if truth.keys() != pred.keys():
        raise ValueError("预测与开发集样本 ID 不一致")
    gold = {(uid, *span) for uid, spans in truth.items() for span in spans}
    found = {(uid, *span) for uid, spans in pred.items() for span in spans}
    classes = {kind: counts({x for x in gold if x[1] == kind}, {x for x in found if x[1] == kind})
               for kind in TYPES}
    empty = [uid for uid, spans in truth.items() if not spans]
    fp = sum(bool(pred[uid]) for uid in empty)
    return dict(classes=classes, micro=counts(gold, found),
                macro_f1=sum(v["f1"] for v in classes.values()) / len(TYPES),
                negative=dict(texts=len(empty), false_positive_texts=fp,
                              false_positive_entities=sum(len(pred[uid]) for uid in empty),
                              rate=fp / len(empty) if empty else 0.0))
