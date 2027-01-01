<script setup lang="ts">
import { ref, onMounted, watch } from "vue";
import { useRouter, useRoute } from "vue-router";
import { ElInput, ElButton, ElDialog, ElMessage } from "element-plus";
import {
  LayoutDashboard,
  Globe,
  ShieldCheck,
  ScanEye,
  FlaskConical,
  GitPullRequest,
  ScrollText,
  ListChecks,
  PanelLeft,
  ChevronRight,
  LogOut,
  KeyRound,
} from "@lucide/vue";
import EnsureBrand from "./EnsureBrand.vue";
import { onUnmounted } from "vue";
const mq = window.matchMedia("(max-width:900px)");
const compact = ref(mq.matches);
function updateWidth() {
  compact.value = mq.matches;
}
mq.addEventListener("change", updateWidth);
onUnmounted(() => mq.removeEventListener("change", updateWidth));
import { useSession } from "./api";
const session = useSession(),
  router = useRouter(),
  route = useRoute();
const nav = [
  ["/", "安全总览", LayoutDashboard],
  ["/sites", "站点管理", Globe],
  ["/rules", "防护规则", ShieldCheck],
  ["/masking", "脱敏策略", ScanEye],
  ["/lab", "AI 识别实验", FlaskConical],
  ["/audit", "安全审计", ListChecks],
  ["/publications", "配置发布", GitPullRequest],
  ["/operations", "操作审计", ScrollText],
] as const;
const ready = ref(false),
  busy = ref(false),
  collapsed = ref(false),
  menu = ref(false),
  change = ref(false);
const username = ref(""),
  password = ref(""),
  next = ref(""),
  error = ref("");
watch(
  () => session.identity,
  (user) => {
    if (!user) {
      change.value = false;
      password.value = next.value = "";
    }
  },
);
function mobile() {
  return window.innerWidth <= 900;
}
onMounted(async () => {
  try {
    await session.restore();
  } catch (e) {
    if (!String(e).includes("会话已过期")) error.value = "无法连接管理端";
  } finally {
    ready.value = true;
  }
});
async function submit(action: string) {
  if (busy.value) return;
  busy.value = true;
  error.value = "";
  try {
    if (action === "login") await session.login(username.value, password.value);
    else {
      if (session.dirty && !confirm("放弃尚未保存的编辑？")) return;
      if (action === "change")
        await session.api("/auth/password", "PUT", {
          currentPassword: password.value,
          newPassword: next.value,
        });
      else await session.api("/auth/logout", "POST");
      session.clear();
      change.value = false;
      menu.value = false;
    }
    await router.replace("/");
  } catch (e) {
    error.value = (e as Error).message;
    if (session.identity) ElMessage.error(error.value);
  } finally {
    busy.value = false;
    password.value = "";
    next.value = "";
  }
}
</script>
<template>
  <main v-if="ready && !session.identity" class="login">
    <form class="card" @submit.prevent="submit('login')">
      <EnsureBrand variant="login" />
      <h1>登录管理平台</h1>
      <label
        >管理员账号<ElInput
          size="large"
          v-model="username"
          autocomplete="username"
          placeholder="请输入账号"
          required
      /></label>
      <label
        >密码<ElInput
          type="password"
          size="large"
          v-model="password"
          autocomplete="current-password"
          placeholder="请输入密码"
          show-password
          required
      /></label>
      <p role="alert" class="error" v-if="error">{{ error }}</p>
      <ElButton type="primary" size="large" native-type="submit" :loading="busy"
        >登 录</ElButton
      >
    </form>
  </main>
  <div v-if="session.identity" class="app" :class="{ collapsed, menu }">
    <div class="shade" @click="menu = false"></div>
    <aside>
      <div class="brand-slot">
        <EnsureBrand :collapsed="collapsed && !compact" />
      </div>
      <p>工作空间</p>
      <RouterLink
        v-for="[url, label, icon] in nav.filter(
          (x) => x[0] !== '/audit' || session.can('AUDIT_READ'),
        )"
        :key="url"
        :to="url"
        :title="label"
        :class="{
          selected:
            url === '/' ? route.path === '/' : route.path.startsWith(url),
        }"
        @click="menu = false"
        ><component :is="icon" /><span>{{ label }}</span></RouterLink
      >
    </aside>
    <div class="body">
      <header>
        <button
          aria-label="切换导航"
          @click="mobile() ? (menu = !menu) : (collapsed = !collapsed)"
        >
          <PanelLeft />
        </button>
        <span class="crumb"
          >管理平台 <ChevronRight />
          <b>{{
            nav.find((n) => n[0] === "/" + route.path.split("/")[1])?.[1]
          }}</b></span
        >
        <div class="grow"></div>
        <button title="修改密码" @click="change = true">
          <KeyRound />{{ session.identity.user.displayName }}
        </button>
        <button @click="submit('logout')"><LogOut />退出</button>
      </header>
      <main><RouterView :key="route.path" /></main>
    </div>
    <ElDialog
      v-model="change"
      title="修改密码"
      width="min(420px,92vw)"
      @closed="password = next = ''"
    >
      <form @submit.prevent="submit('change')">
        <label
          >当前密码<ElInput
            type="password"
            show-password
            v-model="password"
            required /></label
        ><label
          >新密码（14–128 字符）<ElInput
            type="password"
            v-model="next"
            minlength="14"
            maxlength="128"
            required
            show-password /></label
        ><ElButton type="primary" :loading="busy" native-type="submit"
          >确认修改并退出</ElButton
        >
      </form>
    </ElDialog>
  </div>
</template>
