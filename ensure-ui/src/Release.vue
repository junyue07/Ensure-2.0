<script setup lang="ts">
import { ref, onUnmounted } from "vue";
import { ElDialog, ElButton, ElInput } from "element-plus";
import { useSession } from "./api";
import { status, tone, time, type Publication } from "./types";
const props = defineProps<{ path: string; version: number; title: string }>();
const emit = defineEmits(["close", "sent"]);
const s = useSession(),
  note = ref(""),
  confirming = ref(false),
  busy = ref(false),
  error = ref(""),
  record = ref<Publication>();
let timer: number,
  closed = false;
onUnmounted(() => {
  closed = true;
  clearTimeout(timer);
});
async function poll(left: number) {
  clearTimeout(timer);
  if (!record.value || busy.value) return;
  busy.value = true;
  try {
    const r = await s.api<Publication>(
      "/publications/" + record.value.publish_id,
    );
    record.value = r;
    error.value = "";
    if (
      !closed &&
      left > 0 &&
      ["WRITTEN", "PENDING", "UNCONFIRMED"].includes(r.status)
    )
      timer = window.setTimeout(() => poll(left - 1), 1000);
  } catch {
    error.value = "查询失败，请手动刷新";
  } finally {
    busy.value = false;
  }
}
async function send() {
  if (busy.value) return;
  if (!confirming.value) {
    confirming.value = true;
    return;
  }
  busy.value = true;
  try {
    record.value = await s.api<Publication>(props.path, "POST", {
      version: props.version,
      note: note.value.trim(),
    });
    emit("sent");
    if (!closed) timer = window.setTimeout(() => poll(20), 500);
  } catch (e) {
    error.value = (e as Error).message + "，请关闭后核对发布记录";
  } finally {
    busy.value = false;
  }
}
</script>
<template>
  <ElDialog
    :model-value="true"
    width="min(580px,94vw)"
    :title="record ? '代理加载回执' : confirming ? '再次确认操作' : title"
    :close-on-click-modal="false"
    :show-close="!busy"
    :close-on-press-escape="false"
    @close="emit('close')"
  >
    <template v-if="!record"
      ><h2 v-if="confirming">{{ title }}</h2>
      <slot /><label
        >变更说明<ElInput
          v-model="note"
          :disabled="confirming"
          maxlength="160"
          show-word-limit
          placeholder="请输入变更说明"
      /></label>
      <ElButton
        type="primary"
        :disabled="!note.trim() || !!error"
        :loading="busy"
        @click="send"
        >{{ confirming ? "确认提交" : "继续确认" }}</ElButton
      ></template
    >
    <template v-else
      ><h2>
        {{ s.name(record.site_id) }} · V{{ record.target_version }}　<span
          class="tag"
          :class="tone(record.status)"
          >{{ status[record.status] }}</span
        >
      </h2>
      <p>
        受理于 {{ time(record.created_at) }} · 生效于
        {{ time(record.applied_at) }}
      </p>
      <small class="wrap">SHA-256　{{ record.sha256 }}</small>
      <p>{{ record.error_code }}</p>
      <button class="outline" :disabled="busy" @click="poll(0)">
        刷新回执
      </button></template
    >
    <p class="error">{{ error }}</p></ElDialog
  >
</template>
