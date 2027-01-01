import { ref, computed, onUnmounted } from "vue";
import { useSession } from "./api";
import type { Revision } from "./types";
import { confirmed, type Head, type Mask } from "./mask";

// 只把管理、磁盘和在线回执同时吻合的版本交给实验页。
export function useMask() {
  const s = useSession();
  s.selected ||= s.sites[0]?.site_id || "";
  const site = computed(() => s.sites.find((x) => x.site_id === s.selected));
  const head = ref<Head>(),
    base = ref<Mask>(),
    error = ref("");
  let seq = 0,
    disposed = false,
    timer = 0;
  async function refresh() {
    clearTimeout(timer);
    if (disposed || !s.selected) return;
    const id = ++seq;
    try {
      const h = await s.api<Head>(
        "/sites/" + s.selected + "/configs/MASKING_POLICIES",
      );
      if (disposed || id !== seq) return;
      if (!base.value || h.revision_id !== head.value?.revision_id) {
        head.value = undefined;
        const r = await s.api<Revision>("/revisions/" + h.revision_id);
        if (disposed || id !== seq) return;
        base.value = JSON.parse(r.content);
      }
      head.value = h;
      error.value = "";
    } catch (e) {
      if (id === seq) {
        head.value = undefined;
        error.value = (e as Error).message;
      }
    } finally {
      if (!disposed && id === seq) timer = window.setTimeout(refresh, 3000);
    }
  }
  function select(id: string) {
    s.selected = id;
    base.value = undefined;
    head.value = undefined;
    error.value = "";
    refresh();
  }
  onUnmounted(() => {
    disposed = true;
    seq++;
    clearTimeout(timer);
  });
  refresh();
  return {
    s,
    site,
    head,
    base,
    loadError: error,
    select,
    live: computed(() => confirmed(head.value)),
  };
}
