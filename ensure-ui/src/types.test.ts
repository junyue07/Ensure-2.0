import { test, expect } from "vitest";
import { changes, fieldCount, tone, type Counts, type Document } from "./types";
test("缺测与零值", () => {
  expect(fieldCount(null)).toBeNull();
  expect(fieldCount({ partial: 0, hidden: 0, replaced: 0 } as Counts)).toBe(0);
});
test("字段不叠加响应或回退", () =>
  expect(
    fieldCount({
      partial: 1,
      hidden: 2,
      replaced: 3,
      fallback: 2,
      masked: 1,
    } as Counts),
  ).toBe(6));
test("动作对照", () => {
  const doc = (action: string) =>
    ({ rules: [{ ruleId: "id", action }] }) as Document;
  expect(changes(doc("BLOCK"), doc("ALERT"))).toEqual([
    { key: "id", from: "BLOCK", to: "ALERT" },
  ]);
});
test("已写入不算生效", () => {
  expect(tone("WRITTEN")).toBe("warn");
  expect(tone("APPLIED")).toBe("ok");
});
