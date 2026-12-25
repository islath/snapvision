/* SnapVision Web Control Center — vanilla ES2020, no build step, no external CDN. */
const $ = (s, r = document) => r.querySelector(s);
const esc = v => String(v ?? "").replace(/[&<>"']/g, c => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));
const ICON = {
  camera: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="M15 8.5V6.8A1.8 1.8 0 0 0 13.2 5H4.8A1.8 1.8 0 0 0 3 6.8v10.4A1.8 1.8 0 0 0 4.8 19h8.4a1.8 1.8 0 0 0 1.8-1.8v-1.7l6 3.5V5z"/></svg>',
  phone: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><rect x="7" y="2.5" width="10" height="19" rx="2.6"/><path d="M10.5 5h3"/><circle cx="12" cy="18" r=".8" fill="currentColor" stroke="none"/></svg>',
  offline: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round"><path d="M12 3v9"/><path d="M6.5 6.7a8 8 0 1 0 11 0"/></svg>',
  pause: '<svg viewBox="0 0 24 24" fill="currentColor"><rect x="6" y="4.5" width="4.3" height="15" rx="1.3"/><rect x="13.7" y="4.5" width="4.3" height="15" rx="1.3"/></svg>',
  play: '<svg viewBox="0 0 24 24" fill="currentColor"><path d="M7 4.8v14.4c0 1 1.1 1.6 1.9 1L20 13a1.2 1.2 0 0 0 0-2L8.9 3.8C8.1 3.2 7 3.8 7 4.8z"/></svg>',
  battery: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round"><rect x="2.5" y="7" width="16.5" height="10" rx="2.5"/><path d="M21.5 10.5v3"/><path d="M6 11v2m3-2v2m3-2v2" stroke-width="1.4"/></svg>',
  wave: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round"><path d="M3 12h2l2.2-5 3 11 3-14 3 12 2-4H21"/></svg>'
};
const state = { data: null, cards: new Map(), tabs: {}, rowsKey: {}, sheetDismissed: false, foundSig: "", timer: null, wallMode: false };

function toast(text, error = false) {
  const el = $("#toast"); el.textContent = text; el.className = "toast show" + (error ? " error" : "");
  clearTimeout(el._t); el._t = setTimeout(() => el.className = "toast", 2600);
}
async function api(path, body, method = "POST") {
  let res;
  try { res = await fetch(path, { method, headers: { "Content-Type": "application/json" }, body: method === "DELETE" ? undefined : JSON.stringify(body || {}) }); }
  catch (e) { toast("连接不到后端服务", true); throw e; }
  if (!res.ok) { let msg = `操作失败 (${res.status})`; try { const j = await res.json(); msg = j.detail || msg; } catch (_) {} toast(msg, true); throw new Error(msg); }
  return res.json();
}
async function act(path, body, okText) {
  try { const r = await api(path, body); if (okText) toast(okText); await refresh(); return r; } catch (_) { return null; }
}

function cardTemplate(d) {
  return `
  <div class="card" data-id="${esc(d.id)}">
    <div class="card-head"><div class="card-title"><div class="device-orb">${ICON.phone}</div><div><h2>${esc(d.name)}</h2><p>${esc(d.subtitle)} · UDP ${d.video_port}</p></div></div>
      <div class="head-right"><span class="batt-mini"></span><span class="chip-status"><i></i><span class="st-text">连接中</span></span><button class="btn remove-btn" title="删除已添加的设备">移除</button></div></div>
    <div class="card-body">
      <div class="stage"><img alt="实时画面"><div class="overlay-state"><div class="glyph"></div><h3></h3><p></p></div>
        <div class="stage-top"><span class="stage-pill"><i></i>LIVE</span></div>
        <div class="stage-bottom"><span><b class="v-fps">–</b> fps</span><span class="v-rate">– Mbps</span><span class="v-dim">–</span></div>
        <div class="stage-shade"></div></div>
      <aside class="sidebar">
        <div class="vitals"><div><div class="batt-num">–</div><div class="batt-side">读取电量…</div></div>
          <svg class="batt-ring" viewBox="0 0 52 52"><circle cx="26" cy="26" r="22" fill="none" stroke="rgba(255,255,255,.09)" stroke-width="4"/><circle class="ring-val" cx="26" cy="26" r="22" fill="none" stroke="#30d158" stroke-width="4" stroke-linecap="round" stroke-dasharray="138.2" stroke-dashoffset="138.2" transform="rotate(-90 26 26)"/></svg></div>
        <div class="controls-row"><button class="btn blue stream-btn">${ICON.pause}<span>暂停画面</span></button></div>
        <div class="segments"><button class="seg active" data-tab="sensors">传感器数据</button><button class="seg" data-tab="media">画面与媒体</button></div>
        <div class="pane sensors-pane active"><button class="btn green sensor-master">传感器读取 · 全部开启</button><div class="sensor-summary"></div><div class="sensor-list"></div></div>
        <div class="pane media-pane">
          <p class="media-lead">未选为“自动”的项目由电脑与手机实时协商，手机只兑现真实支持的能力。</p>
          <div class="opt-row"><label>摄像头</label><div class="chips" data-cat="camera"><button class="chip" data-value="back">后置</button><button class="chip" data-value="front">前置</button></div></div>
          <div class="opt-row"><label>帧率</label><div class="chips" data-cat="fps"><button class="chip" data-value="auto">自动</button><button class="chip" data-value="15">15</button><button class="chip" data-value="24">24</button><button class="chip" data-value="30">30</button></div></div>
          <div class="opt-row"><label>码率</label><div class="chips" data-cat="bitrate"><button class="chip" data-value="auto">自动</button><button class="chip" data-value="1500000">1.5M</button><button class="chip" data-value="3000000">3M</button><button class="chip" data-value="6000000">6M</button></div></div>
          <div class="opt-row"><label>画质</label><div class="chips" data-cat="resolution"><button class="chip" data-value="auto">自动</button><button class="chip" data-value="1080p">1080p</button><button class="chip" data-value="720p">720p</button><button class="chip" data-value="540p">540p</button></div></div>
          <div class="result-card"><div class="label">当前协商结果</div><div class="main media-main">读取能力中…</div><div class="sub media-sub"></div><div class="warn media-warn"></div></div>
          <div class="telemetry"></div>
        </div>
      </aside>
    </div>
  </div>`;
}
function addCard(d) {
  const wrap = document.createElement("div"); wrap.innerHTML = cardTemplate(d); const el = wrap.firstElementChild; $("#grid").appendChild(el);
  const refs = { el, img: $("img", el), stage: $(".stage", el), overlay: $(".overlay-state", el), status: $(".chip-status", el), stText: $(".st-text", el), battMini: $(".batt-mini", el), battNum: $(".batt-num", el), battSide: $(".batt-side", el), ring: $(".ring-val", el), streamBtn: $(".stream-btn", el), master: $(".sensor-master", el), summary: $(".sensor-summary", el), list: $(".sensor-list", el), mediaMain: $(".media-main", el), mediaSub: $(".media-sub", el), mediaWarn: $(".media-warn", el), tel: $(".telemetry", el), vFps: $(".v-fps", el), vRate: $(".v-rate", el), vDim: $(".v-dim", el), removeBtn: $(".remove-btn", el) };
  const id = d.id;
  refs.streamBtn.onclick = () => act(`/api/devices/${id}/stream/toggle`, {}, "指令已发送");
  refs.master.onclick = () => act(`/api/devices/${id}/sensors/toggle`, {});
  refs.removeBtn.onclick = async () => {
    if (!refs.removeBtn.dataset.armed) {
      refs.removeBtn.dataset.armed = "1"; refs.removeBtn.textContent = "确认移除"; refs.removeBtn.classList.add("danger");
      refs.removeBtn._reset = setTimeout(() => { delete refs.removeBtn.dataset.armed; refs.removeBtn.textContent = "移除"; refs.removeBtn.classList.remove("danger"); }, 3200);
      return;
    }
    clearTimeout(refs.removeBtn._reset); refs.removeBtn.disabled = true; refs.removeBtn.textContent = "移除中…";
    try { await api(`/api/devices/${id}`, null, "DELETE"); toast(`已移除 ${d.name}`); await refresh(); } catch (_) { refs.removeBtn.disabled = false; refs.removeBtn.textContent = "移除"; }
  };
  refs.list.onclick = ev => { const row = ev.target.closest(".sensor-row"); if (row && !row.classList.contains("offline")) act(`/api/devices/${id}/sensors/row/${row.dataset.idx}`, {}); };
  el.querySelectorAll(".chip").forEach(btn => btn.onclick = () => act(`/api/devices/${id}/media`, { category: btn.closest(".chips").dataset.cat, value: btn.dataset.value }));
  el.querySelectorAll(".seg").forEach(btn => btn.onclick = () => { state.tabs[id] = btn.dataset.tab; renderCard(d, refs); });
  if (!state.tabs[id]) state.tabs[id] = "sensors";
  state.cards.set(id, refs);
}
function fmt(v) {
  if (v === null || v === undefined || !Number.isFinite(v)) return "nan";
  const a = Math.abs(v); if (a === 0) return "0";
  if (a >= 1000) return v.toFixed(0); if (a >= 100) return v.toFixed(1); if (a >= 10) return v.toFixed(2); return v.toFixed(3);
}
function renderCard(d, r) {
  const live = d.state === "live";
  r.el.dataset.state = d.state;
  r.el.classList.toggle("offline", d.state === "offline");
  const labels = { live: ["live", "直播中"], paused: ["paused", "已暂停共享"], low_battery: ["low", "电量低 · 已停推"], thermal: ["low", "温控保护 · 已停推"], offline: ["offline", "设备离线"], waiting: ["", "等待画面"] };
  const [cls, txt] = labels[d.state] || ["offline", "未知"]; r.status.className = "chip-status " + cls; r.stText.textContent = txt;
  // Battery
  const b = d.battery;
  if (b.online) {
    const lvl = Math.max(0, Math.min(100, b.level)); const color = lvl > 35 ? "#30d158" : lvl >= 20 ? "#ff9f0a" : "#ff453a";
    r.battNum.textContent = lvl + "%"; r.battNum.style.color = color; r.ring.style.stroke = color; r.ring.style.strokeDashoffset = String(138.2 * (1 - lvl / 100));
    const charge = b.status === 2 ? "充电中" : b.status === 5 ? "已充满" : "未充电"; const power = b.ac ? "AC供电" : b.usb ? "USB供电" : "电池供电";
    r.battSide.textContent = `${charge} · ${power}${b.temperature ? " · " + b.temperature + "℃" : ""}${d.thermal_level > 0 ? " · 温控降档 L" + d.thermal_level : ""}`; r.battMini.textContent = `${lvl}% · ${charge}`;
  } else { r.battNum.textContent = "--%"; r.battNum.style.color = "#8e8e93"; r.ring.style.stroke="#48484a"; r.ring.style.strokeDashoffset="138.2"; r.battSide.textContent = d.state === "offline" ? "手机离线 · 等待恢复上报" : "正在读取手机电量…"; r.battMini.textContent = d.state === "offline" ? "设备离线" : "电量同步中"; }
  // Video stage
  const showImg = (d.state === "live" || (d.state === "waiting" && d.ctrl_connected));
  if (showImg) { if (r.img.dataset.src !== d.video_url) { r.img.dataset.src = d.video_url; r.img.src = d.video_url + "?t=" + Date.now(); } r.img.classList.add("on"); }
  else { r.img.classList.remove("on"); r.img.removeAttribute("src"); r.img.dataset.src = ""; }
  r.stage.classList.toggle("live", live);
  if (!live) {
    let icon = ICON.camera, title = "等待视频流…", sub = "控制通道已连接，正在启动摄像头";
    if (d.state === "offline") { icon = ICON.offline; title = "设备已离线"; sub = "等待手机重新打开 SnapVision<br>或检查电源与 Wi-Fi"; }
    else if (d.state === "paused") { icon = ICON.pause; title = "已暂停共享"; sub = "摄像头与传感器已挂起<br>点按“恢复画面”继续"; }
    else if (d.state === "low_battery") { icon = ICON.battery; title = `电量 ${b.online ? b.level + "%" : "低"} · 已停止推流`; sub = "手机原生保护：低于20%自动停推<br>恢复到22%后自动继续"; }
    else if (d.state === "thermal") { icon = ICON.battery; title = `温控保护 · 已暂停推流`; sub = "手机检测到温度过高，已自动停推降温<br>温度回落后自动恢复"; }
    r.overlay.innerHTML = `<div class="glyph">${icon}</div><h3>${esc(title)}</h3><p>${sub}</p>`; r.overlay.style.display = "flex";
  } else r.overlay.style.display = "none";
  r.vFps.textContent = d.video.fps.toFixed(1); r.vRate.textContent = d.video.mbps.toFixed(2) + " Mbps";
  r.vDim.textContent = d.video.width ? `${d.video.width}×${d.video.height} · ${d.video.target_fps || "?"}fps目标` : "";
  // Stream control
  const protectedStop = d.state === "low_battery" || d.state === "thermal";
  r.el.classList.toggle("protected-stop", protectedStop);
  const can = d.controls_available && d.ctrl_connected && !protectedStop;
  r.streamBtn.disabled = !can; r.master.disabled = !can;
  if (d.state === "low_battery" || d.state === "thermal") {
    r.streamBtn.className = "btn stream-btn gray"; r.streamBtn.innerHTML = `${ICON.battery}<span>手机自动保护中</span>`;
  } else {
  r.streamBtn.className = "btn stream-btn " + (d.stream_paused ? "green" : "blue");
  r.streamBtn.innerHTML = (d.stream_paused ? ICON.play : ICON.pause) + `<span>${d.stream_paused ? "恢复画面" : "暂停画面"}</span>`;
  }
  // Tabs
  const tab = state.tabs[d.id] || "sensors";
  r.el.querySelectorAll(".seg").forEach(b => b.classList.toggle("active", b.dataset.tab === tab));
  $(".sensors-pane", r.el).classList.toggle("active", tab === "sensors"); $(".media-pane", r.el).classList.toggle("active", tab === "media");
  // Sensors
  const s = d.sensors;
  let mlabel = s.mode === "all" ? "全部开启" : `自选 ${s.selected_count}/${s.total}`;
  r.master.className = "btn sensor-master " + (d.state === "offline" ? "gray" : d.stream_paused ? "gray" : s.desired ? "green" : "gray");
  r.master.textContent = d.state === "offline" ? "传感器读取 · 设备离线" : s.desired ? (d.stream_paused ? "传感器读取 · 已挂起" : `传感器读取 · ${mlabel}`) : "传感器读取 · 已关闭";
  r.master.disabled = !can;
  if (d.state === "offline") r.summary.innerHTML = "设备离线 · 遥测已停止<br>重新打开手机 SnapVision 后会自动重连";
  else if (d.stream_paused) r.summary.innerHTML = "画面已暂停 · 传感器读取已挂起<br>恢复画面后按原许可重新启用";
  else if (s.desired && s.enabled) r.summary.innerHTML = `已许可 ${s.mode === "all" ? "全部" : s.selected_count + "项"} · <b>已注册 ${s.active}/${s.total}</b> · <b>● 数据正常</b><br>事件 ${s.events_per_sec.toFixed(0)}/s · 批次 ${s.batches} · 点击行可增减`;
  else if (!s.desired) r.summary.textContent = "已关闭读取 · 手机未注册任何传感器。点击某行可只启用它，或点按钮全开。";
  else r.summary.textContent = "等待控制通道确认读取许可…";
  const rowsKey = JSON.stringify(s.rows.map(x => [x.index, x.selected, x.status, x.values]));
  if (state.rowsKey[d.id] !== rowsKey) {
    state.rowsKey[d.id] = rowsKey;
    r.list.innerHTML = s.rows.length ? s.rows.map(x => {
      const cls = (x.selected && x.status !== "off" ? "on " : "") + x.status;
      let val = "—";
      if (x.status === "value") val = x.values.slice(0, 3).map(fmt).join(" ");
      else if (x.status === "failed") val = "无权/不支持";
      else if (x.status === "pending") val = "…";
      else if (x.status === "offline" && x.selected) val = "—";
      return `<button class="sensor-row ${cls}" data-idx="${x.index}" title="${esc(x.name)} · ${esc(x.vendor)}"><span class="check">✓</span><span class="idx">${String(x.index).padStart(2, "0")}</span><span class="sname">${esc(x.name)}</span><span class="vals">${esc(val)}</span></button>`;
    }).join("") : `<div class="found-empty" style="border:0;background:transparent"><span>等待手机传感器清单…</span></div>`;
  }
  // Media negotiation
  const m = d.media, cfg = m.config || {};
  r.el.querySelectorAll(".media-pane .chip").forEach(ch => {
    const cat = ch.closest(".chips").dataset.cat, val = ch.dataset.value;
    let pref = m[cat === "camera" ? "camera_pref" : cat + "_pref"];
    let on = cat === "camera" ? (pref === "front" || pref === "back" ? pref : cfg.camera) === val : String(pref) === val;
    let ok = cat === "fps" && val !== "auto" ? m.fps_supported.includes(Number(val)) : true;
    ch.classList.toggle("active", !!on); ch.disabled = !can || !ok;
  });
  if (cfg.camera) {
    const cam = cfg.camera === "front" ? "前置" : "后置"; const manual = m.fps_pref !== "auto" && m.bitrate_pref !== "auto" && m.resolution_pref !== "auto";
    r.mediaMain.textContent = `${manual ? "手动配置" : "自动协商"} · ${cam} ${cfg.width}×${cfg.height} @ ${cfg.fps}fps`;
    r.mediaSub.textContent = `H.264 · ${(cfg.bitrate / 1e6).toFixed(2)} Mbps · ${cfg.resolution || "auto"}${cfg.negotiated ? " · 手机能力协商生效" : ""}`;
    r.mediaWarn.textContent = (m.downgrades ? `⚠ 网络自适应已降档 ${m.downgrades} 次 · ` : "") + (m.fallback_message ? "⚠ " + m.fallback_message : ""); r.mediaWarn.style.display = (m.downgrades || m.fallback_message) ? "block" : "none";
  } else { r.mediaMain.textContent = d.ctrl_connected ? "正在读取摄像头与编码器能力…" : "控制通道离线 · 无法协商媒体参数"; r.mediaSub.textContent = ""; r.mediaWarn.style.display = "none"; }
  const v = d.video, ctrlTxt = d.ctrl_connected ? `<span class="connected">● 控制通道已连接</span> · ${esc(d.hello.device || "")}${d.hello.android ? " · Android " + esc(d.hello.android) : ""}` : `<span style="color:#ff9f0a">● 控制通道重连中…</span> · ${esc(d.ip)}:5760`;
  r.tel.innerHTML = `<b>${d.state === "offline" ? "设备离线 · 已清除旧画面" : "解码 " + v.decode_ms.toFixed(1) + " ms · 丢帧 " + v.dropped + " · 丢片 " + v.missing_fragments + " · 方向 " + v.rotation + "°"}</b><br>${ctrlTxt}`;
}
function render() {
  const st = state.data; if (!st) return;
  const ids = new Set(st.devices.map(d => d.id));
  for (const [id, r] of state.cards) if (!ids.has(id)) { r.el.remove(); state.cards.delete(id); }
  for (const d of st.devices) { if (!state.cards.has(d.id)) addCard(d); renderCard(d, state.cards.get(d.id)); }
  $("#empty").classList.toggle("hidden", st.devices.length > 0);
  const live = st.devices.filter(d => d.state === "live").length, ctrl = st.devices.filter(d => d.ctrl_connected).length;
  // 视频墙不创建新的img或网络连接：仅用CSS复用卡片里已经存在的MJPEG节点，编码/传输/解码任务不增加。
  document.body.dataset.liveCount = String(Math.max(1, Math.min(6, live)));
  $("#summary").innerHTML = `<span class="pulse"></span>${live} 台直播 · 控制通道 ${ctrl}/${st.devices.length} · PC 端控制已启用`;
  $("#footLeft").textContent = `${st.pc_name}  ·  PC 统一控制画面与传感器  ·  电池低于 20% 自动停推`;
  $("#footRight").textContent = `Web UI 0.5  ·  PC ${st.pc_host}  ·  Control TCP ${st.control_port}  ·  Discovery UDP ${st.discovery_port}`;
  renderFound(st.discovered || []);
  if (!state.sheetDismissed && !overlayClosedOnce) { /* auto-opened in HTML */ }
}

// ---------- Pairing sheet ----------
let overlayClosedOnce = false;
function openSheet() { state.sheetDismissed = false; overlayClosedOnce = false; $("#overlay").classList.remove("hidden"); state.foundSig = ""; if (state.data) renderFound(state.data.discovered || [], true); }
function closeSheet() { state.sheetDismissed = true; overlayClosedOnce = true; $("#overlay").classList.add("hidden"); }
$("#closeSheet").onclick = closeSheet; $("#doneBtn").onclick = closeSheet; $("#addBtn").onclick = openSheet;
function setWallMode(on) {
  state.wallMode = !!on;
  document.body.classList.toggle("wall-mode", state.wallMode);
  const btn = $("#wallBtn");
  btn.textContent = state.wallMode ? "← 返回控制台" : "▦ 视频墙";
  btn.setAttribute("aria-pressed", String(state.wallMode));
  btn.classList.toggle("active", state.wallMode);
  if (state.wallMode) window.scrollTo(0, 0);
}
$("#wallBtn").onclick = () => setWallMode(!state.wallMode);
$("#overlay").addEventListener("mousedown", e => { if (e.target === $("#overlay")) closeSheet(); });
document.addEventListener("keydown", e => { if (e.key === "Escape") { closeSheet(); if (state.wallMode) setWallMode(false); } });
function renderFound(items, force = false) {
  const sig = JSON.stringify(items.map(x => [x.device_id, x.status, x.ip, x.name]));
  if (!force && sig === state.foundSig) return; state.foundSig = sig;
  const scanning = items.length === 0;
  $("#scanState").style.color = scanning ? "#0a84ff" : "#30d158";
  $("#scanText").textContent = scanning ? "正在搜索附近的设备…" : `发现 ${items.length} 台设备`;
  if (scanning) { $("#foundList").innerHTML = `<div class="found-empty"><div class="glyph">◎</div><b>正在搜索附近的 SnapVision 手机</b><span>请在手机上打开 SnapVision App，并确认手机与电脑连接同一个 Wi‑Fi。</span></div>`; return; }
  $("#foundList").innerHTML = items.map(x => {
    let action = "";
    if (x.status === "new") action = `<button class="btn primary add-found" data-key="${esc(x.device_id)}">添加</button>`;
    else if (x.status === "connected") action = `<span class="status-ok">✓ 已连接</span>`;
    else if (x.status === "linked") action = `<span class="status-wait">已连接 · 等待画面</span>`;
    else action = `<span class="status-wait">等待手机响应…</span>`;
    return `<div class="found-row"><div class="found-icon">${ICON.phone}</div><div class="found-info"><b>${esc(x.name)}</b><span>${esc(x.ip)} · Android ${esc(x.android)} · 控制端口 ${esc(x.control_port || 5760)} · App ${esc(x.app_version || "")}</span></div>${action}</div>`;
  }).join("");
  $("#foundList").querySelectorAll(".add-found").forEach(btn => btn.onclick = async () => {
    btn.disabled = true; btn.textContent = "添加中…";
    try { const res = await api(`/api/discover/${encodeURIComponent(btn.dataset.key)}/add`); toast(`${res.id} 已添加 · UDP ${res.video_port}`); setTimeout(closeSheet, 500); await refresh(); }
    catch (_) { btn.disabled = false; btn.textContent = "添加"; }
  });
}
async function refresh() {
  try { const r = await fetch("/api/state", { cache: "no-store" }); if (r.ok) { state.data = await r.json(); render(); } } catch (e) { $("#summary").innerHTML = `<span class="pulse" style="background:#ff453a;box-shadow:none"></span>与后端连接中断，重试中…`; }
}
if (new URLSearchParams(location.search).has("nosheet")) { $("#overlay").classList.add("hidden"); overlayClosedOnce = true; }
refresh(); state.timer = setInterval(refresh, 520);
