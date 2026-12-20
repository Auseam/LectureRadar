"use strict";

const byId = (name) => document.getElementById(name);
const apiRoot = "/api/v1";
const names = {
  success: "成功", partial: "部分完成", failed: "失败", queued: "已排队", running: "刷新中",
  untried: "待访问", pending: "待核验", ready: "已有备份", no_backup: "还没有备份",
  no_run: "尚未刷新", no_qualifying_within_tested_lists: "本轮未发现符合条件的公告",
  needs_authorization_or_manual_evidence: "需授权或补充原文"
};
const faults = {
  401: "访问令牌无效。", 403: "当前令牌没有管理权限。", 409: "当前操作与既有记录冲突。",
  412: "设置已有更新。已重新读取，请核对后保存。", 413: "文件超过上传上限。",
  422: "请检查表单输入。", 503: "工作站暂时不可用。"
};
let token = "";
let etag = "";
let directory = null;
let selectedFile = null;
let pollId = 0;

function feedback(message, error = false) {
  byId("notice").textContent = message;
  byId("notice").dataset.kind = error ? "error" : "info";
}

async function request(path, options = {}) {
  const headers = new Headers(options.headers);
  headers.set("Authorization", "Bearer " + token);
  if (typeof options.body === "string") headers.set("Content-Type", "application/json");
  const response = await fetch(apiRoot + path, {...options, headers, cache: "no-store"});
  if (!response.ok) {
    const error = new Error(faults[response.status] || "操作未完成，请重试。");
    error.status = response.status;
    throw error;
  }
  return response;
}

async function json(path, options) {
  return (await request(path, options)).json();
}

function draw(list, entries, render, empty, append = false) {
  if (!append) list.replaceChildren();
  if (!entries.length) {
    if (append) return;
    const item = document.createElement("li");
    item.textContent = empty;
    list.append(item);
    return;
  }
  for (const entry of entries) {
    const item = document.createElement("li");
    render(item, entry);
    list.append(item);
  }
}

function loadMore(id, page, callback) {
  const button = byId(id);
  button.hidden = !page.has_more || !page.next_cursor;
  button.onclick = page.next_cursor ? () => guarded(() => callback(page.next_cursor), button) : null;
}

function note(item, value) {
  const details = document.createElement("small");
  details.textContent = value;
  item.append(details);
}

function original(item, title, value) {
  try {
    const url = new URL(value);
    if (url.protocol !== "https:" || url.username || url.password) throw new Error("Invalid URL");
    const link = document.createElement("a");
    link.textContent = title;
    link.href = url.href;
    link.target = "_blank";
    link.rel = "noreferrer noopener";
    item.append(link);
  } catch {
    item.append(document.createTextNode(title));
  }
}

function humanTime(value) {
  if (!value) return "";
  const date = new Date(value);
  return Number.isNaN(date.getTime()) ? "" : date.toLocaleString("zh-CN", {timeZone: "Asia/Shanghai", hour12: false});
}

async function together() {
  await Promise.all([refreshState(), settings(), catalog(), files(), sources()]);
}

async function refreshState() {
  const result = (await json("/health")).refresh || {status:"no_run"};
  const at = humanTime(result.last_success_at || result.valid_snapshot_at);
  const state = names[result.status] || result.status;
  byId("refresh-status").textContent = at ? state + " · 数据更新于 " + at : state;
  clearTimeout(pollId);
  if (result.status === "queued" || result.status === "running") {
    pollId = setTimeout(() => guarded(async () => {
      await refreshState();
      await catalog();
      await sources();
    }), 3000);
  }
}

async function settings() {
  const response = await request("/settings/refresh");
  etag = response.headers.get("ETag") || "";
  const setting = await response.json();
  byId("weekday").value = setting.weekday;
  byId("clock").value = setting.time;
  byId("enabled").checked = setting.enabled;
}

async function catalog() {
  await Promise.all([catalogPage(), pendingPage()]);
}

async function catalogPage(cursor) {
  const window = byId("window").value;
  const params = new URLSearchParams({window});
  if (cursor) params.set("cursor", cursor);
  const listing = await json("/lectures?" + params);
  draw(byId("lectures"), listing.items, (item, row) => {
    original(item, row.title, row.source_url);
    note(item, [row.activity_date, row.start_time || "时间待定", row.institution, row.location].filter(Boolean).join(" · "));
  }, ["success","partial"].includes(listing.refresh?.status) ? "这个时段暂无已核验讲座。" : "工作站尚未返回有效清单。", Boolean(cursor));
  const options = listing.items.map((row) => new Option(row.title, row.lecture_id));
  if (cursor) byId("link-lecture").append(...options);
  else byId("link-lecture").replaceChildren(...options);
  loadMore("lectures-more", listing, catalogPage);
}

async function pendingPage(cursor) {
  const pending = await json("/lectures/pending" + (cursor ? "?cursor=" + encodeURIComponent(cursor) : ""));
  draw(byId("pending"), pending.items, (item, row) => {
    original(item, row.title, row.source_url);
    note(item, row.institution + " · 请核对活动内容和日期");
  }, "没有待核验的公告。", Boolean(cursor));
  const count = byId("pending").children.length;
  byId("pending-label").textContent = "待核验" + (pending.items.length ? "（" + count + (pending.has_more ? "+" : "") + "）" : "");
  loadMore("pending-more", pending, pendingPage);
}

async function files() {
  await Promise.all([filesPage(), inboxPage()]);
}

async function filesPage(cursor) {
  const filters = new URLSearchParams();
  if (directory) filters.set("parent_id", directory);
  if (byId("q").value.trim()) filters.set("q", byId("q").value.trim());
  if (cursor) filters.set("cursor", cursor);
  const listing = await json("/files?" + filters);
  draw(byId("files-list"), listing.items, (item, row) => {
    const button = document.createElement("button");
    button.className = "light";
    button.textContent = row.kind === "directory" ? row.display_name : row.filename;
    button.type = "button";
    button.addEventListener("click", () => guarded(async () => {
      if (row.kind === "directory") {
        directory = row.directory_id;
        selectedFile = null;
        byId("q").value = "";
        await files();
      } else {
        selectedFile = row;
      }
      revealSelected();
    }));
    item.append(button);
    if (row.kind !== "directory") note(item, "版本 " + row.version + " · " + Math.ceil((row.size_bytes || 0) / 1024) + " KB");
  }, "这个目录没有可显示的资料。", Boolean(cursor));
  if (directory && !cursor) {
    const item = document.createElement("li");
    const root = document.createElement("button");
    root.className = "light";
    root.textContent = "回到资料根目录";
    root.addEventListener("click", () => guarded(async () => {
      directory = null; selectedFile = null;
      byId("q").value = "";
      revealSelected();
      await files();
    }));
    item.append(root);
    byId("files-list").prepend(item);
  }
  loadMore("files-more", listing, filesPage);
}

async function inboxPage(cursor) {
  const inbox = await json("/admin/inbox" + (cursor ? "?cursor=" + encodeURIComponent(cursor) : ""));
  draw(byId("inbox"), inbox.items, (item, row) => {
    original(item, row.filename || row.source_url || "提交的公告", row.source_url);
    note(item, humanTime(row.created_at) + " · 待核验");
    if (row.text) note(item, row.text);
    if (row.source_note) note(item, row.source_note);
    if (row.filename) {
      const download = document.createElement("button");
      download.className = "light";
      download.textContent = "下载附件";
      download.addEventListener("click", () => guarded(async () => {
        const response = await request("/admin/inbox/" + encodeURIComponent(row.inbox_id) + "/attachment");
        const handle = URL.createObjectURL(await response.blob());
        const anchor = document.createElement("a");
        anchor.download = row.filename;
        anchor.href = handle;
        anchor.click();
        setTimeout(() => URL.revokeObjectURL(handle), 1000);
      }, download));
      item.append(download);
    }
  }, "还没有提交的公告。", Boolean(cursor));
  const count = byId("inbox").children.length;
  byId("inbox-label").textContent = "公告收件箱" + (inbox.items.length ? "（" + count + (inbox.has_more ? "+" : "") + "）" : "");
  loadMore("inbox-more", inbox, inboxPage);
}

function revealSelected() {
  byId("association").hidden = !selectedFile;
  byId("association-search").hidden = !selectedFile;
  byId("selected-file").textContent = selectedFile ? selectedFile.filename : "";
}

async function sources() {
  const [registry, backup] = await Promise.all([json("/admin/sources"), json("/admin/backup")]);
  draw(byId("source-list"), registry.items, (item, source) => {
    original(item, source.name, source.url);
    note(item, source.institution + " · " + (names[source.status] || source.status));
  }, "还没有登记来源。");
  const at = humanTime(backup.created_at);
  byId("backup").textContent = at ? "最近备份 " + at + " · " + backup.verified_restores + " 次恢复验证" : "还没有备份。";
}

async function guarded(work, button) {
  if (button) button.disabled = true;
  try {
    await work();
  } catch (error) {
    feedback(error.message === "Failed to fetch" ? "工作站连接失败，请检查私网连接。" : error.message, true);
  } finally {
    if (button) button.disabled = false;
  }
}

byId("login").addEventListener("submit", (event) => {
  event.preventDefault();
  guarded(async () => {
    token = byId("token").value;
    await together();
    byId("console").hidden = false;
    byId("login").hidden = true;
    byId("token").value = "";
    feedback("工作站已连接。");
  }, event.submitter);
});

for (const [id, mode] of [["run", "full"], ["supplement", "supplement"]]) {
  byId(id).addEventListener("click", () => guarded(async () => {
    await json("/refresh", {method:"POST", body: JSON.stringify({mode}), headers:{"Idempotency-Key":crypto.randomUUID()}});
    feedback("刷新已提交。");
    await refreshState();
  }, byId(id)));
}

byId("schedule").addEventListener("submit", (event) => {
  event.preventDefault();
  guarded(async () => {
    const config = {weekday: Number(byId("weekday").value), time: byId("clock").value, enabled: byId("enabled").checked};
    try {
      await request("/settings/refresh", {method:"PUT", body:JSON.stringify(config), headers:{"If-Match":etag}});
    } catch (error) {
      if (error.status === 412) await settings();
      throw error;
    }
    await settings();
    feedback("每周设置已保存。");
  }, event.submitter);
});
byId("window").addEventListener("change", () => guarded(catalog));
byId("file-search").addEventListener("submit", (event) => { event.preventDefault(); guarded(files, event.submitter); });
byId("scan").addEventListener("click", () => guarded(async () => {
  await request("/admin/files/scan", {method:"POST"});
  await files();
  feedback("资料和收件箱扫描完成。");
}, byId("scan")));
byId("upload").addEventListener("submit", (event) => {
  event.preventDefault();
  guarded(async () => {
    const body = new FormData();
    body.append("file", byId("file").files[0]);
    if (directory) body.append("parent_id", directory);
    await request("/admin/files", {method:"POST", body});
    byId("file").value = "";
    await files();
    feedback("资料已上传。");
  }, event.submitter);
});
byId("association").addEventListener("submit", (event) => {
  event.preventDefault();
  guarded(async () => {
    const lectureId = byId("link-lecture").value;
    if (!selectedFile || !lectureId) throw new Error("选择资料和讲座后再关联。");
    const linked = event.submitter.value === "true";
    await json("/admin/files/" + encodeURIComponent(selectedFile.file_id) + "/association", {
      method:"PUT", body:JSON.stringify({lecture_id:lectureId, linked})
    });
    feedback(linked ? "已关联资料。" : "已取消关联。");
  }, event.submitter);
});
byId("association-search").addEventListener("submit", (event) => {
  event.preventDefault();
  guarded(async () => {
    const matches = await json("/lectures/history?q=" + encodeURIComponent(byId("lecture-q").value.trim()));
    byId("link-lecture").replaceChildren(...matches.items.map((row) => new Option(row.activity_date + " · " + row.title, row.lecture_id)));
    if (!matches.items.length) feedback("未找到匹配的历史讲座。");
  }, event.submitter);
});
