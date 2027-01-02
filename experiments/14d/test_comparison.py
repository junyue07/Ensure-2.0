import unittest

import freeze
from compare import distinct, compare_field
from delivery import HIDDEN, observe, category
from counts import outcome


class ComparisonTest(unittest.TestCase):
    def test_unresolved_same_counts(self):
        field = dict(kind="changed",masks=[1,2])
        e = dict(start=0,end=2)
        self.assertFalse(distinct(field,e))
        self.assertEqual(compare_field(field,dict(entities=[e]),"甲甲。"),(1,0))

    def test_non_entity_unicode(self):
        field = observe({"x":"🌒甲乙。"},200,{"data":[dict(projectId="x",description="🌒[科研项目]。")]})[0]["x"]
        self.assertEqual(compare_field(field,dict(entities=[dict(start=1,end=3)]),"🌒甲乙。"),(2,2))

    def classify(self,items,status=200):
        return observe({"P002":"甲乙"},status,{"data":items})[0]["P002"]

    def test_not_hidden(self):
        for items in ([],[{}],[{"projectId":"P002"}],[{"projectId":"P002","description":None}],
                      [{"projectId":"P003","description":HIDDEN}],[{"projectId":"P002","description":""}]):
            self.assertEqual(self.classify(items)["kind"],"missing")
        self.assertEqual(self.classify([dict(projectId="P002",description=HIDDEN)],403)["kind"],"missing")
        self.assertEqual(observe({"P002":"甲乙"},0,None)[0]["P002"]["kind"],"missing")

    def test_only_exact_marker(self):
        for value,kind in [(HIDDEN,"hidden"),("甲乙","original"),("[科研项目]","changed"),(HIDDEN+"。","unknown")]:
            self.assertEqual(self.classify([dict(projectId="P002",description=value)])["kind"],kind)

    def test_partial_reorder(self):
        obs = self.classify([dict(projectId="P001",description=HIDDEN),dict(projectId="P002",description="甲[科研项目]")])
        self.assertEqual(obs["ordinal"],2)
        self.assertEqual(category(obs,dict(start=0,end=2)),"partial")

    def test_hidden_reasons(self):
        obs = self.classify([dict(projectId="P002",description=HIDDEN)])
        for cause,expected in [("STRICT","normal"),("EMPTY","normal"),("MODEL_TIMEOUT","fallback")]:
            self.assertEqual(outcome(obs,{},dict(action="HIDE",cause=cause)),expected)
