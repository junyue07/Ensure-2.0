import type { Config } from "./types";
export type Head = Config & {
  updatedAt?: number;
  confirmed_version?: number;
  labEnabled: boolean;
};
export type Policy = {
  policyId: string;
  enabled: boolean;
  priority: number;
  sensitiveTypes: string[];
  sensitivityLevels: string[];
  requiredPermissions: string[];
  accessScenes: string[];
  membershipRequired: boolean;
  action: string;
  strategyId: string;
};
export type Mask = {
  version: number;
  enabled: boolean;
  freeTextMode?: string;
  fields: Record<string, Record<string, string>>;
  textPaths: Record<string, string[]>;
  sources?: Record<string, Record<string, string>>;
  policies: Policy[];
};
export const labels: Record<string, string> = {
  PARTIAL: "部分遮蔽",
  HIDE: "完整隐藏",
  KEEP: "保留",
  REPLACE: "替换",
};
export function confirmed(h?: Head) {
  return (
    !!h &&
    h.state === "ONLINE" &&
    h.matchesDisk &&
    h.diskVersion === h.version &&
    h.confirmed_version === h.version &&
    h.receipt?.result === "APPLIED" &&
    h.receipt.loadedVersion === h.version &&
    h.sha256 === h.receipt.loadedSha256
  );
}
export function fields(doc?: Mask) {
  const structured = Object.entries(doc?.fields || {}).flatMap(
    ([route, values]) =>
      Object.entries(values).map(([path, type]) => ({
        route,
        path,
        types: [type],
        source: "RULE_ONLY",
        text: false,
      })),
  );
  const texts = Object.entries(doc?.textPaths || {}).flatMap(([route, paths]) =>
    paths.map((path) => {
      const source = doc?.sources?.[route]?.[path] || "RULE_ONLY";
      const types = [
        ...(source === "MODEL_ONLY"
          ? []
          : [
              "EMAIL",
              "PHONE",
              "ID_CARD",
              ...(/\/(studentId|学号)$/i.test(path) ? ["STUDENT_ID"] : []),
            ]),
        ...(source === "RULE_ONLY"
          ? []
          : ["PERSON", "PROJECT", "ORGANIZATION"]),
      ];
      return { route, path, types, source, text: true };
    }),
  );
  return [...texts, ...structured];
}
export function scope(doc: Mask, policy: Policy) {
  return fields(doc)
    .filter((f) => policy.sensitiveTypes.some((t) => f.types.includes(t)))
    .map((f) => f.route + " · " + f.path);
}
export function actionOptions(p: Policy) {
  const options: Record<string, string> = { HIDE: "hide" };
  const t = p.sensitiveTypes[0];
  if (p.sensitiveTypes.length === 1) {
    if (t === "STUDENT_ID") options.PARTIAL = "student";
    if (t === "PROJECT") options.REPLACE = "project";
  }
  return options;
}
export function differences(base: Mask, after: Mask) {
  const copy: Mask = JSON.parse(JSON.stringify(after));
  const changed = copy.policies.flatMap((p, i) => {
    const from = base.policies[i];
    if (!from || p.policyId !== from.policyId || p.action === from.action)
      return [];
    if (actionOptions(from)[p.action] !== p.strategyId)
      throw Error("策略与动作不匹配");
    const next = p.action;
    p.action = from.action;
    p.strategyId = from.strategyId;
    return [
      {
        key: p.policyId,
        from: p.action,
        to: next,
        scope: scope(base, from),
        scenes: p.accessScenes,
      },
    ];
  });
  if (JSON.stringify(copy) !== JSON.stringify(base))
    throw Error("包含表单以外的修改，请核对完整草稿");
  return changed;
}
export function fragments(
  text: string,
  spans: { start: number; end: number }[],
) {
  const chars = Array.from(text),
    out: { value: string; index: number }[] = [];
  let cursor = 0;
  for (const [index, span] of spans.entries()) {
    if (
      span.start < cursor ||
      span.end > chars.length ||
      span.end <= span.start
    )
      return [{ value: text, index: -1 }];
    out.push(
      { value: chars.slice(cursor, span.start).join(""), index: -1 },
      { value: chars.slice(span.start, span.end).join(""), index },
    );
    cursor = span.end;
  }
  return [...out, { value: chars.slice(cursor).join(""), index: -1 }];
}
