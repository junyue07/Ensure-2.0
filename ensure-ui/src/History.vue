<script setup lang="ts">
import { ref, watch, onUnmounted } from "vue";
import { useRoute } from "vue-router";
import { ElDrawer, ElPagination } from "element-plus";
import { useSession } from "./api";
import {
  kind,
  status,
  tone,
  time,
  type Audit,
  type Publication,
  type Page,
  type Revision,
  type Config,
} from "./types";
import Compare from "./Compare.vue";
import Release from "./Release.vue";
const s = useSession(),
  audit = useRoute().path === "/operations",
  history = ref(false),
  page = ref(1),
  total = ref(0),
  error = ref("");
const logs = ref<Audit[]>([]),
  pub = ref<Publication[]>([]),
  revs = ref<Revision[]>([]),
  chosen = ref<Publication>(),
  revision = ref<Revision>(),
  target = ref<Revision>(),
  current = ref<number>();
let controller: AbortController;
async function load() {
  controller?.abort();
  const ctl = (controller = new AbortController());
  error.value = "";
  const id = s.selected;
  const url =
    (audit
      ? "/operations"
      : history.value
        ? "/sites/" + id + "/revisions"
        : "/publications") +
    "?page=" +
    page.value +
    "&pageSize=10" +
    (!history.value && id ? "&siteId=" + id : "");
  try {
    const r = await s.api<Page<never>>(url, "GET", undefined, ctl.signal);
    if (ctl.signal.aborted) return;
    total.value = r.total;
    if (audit) logs.value = r.items;
    else if (history.value) revs.value = r.items;
    else pub.value = r.items;
  } catch (e) {
    if (!ctl.signal.aborted) error.value = (e as Error).message;
  }
}
watch(
  [() => s.selected, history, page],
  () => {
    pub.value = [];
    logs.value = [];
    revs.value = [];
    load();
  },
  { immediate: true },
);
onUnmounted(() => controller.abort());
async function show(r: Revision, rollback = false) {
  try {
    if (rollback) {
      current.value = (
        await s.api<Config>("/sites/" + r.site_id + "/configs/" + r.config_type)
      ).version;
      target.value = r;
    } else
      revision.value = await s.api<Revision>("/revisions/" + r.revision_id);
  } catch (e) {
    error.value = (e as Error).message;
  }
}
</script>
<template>
  <div class="row title">
    <h1>{{ audit ? "操作审计" : "配置发布" }}</h1>
    <div class="tools">
      <select v-model="s.selected" @change="page = 1">
        <option v-if="!history" value="">全部站点</option>
        <option v-for="v in s.sites" :key="v.site_id" :value="v.site_id">
          {{ v.name }}
        </option>
      </select>
      <button class="outline" @click="load">刷新</button>
    </div>
  </div>
  <section class="card">
    <h2 v-if="audit">管理操作记录</h2>
    <div v-else class="tabs">
      <button
        :class="{ active: !history }"
        @click="
          history = false;
          page = 1;
        "
      >
        发布记录</button
      ><button
        :disabled="!s.sites.length"
        :class="{ active: history }"
        @click="
          s.selected ||= s.sites[0].site_id;
          history = true;
          page = 1;
        "
      >
        版本历史
      </button>
    </div>
    <p class="error">{{ error }}</p>
    <div class="scroll">
      <table v-if="audit">
        <thead>
          <tr>
            <th>时间</th>
            <th>站点</th>
            <th>管理员</th>
            <th>操作</th>
            <th>HTTP 结果</th>
            <th>请求编号</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="r in logs" :key="r.request_id">
            <td>{{ time(r.created_at) }}</td>
            <td>{{ r.site_id ? s.name(r.site_id) : "—" }}</td>
            <td>{{ r.username || "—" }}</td>
            <td>{{ r.operation }}</td>
            <td>{{ r.result }}</td>
            <td>{{ r.request_id }}</td>
          </tr>
        </tbody>
      </table>
      <table v-else-if="history">
        <thead>
          <tr>
            <th>创建时间</th>
            <th>类型</th>
            <th>版本</th>
            <th>操作人</th>
            <th>说明</th>
            <th>操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="r in revs" :key="r.revision_id">
            <td>{{ time(r.created_at) }}</td>
            <td>{{ kind(r.config_type) }}</td>
            <td>V{{ r.version }}</td>
            <td>{{ r.actor }}</td>
            <td>{{ r.note }}</td>
            <td>
              <button class="link" @click="show(r)">查看</button>
              <button
                v-if="s.can('CONFIG_ROLLBACK')"
                class="link"
                :aria-label="
                  (r.config_type === 'SECURITY_RULES'
                    ? '回滚规则 V'
                    : '回滚脱敏 V') + r.version
                "
                @click="show(r, true)"
              >
                回滚
              </button>
            </td>
          </tr>
        </tbody>
      </table>
      <table v-else>
        <thead>
          <tr>
            <th>受理时间</th>
            <th>站点</th>
            <th>配置</th>
            <th>操作</th>
            <th>版本</th>
            <th>操作人</th>
            <th>代理回执</th>
            <th></th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="r in pub" :key="r.publish_id">
            <td>{{ time(r.created_at) }}</td>
            <td>{{ s.name(r.site_id) }}</td>
            <td>{{ kind(r.config_type) }}</td>
            <td>{{ r.operation === "ROLLBACK" ? "回滚" : "发布" }}</td>
            <td>V{{ r.previous_version }} → V{{ r.target_version }}</td>
            <td>{{ r.actor }}</td>
            <td>
              <span class="tag" :class="tone(r.status)">{{
                status[r.status]
              }}</span>
            </td>
            <td><button class="link" @click="chosen = r">查看对照</button></td>
          </tr>
        </tbody>
      </table>
      <p v-if="!total">暂无记录</p>
      <small>共 {{ total }} 条</small
      ><ElPagination
        v-model:current-page="page"
        :total="total"
        :page-size="10"
        :pager-count="5"
        layout="prev,pager,next"
      />
    </div>
  </section>
  <Compare v-if="chosen" :record="chosen" @close="chosen = undefined" />
  <ElDrawer
    v-if="revision"
    :model-value="true"
    title="历史版本"
    size="min(620px,100%)"
    @close="revision = undefined"
  >
    <pre class="wrap">{{
      JSON.stringify(JSON.parse(revision.content), null, 2)
    }}</pre>
  </ElDrawer>
  <Release
    v-if="target && current"
    :path="'/revisions/' + target.revision_id + '/rollback'"
    :version="current"
    :title="
      s.name(target.site_id) +
      ' · 回滚' +
      kind(target.config_type) +
      '至 V' +
      target.version +
      ' 的内容'
    "
    @close="
      target = undefined;
      load();
    "
    ><p>当前管理版本 V{{ current }}，回滚将生成更高版本。</p></Release
  >
</template>
