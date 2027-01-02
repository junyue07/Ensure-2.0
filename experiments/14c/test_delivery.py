import unittest
from delivery import align, observe, category, HIDDEN
from plan import mapping
from counts import outcome, totals, ratio, unique
from score import offline, trace
from unittest.mock import patch


def result(text, value, a, b):
    return category(align(text,value), dict(start=a,end=b))


class DeliveryTest(unittest.TestCase):
    def test_boundary_does_not_imply_exposure(self):
        p = dict(start=2,end=4,type="PROJECT",disclosure="UNKNOWN")
        self.assertEqual(offline(p,[p],"DISCLOSED"),"state")
        self.assertEqual(offline(p,[p|dict(start=1)],"UNKNOWN"),"boundary")
        self.assertEqual(offline(p,[],"UNKNOWN"),"miss")
        self.assertEqual(offline(p,[p|dict(type="PERSON")],"UNKNOWN"),"wrong_type_overlap")

    def test_audit_reordered(self):
        event = dict(site="education",status=200,route="/api/research/projects",
                     details=[dict(path="/data/*/description",ordinal=i) for i in (2,1)])
        req = dict(request="synthetic",status=200,site="education")
        self.assertEqual(trace(req,dict(ordinal=1),{"synthetic":event})[1]["ordinal"],1)
        with self.assertRaises(ValueError):
            trace(req,dict(ordinal=1),{"synthetic":event|dict(site="other")})

    def test_zero_and_fallback(self):
        self.assertEqual(ratio(0,0),"不适用")
        self.assertEqual(totals([])["valid"],0)
        field = align("甲",HIDDEN)
        for cause, code in [("STRICT","normal"),("EMPTY","normal"),("MODEL_TIMEOUT","fallback")]:
            self.assertEqual(outcome(field,{},dict(action="HIDE",cause=cause)),code)
        self.assertEqual(outcome(field,{},None),"unknown")

    def test_duplicate_resource_across_pages(self):
        row = dict(tag="A",fields={"P121":{}})
        with self.assertRaises(ValueError):
            unique([row,row],"A")

    def test_text_and_mention_counts(self):
        t = totals([dict(rid="P011",result=k) for k in ("full","partial","missing","unknown")])
        self.assertEqual((t["visible"],t["exposed_texts"],t["plan"],t["valid"]),(2,1,4,2))

    def test_repeated(self):
        for a, expected in ((1,"full"), (4,"masked")):
            self.assertEqual(result("📘甲乙和甲乙","📘甲乙和[科研项目]",a,a+2), expected)

    def test_partial_and_wrong_type(self):
        self.assertEqual(result("项目天光。","项目天[科研机构]。",2,4),"partial")
        self.assertEqual(result("文甲乙","文[科研机构]",1,3),"masked")
        self.assertEqual(result("李晓提及星云","李*提及[科研项目]",0,2),"partial")

    def test_ambiguous(self):
        self.assertEqual(result("甲乙乙乙丙","[科研项目]乙[科研项目]",1,2),"unknown")
        self.assertEqual(result("甲乙","变化",0,2),"unknown")

    def test_hidden_or_no_response(self):
        self.assertEqual(result("通知",HIDDEN,0,2),"hidden")
        self.assertEqual(observe({"a":"甲"},403,None)[0]["a"]["kind"],"missing")

    def test_reordered_and_duplicate(self):
        one = dict(projectId="a",description="甲",other=HIDDEN)
        two = dict(projectId="b",description=HIDDEN)
        expected = dict(a="甲", b="乙", c="丙")
        rows, _ = observe(expected,200,dict(data=[two,one]))
        self.assertEqual(rows["a"]["ordinal"],2)
        self.assertEqual(rows["a"]["kind"],"original")
        self.assertEqual(rows["c"]["kind"],"missing")
        self.assertEqual(observe(expected,200,dict(data=[one,one]))[0]["a"]["kind"],"unknown")

    def test_null_and_missing(self):
        for obj in ({},{"description":None},{"description":""}):
            self.assertEqual(observe({"a":"甲"},200,dict(data=[dict(obj,projectId="a")]))[0]["a"]["kind"],"missing")

    def test_mapping(self):
        with patch("plan.lines",return_value=[dict(id="z"),dict(id="a")]):
            self.assertEqual(mapping(),{"P100":{"id":"a"},"P101":{"id":"z"}})
