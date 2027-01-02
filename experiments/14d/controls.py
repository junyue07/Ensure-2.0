"""先在原有固定样本上复现双站和单站，复核代理审计与独立授权查询。"""
from uuid import uuid4
from freeze import HOME, LAB, BASE, ROOT, verify, lines, read, save, require
from station import A, B, ms, DIR, AUDIT, select, service, snapshot, exercise
from score import trace
from delivery import HIDDEN

SAMPLES = {"P001":"星河计划已于上周向社会公开。","P002":exercise.MEMBER,
           "P003":"远舟工程定于下周首次向公众公开。","P004":"项目《晨曦计划》是否公开？暂未获得答复！",
           "P005":exercise.MEMBER,"P099":exercise.NORMAL}
ROUNDS = (("13D",True,True), ("14C",False,False), ("selective",False,True), ("restore",False,False))


def grants(user, keys):
    """只投影权限布尔值。独立读取客户授权接口，不记录响应、绑定或身份。"""
    uid = str(uuid4())
    headers = {"Cookie":user["Cookie"],"X-Request-Id":uid,
               "X-Upstream-Key":ms.load(DIR/"local/service.key").strip()}
    _, body, _ = ms.request(A,"/internal/security/authorize",headers,
                             dict(resourceType="PROJECT",action="VIEW",resourceIds=list(keys)),direct=True)
    require(body["requestId"]==uid and body["subject"]["roles"]==["STUDENT"] and
            set(body["subject"]["permissions"])=={"project.read","education.read"},"身份或权限不符")
    result = {g["resourceId"]:{k:g[k] for k in ("canView","member","published","canViewPlaintext")}
              for g in body["resources"]}
    require(set(keys)==result.keys() and len(keys)==len(body["resources"]),"授权资源不符")
    return result


def denied(user):
    code,body,headers = ms.request(A,ms.PROJECTS+"?size=1&page=2",user,expected=None)
    safe = code in (401,403) and isinstance(body,dict) and body.get("data") is None and not any(
        v in str(body) for v in SAMPLES.values())
    return dict(status=code,request=headers.get("X-Request-Id"),safe=safe)


def sample(name,user,admin,out):
    def change(action):
        exercise.control(admin,action)

    def send(tag,keys,page,reverse=False):
        ids = {k:SAMPLES[k] for k in keys}
        flags = grants(user,ids)
        event = exercise.capture(tag,user,ids,page,reverse)
        save(out/(tag+".json"),event | dict(grants=flags))
        require(event["status"]==200 and event["upstream"] and event["request"] and not event["extra"],
                "固定样例交付异常")

    change("revoke")
    try:
        denial = denied(user)
        save(out/"deny.json",denial)
        require(denial["safe"],"拒绝对照异常，停止扩大运行")
    finally:
        change("restore")
    change("leave")
    try:
        for i,action in enumerate((None,"join","leave")):
            if action:
                change(action)
            send("member"+str(i),["P002"],2)
            send("array"+str(i),["P001","P002","P003","P004"],1)
            send("reverse"+str(i),["P005","P004","P003","P002"],3,True)
        for i,action in enumerate(("retract","publish","retract")):
            change(action)
            send("public"+str(i),["P001"],1)
        send("empty",["P099"],1,True)
    finally:
        change("publish")
        change("leave")
        change("join")


def evidence():
    audit = {r["id"]:r for path in AUDIT.glob("*.jsonl") for r in lines(path)}
    records = []
    for name,dual,selective in ROUNDS:
        folder = HOME/"controls"/name
        for p in sorted(folder.glob("*.json")):
            x = read(p)
            row = audit[x["request"]]
            if p.stem=="deny":
                require(x["safe"] and row["status"]==403 and row["auth"]=="CUSTOMER_DENIED","拒绝证据缺失")
                records.append(dict(run=name,tag="deny",request=x["request"],status=x["status"],cause=row["auth"]))
                continue
            for key,field in x["fields"].items():
                _,d = trace(x,field,audit)
                flags = x["grants"][key]
                require(row["authMode"]=="REMOTE" and row["auth"]=="ALLOWED" and row["scene"]=="VIEW"
                        and row["policy"]==7 and row["rules"]==17 and d["allowed"]==flags["canView"]
                        and d["member"]==flags["member"] and d["published"]==flags["published"],"授权证据不符")
                records.append(dict(run=name,tag=p.stem,request=x["request"],rid=key,status=x["status"],
                                    slot=field["ordinal"],client=field["kind"],action=d["action"],cause=d["cause"],
                                    flags=flags,entities=d["entities"],mode="ENTITY_ONLY" if selective else "STRICT"))
    return records


def main():
    verify()
    base = read(HOME/"initialized.json")
    require(snapshot()==base, "初始站点不一致")
    dest = HOME/"controls"
    dest.mkdir()
    settings = {}
    try:
        with service(A):
            user = None
            admin = exercise.operator()
            for name,dual,selective in ROUNDS:
                folder = dest/name
                folder.mkdir()
                select(dual,selective)
                settings[name] = snapshot()
                if dual:
                    with service(B,True), service("proxy",True):
                        user = ms.login(A)
                        sample(name,user,admin,folder)
                else:
                    with service("proxy"):
                        sample(name,user,admin,folder)
    finally:
        select(False,False)
    require(base==settings["restore"]==settings["14C"]==snapshot(),"未恢复")
    require([k for k in base if base[k]!=settings["selective"][k]]==["education/mask.json"],"多变量变动")
    exercise.sensitive_check(SAMPLES.values())
    details = evidence()
    save(dest/"snapshots.json",settings)
    save(dest/"evidence.json",details)
    print("固定样例请求",len({r["request"] for r in details}),"已恢复严格模式")


if __name__=="__main__":
    main()
