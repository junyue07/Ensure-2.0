"""只使用本地客户业务的合成记录。计时不含审计补采等待。"""
import json
import http.client
import math
import re
import threading
import time
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing

import admin_demo as admin
import multisite_demo as ms
import education_demo as base
from education_demo import check, HIDDEN
from multisite_demo import A, B

STUDENT = "/api/catalog/students?size=1"
PROJECT = ms.PROJECTS + "?size=4"


def protected(data, path):
    if path == PROJECT:
        return ([r["projectId"] for r in data] == ["P001", "P002", "P003", "P004"]
                and all(r["description"] == HIDDEN for r in data))
    row, = data
    return (row["id"] == 1 and re.fullmatch(r"00\*{6}01", row["studentId"]) is not None
            and row["phone"] == HIDDEN and row["remark"] == HIDDEN)


def audited(c, rid):
    base.wait_for(lambda: c.call("/audit?id=" + rid)["total"] == 1, "管理端审计补采", 25)
    row = c.call("/audit/education/" + rid)["trace"]
    check(row["id"] == rid and row["authMode"] == "REMOTE" and not row["fallback"], "请求审计异常")
    return row


def send(path, session):
    start = time.perf_counter()
    code, body, headers = ms.request(A, path, session, expected=None)
    elapsed = round(1000 * (time.perf_counter() - start), 2)
    return code, body.get("data"), headers["X-Request-Id"], elapsed


def exercise():
    c = admin.Console()
    with closing(http.client.HTTPConnection(base.HOST, 18090, timeout=5)) as client:
        client.request("GET", "/")
        page = client.getresponse()
        check(page.status == 200 and b'id="app"' in page.read(), "控制台静态页不可用")
    teacher = ms.login(A, "teacher01")
    manager = ms.login(A, "admin01")
    user = ms.login(A)
    checks = []
    for path, who, label in [(STUDENT, teacher, "教师"), (STUDENT, manager, "客户管理员"),
                             (PROJECT, user, "学生项目四条")]:
        status, rows, rid, elapsed = send(path, who)
        print(label, "HTTP", status, elapsed, "ms", rid, flush=True)
        check(status == 200 and rows, "业务交付异常")
        if who is manager:
            check(rows[0]["id"] == 1 and rows[0]["studentId"] == "0000000001"
                  and rows[0]["phone"] == HIDDEN and rows[0]["remark"] == HIDDEN, "管理员字段不符")
        else:
            check(protected(rows, path), "严格策略交付不符")
        checks.append((rid, path))
    for rid, path in checks:
        row = audited(c, rid)
        fields = [d for d in row["details"] if d["path"].endswith("/description" if path == PROJECT else "/remark")]
        check(row["auth"] == "ALLOWED" and row["delivered"] and len(fields) == (4 if path == PROJECT else 1)
              and all(d["action"] == "HIDE" and d["cause"] == "STRICT" for d in fields), "策略审计不符")
    check(all(r["description"] == HIDDEN for r in ms.projects(B, ms.login(B))), "科研站异常")
    print("同一记录学号 教师部分遮蔽 / 客户管理员保留，电话均隐藏。双站科研描述整隐，管理端审计通过")


def compare():
    c = admin.Console()
    user = ms.login(A)
    operator = ms.login(A, "admin01", direct=True)
    operator["X-Upstream-Key"] = base.load(ms.LOCAL / A / "local/service.key").strip()

    def change(action):
        ms.request(A, "/internal/demo/" + action, operator, {}, direct=True)

    def visit(path, key, expected, basis):
        # 直接回源只在内存对照，输出仅包含授权及动作分类。
        direct = dict(user, **{"X-Upstream-Key": operator["X-Upstream-Key"]})
        raw, = ms.request(A, path, direct, direct=True)[1]["data"]
        code, records, rid, elapsed = send(path, user)
        check(code == 200 and len(records) == 1 and raw["projectId"] == records[0]["projectId"] == key, "资源错配")
        text = records[0]["description"]
        original = raw["description"]
        name = {"P001":"星河计划", "P002":"云帆工程"}.get(key)
        actual = ("HIDE" if text == HIDDEN else "KEEP" if text == original
                  else "REPLACE" if name and name in original and text == original.replace(name, "[科研项目]") else "OTHER")
        row = audited(c, rid)
        detail, = row["details"]
        cause = detail["cause"]
        reason = detail["entities"][0]["basis"] if detail["entities"] else cause
        print(key, "成员", detail["member"], "业务公开", detail["published"], actual, cause, reason, elapsed, "ms")
        check(row["auth"] == "ALLOWED" and row["delivered"] and actual == expected == detail["action"]
              and detail["member"] == (basis == "MEMBER") and detail["published"] == (basis == "PUBLIC_ALLOWED")
              and reason == basis and cause == ("EMPTY" if key == "P099" else "POLICY"), "授权或策略不符")

    change("revoke")
    try:
        status, rows, rid, _ = send(PROJECT, user)
        check(status == 403 and rows is None and audited(c, rid)["auth"] == "CUSTOMER_DENIED", "撤权对照异常")
        print("撤权 HTTP 403")
    finally:
        change("restore")
    for key, page, steps, grant in [("P002", 2, ["leave","join","leave"], "MEMBER"),
                                    ("P001", 1, ["retract","publish","retract"], "PUBLIC_ALLOWED")]:
        for index, step in enumerate(steps):
            change(step)
            visit(ms.PROJECTS + f"?size=1&page={page}", key, "KEEP" if index == 1 else "REPLACE",
                  grant if index == 1 else "NOT_PUBLIC")
    visit(ms.PROJECTS + "?size=1&order=desc", "P099", "HIDE", "EMPTY")


def percentiles(values):
    seq = sorted(values)
    return [seq[math.ceil(p * len(seq)) - 1] for p in (0.50, 0.95)]


def reconcile(dest):
    """独立核对客户 ID、代理分段和管理库。健康计数还包含状态文件失败。"""
    observations = [r for f in dest.glob("*.json") for r in json.loads(base.load(f))["rows"]]
    ids = {x["id"] for x in observations if x.get("id")}
    traces = {json.loads(line)["id"] for f in (ms.LOCAL / "status/education/audit").glob("*.jsonl")
              for line in base.load(f).splitlines()}
    c = admin.Console()
    until = int(time.time() * 1000)
    path = f"/audit?siteId=education&pageSize=100&to={until}&page="

    def synced():
        return c.call("/audit/status")[A]["last"] >= until

    base.wait_for(synced, "等待管理端采集", 25)
    expected = c.call(path + "1")["total"]
    stored = {r["request_id"] for i in range(1, math.ceil(expected/100) + 1)
              for r in c.call(path + str(i))["items"]}
    print("含预热 客户端/分段/管理库", len(observations), len(ids & traces), len(ids & stored),
          "教务审计状态", c.call("/audit/status")[A])
    check(len(ids) == len(observations) and ids <= traces and ids <= stored, "审计未完整对账")


def classify(obs, trace):
    if obs.get("timeout") or (trace and any("TIMEOUT" in s for s in trace["causes"])):
        return "timeout"
    if trace and trace["fallback"]:
        return "fallback"
    if (not trace or not obs["ok"] or not trace["delivered"] or trace["auth"] != "ALLOWED"
            or trace["status"] != 200 or trace["route"] != obs["kind"].split("?")[0]):
        return "error"
    expected = 4 if obs["kind"] == PROJECT else 1
    return "success" if sum(d["cause"] == "STRICT" and d["action"] == "HIDE"
                            for d in trace["details"]) == expected else "error"


def measure():
    users = {STUDENT: ms.login(A, "teacher01"), PROJECT: ms.login(A)}
    log = ms.LOCAL / (base.state("proxy")["run"] + ".log")
    dest = ms.LOCAL / ("measure-" + str(time.time_ns()))
    dest.mkdir()

    def once(path):
        start = time.perf_counter()
        rec = dict(kind=path, ok=False)
        try:
            code, rows, rid, elapsed = send(path, users[path])
            rec.update(id=rid, ms=elapsed, code=code, timeout=code == 504)
            rec["ok"] = code == 200 and protected(rows, path)
        except Exception as exc:
            rec.update(error=type(exc).__name__, ms=round(1000*(time.perf_counter()-start), 2),
                       timeout=isinstance(exc, TimeoutError))
        return rec

    def group(name, paths, workers, interval=0):
        pos = log.stat().st_size
        before = time.monotonic()
        if interval:
            observations = []
            for index, path in enumerate(paths):
                observations.append(once(path))
                time.sleep(max(0, before + (index + 1) * interval - time.monotonic()))
        else:
            with ThreadPoolExecutor(workers) as pool:
                observations = list(pool.map(once, paths))
        duration = time.monotonic() - before
        with log.open("rb") as stream:
            stream.seek(pos)
            costs = [int(x)/1000 for x in re.findall(rb"siteId=education inferenceUs=(\d+)", stream.read())]
        ids = {x.get("id") for x in observations} - {None}
        traces = {}

        def collect():
            for f in (ms.LOCAL / "status/education/audit").glob("*.jsonl"):
                for line in base.load(f).splitlines():
                    row = json.loads(line)
                    if row["id"] in ids:
                        traces[row["id"]] = row
            return traces.keys() == ids

        try:
            base.wait_for(collect, "审计封段", 8)
        except RuntimeError:
            pass
        for obs in observations:
            trace = traces.get(obs.get("id"))
            obs["result"] = classify(obs, trace)
            obs["fallback"] = bool(trace and trace["fallback"])
        result = dict(name=name, seconds=round(duration, 2), n=len(paths),
                      p50p95=percentiles([x["ms"] for x in observations]),
                      inference=len(costs), inferenceMs=percentiles(costs) if costs else [],
                      fallback=sum(x["fallback"] for x in observations),
                      hidden=sum(d["cause"] == "STRICT" and d["action"] == "HIDE"
                                 for t in traces.values() for d in t["details"]),
                      **{k:sum(x["result"] == k for x in observations) for k in ("success","timeout","error")})
        (dest / (name + ".json")).write_text(json.dumps(dict(summary=result, rows=observations)), encoding="utf8")
        print(result, flush=True)

    group("warm", [STUDENT, PROJECT] * 2, 1)
    for count in (1, 4):
        for name, path in [("student", STUDENT), ("projects", PROJECT)]:
            group(name + str(count), [path] * 20, count)
    # 同一采样周期取四进程工作集，总峰值不能取各 JVM 峰值之和。
    active = {k:base.state(k) for k in ("admin","proxy",A,B)}
    done = threading.Event()
    start = time.monotonic()

    def sample():
        with (dest / "working-set.csv").open("x", encoding="ascii") as f:
            print("seconds,admin,proxy,education,research,total", file=f)
            while True:
                values = []
                for process in active.values():
                    created, mib = base.info(process["pid"])
                    check(created == process["created"], "采样进程变化")
                    values.append(mib)
                print(round(time.monotonic()-start, 2), *values, round(sum(values), 1), sep=",", file=f, flush=True)
                if done.wait(5):
                    break
    with ThreadPoolExecutor(1) as pool:
        job = pool.submit(sample)
        try:
            group("mixed", [STUDENT, PROJECT] * 60, 1, 5)
        finally:
            done.set()
        job.result()
    reconcile(dest)
