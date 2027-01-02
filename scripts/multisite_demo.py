"""仅访问本机独立演示 JVM。使用分站 CA 和显式 SNI，不改变系统解析或信任库。"""
import base64
import csv
import hashlib
import http.client
import json
import math
import os
import re
import secrets
import socket
import ssl
import subprocess
import sys
import time
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from pathlib import Path

import education_demo as base
from education_demo import ROOT, HOST, check, load, write, info, state, stop, wait_for, busy, free

LOCAL = base.LOCAL = ROOT / "config/local/multisite"
PORT = base.PORT = {"education": 19093, "research": 19094, "proxy": 18443, "http": 18084}
DOMAINS = {"education": "jw.example.test", "research": "research.example.test"}
A, B = DOMAINS
PROJECTS = "/api/research/projects"
JAR = "ensure-proxy/target/ensure-proxy-2.0.0-SNAPSHOT.jar"
SCHOOL_JAR = base.SCHOOL / "target/education-server.jar"
LOGS = []
PRIVATE = set()
CREATED = []
SETTINGS = "config/local/multisite/sites.json"


def certificate(directory, label, identity, san=None):
    store = label + ".p12"
    password = secrets.token_urlsafe(32)
    (directory / (label + ".pass")).write_text(password, encoding="ascii")
    env = dict(os.environ, STORE_PASS=password)
    if san:
        env["CA_PASS"] = load(directory / "ca.pass")

    def tool(*args, ca=False):
        target, key = ("ca.p12", "CA_PASS") if ca else (store, "STORE_PASS")
        cmd = ["keytool", *args, "-keystore", target, "-storetype", "PKCS12", "-storepass:env", key]
        remaining = None if base.START_DEADLINE is None else max(.1, base.START_DEADLINE-time.monotonic())
        result = subprocess.run(cmd, cwd=directory, env=env, capture_output=True, timeout=remaining)
        check(result.returncode == 0, "keytool failed " + args[0] + " " + label)

    extensions = ["-ext", "bc:c", "-ext", "ku=keyCertSign,cRLSign"] if not san else ["-ext", "SAN=" + san]
    tool("-genkeypair", "-alias", label, "-dname", "CN=" + identity, "-keyalg", "RSA",
         "-keysize", "2048", "-validity", "365", *extensions)
    if not san:
        tool("-exportcert", "-alias", label, "-rfc", "-file", "ca.pem")
        return
    tool("-certreq", "-alias", label, "-file", label + ".csr")
    tool("-gencert", "-alias", "ca", "-infile", label + ".csr", "-outfile", label + ".pem",
         "-rfc", "-validity", "180", "-ext", "SAN=" + san, "-ext", "EKU=serverAuth", ca=True)
    tool("-importcert", "-alias", "ca", "-file", "ca.pem", "-noprompt")
    tool("-importcert", "-alias", label, "-file", label + ".pem", "-noprompt")


def init(*, prepare_only=False):
    free(A, B, "proxy", "http")
    for site, host in DOMAINS.items():
        directory = LOCAL / site
        if (directory / "initialized").exists():
            continue
        directory.mkdir(exist_ok=True)
        check(not any(directory.iterdir()), "incomplete site, preserve and inspect " + site)
        (directory / "local").mkdir()
        certificate(directory, "ca", "Ensure local " + site)
        certificate(directory, "site", host, "dns:" + host)
        certificate(directory, "customer", HOST, "ip:" + HOST)
        accounts = {}
        for name in base.NAMES:
            salt = secrets.token_bytes(16)
            digest = hashlib.pbkdf2_hmac("sha256", PASSWORDS[site+"-"+name].encode(), salt, 600000)
            accounts[name] = dict(salt=base64.b64encode(salt).decode(), verifier=base64.b64encode(digest).decode())
        write(site+"/local/accounts.json", accounts)
        key = secrets.token_urlsafe(32)
        write(site+"/local/service.key", key)
        write(site+"/origin.key", f"https://{HOST}:{PORT[site]}\n{key}")
        write(site+"/application.properties", f"""server.port={PORT[site]}
server.ssl.enabled=true
server.ssl.key-store=file:./customer.p12
server.ssl.key-store-type=PKCS12
server.ssl.key-store-password=${{CUSTOMER_STORE_PASSWORD}}
server.ssl.enabled-protocols=TLSv1.3,TLSv1.2
education.catalog=true
education.demo-controls=true
education.fixture={site}
education.internal-key=local/service.key
education.list-path=/api/private/projects
education.catalog-path={PROJECTS}
spring.datasource.url=jdbc:h2:file:./local/catalog;TRACE_LEVEL_FILE=0
""")
        (directory / "initialized").touch()
    configure()
    if prepare_only:
        return
    try:
        for site in DOMAINS:
            launch(site)
    finally:
        stop(A, B)


def configure(mode="F", fault=""):
    check(not state("proxy"), "stop proxy before changing settings")
    prefix = LOCAL.relative_to(ROOT).as_posix()
    sites = json.loads(load("config/sites.example.json").replace("config/local/multisite", prefix))
    if mode in ("A", "B", "one"):
        sites["sites"] = sites["sites"][:1]
    if mode == "A":
        sites.update(redirect=False, httpsPort=0)
    for entry in sites["sites"]:
        site = entry["siteId"]
        local = f"{prefix}/{site}"
        remote = mode in ("E", "F", "one", "mixed")
        ai = remote and mode != "E" and not (mode == "mixed" and site == B)
        scheme = "http" if mode == "A" else "https"
        rules = json.loads(load("config/rules.json"))
        if mode in "ABC":
            rules["rules"] = []
        elif site == A:
            rules["rules"][1]["action"] = "BLOCK"
        write(site+"/rules.json", rules)
        props = load("config/proxy-education" + ("-remote" if remote else "") + ".example.properties")
        props = (props.replace("19093", str(PORT[site])).replace("upstream.scheme=http", "upstream.scheme="+scheme)
                 .replace("config/rules-security.example.json", local+"/rules.json")
                 .replace("/api/catalog/projects", PROJECTS))
        if mode == "A":
            entry.update(upstreamCa="", authorizationCa="")
        if remote:
            auth = json.loads(load("config/auth-remote.example.json").replace("/api/catalog/projects", PROJECTS))
            auth["origin"] = f"https://{HOST}:{PORT[site]}"
            write(site+"/auth.json", auth)
            mask = json.loads(load("config/masking-education-remote.example.json").replace("/api/catalog/projects", PROJECTS))
            if not ai:
                del mask["sources"]
                mask["freeTextMode"] = "STRICT"
                props = props.replace("ai.path=config/ai-tuned.example.json", "")
            else:
                config = json.loads(load("config/ai-tuned.example.json"))
                if site == A and fault == "timeout":
                    config["timeoutMs"] = 1
                write(site+"/ai.json", config)
                props = props.replace("config/ai-tuned.example.json", local+"/ai.json")
            write(site+"/mask.json", mask)
            props = (props.replace("config/auth-remote.example.json", local+"/auth.json")
                     .replace("config/local/education/origin.key", local+"/origin.key")
                     .replace("config/masking-education-remote.example.json", local+"/mask.json"))
        if site == A:
            other = prefix+"/research/"
            if fault == "auth":
                entry["authorizationCa"] = other+"ca.pem"
            if fault == "trust":
                entry["upstreamCa"] = other+"ca.pem"
            if fault == "name":
                props = props.replace("upstream.host="+HOST, "upstream.host=localhost")
            if fault == "key":
                entry["passwordFile"] = other+"site.pass"
            if fault == "missing":
                entry["keyStore"] = local+"/absent.p12"
            if fault == "san":
                entry["domains"] = ["wrong.example.test"]
        write(site+"/proxy.properties", props)
    write("sites.json", sites)

class LocalTLS(http.client.HTTPSConnection):
    def connect(self):
        raw = socket.create_connection((HOST, self.port), timeout=self.timeout)
        try:
            self.sock = self._context.wrap_socket(raw, server_hostname=self.host)
        except Exception:
            raw.close()
            raise


def connect(site, direct=False, plain=False, name=None, ca=None, tls12=False):
    if plain:
        return http.client.HTTPConnection(HOST, PORT["http"], timeout=10)
    context = ssl.create_default_context(cafile=str(LOCAL / (ca or site) / "ca.pem"))
    if tls12:
        context.maximum_version = ssl.TLSVersion.TLSv1_2
    return LocalTLS(name or (HOST if direct else DOMAINS[site]), PORT[site if direct else "proxy"],
                    timeout=10, context=context)


def request(site, path="/health", headers=None, body=None, expected=200, conn=None, **kwargs):
    if kwargs.get("plain") or type(conn) is http.client.HTTPConnection:
        headers = {**(headers or {})}
        headers.setdefault("Host", DOMAINS[site]+":18084")
    if conn:
        return base.call(site, path, headers, body, expected, conn)
    with closing(connect(site, **kwargs)) as client:
        return base.call(site, path, headers, body, expected, client)


def launch(service, mode="F", fault="", *, managed=False):
    proxy = service == "proxy"
    free(*(["proxy", "http"] if proxy else [service]))
    run = secrets.token_hex(16)
    log = LOCAL / (run + ".log")
    signal = LOCAL / (run + ".stop")
    options = ["java", "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8"]
    env = dict(os.environ)
    if proxy:
        if managed:
            options += [f"-Densure.status={LOCAL / 'status'}"]
        else:
            configure(mode, fault)
        cwd = ROOT
        options += [f"-Dproxy.stopFile={signal}", "-Densure.timings=true", "-jar", JAR, "--sites", str(LOCAL / "sites.json") if managed else SETTINGS]
        env.update(DJL_OFFLINE="true", RUST_FLAVOR="cpu", DJL_CACHE_DIR=str(CACHE))
    else:
        cwd = LOCAL / service
        env["CUSTOMER_STORE_PASSWORD"] = load(cwd / "customer.pass")
        options += [f"-Deducation.stopFile={signal}", "-jar", str(SCHOOL_JAR)]
        if mode in ("A","B","C","D"):
            options += ["--education.catalog=false", "--education.list-path="+PROJECTS]
        if mode == "A":
            options += ["--server.ssl.enabled=false"]
    with log.open("xb") as out:
        process = subprocess.Popen(options, cwd=cwd, env=env, stdin=subprocess.DEVNULL, stdout=out,
                                   stderr=subprocess.STDOUT, creationflags=subprocess.CREATE_NO_WINDOW)
    write(service+".json", dict(pid=process.pid, created=info(process.pid)[0], run=run, mode=mode,
                                directory=str(LOCAL), service=service))
    LOGS.append(log)
    CREATED.append(service)
    if fault in ("key", "missing", "san"):
        check(process.wait(timeout=35) != 0 and not busy("proxy") and "PKCS12" in load(log), "bad certificate")
        return log

    def ready():
        check(process.poll() is None, "startup failed, inspect " + log.name)
        if not busy("http" if proxy and mode == "A" else service):
            return False
        try:
            if not proxy and mode == "A":
                return "dataset" in base.call(service, "/health")[1]["data"]
            sites = ([B] if fault in ("name", "trust") else [A] if mode in ("A", "B", "one")
                     else DOMAINS) if proxy else [service]
            return all("dataset" in request(site, direct=not proxy, plain=mode=="A")[1]["data"] for site in sites)
        except (OSError, http.client.HTTPException):
            return False
    wait_for(ready, service + " health", 60)
    print(service, mode, "ready", flush=True)
    return log


def start():
    for service in (A, B, "proxy"):
        if not state(service):
            launch(service)
        else:
            check(state(service)["mode"] == "F", "stop benchmark first")


def status():
    for site, domain in DOMAINS.items():
        if state(site) and state("proxy"):
            check(request(site)[1]["data"]["dataset"] == request(site, direct=True)[1]["data"]["dataset"],
                  "wrong upstream")
            result = "healthy"
        else:
            result = "incomplete"
        print(site, domain, "18084 / 18443 ->", HOST, PORT[site], result)


def login(site, name="student01", **kwargs):
    _, result, headers = request(site, "/api/auth/login", body=dict(username=name, password=PASSWORDS[site+"-"+name]),
                                 **kwargs)
    cookie = headers["Set-Cookie"]
    check("httponly" in cookie.lower() and "samesite=strict" in cookie.lower(), "unsafe session")
    if not kwargs.get("plain"):
        check("secure" in cookie.lower(), "missing Secure")
    csrf = result["data"]["csrf"]
    PRIVATE.update([cookie.split(";")[0].split("=")[1], csrf])
    return {"Cookie": cookie.split(";")[0], "X-CSRF": csrf}


def projects(site, session, size=4, **kwargs):
    _, result, headers = request(site, PROJECTS+"?size="+str(size), session, **kwargs)
    check(not headers.get("X-Resource-Binding") and not headers.get("X-Upstream-Key"), "internal headers")
    return result["data"]


def contrast():
    users = {s: login(s) for s in DOMAINS}
    rows = {s: projects(s, users[s]) for s in DOMAINS}
    for s in DOMAINS:
        check([r["projectId"] for r in rows[s]] == ["P001","P002","P003","P004"], "project IDs")
        print(DOMAINS[s], "student01", [r["description"] for r in rows[s]], flush=True)
    check("星河计划" in rows[A][0]["description"] and "云帆工程" in rows[A][1]["description"]
          and all("[科研项目]" in row["description"] for row in rows[B][:2]), "permissions")
    return users, rows

def inspect_logs():
    secrets_in_use = PRIVATE | set(PASSWORDS.values()) | {
        "SCHOOL=", "Bearer ", "星河计划", "云帆工程", "林禾", "student@example.com", "PRIVATE KEY"}
    for site in DOMAINS:
        secrets_in_use.add(load(LOCAL/site/"local/service.key").strip())
        secrets_in_use.update(load(path) for path in (LOCAL/site).glob("*.pass"))
    for log in LOGS:
        text = load(log)
        check(not any(secret in text for secret in secrets_in_use), "sensitive log " + log.name)
        check("LEAK:" not in text and "推理关闭等待超时" not in text, "resource leak")


def visits(site):
    return request(site, direct=True)[1]["data"]["requests"]


def tls_checks():
    datasets = set()
    for s in DOMAINS:
        dataset = request(s, direct=True)[1]["data"]["dataset"]
        datasets.add(dataset)
        with closing(connect(s)) as conn:
            conn.connect()
            cert = conn.sock.getpeercert()
            check(("DNS", DOMAINS[s]) in cert["subjectAltName"], "wrong certificate")
            print(DOMAINS[s], conn.sock.version(), "SAN OK")
            _, result, _ = request(s, headers={"Host": DOMAINS[s].upper()+".:18443",
                                             "X-Forwarded-Host": DOMAINS[B if s==A else A]}, conn=conn)
            check(result["data"]["dataset"] == dataset, "wrong business server")
            previous = {k: visits(k) for k in DOMAINS}
            sock = conn.sock
            check(sock is not None, "no keepalive")
            request(s, "/api/notices", {"Host": DOMAINS[B if s==A else A]}, expected=400, conn=conn)
            check(previous == {k: visits(k) for k in DOMAINS}, "mismatched Host forwarded")
        with closing(connect(s, tls12=True)) as conn:
            conn.connect()
            check(conn.sock.version()=="TLSv1.2", "TLS1.2")
        _, _, h = request(s, "/health", {"Host": DOMAINS[s]+":18084"}, expected=308, plain=True)
        check(h["Location"] == "https://"+DOMAINS[s]+":18443/health", "redirect")
    check(len(datasets)==2, "shared database")
    for invalid in (dict(ca=B), dict(name="invalid.example.test"), dict(name=HOST)):
        try:
            with closing(connect(A, **invalid)) as conn:
                conn.connect()
        except (ssl.SSLError, ConnectionResetError):
            continue
        raise RuntimeError("unexpected certificate acceptance")
    for hosts in ([], ["bad name"], [DOMAINS[A], DOMAINS[A]], ["unknown.example.test"]):
        with closing(connect(A, plain=True)) as c:
            c.putrequest("GET", "/api/notices", skip_host=True)
            for host in hosts:
                c.putheader("Host", host)
            c.endheaders()
            check(c.getresponse().status in (400,421), "Host check")
    print("TLS, Host, SNI, redirect, separate datasets OK", flush=True)


def verify_policy(log, users, rows):
    def event(site, request_id, kind):
        wait_for(lambda: any("siteId="+site+" " in line and request_id in line and "eventType="+kind in line
                             for line in load(log).splitlines()), kind)

    marker = "/api/notices?keyword=ENSURE_DEMO_ALERT"
    for site, status, kind in ((A,403,"RULE_BLOCK"), (B,200,"RULE_ALERT")):
        before = visits(site)
        _, _, h = request(site, marker, users[site], expected=status)
        check(visits(site) == before + int(status == 200), "wrong forward count")
        event(site, h["X-Request-Id"], kind)
    path = A+"/rules.json"
    rules = json.loads(load(LOCAL/path))
    limited = json.loads(load("config/rules-rate-limit.example.json"))
    limited["rateLimit"].update(windowSeconds=1, routes={"/api/notices": "notice"})
    limited["ban"].update(baseBanSeconds=2)
    write(path, limited)
    wait_for(lambda: "name=rules version=2 " in load(log), "reload")
    for code in (200,200,429,403):
        request(A, "/api/notices", users[A], expected=code)
    request(B, "/api/notices", users[B])
    wait_for(lambda: request(A, "/api/notices", users[A], expected=None)[0]==200, "ban expiry", 6)
    rules.update(version=3)
    write(path, rules)
    wait_for(lambda: "name=rules version=3 " in load(log), "restore")
    write(path, "{")
    wait_for(lambda: "保留版本 3" in load(log), "bad rules")
    request(A, marker, expected=403)
    request(B, marker, users[B])
    write(path, dict(rules,version=4))
    path = A+"/mask.json"
    original = json.loads(load(LOCAL/path))
    write(path, dict(original,version=5,freeTextMode="STRICT"))
    wait_for(lambda: "name=masking version=5 " in load(log), "mask reload")
    write(path, "{}")
    wait_for(lambda: "保留版本 5" in load(log), "invalid masking")
    check(all(r["description"]==base.HIDDEN for r in projects(A,users[A])), "mask isolation")
    check(projects(B,users[B])==rows[B], "mask spillover")
    write(path, dict(original,version=6))
    wait_for(lambda: "name=masking version=6 " in load(log), "mask restore")
    check(projects(A,users[A])==rows[A], "restore failed")
    print("BLOCK / ALERT, hot updates, rollback, rate limit, ban and expiry OK", flush=True)


def verify_identity(log, users, rows):
    roles = set()
    admins = {}
    for s in DOMAINS:
        other = B if s == A else A
        roles.add(request(s,"/api/auth/me",login(s,"teacher01"))[1]["data"]["role"])
        request(s, PROJECTS, users[other], expected=401)
        admin = admins[s] = login(s, "admin01", direct=True)
        admin["X-Upstream-Key"] = load(LOCAL/s/"local/service.key").strip()
        def count():
            return request(s, "/internal/security/counts", admin, direct=True)[1]["batches"]
        before = count()
        _, _, headers = request(s, PROJECTS, users[s])
        check(count()==before+1, "batch authorization")
        rid = headers["X-Request-Id"]
        wait_for(lambda: any("siteId="+s in line and rid in line and "eventType=DATA_MASKED" in line
                             for line in load(log).splitlines()), "mask audit")
    check(roles=={"TEACHER","MEMBER"} and admins[A]["X-Upstream-Key"]!=admins[B]["X-Upstream-Key"], "roles/key")
    try:
        request(A,"/internal/demo/leave",admins[A],{},direct=True)
        changed = projects(A,users[A])
        check("[科研项目]" in changed[1]["description"] and projects(B,users[B])==rows[B], "DB membership")
    finally:
        request(A,"/internal/demo/join",admins[A],{},direct=True)
    check(projects(A,users[A])==rows[A], "DB restored")
    with ThreadPoolExecutor(4) as pool:
        def check_row(s):
            check(projects(s,users[s])==rows[s],"concurrent result mismatch")
        list(pool.map(check_row, [A,B]*8))
    for s in DOMAINS:
        request(s, "/api/auth/logout", users[s], {})
        request(s, PROJECTS, users[s], expected=401)
        if s==A:
            check(projects(B,users[B])==rows[B], "logout spillover")
    print("independent roles, sessions, grants, DB updates, audit and 16 concurrent results OK", flush=True)


def verify():
    stop("proxy", A, B)
    try:
        start()
        log = LOGS[-1]
        check(load(log).count("sharedModelLoaded=1")==1, "model loads")
        tls_checks()
        users, rows = contrast()
        verify_policy(log, users, rows)
        verify_identity(log, users, rows)
        second = login(B)
        stop(A)
        request(A, expected=502)
        check(projects(B,second)==rows[B], "business outage")
        launch(A)
        check(projects(A,login(A))==rows[A], "business recovery")
        stop("proxy")
        for fault in ("missing","key","san"):
            launch("proxy","C",fault)
        for fault in ("trust","name"):
            launch("proxy","C",fault)
            before = visits(A)
            request(A, "/api/notices", expected=502)
            check(visits(A)==before, "TLS downgrade")
            request(B, "/api/notices", second)
            stop("proxy")
        for fault in ("auth","timeout"):
            log = launch("proxy","F",fault)
            user = login(A)
            if fault=="auth":
                _, error, _ = request(A, PROJECTS, user, expected=503)
                check("data" not in error and error["code"]=="GRANT_SERVICE", "auth failure")
            else:
                check(all(r["description"]==base.HIDDEN for r in projects(A,user)), "unsafe timeout")
            check(projects(B,second)==rows[B], "fault spillover")
            stop("proxy")
            if fault=="timeout":
                check(re.search(r"siteStats=Stats\[siteId=education,.*?ai=Stats\[.*?timeouts=[1-9]",load(log)),
                      "timeout not recorded")
        print("upstream recovery, invalid stores, CA, DNS SAN, authorization TLS and AI timeout OK")
    finally:
        stop("proxy", A, B)
        configure()
    free(*PORT)
    inspect_logs()
    print("PASS multisite verification, logs and shutdown", flush=True)


def percentile(values, p=50):
    return round(sorted(values)[math.ceil(len(values)*p/100)-1], 2) if values else ""


def memory(log):
    rss = [info(state(s)["pid"])[1] for s in ("proxy", A, B)]
    return [*rss, round(sum(rss), 1), load(log).count("sharedModelLoaded=1")]


def measure(mode, size, concurrency, users, log):
    # 每个工作线程独占各域名的长连接，先建立会话并预热，再交替访问两个站点。
    from contextlib import ExitStack
    from threading import Barrier
    sites = list(users)
    expected = {}
    plain = mode == "A"
    for s in sites:
        data = projects(s, users[s], size, plain=plain)
        check(len(data)==size, "short response")
        if mode == "E":
            check(all(r["description"]==base.HIDDEN for r in data), "rule masking")
        elif mode in ("F","one","mixed"):
            if mode=="mixed" and s==B:
                check(all(r["description"]==base.HIDDEN for r in data), "mixed strict")
            else:
                check(("星河计划" if s==A else "[科研项目]") in data[0]["description"], "AI warmup")
                if size==4:
                    check(("云帆工程" if s==A else "[科研项目]") in data[1]["description"], "AI membership")
                    check(all("[科研项目]" in r["description"] for r in data[2:]), "AI remaining records")
        else:
            check("星河计划" in data[0]["description"], "unmodified proxy")
        expected[s] = data
    samples = 24
    gate = Barrier(concurrency, timeout=20)
    with ExitStack() as stack:
        connections = []
        for i in range(concurrency):
            clients = {}
            for s in sites:
                conn = stack.enter_context(closing(connect(s, plain=plain)))
                check(projects(s, users[s], size, conn=conn)==expected[s], "warmup mismatch")
                clients[s] = conn
            connections.append(clients)
        start_offset = log.stat().st_size

        def worker(i):
            readings = []
            gate.wait()
            for j in range(samples//concurrency):
                s = sites[(i+j) % len(sites)]
                conn = connections[i][s]
                sock = conn.sock
                begin = time.perf_counter()
                code, result, _ = request(s, PROJECTS+"?size="+str(size), users[s], expected=None, conn=conn)
                end = time.perf_counter()
                check(sock is not None and sock is conn.sock, "lost keepalive")
                if code!=200:
                    outcome = "error"
                elif result["data"]==expected[s]:
                    outcome = "ok"
                else:
                    check(mode in ("F","one","mixed") and
                          all(r["description"]==base.HIDDEN for r in result["data"]), "response mismatch")
                    outcome = "fallback"
                readings.append((begin, end, outcome))
            return readings

        with ThreadPoolExecutor(concurrency) as pool:
            rows = [row for values in pool.map(worker, range(concurrency)) for row in values]
    elapsed = max(r[1] for r in rows)-min(r[0] for r in rows)
    durations = [(end-start)*1000 for start,end,_ in rows]
    counts = [sum(r[2]==label for r in rows) for label in ("ok","fallback","error")]
    trace = log.read_bytes()[start_offset:].decode("utf8", errors="replace")
    def stage(label):
        return percentile([int(n)/1000 for n in re.findall(label+r"=(\d+)", trace)])
    return [mode,size,concurrency,len(rows),*counts,*(percentile(durations,p) for p in (50,95,99)),
            round(counts[0]/elapsed,2),stage("authUs"),stage("inferenceUs"),*memory(log)]


def benchmark():
    stop("proxy", A, B)
    path = LOCAL / ("bench-"+time.strftime("%Y%m%d-%H%M%S")+".csv")
    print(path.name, flush=True)
    try:
        with path.open("x", encoding="utf8", newline="") as out:
            writer = csv.writer(out)
            writer.writerow(("mode,size,concurrency,total,normal,fallback,error,p50_ms,p95_ms,p99_ms,rps,"
                             "auth_p50_ms,ai_p50_ms,waf_MiB,education_MiB,research_MiB,sum_MiB,loads,"
                             "connect_p50_ms,connect_p95_ms").split(","))
            for mode in ("A","B","C","D","E","F","one","mixed"):
                if mode in ("A","B","E"):
                    stop(A,B)
                    for s in DOMAINS:
                        launch(s,mode)
                log = launch("proxy", mode)
                remote = mode in ("E","F","one","mixed")
                sites = [A] if mode in ("A","B","one") else list(DOMAINS)
                users = {s:login(s,"student01" if remote else "admin01",plain=mode=="A") for s in sites}
                times = []
                for i in range(12):
                    with closing(connect(sites[i%len(sites)], plain=mode=="A")) as conn:
                        start_at = time.perf_counter()
                        conn.connect()
                        times.append((time.perf_counter()-start_at)*1000)
                groups = [(4,4)] if mode in ("one","mixed") else [(1,1),(1,4),(4,1),(4,4)]
                for size, concurrency in groups:
                    result = [*measure(mode,size,concurrency,users,log), percentile(times), percentile(times,95)]
                    check(result[17]==int(mode in ("F","one","mixed")), "model load count")
                    writer.writerow(result)
                    out.flush()
                    print(*result, flush=True)
                stop("proxy")
    finally:
        stop("proxy", A, B)
        configure()
    inspect_logs()
    free(*PORT)


def main(action):
    if action == "Stop":
        stop("proxy", A, B)
        return
    if action in ("Init", "All"):
        init()
    if action in ("Start", "All"):
        start()
    if action in ("Sites", "Start", "All"):
        status()
    if action in ("Compare", "All"):
        contrast()
    if action == "Verify":
        verify()
    if action == "Benchmark":
        benchmark()


if __name__ == "__main__":
    PASSWORDS = json.load(sys.stdin)
    CACHE = Path(sys.argv[2]).resolve()
    try:
        main(sys.argv[1])
    except BaseException:
        for service in reversed(CREATED):
            stop(service)
        raise
