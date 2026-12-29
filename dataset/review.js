"use strict";
const el = id => document.getElementById(id);
const labels = {pending: "待复核", ok: "已确认", revise: "待修改"};
const buttons = document.querySelectorAll("[data-state]");
let batch, rows, decisions, current, visible, dirty = false, loading = false;

function notify(message, error = false) {
    el("notice").textContent = message;
    el("notice").className = error ? "error" : "";
}

function sameKeys(obj, keys) {
    return obj && typeof obj === "object" && !Array.isArray(obj) &&
        Object.keys(obj).length === keys.length && keys.every(k => Object.hasOwn(obj, k));
}

function checkReview(data) {
    if (!sameKeys(data, ["schema", "candidates_sha256", "sample_ids", "decisions"]) ||
        data.schema !== "ensure-review-1" || data.candidates_sha256 !== batch.candidates_sha256 ||
        JSON.stringify(data.sample_ids) !== JSON.stringify(batch.sample_ids) ||
        !sameKeys(data.decisions, [...rows.keys()])) throw Error("复核版本、摘要或 ID 不匹配");
    for (const value of Object.values(data.decisions)) {
        if (!sameKeys(value, ["status", "note"]) || typeof value.note !== "string" ||
            typeof value.status !== "string" || !Object.hasOwn(labels, value.status)) {
            throw Error("复核状态或备注格式错误");
        }
    }
    return data.decisions;
}

function exportData() {
    return {schema: "ensure-review-1", candidates_sha256: batch.candidates_sha256,
            sample_ids: batch.sample_ids, decisions};
}

async function openFile(file, restore) {
    if (!file || loading) return;
    loading = true;
    try {
        const bytes = await file.arrayBuffer();
        const source = new TextDecoder("utf-8", {fatal: true}).decode(bytes);
        let next, data, records;
        if (restore) {
            if (!batch) throw Error("请先选择候选文件");
            records = checkReview(JSON.parse(source));
        } else {
            const hash = await crypto.subtle.digest("SHA-256", bytes);
            const sha = Array.from(new Uint8Array(hash), x => x.toString(16).padStart(2, "0")).join("");
            next = batches.find(b => b.candidates_sha256 === sha);
            if (!next) throw Error("候选文件摘要与已登记批次不一致");
            data = new Map(source.trimEnd().split("\n").map(line => {
                const row = JSON.parse(line);
                return [row.id, row];
            }));
            if (data.size !== next.count || !next.sample_ids.every(id => data.has(id))) throw Error("批次清单异常");
            records = Object.fromEntries([...data.keys()].map(id => [id, {status: "pending", note: ""}]));
        }
        if (dirty && !confirm("有未导出的复核记录。确定放弃当前进度？")) return;
        if (!restore) {
            batch = next;
            rows = data;
        }
        decisions = records;
        dirty = false;
        current = null;
        el("scope").value = "sample";
        el("filter").value = "";
        el("batch").textContent = batch.batch + " · SHA-256 " + batch.candidates_sha256.slice(0, 12) + "… 已核对";
        el("batch").title = batch.candidates_sha256;
        el("save").disabled = false;
        el("start").hidden = true;
        el("workspace").hidden = el("restore").hidden = false;
        render();
        notify(restore ? "已恢复本批次的复核进度。" : "已载入合成候选。若有历史记录，请先恢复进度。");
    } catch (error) {
        notify(error instanceof SyntaxError ? "文件不是有效的 JSON。" : error.message, true);
    } finally {
        loading = false;
    }
}

// Array.from 按码点切分。始终使用文本节点，候选和备注不能注入 HTML。
function showLabels(expanded) {
    const row = rows.get(current);
    const list = el("entities"), text = el("text");
    el("toggle").textContent = expanded ? "隐藏候选标注" : "展开候选标注";
    el("toggle").setAttribute("aria-expanded", String(expanded));
    list.hidden = !expanded;
    list.replaceChildren();
    text.textContent = row.text;
    if (!expanded) return;
    text.replaceChildren();
    const points = Array.from(row.text);
    let start = 0;
    for (const e of row.entities) {
        const mark = document.createElement("mark");
        mark.textContent = points.slice(e.start, e.end).join("");
        mark.className = e.type;
        text.append(points.slice(start, e.start).join(""), mark);
        const li = document.createElement("li");
        li.append(mark.cloneNode(true), " · " + e.type + " [" + e.start + "," + e.end + ")" +
            (e.disclosure ? " · " + e.disclosure : ""));
        list.append(li);
        start = e.end;
    }
    text.append(points.slice(start).join(""));
    if (!row.entities.length) list.textContent = "无目标实体";
}

function render(index = 0) {
    const ids = el("scope").value === "sample" ? batch.sample_ids : [...rows.keys()];
    const filter = el("filter").value;
    visible = ids.filter(id => !filter || decisions[id].status === filter);
    if (!visible.includes(current)) current = visible[Math.min(index, visible.length - 1)];
    el("counts").textContent = "范围 " + ids.length + " 条　" + Object.entries(labels).map(([key, name]) =>
        name + " " + ids.filter(id => decisions[id].status === key).length).join("　");
    el("items").replaceChildren();
    visible.forEach((id, n) => {
        const button = document.createElement("button");
        const title = document.createElement("small");
        title.textContent = (n + 1) + " · " + labels[decisions[id].status];
        button.append(title, rows.get(id).text);
        button.setAttribute("aria-current", String(current === id));
        button.onclick = () => { current = id; render(); };
        el("items").append(button);
    });
    el("empty").hidden = !!current;
    el("card").hidden = !current;
    if (!current) return;
    const n = visible.indexOf(current);
    el("position").textContent = (n + 1) + " / " + visible.length + " · " + current;
    el("prev").disabled = n === 0;
    el("next").disabled = n === visible.length - 1;
    el("note").value = decisions[current].note;
    buttons.forEach(b => b.setAttribute("aria-pressed", String(decisions[current].status === b.dataset.state)));
    showLabels(false);
    el("items").children[n].scrollIntoView({block: "nearest"});
}

function changed() {
    dirty = true;
    notify("进度尚未导出，关闭页面前请保存文件。");
}

for (const name of ["file", "progress"]) {
    el(name).onchange = event => {
        openFile(event.target.files[0], name === "progress");
        event.target.value = "";
    };
}
for (const name of ["scope", "filter"]) el(name).onchange = () => { current = null; render(); };
el("toggle").onclick = () => showLabels(el("entities").hidden);
el("prev").onclick = () => { current = visible[visible.indexOf(current) - 1]; render(); };
el("next").onclick = () => { current = visible[visible.indexOf(current) + 1]; render(); };
el("note").oninput = () => { decisions[current].note = el("note").value; changed(); };
buttons.forEach(b => b.onclick = () => {
    decisions[current].status = b.dataset.state;
    changed();
    render(visible.indexOf(current));
});
el("save").onclick = () => {
    const url = URL.createObjectURL(new Blob([JSON.stringify(exportData(), null, 2)], {type:"application/json"}));
    const link = document.createElement("a");
    link.href = url;
    link.download = "review-" + batch.batch + ".json";
    link.click();
    setTimeout(() => URL.revokeObjectURL(url), 30000);
    dirty = false;
    notify("已请求导出，请确认下载成功。复核文件含本地备注，请勿提交。");
};
window.addEventListener("beforeunload", event => {
    if (dirty) {
        event.preventDefault();
        event.returnValue = "";
    }
});
