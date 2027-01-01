<script setup lang="ts">
import { ref, computed, onUnmounted } from "vue";
import { useRoute, useRouter } from "vue-router";
import { ElDrawer, ElPagination, ElMessage } from "element-plus";
import { Copy, RefreshCw, ChevronRight, ListFilter } from "@lucide/vue";
import { useSession } from "./api";
import { time, kind, type Publication } from "./types";
import {
  summary,
  label,
  health,
  type Row,
  type Sync,
  type Trace,
} from "./audit";
import Compare from "./Compare.vue";
const q = useRoute().query,
  s = useSession(),
  router = useRouter();
const site = ref(String(q.siteId ?? s.selected)),
  range = ref(q.from ? "snapshot" : "60"),
  view = ref(String(q.view || "all").replace(/^fields$/, "masked"));
const tabs = {
  all: "全部请求",
  protection: "请求防护",
  blocked: "规则拦截",
  masked: "数据脱敏",
  fallback: "异常回退",
};
const filters = ref({ waf: "", entity: "", action: "", cause: "", id: "" });
const options = {
  waf: ["PASS", "ALERT", "BLOCK", "LIMITED", "BANNED"],
  action: ["KEEP", "PARTIAL", "REPLACE", "HIDE"],
  entity: [
    "PROJECT",
    "PERSON",
    "EMAIL",
    "STUDENT_ID",
    "PHONE",
    "ID_CARD",
    "ORGANIZATION",
    "UNKNOWN",
  ],
  cause: [
    "INVALID_FORMAT",
    "EMPTY",
    "DENIED",
    "STRICT",
    "FIELD_HIDDEN",
    "MODEL_TIMEOUT",
    "TIMEOUT",
    "NATIVE_ERROR",
    "UNAVAILABLE",
    "INCOMPLETE",
    "INVALID_ENTITY",
    "RULE_FAILURE",
    "QUEUE_FULL",
    "INFERENCE_FAILED",
    "GRANT_TIMEOUT",
    "GRANT_INVALID",
    "GRANT_SERVICE",
    "JSON_PARSE",
    "REBUILD",
    "RESPONSE_PROCESSING",
    "RESPONSE_SIZE",
  ],
};
const names = {
  waf: "规则动作",
  action: "字段动作",
  entity: "实体类型",
  cause: "处理原因",
};
const result = ref<{
  items: Row[];
  total: number;
  fields: number;
  from: number;
  to: number;
}>();
const sync = ref<Record<string, Sync | null>>({}),
  more = ref(false),
  error = ref(""),
  loading = ref(false),
  page = ref(1),
  compare = ref<Publication>();
const focused = ref<Row>(),
  entry = ref<{ trace: Trace; publications: Publication[] }>(),
  t = computed(() => entry.value?.trace),
  problem = ref("");
const discrepancy = ref("");
let ctl: AbortController | undefined, detail: AbortController | undefined;
function close() {
  detail?.abort();
  focused.value = undefined;
  entry.value = undefined;
  compare.value = undefined;
}
onUnmounted(() => {
  ctl?.abort();
  close();
});
async function search(n = 1) {
  ctl?.abort();
  const c = (ctl = new AbortController());
  const f = filters.value;
  error.value = "";
  discrepancy.value = "";
  loading.value = false;
  const old = result.value;
  result.value = undefined;
  sync.value = {};
  if (!s.can("AUDIT_READ")) {
    error.value = "无权读取业务审计";
    return;
  }
  if (f.id && !/^[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}$/i.test(f.id)) {
    error.value = "请输入完整的请求 ID";
    return;
  }
  const end =
    range.value === "snapshot"
      ? Number(q.to)
      : n !== 1 && old
        ? old.to
        : Date.now();
  const from =
    range.value === "snapshot"
      ? Number(q.from)
      : end - Number(range.value) * 60000;
  const query = new URLSearchParams({
    from: String(from),
    to: String(end),
    view: view.value,
    page: String(n),
  });
  if (site.value) query.set("siteId", site.value);
  for (const [key, v] of Object.entries(f)) if (v) query.set(key, v);
  loading.value = true;
  try {
    const [data, states] = await Promise.all([
      s.api<NonNullable<(typeof result)["value"]>>(
        "/audit?" + query,
        "GET",
        undefined,
        c.signal,
      ),
      s.api<typeof sync.value>(
        "/audit/status" + (site.value ? "?siteId=" + site.value : ""),
        "GET",
        undefined,
        c.signal,
      ),
    ]);
    if (c.signal.aborted) return;
    result.value = data;
    sync.value = states;
    page.value = n;
    if (
      range.value === "snapshot" &&
      site.value === q.siteId &&
      view.value === (q.view === "fields" ? "masked" : q.view) &&
      !Object.values(f).some(Boolean)
    ) {
      const count = q.view === "fields" ? data.fields : data.total;
      if (Number(q.expected) !== count)
        discrepancy.value =
          "首页 " +
          q.expected +
          "，明细 " +
          count +
          "。统计与明细截止点可能不同，补采中或记录不完整。";
    }
  } catch (e) {
    if (!c.signal.aborted) error.value = (e as Error).message;
  } finally {
    if (!c.signal.aborted) loading.value = false;
  }
}
async function open(row: Row) {
  close();
  focused.value = row;
  problem.value = "";
  const c = (detail = new AbortController());
  try {
    const data = await s.api<NonNullable<typeof entry.value>>(
      "/audit/" + row.site + "/" + row.request_id,
      "GET",
      undefined,
      c.signal,
    );
    if (!c.signal.aborted) entry.value = data;
  } catch (e) {
    if (!c.signal.aborted)
      problem.value = "记录已过期或无法读取 · " + (e as Error).message;
  }
}
async function copy(id: string) {
  try {
    await navigator.clipboard.writeText(id);
    ElMessage.success("已复制请求 ID");
  } catch {
    ElMessage.warning("请手动选择请求 ID");
  }
}
search();
</script>
<template>
  <div class="row title">
    <h1>安全审计</h1>
    <div class="tools">
      <button v-if="q.from" class="link" @click="router.back()">
        返回总览
      </button>
      <select v-model="site" aria-label="审计站点" @change="search()">
        <option value="">全部站点</option>
        <option v-for="x in s.sites" :key="x.site_id" :value="x.site_id">
          {{ x.name }}
        </option>
      </select>
      <select v-model="range" aria-label="审计时段" @change="search()">
        <option v-if="q.from" value="snapshot">总览时间范围</option>
        <option value="15">最近 15 分钟</option>
        <option value="60">最近 1 小时</option>
        <option value="1440">最近 24 小时</option>
      </select>
      <button class="outline" aria-label="刷新审计" @click="search()">
        <RefreshCw />
      </button>
    </div>
  </div>
  <section class="card audit">
    <div class="tabs">
      <button
        v-for="(name, key) in tabs"
        :key="key"
        :class="{ on: view === key }"
        @click="
          view = key;
          search();
        "
      >
        {{ name }}
      </button>
    </div>
    <form class="tools" @submit.prevent="search()">
      <input
        placeholder="精确查询 requestId"
        aria-label="请求 ID"
        maxlength="36"
        autocomplete="off"
        v-model.trim="filters.id"
      />
      <button type="submit" class="primary">查询</button
      ><button type="button" class="outline" @click="more = !more">
        <ListFilter />筛选
        {{ Object.values(filters).filter(Boolean).length || "" }}
      </button>
      <button
        type="button"
        class="link"
        @click="
          filters = { waf: '', entity: '', action: '', cause: '', id: '' };
          search();
        "
      >
        清空
      </button>
      <div v-if="more" class="tools extended">
        <select
          v-for="(items, k) in options"
          :key="k"
          :aria-label="names[k]"
          v-model="filters[k]"
          @change="search()"
        >
          <option value="">{{ names[k] }}</option>
          <option v-for="v in items" :key="v" :value="v">{{ label(v) }}</option>
        </select>
      </div>
    </form>
    <p v-if="loading">正在读取审计记录…</p>
    <p v-if="error" class="error">{{ error }}</p>
    <template v-if="result">
      <div class="row meta">
        <span
          >涉及 <b>{{ result.total }}</b> 个请求 · 共修改
          <b>{{ result.fields }}</b> 个字段</span
        ><small>{{ time(result.from) }} — {{ time(result.to) }}</small>
      </div>
      <details v-for="(h, k) in sync" :key="k" class="sync">
        <summary>
          {{ s.name(String(k)) }} · {{ health(h) }}　最近同步
          {{ time(h?.last) }} · 已补采 {{ h?.recovered ?? "—" }}
        </summary>
        <span v-if="h"
          >待采 {{ h.pending }} 段 · 丢弃 {{ h.dropped }} · 写入失败
          {{ h.failures }} · 淘汰 {{ h.expired }} · 缺段 {{ h.gaps }} · 异常
          {{ h.invalid }} · 截断 {{ h.truncated }} · 代理心跳
          {{ time(h.heartbeat) }}</span
        >
      </details>
      <p class="notice" v-if="discrepancy">{{ discrepancy }}</p>
      <div class="scroll" v-if="result.items.length">
        <table>
          <thead>
            <tr>
              <th>结束时间 / 站点</th>
              <th>方法与路由模板 / 请求 ID</th>
              <th>请求处置</th>
              <th>修改字段</th>
              <th>保护回退</th>
              <th>HTTP</th>
              <th>耗时</th>
              <th>追踪</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="r in result.items" :key="r.request_id" @click="open(r)">
              <td>
                {{ time(r.ended) }}<small>{{ s.name(r.site) }}</small>
              </td>
              <td>
                <b>{{ r.method }}</b> {{ r.route || "未匹配"
                }}<small
                  ><button title="复制请求 ID" @click.stop="copy(r.request_id)">
                    {{ r.request_id.slice(0, 12) }}…<Copy /></button
                ></small>
              </td>
              <td>
                <span
                  class="pill"
                  :class="{
                    warn: r.waf === 'BLOCK' || r.disposition === 'ERROR',
                  }"
                  >{{ label(r.disposition) }}</span><small
                  v-if="r.waf === 'ALERT'"
                  >告警放行</small
                >
              </td>
              <td>{{ r.changes }}<small v-if="r.truncated">明细截断</small></td>
              <td :class="{ warn: r.fallback }">
                {{ r.fallback ? label(r.failure) : "无" }}
              </td>
              <td>{{ r.status || "—" }}</td>
              <td>{{ r.duration }} ms</td>
              <td>
                <button class="link" @click.stop="open(r)">
                  详情<ChevronRight />
                </button>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <p v-else class="empty">
        当前范围暂无匹配记录，请检查时间、筛选与采集状态。
      </p>
      <ElPagination
        v-if="result.total > 20"
        layout="prev,pager,next"
        :pager-count="5"
        :page-size="20"
        :current-page="page"
        :total="result.total"
        @current-change="search"
      />
    </template>
  </section>
  <ElDrawer
    title="请求追踪"
    :model-value="!!focused"
    size="min(730px,96vw)"
    @close="close"
  >
    <div class="trace" v-if="focused">
      <div class="verdict">
        <h2>{{ summary(focused) }}</h2>
        {{ s.name(focused.site) }} · {{ focused.method }}
        {{ focused.route || "未匹配" }} · {{ focused.duration }} ms<br />
        <code>{{ focused.request_id }}</code>
        <button title="复制请求 ID" @click="copy(focused.request_id)">
          <Copy />
        </button>
      </div>
      <p v-if="problem" class="error">{{ problem }}</p>
      <p v-else-if="!t">读取处理阶段…</p>
      <template v-if="t">
        <small
          >{{ time(t.started) }} → {{ time(focused.ended) }} · 实例
          {{ t.instance.slice(0, 8) }}</small
        >
        <ol>
          <li>
            <b>请求检测</b> {{ label(focused.waf) }}
            <em v-if="t.rules">规则 V{{ t.rules }}</em>
            <div v-for="h in t.hits" :key="h.id">
              {{ h.id }} · {{ h.type }} · {{ label(h.action) }}
            </div>
            <small v-if="t.omittedHits"
              >另有 {{ t.omittedHits }} 条命中未展开</small
            >
          </li>
          <li>
            <b>上游转发</b> {{ label(t.forwarding) }} {{ t.upstream || "" }}
          </li>
          <li>
            <b>业务授权</b>
            {{
              t.auth
                ? label(t.auth)
                : t.upstream === 403
                  ? "上游返回 403，授权原因未采集"
                  : t.forwarding === "NOT_ATTEMPTED"
                    ? "无上游授权查询"
                    : "未执行或未采集"
            }}
            · {{ t.authMode }} {{ t.scene }}
            <em v-if="t.authMs >= 0">批量查询 {{ t.authMs }} ms</em>
          </li>
          <li>
            <b>敏感识别</b>
            {{
              t.types.map(label).join("、") ||
              (t.fields ? "无实体明细" : "未执行或未采集")
            }}<small v-if="t.types.includes('PROJECT')"
              >模型仅描述公开语义，成员资格与公开资格来自业务授权。</small
            >
          </li>
          <li>
            <b>动态脱敏</b>
            {{ t.fields ? "检查 " + t.fields + " 个字段" : "未执行或未采集" }}
            <em v-if="t.policy">脱敏 V{{ t.policy }}</em>
            <div v-if="t.fields">
              交付 · 部分遮蔽 {{ t.partial }}　替换 {{ t.replaced }}　隐藏
              {{ t.hidden }}
            </div>
            <strong class="warn" v-if="focused.truncated"
              >明细不完整，省略 {{ focused.truncated }} 个字段</strong
            >
            <details
              v-for="(f, i) in t.details"
              :key="i"
              :open="f.cause === 'INVALID_FORMAT'"
            >
              <summary>
                <span
                  >{{ f.ordinal ? "#" + f.ordinal + " " : ""
                  }}{{ f.path }}</span
                >
                · <b>{{ label(f.action) }}</b> {{ label(f.cause) }}
              </summary>
              <div>
                字段许可 {{ f.allowed ? "是" : "否" }}
                <template v-if="f.entities.some((e) => e.type === 'PROJECT')">
                  · 项目成员 {{ f.member ? "是" : "否" }} · 业务公开资格
                  {{ f.published ? "是" : "否" }}</template
                >
                · {{ f.cause }}
              </div>
              <div v-for="(e, j) in f.entities" :key="j">
                {{ label(e.type) }} / {{ e.source }}
                {{ e.state ? label(e.state) : "" }} → {{ label(e.action) }} ·
                {{ e.policy }} {{ e.basis }}
              </div>
              <div v-if="f.omitted">另有 {{ f.omitted }} 条实体未展示</div>
            </details>
          </li>
          <li>
            <b>响应交付</b> {{ t.delivered ? "写出完成" : "未确认" }} ·
            {{ focused.fallback ? "保护回退" : "无异常回退" }}
            <div>{{ t.causes.map(label).join(" · ") }}</div>
          </li>
        </ol>
        <h2>关联发布</h2>
        <button
          v-for="v in entry?.publications"
          :key="v.publish_id"
          class="link"
          @click="compare = v"
        >
          {{ kind(v.config_type) }} V{{ v.target_version }} ·
          查看发布记录<ChevronRight />
        </button>
        <small v-if="!entry?.publications.length">无对应的已生效发布记录</small>
      </template>
    </div>
  </ElDrawer>
  <Compare
    linked
    v-if="compare"
    :record="compare"
    @close="compare = undefined"
  />
</template>
<style scoped>
.tabs,
.meta {
  display: flex;
  flex-wrap: wrap;
  gap: 16px;
  margin-bottom: 16px;
}
.tabs {
  border-bottom: 1px solid var(--edge);
}
.tabs button {
  padding: 4px 3px 13px;
  color: #516578;
  border-bottom: 3px solid transparent;
}
.tabs .on {
  color: #00795f;
  border-color: currentColor;
  font-weight: 600;
}
.audit input {
  border: 1px solid var(--edge);
  border-radius: 7px;
  padding: 9px;
  width: min(335px, 100%);
  min-width: 0;
}
.extended {
  flex-basis: 100%;
}
.meta {
  margin: 20px 0 8px;
}
.sync {
  color: #516578;
  font-size: 13px;
  line-height: 1.9;
}
.scroll {
  margin: 12px 0;
}
tbody tr,
summary {
  cursor: pointer;
}
tbody tr:hover {
  background: #f5faf9;
}
.pill,
.verdict {
  background: #e9f7f1;
  color: #076650;
  border-radius: 6px;
  padding: 5px 8px;
}
.warn {
  color: #9d4514;
  background: #fff4e9;
}
.empty {
  text-align: center;
  padding: 40px 0;
}
.trace {
  overflow-wrap: anywhere;
  font-size: 14px;
  line-height: 1.85;
  color: #425769;
}
.verdict {
  padding: 14px 16px;
  margin-bottom: 10px;
}
.trace ol {
  list-style: none;
  counter-reset: stage;
  padding: 0 0 0 13px;
  margin: 24px 0;
}
.trace li {
  counter-increment: stage;
  position: relative;
  padding: 0 0 18px 24px;
  border-left: 2px solid #cae6df;
}
.trace li:last-child {
  border-color: transparent;
  padding-bottom: 0;
}
.trace li:before {
  content: counter(stage);
  position: absolute;
  left: -14px;
  top: 0;
  border-radius: 50%;
  background: #08795f;
  color: white;
  width: 26px;
  text-align: center;
}
.trace li > b {
  margin-right: 10px;
  color: #163644;
  font-size: 15px;
}
.trace em {
  font-style: normal;
  color: #00795f;
  margin-left: 6px;
}
.trace details {
  border: 1px solid var(--edge);
  border-radius: 8px;
  margin-top: 6px;
  padding: 6px 10px;
  font-size: 13px;
}
.trace details[open] {
  background: #f6f9fa;
}
.trace summary span {
  font-family: monospace;
}
.trace .link {
  margin: 8px 12px 0 0;
}
@media (max-width: 600px) {
  .tabs {
    gap: 8px;
  }
  .tabs button {
    padding: 4px;
    font-size: 13px;
  }
  .audit table,
  .audit tbody {
    display: block;
    min-width: 0;
    width: 100%;
  }
  .audit thead {
    display: none;
  }
  .audit tbody tr {
    display: grid;
    grid-template-columns: 1fr 1fr;
    gap: 6px 10px;
    border-top: 1px solid var(--edge);
    padding: 14px 0;
  }
  .audit td {
    border: none;
    padding: 2px;
    white-space: normal;
    overflow-wrap: anywhere;
  }
  .audit td:nth-child(-n + 2) {
    grid-column: span 2;
  }
  .audit td small {
    display: inline-block;
    margin-left: 8px;
  }
  .audit td:nth-child(4)::before {
    content: "修改字段 · ";
  }
  .audit td:nth-child(5)::before {
    content: "回退 · ";
  }
  .audit td:nth-child(6)::before {
    content: "HTTP ";
  }
  .audit td:nth-child(even):nth-child(n + 4) {
    text-align: right;
  }
  .tabs {
    display: grid;
    grid-template-columns: repeat(3, 1fr);
    width: 100%;
  }
  .audit {
    padding: 12px;
  }
  .trace ol {
    padding-left: 12px;
  }
  .trace li {
    padding-left: 18px;
  }
}
</style>
