<script setup lang="ts">
import icon from "./assets/brand/logo.6de15efa.webp";
import lettering from "./ensure-wordmark.svg";

withDefaults(
  defineProps<{
    variant?: "sidebar" | "login";
    collapsed?: boolean;
  }>(),
  { variant: "sidebar", collapsed: false },
);
</script>

<template>
  <span
    role="img"
    aria-label="羽戍 Ensure 防御系统"
    class="ys-brand"
    :class="{
      'ys-brand--login': variant === 'login',
      'ys-brand--icon': collapsed,
    }"
  >
    <img class="ys-brand__mark" :src="icon" alt="" aria-hidden="true" />
    <img
      v-if="!collapsed"
      class="ys-brand__letters"
      :src="lettering"
      alt=""
      aria-hidden="true"
    />
  </span>
</template>

<style scoped>
.ys-brand {
  position: relative;
  display: block;
  width: 168px;
  max-width: 100%;
  aspect-ratio: 252 / 86;
  margin: 0 auto;
  overflow: hidden;
  flex-shrink: 0;
}
.ys-brand--login {
  width: 246px;
}
.ys-brand--icon {
  width: 41px;
  aspect-ratio: 1;
}
.ys-brand img {
  display: block;
  position: absolute;
  max-width: none;
  height: auto;
}
.ys-brand .ys-brand__mark {
  width: 51.190476%;
  top: -7.267442%;
  left: -8.134921%;
}
.ys-brand .ys-brand__letters {
  width: 65.873016%;
  top: 0;
  right: 0;
}
.ys-brand--icon .ys-brand__mark {
  width: 150%;
  left: -21.512%;
  top: -7.267442%;
}
</style>
