<script setup lang="ts">
import { computed, ref, watch, onUnmounted } from "vue";
import { Play, ArrowLeftRight, FlaskConical } from "@lucide/vue";
import { useMask } from "./useMask";
import { fields, fragments, labels } from "./mask";
const { s, site, head, base, live, loadError, select } = useMask();
const examples = [
  ["已公开", "星河计划已于上周向社会公开。"],
  ["尚未公开", "项目云帆工程尚未公开。"],
  ["计划公开", "远舟工程定于下周首次向公众公开。"],
  ["公开状态未知", "项目《远舟工程》是否公开？暂未获得答复！"],
  [
    "规则和模型联合",
    "林禾参与尚未公开的星河计划，联系邮箱为student@example.com。",
  ],
  ["两个项目", "星河计划已于上周向社会公开，而云帆工程尚未公开。"],
  ["重复名称", "星河计划去年已公开，星河计划今年再次展出。"],
  ["Unicode", "🧭星河计划已于上周向社会公开。"],
  ["无实体", "今日会议议程调整，周五再讨论。"],
  ["已知难例", "发布台账对代号R-8同时勾选了已公开和未公开，复核还没结束。"],
];
const scenarios: Record<string, string> = {
  PUBLIC: "普通访问 · 已确认公开",
  PRIVATE: "普通访问 · 未确认公开",
  MEMBER: "已授权成员",
  DENIED: "无查看资格",
  EXPORT: "导出",
};
const states: Record<string, string> = {
  DISCLOSED: "已公开",
  UNDISCLOSED: "未公开",
  PLANNED: "计划公开",
  UNKNOWN: "未知",
};
const reasons: Record<string, string> = {
  PUBLIC_ALLOWED: "业务确认且具备查看资格",
  NOT_PUBLIC: "业务未确认公开",
  MODEL_RESTRICTED: "模型未判定为已公开",
  MEMBER: "成员拥有明确查看资格",
  DENIED: "无字段查看资格",
  EXPORT_HIDE: "导出场景强制隐藏",
  AMBIGUOUS_PROJECT: "资源关联未确认",
  INVALID_FORMAT: "格式异常保护",
  EMPTY: "未检出实体，隐藏字段",
  INVALID_ENTITY: "区间冲突，保护回退",
  FIELD_HIDDEN: "整字段保护",
  STRICT: "严格模式整字段隐藏",
  MATCH: "命中策略",
  EXPLICIT_DENY: "策略明确拒绝",
  DEFAULT: "默认保护",
  CONFLICT: "策略冲突",
  POLICY: "按实体处理",
};
const messages: Record<string, string> = {
  LAB_BUSY: "实验繁忙，请稍后手动重试",
  STALE: "版本变化，请重新分析",
  TOO_LONG: "模型分词长度超过 128",
  LIMIT_EXCEEDED: "实体数量或推理预算超限",
  INCOMPLETE: "识别未完成",
  INVALID_INPUT: "输入无效或超过 2048 字节",
  TOO_LARGE: "请求过大",
  TIMEOUT: "推理处理超过实验时限",
  ADMIN_TIMEOUT: "管理端等待超时，代理结果未确认",
  PROXY_TIMEOUT: "代理实验执行超时，未确认具体子阶段",
  CONNECT_TIMEOUT: "内部连接超时",
  INFERENCE_FAILED: "代理识别失败，未返回预览",
  LAB_OFFLINE: "实验通道不可用，请检查 StartLab",
  PROXY_OFFLINE: "代理离线",
  AI_OFF: "站点未开启 AI",
};
type Entity = {
  type: string;
  start: number;
  end: number;
  detectionSource: string;
  project?: { state: string; scores: Record<string, number> };
};
type Trace = {
  entity: Entity;
  action: string;
  reason: string;
  basis: string;
  policy: string;
};
type Branch = {
  scenario: string;
  action: string;
  reason: string;
  output: string;
  traces: Trace[];
  published: boolean;
  member: boolean;
  fieldAllowed: boolean;
  scene: string;
};
type Answer = {
  version: number;
  site: string;
  model: string | null;
  elapsedMs: number;
  experimentId: string;
  adminMs: number;
  waitMs: number;
  queueMs: number;
  proxyMs: number;
  modelMs: number;
  overheadMs: number;
  mode: string;
  status: string;
  rules: Entity[];
  predictions: Entity[];
  branches: Branch[];
};
const sample = ref(0),
  text = ref(examples[0][1]),
  mode = ref("CONFIGURED"),
  first = ref("PUBLIC"),
  second = ref("PRIVATE"),
  index = ref(0),
  focus = ref(0);
const answer = ref<Answer>(),
  error = ref(""),
  busy = ref(false);
const paths = computed(() => fields(base.value).filter((x) => x.text));
const target = computed(() => paths.value[index.value]);
const disabled = computed(() =>
  !s.can("LAB_ANALYZE")
    ? "仅安全管理员可执行实验"
    : !site.value?.ai
      ? "站点未开启 AI"
      : !head.value?.labEnabled
        ? "实验未开启，请使用 StartLab"
        : !live.value
          ? "代理离线或策略未确认"
          : !target.value || !base.value?.enabled
            ? "没有可用的文本策略"
            : "",
);
const entities = computed(() => {
  const a = answer.value;
  if (!a) return [];
  const merged = a.branches.find((b) => b.traces.length)?.traces;
  if (merged?.length) return merged.map((t) => t.entity);
  return [...a.rules, ...a.predictions].sort((x, y) => x.start - y.start);
});
const selected = computed(() => entities.value[focus.value]);
const pieces = computed(() => fragments(text.value, entities.value));
const multiple = computed(
  () => entities.value.filter((x) => x.type === "PROJECT").length > 1,
);
function surface(e: Entity) {
  return Array.from(text.value).slice(e.start, e.end).join("");
}
function trace(b: Branch) {
  return b.traces.find(
    (t) =>
      t.entity.start === selected.value?.start &&
      t.entity.end === selected.value.end &&
      t.entity.type === selected.value.type,
  );
}
function reason(b: Branch) {
  const t = trace(b);
  return t?.basis || b.reason;
}
let active: AbortController | undefined;
function invalidate() {
  active?.abort();
  active = undefined;
  busy.value = false;
  answer.value = undefined;
  error.value = "";
  focus.value = 0;
}
watch(
  [
    text,
    first,
    second,
    index,
    mode,
    () => s.selected,
    () => head.value?.sha256,
    () => head.value?.receipt?.instanceId,
    live,
  ],
  invalidate,
  { flush: "sync" },
);
function clear() {
  invalidate();
  text.value = "";
  sample.value = -1;
}
window.addEventListener("pagehide", clear);
onUnmounted(() => {
  clear();
  window.removeEventListener("pagehide", clear);
});
async function analyze() {
  if (busy.value || disabled.value || !text.value || !target.value) return;
  invalidate();
  const ctl = (active = new AbortController());
  busy.value = true;
  try {
    const data = await s.api<Answer>(
      "/lab/analyze",
      "POST",
      {
        site: s.selected,
        version: head.value!.version,
        route: target.value.route,
        path: target.value.path,
        text: text.value,
        mode: mode.value,
        first: first.value,
        second: second.value,
      },
      ctl.signal,
    );
    if (
      !ctl.signal.aborted &&
      data.version === head.value?.version &&
      data.site === s.selected
    )
      answer.value = data;
  } catch (e) {
    if (!ctl.signal.aborted) {
      const msg = (e as Error).message;
      error.value =
        (messages[msg.split(" · ").at(-1)!] || msg) +
        (e instanceof Error && "diagnosis" in e ? String(e.diagnosis) : "");
    }
  } finally {
    if (!ctl.signal.aborted) busy.value = false;
  }
}
function choose(e: Event) {
  sample.value = Number((e.target as HTMLSelectElement).value);
  text.value = examples[sample.value][1];
  invalidate();
}
</script>
<template>
  <div class="row title">
    <div>
      <h1>AI 识别实验</h1>
      <small>仅用于虚构样本，不改变线上权限或策略</small>
    </div>
    <div class="tools">
      <span class="tag" :class="{ ok: !disabled }"
        >{{ site?.name }} · {{ live ? "V" + head?.version : "版本未知" }} ·
        {{ disabled ? "不可用" : "AI 已加载" }}</span
      >
      <select
        aria-label="站点"
        :value="s.selected"
        @change="
          invalidate();
          index = 0;
          select(($event.target as HTMLSelectElement).value);
        "
      >
        <option v-for="x in s.sites" :key="x.site_id" :value="x.site_id">
          {{ x.name }}
        </option>
      </select>
      <select aria-label="文本字段" v-model="index">
        <option v-for="(f, i) in paths" :key="f.route + f.path" :value="i">
          {{ f.route }} · {{ f.path }}
        </option>
      </select>
    </div>
  </div>
  <p class="notice" v-if="disabled || loadError">{{ loadError || disabled }}</p>
  <p class="error" v-if="error">{{ error }}</p>
  <div class="lab">
    <section class="card">
      <div class="row">
        <h2>输入文本</h2>
        <select aria-label="虚构样例" :value="sample" @change="choose">
          <option disabled value="-1">手动输入</option>
          <option v-for="(e, i) in examples" :key="i" :value="i">
            {{ e[0] }}
          </option>
        </select>
      </div>
      <textarea
        v-model="text"
        aria-label="输入文本"
        placeholder="请仅输入虚构样本"
        autocomplete="off"
        spellcheck="false"
        @input="sample = -1"
      ></textarea>
      <div class="row">
        <select aria-label="识别来源" v-model="mode">
          <option value="CONFIGURED">按策略 · {{ target?.source }}</option>
          <option value="RULE_ONLY">仅规则</option>
          <option value="MODEL_ONLY">仅模型</option>
          <option value="HYBRID">联合识别</option>
        </select>
        <div class="tools">
          <button @click="clear">清空</button
          ><button
            class="primary"
            @click="analyze"
            :disabled="!!disabled || busy || !text"
          >
            <Play />{{ busy ? "分析中…" : "运行对比" }}
          </button>
        </div>
      </div>
    </section>
    <section class="card">
      <div class="row">
        <h2>脱敏预览</h2>
        <small>模拟业务属性 · 字段最终动作</small>
      </div>
      <div class="columns">
        <div
          v-for="(b, i) in [answer?.branches[0], answer?.branches[1]]"
          :key="i"
          class="preview"
        >
          <select
            :aria-label="'条件' + (i ? 'B' : 'A')"
            :value="i ? second : first"
            @change="
              i
                ? (second = ($event.target as HTMLSelectElement).value)
                : (first = ($event.target as HTMLSelectElement).value)
            "
          >
            <option v-for="(name, k) in scenarios" :key="k" :value="k">
              {{ i ? "B" : "A" }} · {{ name }}
            </option>
          </select>
          <template v-if="b"
            ><p class="wrap">{{ b.output }}</p>
            <small
              ><b>{{ labels[b.action] }} · {{ b.action }}</b
              >　{{ reasons[b.reason] || b.reason }}</small
            ></template
          >
          <p v-else class="muted">等待分析</p>
        </div>
      </div>
    </section>
    <section class="card">
      <div class="row">
        <h2>
          实体定位 <small> / {{ entities.length }}</small>
        </h2>
        <small>Unicode 码点 [start,end)</small>
      </div>
      <template v-if="answer">
        <p class="notice wrap">
          实验 {{ answer.experimentId }}<br />管理端 {{ answer.adminMs }} ms ·
          内部往返 {{ answer.waitMs }} ms（调度 {{ answer.queueMs }} / 代理执行
          {{ answer.proxyMs }} / 通信等余量 {{ answer.overheadMs }} ms） ·
          其中模型 {{ answer.modelMs < 0 ? "未执行" : answer.modelMs + " ms" }}
        </p>
        <div class="highlight wrap">
          <template v-for="(part, i) in pieces" :key="i"
            ><button
              v-if="part.index >= 0"
              :class="{ chosen: part.index === focus }"
              @click="focus = part.index"
            >
              {{ part.value }}</button
            ><template v-else>{{ part.value }}</template></template
          >
        </div>
        <p v-if="answer.status === 'EMPTY'" class="muted">
          执行完成，未检出实体
        </p>
        <p v-if="answer.status === 'FALLBACK'" class="notice">
          异常保护回退，原始命中不代表成功合并。
        </p>
        <button
          class="entity"
          v-for="(e, i) in entities"
          :key="i"
          :class="{ chosen: i === focus }"
          @click="focus = i"
        >
          <b class="wrap">{{ surface(e) }}</b><span>{{ e.type }}</span
          ><small>[{{ e.start }},{{ e.end }}) · {{ e.detectionSource }}</small>
        </button>
        <p>
          <small
            >{{ answer.mode }} · 规则
            {{ answer.mode === "MODEL_ONLY" ? "未执行" : answer.rules.length }}
            · 模型 {{ answer.model ? answer.predictions.length : "未执行" }} ·
            {{ answer.elapsedMs }} ms</small
          >
        </p>
        <small
          >{{
            answer.model
              ? "真实模型推理 · BIO 约束解码 · 清单 " +
                answer.model.slice(0, 12)
              : "仅使用规则"
          }}
          · 完成不保证覆盖全部敏感信息</small
        >
      </template>
      <div class="empty" v-else><FlaskConical />运行后可点选原文中的实体</div>
    </section>
    <section class="card">
      <div class="row">
        <h2>判定详情</h2>
        <span class="tag ok" v-if="selected">{{ selected.type }}</span>
      </div>
      <template v-if="selected && answer">
        <template v-if="selected.type === 'PROJECT'">
          <div class="row">
            <b>{{
              selected.project
                ? states[selected.project.state] +
                  " · " +
                  selected.project.state
                : "未提供"
            }}</b><small>Softmax 分数未经校准</small>
          </div>
          <div class="scores" v-if="selected.project">
            <div v-for="(name, key) in states" :key="key">
              <small>{{ name }}</small>
              <div class="meter">
                <i
                  :style="{ width: 100 * selected.project.scores[key] + '%' }"
                ></i>
              </div>
              {{ (selected.project.scores[key] * 100).toFixed(2) }}%
            </div>
          </div>
          <p v-if="multiple" class="notice">
            资源关联未确认，不能将单一项目资格扩展至其他提及。
          </p>
        </template>
        <div v-for="(b, i) in answer.branches" :key="i" class="decision">
          <div class="row">
            <b>{{ i ? "B" : "A" }} · {{ reasons[reason(b)] || reason(b) }}</b
            ><span class="tag">{{ trace(b)?.action || b.action }}</span>
          </div>
          <small class="wrap"
            >{{ reason(b) }} · {{ trace(b)?.policy || "字段决定" }} ·
            {{ b.scene }} · {{ b.fieldAllowed ? "可查看" : "无权限" }} ·
            {{ b.published ? "业务确认公开" : "未确认公开" }} ·
            {{ b.member ? "成员" : "非成员" }}</small
          >
        </div>
        <small>实体动作服从最终字段保护。公开状态不能单独授予权限。</small>
      </template>
      <div v-else class="empty">
        <ArrowLeftRight />{{
          answer ? "没有可查看的实体判定" : "对照同一次识别下的两组业务条件"
        }}
      </div>
    </section>
  </div>
</template>
<style scoped>
select[aria-label="文本字段"] {
  max-width: min(380px, 100%);
}
.entity b {
  min-width: 0;
}
@media (max-width: 600px) {
  .title .tools {
    max-width: 100%;
  }
  .entity b {
    grid-column: span 2;
  }
  .entity small {
    grid-column: 2;
    grid-row: 2;
  }
}
.lab,
.columns {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 14px;
}
.lab .card {
  grid-column: auto;
}
textarea,
.highlight {
  width: 100%;
  font: inherit;
  line-height: 1.8;
  border: 1px solid var(--edge);
  border-radius: 8px;
  padding: 12px;
  color: inherit;
}
textarea {
  resize: vertical;
  height: 104px;
  display: block;
  margin-bottom: 12px;
}
textarea:focus {
  outline: 1px solid #00896f;
}
.preview,
.highlight,
.entity.chosen {
  background: #f0f8f6;
}
.preview {
  border-radius: 8px;
  min-width: 0;
  padding: 10px;
}
.preview select {
  max-width: 100%;
  width: 100%;
  padding: 0 4px;
}
.preview b,
.decision b {
  color: #00765a;
}
.preview p {
  min-height: 38px;
  margin: 9px 0;
}
.highlight {
  margin-bottom: 10px;
  max-height: 200px;
  overflow: auto;
}
.highlight button {
  display: inline;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  background: #caeee4;
  border-radius: 4px;
  padding: 0 3px;
  color: #006652;
}
.highlight .chosen {
  background: #007e66;
  color: white;
}
.entity {
  display: grid;
  width: 100%;
  grid-template-columns: 1fr auto auto;
  text-align: left;
  gap: 12px;
  border-bottom: 1px solid var(--edge);
  padding: 10px;
  border-radius: 6px;
  font-size: 13px;
}
.empty,
.muted {
  color: var(--muted);
}
.empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 12px;
  padding: 36px 0;
}
.empty svg {
  width: 28px;
  height: 28px;
  color: #189479;
}
.scores {
  margin: 12px 0;
  display: grid;
  grid-template-columns: repeat(4, 1fr);
  gap: 12px;
  font-size: 13px;
}
.meter {
  height: 6px;
  border-radius: 6px;
  background: #e8eff1;
  margin: 6px 0;
}
.meter i {
  display: block;
  background: #009679;
  height: 100%;
  border-radius: 6px;
}
.decision {
  border-top: 1px solid var(--edge);
  padding: 9px 0;
}
@media (max-width: 1100px) {
  .lab {
    grid-template-columns: minmax(0, 1fr);
  }
}
@media (max-width: 600px) {
  .columns {
    grid-template-columns: minmax(0, 1fr);
  }
  .entity {
    grid-template-columns: 1fr auto;
  }
  .entity small {
    grid-column: span 2;
  }
  .scores {
    gap: 5px;
  }
}
</style>
