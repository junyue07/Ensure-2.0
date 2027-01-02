"""仅在新站点目录运行 13D 双站与 14C 单站。旧站只读，凭据全部新建。"""
import json
import secrets
import subprocess
import sys
import zipfile
from contextlib import contextmanager
from time import perf_counter

from freeze import HOME, LAB, ROOT, BASE, HERE, SITE, read, require, save, sha, verify
from plan import SCHOOL
import lab
import exercise
from lab import A, ms

DIR = LAB/A
B = ms.B
AUDIT = exercise.AUDIT = LAB/"status/education/audit"
lab.LAB = ms.LOCAL = ms.base.LOCAL = LAB
lab.DIR = exercise.DIR = DIR
ms.PORT.update(research=29494)
ms.base.PORT = ms.PORT
STRICT = BASE/"strict.json"
SELECTIVE = SITE/"mask.json"


def setup():
    verify()
    require(read(SELECTIVE) | {"freeTextMode":"STRICT"} == read(STRICT)
            and read(SELECTIVE)["freeTextMode"]=="ENTITY_ONLY","两种策略并非单变量")
    LAB.mkdir(exist_ok=False)
    ms.PASSWORDS = {site+"-"+name:secrets.token_urlsafe(24) for site in ms.DOMAINS for name in ms.base.NAMES}
    save(LAB/"private.json", ms.PASSWORDS)
    ms.init()
    for site in (A,B):
        folder = LAB/site
        source = SITE.parent/site
        for name in ("ai.json","mask.json","rules.json"):
            (folder/name).write_bytes((source/name).read_bytes())
        host = f"https://127.0.0.1:{ms.PORT[site]}"
        ms.write(site+"/auth.json",read(source/"auth.json") | {"origin":host})
        props = ms.load(source/"proxy.properties").replace("runtime/console-demo","runtime/14d/lab")
        ms.write(site+"/proxy.properties",props.replace(str({A:19093,B:19094}[site]),str(ms.PORT[site])))
    # 14C 使用的连接池设置允许在无客户访问时离线独占本次 H2 文件。
    (DIR/"application.properties").write_bytes((BASE/"lab/education/application.properties").read_bytes())
    with zipfile.ZipFile(SCHOOL) as jar:
        driver, = [n for n in jar.namelist() if n.startswith("BOOT-INF/lib/h2-") and n.endswith(".jar")]
        (LAB/"driver.jar").write_bytes(jar.read(driver))
    # 运行副本只替换固定目录检查，不能让新导入器接触历史库。
    source = (HERE.parent/"14c/Fixture.java").read_text("utf8")
    require(source.count("runtime/14c/lab/education")==1,"导入器目录契约变化")
    (LAB/"Fixture.java").write_text(source.replace("runtime/14c/lab/education","runtime/14d/lab/education"),"utf8")
    subprocess.run(["javac","-encoding","UTF-8","-d",str(LAB),str(LAB/"Fixture.java")],check=True)
    lab.fixture("sample",{"P099":exercise.NORMAL})
    select(False,False)
    require((DIR/"proxy.properties").read_text("utf8").replace("runtime/14d/","runtime/14c/") ==
            (BASE/"lab/education/proxy.properties").read_text("utf8"),"14C 路由不一致")
    save(HOME/"initialized.json",snapshot())


def select(dual, selective):
    require(not ms.state("proxy"),"禁止修改运行中的代理")
    raw = ms.load(SITE.parent/"sites.json").replace("runtime/console-demo","runtime/14d/lab")
    sites = json.loads(raw.replace("19093","29493").replace("19094","29494"))
    sites.update(httpPort=29484 if dual else 0,httpsPort=29443,redirect=dual)
    if not dual:
        sites["sites"] = [s for s in sites["sites"] if s["siteId"]==A]
    ms.write("sites.json",sites)
    (DIR/"mask.json").write_bytes((SELECTIVE if selective else STRICT).read_bytes())


def snapshot():
    files = [LAB/"sites.json",LAB/"Fixture.class",LAB/"driver.jar"]
    for site in (A,B):
        files.extend(LAB/site/name for name in ("mask.json","rules.json","ai.json","proxy.properties",
                    "application.properties","auth.json","ca.pem"))
    return {p.relative_to(LAB).as_posix():sha(p) for p in files}


@contextmanager
def service(name, dual=False):
    ms.PASSWORDS = read(LAB/"private.json")
    marker = len(ms.CREATED)
    start = perf_counter()
    try:
        log = ms.launch(name,mode="F" if dual else "one",managed=True)
        if name=="proxy":
            require(ms.load(log).count("sharedModelLoaded=1")==1,"模型加载异常")
        yield round((perf_counter()-start)*1000)
    finally:
        if name in ms.CREATED[marker:]:
            ms.stop(name)


if __name__=="__main__":
    setup()
