import { defineStore } from "pinia";
import { ref } from "vue";
import type { Site, Page } from "./types";
export const useSession = defineStore("console", () => {
  const identity = ref<{
    user: { username: string; displayName: string; role: string };
    permissions: string[];
  }>();
  const sites = ref<Site[]>([]),
    selected = ref(""),
    range = ref("15m"),
    dirty = ref(false);
  let token: { header: string; token: string } | undefined;
  let generation = 0;
  function clear() {
    identity.value = undefined;
    sites.value = [];
    selected.value = "";
    dirty.value = false;
    token = undefined;
    generation++;
  }
  async function api<T>(
    path: string,
    method = "GET",
    body?: unknown,
    signal?: AbortSignal,
  ): Promise<T> {
    const epoch = generation;
    const headers: Record<string, string> = {};
    if (method !== "GET") {
      if (!token) token = await api("/auth/csrf");
      headers[token!.header] = token!.token;
      if (body) headers["Content-Type"] = "application/json";
    }
    const res = await fetch("/api/admin" + path, {
      method,
      headers,
      signal,
      body: body ? JSON.stringify(body) : undefined,
      cache: "no-store",
    });
    if (epoch !== generation) throw new Error("会话已变更");
    if (res.status === 401) clear();
    const env = await res.json();
    if (!res.ok || env.code !== 0) {
      if (env.message === "CSRF") token = undefined;
      const msg: Record<number, string> = {
        401: path === "/auth/login" ? "账号或密码错误" : "会话已过期",
        403: env.message === "CSRF" ? "安全令牌已失效，请重新操作" : "无权操作",
        409: "版本或配置冲突，已保留编辑，请重新加载比对",
        422: "配置校验未通过",
        429: "操作频繁，请稍后重试",
      };
      throw new Error((msg[res.status] || "请求失败") + " · " + env.message);
    }
    return env.data;
  }
  async function all<T>(url: string, signal?: AbortSignal) {
    const rows: T[] = [];
    for (let page = 1; ; page++) {
      const data = await api<Page<T>>(
        url + (url.includes("?") ? "&" : "?") + "pageSize=100&page=" + page,
        "GET",
        undefined,
        signal,
      );
      rows.push(...data.items);
      if (!data.items.length || rows.length >= data.total) return rows;
    }
  }
  async function restore() {
    const me = await api<NonNullable<typeof identity.value>>("/auth/me");
    sites.value = await all<Site>("/sites");
    identity.value = me;
  }
  async function login(username: string, password: string) {
    await api("/auth/login", "POST", { username, password });
    token = undefined;
    token = await api("/auth/csrf");
    await restore();
  }
  function can(perm: string) {
    return !!identity.value?.permissions.includes(perm);
  }
  function name(id: string) {
    return sites.value.find((s) => s.site_id === id)?.name || id;
  }
  return {
    api,
    all,
    restore,
    login,
    clear,
    identity,
    sites,
    selected,
    range,
    can,
    name,
    dirty,
  };
});
