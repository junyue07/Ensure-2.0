"""仅供本地冒烟验证使用的四条合成样本。区间按原文 Unicode 码点计算。"""
LABELS = ("O", "B-PERSON", "I-PERSON", "B-ORGANIZATION", "I-ORGANIZATION",
          "B-PROJECT", "I-PROJECT")
IGNORE = -100
LENGTH = 128
SAMPLES = (
    ("张明参与了星河智算的研发工作。", ((0, 2, "PERSON", "张明"), (5, 9, "PROJECT", "星河智算"))),
    ("李晓峰就职于远山智能研究院。", ((0, 3, "PERSON", "李晓峰"), (6, 13, "ORGANIZATION", "远山智能研究院"))),
    ("云帆协同平台尚未对外公布。", ((0, 6, "PROJECT", "云帆协同平台"),)),
    ("本次会议将于下周召开。", ()),
)


def align(text, spans, encoding):
    """仅对可被完整 token 精确覆盖的夹具打标，遇到歧义立即停止。"""
    labels = []
    tokens = []
    for i, ((a, b), special, active) in enumerate(zip(
            encoding["offset_mapping"], encoding["special_tokens_mask"],
            encoding["attention_mask"], strict=True)):
        if special or not active:
            labels.append(IGNORE)
            continue
        if not 0 <= a < b <= len(text) or (tokens and tokens[-1][2] > a):
            raise ValueError("分词偏移越界或重叠")
        tokens.append((i, a, b))
        labels.append(0)
    for start, end, kind, surface in spans:
        if not 0 <= start < end <= len(text) or text[start:end] != surface:
            raise ValueError("实体原文不符")
        cursor = start
        for i, a, b in tokens:
            if b <= start or a >= end:
                continue
            if a != cursor or b > end or labels[i] != 0:
                raise ValueError("边界无法精确表示或存在重叠")
            labels[i] = LABELS.index(("B-" if a == start else "I-") + kind)
            cursor = b
        if cursor != end:
            raise ValueError("截断或分词遗漏实体")
    return labels


def encode(fast, text):
    return fast(text, return_offsets_mapping=True, return_special_tokens_mask=True,
                max_length=LENGTH, padding="max_length", truncation=False)


def examples(fast, full=False):
    rows = []
    for text, spans in SAMPLES:
        if full:
            # 加入普通中文语境，保证 126 个正文 token 加上 CLS、SEP，无 padding。
            text += ("会议资料按时送达。" * LENGTH)[:LENGTH - 2 - len(text)]
        item = encode(fast, text)
        labels = align(text, spans, item)
        if len(labels) != LENGTH or (full and sum(item["attention_mask"]) != LENGTH):
            raise ValueError("测试序列长度不符合要求")
        rows.append({"input_ids": item["input_ids"], "attention_mask": item["attention_mask"],
                     "labels": labels})
    return rows
