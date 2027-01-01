import { it, expect } from "vitest";
import {
  fields,
  fragments,
  differences,
  confirmed,
  type Mask,
  type Head,
} from "./mask";
const doc: Mask = {
  version: 2,
  enabled: true,
  fields: { "/a": { "/id": "STUDENT_ID" } },
  textPaths: { "/p": ["/text", "/note"] },
  sources: { "/p": { "/text": "HYBRID" } },
  policies: [
    {
      policyId: "p",
      enabled: true,
      priority: 1,
      sensitiveTypes: ["PROJECT"],
      sensitivityLevels: ["PUBLIC"],
      requiredPermissions: [],
      accessScenes: ["VIEW"],
      membershipRequired: false,
      action: "REPLACE",
      strategyId: "project",
    },
  ],
};
it("区间保留 Emoji、重复提及及空白", () => {
  const text = "🧭星河 星河\n";
  const parts = fragments(text, [
    { start: 1, end: 3 },
    { start: 4, end: 6 },
  ]);
  expect(parts.map((x) => x.value).join("")).toBe(text);
  expect(parts.filter((x) => x.index !== -1)).toEqual([
    { value: "星河", index: 0 },
    { value: "星河", index: 1 },
  ]);
});
it("区分实际来源与全局影响", () => {
  expect(fields(doc).find((x) => x.path === "/note")!.types).not.toContain(
    "PROJECT",
  );
  const next = structuredClone(doc);
  Object.assign(next.policies[0], { action: "HIDE", strategyId: "hide" });
  expect(differences(doc, next)[0].scope).toEqual(["/p · /text"]);
  next.enabled = false;
  expect(() => differences(doc, next)).toThrow();
});
it("状态与回执摘要必须同时匹配", () => {
  const h = {
    state: "ONLINE",
    matchesDisk: true,
    diskVersion: 2,
    version: 2,
    sha256: "a",
    confirmed_version: 2,
    receipt: { loadedVersion: 2, loadedSha256: "a", result: "APPLIED" },
  } as Head;
  expect(confirmed(h)).toBe(true);
  for (const changes of [
    { state: "UNKNOWN" },
    { confirmed_version: 1 },
    { matchesDisk: false },
    { sha256: "b" },
  ])
    expect(confirmed({ ...h, ...changes })).toBe(false);
});
