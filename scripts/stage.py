"""现场演示。每步先取得实际 HTTPS 响应和同一请求的控制台追踪，才允许展示。"""
import html
import json
import msvcrt
import secrets
import socket
import time
from datetime import datetime
from uuid import UUID

import admin_demo as admin
import multisite_demo as ms
import education_demo as base
from education_demo import check, HIDDEN
from multisite_demo import A
from offline_probe import STUDENT, send, audited, protected

P002 = ms.PROJECTS + "?size=1&page=2"
EMPTY = ms.PROJECTS + "?size=1&order=desc"
MODES = ("STRICT", "ENTITY_ONLY")


def pause(label, auto, seconds=600):
    print("\n" + label, flush=True)
    if auto:
        return
    print("回车继续 · Q 退出 · 等待 10 分钟自动结束", flush=True)
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        if msvcrt.kbhit():
            key = msvcrt.getwch()
            if key == "\r":
                return
            if key.lower() in ("q", "\x03", "\x1b"):
                raise InterruptedError("主动结束")
        time.sleep(.06)
    raise InterruptedError("等待超时")


def validate_trace(item, row):
    check(row["site"] == A and row["id"] == item["id"] and row["status"] == item["status"]
          and row["route"] == item["route"] and row["delivered"] and not row["fallback"], "客户响应与审计不一致")
    if item["status"] == 403:
        check(row["auth"] == "CUSTOMER_DENIED", "非预期拒绝")
    elif item["route"] == "/api/notices":
        check(row["waf"] == "ALERT" and row["upstream"] == 200, "告警与转发不符")
    else:
        check(row["auth"] == "ALLOWED" and row["authMode"] == "REMOTE"
              and row["upstream"] == 200 and row["scene"] == "VIEW", "业务授权证据不符")


def project(rows, trace, mode, member):
    field, = trace["details"]
    row, = rows
    check(row["projectId"] == "P002" and field["path"] == "/data/*/description"
          and field["member"] is member and field["allowed"] and not field["published"], "P002 授权不符")
    entity, = field["entities"]
    check(entity["type"] == "PROJECT" and entity["source"] == "NER" and entity["state"] == "UNDISCLOSED",
          "项目识别结果不符，请核查本次追踪")
    value = row["description"]
    expected, basis, text = (("HIDE", "STRICT", HIDDEN) if mode == "STRICT" else
                             ("KEEP", "MEMBER", "项目云帆工程尚未公开。") if member else
                             ("REPLACE", "NOT_PUBLIC", "项目[科研项目]尚未公开。"))
    check(value == text and field["action"] == expected and entity["basis"] == basis
          and field["cause"] == ("STRICT" if mode == "STRICT" else "POLICY"), "P002 交付不符")
    return row["projectId"], value, field["action"], entity["state"], entity["basis"]


def render(mode, cards):
    # 本机客户端回执只呈现已核验的合成字段。严禁写出完整报文、凭据和会话。
    content = []
    for title, value, rid, action in cards:
        content.append("<article><small>" + html.escape(title) + "</small><p>" + html.escape(value) +
                       "</p><b>" + html.escape(action) + "</b><code>" + str(UUID(rid)) + "</code></article>")
    return """<!doctype html><html lang="zh"><meta charset="utf-8"><title>客户端交付回执</title>
<style>body{font:21px 'Microsoft YaHei',sans-serif;background:#edf4f2;color:#113c38;max-width:1140px;margin:6vh auto}
header,b{color:#006b59}main{display:grid;grid-template-columns:repeat(auto-fit,minmax(330px,1fr));gap:18px}
article{background:white;padding:25px 18px;border-radius:14px;border-top:6px solid #009679}
p{font-size:24px;font-weight:bold;min-height:90px;overflow-wrap:anywhere}
small{color:#435f61}b,code{display:block;margin:20px 0}code{font:14px monospace}footer{margin-top:24px;font-size:16px}</style>
<header>羽戍 Ensure　/　本机合成业务　/　HTTPS 客户端回执</header>""" + (
        "<h1>" + mode + "</h1><main>" + "".join(content) + "</main><footer>采集于 " +
        datetime.now().isoformat(timespec="seconds") +
        "　·　字段来自代理实际响应，动作来自下方请求 ID 对应的管理端审计。仅供离线复核。</footer></html>")


class Window:
    def __init__(self, mode, folder):
        self.mode, self.folder = mode, folder
        self.client = admin.Console()
        self.records, self.cards = [], []
        self.before = self.health()

    def health(self):
        now = int(time.time()*1000)
        def synced():
            self.latest = self.client.call("/audit/status").get(A)
            return self.latest and self.latest["last"] >= now and not self.latest["error"]
        base.wait_for(synced, "审计采集未就绪", 20)
        return self.latest

    def request(self, label, path, user, denied=False):
        code, values, rid, ms_elapsed = send(path, user)
        item = dict(label=label, status=code, id=rid, route=path.split("?")[0], httpsMs=ms_elapsed)
        self.records.append(item)
        check(code == (403 if denied else 200) and (not denied or values is None), "业务响应异常")
        start = time.monotonic()
        row = audited(self.client, rid)
        item.update(auditMs=round((time.monotonic()-start)*1000), instance=row["instance"])
        validate_trace(item, row)
        return values, row

    def show(self, label, value, row, action):
        self.cards.append((label, value, row["id"], action))
        print(f"{self.mode}  ·  {label}\n{value}    {action}\nrequestId  {row['id']}", flush=True)
        (self.folder / (self.mode + ".html")).write_text(render(self.mode, self.cards), encoding="utf8")

    def finish(self):
        after = self.health()
        delta = {k:after[k]-self.before[k] for k in ("failures","dropped","gaps","invalid","recovered","truncated")}
        ids = [r["id"] for r in self.records]
        segments = [json.loads(line) for f in (ms.LOCAL/"status"/A/"audit").glob("*.jsonl")
                    for line in f.read_bytes().splitlines()]
        hits = [r for r in segments if r["id"] in ids]
        ok = (len(ids) == len(set(ids)) and sorted(ids) == sorted(r["id"] for r in hits)
              and len({r["instance"] for r in hits}) == 1 and all("auditMs" in i for i in self.records))
        result = dict(mode=self.mode, before=self.before, after=after, delta=delta, matched=ok, requests=self.records)
        (self.folder / (self.mode + ".json")).write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding="utf8")
        check(ok, "审计对账未通过")
        print("客户 / 分段 / 管理端对账", len(ids), "失败增量", delta["failures"], "丢弃增量", delta["dropped"])


def strict(folder, auto):
    w = Window("STRICT", folder)
    check(w.client.head(admin.MASK).get("labEnabled"), "实验通道未启用")
    teacher, user = ms.login(A, "teacher01"), ms.login(A)
    pause("准备完成 · 请先登录控制台，再开始严格保护演示", auto)
    start = time.monotonic()
    data, row = w.request("教师", STUDENT, teacher)
    check(protected(data, STUDENT), "学生字段交付异常")
    actions = {d["path"].split("/")[-1]:d["action"] for d in row["details"]}
    check(actions["studentId"] == "PARTIAL" and actions["phone"] == "HIDE", "结构化审计不符")
    w.show("教师 · 同一学生记录", "学号 " + data[0]["studentId"] + "　电话 " + data[0]["phone"], row,
           actions["studentId"] + " / " + actions["phone"])
    data, row = w.request("成员", P002, user)
    key, text, action, state, _ = project(data, row, w.mode, True)
    w.show("成员 · " + key, text, row, state + " / " + action)
    _, row = w.request("告警", admin.MARKER, user)
    w.show("WAF · 合成标记", "HTTP " + str(row["status"]), row, row["waf"])
    w.finish()
    pause("可按 ID 展开安全审计，并在 AI 识别实验选“尚未公开”运行对比。模拟条件不改变客户授权。回车切换实例。", auto)
    return start


def selective(folder, auto):
    w = Window("ENTITY_ONLY", folder)
    user = ms.login(A)
    operator = ms.login(A, "admin01", direct=True)
    operator["X-Upstream-Key"] = base.load(ms.LOCAL / A / "local/service.key").strip()

    def change(action):
        ms.request(A, "/internal/demo/" + action, operator, {}, direct=True)

    # 仅操作一次性合成库。先核实其原始成员状态，最后通过客户接口恢复并复查。
    def membership():
        from uuid import uuid4
        uid = str(uuid4())
        headers = {"Cookie":user["Cookie"], "X-Upstream-Key":operator["X-Upstream-Key"], "X-Request-Id":uid}
        _, reply, _ = ms.request(A, "/internal/security/authorize", headers,
                                 dict(resourceType="PROJECT", action="VIEW", resourceIds=["P002"]), direct=True)
        item, = reply["resources"]
        check(reply["requestId"] == uid and item["resourceId"] == "P002" and item["canView"], "授权查询不匹配")
        return item["member"]

    check(membership(), "一次性实例初始成员关系异常")
    try:
        for i, (label, op) in enumerate([("无成员资格","leave"), ("授予成员","join"), ("撤销成员","leave")]):
            pause("准备完成 · 开始 P002" if not i else "下一步", auto)
            if not i:
                start = time.monotonic()
            change(op)
            data, row = w.request(label, P002, user)
            key, text, action, state, basis = project(data, row, w.mode, op == "join")
            w.show(label + " · " + key, text, row, " / ".join((state, basis, action)))
        pause("三步完成 · 可按 ID 查看本实例追踪。回车验证边界并清理。", auto)
        try:
            change("revoke")
            _, row = w.request("撤权", P002, user, denied=True)
            print("客户撤权", row["status"], row["auth"], row["id"])
        finally:
            change("restore")
        data, row = w.request("会议", EMPTY, user)
        field, = row["details"]
        check(data == [{"projectId":"P099", "description":HIDDEN}] and field["cause"] == "EMPTY"
              and field["action"] == "HIDE" and not field["entities"], "空检测证据不符")
        print("正常无检出", field["cause"], field["action"], row["id"])
        w.finish()
        return start
    finally:
        if not membership():
            change("join")
        check(membership(), "成员关系未恢复")
        print("已复核 P002 初始成员关系")


def perform(station, action, auto):
    station.ports({})
    check(not station.EXPERIMENT.exists(), "请先执行 Stop 清理中断的对照")
    folder = station.STATE / ("show-" + str(time.time_ns()))
    folder.mkdir()
    started = time.monotonic()
    first = None
    try:
        if action == "Full":
            with socket.socket() as s:
                s.bind((base.HOST, 18091))
            key = folder / "lab.key"
            key.write_bytes(secrets.token_bytes(32))
            try:
                station.start("STRICT", key)
                first = strict(folder, auto)
            finally:
                switch = time.monotonic()
                station.stop()
                station.ports({})
                key.unlink(missing_ok=True)
        print("仅限本机虚构数据 · ENTITY_ONLY 可能出现原文残留")
        station.select(station.EXPERIMENT)
        station.start("ENTITY_ONLY")
        print("准备秒" if first is None else "切换至服务就绪秒",
              round(time.monotonic() - (switch if first else started), 2))
        quick = selective(folder, auto)
        first = first or quick
    except (KeyboardInterrupt, InterruptedError):
        print("演示中断，正在清理")
    finally:
        closing = time.monotonic()
        station.stop()
        station.ports({})
        station.cleanup()
        print("本轮清理秒", round(time.monotonic()-closing, 2), "记录目录", folder.name)
    if first is not None:
        print("首步至停止秒", round(time.monotonic()-first, 2))
