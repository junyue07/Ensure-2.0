"""不读取人工答案的客户端字段取证，只保留可见码点的位图和计数。"""
from functools import lru_cache
import re

HIDDEN = "[已隐藏]"


def align(text, value):
    if value == text:
        return dict(kind="original", masks=[(1 << len(text))-1])
    if value == HIDDEN:
        return dict(kind="hidden", masks=[])
    if not isinstance(value, str) or not value:
        return dict(kind="missing", masks=[])
    tokens = re.findall(r"\[科研项目\]|\[科研机构\]|.", value, flags=re.S)

    @lru_cache(None)
    def solve(i, j):
        if j == len(tokens):
            return {0} if i == len(text) else set()
        if i == len(text):
            return set()
        token = tokens[j]
        result = set()
        if token.startswith("[科研"):
            # 变长标记消耗非空原文区间。保留所有可能解，不能贪心偏向遮蔽。
            for end in range(i+1, len(text)+1):
                result.update(solve(end, j+1))
                if len(result)>1024:
                    raise OverflowError
        if token == "*":
            result.update(solve(i+1,j+1))
        if text.startswith(token, i):
            visible = ((1<<len(token))-1)<<i
            result.update(x | visible for x in solve(i+len(token),j+1))
        return result
    try:
        masks = sorted(solve(0,0))
    except (OverflowError, RecursionError):
        masks = []
    return dict(kind="changed" if masks else "unknown", masks=masks)


def observe(expected, status, body):
    data = body.get("data") if isinstance(body, dict) else None
    array = data if isinstance(data, list) else []
    by_id = {}
    for index, item in enumerate(array, 1):
        if isinstance(item,dict) and isinstance(item.get("projectId"),str):
            by_id.setdefault(item["projectId"], []).append((index,item))
    output = {}
    for rid, text in expected.items():
        rows = by_id.get(rid, [])
        reason = None
        if status != 200:
            reason = "http"
        elif not rows:
            reason = "absent"
        elif len(rows)>1:
            reason = "duplicate"
        elif "description" not in rows[0][1]:
            reason = "missing-field"
        elif rows[0][1]["description"] is None:
            reason = "null"
        elif not isinstance(rows[0][1]["description"],str):
            reason = "invalid-field"
        elif rows[0][1]["description"] == "":
            reason = "empty-field"
        if reason:
            output[rid] = dict(kind="unknown" if reason in ("duplicate","invalid-field") else "missing",
                               reason=reason, masks=[], ordinal=None)
        else:
            ordinal, row = rows[0]
            output[rid] = dict(align(text,row["description"]), ordinal=ordinal)
    return output, sum(not isinstance(r,dict) or r.get("projectId") not in expected for r in array)


def category(field, entity):
    if field["kind"] in ("missing","hidden","unknown"):
        return field["kind"]
    start, end = entity["start"], entity["end"]
    bits = ((1 << (end-start))-1) << start
    visible = {mask & bits for mask in field["masks"]}
    values = {"full" if x==bits else "masked" if not x else "partial" for x in visible}
    return next(iter(values)) if len(values)==1 else "unknown"
