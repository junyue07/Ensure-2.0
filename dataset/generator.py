"""将手写模板转换为按码点定位的样本和独立的来源记录。"""
import hashlib
from random import Random
from string import Formatter

import templates
import templates_v2
from templates import STATES

SEED = 20261229
VERSION = "08B.1"
VERSIONS = {1: VERSION, 2: "08C.1"}
SEEDS = {1: SEED, 2: 20261230}


def render(template, slots):
    """槽位为 (字面量, 类型, 披露状态)。普通编号不带类型，与同值学号独立。"""
    parts, entities = [], []
    offset = 0
    for literal, key, _, _ in Formatter().parse(template):
        parts.append(literal)
        offset += len(literal)
        if key is None:
            continue
        value, kind, state = slots[key]
        end = offset + len(value)
        if kind:
            entity = dict(type=kind, start=offset, end=end, surface=value)
            if kind == "PROJECT":
                entity["disclosure"] = state
            entities.append(entity)
        parts.append(value)
        offset = end
    return "".join(parts), entities


def generate(seed=None, batch=1):
    """ID 独立于输出顺序。种子只控制编号和排列，同源关系与实体身份不随种子改变。"""
    seed = SEEDS[batch] if seed is None else seed
    corpus = templates if batch == 1 else templates_v2
    prefix_id = "b" if batch == 1 else "c"
    namespace = "" if batch == 1 else "b02-"
    rng = Random(seed)
    records = []

    def add(group, family, category, variant, template, slots, projects):
        def identifier(index):
            return prefix_id + hashlib.sha256(f"{family}/{index}".encode()).hexdigest()[:16]

        uid = identifier(variant)
        text, entities = render(template, slots)
        contrast = family if projects else (group + "-number" if slots["n"][0] in text else uid)
        row = dict(id=uid, group=group, text=text, entities=entities)
        meta = dict(id=uid, source="synthetic", source_id=group, category=category,
                    family=family, contrast=contrast, variant=variant,
                    rewrite_of=identifier(1) if projects and variant > 1 else None, project_ids=projects,
                    version=VERSIONS[batch], seed=seed, status="pending")
        records.append((row, meta))

    for i, (topic, single, dual) in enumerate(zip(corpus.TOPICS, corpus.SINGLE, corpus.DUAL, strict=True), 1):
        person, org, single_name = topic[:3]
        first, second = topic[-2:]
        group = f"{namespace}topic-{i:02}"
        names = {first: group + "-a", second: group + "-b"}
        solo_id = names.get(single_name, group + "-s")
        slots = {"p": (person, "PERSON", None), "o": (org, "ORGANIZATION", None)}
        for v, (state, sentence) in enumerate(zip(STATES, single, strict=True), 1):
            slots["a"] = single_name, "PROJECT", state
            variant = v if batch == 1 else (v + i - 1) % 4 + 1
            add(group, f"{namespace}single-{i:02}", "single", variant, sentence, slots, {single_name: solo_id})

        left_state, right_state, intro, left, joiner, right = dual
        for v, (a, b) in enumerate(((first, second), (second, first)), 1):
            slots["a"] = a, "PROJECT", left_state
            slots["b"] = b, "PROJECT", right_state
            # 半数组保持分句位置、交换名字，另半组保持名字顺序、交换整条谓语。
            clauses = (right, left) if v == 2 and i % 2 == 0 else (left, right)
            add(group, f"{namespace}dual-{i:02}", "dual", v, intro + joiner.join(clauses) + "。", slots, names)

    for i, (person, org, mailbox, domain, sentences) in enumerate(corpus.CASES, 1):
        group = f"{namespace}case-{i:02}"
        width = 10 if i % 2 else 12
        prefix = "00" if i % 4 in (0, 1) else "96"
        number = f"{prefix}{i:02}" + str(rng.randrange(10 ** (width - 4))).zfill(width - 4)
        slots = {
            "p": (person, "PERSON", None), "o": (org, "ORGANIZATION", None),
            "n": (number, None, None), "s": (number, "STUDENT_ID", None),
            "e": (f"{mailbox}@example.{domain}", "EMAIL", None),
            "f": (f"{mailbox}.copy@example.{domain}", "EMAIL", None),
        }
        for v, sentence in enumerate(sentences, 1):
            add(group, group, "other" if v <= 4 else "negative", v, sentence, slots, {})

    rng.shuffle(records)
    rows, metadata = zip(*records)
    return list(rows), list(metadata)
