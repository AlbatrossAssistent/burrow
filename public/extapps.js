"use strict";
// The extension apps' own pages, in each app's look (black or white, flat lists, like Moonbase Gluco on the phone):
//   gluco:  the newest reading Moonbase Gluco sent this PC, the last 3 hours, the PC's glucose dot (test it) and the code to pair.
//   albatross: the Moonbase apps that reach this PC (Android, Windows, browsers), when each last did, and where to get them.
// On the website and the Windows app, Home's tabs open them (extPage(kind)); × or Escape closes them.
// Uses the main page's helpers: $, esc, toast, pcCall, setView, S, saveSettings, connected, ago.
(() => {
const EYES = "M9.91,10.47H10.85A1.88,1.88 0,0 1,12.73 12.35V15.12A1.88,1.88 0,0 1,10.85 17H9.91A1.88,1.88 0,0 1,8.02 15.12V12.35A1.88,1.88 0,0 1,9.91 10.47ZM17.15,10.47H18.09A1.88,1.88 0,0 1,19.98 12.35V15.12A1.88,1.88 0,0 1,18.09 17H17.15A1.88,1.88 0,0 1,15.27 15.12V12.35A1.88,1.88 0,0 1,17.15 10.47Z";
const wavy = (() => { const p = []; for (let i = 0; i < 96; i++) { const a = (i / 96) * 2 * Math.PI - Math.PI / 2, r = 11.35 + 0.8 * Math.cos(12 * (a + Math.PI / 2)); p.push((14 + r * Math.cos(a)).toFixed(2) + "," + (14 + r * Math.sin(a)).toFixed(2)); } return "M" + p[0] + "L" + p.slice(1).join(" ") + "Z"; })();
const APPS = {
  gluco: { name: "Moonbase Gluco", colour: "#E5484D", face: wavy + EYES },
  albatross: { name: "Moonbase", colour: "#0A84FF", face: "M14,2a12,12 0,1 0,0 24a12,12 0,1 0,0 -24Z" + EYES },
};
const CSS = `
#extPage { --bg: #000; --fg: #F5F5F7; --muted: #8E8E93; --line: rgba(255,255,255,.1); --soft: rgba(255,255,255,.06); --green: #30D158; --amber: #FF9F0A; --red: #FF453A;
  position: fixed; inset: 0; z-index: 55; overflow-y: auto; background: var(--bg); color: var(--fg); box-sizing: border-box;
  font-family: "google-sans", "Google Sans", "Google Sans Text", "Segoe UI Variable Text", "Segoe UI", system-ui, Roboto, sans-serif; -webkit-font-smoothing: antialiased; color-scheme: dark; }
@media (prefers-color-scheme: light) { #extPage { --bg: #fff; --fg: #111; --muted: #8A8A8E; --line: rgba(0,0,0,.08); --soft: rgba(0,0,0,.04); --green: #16A34A; --amber: #D97706; --red: #E5484D; color-scheme: light; } }
#extPage[hidden] { display: none; }
#extPage .wrap { max-width: 560px; margin: 0 auto; padding: 20px 22px 48px; }
#extPage * { box-sizing: border-box; -webkit-tap-highlight-color: transparent; }
#extPage header { display: flex; align-items: center; gap: 10px; }
#extPage .logo { width: 28px; height: 28px; border-radius: 8px; display: grid; place-items: center; } #extPage .logo svg { width: 18px; height: 18px; }
#extPage header b { font-size: 16px; font-weight: 600; flex: 1; }
#extPage .state { font-size: 13px; color: var(--muted); display: flex; align-items: center; gap: 6px; }
#extPage .x { border: 0; background: var(--soft); color: var(--fg); width: 32px; height: 32px; border-radius: 50%; font-size: 18px; line-height: 1; margin-left: 6px; cursor: pointer; }
#extPage .dot { width: 7px; height: 7px; border-radius: 50%; background: var(--muted); display: inline-block; flex: none; }
#extPage .dot.ok { background: var(--green); } #extPage .dot.bad { background: var(--red); } #extPage .dot.slow { background: var(--amber); }
#extPage .hero { padding: 28px 0 4px; }
#extPage .pc { font-size: 15px; color: var(--muted); }
#extPage .val { display: flex; align-items: baseline; gap: 10px; margin-top: 6px; }
#extPage .val b { font-size: 60px; font-weight: 600; letter-spacing: -.04em; line-height: 1; font-variant-numeric: tabular-nums; }
#extPage .val span { font-size: 22px; color: var(--muted); }
#extPage .val.low b { color: var(--red); } #extPage .val.high b { color: var(--amber); }
#extPage .sub { margin-top: 10px; font-size: 14px; color: var(--muted); } #extPage .sub em { font-style: normal; color: var(--fg); }
#extPage .chart svg { display: block; width: 100%; margin-top: 16px; overflow: visible; }
#extPage .chart text { font-size: 11px; fill: var(--muted); font-family: inherit; }
#extPage .go { margin-top: 22px; width: 100%; height: 56px; border: 0; border-radius: 16px; background: var(--fg); color: var(--bg); font: inherit; font-size: 17px; font-weight: 600; display: flex; align-items: center; justify-content: center; gap: 10px; cursor: pointer; }
#extPage .go:active { transform: scale(.98); } #extPage .go svg { width: 20px; height: 20px; }
#extPage section { margin-top: 34px; }
#extPage h2 { margin: 0 0 4px; font-size: 13px; font-weight: 500; color: var(--muted); }
#extPage .row { display: flex; align-items: center; gap: 14px; min-height: 54px; padding: 10px 0; border-bottom: 1px solid var(--line); font-size: 16px; }
#extPage .row > div:first-child { flex: 1; min-width: 0; }
#extPage .row small { display: block; color: var(--muted); font-size: 13px; margin-top: 3px; line-height: 1.35; }
#extPage .row.col { flex-direction: column; align-items: stretch; gap: 10px; }
#extPage .sw { position: relative; width: 46px; height: 28px; flex: none; }
#extPage .sw input { opacity: 0; position: absolute; inset: 0; margin: 0; z-index: 1; cursor: pointer; }
#extPage .sw i { position: absolute; inset: 0; border-radius: 99px; background: var(--soft); outline: 1px solid var(--line); transition: background .2s; }
#extPage .sw i::after { content: ""; position: absolute; top: 3px; left: 3px; width: 22px; height: 22px; border-radius: 50%; background: var(--fg); transition: transform .2s; }
#extPage .sw input:checked + i { background: var(--fg); } #extPage .sw input:checked + i::after { background: var(--bg); transform: translateX(18px); }
#extPage .seg { display: flex; padding: 2px; border-radius: 10px; background: var(--soft); }
#extPage .seg button { flex: 1; border: 0; background: none; color: var(--muted); font: inherit; font-size: 14px; font-weight: 500; padding: 7px 8px; border-radius: 8px; cursor: pointer; }
#extPage .seg button.on { background: var(--fg); color: var(--bg); }
#extPage .btn { border: 1px solid var(--line); background: none; color: var(--fg); font: inherit; font-size: 14px; font-weight: 500; padding: 8px 14px; border-radius: 99px; white-space: nowrap; cursor: pointer; text-decoration: none; }
#extPage .btn.solid { background: var(--fg); color: var(--bg); border-color: transparent; }
#extPage .btn.danger { color: var(--red); }
#extPage section { margin-top: 14px; border: 1px solid var(--line); border-radius: 16px; padding: 12px 16px 3px; }
#extPage section h2 { color: var(--fg); font-size: 15px; font-weight: 600; }
#extPage section > .row:last-child { border: 0; }
#extPage .row { flex-wrap: wrap; }
#extPage .row:not(.col) > div:first-child { flex-basis: min(42%, 170px); }
#extPage .hero { padding-block: 24px 12px; }
@media (prefers-reduced-motion: no-preference) { #extPage .btn { transition: background-color .15s, border-color .15s; } #extPage .btn:active { background-color: var(--soft); } }
#extPage .qr { width: 220px; padding: 12px; border-radius: 16px; background: #fff; margin-top: 4px; } #extPage .qr svg { display: block; width: 100%; height: auto; }`;

const P = { kind: "", timers: [], gl: null, glAt: 0, devs: null, qr: false };
const ls = (k, d) => { try { const v = JSON.parse(localStorage.getItem(k)); return v == null ? d : v; } catch { return d; } };
const lsSet = (k, v) => { try { localStorage.setItem(k, JSON.stringify(v)); } catch {} };
const page = () => document.getElementById("extPage");

function root() {
  let h = page(); if (h) return h;
  if (!document.getElementById("extPageCss")) { const st = document.createElement("style"); st.id = "extPageCss"; st.textContent = CSS; document.head.appendChild(st); }
  h = document.createElement("div"); h.id = "extPage"; h.setAttribute("role", "dialog"); document.body.appendChild(h);
  h.addEventListener("click", onClick); h.addEventListener("change", onChange);
  return h;
}
const head = (state, cls) => { const a = APPS[P.kind];
  return `<header><span class="logo" style="background:${a.colour}"><svg viewBox="0 0 28 28"><path fill="#fff" fill-rule="evenodd" d="${a.face}"/></svg></span><b>${a.name}</b>
    <span class="state"><span class="dot ${cls || ""}"></span>${esc(state)}</span><button class="x" type="button" data-a="close" aria-label="Close" title="Close (Esc)">×</button></header>`; };
// a line chart of [t, v] over a time window (the last ms milliseconds), with dashed guide lines at the given values
function lineChart(pts, ms, H, guides = [], fmt = (v) => v, left = "", right = "now") {
  if (pts.length < 2) return "";
  const W = Math.max(260, Math.min(560, innerWidth) - 44), now = Date.now(), t0 = now - ms, padL = guides.length ? 30 : 0;
  const vals = [...pts.map((p) => p[1]), ...guides];
  const lo = guides.length ? Math.max(0, Math.min(...vals) - 15) : 0, hi = Math.max(...vals) * (guides.length ? 1 : 1.15) + (guides.length ? 15 : 0) || 1;
  const x = (t) => padL + ((t - t0) / ms) * (W - padL), y = (v) => 6 + (1 - (v - lo) / (hi - lo)) * (H - 26);
  const d = pts.map(([t, v], i) => (i ? "L" : "M") + x(t).toFixed(1) + " " + y(v).toFixed(1)).join(" ");
  const g = guides.map((v) => `<line x1="${padL}" x2="${W}" y1="${y(v)}" y2="${y(v)}" stroke="currentColor" stroke-opacity=".18" stroke-dasharray="3 4"/><text x="${padL - 6}" y="${y(v) + 4}" text-anchor="end">${fmt(v)}</text>`).join("");
  const last = pts[pts.length - 1];
  return `<div class="chart"><svg viewBox="0 0 ${W} ${H}" width="${W}" height="${H}">${g}<path d="${d}" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linejoin="round" stroke-linecap="round"/><circle cx="${x(last[0])}" cy="${y(last[1])}" r="3.5" fill="currentColor"/><text x="${padL}" y="${H - 2}">${left}</text><text x="${W}" y="${H - 2}" text-anchor="end">${right}</text></svg></div>`;
}

// ---------- Gluco ----------
async function loadGluco(force) {
  if (!force && Date.now() - P.glAt < 20000) return;
  P.glAt = Date.now();
  try { const d = await pcCall("/pc/shortcuts", null, "GET"); P.gl = { hook: d.hook || "", g: d.glucose || null, hist: d.glucoseHist || [] }; if (d.hook && window.glucoBox) glucoBox.remember(d.hook); } catch (e) { P.gl = { err: e.message }; }
  // the PC is off (or has nothing newer): the reading Gluco left on the server (public/glucobox.js)
  if (window.glucoBox && (P.gl.err || !P.gl.g || Date.now() - P.gl.g.got > 15 * 60e3)) {
    const b = await glucoBox.read().catch(() => null);
    if (b && (!P.gl.g || b.at > P.gl.g.got)) P.gl = { hook: P.gl.hook || "", g: b, hist: b.hist || [], box: true, pcOff: !!P.gl.err };
  }
  paint();
}
function glucoHtml() {
  const d = P.gl;
  if (!d) return head("Loading", "") + '<div class="hero"><div class="sub">Asking your PC…</div></div>';
  if (d.err) return head("No PC", "bad") + `<div class="hero"><div class="sub">${esc(connected ? d.err : "Connect to your PC first: Moonbase Gluco sends its readings there.")}</div></div>`;
  const g = d.g, fresh = g && Date.now() - g.got < 15 * 60e3, mmol = g && g.unit === "mmol", f = (v) => mmol ? (v / 18).toFixed(1) : String(Math.round(v));
  const kind = !g ? "" : g.v < g.urgent ? "low" : g.v < g.low ? "low" : g.v > g.high ? "high" : "";
  const label = !g ? "" : g.v < g.urgent ? "Urgent low" : g.v < g.low ? "Low" : g.v > g.high ? "High" : "In range";
  return head(!g ? "Not connected" : d.box ? (fresh ? "From the phone" : "No new readings") : fresh ? "Connected" : "No new readings", !g ? "" : fresh ? "ok" : "slow") + `
  <div class="hero">
    ${g ? `<div class="val ${kind}"><b>${f(g.v)}</b><span>${esc(g.arrow || "")}</span></div>
      <div class="sub"><em>${label}</em> · ${mmol ? "mmol/L" : "mg/dL"} · ${esc(ago(g.at))}${d.pcOff ? " · your PC is off: straight from the phone" : ""}</div>
      ${lineChart(d.hist, 3 * 3600e3, 200, [g.low, g.high], f, "-3 h")}`
      : `<div class="sub">No reading has reached this PC yet. Pair Moonbase Gluco with it below; then every reading comes here.</div>`}
  </div>
  ${d.pcOff ? "" : `<section><h2>This PC</h2>
    <div class="row"><div>Glucose dot<small>When a reading is too low or too high, a small red dot opens in the bottom-right corner of this PC's screen, with the value</small></div><button class="btn" type="button" data-a="gtest">Test</button></div>
  </section>`}
  <section><h2>Your phone</h2>
    <div class="row col"><div>Pair Moonbase Gluco<small>In Moonbase Gluco: Your PC → Connect, then scan this code. It holds this PC's secret link: only show it to your own phone.</small></div>
      ${d.hook ? `<div><button class="btn" type="button" data-a="gqr">${P.qr ? "Hide the code" : "Show the code"}</button></div>${P.qr && window.qrSvg ? `<div class="qr">${window.qrSvg("albatross-gluco:" + d.hook, { dark: "#000", light: "#fff" })}</div>` : ""}` : "<small>Open Shortcuts once on this PC to make its links.</small>"}</div>
    <div class="row"><div>A backup only<small>Not a medical device: keep CamAPS FX's own alerts on</small></div></div>
  </section>`;
}

// ---------- Moonbase ----------
async function loadDevs(force) {
  if (!force && P.devs && Date.now() - P.devs.at < 20000) return;
  try { const j = await pcCall("/pc/devices", null, "GET"); P.devs = { at: Date.now(), list: j.devices || [] }; } catch (e) { P.devs = { at: Date.now(), err: e.message }; }
  paint();
}
function albatrossHtml() {
  const d = P.devs;
  if (!d) return head("Loading", "") + '<div class="hero"><div class="sub">Asking your PC…</div></div>';
  if (d.err) return head("No PC", "bad") + `<div class="hero"><div class="sub">${esc(connected ? d.err : "Connect to your PC to see its apps.")}</div></div>`;
  const groups = [["android", "Android app"], ["windows", "Windows app"], ["web", "Browsers"]];
  const { current, earlier } = windowsConnections(d.list, deviceInfo().id);
  const on = current.filter(x => x.online).length;
  const rows = (app) => current.filter((x) => (x.app || "web") === app).sort((a, b) => b.last - a.last).slice(0, 6)
    .map((x) => `<div class="row"><div>${esc(x.name)}<small>${x.online ? "Connected now" : "Last connected " + esc(ago(x.last))}</small></div><span class="dot ${x.online ? "ok" : ""}"></span></div>`).join("");
  return head(on ? on + " connected now" : "None connected now", on ? "ok" : "") + `
  <div class="hero"><div class="val"><b>${current.length}</b><span>device${current.length === 1 ? "" : "s"}</span></div><div class="sub">have used Moonbase on this PC${earlier.length ? ' · Earlier Windows connections are in Beam' : ''}</div></div>
  ${groups.map(([k, n]) => { const r = rows(k); return r ? `<section><h2>${n}</h2>${r}</section>` : ""; }).join("")}
  <section><h2>Get the apps</h2>
    <div class="row"><div>Moonbase for Android<small>Open it on the phone to install (Android asks to allow it once)</small></div><a class="btn" href="https://github.com/AlbatrossAssistent/AlbatrossAssistent.github.io/releases/download/android-app/albatross.apk" target="_blank" rel="noopener">Download</a></div>
    <div class="row"><div>Moonbase for Windows<small>The app on your PC: it runs the AI, and updates itself</small></div><a class="btn" href="https://github.com/AlbatrossAssistent/AlbatrossAssistent.github.io/releases/latest" target="_blank" rel="noopener">Download</a></div>
  </section>`;
}

function paint() {
  const h = page(); if (!h || h.hidden) return;
  const scroll = h.scrollTop;
  h.innerHTML = `<div class="wrap">${P.kind === "gluco" ? glucoHtml() : albatrossHtml()}</div>`;
  h.scrollTop = scroll;
}

function onClick(e) {
  const b = e.target.closest("button"); if (!b) return;
  if (b.dataset.q) { lsSet("burrow.rdQuality", b.dataset.q); return paint(); }
  const a = b.dataset.a;
  if (a === "close") return close();
  if (a === "gtest") { pcCall("/pc/shortcuts", { action: "gluco-test" }).then(() => toast("Watch the bottom-right corner of the PC: a test dot shows within a few seconds")).catch(() => toast("Update Moonbase on your PC first")); return; }
  if (a === "gqr") { P.qr = !P.qr; return paint(); }
}
function onChange(e) { const k = e.target.dataset && e.target.dataset.k; if (k) lsSet(k, e.target.checked); }

addEventListener("keydown", (e) => { if (e.key === "Escape" && page() && !page().hidden) close(); });

function close() { P.timers.forEach(clearInterval); P.timers = []; P.kind = ""; const h = page(); if (h) h.remove(); }
window.extPage = function (kind) {
  if (!APPS[kind]) return;
  close(); P.kind = kind; P.qr = false; root().hidden = false; paint();
  if (kind === "gluco") { loadGluco(true); P.timers.push(setInterval(() => loadGluco(false), 30000)); }
  if (kind === "albatross") { loadDevs(true); P.timers.push(setInterval(() => loadDevs(false), 30000)); }
};
})();
