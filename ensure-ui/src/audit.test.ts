import { it, expect } from "vitest";
import { health, summary, type Row, type Sync } from "./audit";
it("业务拒绝与规则阻断独立", () => {
  expect(summary({ status: 403, disposition: "ERROR" } as Row)).not.toContain(
    "规则拦截",
  );
  expect(
    summary({
      status: 200,
      disposition: "MASKED",
      fallback: true,
      failure: "INVALID_FORMAT",
    } as Row),
  ).toContain("字段格式异常");
});
it("采集状态区分滞后、补采及丢失", () => {
  const current = {
    last: 1,
    heartbeat: 1,
    invalid: 0,
    failures: 0,
    gaps: 0,
    dropped: 0,
    expired: 0,
  } as Sync;
  expect(health(current, 20000)).toContain("不完整");
  expect(health({ ...current, pending: 3 }, 2)).toBe("补采中");
  expect(health({ ...current, dropped: 1 }, 2)).toBe("不完整");
  expect(health(current, 2)).toBe("采集中");
});
