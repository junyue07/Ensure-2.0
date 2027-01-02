"""明确选择隔离对照。此入口不允许重复、覆盖或复跑原 14B / 14C。"""
import sys
from time import sleep
from freeze import HOME, BASE, HERE, read, save, sha, require, verify, replay
from station import select, snapshot, service, A, ms, lab, exercise, SELECTIVE
from controls import evidence, denied
from plan import mapping, PROXY, SCHOOL
from compare import FIRST


def lock():
    replay()
    control = HOME/"controls"
    snapshots = read(control/"snapshots.json")
    require(snapshot()==snapshots["restore"]==snapshots["14C"],"初始状态不符")
    rows = evidence()
    require(read(control/"evidence.json")==rows,"控制审计不一致")
    for name in snapshots:
        require(read(control/name/"deny.json")["safe"],"拒绝测试未通过")
        require(any(r["run"]==name and r.get("entities") for r in rows),"没有实际识别证据")
    paths = [HERE/f for f in ("station.py","controls.py","freeze.py","compare.py","measure.py")]
    paths += [HERE.parent/"14c"/f for f in ("delivery.py","counts.py","score.py","lab.py","exercise.py","plan.py")]
    paths += [BASE/"expected.json",BASE/"results/summary.json",control/"evidence.json",PROXY,SCHOOL]
    from freeze import ROOT
    save(HOME/"lock.json",dict(config=snapshots["selective"],baseline=read(BASE/"digest.json"),
         mode="ENTITY_ONLY",order="A then B, 15 x 4, descending",alignment="distinct visible code points",
         hashes={p.relative_to(ROOT).as_posix():sha(p) for p in paths}))


def run():
    lock()
    FIRST.mkdir(exist_ok=False)
    rows = {k:r["text"] for k,r in mapping().items()}
    lab.fixture("insert",rows)
    try:
        select(False,True)
        require(snapshot()==read(HOME/"lock.json")["config"],"与锁定对照配置不符")
        with service(A),service("proxy") as ms_ready:
            admin = exercise.operator()
            user = ms.login(A)
            exercise.control(admin,"revoke")
            try:
                status = denied(user)
                save(FIRST/"denied.json",status)
                require(status["safe"],"无权验证失败")
            finally:
                exercise.control(admin,"restore")
            save(FIRST/"start.json",dict(lock=sha(HOME/"lock.json"),startup=ms_ready))
            for stage in "AB":
                if stage=="B":
                    sleep(45)
                    lab.fixture("publish")
                before = exercise.counts(admin)
                keys = sorted(rows,reverse=True)
                for i in range(0,60,4):
                    group={k:rows[k] for k in keys[i:i+4]}
                    page=i//4+1
                    response=exercise.capture(stage,user,group,page,True)
                    save(FIRST/f"{stage}-{page:02}.json",response)
                after = exercise.counts(admin)
                save(FIRST/(stage+".json"),{k:after[k]-before[k] for k in after})
                print(stage,"首轮完成",flush=True)
    finally:
        select(False,False)
        lab.fixture("restore")
        lab.fixture("remove")
    exercise.sensitive_check(rows.values())
    ms.free(A,"proxy")
    require(snapshot()==read(HOME/"initialized.json"),"未恢复")
    save(FIRST/"finish.json",{p.name:sha(p) for p in FIRST.glob("*.json")})
    verify()


if __name__=="__main__":
    if sys.argv[1:]==["--isolated-entity-only"]:
        run()
    else:
        raise SystemExit("默认不启动选择性实验")
