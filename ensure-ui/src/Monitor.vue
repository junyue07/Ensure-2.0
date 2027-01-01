<script setup lang="ts">
import { computed, ref, watch, onUnmounted } from "vue";
import { useRoute, useRouter } from "vue-router";
import { ElSwitch, ElDialog } from "element-plus";
import {
  RefreshCw,
  Activity,
  ShieldBan,
  ScanEye,
  Layers,
  Info,
  ChevronRight,
} from "@lucide/vue";
import { useSession } from "./api";
import {
  kind,
  fmt,
  time,
  tone,
  status,
  fieldCount,
  type Config,
  type Report,
  type Publication,
  type Site,
  type Page,
} from "./types";
import { defineAsyncComponent } from "vue";
const Trend = defineAsyncComponent(() => import("./Trend.vue"));
import Compare from "./Compare.vue";
const s = useSession(),
  route = useRoute(),
  router = useRouter(),
  detail = String(route.params.id || ""),
  home = route.path === "/";
if (detail) s.selected = detail;
const report = ref<Report>(),
  configs = ref<Record<string, Config[]>>({}),
  changes = ref<Publication[]>([]),
  site = ref<Site>();
const error = ref(""),
  auto = ref(true),
  loading = ref(false),
  help = ref(false),
  chosen = ref<Publication>();
const c = computed(() => report.value?.summary ?? null);
const cards = computed(
  () =>
    [
      ["业务请求", c.value?.requests, "次", "含 WAF 拒绝的外部请求", Activity],
      ["WAF 拦截", c.value?.blocked, "次", "仅计最终规则阻断", ShieldBan],
      ["脱敏响应", c.value?.masked, "次", "实际交付且有字段改变", ScanEye],
      ["已处理敏感字段", fieldCount(c.value), "处", "按具体字段去重", Layers],
    ] as const,
);
const bars = computed(
  () =>
    [
      ["部分遮蔽", c.value?.partial],
      ["实体替换", c.value?.replaced],
      ["整字段隐藏", c.value?.hidden],
    ] as const,
);
function audit(
  view: string,
  expected: number | null | undefined,
  siteId = s.selected,
) {
  const r = report.value;
  if (!r || expected == null || !s.can("AUDIT_READ")) return;
  router.push({
    path: "/audit",
    query: { view, siteId, from: r.start, to: r.cutoff, expected },
  });
}
function pct(n?: number) {
  const total = fieldCount(c.value);
  return total && n != null ? +((100 * n) / total).toFixed(1) : null;
}
function online(id: string) {
  return (
    configs.value[id]?.find((row) => row.config_type === "SECURITY_RULES")
      ?.state || "UNKNOWN"
  );
}
function version(id: string, type: string) {
  const v = configs.value[id]?.find((row) => row.config_type === type)?.receipt
    ?.loadedVersion;
  return v ? "V" + v : "—";
}
let pending: AbortController | undefined, timer: number;
function stop() {
  clearTimeout(timer);
  pending?.abort();
  loading.value = false;
}
async function refresh() {
  stop();
  if (document.hidden) return;
  const ctl = (pending = new AbortController()),
    id = s.selected;
  loading.value = true;
  const get = <T,>(url: string) => s.api<T>(url, "GET", undefined, ctl.signal);
  try {
    const [r, o, p, meta] = await Promise.all([
      get<Report>("/dashboard?range=" + s.range + (id ? "&siteId=" + id : "")),
      id
        ? get<Config[]>("/sites/" + id + "/status").then((v) => ({
            configs: { [id]: v },
          }))
        : get<{ configs: Record<string, Config[]> }>("/overview"),
      get<Page<Publication>>(
        "/publications?pageSize=100" + (id ? "&siteId=" + id : ""),
      ),
      detail ? get<Site>("/sites/" + id) : undefined,
    ]);
    if (ctl.signal.aborted) return;
    report.value = r;
    configs.value = o.configs;
    site.value = meta;
    changes.value = p.items
      .sort(
        (a, b) =>
          Number(a.status === "APPLIED") - Number(b.status === "APPLIED"),
      )
      .slice(0, 4);
    error.value = "";
  } catch {
    if (!ctl.signal.aborted)
      error.value = "采集请求失败，保留最近一次成功采集的数据";
  } finally {
    if (!ctl.signal.aborted) {
      loading.value = false;
      if (auto.value) timer = window.setTimeout(refresh, 5000);
    }
  }
}
watch(
  () => [s.selected, s.range],
  () => {
    report.value = undefined;
    chosen.value = undefined;
    refresh();
  },
  { immediate: true },
);
watch(auto, (v) => (v ? refresh() : stop()));
function visibility() {
  if (document.hidden) stop();
  else if (auto.value) refresh();
}
document.addEventListener("visibilitychange", visibility);
onUnmounted(() => {
  stop();
  document.removeEventListener("visibilitychange", visibility);
});
function rules(id: string) {
  s.selected = id;
  router.push("/rules");
}
</script>
<template>
  <div class="row title">
    <h1>{{ home ? "安全总览" : detail ? s.name(detail) : "站点管理" }}</h1>
    <div class="tools">
      <select aria-label="选择站点" v-if="!detail" v-model="s.selected">
        <option value="">全部站点</option>
        <option v-for="x in s.sites" :key="x.site_id" :value="x.site_id">
          {{ x.name }}
        </option>
      </select>
      <button v-else @click="router.push('/sites')">返回站点</button>
      <select aria-label="时间范围" v-model="s.range">
        <option value="15m">最近 15 分钟</option>
        <option value="1h">最近 1 小时</option>
        <option value="24h">最近 24 小时</option>
      </select>
      <small>最近采集 {{ time(report?.collectedAt).split(" ").at(-1) }}</small>
      <label>自动刷新 <ElSwitch v-model="auto" size="small" /></label
      ><button class="outline" @click="refresh" title="刷新" aria-label="刷新">
        <RefreshCw :class="{ spin: loading }" />
      </button>
    </div>
  </div>
  <p class="error" v-if="error">{{ error }}</p>
  <template v-if="report">
    <div
      class="notice"
      v-if="
        report.sites.some(
          (x) => x.state !== 'FRESH' || online(x.id) !== 'ONLINE',
        )
      "
    >
      部分站点缺测或代理状态未知，显示可用采集值。<span
        v-for="x in report.sites"
        :key="x.id"
        >{{ s.name(x.id) }} · {{ status[x.state] }} {{ time(x.last) }}　</span
      >
    </div>
    <section class="card" v-if="site">
      <div class="row">
        <h2>站点详情</h2>
        <button class="primary" @click="rules(detail)">查看防护规则</button>
      </div>
      <p class="wrap">
        {{ site.domains || "单站点" }} · {{ site.auth_mode }} · AI
        {{ site.ai == null ? "未知" : site.ai ? "启用" : "关闭" }} · 上游
        {{ site.upstream }}（可用性未检测）
      </p>
      <small class="wrap">受保护路由　{{ site.routes || "—" }}</small>
      <div class="scroll">
        <table>
          <thead>
            <tr>
              <th>配置</th>
              <th>条目</th>
              <th>管理版本</th>
              <th>磁盘版本</th>
              <th>代理加载</th>
              <th>回执时间</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="v in configs[detail]" :key="v.config_type">
              <td>{{ kind(v.config_type) }}</td>
              <td>{{ v.item_count }}</td>
              <td>V{{ v.version }}</td>
              <td>
                {{ v.diskVersion || "—" }} {{ v.matchesDisk ? "" : "待核对" }}
              </td>
              <td>
                {{ version(detail, v.config_type) }}
                {{ status[v.receipt?.result || "UNKNOWN"] }}
              </td>
              <td>{{ time(v.receipt?.updatedAt) }}</td>
            </tr>
          </tbody>
        </table>
      </div>
    </section>
    <div class="grid">
      <section class="card band">
        <div
          v-for="([label, value, unit, hint, icon], i) in cards"
          :key="label"
        >
          <component :is="icon" :class="'symbol s' + i" />{{ label
          }}<strong
            ><button
              :disabled="value == null || !s.can('AUDIT_READ')"
              :aria-label="'追踪' + label"
              @click="audit(['all', 'blocked', 'masked', 'fields'][i]!, value)"
            >
              {{ fmt(value) }}
            </button>
            <small>{{ unit }}</small></strong
          ><small>{{ hint }}</small>
        </div>
      </section>
      <section class="card wide" v-if="home || detail">
        <Trend :report="report" /><small
          >{{ time(report.start) }} — {{ time(report.cutoff) }} · 每分钟 ·
          {{
            report.trend.some((t) => !t.counts || t.partial)
              ? "部分覆盖，空缺未补零"
              : "完整覆盖"
          }}</small
        >
      </section>
      <section class="card side protection" v-if="home || detail">
        <div class="row">
          <h2>敏感数据保护</h2>
          <button title="统计口径" @click="help = true"><Info /></button>
        </div>
        <div v-for="([name, n], i) in bars" :key="name">
          <div class="row">
            {{ name
            }}<b
              >{{ fmt(n) }} 处　<small>{{
                pct(n) == null ? "—" : pct(n) + "%"
              }}</small></b
            >
          </div>
          <div class="track">
            <div
              :class="'bar b' + i"
              :style="{ width: (pct(n) || 0) + '%' }"
            ></div>
          </div>
        </div>
        <div class="row rule">
          异常保护回退<button
            class="link"
            :disabled="c == null || !s.can('AUDIT_READ')"
            @click="audit('fallback', c?.fallback)"
          >
            {{ fmt(c?.fallback) }} 次
          </button>
        </div>
      </section>
      <section class="card" :class="{ wide: home }">
        <div class="row">
          <h2>站点防护状态</h2>
          <small>上游可用性未检测</small>
        </div>
        <div class="scroll">
          <table>
            <thead>
              <tr>
                <th>站点 / 域名</th>
                <th>代理</th>
                <th>请求</th>
                <th>拦截</th>
                <th>脱敏响应</th>
                <th>回退</th>
                <th>规则 / 脱敏</th>
                <th></th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="x in report.sites" :key="x.id">
                <td>
                  <RouterLink :to="'/sites/' + x.id">{{
                    s.name(x.id)
                  }}</RouterLink><small>{{
                    s.sites.find((t) => t.site_id === x.id)?.domains || "单站点"
                  }}</small>
                </td>
                <td>
                  <span class="tag" :class="tone(online(x.id))">{{
                    status[online(x.id)]
                  }}</span><small
                    >{{ x.covered }}/{{ report.trend.length }} 分钟</small
                  >
                </td>
                <td>
                  <button
                    :disabled="!x.counts || !s.can('AUDIT_READ')"
                    class="link"
                    @click="audit('all', x.counts?.requests, x.id)"
                  >
                    {{ fmt(x.counts?.requests) }}
                  </button>
                </td>
                <td>
                  <button
                    :disabled="!x.counts || !s.can('AUDIT_READ')"
                    class="link"
                    @click="audit('blocked', x.counts?.blocked, x.id)"
                  >
                    {{ fmt(x.counts?.blocked) }}
                  </button>
                </td>
                <td>
                  <button
                    :disabled="!x.counts || !s.can('AUDIT_READ')"
                    class="link"
                    @click="audit('masked', x.counts?.masked, x.id)"
                  >
                    {{ fmt(x.counts?.masked) }}
                  </button>
                </td>
                <td>
                  <button
                    class="link"
                    :disabled="!x.counts || !s.can('AUDIT_READ')"
                    @click="audit('fallback', x.counts?.fallback, x.id)"
                  >
                    {{ fmt(x.counts?.fallback) }}
                  </button>
                </td>
                <td>
                  {{ version(x.id, "SECURITY_RULES") }} /
                  {{ version(x.id, "MASKING_POLICIES") }}
                </td>
                <td>
                  <button
                    class="link"
                    @click="
                      detail ? rules(x.id) : router.push('/sites/' + x.id)
                    "
                  >
                    {{ detail ? "规则" : "详情" }}<ChevronRight />
                  </button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <p v-if="!report.sites.length">暂无已导入的站点</p>
      </section>
      <section class="card side" v-if="home">
        <div class="row">
          <h2>最近配置变更</h2>
          <RouterLink to="/publications">查看全部</RouterLink>
        </div>
        <small>近 100 条中未确认或失败优先 · 不限时间</small>
        <button
          class="change"
          v-for="v in changes"
          :key="v.publish_id"
          @click="chosen = v"
        >
          <span
            >{{ s.name(v.site_id) }} · {{ kind(v.config_type) }} V{{
              v.target_version
            }}<small>{{ v.actor }} · {{ time(v.created_at) }}</small></span
          ><span class="tag" :class="tone(v.status)">{{
            status[v.status]
          }}</span>
        </button>
        <p v-if="!changes.length">暂无配置变更</p>
      </section>
    </div>
  </template>
  <Compare v-if="chosen" :record="chosen" @close="chosen = undefined" />
  <ElDialog v-model="help" title="统计口径" width="min(460px,92vw)"
    >每个实际改变的字段仅计一次。整字段隐藏优先于实体替换、部分遮蔽。占比分母为已处理字段总数。异常保护按请求计数，异常后交付脱敏结果时也计入脱敏响应。正常策略隐藏不算回退。</ElDialog
  >
</template>
