"""本机首次 HTTPS 观察。原文、凭据、会话和明文响应仅在内存中比较。"""
import http.client
import json
import sys
import time
from contextlib import closing
from pathlib import Path

from delivery import observe
from lab import A, DIR, LAB, configure, fixture, ms, service
from plan import HOME, SITE, check_plan, mapping, read, require, save, sha, verify

NORMAL = "今日会议议程调整，周五再讨论。"
MEMBER = "项目云帆工程尚未公开。"
AUDIT = LAB/"status/education/audit"


def operator():
    return {**ms.login(A,"admin01",direct=True), "X-Upstream-Key":ms.load(DIR/"local/service.key").strip()}


def control(admin, action):
    ms.request(A, "/internal/demo/"+action, admin, {}, direct=True)


def counts(admin):
    return ms.request(A,"/internal/security/counts",admin,direct=True)[1]


def capture(tag, user, expected, page, reverse=False, denied=False):
    path = ms.PROJECTS+f"?size={len(expected)}&page={page}&order="+("desc" if reverse else "asc")
    upstream = None
    if not denied:
        _, raw, _ = ms.request(A,path,{**user,"X-Upstream-Key":ms.load(DIR/"local/service.key").strip()},direct=True)
        checked, extra = observe(expected,200,raw)
        upstream = not extra and all(v["kind"]=="original" for v in checked.values())
        require(upstream, "回源不一致，停止正式请求")
    begin = time.perf_counter()
    rid = error = tls = data = None
    status = 0
    try:
        with closing(ms.connect(A)) as conn:
            conn.connect()
            tls = conn.sock.version()
            status,data,hdr = ms.request(A,path,user,conn=conn,expected=None)
            rid = hdr.get("X-Request-Id")
    except (OSError, http.client.HTTPException, ValueError) as exc:
        error = type(exc).__name__
    elapsed = round((time.perf_counter()-begin)*1000,2)
    fields, extra = observe(expected,status,data)
    return dict(tag=tag,site=A,request=rid,status=status,tls=tls,elapsed=elapsed,upstream=upstream,
                error=error,fields=fields,extra=extra)


def sensitive_check(texts):
    forbidden = set(texts) | ms.PRIVATE | set(ms.PASSWORDS.values()) | {"SCHOOL=","PRIVATE KEY",
                ms.load(DIR/"local/service.key").strip(),*(ms.load(p) for p in DIR.glob("*.pass"))}
    for path in [*ms.LOGS,*AUDIT.glob("*.jsonl")]:
        value = ms.load(path)
        require(not any(s and s in value for s in forbidden),"审计或日志含敏感标记")
        require("LEAK:" not in value,"资源检查异常")


def controls():
    check_plan()
    timings, requests = [], []
    with service(A,timings):
        admin = operator()
        with service("proxy",timings):
            user = ms.login(A)
            before = counts(admin)
            control(admin,"leave")
            try:
                for tag, action in [("C-before",None),("C-join","join"),("C-leave","leave")]:
                    if action:
                        control(admin,action)
                    requests.append(capture(tag,user,{"P002":MEMBER},2))
                requests.append(capture("D-empty",user,{"P099":NORMAL},1,True))
                control(admin,"revoke")
                try:
                    requests.append(capture("D-deny",user,{"P002":MEMBER},2,denied=True))
                finally:
                    control(admin,"restore")
            finally:
                control(admin,"leave")
                control(admin,"join")
        configure(True)
        try:
            with service("proxy",timings):
                requests.append(capture("D-timeout",user,{"P002":MEMBER},2))
        finally:
            configure()
        after = counts(admin)
    sensitive_check([MEMBER,NORMAL])
    save(HOME/"controls.json",dict(timings=timings,requests=requests,before=before,after=after))
    print([(r["tag"],r["status"],next(iter(r["fields"].values()))["kind"]) for r in requests])


def experiment():
    check_plan()
    verify()
    require((HOME/"controls.json").exists() and not (HOME/"first").exists(),"需完成对照且禁止重复运行")
    require(read(DIR/"ai.json")==read(SITE/"ai.json"),"AI 配置不一致")
    controls_done = read(HOME/"controls.json")
    require(len(controls_done["requests"])==6, "缺样本外对照")
    out = HOME/"first"
    out.mkdir()
    rows = {key:r["text"] for key,r in mapping().items()}
    timings = []
    fixture("insert",rows)
    try:
        with service(A,timings), service("proxy",timings):
            admin = operator()
            user = ms.login(A)
            require(timings[-1]["model_loads"]==1,"未加载部署模型")
            save(out/"start.json",dict(plan=read(HOME/"digest.json"),config=read(LAB/"config.json"),
                                      ai=sha(DIR/"ai.json"),timings=timings))
            for stage in ("A","B"):
                if stage=="B":
                    # Hikari 10s 空闲时间加一次 30s 清理周期。会话保留在同一服务进程中。
                    time.sleep(45)
                    fixture("publish")
                before = counts(admin)
                keys = sorted(rows,reverse=True)
                for i in range(0,60,4):
                    batch = {k:rows[k] for k in keys[i:i+4]}
                    page = i//4+1
                    record = capture(stage,user,batch,page,True)
                    save(out/f"{stage}-{page:02}.json",record)
                after = counts(admin)
                save(out/(stage+".json"),{k:after[k]-before[k] for k in after})
                print(stage,"15 pages",read(out/(stage+".json")),flush=True)
    finally:
        fixture("restore")
        fixture("remove")
    sensitive_check(rows.values())
    ms.free(A,"proxy")
    save(out/"finish.json",dict(restored=True,privacy=True,stopped=True,
                                hashes={p.name:sha(p) for p in out.glob("*.json")}))
    check_plan()


if __name__=="__main__":
    require(Path.cwd()==ms.ROOT,"在项目根目录运行")
    if sys.argv[1:] == ["seed"]:
        check_plan()
        require(not (HOME/"first").exists() and not (DIR/"local/catalog.mv.db").exists(),"只允许初始化全新隔离库")
        with service(A,[]):
            pass
        fixture("sample",{"P099":NORMAL})
    elif sys.argv[1:] == ["controls"]:
        require(not (HOME/"first").exists() and not (HOME/"controls.json").exists(),"禁止重复对照")
        controls()
    elif sys.argv[1:] == ["run"]:
        experiment()
    else:
        raise SystemExit("seed | controls | run")
