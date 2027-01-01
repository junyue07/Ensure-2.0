<script setup lang="ts">
import { ref, computed, onUnmounted } from "vue";
import { onBeforeRouteLeave } from "vue-router";
import { ElMessage } from "element-plus";
import { FilePlus2, RefreshCw } from "@lucide/vue";
import Release from "./Release.vue";
import { useMask } from "./useMask";
import {
  actionOptions,
  differences,
  labels,
  fields,
  scope,
  type Mask,
  type Policy,
} from "./mask";
import { time, type Draft, type Revision } from "./types";
const { s, head, base, site, select, live, loadError } = useMask();
const draft = ref<Draft>(),
  edit = ref<Mask>(),
  drafts = ref<Draft[]>([]),
  error = ref(""),
  busy = ref(false),
  release = ref(false),
  sent = ref(false);
const search = ref(""),
  source = ref(""),
  type = ref(""),
  can = s.can("CONFIG_EDIT");
const doc = computed(() => edit.value || base.value);
const all = computed(() => fields(doc.value));
const types = computed(() => [...new Set(all.value.flatMap((x) => x.types))]);
const rows = computed(() =>
  all.value.filter(
    (f) =>
      (!source.value || f.source === source.value) &&
      (!type.value || f.types.includes(type.value)) &&
      (f.route + " " + f.path)
        .toLowerCase()
        .includes(search.value.toLowerCase()),
  ),
);
const stale = computed(
  () => draft.value && draft.value.base_version !== head.value?.version,
);
const changed = computed(() => {
  if (!base.value || !edit.value || stale.value) return [];
  try {
    return differences(base.value, edit.value);
  } catch {
    return [];
  }
});
const policies = computed(
  () =>
    doc.value?.policies.filter(
      (p) =>
        p.enabled &&
        p.accessScenes.includes("VIEW") &&
        p.sensitiveTypes.length === 1 &&
        ["STUDENT_ID", "PROJECT"].includes(p.sensitiveTypes[0]) &&
        p.action !== "KEEP" &&
        Object.values(actionOptions(p)).includes(p.strategyId),
    ) || [],
);
function matching(types: string[]) {
  return (doc.value?.policies || []).filter(
    (p) => p.enabled && p.sensitiveTypes.some((t) => types.includes(t)),
  );
}
function unique(types: string[], key: "action" | "accessScenes") {
  return (
    [...new Set(matching(types).flatMap((p) => p[key]))].join(" · ") ||
    "默认隐藏"
  );
}
function leave() {
  return !s.dirty || confirm("放弃未保存的脱敏策略修改？");
}
function unload(e: BeforeUnloadEvent) {
  if (s.dirty) {
    e.preventDefault();
    e.returnValue = true;
  }
}
let disposed = false;
window.addEventListener("beforeunload", unload);
onBeforeRouteLeave(leave);
onUnmounted(() => {
  disposed = true;
  s.dirty = false;
  window.removeEventListener("beforeunload", unload);
});
async function run(fn: () => Promise<void>) {
  if (busy.value) return;
  busy.value = true;
  error.value = "";
  try {
    await fn();
  } catch (e) {
    error.value = (e as Error).message;
  } finally {
    busy.value = false;
  }
}
function display(d?: Draft) {
  if (disposed) return;
  edit.value = d ? JSON.parse(d.content) : undefined;
  draft.value = d;
  s.dirty = false;
}
async function list() {
  drafts.value = (
    await s.all<Draft>("/sites/" + s.selected + "/drafts")
  ).filter((x) => x.config_type === "MASKING_POLICIES");
}
if (s.selected) run(list);
function reset(e?: Event) {
  const el = e?.target as HTMLSelectElement | undefined;
  const id = el?.value || s.selected;
  if (el) el.value = s.selected;
  if (!leave() || busy.value) return;
  display();
  drafts.value = [];
  select(id);
  run(list);
}
function open(id?: string) {
  if (!leave()) return;
  run(async () => {
    const d = id
      ? await s.api<Draft>("/drafts/" + id)
      : await s.api<Draft>("/sites/" + s.selected + "/drafts", "POST", {
          type: "MASKING_POLICIES",
        });
    display(d);
    await list();
  });
}
function change(p: Policy, e: Event) {
  p.action = (e.target as HTMLSelectElement).value;
  p.strategyId = actionOptions(p)[p.action];
  s.dirty = true;
}
function save(validate = false) {
  run(async () => {
    const d = draft.value!;
    const result = await s.api<Draft>(
      "/drafts/" + d.draft_id + (validate ? "/validate" : ""),
      validate ? "POST" : "PUT",
      validate
        ? { version: d.version }
        : { version: d.version, content: JSON.stringify(edit.value) },
    );
    display(result);
    ElMessage.success(validate ? "校验通过" : "草稿已保存");
    await list();
  });
}
function preview() {
  run(async () => {
    const d = draft.value!;
    const diff = await s.api<{
      base: Revision;
      changes: Record<string, unknown[]>;
    }>("/drafts/" + d.draft_id + "/diff");
    if (
      diff.base.version !== d.base_version ||
      Object.keys(diff.changes).join() !== "policies" ||
      JSON.stringify(diff.changes.policies[1]) !==
        JSON.stringify(edit.value?.policies) ||
      !changed.value.length
    )
      throw Error("草稿或基础版本有变化，请核对差异");
    sent.value = false;
    release.value = true;
  });
}
</script>
<template>
  <div class="row title">
    <h1>脱敏策略</h1>
    <div class="tools">
      <button class="outline" :disabled="busy" @click="reset()">
        <RefreshCw />重新加载
      </button>
      <select
        aria-label="站点"
        :value="s.selected"
        :disabled="busy"
        @change="reset"
      >
        <option v-for="x in s.sites" :key="x.site_id" :value="x.site_id">
          {{ x.name }}
        </option>
      </select>
      <button
        v-if="can"
        class="primary"
        :disabled="busy || !head"
        @click="open()"
      >
        <FilePlus2 />创建草稿
      </button>
    </div>
  </div>
  <p class="error" v-if="error || loadError">{{ error || loadError }}</p>
  <section class="card">
    <div class="row">
      <h2>
        {{ site?.name }}　<span class="tag" :class="{ ok: live }">{{
          live ? "已确认生效" : "生效状态未知"
        }}</span>
      </h2>
      <small
        >静态配置只读 · {{ site?.auth_mode }} 认证 · AI
        {{ !site?.ai ? "未开启" : head?.receipt ? "已加载" : "状态未知" }} ·
        保护路由、证书与模型开关需重启</small
      >
    </div>
    <div class="row versions">
      <span
        >管理版本 <b>V{{ head?.version ?? "—" }}</b></span
      ><span
        >磁盘版本 <b>V{{ head?.diskVersion ?? "—" }}</b></span
      >
      <span
        >代理加载
        <b>{{
          head?.receipt ? "V" + head.receipt.loadedVersion : "未知"
        }}</b></span
      ><small
        >最近回执 {{ time(head?.updatedAt ?? null) }} ·
        {{ head?.receipt ? "新鲜" : "过期或缺失" }}</small
      >
    </div>
    <p v-if="head && !live" class="notice">
      {{ !head.matchesDisk ? "磁盘版本或摘要不符。" : ""
      }}{{
        !head.receipt
          ? "代理回执过期或缺失。"
          : head.sha256 !== head.receipt.loadedSha256
            ? "代理加载摘要与管理版本不符。"
            : "待确认。"
      }}以下仅供核对管理内容。
    </p>
  </section>
  <template v-if="doc">
    <section class="card">
      <div class="row">
        <h2>
          {{
            draft
              ? "草稿 #" + draft.version + " · 基于 V" + draft.base_version
              : "全局策略"
          }}
          <small>
            · {{ doc.enabled ? "已启用" : "未启用" }} ·
            {{ doc.freeTextMode || "STRICT" }} ·
            {{ draft ? "未发布" : "按权限和场景匹配" }}</small
          >
        </h2>
        <div class="tools" v-if="draft && can">
          <small>{{
            s.dirty ? "未保存" : draft.validated ? "校验通过" : "未校验"
          }}</small>
          <button
            class="outline"
            :disabled="busy || !s.dirty || stale"
            @click="save()"
          >
            保存草稿
          </button>
          <button
            class="outline"
            :disabled="busy || s.dirty || stale"
            @click="save(true)"
          >
            校验草稿
          </button>
          <button
            class="primary"
            v-if="s.can('CONFIG_PUBLISH')"
            :disabled="
              busy || s.dirty || !draft.validated || stale || !changed.length
            "
            @click="preview"
          >
            查看差异并发布
          </button>
        </div>
        <RouterLink v-else to="/publications">发布记录与回滚 ›</RouterLink>
      </div>
      <p class="notice" v-if="stale">
        基础版本已变化，编辑保留。请核对后重新创建草稿。
      </p>
      <div class="pair">
        <div v-for="p in policies" :key="p.policyId" class="policy">
          <div class="row">
            <div>
              <b>{{
                p.sensitiveTypes[0] === "PROJECT" ? "项目名称" : "学号"
              }}</b>　<small
                >{{ p.policyId }} · {{ p.accessScenes.join("/") }}</small
              >
            </div>
            <select
              :aria-label="p.policyId"
              :disabled="!draft || !can || busy || stale"
              :value="p.action"
              @change="change(p, $event)"
            >
              <option
                v-for="(_, act) in actionOptions(p)"
                :key="act"
                :value="act"
              >
                {{ labels[act] }} · {{ act }}
              </option>
            </select>
          </div>
          <small class="wrap"
            >影响 {{ site?.name }} · {{ scope(doc, p).join("、") }}</small
          >
        </div>
      </div>
      <p class="notice" v-if="changed.length">
        变更涉及以上全局引用。HIDE
        优先于成员和公开资格，从隐藏改为部分遮蔽或替换会减弱保护。
      </p>
      <details>
        <summary>全部策略条件与只读 JSON</summary>
        <pre class="wrap">{{ JSON.stringify(doc, null, 2) }}</pre>
      </details>
    </section>
    <section class="card">
      <div class="row">
        <h2>
          受保护字段 <small> / {{ rows.length }}</small>
        </h2>
        <div class="tools">
          <input
            class="outline"
            v-model="search"
            placeholder="搜索接口或字段路径"
          />
          <select v-model="type">
            <option value="">所有实体</option>
            <option v-for="x in types" :key="x">{{ x }}</option>
          </select>
          <select v-model="source">
            <option value="">所有来源</option>
            <option>RULE_ONLY</option>
            <option>MODEL_ONLY</option>
            <option>HYBRID</option>
          </select>
        </div>
      </div>
      <div class="scroll">
        <table>
          <thead>
            <tr>
              <th>接口与 JSON Pointer</th>
              <th>识别来源 / 文本模式</th>
              <th>实体类别</th>
              <th>候选动作 / 适用场景</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="f in rows" :key="f.route + ' ' + f.path">
              <td>
                <b>{{ f.route }}</b><small>{{ f.path }}</small>
              </td>
              <td>
                <span class="tag ok">{{ f.source }}</span><small>{{
                  f.text ? doc.freeTextMode || "STRICT" : "结构化"
                }}</small>
              </td>
              <td class="entities">{{ f.types.join(" · ") }}</td>
              <td>
                {{ unique(f.types, "action")
                }}<small>{{ unique(f.types, "accessScenes") }}</small>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <p v-if="!rows.length">没有符合条件的字段</p>
      <small
        >STRICT 整字段隐藏。ENTITY_ONLY
        仅处理命中区间，可能漏识别。无实体时隐藏与策略正常隐藏均不计异常，识别或格式失败触发保护回退。</small
      >
    </section>
    <section class="card">
      <h2>站点草稿</h2>
      <p v-if="!drafts.length">暂无草稿</p>
      <p class="row" v-for="d in drafts" :key="d.draft_id">
        {{ d.actor }} · 基于 V{{ d.base_version }} · #{{ d.version }} ·
        {{ d.validated ? "已校验" : "未校验"
        }}<button class="link" :disabled="busy" @click="open(d.draft_id)">
          {{ can ? "继续编辑" : "查看" }}
        </button>
      </p>
    </section>
  </template>
  <Release
    v-if="release && draft"
    :path="'/drafts/' + draft.draft_id + '/publish'"
    :version="draft.version"
    :title="site?.name + ' · 发布脱敏策略 · 基于 V' + draft.base_version"
    @sent="sent = true"
    @close="
      release = false;
      if (sent) reset();
    "
  >
    <div v-for="d in changed" :key="d.key">
      <p>
        {{ d.key }} · {{ d.scenes.join("/") }}　{{ d.from }} → <b>{{ d.to }}</b>
      </p>
      <p class="wrap">影响 {{ site?.name }} · {{ d.scope.join("、") }}</p>
      <p class="notice">
        {{
          d.to === "HIDE"
            ? "拒绝优先，覆盖同范围的明文授权。"
            : "保护减弱，请确认允许部分内容可见。"
        }}
      </p>
    </div></Release
  >
</template>
<style scoped>
@media (max-width: 740px) {
  .scroll table,
  tbody,
  tr,
  td {
    display: block;
    min-width: 0;
    max-width: none;
    white-space: normal;
    overflow-wrap: anywhere;
  }
  .scroll table {
    min-width: 0;
  }
  .scroll td {
    border: 0;
    padding: 4px 0;
    max-width: none;
  }
  tr {
    border-top: 1px solid var(--edge);
    padding: 10px 0;
  }
  thead {
    display: none;
  }
  td:nth-child(3)::before {
    content: "识别类别　";
    color: var(--muted);
  }
  td:nth-child(4)::before {
    content: "候选动作　";
    color: var(--muted);
  }
  td:nth-child(2) small {
    display: inline;
    margin-left: 10px;
  }
}
.versions {
  border-top: 1px solid var(--edge);
  padding-top: 12px;
}
.versions b {
  margin-left: 6px;
  color: #007e66;
}
.pair {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 370px), 1fr));
  gap: 12px;
}
.policy {
  background: #f4f8f8;
  border-radius: 8px;
  padding: 12px;
}
.policy .row {
  margin-bottom: 6px;
}
.entities {
  white-space: normal;
  max-width: 235px;
  font-size: 12px;
}
details {
  margin-top: 12px;
  max-width: none;
}
pre {
  max-height: 320px;
  overflow: auto;
}
</style>
