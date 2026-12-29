"""不含可训练参数。七个标签顺序与 09B 一致。"""
from fixtures import LABELS


def legal(prev, curr):
    if not LABELS[curr].startswith("I-"):
        return True
    return prev is not None and LABELS[prev][2:] == LABELS[curr][2:]


def viterbi(logits, offsets):
    """跳过特殊位置和补齐位，最大化逐位置 logit 之和。同分取较小标签 ID。"""
    states = range(len(LABELS))
    path = [0] * len(logits)
    back = []
    for pos, (row, (a, b)) in enumerate(zip(logits, offsets, strict=True)):
        if a == b:
            continue
        if not back:
            scores = [row[y] if legal(None, y) else -float("inf") for y in states]
            back.append((pos, None))
            continue
        parents = [max((x for x in states if legal(x, y)), key=scores.__getitem__) for y in states]
        scores = [scores[parents[y]] + row[y] for y in states]
        back.append((pos, parents))
    if back:
        label = max(states, key=scores.__getitem__)
        for pos, parents in reversed(back):
            path[pos] = label
            if parents is not None:
                label = parents[label]
    return path
