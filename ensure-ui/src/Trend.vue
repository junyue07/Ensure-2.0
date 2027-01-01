<script setup lang="ts">
import { onMounted, onUnmounted, watch, ref } from "vue";
import { init, use, type ECharts } from "echarts/core";
import { LineChart, BarChart } from "echarts/charts";
import {
  GridComponent,
  LegendComponent,
  TooltipComponent,
  AxisPointerComponent,
} from "echarts/components";
import { CanvasRenderer } from "echarts/renderers";
import type { Report, Counts } from "./types";
import { time } from "./types";
use([
  LineChart,
  BarChart,
  GridComponent,
  LegendComponent,
  TooltipComponent,
  AxisPointerComponent,
  CanvasRenderer,
]);
const props = defineProps<{ report: Report }>();
const root = ref<HTMLDivElement>(),
  response = ref(false);
let chart: ECharts | undefined, observer: ResizeObserver;
function draw() {
  const rows = props.report.trend;
  const fields: [keyof Counts, string, string][] = [
    ["requests", "业务请求", "#00977b"],
    ...((response.value
      ? [
          ["masked", "脱敏响应", "#7866dc"],
          ["fallback", "保护回退", "#ee9835"],
        ]
      : [
          ["blocked", "规则拦截", "#db5357"],
          ["alerts", "告警放行", "#ec9625"],
          ["limited", "限流", "#537de0"],
          ["banned", "封禁", "#895f9a"],
        ]) as [keyof Counts, string, string][]),
  ];
  chart?.setOption(
    {
      animation: false,
      grid: [
        { left: 36, right: 16, top: 40, height: "32%" },
        { left: 36, right: 16, top: "59%", bottom: 25 },
      ],
      tooltip: {
        trigger: "axis",
        confine: true,
        renderMode: "richText",
        formatter: (v: { dataIndex: number }[]) => {
          if (!v.length) return "";
          const r = rows[v[0].dataIndex];
          return [
            time(r.time) + (r.partial ? " · 部分覆盖" : ""),
            ...fields.map(([k, l]) => l + "   " + (r.counts?.[k] ?? "缺测")),
          ].join("\n");
        },
      },
      legend: {
        top: 0,
        bottom: "auto",
        selectedMode: false,
        icon: "circle",
        itemWidth: 8,
        itemHeight: 8,
        itemGap: 10,
        textStyle: { fontSize: 11, color: "#516475" },
      },
      axisPointer: { link: [{ xAxisIndex: "all" }] },
      xAxis: [0, 1].map((i) => ({
        gridIndex: i,
        type: "category",
        data: rows.map((r) => new Date(r.time).toTimeString().slice(0, 5)),
        axisLine: { show: false },
        axisTick: { show: false },
        axisLabel: { show: i === 1, color: "#617583", hideOverlap: true },
      })),
      yAxis: [0, 1].map((i) => ({
        gridIndex: i,
        type: "value",
        minInterval: 1,
        splitNumber: 2,
        axisLabel: { color: "#728492" },
        splitLine: { lineStyle: { color: "#e5ecef", type: "dashed" } },
      })),
      series: fields.map(([k, name, color], i) => ({
        name,
        color,
        type: i ? "bar" : "line",
        xAxisIndex: i ? 1 : 0,
        yAxisIndex: i ? 1 : 0,
        barMaxWidth: 12,
        stack: i ? "detail" : undefined,
        symbolSize: 5,
        showSymbol: true,
        areaStyle: i ? undefined : { opacity: 0.07 },
        data: rows.map((r) => r.counts?.[k] ?? null),
      })),
    },
    true,
  );
}
onMounted(() => {
  chart = init(root.value!);
  observer = new ResizeObserver(() => chart?.resize());
  observer.observe(root.value!);
  draw();
});
watch([response, () => props.report], draw);
onUnmounted(() => {
  observer.disconnect();
  chart?.dispose();
});
</script>
<template>
  <div class="row">
    <h2>流量与处置趋势</h2>
    <div class="tabs">
      <button :class="{ active: !response }" @click="response = false">
        请求侧</button
      ><button :class="{ active: response }" @click="response = true">
        响应侧
      </button>
    </div>
  </div>
  <div ref="root" class="chart"></div>
</template>
