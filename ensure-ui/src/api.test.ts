import { afterEach, beforeEach, expect, test, vi } from "vitest";
import { createPinia, setActivePinia } from "pinia";
import { useSession } from "./api";
const calls = vi.fn<typeof fetch>();
const response = (data: unknown, status = 200, message = "success") =>
  new Response(
    JSON.stringify({ code: status < 400 ? 0 : status, data, message }),
    { status },
  );
beforeEach(() => {
  setActivePinia(createPinia());
  vi.stubGlobal("fetch", calls);
});
afterEach(() => {
  vi.unstubAllGlobals();
  calls.mockReset();
});
test("登录和后续写操作使用不同的服务端令牌", async () => {
  const s = useSession();
  calls
    .mockResolvedValueOnce(response({ header: "X-A", token: "one" }))
    .mockResolvedValueOnce(response({}))
    .mockResolvedValueOnce(response({ header: "X-B", token: "two" }))
    .mockResolvedValueOnce(
      response({ user: { role: "AUDITOR" }, permissions: ["SITE_READ"] }),
    )
    .mockResolvedValueOnce(response({ items: [], total: 0 }))
    .mockResolvedValueOnce(response(null));
  await s.login("test", "synthetic");
  expect(s.can("CONFIG_EDIT")).toBe(false);
  await s.api("/auth/logout", "POST");
  expect(calls.mock.calls[1][1]?.headers).toMatchObject({ "X-A": "one" });
  expect(calls.mock.calls[5][1]?.headers).toMatchObject({ "X-B": "two" });
});
test("版本冲突保留编辑并且不重发发布", async () => {
  const s = useSession();
  s.dirty = true;
  calls
    .mockResolvedValueOnce(response({ header: "X-A", token: "one" }))
    .mockResolvedValueOnce(response(null, 409, "CONFLICT"));
  await expect(s.api("/drafts/test/publish", "POST")).rejects.toThrow("冲突");
  expect(s.dirty).toBe(true);
  expect(calls).toHaveBeenCalledTimes(2);
});
test("旧响应不能重新建立已注销的身份", async () => {
  const s = useSession();
  calls.mockResolvedValueOnce(response({ user: {}, permissions: [] }));
  const loading = s.restore();
  s.clear();
  await expect(loading).rejects.toThrow("会话已变更");
  expect(s.identity).toBeUndefined();
});
test("未登录清除已选站点", async () => {
  const s = useSession();
  s.selected = "example";
  calls.mockResolvedValueOnce(response(null, 401, "UNAUTHENTICATED"));
  await expect(s.api("/overview")).rejects.toThrow("会话已过期");
  expect(s.selected).toBe("");
});
