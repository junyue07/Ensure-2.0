export type Site = {
  site_id: string;
  name: string;
  domains: string;
  routes: string;
  auth_mode: string;
  ai: boolean | null;
  upstream: string;
  enabled: boolean;
};
export type Kind = "SECURITY_RULES" | "MASKING_POLICIES";
export type Revision = {
  site_id: string;
  config_type: Kind;
  version: number;
  revision_id: string;
  actor: string;
  note: string;
  created_at: number;
  sha256: string;
  content: string;
};
export type Config = Omit<Revision, "content"> & {
  item_count: number;
  diskVersion?: number;
  matchesDisk: boolean;
  state: string;
  receipt?: {
    loadedVersion: number;
    loadedSha256: string;
    updatedAt: number;
    result: string;
    instanceId: string;
  };
};
export type Draft = {
  site_id: string;
  config_type: Kind;
  version: number;
  base_version: number;
  draft_id: string;
  validated: boolean;
  actor: string;
  content: string;
};
export type Publication = {
  site_id: string;
  config_type: Kind;
  publish_id: string;
  revision_id: string;
  target_version: number;
  previous_version: number;
  status: string;
  operation: string;
  actor: string;
  created_at: number;
  applied_at: number | null;
  error_code: string | null;
  sha256: string;
};
export type Audit = {
  username: string | null;
  result: number;
  operation: string;
  created_at: number;
  site_id: string | null;
  request_id: string;
  object_id: string | null;
};
export type Rule = {
  ruleId: string;
  ruleName: string;
  ruleType: string;
  priority: number;
  pattern: string;
  action: string;
  riskLevel: string;
  enabled: boolean;
  description: string;
};
export type Policy = { policyId: string; action: string };
export type Document = { version: number; rules?: Rule[]; policies?: Policy[] };
export type Page<T> = { items: T[]; total: number };
export type Counts = Record<
  | "requests"
  | "blocked"
  | "alerts"
  | "limited"
  | "banned"
  | "masked"
  | "partial"
  | "replaced"
  | "hidden"
  | "fallback",
  number
>;
export type Report = {
  range: string;
  start: number;
  cutoff: number;
  collectedAt: number;
  summary: Counts | null;
  trend: { time: number; counts: Counts | null; partial: boolean }[];
  sites: {
    id: string;
    counts: Counts | null;
    first: number;
    last: number;
    covered: number;
    state: string;
  }[];
};
export const kind = (k: Kind) =>
  k === "SECURITY_RULES" ? "请求防护" : "响应脱敏";
export const status: Record<string, string> = {
  PENDING: "待写入",
  WRITTEN: "已写入 · 等待回执",
  APPLIED: "已生效",
  UNCONFIRMED: "未确认",
  FAILED: "发布失败",
  REJECTED: "代理拒绝",
  ONLINE: "在线",
  UNKNOWN: "状态未知",
  FRESH: "已采集",
  STALE: "数据过期",
  ERROR: "采集异常",
  MISSING: "未采集",
};
export const fmt = (n?: number | null) =>
  n == null ? "—" : n.toLocaleString("zh-CN");
export const time = (n?: number | null) =>
  n ? new Date(n).toLocaleString("zh-CN", { hour12: false }) : "—";
export const tone = (s: string) =>
  ["APPLIED", "ONLINE", "FRESH"].includes(s)
    ? "ok"
    : ["REJECTED", "FAILED", "ERROR"].includes(s)
      ? "bad"
      : "warn";
export function actions(doc: Document) {
  return Object.fromEntries([
    ...(doc.rules || []).map((r) => [r.ruleId, r.action]),
    ...(doc.policies || []).map((p) => [p.policyId, p.action]),
  ]) as Record<string, string>;
}
export function changes(before: Document, after: Document) {
  const a = actions(before),
    b = actions(after);
  return [...new Set([...Object.keys(a), ...Object.keys(b)])]
    .filter((k) => a[k] !== b[k])
    .map((key) => ({ key, from: a[key], to: b[key] }));
}
export function fieldCount(c: Counts | null) {
  return c === null ? null : c.partial + c.replaced + c.hidden;
}
