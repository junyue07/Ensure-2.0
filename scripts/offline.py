"""Windows 本机单实例。只由 ensure.ps1 在部署目录运行。"""
import ctypes
import json
import msvcrt
import os
import shutil
import ssl
import subprocess
import sys
import time
from pathlib import Path

import admin_demo as admin
import multisite_demo as ms
import education_demo as base
from offline_pack import ROOT, sha, read, verify, check
from offline_probe import compare, exercise, measure

STATE = ROOT / "state"
STRICT = STATE / "strict"
EXPERIMENT = STATE / "experiment"
SERVICES = ("admin", "proxy", ms.A, ms.B)


def select(path):
    check(not path.is_symlink() and path.resolve() == path, "站点目录重定向")
    base.LOCAL = ms.LOCAL = admin.LOCAL = path
    ms.CACHE = ROOT / "djl"
    ms.SCHOOL_JAR = ROOT / "app/customer.jar"
    ms.JAR = str(ROOT / "app/proxy.jar")
    admin.ADMIN_JAR = str(ROOT / "app/admin.jar")


def live():
    # 只有本目录签发的运行号和进程创建时刻均吻合才能通知优雅停止。
    found = {}
    for name in SERVICES:
        data = base.state(name)
        if data:
            check(data.get("directory") == str(ms.LOCAL) and data.get("service") == name
                  and (ms.LOCAL / (data["run"] + ".log")).is_file(), "运行目录或进程身份不符 " + name)
            handle = ctypes.c_void_p(base.KERNEL.OpenProcess(0x1000, False, data["pid"]))
            try:
                path = ctypes.create_unicode_buffer(32768)
                size = ctypes.c_uint(len(path))
                check(handle and base.KERNEL.QueryFullProcessImageNameW(handle, 0, path, ctypes.byref(size))
                      and Path(path.value).name.lower() == "java.exe", "无法确认 JVM 身份 " + name)
            finally:
                if handle:
                    base.KERNEL.CloseHandle(handle)
            found[name] = data
    return found


def stop():
    failures = []
    for name in live():
        try:
            base.stop(name)
        except RuntimeError:
            failures.append(name)
    check(not failures, "请核实停止状态 " + ", ".join(failures))
    check(not live(), "请检查进程状态")


def ports(active):
    for name, port in base.PORT.items():
        owned = ("proxy" if name == "http" else name) in active
        check(base.busy(name) == owned, f"{name} 端口 {port} " + ("未就绪" if owned else "已占用，请先关闭原服务"))


def requirements():
    check(sys.version_info >= (3, 11) and sys.maxsize > 2**32, "需要 Python 3.11+ x64")
    check(shutil.which("java") and shutil.which("keytool"), "请指定 -Jdk <JDK21 目录>")
    version = subprocess.run(["java", "-version"], capture_output=True, timeout=10).stderr
    check(b'version "21.' in version and b"64-Bit" in version, "需要 JDK 21 x64")
    verify(ROOT)
    print("Windows / JDK 21 / Python", sys.version.split()[0], "DJL_OFFLINE / CPU")


def static_files():
    return {p.relative_to(ms.LOCAL).as_posix(): sha(p) for site in ms.DOMAINS
            for p in (ms.LOCAL / site).iterdir() if p.is_file() and p.name not in ("mask.json", "rules.json")} | {
                "sites.json": sha(ms.LOCAL / "sites.json")}


def initialize(mode):
    folder = ms.LOCAL
    if not folder.exists():
        folder.mkdir()
        if folder == EXPERIMENT:
            (folder / ".disposable").touch()
        ms.init(prepare_only=True)
        base.write(ms.A + "/rules.json", base.load("config/rules.json"))
        for site in ms.DOMAINS:
            name = site + "/mask.json"
            mask = read(folder / name)
            mask["freeTextMode"] = mode
            base.write(name, mask)
        if folder == EXPERIMENT:
            # 仅在一次性虚构客户库首次建表时增加正常无检出样例。
            base.write("education/notice.sql", "INSERT INTO projects(project_id, description, published, catalog_visible) "
                       "VALUES ('P099','今日会议议程调整，周五再讨论。',false,true);")
            path = "education/application.properties"
            base.write(path, base.load(folder / path) + "\nspring.sql.init.data-locations=file:./notice.sql\n")
        base.write("bootstrap.pass", ms.PASSWORDS["console"])
        base.write("initialized.json", static_files())
    validate(mode)


def validate(mode):
    check((ms.LOCAL / "initialized.json").exists(), "上次初始化不完整，保留原目录，请准备新副本")
    check(static_files() == read(ms.LOCAL / "initialized.json"), "本地证书或固定配置变化，请核对")
    for site in ms.DOMAINS:
        home = ms.LOCAL / site
        check(read(home / "mask.json")["freeTextMode"] == mode, site + " 策略不符，拒绝启动")
        check(read(home / "ai.json") == read(ROOT / "config/ai-tuned.example.json"), "AI 配置不符")
        for cert in ("ca", "site", "customer"):
            pem = ssl._ssl._test_decode_cert(str(home / (cert + ".pem")))
            check(ssl.cert_time_to_seconds(pem["notBefore"]) <= time.time() < ssl.cert_time_to_seconds(pem["notAfter"]),
                  site + " 证书不在有效期内，请重新 Prepare 新目录")


def status(mode, console=None):
    running = live()
    ports(running)
    for name in SERVICES:
        print(name, base.PORT[name], "PID " + str(running[name]["pid"]) if name in running else "已停止")
    if not running:
        return
    check(len(running) == 4, "部分服务缺失，请 Stop 后重新启动")
    validate(mode)
    ms.status()
    c = console or admin.Console()
    log = base.load(ms.LOCAL / (running["proxy"]["run"] + ".log"))
    check(log.count("sharedModelLoaded=1") == 1, "共享模型加载未证实")
    for site in ms.DOMAINS:
        for kind, file in [(admin.RULES, "rules.json"), (admin.MASK, "mask.json")]:
            head = c.head(kind, site)
            receipt = head.get("receipt") or {}
            check(head["state"] == "ONLINE" and receipt.get("pid") == running["proxy"]["pid"]
                  and receipt.get("loadedSha256") == sha(ms.LOCAL / site / file), site + " 生效回执不一致")
        print(site, "策略", head["version"], mode)
    print("共享模型已加载，本进程推理批次日志", log.count("inferenceUs="), "控制台 http://127.0.0.1:18090/")
    for site, health in c.call("/audit/status").items():
        if health and any(health[k] for k in ("failures", "dropped", "gaps", "invalid", "error")):
            print(site, "审计健康告警", {k:health[k] for k in ("failures", "dropped", "gaps", "invalid", "error")})


def start(mode, lab=None):
    begin = time.monotonic()
    running = live()
    ports(running)
    if running:
        status(mode)
        return
    try:
        # 只初始化本机新副本，配置检查先于任何代理启动。
        deadline = base.START_DEADLINE = begin + 240
        initialize(mode)
        for service in (ms.A, ms.B, "proxy", "admin"):
            before = time.monotonic()
            check(before < deadline, "启动总时限已到")
            if service == "admin":
                admin.launch_admin()
            else:
                if service == "proxy" and lab:
                    os.environ["ENSURE_LAB_KEY_FILE"] = str(lab)
                ms.launch(service, managed=True)
            print(service, "应用就绪秒", round(time.monotonic() - before, 2), flush=True)
        c = admin.Console()
        if not c.call("/sites")["total"]:
            check(c.call("/config/import", "POST")["imported"] == 2, "首次导入失败")
        base.wait_for(lambda: all(c.head(k, s)["state"] == "ONLINE" for s in ms.DOMAINS
                                  for k in (admin.RULES, admin.MASK)), "生效回执", 25)
        status(mode, c)
        check(time.monotonic() < deadline, "超出启动总时限")
        print("启动含初始化秒", round(time.monotonic() - begin, 2))
    except BaseException:
        base.START_DEADLINE = None
        stop()
        raise
    finally:
        base.START_DEADLINE = None
        os.environ.pop("ENSURE_LAB_KEY_FILE", None)


def main(action):
    select(EXPERIMENT)
    if action == "Stop":
        stop()
        cleanup()
        select(STRICT)
        stop()
        ports({})
        print("全部监听端口已释放")
        return
    check(not live(), "实验进程仍在运行，请先 Stop")
    select(STRICT)
    if action == "Status":
        return status("STRICT")
    requirements()
    if action in ("Quick", "Full"):
        from stage import perform
        perform(sys.modules[__name__], action, "--auto" in sys.argv[2:])
    elif action == "Check":
        ports(live())
        if STRICT.exists():
            validate("STRICT")
        print("端口通过", "证书和 STRICT 通过" if STRICT.exists() else "初次 Start 将生成证书、账号和数据库")
    elif action == "Start":
        start("STRICT")
    elif action == "Compare":
        print("ENTITY_ONLY 实验模式，存在部分或完整原文残留", flush=True)
        ports({})
        check(not EXPERIMENT.exists(), "实验目录未清理，请核实上次中断状态并执行 Stop")
        select(EXPERIMENT)
        try:
            start("ENTITY_ONLY")
            compare()
        finally:
            stop()
            ports({})
            cleanup()
    else:
        status("STRICT")
        check(len(live()) == 4, "请先 Start")
        if action == "SetupUser":
            admin.main(action)
        elif action == "Verify":
            exercise()
        elif action == "Measure":
            measure()
        else:
            raise RuntimeError("未知操作")


def cleanup():
    # 固定一次性目录，严禁删除严格模式状态或任意外部目录。
    if EXPERIMENT.exists():
        check(ms.LOCAL == EXPERIMENT and EXPERIMENT.resolve() == ROOT / "state/experiment"
              and (EXPERIMENT / ".disposable").is_file() and not live(), "请保留未知目录")
        shutil.rmtree(EXPERIMENT)


if __name__ == "__main__":
    os.chdir(ROOT)
    os.environ.pop("ENSURE_LAB_KEY_FILE", None)
    ms.PASSWORDS = json.load(sys.stdin)
    try:
        with (STATE / "command.lock").open("a+b") as lock:
            msvcrt.locking(lock.fileno(), msvcrt.LK_NBLCK, 1)
            main(sys.argv[1])
    except FileNotFoundError as error:
        print("缺少文件", error.filename, "请核对运行目录及清单", file=sys.stderr)
        sys.exit(1)
    except Exception as error:
        # 不转储请求、认证信息或子进程输出。
        print("操作失败", str(error) if isinstance(error, RuntimeError) else type(error).__name__, file=sys.stderr)
        sys.exit(1)
