export interface Row {
  request_id: string;
  site: string;
  ended: number;
  method: string;
  route: string | null;
  waf: string | null;
  disposition: string;
  status: number;
  duration: number;
  changes: number;
  fallback: boolean;
  failure: string | null;
  truncated: number;
}
export interface Sync {
  last: number;
  heartbeat: number;
  dropped: number;
  failures: number;
  expired: number;
  gaps: number;
  invalid: number;
  recovered: number;
  truncated: number;
  pending: number;
  error: boolean;
}
export interface Trace {
  id: string;
  instance: string;
  started: number;
  delivered: boolean;
  rules: number;
  policy: number;
  hits: { id: string; type: string; action: string }[];
  omittedHits: number;
  forwarding: string;
  upstream: number;
  authMode: string;
  auth: string;
  authMs: number;
  scene: string;
  partial: number;
  replaced: number;
  hidden: number;
  causes: string[];
  types: string[];
  fields: number;
  details: {
    path: string;
    ordinal: number;
    member: boolean;
    published: boolean;
    allowed: boolean;
    action: string;
    cause: string;
    omitted: number;
    entities: {
      type: string;
      source: string;
      state: string;
      action: string;
      policy: string;
      basis: string;
    }[];
  }[];
}
export const words: Record<string, string> = {
  PASS: "通过",
  BLOCK: "规则拦截",
  ALERT: "告警放行",
  LIMITED: "限流",
  BANNED: "封禁",
  MASKED: "脱敏交付",
  ERROR: "受控返回",
  LOCAL: "本地响应",
  UNDELIVERED: "交付未确认",
  RELAYED: "转发",
  RECEIVED: "已收到上游响应",
  NOT_ATTEMPTED: "未尝试",
  ATTEMPTED: "已尝试，未确认上游响应",
  ALLOWED: "业务授权通过",
  CUSTOMER_DENIED: "业务拒绝访问",
  CUSTOMER_AUTH: "客户会话未通过",
  RECORD_DENIED: "记录无权查看",
  GRANT_TIMEOUT: "授权查询超时",
  GRANT_SERVICE: "授权服务不可用",
  GRANT_INVALID: "授权结果异常",
  GRANT_DENIED: "授权拒绝",
  GRANT_AUTH: "授权会话失效",
  KEEP: "保留",
  PARTIAL: "部分遮蔽",
  REPLACE: "实体替换",
  HIDE: "整字段隐藏",
  PERSON: "姓名",
  PROJECT: "科研项目",
  ORGANIZATION: "机构",
  STUDENT_ID: "学号",
  PHONE: "电话",
  ID_CARD: "证件",
  EMAIL: "邮箱",
  STRICT: "严格保护",
  DENIED: "无字段权限",
  EMPTY: "未识别到实体",
  FIELD_HIDDEN: "策略隐藏",
  POLICY: "策略判定",
  INVALID_FORMAT: "字段格式异常",
  MODEL_TIMEOUT: "模型超时",
  TIMEOUT: "处理超时",
  NATIVE_ERROR: "推理运行异常",
  UNAVAILABLE: "模型不可用",
  INCOMPLETE: "识别未完成",
  INVALID_ENTITY: "实体结果异常",
  RULE_FAILURE: "规则识别异常",
  INFERENCE_FAILED: "推理失败",
  QUEUE_FULL: "队列拒绝",
  RESPONSE_PROCESSING: "响应处理失败",
  JSON_PARSE: "结构解析",
  REBUILD: "响应重建",
  PROCESSING: "字段处理",
  AUTHORIZATION: "授权查询",
  DISCLOSED: "已公开",
  UNDISCLOSED: "尚未公开",
  PLANNED: "计划公开",
  UNKNOWN: "未知",
};
export function label(code?: string | null) {
  return code ? words[code] || code : "未执行或未采集";
}
export function summary(r: Row) {
  return (
    (r.waf === "ALERT" ? "告警后放行 · " : "") +
    label(r.disposition) +
    " · HTTP " +
    (r.status || "未确认") +
    (r.fallback ? " · 保护回退（" + label(r.failure) + "）" : "")
  );
}
export function health(h?: Sync | null, now = Date.now()) {
  if (!h?.last || h.error || now - h.heartbeat > 15000)
    return "不完整 · 采集不可用";
  if (h.pending) return "补采中";
  if (h.invalid + h.failures + h.gaps + h.dropped + h.expired > 0)
    return "不完整";
  return "采集中";
}
