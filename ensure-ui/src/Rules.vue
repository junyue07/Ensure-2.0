<script setup lang="ts">
import { computed, ref, onUnmounted } from "vue";
import { onBeforeRouteLeave } from "vue-router";
import { ElButton, ElInput, ElMessage } from "element-plus";
import { useSession } from "./api";
import {
  changes,
  type Rule,
  type Draft,
  type Revision,
  type Config,
  type Document,
} from "./types";
import Release from "./Release.vue";
const s = useSession(),
  busy = ref(false),
  error = ref(""),
  search = ref(""),
  filter = ref(""),
  head = ref<Config>(),
  draft = ref<Draft>(),
  drafts = ref<Draft[]>([]),
  doc = ref<Document>(),
  base = ref<Document>(),
  release = ref(false),
  diff = ref<ReturnType<typeof changes>>([]);
s.selected ||= s.sites[0]?.site_id || "";
const allowed = s.can("CONFIG_EDIT"),
  rows = computed(() =>
    (doc.value?.rules || []).filter(
      (x) =>
        (!filter.value || filter.value === x.action) &&
        [x.ruleId, x.ruleName, x.pattern, x.ruleType]
          .join(" ")
          .toLowerCase()
          .includes(search.value.toLowerCase()),
    ),
  );
let disposed = false;
function leave() {
  return !s.dirty || confirm("放弃未保存的规则修改？");
}
function unload(e: BeforeUnloadEvent) {
  if (s.dirty) {
    e.preventDefault();
    e.returnValue = true;
  }
}
window.addEventListener("beforeunload", unload);
onBeforeRouteLeave(leave);
onUnmounted(() => {
  disposed = true;
  s.dirty = false;
  window.removeEventListener("beforeunload", unload);
});
async function act(fn: () => Promise<void>) {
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
  draft.value = d;
  doc.value = d ? JSON.parse(d.content) : base.value;
  if (!disposed) s.dirty = false;
}
async function load() {
  if (!s.selected) return;
  const url = "/sites/" + s.selected;
  const h = await s.api<Config>(url + "/configs/SECURITY_RULES");
  const r = await s.api<Revision>("/revisions/" + h.revision_id);
  head.value = h;
  base.value = JSON.parse(r.content);
  drafts.value = (await s.all<Draft>(url + "/drafts")).filter(
    (d) => d.config_type === "SECURITY_RULES",
  );
  display();
}
act(load);
function reload(id = s.selected) {
  if (!leave()) return;
  s.selected = id;
  head.value = undefined;
  doc.value = undefined;
  draft.value = undefined;
  drafts.value = [];
  s.dirty = false;
  act(load);
}
function open(id?: string) {
  if (!leave()) return;
  act(async () => {
    if (!id) {
      const d = await s.api<Draft>("/sites/" + s.selected + "/drafts", "POST", {
        type: "SECURITY_RULES",
      });
      id = d.draft_id;
      drafts.value.unshift(d);
    }
    display(await s.api<Draft>("/drafts/" + id));
  });
}
function save(validate = false) {
  act(async () => {
    const d = draft.value!;
    const updated = await s.api<Draft>(
      "/drafts/" + d.draft_id + (validate ? "/validate" : ""),
      validate ? "POST" : "PUT",
      validate
        ? { version: d.version }
        : { version: d.version, content: JSON.stringify(doc.value) },
    );
    display(updated);
    drafts.value = drafts.value.map((x) =>
      x.draft_id === updated.draft_id ? updated : x,
    );
    ElMessage.success(validate ? "校验通过" : "草稿已保存");
  });
}
function preview() {
  act(async () => {
    const result = await s.api<{
      changes: { rules?: [Rule[], Rule[]] };
      base: Revision;
    }>("/drafts/" + draft.value!.draft_id + "/diff");
    const pair = result.changes.rules;
    if (
      !pair ||
      Object.keys(result.changes).length !== 1 ||
      result.base.version !== draft.value!.base_version
    )
      throw Error("请核对基础版本，仅支持规则动作变更");
    const [a, b] = pair;
    diff.value = changes({ version: 0, rules: a }, { version: 0, rules: b });
    if (
      !diff.value.length ||
      a.length !== b.length ||
      a.some(
        (r, i) =>
          JSON.stringify({ ...r, action: b[i].action }) !==
          JSON.stringify(b[i]),
      )
    )
      throw Error("存在动作以外的差异，请核对草稿");
    release.value = true;
  });
}
function changeSite(e: Event) {
  const input = e.target as HTMLSelectElement;
  const id = input.value;
  input.value = s.selected;
  reload(id);
}
</script>
<template>
  <div class="row title">
    <h1>防护规则</h1>
    <select :value="s.selected" @change="changeSite" :disabled="busy">
      <option v-for="x in s.sites" :key="x.site_id" :value="x.site_id">
        {{ x.name }}
      </option>
    </select>
  </div>
  <section class="card">
    <div class="row">
      <h2>
        {{ s.name(s.selected) }} ·
        {{
          draft
            ? "草稿 · 基于 V" + draft.base_version
            : "当前管理版本 V" + (head?.version || "—")
        }}
      </h2>
      <div class="tools">
        <button class="outline" @click="reload()" :disabled="busy">
          重新加载</button
        ><button
          v-if="allowed"
          class="primary"
          @click="open()"
          :disabled="busy || !head"
        >
          创建草稿</button
        ><span v-else>只读</span>
      </div>
    </div>
    <p class="error" v-if="error">{{ error }}</p>
    <div class="tools filters">
      <ElInput
        style="width: 210px"
        v-model="search"
        clearable
        placeholder="搜索规则、编号或条件"
      /><select v-model="filter">
        <option value="">全部动作</option>
        <option value="ALERT">告警</option>
        <option value="BLOCK">拦截</option>
        <option value="PASS">放行</option></select
      ><small>代理加载 V{{ head?.receipt?.loadedVersion || "—" }}</small>
    </div>
    <div class="scroll">
      <table>
        <thead>
          <tr>
            <th>规则 / 编号</th>
            <th>类型</th>
            <th>条件</th>
            <th>风险</th>
            <th>状态</th>
            <th>动作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="r in rows" :key="r.ruleId">
            <td>
              {{ r.ruleName }}<small>{{ r.ruleId }}</small>
            </td>
            <td>{{ r.ruleType }}</td>
            <td>
              <details>
                <summary>{{ r.pattern }}</summary>
                {{ r.description }} · 优先级 {{ r.priority }}
              </details>
            </td>
            <td>{{ r.riskLevel }}</td>
            <td>{{ r.enabled ? "启用" : "停用" }}</td>
            <td>
              <select
                v-if="draft && allowed && r.action !== 'PASS'"
                :aria-label="r.ruleId"
                v-model="r.action"
                :disabled="busy"
                @change="s.dirty = true"
              >
                <option value="ALERT">告警 ALERT</option>
                <option value="BLOCK">拦截 BLOCK</option></select
              ><span
                v-else
                class="tag"
                :class="r.action === 'BLOCK' ? 'bad' : 'warn'"
                >{{ r.action }}</span
              >
            </td>
          </tr>
        </tbody>
      </table>
    </div>
    <div class="tools filters" v-if="draft && allowed">
      <span
        >草稿 #{{ draft.version }} ·
        {{ s.dirty ? "未保存" : draft.validated ? "校验通过" : "待校验" }}</span
      ><ElButton :disabled="busy || !s.dirty" @click="save()">保存草稿</ElButton
      ><ElButton :disabled="busy || s.dirty" @click="save(true)"
        >校验草稿</ElButton
      ><ElButton
        v-if="s.can('CONFIG_PUBLISH')"
        type="primary"
        :disabled="busy || s.dirty || !draft.validated"
        @click="preview"
        >查看差异并发布</ElButton
      >
    </div>
  </section>
  <section class="card">
    <h2>规则草稿</h2>
    <p v-if="!drafts.length">暂无草稿</p>
    <button
      class="change"
      v-for="d in drafts"
      :key="d.draft_id"
      :disabled="busy"
      @click="open(d.draft_id)"
    >
      {{ d.actor }} · {{ d.draft_id.slice(0, 8) }} · 基于 V{{
        d.base_version
      }}
      · {{ d.validated ? "已校验" : "待校验"
      }}<span class="link">{{ allowed ? "继续编辑" : "查看" }}</span>
    </button>
  </section>
  <Release
    v-if="release && draft"
    :path="'/drafts/' + draft.draft_id + '/publish'"
    :version="draft.version"
    :title="s.name(s.selected) + ' · 发布规则 · 基于 V' + draft.base_version"
    @close="
      release = false;
      if (!drafts.some((d) => d.draft_id === draft?.draft_id)) reload();
    "
    @sent="drafts = drafts.filter((d) => d.draft_id !== draft?.draft_id)"
  >
    <p v-for="d in diff" :key="d.key" class="rule">
      {{ d.key }}　{{ d.from }} → <b>{{ d.to }}</b>
    </p></Release
  >
</template>
