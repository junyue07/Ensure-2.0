"""隔离站点。沿用 12C 的 CA、SNI、登录及带启动时间校验的进程控制。"""
import base64
import hashlib
import json
import secrets
import subprocess
import sys
import zipfile
from contextlib import contextmanager
from time import perf_counter

from plan import ROOT, HOME, HERE, SCHOOL, SITE, check_plan, read, save, require, sha

sys.path.insert(0, str(ROOT/"scripts"))
import multisite_demo as ms

A = ms.A
LAB = HOME/"lab"
DIR = LAB/A
ms.LOCAL = ms.base.LOCAL = LAB
ms.CACHE = ROOT/"ml/runs/onnx-11c/djl"
ms.PORT.update(education=29493, proxy=29443, http=29484)
ms.base.PORT = ms.PORT


def configure(fault=False):
    config = read(SITE/"ai.json")
    if fault:
        config["timeoutMs"] = 1  # 仅 D，沿用 12C 独立故障注入
    ms.write("education/ai.json", config)


def init():
    check_plan()
    LAB.mkdir(exist_ok=False)
    (DIR/"local").mkdir(parents=True)
    require(ms.CACHE.is_dir(), "未找到本机 DJL 缓存")
    ms.certificate(DIR, "ca", "Ensure 14C lab")
    ms.certificate(DIR, "site", ms.DOMAINS[A], "dns:"+ms.DOMAINS[A])
    ms.certificate(DIR, "customer", ms.HOST, "ip:"+ms.HOST)
    passwords = {A+"-"+name: secrets.token_urlsafe(24) for name in ms.base.NAMES}
    accounts = {}
    for name in ms.base.NAMES:
        salt = secrets.token_bytes(16)
        verifier = hashlib.pbkdf2_hmac("sha256", passwords[A+"-"+name].encode(), salt, 600000)
        accounts[name] = dict(salt=base64.b64encode(salt).decode(),verifier=base64.b64encode(verifier).decode())
    save(DIR/"local/accounts.json", accounts)
    save(LAB/"private.json", passwords)
    key = secrets.token_urlsafe(32)
    origin = "https://127.0.0.1:29493"
    ms.write("education/local/service.key", key)
    ms.write("education/origin.key", origin+"\n"+key)
    # 连接池空闲时释放文件，允许只在无访问时独占本地 H2 切换业务属性。
    ms.write("education/application.properties", """server.port=29493
server.ssl.enabled=true
server.ssl.key-store=file:./customer.p12
server.ssl.key-store-type=PKCS12
server.ssl.key-store-password=${CUSTOMER_STORE_PASSWORD}
server.ssl.enabled-protocols=TLSv1.3,TLSv1.2
education.catalog=true
education.demo-controls=true
education.fixture=education
education.internal-key=local/service.key
education.list-path=/api/private/projects
education.catalog-path=/api/research/projects
spring.datasource.url=jdbc:h2:file:./local/catalog;TRACE_LEVEL_FILE=0
spring.datasource.hikari.minimum-idle=0
spring.datasource.hikari.idle-timeout=10000
""")
    save(DIR/"auth.json",read(SITE/"auth.json") | dict(origin=origin))
    (DIR/"rules.json").write_bytes((SITE/"rules.json").read_bytes())
    (DIR/"mask.json").write_bytes((HOME/"strict.json").read_bytes())
    configure()
    prefix = LAB.relative_to(ROOT).as_posix()

    def paths(file):
        return ms.load(file).replace("runtime/console-demo",prefix).replace("19093","29493")

    ms.write("education/proxy.properties",paths(SITE/"proxy.properties"))
    sites = json.loads(paths(SITE.parent/"sites.json"))
    sites.update(httpPort=0,httpsPort=29443,redirect=False,sites=[s for s in sites["sites"] if s["siteId"]==A])
    save(LAB/"sites.json",sites)
    with zipfile.ZipFile(SCHOOL) as jar:
        driver, = [n for n in jar.namelist() if n.startswith("BOOT-INF/lib/h2-") and n.endswith(".jar")]
        (LAB/"driver.jar").write_bytes(jar.read(driver))
    subprocess.run(["javac","-encoding","UTF-8","-d",str(LAB),str(HERE/"Fixture.java")],check=True)
    files = [LAB/"sites.json",LAB/"driver.jar",LAB/"Fixture.class",
             *(DIR/n for n in ("auth.json","rules.json","mask.json","proxy.properties","application.properties","ca.pem"))]
    save(LAB/"config.json",{p.relative_to(LAB).as_posix():sha(p) for p in files})


def fixture(action, rows=None):
    blob = b"".join(key.encode()+b" "+base64.b64encode(text.encode())+b"\n" for key,text in (rows or {}).items())
    cp = str(LAB)+";"+str(LAB/"driver.jar")
    result = subprocess.run(["java","-cp",cp,"Fixture",action],cwd=DIR,input=blob,capture_output=True)
    require(result.returncode==0, "隔离库操作失败 "+action+" "+result.stderr.decode(errors="ignore").split(":")[0][:90])


@contextmanager
def service(name, timings):
    ms.PASSWORDS = read(LAB/"private.json")
    for path, digest in read(LAB/"config.json").items():
        require(sha(LAB/path)==digest,"站点漂移 "+path)
    mark = len(ms.CREATED)
    tick = perf_counter()
    try:
        log = ms.launch(name,mode="one",managed=True)
        timings.append(dict(service=name,ready_ms=round(1000*(perf_counter()-tick)),
                            model_loads=ms.load(log).count("sharedModelLoaded=1")))
        yield
    finally:
        if name in ms.CREATED[mark:]:
            ms.stop(name)


if __name__=="__main__":
    init()
