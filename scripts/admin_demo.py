"""本机四个独立 JVM 的控制与验收。凭据只从 PowerShell 私有管道读取。"""
import http.client
import json
import os
from pathlib import Path
import secrets
import subprocess
import sys
import time
import education_demo as base
import multisite_demo as ms
from education_demo import ROOT, HOST, check, state, busy, free, wait_for, info, write, load, stop
from multisite_demo import A, B

ADMIN = "admin"
ADMIN_JAR = "ensure-admin/target/ensure-admin-2.0.0-SNAPSHOT.jar"
base.PORT[ADMIN] = 18090
RULES = "SECURITY_RULES"
MASK = "MASKING_POLICIES"
MARKER = "/api/notices?keyword=ENSURE_DEMO_ALERT"


class Console:
    def __init__(self, name="console"):
        self.headers = {}
        if name:
            self.csrf()
            before = self.headers["Cookie"]
            self.call("/auth/login","POST",dict(username=name,password=ms.PASSWORDS[name]))
            check(self.headers["Cookie"]!=before, "session rotation")
            self.csrf()

    def csrf(self):
        data = self.call("/auth/csrf")
        self.headers[data["header"]] = data["token"]
        ms.PRIVATE.add(data["token"])

    def call(self, path, method="GET", body=None, status=200):
        with ms.closing(http.client.HTTPConnection(HOST,18090,timeout=15)) as conn:
            conn.request(method,"/api/admin"+path,None if body is None else json.dumps(body).encode(),
                         {**self.headers,"Content-Type":"application/json"})
            res = conn.getresponse()
            result = json.loads(res.read())
            check(res.status==status and result.get("requestId")==res.headers.get("X-Request-Id")
                  and "no-store" in res.headers.get("Cache-Control",""),
                  f"{method} {path} expected {status} got {res.status} {result.get('message')}")
            cookie = res.headers.get("Set-Cookie")
            if cookie:
                check(cookie.startswith("ENSURE_CONSOLE=") and "HttpOnly" in cookie and "SameSite=Strict" in cookie,
                      "console cookie")
                self.headers["Cookie"] = cookie.split(";")[0]
                ms.PRIVATE.add(self.headers["Cookie"].split("=")[1])
            return result["data"]

    def head(self, kind, site=A):
        return self.call(f"/sites/{site}/configs/{kind}")

    def edit(self, kind, update):
        row = self.call("/sites/education/drafts","POST",dict(type=kind))
        path = "/drafts/"+row["draft_id"]
        obj = json.loads(row["content"])
        update(obj)
        version = self.call(path,"PUT",dict(version=row["version"],content=json.dumps(obj,ensure_ascii=False)))["version"]
        check(self.call(path+"/diff")["changes"], "empty diff")
        return self.call(path+"/validate","POST",dict(version=version))

    def submit(self, draft, status=202):
        return self.call("/drafts/"+draft["draft_id"]+"/publish","POST",
                         dict(version=draft["version"],note="local demo"),status)

    def rollback(self, head):
        version = self.head(head["config_type"])["version"]
        return self.call("/revisions/"+head["revision_id"]+"/rollback","POST",
                         dict(version=version,note="restore demo"),202)

    def await_result(self, record, expected="APPLIED"):
        path = "/publications/"+record["publish_id"]
        wait_for(lambda:self.call(path)["status"]==expected, expected, 18)
        final = self.call(path)
        print(record["operation"], record["target_version"], record["sha256"], record["status"], "->", expected,
              "ack_ms", final["applied_at"]-record["created_at"] if expected=="APPLIED" else "-",flush=True)
        if expected=="APPLIED":
            ack = self.head(record["config_type"])["receipt"]
            check(ack["pid"]==state("proxy")["pid"] and ack["loadedSha256"]==record["sha256"]
                  and ack["loadedVersion"]==record["target_version"] and ack["result"]=="APPLIED", "receipt mismatch")


def launch_admin():
    free(ADMIN)
    run = secrets.token_hex(16)
    log = LOCAL/(run+".log")
    args = ["java","-Dfile.encoding=UTF-8","-Dstdout.encoding=UTF-8",f"-Dadmin.stopFile={LOCAL/run}.stop",
            "-jar",ADMIN_JAR,
            f"--ensure.root={LOCAL}", f"--ensure.sources={LOCAL/'sites.json'}",
            f"--ensure.status={LOCAL/'status'}", f"--ensure.bootstrap={LOCAL/'bootstrap.pass'}",
            f"--spring.datasource.url=jdbc:h2:file:{LOCAL.as_posix()}/database/console;DATABASE_TO_LOWER=TRUE;TRACE_LEVEL_FILE=0"]
    with log.open("xb") as out:
        process = subprocess.Popen(args,stdin=subprocess.DEVNULL,stdout=out,stderr=subprocess.STDOUT,
                                   creationflags=subprocess.CREATE_NO_WINDOW)
    write("admin.json",dict(run=run,pid=process.pid,created=info(process.pid)[0],
                            directory=str(LOCAL),service=ADMIN))
    ms.LOGS.append(log)
    ms.CREATED.append(ADMIN)

    def ready():
        check(process.poll() is None,"console startup failed "+log.name)
        if not busy(ADMIN):
            return False
        try:
            return bool(Console(None).call("/auth/csrf")["token"])
        except (OSError,http.client.HTTPException):
            return False
    wait_for(ready,"console",50)
    print("console ready",flush=True)


def init():
    free(*base.PORT)
    if not (LOCAL/"sites.json").exists():
        ms.init()
        write(A+"/rules.json",load("config/rules.json"))
    if not (LOCAL/"database/console.mv.db").exists():
        write("bootstrap.pass",ms.PASSWORDS["console"])
    launch_admin()
    admin = Console()
    if not admin.call("/sites")["total"]:
        check(admin.call("/config/import","POST")["imported"]==2,"import")
    stop(ADMIN)


def start():
    for s in (A,B,"proxy"):
        if not state(s):
            ms.launch(s,managed=True)
    if not state(ADMIN):
        launch_admin()
    ms.status()
    c=Console()
    wait_for(lambda:all(c.head(t,s)["state"]=="ONLINE" for t in (RULES,MASK) for s in (A,B)), "live receipts")


def block(obj):
    next(rule for rule in obj["rules"] if rule["ruleId"]=="demo-query")["action"]="BLOCK"


def hide(obj):
    policy=next(p for p in obj["policies"] if p["policyId"]=="view-student")
    policy.update(action="HIDE",strategyId="hide")


def probe(site, session, status):
    before=ms.visits(site)
    _,_,headers=ms.request(site, MARKER, session, expected=status)
    delta=ms.visits(site)-before
    check(delta==int(status==200), "upstream counter")
    log=LOCAL/(state("proxy")["run"]+".log")
    kind="RULE_ALERT" if status==200 else "RULE_BLOCK"
    wait_for(lambda:any(headers["X-Request-Id"] in line and "siteId="+site in line and "eventType="+kind in line
                        for line in load(log).splitlines()),"audit")
    print(site,kind,"HTTP",status,"upstream",delta,flush=True)


def student(site, session):
    size=2 if site==A else 1
    return ms.request(site,f"/api/catalog/students?size={size}",session)[1]["data"][-1]

def demonstrate(kind, admin, shutdown=False):
    pid=state("proxy")["pid"]
    head=admin.head(kind)
    print("proxy PID",pid,kind,"V",head["version"],head["sha256"],flush=True)
    other=admin.head(kind,B)
    a=ms.login(A,"teacher01")
    b=ms.login(B)
    if kind==RULES:
        probe(A,a,200)
        probe(B,b,200)
        draft=admin.edit(kind,block)
        probe(A,a,200)
    else:
        old=student(A,a)
        reference=student(B,b)
        check(old["studentId"]=="20********02","expected synthetic partial")
        print("student",old["id"],old["studentId"])
        draft=admin.edit(kind,hide)
        check(student(A,a)==old,"draft changed active policy")
    publication=admin.submit(draft)
    admin.await_result(publication)
    if kind==RULES:
        probe(A,a,403)
        probe(B,b,200)
        if shutdown:
            stop(ADMIN)
            probe(A,a,403)
            probe(B,b,200)
            ms.contrast()
            launch_admin()
            admin=Console()
            check(admin.head(kind)["sha256"]==publication["sha256"],"database persistence")
    else:
        current=student(A,a)
        print("student",current["id"],current["studentId"])
        check(current["id"]==old["id"] and current["studentId"]==base.HIDDEN and
              student(B,b)==reference,"mask isolation")
    admin.await_result(admin.rollback(head))
    check(state("proxy")["pid"]==pid and admin.head(kind,B)["sha256"]==other["sha256"], "site isolation")
    if kind==RULES:
        probe(A,a,200)
    else:
        check(student(A,a)==old and student(B,b)==reference,"recovery")
        print("student",old["id"],old["studentId"])
    return admin


def permissions(admin):
    Console(None).call("/sites",status=401)
    check(admin.call("/config/import","POST")["imported"]==0,"duplicate import")
    users={row["username"]:row for row in admin.call("/users")["items"]}
    for name,role in [("security","SECURITY_ADMIN"),("audit","AUDITOR")]:
        if name not in users:
            admin.call("/users","POST",dict(username=name,displayName=name,role=role,password=ms.PASSWORDS[name]))
    users={row["username"]:row for row in admin.call("/users")["items"]}
    root=users["console"]
    admin.call("/users/"+str(root["id"]),"PUT",dict(enabled=False,role="SUPER_ADMIN",version=root["version"]),409)
    auditor=Console("audit")
    editor=Console("security")
    check(auditor.call("/sites/education/revisions")["total"]>=2,"audit reads revision")
    editor.call("/users",status=403)
    auditor.call("/drafts/synthetic/publish","POST",dict(version=1,note="denied"),403)
    old=editor.headers
    editor.headers={"Cookie":old["Cookie"]}
    editor.call("/config/import","POST",status=403)
    editor.headers=old
    account=users["audit"]
    path="/users/"+str(account["id"])
    try:
        admin.call(path,"PUT",dict(enabled=False,role="AUDITOR",version=account["version"]))
        auditor.call("/sites",status=401)
    finally:
        admin.call(path,"PUT",dict(enabled=True,role="AUDITOR",version=account["version"]+1))
    second=Console("audit")
    second.call("/auth/logout","POST")
    second.call("/auth/me",status=401)
    check(any(row["result"]==403 for row in admin.call("/operations?pageSize=100")["items"]), "denial audit")
    print("PASS independent admin, CSRF, role restrictions, logout, disabled account, audit")
    return editor


def faults(admin):
    site="/sites/education"
    row=admin.call(site+"/drafts","POST",dict(type=RULES))
    path="/drafts/"+row["draft_id"]
    bad=json.loads(row["content"])
    bad["rules"][0]["pattern"]="(?=demo)"
    for text in ("{", "{}", json.dumps(bad)):
        admin.call(path,"PUT",dict(version=1,content=text),422)
    admin.call(path,"PUT",dict(version=1,content=row["content"]))
    Console("security").call(path,"PUT",dict(version=1,content=row["content"]),409)
    admin.call(path+"?version=2","DELETE")
    draft=admin.edit(RULES,block)
    original=admin.head(RULES)
    target=LOCAL/A/"rules.json"
    saved=target.read_bytes()
    try:
        # 仅在独立验收目录中制造代理拒绝的配置，核对旧摘要和运行行为。
        write(A+"/rules.json",bad)
        wait_for(lambda:admin.head(RULES)["receipt"]["result"]=="REJECTED","proxy rejection")
        check(admin.head(RULES)["receipt"]["loadedSha256"]==original["sha256"],"old snapshot")
        admin.submit(draft,409)
        probe(A,ms.login(A),200)
    finally:
        write(A+"/rules.json",saved.decode())
    wait_for(lambda:admin.head(RULES)["receipt"]["result"]=="APPLIED","proxy recovery")
    previous=LOCAL/A/"rules.json.previous"
    parked=LOCAL/A/"rules.previous.saved"
    if previous.exists():
        previous.rename(parked)
    try:
        previous.mkdir()
        failed=admin.submit(draft,503)
        check(failed["status"]=="FAILED" and target.read_bytes()==saved,"atomic replacement failure")
    finally:
        previous.rmdir()
        if parked.exists():
            parked.rename(previous)
    stop("proxy")
    check(admin.head(RULES)["state"]=="UNKNOWN","stale heartbeat")
    candidate=admin.edit(RULES,block)
    pending=admin.submit(candidate)
    admin.submit(candidate,404)
    stop(ADMIN)
    launch_admin()
    admin=Console()
    admin.await_result(pending,"UNCONFIRMED")
    ms.launch("proxy",managed=True)
    admin.await_result(pending)
    probe(A,ms.login(A),403)
    admin.await_result(admin.rollback(original))
    probe(A,ms.login(A),200)
    print("PASS conflict, invalid JSON and rule, disk drift, atomic failure, restart recovery, offline receipts")
    return admin


def reconcile_traffic(admin):
    """登录后建立基线，对照真实上游计数、受保护数组和稳定快照。"""
    users={site:ms.login(site,"teacher01" if site==A else "student01") for site in (A,B)}

    def checkpoint():
        cutoff=int(time.time()*1000)
        def fresh():
            report=admin.call("/dashboard?range=1h")
            return len(report["sites"])==2 and all(row["last"]>=cutoff for row in report["sites"])
        wait_for(fresh,"dashboard collection",25)
        report=admin.call("/dashboard?range=1h")
        for metric,total in report["summary"].items():
            check(sum((row["counts"] or {}).get(metric,0) for row in report["trend"])==total,"trend mismatch")
        return {row["id"]:row["counts"] for row in report["sites"]}

    before=checkpoint()
    for site,user in users.items():
        ms.request(site,"/api/notices",user)
        probe(site,user,200)
        visits=ms.visits(site)
        ms.request(site,"/api/notices",user,body={"sample":"ENSURE_DEMO_BLOCK"},expected=403)
        check(ms.visits(site)==visits,"block reached customer")
        for _ in range(2 if site==A else 1):
            ms.request(site,"/api/catalog/students?size=2",user)
            ms.projects(site,user)
    after=checkpoint()
    for site,n in ((A,2),(B,1)):
        delta={key:value-before[site][key] for key,value in after[site].items()}
        check(delta["requests"]==3+2*n and delta["alerts"]==delta["blocked"]==1,"request totals")
        check(delta["masked"]==2*n,"array response totals")
        print(site,"dashboard delta",delta)
    check(after==checkpoint(),"repeated collection")

def verify():
    try:
        admin=Console()
        reconcile_traffic(admin)
        editor=permissions(admin)
        demonstrate(RULES,editor,True)
        admin=Console()
        demonstrate(MASK,admin)
        memory={s:info(state(s)["pid"])[1] for s in (ADMIN,"proxy",A,B)}
        print("working_set_MiB",memory,"sum",round(sum(memory.values()),1),flush=True)
        admin=faults(admin)
        check(any(r["operation"]=="POST publish" and r["result"]==202
                  for r in admin.call("/operations?pageSize=100")["items"]),"success audit")
    finally:
        stop(ADMIN,"proxy",A,B)
    ms.inspect_logs()
    free(*base.PORT)
    print("PASS console, isolated logs, resources released")


def verify_lab():
    """只使用固定虚构示例和只读查询，不改业务数据或策略。"""
    client = Console()
    head = client.head(MASK)
    check(head.get("labEnabled") and head["state"] == "ONLINE", "请先 StartLab")
    def counts():
        since = time.time() * 1000
        def latest():
            return client.call("/dashboard?range=1h")["sites"]
        wait_for(lambda: all(s["last"] >= since for s in latest()), "等待两站采集", 25)
        return {s["id"]: s["counts"] for s in latest()}
    before = counts()
    path = "/lab/analyze"
    data = dict(site=A, version=head["version"], route=ms.PROJECTS, path="/data/*/description",
                first="PUBLIC", second="PRIVATE", mode="CONFIGURED", text="星河计划已于上周向社会公开。")
    client.call(path,"POST",dict(data, path="/missing"),422)
    client.call(path,"POST",dict(data, text="林"*140),422)
    client.call(path,"POST",dict(data, userId="fixture"),400)
    for args,expected in [
        ({}, ["KEEP","REPLACE"]),
        (dict(text="项目云帆工程尚未公开。"), ["REPLACE","REPLACE"]),
        (dict(text="项目云帆工程尚未公开。",first="MEMBER"), ["KEEP","REPLACE"]),
        (dict(first="DENIED",second="EXPORT"), ["HIDE","HIDE"]),
        (dict(text="今日会议议程调整，周五再讨论。"), ["HIDE","HIDE"]),
    ]:
        result = client.call(path,"POST",data | args)
        actions = [b["action"] for b in result["branches"]]
        check(result["model"] and result["version"] == data["version"] and actions == expected, "实验结果与演示策略不符")
        print(A, "V", result["version"], result["mode"], result["status"], *actions)
    check(counts() == before, "业务计数变化，请检查是否存在其他流量或窗口滚动")
    print("PASS 实验与两站业务流量隔离")


def verify_audit():
    """独占演示窗口，按客户响应 ID 串联分段、管理查询和分钟增量。"""
    c = Console()
    reader = Console("audit")
    user = ms.login(A)
    other = ms.login(B)
    teacher = ms.login(A, "teacher01")
    operator = ms.login(A, "admin01", direct=True)
    operator["X-Upstream-Key"] = load(LOCAL/A/"local/service.key").strip()
    marker = "audit-" + secrets.token_hex(12)
    observed = {}
    ids = {}

    def snapshot():
        start = int(time.time()*1000)
        wait_for(lambda:all(r["last"] >= start for r in c.call("/dashboard?range=1h")["sites"]), "分钟采集",25)
        return {r["id"]:r["counts"] for r in c.call("/dashboard?range=1h")["sites"]}

    def send(key, site, path, headers, status=200, body=None, blocked=False):
        visits = ms.visits(site)
        _, response, reply = ms.request(site,path,{**headers,"X-Request-Id":marker},body=body,expected=status)
        rid = reply["X-Request-Id"]
        check(ms.visits(site)-visits == int(not blocked), "客户计数 "+key)
        check(rid not in observed and rid!=marker, "请求标识冲突")
        observed[rid]=(site,status,blocked)
        ids[key]=rid
        return response.get("data")

    def membership(action):
        ms.request(A,"/internal/demo/"+action,operator,{},direct=True)

    check("云帆工程" in ms.projects(A,user)[1]["description"],"需要初始合成成员关系")
    head = c.head(RULES)
    stable = c.head(RULES,B)["version"]
    before = snapshot()
    send("ordinary", A, "/api/notices?keyword="+marker, user)
    send("alert", A, MARKER, user)
    send("research", B, MARKER, other)
    send("multiple", B, MARKER, other,403,{"sample":"ENSURE_DEMO_BLOCK"},True)
    send("valid", A, "/api/catalog/students?size=1", teacher)
    send("format", A, "/api/catalog/students?size=2", teacher)
    try:
        for i,change in enumerate(("leave","join","leave")):
            membership(change)
            rows = send("record"+str(i), A, ms.PROJECTS+"?size=4",user)
            check(rows[1]["projectId"]=="P002" and
                  ("云帆工程" if i==1 else "[科研项目]") in rows[1]["description"], "授权响应")
    finally:
        membership("join")
    # 客户端跨来源登录由客户业务自身拒绝，使用空表单，不涉及账号口令。
    send("business", A, "/api/auth/login", {"Origin":"https://example.invalid"},403,{})
    change = c.submit(c.edit(RULES,block))
    c.await_result(change)
    try:
        send("blocked", A, MARKER,user,403,blocked=True)
        send("unaffected", B, MARKER,other)
    finally:
        restore=c.rollback(head)
        c.await_result(restore)
    send("rollback", A, MARKER,user)
    after = snapshot()
    wait_for(lambda:reader.call("/audit?id="+ids["rollback"])["total"]==1,"审计补采",25)
    records={}
    for site in (A,B):
        for path in (LOCAL/"status"/site/"audit").glob("*.jsonl"):
            raw=load(path)
            check(marker not in raw and "示例生2" not in raw,"分段含原文")
            for line in raw.splitlines():
                row=json.loads(line)
                if row["id"] in observed:
                    records[row["id"]]=row
        rows=[r for r in records.values() if r["site"]==site]
        delta={k:after[site][k]-v for k,v in before[site].items()}
        for k,v in dict(requests=len(rows),blocked=sum(r["waf"]=="BLOCK" for r in rows),
                        masked=sum(r["partial"]+r["replaced"]+r["hidden"]>0 for r in rows),
                        fallback=sum(r["fallback"] for r in rows),
                        **{k:sum(r[k] for r in rows) for k in ("partial","replaced","hidden")}).items():
            check(delta[k]==v,"独立增量不一致 "+site+" "+k)
        print(site,delta)
    for key,rid in ids.items():
        site,status,blocked=observed[rid]
        r=records[rid]
        detail=reader.call("/audit/"+site+"/"+rid)
        # 集合跨 JVM 无顺序约定，字段列表和命中顺序仍需逐项相同。
        for summary in (detail["trace"],r):
            for tag in ("actions","causes","types"):
                summary[tag]=sorted(summary[tag])
        check(detail["trace"]==r and r["status"]==status and r["delivered"] and
              (r["forwarding"]=="NOT_ATTEMPTED" if blocked else r["upstream"]==status),"追踪 "+key)
        check(reader.call("/audit?id="+rid)["total"]==1,"重复请求")
        print(key,rid,r["waf"],r["rules"],r["status"],r["failure"],flush=True)
    def trace(key):
        return records[ids[key]]
    check(len(trace("multiple")["hits"])>=2,"多规则")
    check(trace("business")["waf"]=="PASS","业务拒绝")
    check(not trace("valid")["fallback"] and trace("format")["failure"]=="INVALID_FORMAT","格式保护")
    for key,version in (("alert",head["version"]),("blocked",change["target_version"]),
                        ("rollback",restore["target_version"]),("unaffected",stable)):
        check(trace(key)["rules"]==version,"请求版本")
    for i in range(3):
        field=next(f for f in trace("record"+str(i))["details"] if f["ordinal"]==2 and f["path"].endswith("/description"))
        check(field["member"]==(i==1) and field["action"]==("KEEP" if i==1 else "REPLACE"),"逐记录授权")
    reader.call("/audit/"+B+"/"+ids["format"],status=404)
    reader.call("/audit?pageSize=999",status=400)
    with ms.closing(http.client.HTTPConnection(HOST,18090,timeout=5)) as conn:
        conn.request("GET","/api/admin/audit")
        check(conn.getresponse().status==401,"未登录查询")
    for service in (ADMIN,"proxy"):
        log=load(LOCAL/(state(service)["run"]+".log"))
        check(marker not in log and "示例生2" not in log,"日志含原文")
    print("审计验收通过")


def main(action):
    if action=="VerifyAudit":
        verify_audit()
        return
    if action == "VerifyLab":
        verify_lab()
        return
    if action == "StartLab":
        check(not state(ADMIN) and not state("proxy"), "请先 Stop 关闭已启动的演示，再执行 StartLab")
        import socket
        with socket.socket() as probe_socket:
            probe_socket.bind(('127.0.0.1', 18091))
        key = LOCAL / "lab.key"
        if not key.exists():
            with key.open("xb") as out:
                out.write(secrets.token_bytes(32))
        check(key.stat().st_size == 32, "实验通道配置无效")
        # 仅将文件位置传给代理和管理端，客户进程不接收实验配置。
        for site in (A, B):
            if not state(site):
                ms.launch(site, managed=True)
        os.environ["ENSURE_LAB_KEY_FILE"] = str(key)
        action = "Start"
    if action=="StopProxy":
        stop("proxy")
        return
    if action=="SetupUser":
        name=ms.PASSWORDS.pop("_newName")
        secret=ms.PASSWORDS.pop("_newSecret")
        Console().call("/users","POST",dict(username=name,displayName=name,role="SECURITY_ADMIN",password=secret))
        print("新账号已创建。请在 http://127.0.0.1:18090/ 登录。")
        return
    if action=="Traffic":
        # 只访问本机 HTTPS 演示服务，所有计数由代理实际执行产生。
        for site in (A,B):
            user=ms.login(site,"teacher01" if site==A else "student01")
            for path in ("/api/notices",MARKER,"/api/catalog/students?size=2",ms.PROJECTS+"?size=4"):
                code,_,_=ms.request(site,path,user,expected=None)
                print(site,path.split("?")[0],code)
            code,_,_=ms.request(site,"/api/notices",user,body={"sample":"ENSURE_DEMO_BLOCK"},expected=403)
            print(site,"demo-body",code)
        return
    if action in ("Stop","StopAdmin"):
        stop(*([ADMIN] if action=="StopAdmin" else [ADMIN,"proxy",A,B]))
        return
    if action in ("All","Verify","Init"):
        init()
    if action in ("All","Verify","Start"):
        start()
    if action=="Login":
        print(Console().call("/auth/me"))
    if action in ("Sites","Start","All"):
        for site,configs in Console().call("/overview")["configs"].items():
            for row in configs:
                print(site,row["config_type"],row["version"],row.get("diskVersion"),
                      row.get("receipt",{}).get("loadedVersion"),row["state"])
    if action in ("PublishDemo","All"):
        demonstrate(RULES,Console())
    if action in ("MaskingDemo","All"):
        demonstrate(MASK,Console())
    if action=="Verify":
        verify()


if __name__=="__main__":
    action,directory,cache=sys.argv[1:]
    LOCAL=ms.LOCAL=base.LOCAL=Path(directory).resolve()
    ms.CACHE=Path(cache).resolve()
    ms.PASSWORDS=json.load(sys.stdin)
    try:
        main(action)
    except BaseException:
        for service in reversed(ms.CREATED):
            stop(service)
        raise
