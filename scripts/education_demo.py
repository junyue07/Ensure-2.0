"""仅供本机的离线 HTTP 验收客户端。服务端只运行两个正式 Java JAR。"""
import csv
import ctypes as ct
import hashlib
import http.client
import json
import math
import os
from pathlib import Path
import re
import secrets
import socket
import subprocess
import sys
import time
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from urllib.parse import quote

ROOT = Path(__file__).resolve().parents[1]
LOCAL = ROOT / "config/local/education"
SCHOOL = ROOT / "examples/education-server"
HOST = "127.0.0.1"
PORT = {"school": 19093, "proxy": 18083}
NAMES = ["student01", "teacher01", "member01", "member02", "admin01"]
HIDDEN = "[已隐藏]"
SENSITIVE = set()
KERNEL = ct.WinDLL("kernel32", use_last_error=True)
KERNEL.OpenProcess.restype = ct.c_void_p


def check(condition, reason):
    if not condition:
        raise RuntimeError(reason)


def load(path):
    return Path(path).read_text(encoding="utf8")


def write(path, value):
    path = LOCAL / path
    temp = path.with_suffix(".tmp")
    temp.write_text(value if isinstance(value, str) else json.dumps(value, ensure_ascii=False), encoding="utf8")
    temp.replace(path)


def info(pid):
    # 同时读取创建时间和工作集，避免 PID 回收后误判归属。
    ptr = KERNEL.OpenProcess(0x410, False, pid)
    if not ptr:
        return None
    handle = ct.c_void_p(ptr)
    try:
        ticks = [ct.c_ulonglong() for _ in range(4)]
        counters = (ct.c_size_t * 10)()
        code = ct.c_uint()
        if not KERNEL.GetExitCodeProcess(handle, ct.byref(code)) or code.value != 259:
            return None
        check(KERNEL.GetProcessTimes(handle, *(ct.byref(t) for t in ticks)), "process times")
        check(ct.windll.psapi.GetProcessMemoryInfo(handle, counters, ct.sizeof(counters)), "working set")
        return ticks[0].value, round(counters[2] / 1048576, 1)
    finally:
        KERNEL.CloseHandle(handle)


def state(service):
    path = LOCAL / (service + ".json")
    if not path.exists():
        return None
    data = json.loads(load(path))
    check(re.fullmatch("[0-9a-f]{32}", data["run"]), "invalid run ID")
    proc = info(data["pid"])
    return data if proc and proc[0] == data["created"] else None


def busy(service):
    with socket.socket() as sock:
        sock.settimeout(0.3)
        return sock.connect_ex((HOST, PORT[service])) == 0


def free(*services):
    for service in services:
        check(not state(service) and not busy(service), f"{service} already running or port occupied")


START_DEADLINE = None


def wait_for(test, label, seconds=15):
    end = time.monotonic() + seconds
    if START_DEADLINE is not None:
        end = min(end, START_DEADLINE)
    while time.monotonic() < end:
        if test():
            return
        time.sleep(.12)
    raise RuntimeError("timeout: " + label)


def stop(*services):
    for service in services or ("proxy", "school"):
        data = state(service)
        if data:
            # 仅通知本次脚本持有随机停止文件的进程，不根据端口杀进程。
            (LOCAL / (data["run"] + ".stop")).touch()
            wait_for(lambda: not state(service), service + " shutdown", 35)
            check(not busy(service), "port still in use")
            print(service, "stopped", flush=True)


def settings(mode, ttl=1800, timeout=1000, bad_key=False, missing=False, invalid=False):
    remote = mode in ("C","remote-rule")
    protected = mode in ("B", "rule")
    props = load("config/proxy-education" + ("-remote" if remote else "-ai" if protected else "") + ".example.properties")
    rules = json.loads(load("config/rules-security.example.json"))
    if mode == "plain":
        rules["rules"] = []
    write("rules.json", rules)
    props = props.replace("config/rules-security.example.json", "config/local/education/rules.json")
    if invalid:
        props = props.replace("proxy.port=18083", "proxy.port=-1")
    if protected:
        auth = json.loads(load("config/auth-education.example.json"))
        auth["sessionSeconds"] = ttl
        write("auth.json", auth)
        props = props.replace("config/auth-education.example.json", "config/local/education/auth.json")
    if protected or remote:
        if bad_key:
            write("invalid.key", "http://127.0.0.1:19093\n" + secrets.token_urlsafe(32))
            props = props.replace("/origin.key", "/invalid.key")
        if mode in ("rule","remote-rule"):
            source = "config/masking-education-remote.example.json" if remote else "config/masking-education.example.json"
            mask = json.loads(load(source))
            del mask["sources"]
            mask["freeTextMode"] = "STRICT"
            write("rule-mask.json", mask)
            props = props.replace(source, "config/local/education/rule-mask.json")
            props = props.replace("ai.path=config/ai-tuned.example.json", "")
        else:
            ai = json.loads(load("config/ai-tuned.example.json"))
            ai.update(timeoutMs=timeout, modelDirectory=str(LOCAL / "absent" if missing else MODELS))
            write("ai.json", ai)
            props = props.replace("config/ai-tuned.example.json", "config/local/education/ai.json")
    write("proxy.properties", props)


class AccessDenied(RuntimeError):
    pass


def call(service, path, headers=None, payload=None, expected=200, conn=None):
    client = conn or http.client.HTTPConnection(HOST, PORT[service], timeout=12)
    try:
        hdr = dict(headers or {})
        body = None
        if payload is not None:
            body = payload if isinstance(payload,bytes) else json.dumps(payload).encode()
            hdr["Content-Type"] = "application/json"
        client.request("POST" if payload is not None else "GET", path, body, hdr)
        response = client.getresponse()
        raw = response.read()
        if expected==200 and response.status in (401,403):
            raise AccessDenied(f"{service} access denied: {response.status}")
        if expected is not None:
            check(response.status == expected, f"{service} {path.split('?')[0]} expected {expected} got {response.status}")
        return response.status, json.loads(raw) if raw else None, response.headers
    finally:
        if not conn:
            client.close()


def start(service, mode, *, rebuild=False, ttl=1800, expect_failure=False, **options):
    free(service)
    run = secrets.token_hex(16)
    log = LOCAL / (run + ".log")
    stop_file = LOCAL / (run + ".stop")
    env = dict(os.environ, DJL_OFFLINE="true", RUST_FLAVOR="cpu", DJL_CACHE_DIR=str(CACHE))
    if service == "school":
        cwd = SCHOOL
        args = [f"-Deducation.stopFile={stop_file}", "-jar", "target/education-server.jar",
                f"--education.ttl={ttl}"]
        if rebuild:
            args.append("--education.rebuild=true")
        if mode in ("B", "rule","C","remote-rule"):
            args.append("--education.internal-key=local/service.key")
        if mode in ("C","remote-rule"):
            args.extend(["--education.catalog=true","--education.demo-controls=true",
                         "--spring.datasource.url=jdbc:h2:file:./local/catalog;TRACE_LEVEL_FILE=0"])
    else:
        cwd = ROOT
        settings(mode, ttl=ttl, **options)
        args = [f"-Dproxy.stopFile={stop_file}", "-Densure.timings=true", "-jar", "ensure-proxy/target/ensure-proxy-2.0.0-SNAPSHOT.jar",
                "config/local/education/proxy.properties"]
    with log.open("xb") as output:
        process = subprocess.Popen(["java", "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8",
                                    "-Dstderr.encoding=UTF-8", *args], cwd=cwd, env=env, stdin=subprocess.DEVNULL,
                                   stdout=output, stderr=subprocess.STDOUT, creationflags=subprocess.CREATE_NO_WINDOW)
    write(service+".json", dict(pid=process.pid, created=info(process.pid)[0], run=run, mode=mode))
    if expect_failure:
        check(process.wait(timeout=40) != 0 and not busy(service), "expected startup rejection")
        return log

    def ready():
        check(process.poll() is None, "startup failed, see " + log.name)
        if not busy(service):
            return False
        try:
            status, result, _ = call(service, "/health", expected=None)
            return (status == 200 and "dataset" in result.get("data", {})) or (
                service == "proxy" and not busy("school") and status == 502)
        except (OSError, http.client.HTTPException):
            return False
    wait_for(ready, service + " health", 65)
    print(service, mode, "ready", PORT[service], flush=True)
    return log


def login(service, name="admin01", gateway=False):
    scope = "gateway" if gateway else "customer"
    _, result, headers = call(service, ("" if gateway else "/api") + "/auth/login",
                              payload={"username": name, "password": PASSWORDS[scope + "-" + name]})
    if gateway:
        token = result["accessToken"]
        SENSITIVE.add(token)
        return {"Authorization": "Bearer " + token}
    cookie = headers["Set-Cookie"]
    check("httponly" in cookie.lower() and "samesite=strict" in cookie.lower(), "session cookie")
    csrf = result["data"]["csrf"]
    SENSITIVE.update([cookie.split(";")[0].split("=")[1], csrf])
    return {"Cookie": cookie.split(";")[0], "X-CSRF": csrf}


def rows(service, resource, size, credentials, query="", conn=None, remote=False):
    internal = "Authorization" in credentials
    path = "/api/" + ("catalog/" if remote else "internal/" if internal else "research/" if resource == "projects" else "") + resource
    _, result, headers = call(service, path + "?size=" + str(size) + query, credentials, conn=conn)
    if internal or remote:
        check(not headers.get("X-Resource-Binding"),"binding exposed")
        check("no-store" in headers.get("Cache-Control","") and not headers.get("X-Upstream-Key"), "unsafe headers")
    return result["data"]


def compare(mode, user, resource, size, show_both):
    check(all(state(s) and state(s)["mode"] == mode for s in PORT), "start matching mode first")
    if show_both:
        raw = login("school")
        original = rows("school", resource, size, raw)
        print("customer/admin01", json.dumps(original,ensure_ascii=False))
    for name in NAMES if show_both and mode in ("B","C") else [user]:
        auth = login("proxy", name, mode == "B")
        if mode=="C" and resource=="students" and name.startswith("member"):
            call("proxy","/api/catalog/students",auth,expected=403)
            print("proxy",name,403)
            continue
        print("proxy", name, json.dumps(rows("proxy",resource,size,auth,remote=mode=="C"),ensure_ascii=False))
    if show_both:
        check(rows("school",resource,size,raw) == original, "database changed")


def scan_logs(logs):
    forbidden = SENSITIVE | set(PASSWORDS.values()) | {
        load(SCHOOL/"local/service.key").strip(), "student@example.com", "林禾", "星河计划",
        "远山智能研究院", "0000000001", "202300000002", "p1@example.com", "14000000001",
        "Bearer ", "SCHOOL=", "sample' UNION SELECT ", "<svg onload="}
    for path in logs:
        text = load(path)
        check(not any(value in text for value in forbidden), "sensitive log " + path.name)


def fingerprint(data):
    return hashlib.sha256(json.dumps(data, sort_keys=True).encode()).digest()


def measure(service, auth, resource, size, concurrent, mode, init, timing=None):
    # 不按 HTTP 200 算成功。先验证预热基准，随后完整比对每份 JSON，保护回退另计。
    original = rows("school",resource,size,login("school"))
    remote = mode in ("C","remote-rule")
    expected = rows(service,resource,size,auth,remote=remote)
    if timing and mode in ("B","C"):
        # 冷启动可能触发超时，先得到一份可用的校验参照，不能把隐藏回退当作成功参照。
        for _ in range(2):
            if not any(x.get("remark",x.get("description"))==HIDDEN for x in expected):
                break
            print("preflight fallback",mode,resource,size,flush=True)
            expected = rows(service,resource,size,auth,remote=remote)
    if mode in ("B","rule","C","remote-rule"):
        for source, item in zip(original, expected, strict=True):
            field = "remark" if resource == "students" else "description"
            if resource == "students":
                check(item["phone"] == HIDDEN and "*" in item["studentId"], "student policy")
            if mode in ("rule","remote-rule"):
                check(item[field] == HIDDEN, "strict policy")
            else:
                check(item[field] != HIDDEN, "warmup fallback")
                if resource == "students" or item["projectId"] != "P001":
                    check(source[field] != item[field], "unmasked response")
    else:
        check(original == expected, "unexpected proxy changes")
    reference = fingerprint(expected)

    def worker(count):
        samples = []
        with closing(http.client.HTTPConnection(HOST, PORT[service], timeout=12)) as conn:
            for _ in range(count):
                begin = time.perf_counter()
                try:
                    result = rows(service,resource,size,auth,conn=conn,remote=remote)
                    outcome = "ok" if fingerprint(result) == reference else (
                        "fallback" if any(x.get("remark",x.get("description")) == HIDDEN for x in result) else "error")
                except AccessDenied:
                    outcome = "denied"
                except (RuntimeError,OSError,http.client.HTTPException,ValueError):
                    conn.close()
                    outcome = "error"
                samples.append((1000*(time.perf_counter()-begin), outcome))
        return samples

    with ThreadPoolExecutor(concurrent) as pool:
        list(pool.map(worker,[8//concurrent]*concurrent))
        if timing:
            log, admin = timing
            if remote:
                prior = counts(admin)
            offset = log.stat().st_size
        start_time = time.perf_counter()
        total = 40 if timing else 100
        results = sum(pool.map(worker,[total//concurrent]*concurrent),[])
        elapsed = time.perf_counter()-start_time
    latencies = sorted(t for t,_ in results)
    totals = [sum(s==status for _,s in results) for status in ("ok","fallback","error")]
    memory = [info(state(s)["pid"])[1] if state(s) else 0 for s in PORT]
    extra = []
    if timing:
        calls = counts(admin)["calls"]-prior["calls"] if remote else 0
        with log.open("rb") as stream:
            stream.seek(offset)
            lines = stream.read().decode("utf8",errors="replace")
        def samples(key):
            return sorted(int(x)/1000 for x in re.findall(key+r"=(\d+)",lines))
        grant = samples("authUs")
        ai = samples("inferenceUs")
        def quantiles(items):
            return [items[math.ceil(p*len(items))-1] if items else "" for p in (.5,.95,.99)]
        extra = [calls,calls/total,len(grant),*quantiles(grant),len(ai),*quantiles(ai),
                 sum(s=="denied" for _,s in results)]
    else:
        totals[2] += sum(s=="denied" for _,s in results)
    return [resource,size,concurrent,len(results),*totals,
            *(round(latencies[math.ceil(p*len(results))-1],2) for p in (.50,.95,.99)),
            round(totals[0]/elapsed,2),*memory,round(sum(memory),1),init,*extra]


def benchmark():
    path = LOCAL / ("benchmark-" + time.strftime("%Y%m%d-%H%M%S") + ".csv")
    print(path.name,flush=True)
    logs = []
    with path.open("x",encoding="utf8",newline="") as out:
        writer = csv.writer(out)
        writer.writerow("mode,resource,size,concurrency,total,normal,fallback,error,p50_ms,p95_ms,p99_ms,effective_rps,school_MiB,proxy_MiB,sum_MiB,init_ms".split(","))
        for label, mode in zip("ABCDE",["direct","plain","A","rule","B"]):
            logs.append(start("school", mode))
            service = "school" if mode=="direct" else "proxy"
            init = 0
            if service=="proxy":
                logs.append(start("proxy", mode))
                if mode=="B":
                    init = int(re.search(r"AI initMs=(\d+)",load(logs[-1]))[1])
            auth = login(service,"student01",True) if mode in ("rule","B") else login(service)
            for resource in ("students","projects"):
                for size in (1,4):
                    for concurrency in (1,4):
                        record = [label,*measure(service,auth,resource,size,concurrency,mode,init)]
                        writer.writerow(record)
                        out.flush()
                        print(*record,flush=True)
            stop()
    scan_logs(logs)



def health():
    return call("school", "/health")[1]["data"]


def request_checks(log):
    direct, through = login("school"), login("proxy")
    report = []
    for label, phrase, status, event, rule in [
        ("中文","中文",200,None,None),("特殊符号","A+B",200,None,None),
        ("SQL","sample' UNION SELECT ",403,"RULE_BLOCK","sql-query-upper"),
        ("XSS","<svg onload=",403,"RULE_BLOCK","xss-query-svg"),
        ("相对路径","../fixture",200,"RULE_ALERT","path-single-slash"),
        ("路径上溯","../../fixture",403,"RULE_BLOCK","path-double-slash"),
        ("多行参数","segment\r\nnext",200,"RULE_ALERT","param-line")]:
        path = "/api/notices?page=1&size=4&keyword="+quote(phrase,safe="")
        raw = call("school",path,direct)
        before = health()["requests"]
        code, reply, headers = call("proxy",path,through,expected=status)
        delta = health()["requests"]-before
        check(delta == int(status==200),label+" upstream visits")
        if status == 200:
            check(reply == raw[1],label+" body")
        rid = headers["X-Request-Id"]
        check(rid,"missing correlation ID")
        def events():
            return [line for line in load(log).splitlines() if "securityEvent=" in line and rid in line]
        if event:
            wait_for(lambda: any("eventType="+event in line and "ruleId="+rule+"," in line
                                 for line in events()),label+" audit")
        else:
            check(reply["data"] and not events(),"normal search")
        report.append([label,raw[0],code,event,delta])
    limited = json.loads(load("config/rules-rate-limit.example.json"))
    limited["rateLimit"].update(windowSeconds=2,routes={"/api/notices":"notices"})
    limited["ban"].update(baseBanSeconds=2,maxBanSeconds=2)
    limited["rules"] = json.loads(load("config/rules-security.example.json"))["rules"]
    limited["version"] = 20
    write("rules.json",limited)
    wait_for(lambda: "version=20 " in load(log),"rule reload")
    write("rules.json","{")
    wait_for(lambda: "保留版本 20" in load(log),"invalid rule rollback")
    for code in [200,200,429,403,200]:
        raw = call("school","/api/notices",direct)
        before = health()["requests"]
        _, result, headers = call("proxy","/api/notices",through,expected=code)
        delta = health()["requests"]-before
        check(delta==int(code==200),"rate control visits")
        if code==429:
            check(int(headers["Retry-After"])>0,"retry interval")
            rid = headers["X-Request-Id"]
            for kind in ("RATE_LIMITED","IP_BANNED"):
                wait_for(lambda: any(rid in s and "eventType="+kind in s for s in load(log).splitlines()),kind)
        if code==403:
            check(result["code"]=="BANNED","ban code")
            time.sleep(2.3)
        report.append(["频率",raw[0],code,result["code"],delta])
    valid = json.loads(load("config/rules-security.example.json"))
    valid["version"] = 21
    write("rules.json",valid)
    wait_for(lambda:"version=21 " in load(log),"rule recovery")
    for _ in range(4):
        call("proxy","/api/notices",through)
    call("proxy","/api/auth/logout",through,{})
    call("proxy","/api/auth/me",through,expected=401)
    write("verification.json",report)
    print(report,flush=True)


def customer_checks():
    student = login("school","student01")
    call("school","/api/students/2",dict(student, **{"X-Role":"ADMIN"}),expected=403)
    call("school","/api/research/projects/P002",student,expected=403)
    member = login("school","member01")
    call("school","/api/research/projects/P002/members",member)
    call("school","/api/research/projects/P003/members",member,expected=403)
    call("school","/api/internal/projects",member,expected=403)
    call("school","/api/students/search?keyword="+quote("林"),student)
    call("school","/api/research/projects/search?keyword="+quote("星河"),student)
    call("school","/api/students?page=-1",student,expected=400)
    call("school","/api/auth/login",payload={"username":"student01","password":"invalid"},expected=401)
    admin = login("school")
    for what, total in [("students",20),("projects",12)]:
        records = sum((rows("school",what,8,admin,"&page="+str(i)) for i in range(1,4)),[])
        check(len(records)==total,"database count")
    return rows("school","projects",4,admin)


def masking_checks(log):
    raw = login("school")
    original = rows("school","projects",8,raw)
    students = rows("school","students",4,raw)
    call("school","/api/internal/projects",raw,expected=403)
    call("school","/api/internal/students",{"X-Upstream-Key":"invalid"},expected=403)
    call("proxy","/api/internal/projects",raw,expected=401)
    call("proxy","/api/internal/students",{"Authorization":"Bearer "+secrets.token_urlsafe(32)},expected=401)
    users = {name:login("proxy",name,True) for name in NAMES}
    caller = users["student01"]
    call("proxy","/api/research/projects/P002",caller,expected=404)
    call("proxy","/api/internal/projects?size=9",caller,expected=502)
    fake = {**raw,**caller,"X-Role":"ADMIN","X-Published":"true","X-Upstream-Key":"invalid"}
    protected = rows("proxy","students",4,fake)
    for source, row in zip(students,protected,strict=True):
        sid = source["studentId"]
        check(row["studentId"] == sid[:2]+"*"*(len(sid)-4)+sid[-2:],"ID mask")
        check(row["phone"] == HIDDEN and row["email"] != source["email"]
              and row["name"] != source["name"] and row["profile"]["college"] != source["profile"]["college"],
              "nested fields")
    check("林禾" not in protected[0]["remark"] and "student@example.com" not in protected[0]["remark"]
          and "[科研项目]" in protected[0]["remark"] and "[科研机构]" in protected[1]["remark"]
          and "🧭" in protected[2]["remark"] and protected[3]["remark"].count("[科研项目]")==2,
          "free text, supplementary code point or repeated mention")
    expected = {}
    for name, credentials in users.items():
        data = rows("proxy","projects",4,credentials)
        visible = {i+1 for i,item in enumerate(data) if item == original[i]}
        grants = {"member01":{1,2},"member02":{1,3},"admin01":{1,2,3,4}}
        check(visible == grants.get(name,{1}) and all(
            i+1 in visible or "[科研项目]" in x["description"] for i,x in enumerate(data)),name+" grants")
        expected[name] = data
        print(name, sorted(visible),flush=True)
    check(rows("proxy","projects",4,fake)==expected["student01"],"spoofed header")
    member = users["member01"]
    extra = rows("proxy","projects",8,member)
    check(extra[1]==original[1] and "[科研项目]" in extra[4]["description"]
          and "[科研项目]" in extra[5]["description"],"same name or model overgrant")
    check(rows("proxy","projects",4,member,"&order=desc&page=3")==extra[:4][::-1],"array order")
    with ThreadPoolExecutor(4) as pool:
        def isolated(name):
            check(rows("proxy","projects",4,users[name]) == expected[name],"concurrent identity")
        list(pool.map(isolated,NAMES*3))
    check(rows("school","projects",8,raw)==original and rows("school","students",4,raw)==students,"raw database")
    for label in ("DISCLOSED","UNDISCLOSED","PLANNED","UNKNOWN"):
        check("disclosure="+label in load(log),"AI state "+label)
    call("proxy","/auth/logout",member,b"")
    call("proxy","/auth/me",member,expected=401)


def verify():
    logs = []

    def launch(service, mode="A", **options):
        log = start(service,mode,**options)
        logs.append(log)
        return log

    launch("school")
    original = customer_checks()
    database = health()["dataset"]
    log = launch("proxy")
    call("proxy","/api/students",expected=401)
    student = login("proxy","student01")
    call("proxy","/api/auth/me",student)
    call("proxy","/api/students/2",student,expected=403)
    check(len(rows("proxy","students",4,student))==1,"customer authorization")
    request_checks(log)
    stop("school")
    call("proxy","/api/notices",student,expected=502)
    launch("school",ttl=2)
    check(database==health()["dataset"] and original==rows("proxy","projects",4,login("proxy")),"persistent DB")
    auth = login("proxy")
    time.sleep(2.3)
    call("proxy","/api/auth/me",auth,expected=401)
    stop()
    launch("proxy")
    call("proxy","/health",expected=502)
    stop()
    check("proxy.port" in load(launch("proxy",invalid=True,expect_failure=True)),"port validation")
    check("AI 初始化失败" in load(launch("proxy","B",missing=True,expect_failure=True)),"missing models")
    launch("school","B")
    # 切换期间即使业务端开启了内部数据源，透传模式也不允许客户端注入保留头。
    launch("proxy")
    call("proxy","/api/internal/projects",{"X-Upstream-Key":load(SCHOOL/"local/service.key").strip()},expected=403)
    stop("proxy")
    log = launch("proxy","B")
    masking_checks(log)
    stop("proxy")
    launch("proxy","rule",ttl=2,bad_key=True)
    auth = login("proxy",gateway=True)
    _, result, _ = call("proxy","/api/internal/projects",auth,expected=502)
    check("data" not in result,"invalid service credential")
    time.sleep(2.3)
    call("proxy","/auth/me",auth,expected=401)
    stop("proxy")
    log = launch("proxy","B",timeout=1)
    data = rows("proxy","projects",4,login("proxy",gateway=True))
    check(len(data)==4 and all(x["description"]==HIDDEN for x in data),"timeout must protect")
    stop()
    check(re.search(r"timeouts=[1-9]",load(log)),"no actual timeout")
    scan_logs(logs)
    free(*PORT)
    print("PASS: HTTP, lifecycle, persistence, access, audit, fail-closed, isolation and log checks")



def controller():
    # 只用于隔离的客户测试库。网关不持有客户管理员会话。
    return {**login("school"), "X-Upstream-Key": load(SCHOOL/"local/service.key").strip()}


def change(admin, operation):
    call("school","/internal/demo/"+operation,admin,{})


def counts(admin):
    return call("school","/internal/security/counts",admin)[1]


def catalog(auth, size=4, query="", conn=None):
    return rows("proxy","projects",size,auth,query,conn,True)


def membership(student, admin):
    before = catalog(student)
    check(before[1]["description"]=="项目[科研项目]尚未公开。","unexpected original member")
    try:
        change(admin,"join")
        during = catalog(student)
        check(during[1]["description"]=="项目云帆工程尚未公开。","new membership")
        check(during[:1]+during[2:]==before[:1]+before[2:],"other records changed")
    finally:
        change(admin,"leave")
    after = catalog(student)
    check(before==after,"membership not restored")
    transitions = [data[1]["description"] for data in (before,during,after)]
    print("P002",*transitions,sep=" → ",flush=True)
    write("membership.json",transitions)


def verify_remote():
    logs = [start("school","C"), start("proxy","C")]
    path = "/api/catalog/projects"
    check("auth.path=" not in load(LOCAL/"proxy.properties") and not any(
        key.startswith("gateway-") for key in PASSWORDS),"unexpected local accounts")
    for route in ("/auth/login","/internal/security/authorize","/api/internal/projects","/api/research/projects"):
        call("proxy",route,expected=404)
    call("proxy",path,expected=401)
    call("proxy",path,{"Cookie":"SCHOOL=invalid"},expected=401)
    call("proxy",path,{"Cookie":"SCHOOL="+"x"*32},expected=401)
    users = {name:login("proxy",name) for name in NAMES}
    student = users["student01"]
    admin = controller()
    original = rows("school","projects",8,admin)
    original_students = rows("school","students",4,admin)
    call("school",path,student,expected=403)
    call("school","/internal/security/authorize",student,{},403)
    call("school","/internal/security/authorize",{"X-Upstream-Key":admin["X-Upstream-Key"]},{},401)
    call("school","/internal/demo/join",student,{},403)
    call("proxy",path,{"Cookie":student["Cookie"]+"; "+users["admin01"]["Cookie"]},expected=401)
    call("proxy",path,{**student,"Authorization":"invalid"},expected=401)
    call("proxy","/api/notices",student)
    call("proxy","/api/notices?keyword="+quote("../../fixture",safe=""),student,expected=403)
    check(len(rows("proxy","students",4,student,remote=True))==1,"student visibility")
    data = rows("proxy","students",4,users["teacher01"],remote=True)
    check(len(data)==4 and all(r["phone"]==HIDDEN and "*" in r["studentId"] for r in data)
          and data[3]["remark"].count("[科研项目]")==2,"student masking")
    call("proxy","/api/catalog/students",users["member01"],expected=403)
    expected = {}
    with closing(http.client.HTTPConnection(HOST,PORT["proxy"],timeout=12)) as conn:
        for name,auth in users.items():
            result = catalog(auth,conn=conn)
            if not expected:
                first_socket = conn.sock
            check(conn.sock is first_socket and first_socket is not None,"connection changed")
            visible = [n+1 for n,item in enumerate(result) if item==original[n]]
            check(visible=={"admin01":[1,2,3,4],"member01":[1,2],"member02":[1,3]}.get(name,[1]),"authorization "+name)
            print(name,visible,flush=True)
            expected[name]=result
    check(catalog({**student,"X-Upstream-Key":"invalid","X-Role":"ADMIN","X-User-Id":"5",
                   "X-Published":"true","X-Project-Member":"true"})==expected["student01"],"identity spoof")
    for size in (1,4,8):
        prior=counts(admin)
        data=catalog(users["member01"],size)
        current=counts(admin)
        check(len(data)==size and all(current[k]-prior[k]==1 for k in ("calls","batches")),"batch count")
        print(size,"records: 1 authorization, 1 resource SQL")
    check(data[1]==original[1] and "[科研项目]" in data[4]["description"]
          and "[科研项目]" in data[5]["description"],"resource ID isolation")
    check(catalog(users["member01"],4,"&order=desc&page=3")==data[:4][::-1],"order")
    with ThreadPoolExecutor(4) as pool:
        def isolated(name):
            check(catalog(users[name])==expected[name],"parallel session isolation")
        list(pool.map(isolated,NAMES*3))
    pid=state("proxy")["pid"]
    config=load(LOCAL/"proxy.properties")
    membership(student,admin)
    def publication():
        _, reply, headers = call("proxy",path+"?size=4",student)
        rid = headers["X-Request-Id"]
        def statuses():
            return {status for line in load(logs[-1]).splitlines()
                    if rid in line and "eventType=SENSITIVE_DETECTED" in line
                    for status in re.findall(r"disclosure=([A-Z]+)",line)}
        wait_for(lambda: statuses()=={"DISCLOSED","UNDISCLOSED","PLANNED","UNKNOWN"},"disclosure audit")
        return reply["data"]
    disclosed = publication()
    try:
        change(admin,"retract")
        hidden=publication()
        check("[科研项目]" in hidden[0]["description"] and hidden[1:]==expected["student01"][1:],"publication revoked")
    finally:
        change(admin,"publish")
    restored=publication()
    check(disclosed==restored==expected["student01"],"publication restored")
    print("P001", disclosed[0]["description"],hidden[0]["description"],restored[0]["description"],flush=True)
    try:
        change(admin,"announce")
        check(publication()==expected["student01"],"model must tighten")
    finally:
        change(admin,"withdraw")
    try:
        change(admin,"revoke")
        call("proxy",path,student,expected=403)
    finally:
        change(admin,"restore")
    check(catalog(student)==expected["student01"],"role restored")
    try:
        change(admin,"disable")
        call("proxy",path,student,expected=401)
    finally:
        change(admin,"enable")
    call("proxy",path,student,expected=401)
    fresh=login("proxy","student01")
    check(catalog(fresh)==expected["student01"],"reauth")
    call("proxy","/api/auth/logout",fresh,{})
    call("proxy",path,fresh,expected=401)
    check(pid==state("proxy")["pid"] and config==load(LOCAL/"proxy.properties"),"unexpected restart")
    check(rows("school","projects",8,admin)==original and rows("school","students",4,admin)==original_students,
          "raw records changed")
    stop("proxy")
    logs.append(start("proxy","remote-rule",bad_key=True))
    call("proxy",path,users["teacher01"],expected=403)
    call("proxy","/api/notices",users["teacher01"])
    stop("proxy")
    logs.append(start("proxy","remote-rule"))
    check(all(r["description"]==HIDDEN for r in catalog(users["member01"])),"strict rule protection")
    stop()
    scan_logs(logs)
    free(*PORT)
    print("PASS remote authorization, isolation, permissions, recovery, log checks and shutdown")



def remote_benchmark():
    path=LOCAL/("remote-"+time.strftime("%Y%m%d-%H%M%S")+".csv")
    logs=[]
    print(path.name,flush=True)
    with path.open("x",encoding="utf8",newline="") as out:
        writer=csv.writer(out)
        writer.writerow(("mode,resource,size,concurrency,total,normal,fallback,error,p50_ms,p95_ms,p99_ms,"
                         "effective_rps,school_MiB,proxy_MiB,sum_MiB,init_ms,calls,calls_per_request,"
                         "auth_samples,auth_p50_ms,auth_p95_ms,auth_p99_ms,"
                         "ai_samples,ai_p50_ms,ai_p95_ms,ai_p99_ms,denied").split(","))
        for label,mode in zip("ABCDE",["direct","A","B","remote-rule","C"]):
            logs.append(start("school",mode))
            service="school" if mode=="direct" else "proxy"
            remote=mode in ("C","remote-rule")
            init=0
            if service=="proxy":
                logs.append(start("proxy",mode))
                if mode in ("B","C"):
                    init=int(re.search(r"AI initMs=(\d+)",load(logs[-1]))[1])
            auth=login(service,"teacher01",mode=="B") if remote or mode=="B" else login(service)
            admin=controller() if remote else None
            for resource,size in (("projects",1),("projects",4),("projects",8),("students",4)):
                for concurrency in (1,4):
                    record=[label,*measure(service,auth,resource,size,concurrency,mode,init,(logs[-1],admin))]
                    writer.writerow(record)
                    out.flush()
                    print(*record,flush=True)
            stop()
    scan_logs(logs)



def main():
    global MODELS, CACHE, PASSWORDS
    action, mode, model, cache, user, resource, size = sys.argv[1:]
    MODELS, CACHE = Path(model).resolve(), Path(cache).resolve()
    PASSWORDS = json.load(sys.stdin)
    if action == "Stop":
        stop()
        return
    if action=="PermissionDemo":
        check(mode=="C" and all(state(s) and state(s)["mode"]=="C" for s in PORT),"start C first")
        membership(login("proxy","student01"),controller())
        return
    if action in ("Compare","Read"):
        compare(mode,user,resource,int(size),action=="Compare")
        return
    free(*PORT)
    keep = False
    try:
        if action in ("Init","Rebuild"):
            check(mode!="C" or action!="Rebuild","Rebuild applies only to the original customer database")
            start("school","C" if mode=="C" else "A",rebuild=action=="Rebuild")
        elif action == "Verify":
            verify_remote() if mode=="C" else verify()
        elif action == "Benchmark":
            remote_benchmark() if mode=="C" else benchmark()
        else:
            start("school",mode)
            start("proxy",mode)
            if action=="All":
                compare(mode,user,resource,int(size),True)
            keep = True
    finally:
        if not keep:
            stop()


if __name__ == "__main__":
    main()
