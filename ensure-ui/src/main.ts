import { createApp } from "vue";
import { createPinia } from "pinia";
import { createRouter, createWebHashHistory } from "vue-router";
import "element-plus/dist/index.css";
import "./style.css";
import App from "./App.vue";
import Monitor from "./Monitor.vue";
import Rules from "./Rules.vue";
import History from "./History.vue";
const router = createRouter({
  history: createWebHashHistory(),
  routes: [
    { path: "/", component: Monitor },
    { path: "/sites/:id?", component: Monitor },
    { path: "/rules", component: Rules },
    { path: "/masking", component: () => import("./Masking.vue") },
    { path: "/lab", component: () => import("./Lab.vue") },
    { path: "/publications", component: History },
    { path: "/audit", component: () => import("./Audit.vue") },
    { path: "/operations", component: History },
    { path: "/:pathMatch(.*)*", redirect: "/" },
  ],
});
createApp(App).use(createPinia()).use(router).mount("#app");
