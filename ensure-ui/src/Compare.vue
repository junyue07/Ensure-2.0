<script setup lang="ts">
import { ElDrawer } from "element-plus";
import { ref, watch } from "vue";
import { useSession } from "./api";
import {
  actions,
  kind,
  status,
  tone,
  time,
  type Kind,
  type Revision,
  type Publication,
} from "./types";
const props = defineProps<{ record: Publication; linked?: boolean }>();
defineEmits(["close"]);
const s = useSession(),
  type = ref(props.record.config_type),
  steps = ref<
    { label: string; v: number; state: string; map: Record<string, string> }[]
  >([]);
const keys = ref<string[]>([]),
  msg = ref("");
watch(
  type,
  async (k, _, cleanup) => {
    const ctl = new AbortController();
    cleanup(() => ctl.abort());
    const site = props.record.site_id;
    steps.value = [];
    keys.value = [];
    msg.value = "读取版本历史…";
    try {
      const [log, history] = await Promise.all([
        s.all<Publication>("/publications?siteId=" + site, ctl.signal),
        s.all<Revision>("/sites/" + site + "/revisions", ctl.signal),
      ]);
      const records = log.filter((x) => x.config_type === k);
      const selected =
        k === props.record.config_type ? props.record : records[0];
      if (!selected) {
        msg.value = "暂无发布记录";
        return;
      }
      const initial =
        selected.operation === "ROLLBACK"
          ? records.find((x) => x.target_version === selected.previous_version)
          : selected;
      const rollback =
        selected.operation === "ROLLBACK"
          ? selected
          : records.find(
              (x) =>
                x.operation === "ROLLBACK" &&
                x.previous_version === selected.target_version,
            );
      const list = [];
      if (initial) list.push({ v: initial.previous_version, label: "变更前" });
      if (initial) list.push({ v: initial.target_version, label: "发布目标" });
      else list.push({ v: selected.previous_version, label: "变更前" });
      if (rollback)
        list.push({ v: rollback.target_version, label: "回滚目标" });
      const data = await Promise.all(
        list.map(async (x) => {
          const meta = history.find(
            (r) => r.config_type === k && r.version === x.v,
          )!;
          const r = await s.api<Revision>(
            "/revisions/" + meta.revision_id,
            "GET",
            undefined,
            ctl.signal,
          );
          return {
            ...x,
            state:
              records.find((t) => t.target_version === x.v)?.status ?? "IMPORT",
            map: actions(JSON.parse(r.content)),
          };
        }),
      );
      if (ctl.signal.aborted) return;
      steps.value = data;
      keys.value = [...new Set(data.flatMap((v) => Object.keys(v.map)))].filter(
        (id) => new Set(data.map((t) => t.map[id])).size > 1,
      );
      msg.value = keys.value.length ? "" : "动作未变化，其他配置请查看历史版本";
    } catch {
      if (!ctl.signal.aborted) msg.value = "无法读取历史版本";
    }
  },
  { immediate: true },
);
</script>
<template>
  <ElDrawer
    :model-value="true"
    title="配置变更详情"
    size="min(680px,100%)"
    @close="$emit('close')"
  >
    <h2>
      {{ s.name(record.site_id) }} · {{ kind(record.config_type) }} V{{
        record.target_version
      }}
    </h2>
    <p>
      <span class="tag" :class="tone(record.status)">{{
        status[record.status]
      }}</span>　{{ record.actor }} · {{ time(record.created_at) }}
    </p>
    <p>生效时间　{{ time(record.applied_at) }} {{ record.error_code }}</p>
    <small class="wrap">SHA-256　{{ record.sha256 }}</small>
    <div class="row rule">
      <h2>策略变更对照</h2>
      <div class="tabs">
        <button
          v-for="k in ['SECURITY_RULES', 'MASKING_POLICIES'] as Kind[]"
          :key="k"
          :class="{ active: type === k }"
          @click="type = k"
        >
          {{ kind(k) }}
        </button>
      </div>
    </div>
    <p>
      策略变更 · 依据版本历史与回执，{{
        linked ? "关联请求所用配置版本" : "未关联业务响应"
      }}
    </p>
    <p>{{ msg }}</p>
    <div class="steps">
      <div v-for="x in steps" :key="x.v" class="card">
        {{ x.label }} · V{{ x.v }}
        <p>{{ status[x.state] || "导入基线" }}</p>
        <div v-for="key in keys" :key="key">
          <small>{{ key }}</small><b>{{ x.map[key] || "—" }}</b>
        </div>
      </div>
    </div>
  </ElDrawer>
</template>
