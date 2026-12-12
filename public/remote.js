"use strict";
// Remote desktop: the PC's screen, live, on this device, with its mouse and keyboard.
// First choice, live video (like Chrome Remote Desktop): a WebRTC connection straight to the Moonbase app on the PC (desktop/rtc.js),
// set up once through /pc/rtc; the screen comes as video (only what changes travels) and the mouse and keyboard go back over a data
// channel of the same connection, no server in between. If that can't connect (the app isn't open on the PC, or the two networks
// can't reach each other directly), the pictures: JPEGs from the desktop helper (host/remotedesk.js → remotedesk.ps1) through
// /pc/deskstream, with clicks, drags, scrolling and keys going to /pc/desk.
// Where you click is sent as a place in the picture (0 to 1), so this page never needs the PC's resolution.
// With live video and a new enough Windows app, a finger is a finger on the PC (Windows touch input: tap, drag to scroll, pinch,
// press and hold = right-click; the mouse pointer hides while you touch, as on a touchscreen laptop). Otherwise touch imitates the mouse:
//   Mouse: click, double-click, right-click, drag, wheel. Touch: tap = click, two-finger tap or long press = right-click,
//   drag with one finger = drag, two fingers = scroll. Keyboard: everything you press while the screen has the focus; on a phone
//   the keyboard button opens the on-screen keyboard. Special keys and shortcuts are in the bar.
// Uses the main page's helpers: $, esc, toast, pcCall, pcStream, connected, remotePC.
(() => {
const R = { open: false, ctrl: null, screen: null, screens: [], quality: "auto", frame: null, queue: Promise.resolve(), lastMove: null, down: null, keysDown: new Map(), frames: 0, fpsT: 0,
  pc: null, dc: null, video: false, seq: 0, touch: false, tuned: false, showSum: 0, showN: 0, pcStat: null, canCover: false, coverWant: false, dcHello: null,
  canPointer: false, ptrSent: false, canFit: false, fitWant: false, hz: 0, hzP: null, fpsWant: 60, pcFps: 0, hiWin: null, hiBad: 0, hiOff: false };
const page = () => $("#remotePage");
const desktopPeer = () => remotePC() ? hostBase() : "local";
const viewedDisplay = () => R.screens.find(s => s.i === R.screen)?.name;
let sessionPeer, lastPing;
window.lastDesktopPing = () => lastPing && sessionPeer === desktopPeer() ? lastPing : null;
bindTapFeedback(document.getElementById("remotePage"), "button[data-combo], button[data-rd]:not([aria-pressed])");
const QUAL = { auto: null, sharp: { max: 1920, q: 70, fps: 8 }, normal: { max: 1280, q: 50, fps: 12 }, fast: { max: 960, q: 40, fps: 24 } };
const settings = () => QUAL[R.quality] || (remotePC() ? QUAL.normal : QUAL.sharp);
// live video: much more for the same data (only changes travel), so higher sizes and rates
// auto: 60 frames a second (a new picture every 16 ms instead of 33, and decoders that hold a frame or two hold them half as long),
// with up to 20 Mbit/s so a big change (a window opening) gets through at once; when the video goes over the internet rather than
// inside your network, Auto adjusts to the available bandwidth (liveStats)
const VQUAL = { auto: { maxW: 1920, fps: 60, bitrate: 20e6 }, sharp: { maxW: 2560, fps: 30, bitrate: 14e6 }, normal: { maxW: 1920, fps: 30, bitrate: 8e6 }, fast: { maxW: 1280, fps: 60, bitrate: 6e6 } };
// 120 frames a second (a new picture every 8 ms instead of 16) where it helps: Auto or Fast, this device's screen shows 100 or more
// pictures a second (screenHz), and it kept up with 120 the last time (if not, 60 here for 14 days). The PC sends no more than its
// own monitor shows (a 60 Hz monitor: 60), and only while the screen moves: a still screen sends nothing new.
const HI = { auto: { fps: 120, bitrate: 30e6 }, fast: { fps: 120, bitrate: 10e6 } };
const no120 = () => { try { return Date.now() - Number(localStorage.getItem("burrow.rd120off") || 0) < 14 * 864e5; } catch { return false; } };
const vq = () => { const q = VQUAL[R.quality] || VQUAL.auto, hi = HI[R.quality] || (VQUAL[R.quality] ? null : HI.auto); return hi && R.hz >= 100 && !no120() ? { ...q, ...hi } : q; };
// how many pictures a second this device's screen shows (60, 90, 120, 144…), from the gaps between animation frames; 0 when the
// page isn't on screen (no frames come)
function screenHz() {
  return new Promise((ok) => {
    const t = [];
    const step = (now) => {
      t.push(now);
      if (t.length < 25) return requestAnimationFrame(step);
      const d = t.slice(1).map((x, i) => x - t[i]).sort((a, b) => a - b);
      ok(Math.round(1000 / d[d.length >> 1]));
    };
    requestAnimationFrame(step);
    setTimeout(() => ok(0), 1500);
  });
}
const live = () => R.dc && R.dc.readyState === "open";
let keyboardNoticeAt = -Infinity;
function keyboardError() {
  if (performance.now() - keyboardNoticeAt < 4000) return;
  keyboardNoticeAt = performance.now(); toast("Windows could not deliver keyboard input to the active window.");
}
// While a request is in flight, collect the events that arrive behind it.
// The first event never waits for a batching timer.
let queuedInputs = null;
let motionChannel = null, hoverTimer = 0, latestHover = null, hoverSeq = 0, pointerEpoch = 0, dragging = false;
function cancelHover() {
  clearTimeout(hoverTimer); hoverTimer = 0; latestHover = null;
}
function confirmHover() {
  hoverTimer = 0;
  const dc = R.dc;
  if (!latestHover || dc?.readyState !== "open") return;
  if (dc.bufferedAmount >= 4096) { hoverTimer = setTimeout(confirmHover, 55); return; }
  try { dc.send(JSON.stringify(latestHover)); } catch {}
  latestHover = null;
}
function send(o) {
  if (R.locked) return Promise.resolve();
  if (R.video && live()) {
    if (R.handoff) {
      const dc = R.dc;
      return R.handoff.then(() => { if (R.dc === dc) return send(o); });
    }
    if (["move", "wheel", "touch", "down", "click", "key", "text"].includes(o.t)) R.inputAt = performance.now();
    try {
      if (motionChannel?.readyState === "open" && o.t === "move" && !dragging) {
        latestHover = { ...o, seq: ++hoverSeq, epoch: pointerEpoch };
        if (motionChannel.bufferedAmount < 2048) {
          try { motionChannel.send(JSON.stringify(latestHover)); } catch {}
        }
        // Confirm the newest position during continuous motion and after it stops.
        if (!hoverTimer) hoverTimer = setTimeout(confirmHover, 55);
        return Promise.resolve();
      }
      if (["down", "up", "click", "wheel", "touch"].includes(o.t)) {
        cancelHover();
        o = { ...o, epoch: ++pointerEpoch };
        if (o.t === "down" || o.t === "up") dragging = o.t === "down";
      }
      R.dc.send(JSON.stringify(o)); return Promise.resolve();
    } catch {}
  }
  const msg = { screen: R.screen, display: viewedDisplay(), ...o };
  const last = queuedInputs?.[queuedInputs.length - 1];
  if (last?.screen === msg.screen && last?.display === msg.display && last?.t === o.t) {
    if (o.t === "move") { Object.assign(last, msg); return R.queue; }
    if (o.t === "text" && last.text.length + msg.text.length <= 2000) {
      last.text += msg.text; return R.queue;
    }
  }
  if (R.inputBatch && queuedInputs && queuedInputs.length < 32) {
    queuedInputs.push(msg);
    return R.queue;
  }
  const events = queuedInputs = [msg];
  const peer = desktopPeer();
  R.queue = R.queue.then(() => {
    if (queuedInputs === events) queuedInputs = null;
    if (desktopPeer() !== peer || R.locked) return;
    const body = events.length === 1 ? msg : { t: "batch", events };
    return pcCall("/pc/desk", body).catch((e) => {
      if (e.message?.includes("Windows could not deliver keyboard input")) keyboardError();
      else if (/Unknown|404/.test(e.message)) toast("Update Moonbase on the PC for remote desktop");
    });
  });
  return R.queue;
}
const I = (d) => `<svg class="i" viewBox="0 0 24 24">${d}</svg>`;

// Almost full screen: the PC's screen fills the window (a small margin, the browser stays); the bar, the keys and the clipboard
// and files are in a drawer behind the tab at the top (Full screen in it is the real one).
const RD_CSS = `
body.remote-view #remotePage { --rd-options-top: max(6px, var(--st)); position: fixed; inset: 0; height: 100dvh; height: var(--rd-visible-height, 100dvh); box-sizing: border-box; z-index: 90; padding: 6px; gap: 0; background: var(--bg); }
body.remote-view #remotePage:fullscreen { height: 100%; width: 100%; }
#rdDrawer .rd-bar { flex-wrap: wrap; }
.rd-windows { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; }
.rd-windows[hidden] { display: none; }
.rd-windows select { max-width: 100%; min-width: 0; }
.rd-windows small { color: var(--muted); }
#remotePage .rd-stage { border-radius: 12px; }
#rdLocked:not([hidden]) { position:absolute; inset:0; z-index:8; display:grid; place-items:center; background:var(--bg); padding:20px; overflow:auto; }
#rdLocked article { max-width:32rem; margin:auto; }
#rdLocked p { margin:.75rem 0; color:var(--muted); line-height:1.55; }
#rdLocked .row { flex-wrap:wrap; gap:.6rem; }
#rdLocked code { overflow-wrap:anywhere; }
.rd-tab { position: absolute; left: 50%; top: var(--rd-options-top); transform: translateX(-50%); z-index: 6; display: flex; align-items: center; gap: 6px; border: 1px solid var(--line); border-top: 0;
  border-radius: 0 0 12px 12px; background: color-mix(in srgb, var(--bg) 82%, transparent); color: var(--fg); padding: 3px 18px; font: inherit; font-size: 12px; cursor: pointer;
  opacity: .5; transition: opacity .2s; backdrop-filter: blur(10px); -webkit-backdrop-filter: blur(10px); }
@keyframes rd-reveal { from { opacity: 0; transform: translateY(-4px); } to { opacity: 1; transform: none; } }
@media (prefers-reduced-motion: no-preference) {
  #rdDrawer:not([hidden]) > .rd-bar, #rdDetails:not([hidden]), #rdDrawer:not([hidden]) > .rd-keys { animation: rd-reveal 200ms ease-out both; }
  #rdDrawer:not([hidden]) > .rd-keys { animation-delay: 50ms; }
}
@media (prefers-reduced-motion: reduce) {
  #rdDrawer, #rdTab, #rdTab svg { transition: none; }
}
.rd-tab:hover, .rd-tab:focus-visible, .rd-tab[aria-expanded="true"] { opacity: 1; }
.rd-tab svg { width: 14px; height: 14px; transition: transform .25s; }
.rd-tab[aria-expanded="true"] svg { transform: rotate(180deg); }
.rd-drawer { position: absolute; left: 6px; right: 6px; top: var(--rd-options-top); z-index: 5; max-height: min(70%, 520px); overflow: auto; display: flex; flex-direction: column; gap: 10px;
  padding: 34px 12px 12px; border: 1px solid var(--line); border-radius: 14px; background: color-mix(in srgb, var(--bg) 90%, transparent);
  backdrop-filter: blur(16px); -webkit-backdrop-filter: blur(16px); box-shadow: 0 10px 40px rgba(0,0,0,.35); transition: transform .28s cubic-bezier(.2,.8,.2,1), opacity .2s; }
.rd-drawer[hidden] { display: flex; transform: translateY(calc(-100% - var(--rd-options-top))); opacity: 0; pointer-events: none; visibility: hidden; }
.rd-share { display: grid; grid-template-columns: repeat(auto-fit, minmax(240px, 1fr)); gap: 10px; }
.rd-share > div { border: 1px solid var(--line); border-radius: 12px; padding: 10px; display: flex; flex-direction: column; gap: 8px; min-width: 0; }
.rd-share h4 { margin: 0; font-size: 13px; }
.rd-share .rd-row { display: flex; gap: 6px; flex-wrap: wrap; }
.rd-share button { border: 1px solid var(--line); background: var(--btn-glass); color: var(--fg); border-radius: 9px; padding: 6px 11px; font: inherit; font-size: 12.5px; cursor: pointer; }
.rd-share button:hover { border-color: var(--glass-edge); }
.rd-share textarea { font: inherit; font-size: 12.5px; color: var(--fg); background: none; border: 1px solid var(--line); border-radius: 9px; padding: 6px 8px; min-height: 54px; resize: vertical; }
.rd-share small { color: var(--muted); font-size: 12px; }
.rd-files { display: flex; flex-direction: column; gap: 2px; max-height: 180px; overflow: auto; }
.rd-files button { display: flex; justify-content: space-between; gap: 10px; text-align: left; border: 0; background: none; padding: 5px 6px; }
.rd-files button:hover { background: var(--soft); }
.rd-files button span:first-child { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.rd-files button span:last-child { color: var(--muted); flex: none; font-size: 11.5px; }
.rd-stage.rd-dropping::after { content: "Drop to send to the PC"; position: absolute; inset: 0; display: grid; place-items: center; color: #fff; font-size: 18px; background: rgba(0,0,0,.55); border: 2px dashed rgba(255,255,255,.6); border-radius: 12px; }
`;
function shell() {
  if (!document.getElementById("rdCss")) { const st = document.createElement("style"); st.id = "rdCss"; st.textContent = RD_CSS; document.head.appendChild(st); }
  page().innerHTML = `
    <section id="rdLocked" hidden aria-labelledby="rdLockTitle"><article>
      <h2 id="rdLockTitle" tabindex="-1">Windows is locked</h2>
      <p>To unlock the desktop shown here, open Chrome Remote Desktop and sign in on your PC. Moonbase resumes when this Windows session is unlocked.</p>
      <div class="row"><a class="btn primary" href="https://remotedesktop.google.com/access" target="_blank" rel="noopener noreferrer">Open Chrome Remote Desktop</a>
      <button class="btn" type="button" id="rdLockBack">Back</button></div>
      <div id="rdNative" hidden><p>To work while the physical screen stays locked, connect to <code id="rdAddress"></code> in Microsoft Remote Desktop or Windows App. Use the same network or your VPN.</p>
      <button class="btn small" type="button" id="rdProfile">Save Windows connection (.rdp)</button></div>
    </article></section>
    <div class="rd-stage" id="rdStage" tabindex="0" aria-label="The PC's screen: click here, then use mouse and keyboard">
      <img id="rdImg" alt="" draggable="false">
      <video id="rdVid" autoplay playsinline muted hidden></video>
      <div class="rd-msg" id="rdMsg">Connecting to the PC's screen…</div>
      <textarea id="rdType" class="rd-type" autocapitalize="off" autocomplete="off" autocorrect="off" spellcheck="false" aria-label="Type on the PC"></textarea>
    </div>
    <button type="button" class="rd-tab" id="rdTab" aria-expanded="false" aria-controls="rdDrawer">${I('<path d="M6 9l6 6 6-6"/>')}<span>Options</span></button>
    <div class="rd-drawer" id="rdDrawer" hidden>
    <div class="rd-bar">
      <button class="icon-btn" type="button" data-rd="back" title="Back" aria-label="Back">${I('<path d="M15 18l-6-6 6-6"/>')}</button>
      <b class="rd-title">Remote desktop</b>
      <button type="button" class="rd-stat" id="rdStat" aria-expanded="false" aria-controls="rdDetails">Connecting…</button>
      <span class="rd-sp"></span>
      <select id="rdScreen" class="rd-sel" title="Which screen" hidden></select>
      <select id="rdQual" class="rd-sel" title="Picture quality"><option value="auto">Auto</option><option value="sharp">Sharp</option><option value="normal">Normal</option><option value="fast">Fast</option></select>
      <button class="icon-btn rd-fit" type="button" data-rd="fit" aria-pressed="false" hidden>${I('<rect x="3" y="5" width="18" height="14" rx="2"/><path d="M8 9H6v2M16 9h2v2M8 15H6v-2M16 15h2v-2"/>')}</button>
      <button class="icon-btn rd-cover" type="button" data-rd="cover" aria-pressed="false" hidden>${I('<rect x="3" y="4" width="18" height="12" rx="2"/><path d="M8 20h8M12 16v4M3 3l18 18"/>')}</button>
      <button class="icon-btn" type="button" data-rd="kbd" title="Keyboard (type on the PC)" aria-label="Keyboard">${I('<rect x="2" y="6" width="20" height="12" rx="2"/><path d="M6 10h.01M10 10h.01M14 10h.01M18 10h.01M7 14h10"/>')}</button>
      <button class="icon-btn" type="button" data-rd="full" title="Full screen" aria-label="Full screen">${I('<path d="M4 9V5a1 1 0 0 1 1-1h4M15 4h4a1 1 0 0 1 1 1v4M20 15v4a1 1 0 0 1-1 1h-4M9 20H5a1 1 0 0 1-1-1v-4"/>')}</button>
    </div>
    <div id="rdDetails" hidden><span></span> <button type="button" id="rdRetry" hidden>Retry live video</button></div>
    <div class="rd-keys"><button type="button" id="rdFindWindow" aria-expanded="false" aria-controls="rdWindows">Bring a window here</button></div>
    <div class="rd-windows" id="rdWindows" hidden>
      <select class="rd-sel" id="rdWindow" aria-label="Open windows"></select>
      <button type="button" id="rdBring" disabled>Bring here</button>
      <small role="status" id="rdWindowStatus"></small>
    </div>
    <div class="rd-keys" id="rdKeys">
      <button type="button" id="rdAim" aria-pressed="false" title="Magnify a spot, then click a target">Precision click</button>
      <button type="button" id="rdPhysical" aria-pressed="false" title="Send physical key positions for games and apps that need held letter keys">Physical keys: off</button>
      ${[["Esc", "esc"], ["Tab", "tab"], ["Win", "win"], ["Enter", "enter"], ["⌫", "backspace"], ["Del", "delete"], ["Alt+Tab", "alt+tab"], ["Ctrl+C", "ctrl+c"], ["Ctrl+V", "ctrl+v"], ["Ctrl+Z", "ctrl+z"], ["Ctrl+A", "ctrl+a"], ["Win+D", "win+d"], ["Alt+F4", "alt+f4"], ["Task Mgr", "ctrl+shift+esc"], ["←", "left"], ["↑", "up"], ["↓", "down"], ["→", "right"]]
        .map(([l, c]) => `<button type="button" data-combo="${c}">${esc(l)}</button>`).join("")}
    </div>
    <div class="rd-share">
      <div><h4>Clipboard</h4>
        <div class="rd-row"><button type="button" id="rdClipTo">Put this device's on the PC</button><button type="button" id="rdClipFrom">Get the PC's here</button></div>
        <textarea id="rdClipBox" placeholder="Or paste or type text here, then put it on the PC" hidden></textarea>
        <small id="rdClipMsg">Copied on the PC, paste here (or the other way round).</small></div>
      <div><h4>Files</h4>
        <div class="rd-row"><button type="button" id="rdSend">Send files to the PC</button><button type="button" id="rdList">Get a file from the PC</button><input type="file" id="rdFileIn" multiple hidden></div>
        <div class="rd-files" id="rdFiles" hidden></div>
        <small id="rdFileMsg">Files you send land in the PC's Downloads and show there. You can also drop them on the screen.</small></div>
    </div>
    </div>`;
  page().querySelector('[data-rd="back"]').onclick = () => setView("home");
  $("#rdLockBack").onclick = () => setView("home");
  $("#rdProfile").onclick = () => {
    const address = $("#rdAddress").textContent;
    if (!R.locked || !validRdpAddress(address)) return;
    const settings = ["full address:s:" + address, "prompt for credentials:i:1", "enablecredsspsupport:i:1", "authentication level:i:2", "redirectclipboard:i:0", "drivestoredirect:s:", ""];
    const url = URL.createObjectURL(new Blob([settings.join("\r\n")], { type: "application/x-rdp" }));
    const link = document.createElement("a"); link.href = url; link.download = "Albatross-PC.rdp"; link.click();
    setTimeout(() => URL.revokeObjectURL(url), 30000);
  };
  $("#rdStat").onclick = () => {
    const details = $("#rdDetails");
    details.hidden = !details.hidden;
    $("#rdStat").setAttribute("aria-expanded", String(!details.hidden));
    $("#rdDetails span").textContent = $("#rdStat").title || $("#rdStat").textContent;
  };
  $("#rdRetry").onclick = () => R.retryLive?.();
  $("#rdTab").onclick = () => drawer();
  wireShare();
  wireWindows();
  page().querySelector('[data-rd="full"]').onclick = () => { (document.fullscreenElement ? document.exitFullscreen() : page().requestFullscreen?.())?.catch(() => {}); };
  page().querySelector('[data-rd="cover"]').onclick = () => {
    R.coverWant = !R.coverWant;
    try { localStorage.setItem("burrow.rdCover", JSON.stringify(R.coverWant)); } catch {}
    const ch = R.dc || R.dcHello; try { if (ch && ch.readyState === "open") ch.send(JSON.stringify({ t: "cover", on: R.coverWant })); } catch {}
    coverBtn(); toast(R.coverWant ? "The PC's monitor shows a cover screen now. You still see everything." : "The PC's monitor shows the desktop again.");
    $("#rdStage").focus({ preventScroll: true });
  };
  // fit: the PC's monitor switches to the resolution nearest this screen's shape (a new session, so it happens before the capture)
  page().querySelector('[data-rd="fit"]').onclick = () => {
    R.fitWant = !R.fitWant; try { localStorage.setItem("burrow.rdFit", JSON.stringify(R.fitWant)); } catch {}
    fitBtn(); toast(R.fitWant ? "The PC's screen changes to fit this one (it goes back when you leave)" : "The PC's screen goes back to its own size"); watch();
  };
  page().querySelector('[data-rd="kbd"]').onclick = () => {
    const t = $("#rdType");
    t.inputMode = "text"; drawer(false); t.focus({ preventScroll: true });
  };
  page().querySelectorAll("[data-combo]").forEach((b) => (b.onclick = () => { send({ t: "combo", combo: b.dataset.combo }); $("#rdStage").focus({ preventScroll: true }); }));
  $("#rdQual").value = R.quality;
  $("#rdQual").onchange = (e) => { R.quality = e.target.value; try { localStorage.setItem("burrow.rdQuality", JSON.stringify(R.quality)); } catch {} watch(); };
  $("#rdScreen").onchange = (e) => { R.screen = Number(e.target.value); watch(); };
  wireInput();
}

// the drawer: open or closed (Esc on the tab or a click on the screen closes it)
function drawer(open) {
  const d = $("#rdDrawer"), t = $("#rdTab"); if (!d || !t) return;
  open = open == null ? d.hidden : open;
  d.hidden = !open; t.setAttribute("aria-expanded", String(open)); t.querySelector("span").textContent = open ? "Close" : "Options";
  if (!open) { R.closeWindows?.(); $("#rdStage").focus({ preventScroll: true }); }
}
function wireWindows() {
  const toggle = $("#rdFindWindow"), panel = $("#rdWindows"), select = $("#rdWindow");
  const bring = $("#rdBring"), status = $("#rdWindowStatus");
  let generation = 0;
  R.closeWindows = () => {
    generation++; panel.hidden = true; toggle.setAttribute("aria-expanded", "false");
    select.replaceChildren(); status.textContent = ""; bring.disabled = true;
  };
  const errorText = e => /unknown|404/i.test(e.message) ? "Update Moonbase on the PC to bring a window here." : e.message;
  toggle.onclick = async () => {
    if (!panel.hidden) { R.closeWindows(); return; }
    const request = ++generation, peer = desktopPeer();
    panel.hidden = false; toggle.setAttribute("aria-expanded", "true");
    select.replaceChildren(new Option("Choose a window", "")); select.disabled = true;
    status.textContent = "Finding open windows…";
    try {
      const result = await pcCall("/pc/desk", { t: "windows" });
      if (request !== generation || !R.open || peer !== desktopPeer()) return;
      for (const w of result.windows || []) select.add(new Option(w.title, w.key));
      select.disabled = select.length <= 1;
      status.textContent = select.disabled ? "No open windows found." : "";
      if (!select.disabled) select.focus();
    } catch (e) { if (request === generation) status.textContent = errorText(e); }
  };
  select.onchange = () => { bring.disabled = !select.value; };
  bring.onclick = async () => {
    const display = viewedDisplay(), key = select.value, request = generation;
    if (!display) { status.textContent = "Waiting for the PC’s screen."; return; }
    if (!key || bring.disabled || sessionPeer !== desktopPeer()) return;
    bring.disabled = true; select.disabled = true; status.textContent = "Moving window…";
    try {
      await pcCall("/pc/desk", { t: "bringWindow", display, key });
      if (request !== generation || !R.open) return;
      R.cancelAim?.(); drawer(false); toast("Window brought to this screen.");
    } catch (e) {
      if (request !== generation) return;
      status.textContent = errorText(e); select.disabled = false; bring.disabled = false;
    }
  };
}
// ---------- the clipboard and files between this device and the PC (host/rdshare.js) ----------
function wireShare() {
  const say = (id, t) => { const m = $(id); if (m) m.textContent = t; };
  const box = $("#rdClipBox");
  $("#rdClipTo").onclick = async () => {
    let text = box.hidden ? null : box.value;
    if (text == null) { try { text = await navigator.clipboard.readText(); } catch { text = null; } }
    if (text == null) { box.hidden = false; box.focus(); say("#rdClipMsg", "This browser doesn't let pages read the clipboard: paste the text into the box, then press the button again."); return; }
    if (!text) { say("#rdClipMsg", "There is no text on this device's clipboard."); return; }
    say("#rdClipMsg", "Sending…");
    try { await pcCall("/pc/rdclip", { set: text }); say("#rdClipMsg", "On the PC's clipboard now (" + text.length + " characters). Press Ctrl+V there."); box.value = ""; box.hidden = true; }
    catch (e) { say("#rdClipMsg", "Couldn't: " + e.message); }
  };
  $("#rdClipFrom").onclick = async () => {
    say("#rdClipMsg", "Getting it…");
    try {
      const j = await pcCall("/pc/rdclip", {});
      if (!j.text) { say("#rdClipMsg", "There is no text on the PC's clipboard."); return; }
      try { await navigator.clipboard.writeText(j.text); say("#rdClipMsg", "Copied here (" + j.text.length + " characters). Paste it wherever you like."); }
      catch { box.hidden = false; box.value = j.text; box.focus(); box.select(); say("#rdClipMsg", "Here it is: copy it from the box (this browser doesn't let pages write the clipboard)."); }
    } catch (e) { say("#rdClipMsg", "Couldn't: " + e.message); }
  };
  $("#rdSend").onclick = () => $("#rdFileIn").click();
  $("#rdFileIn").onchange = (e) => { sendFiles([...e.target.files]); e.target.value = ""; };
  $("#rdList").onclick = listFiles;
  const st = $("#rdStage");
  st.addEventListener("dragover", (e) => { if ([...(e.dataTransfer?.types || [])].includes("Files")) { e.preventDefault(); st.classList.add("rd-dropping"); } });
  st.addEventListener("dragleave", () => st.classList.remove("rd-dropping"));
  st.addEventListener("drop", (e) => { st.classList.remove("rd-dropping"); const fl = [...(e.dataTransfer?.files || [])]; if (fl.length) { e.preventDefault(); sendFiles(fl); } });
}
let rdBusy = false;
async function sendFiles(files) {
  const say = (t) => { const m = $("#rdFileMsg"); if (m) m.textContent = t; };
  if (rdBusy) return toast("A file is still on its way");
  if (!files.length) return;
  rdBusy = true;
  const CH = 1536 * 1024;
  try {
    for (const [n, f] of files.entries()) {
      let id, off = 0, name = f.name, done = f.size === 0;
      if (done) name = (await pcCall("/pc/rdput", { name: f.name, size: 0, offset: 0, data: "" })).name;
      while (!done) {
        say(`Sending ${f.name}${files.length > 1 ? ` (${n + 1} of ${files.length})` : ""}… ${Math.round(off / f.size * 100)}%`);
        const buf = new Uint8Array(await f.slice(off, off + CH).arrayBuffer());
        const r = await pcCall("/pc/rdput", { id, name: f.name, size: f.size, offset: off, data: toB64(buf) });
        id = r.id; off = r.got; done = r.done; name = r.name || name;
      }
      say(`${name} is in the PC's Downloads`);
    }
    if (files.length > 1) say(`${files.length} files are in the PC's Downloads`);
    toast(files.length > 1 ? "Sent to the PC" : "Sent to the PC: " + files[0].name);
  } catch (e) { say("Couldn't send: " + e.message); }
  rdBusy = false;
}
async function listFiles() {
  const box = $("#rdFiles"), say = (t) => { const m = $("#rdFileMsg"); if (m) m.textContent = t; };
  if (!box.hidden) { box.hidden = true; return; }
  say("Looking…");
  try {
    const j = await pcCall("/pc/rdlist", {});
    box.innerHTML = j.files.length ? j.files.map((x, i) => `<button type="button" data-i="${i}"><span>${esc(x.name)}</span><span>${x.where === "desktop" ? "Desktop" : "Downloads"} · ${fsize(x.size)}</span></button>`).join("") : "<small>Nothing in Downloads or on the Desktop.</small>";
    box.hidden = false; say("The newest files in the PC's Downloads and on its Desktop. Tap one to save it here.");
    box.querySelectorAll("[data-i]").forEach((b) => (b.onclick = () => getFile(j.files[+b.dataset.i])));
  } catch (e) { say("Couldn't look: " + e.message); }
}
async function getFile(x) {
  const say = (t) => { const m = $("#rdFileMsg"); if (m) m.textContent = t; };
  if (rdBusy) return toast("A file is still on its way");
  rdBusy = true;
  try {
    const parts = []; let off = 0, size = x.size;
    do {
      say(`Getting ${x.name}… ${size ? Math.round(off / size * 100) : 0}%`);
      const r = await pcCall("/pc/rdget", { where: x.where, name: x.name, offset: off });
      size = r.size; const bin = atob(r.data), u = new Uint8Array(bin.length);
      for (let i = 0; i < bin.length; i++) u[i] = bin.charCodeAt(i);
      if (!u.length && off < size) throw new Error("the file changed");
      parts.push(u); off += u.length;
    } while (off < size);
    download(x.name, new Blob(parts));
    say(`${x.name} saved on this device`);
  } catch (e) { say("Couldn't get it: " + e.message); }
  rdBusy = false;
}

// ---------- live video (WebRTC) ----------
const ICE = [{ urls: ["stun:stun.l.google.com:19302", "stun:stun1.l.google.com:19302", "stun:stun.cloudflare.com:3478"] }];
function gatherOffer(pc, early) {
  return new Promise(resolve => {
    const finish = () => {
      clearTimeout(timer);
      pc.removeEventListener("icecandidate", check);
      pc.removeEventListener("icegatheringstatechange", check);
      if (R.gatherReady === check) R.gatherReady = null;
      resolve();
    };
    const check = () => {
      if (pc.iceGatheringState === "complete" || (early && R.trickleKnown && pc.localDescription?.sdp.includes("a=candidate:"))) finish();
    };
    const timer = setTimeout(finish, 3000);
    R.gatherReady = check;
    pc.addEventListener("icecandidate", check);
    pc.addEventListener("icegatheringstatechange", check);
    check();
  });
}
async function exchangeIce(pc, dc, iceSession, local) {
  let sent = 0, after = 0, delay = 200;
  while (pc === R.pc && dc.readyState === "connecting") {
    const end = local.length;
    try {
      const out = await pcCall("/pc/rtc", { iceSession, candidates: local.slice(sent, end), after });
      if (pc !== R.pc || !Array.isArray(out.candidates)) return;
      sent = end;
      for (const candidate of out.candidates) {
        try { await pc.addIceCandidate(candidate); } catch {}
      }
      after += out.candidates.length;
      if (out.complete && pc.iceGatheringState === "complete" && sent === local.length) return;
    } catch { if (pc !== R.pc) return; }
    await new Promise(resolve => setTimeout(resolve, delay));
    delay = Math.min(1200, delay * 1.5);
  }
}
// WebRTC starts slowly (about 0.3 Mbit/s) and works its way up; a desktop's big pictures then wait in a queue, which is the delay
// you feel. Request a fast start, while letting the encoder drop its bitrate on a slow connection.
function fastStart(sdp, maxKbps) {
  const start = remotePC() && (R.quality === "auto" || R.quality === "fast") ? 1200 : 6000;
  const add = "x-google-start-bitrate=" + Math.min(start, maxKbps) + ";x-google-max-bitrate=" + Math.max(2000, Math.round(maxKbps));
  const lines = sdp.split(/\r\n/), out = [];
  const video = new Set();
  for (const l of lines) { const m = /^a=rtpmap:(\d+) (VP8|VP9|H264|AV1)\/90000/i.exec(l); if (m) video.add(m[1]); }
  const hasFmtp = new Set(lines.map((l) => (/^a=fmtp:(\d+) /.exec(l) || [])[1]).filter(Boolean));
  for (const l of lines) {
    const f = /^a=fmtp:(\d+) (.*)$/.exec(l);
    if (f && video.has(f[1])) { out.push(l + ";" + add); continue; }
    out.push(l);
    const r = /^a=rtpmap:(\d+) /.exec(l);
    if (r && video.has(r[1]) && !hasFmtp.has(r[1])) out.push("a=fmtp:" + r[1] + " " + add);
  }
  return out.join("\r\n");
}
function within(ms, why, promise) {
  let timer;
  return Promise.race([promise, new Promise((_, reject) => {
    timer = setTimeout(() => reject(new Error(why)), ms);
  })]).finally(() => clearTimeout(timer));
}
function rtcStop(keepPictures = false) {
  if (!keepPictures) { releaseKeys(); queuedInputs = null; R.inputBatch = false; }
  R.handoff = null; R.rateSample = null; R.route = null;
  R.adaptiveVideo = false; R.motion = false; R.inputAt = -Infinity; clearTimeout(R.statsTimer);
  R.inboundSample = null; R.showSum = 0; R.showN = 0;
  cancelHover(); motionChannel = null; dragging = false; pointerEpoch = hoverSeq = 0;
  R.videoScale = 1; R.sentScale = 1; R.clearSamples = 0; R.scaleSample = null; R.rateCap = 0;
  const { pc, dc } = R; R.pc = null; R.dc = null; R.video = false; R.lastBytes = null; R.touch = false; R.tuned = false; R.pcStat = null; R.canCover = false; R.dcHello = null; coverBtn();
  R.canPointer = false; R.ptrSent = false; R.canFit = false; R.pcFps = 0; R.hiWin = null; R.hiBad = 0; R.hiOff = false;
  try { if (dc && dc.readyState === "open") dc.send(JSON.stringify({ t: "bye" })); } catch {}
  try { if (pc) pc.close(); } catch {}
  const v = $("#rdVid"); if (v) { v.srcObject = null; v.hidden = true; }
  const i = $("#rdImg"); if (i) i.hidden = false;
}
async function rtcStart(seq, early = true) {
  if (!window.RTCPeerConnection) { R.rtcWhy = "Live video is unavailable in this viewer"; return false; }
  let pc;
  try {
    const initialTurn = R.turn;
    pc = new RTCPeerConnection({ iceServers: initialTurn ? [...ICE, initialTurn] : ICE });
    R.pc = pc;
    const local = [];
    pc.onicecandidate = e => { if (e.candidate && local.length < 128) local.push(e.candidate.toJSON()); };
    const tr = pc.addTransceiver("video", { direction: "recvonly" });
    // H.264 first: the PC encodes it on the graphics card, and phones and laptops decode it in hardware (VP8 is decoded in software,
    // which on a phone can't keep up at this size: fewer frames and a growing delay)
    try { const c = RTCRtpReceiver.getCapabilities("video").codecs; tr.setCodecPreferences([...c.filter((x) => /h264/i.test(x.mimeType)), ...c.filter((x) => !/h264/i.test(x.mimeType))]); } catch {}
    const dc = pc.createDataChannel("input", { ordered: true });
    // the PC says what it can do: a new enough app takes fingers as touch input
    // and every 2 seconds how long a frame takes there (for the delay in the bar)
    // and whether it can cover its monitors (then it does again, if you had that on)
    dc.onmessage = (m) => {
      try {
        const o = JSON.parse(m.data); if (pc !== R.pc) return;
        if (o.t === "hello") {
          if (o.hover && !motionChannel) {
            try { motionChannel = pc.createDataChannel("hover", { ordered: false, maxRetransmits: 0 }); } catch {}
          }
          R.touch = !!o.touch; R.canCover = !!o.cover; R.dcHello = dc; coverBtn();
          R.pcFps = Number(o.fps) || 0; R.adaptiveVideo = !!o.adaptiveVideo;
          R.canPointer = !!o.pointer;
          R.canFit = !!o.fit; fitBtn();              // it can hide its own mouse pointer while you use a mouse here (mouseHere)          // the most frames a second the PC captures (an older app doesn't say: 60 at most)
          if (R.canCover && R.coverWant) dc.send(JSON.stringify({ t: "cover", on: true }));
        }
        if (o.t === "pc") { R.pcStat = o; R.pcStatAt = performance.now(); }
        if (o.t === "keyboardError") keyboardError();
      } catch {}
    };
    const track = new Promise((ok) => (pc.ontrack = (e) => {
      // show each frame as soon as it's there: no waiting room for smoothness (it's a desktop, not a film)
      try { e.receiver.jitterBufferTarget = 0; } catch {}
      try { e.receiver.playoutDelayHint = 0; } catch {}
      ok(e.streams[0] || new MediaStream([e.track]));
    }));
    await pc.setLocalDescription(await pc.createOffer());
    await gatherOffer(pc, early);
    if (R.hzP) await R.hzP;
    if (seq !== R.seq) throw new Error("replaced");
    if (!initialTurn && R.turn) {
      pc.setConfiguration({ iceServers: [...ICE, R.turn] });
      local.length = 0;
      await pc.setLocalDescription(await pc.createOffer({ iceRestart: true }));
      await gatherOffer(pc, early);
      if (seq !== R.seq) throw new Error("replaced");
    }
    const q = vq(); R.fpsWant = q.fps;
    // no bigger than this device can show (a phone gets fewer pixels to decode)
    const size = stagePixels();
    const maxW = R.quality === "auto" ? Math.max(1280, Math.min(q.maxW, size ? Math.max(size.w, size.h) : q.maxW)) : q.maxW;
    const fit = requestedFit = R.fitWant ? size : null;
    const r = await within(30000, "Live video setup timed out", pcCall("/pc/rtc", { sdp: fastStart(pc.localDescription.sdp, q.bitrate / 1000), trickle: true, screen: R.screen, display: viewedDisplay(), maxW, fps: q.fps, bitrate: q.bitrate, fit }));
    if (seq !== R.seq) throw new Error("replaced");
    if (r.screens && r.screens.length) screensList(r.screens, r.screen);
    await pc.setRemoteDescription({ type: "answer", sdp: r.sdp });
    if (seq !== R.seq) throw new Error("replaced");
    if (r.iceSession) exchangeIce(pc, dc, r.iceSession, local);
    // Track, first picture and input can become ready in any order. Give them one shared deadline.
    const channel = new Promise((ok, no) => {
      if (dc.readyState === "open") return ok();
      dc.onopen = ok;
      dc.addEventListener("close", () => no(new Error("Live connection closed")), { once: true });
    });
    const v = $("#rdVid");
    const picture = track.then(stream => {
      if (seq !== R.seq || pc !== R.pc) throw new Error("replaced");
      v.srcObject = stream;
      v.play().catch(() => {});
      return new Promise(ok => { if (v.readyState >= 2) ok(); else v.onloadeddata = ok; });
    });
    R.dc = dc; countFrames(v, seq);
    await within(14000, "Live video could not reach this device", Promise.all([channel, picture]));
    if (seq !== R.seq) throw new Error("replaced");
    R.handoff = R.queue;
    R.handoff.then(() => { if (R.pc === pc) R.handoff = null; });
    R.video = true; v.hidden = false; $("#rdImg").hidden = true; R.rtcWhy = ""; msg("");
    $("#rdStat").textContent = "Live video";
    $("#rdStat").title = "Connected. Waiting for video timing.";
    $("#rdDetails span").textContent = $("#rdStat").title;
    pc.onconnectionstatechange = () => {
      if (seq !== R.seq || !R.open) return;
      if (pc.connectionState === "failed" || pc.connectionState === "closed") watch();
    };
    return true;
  } catch (e) {
    if (pc && pc === R.pc) rtcStop(true);
    if (seq === R.seq && e.message !== "replaced") R.rtcWhy = e.message || "Live video disconnected";
    return false;
  }
}
function fitBtn() {
  const b = page() && page().querySelector('[data-rd="fit"]'); if (!b) return;
  b.hidden = !R.canFit && !R.fitWant; b.classList.toggle("on", R.fitWant); b.setAttribute("aria-pressed", String(R.fitWant));
  b.title = R.fitWant ? "The PC's screen fits this one. Click to give it back its own size." : "Fit the PC's screen to this one: the PC switches to the resolution nearest the visible area while you use it";
  b.setAttribute("aria-label", b.title);
}
// "Hide the PC's monitor": only with live video from an app that can do it; on, the PC's monitors show a cover screen
function coverBtn() {
  const b = page() && page().querySelector('[data-rd="cover"]'); if (!b) return;
  b.hidden = !R.canCover; b.classList.toggle("on", R.coverWant); b.setAttribute("aria-pressed", String(R.coverWant));
  b.title = R.coverWant ? "The PC's monitor shows a cover screen; you still see everything. Click to show the desktop there again."
    : "Hide the PC's monitor: people at the PC see a cover screen, you still see everything";
  b.setAttribute("aria-label", b.title);
}
// frames per second of the video, for the bar
function countFrames(v, seq) {
  let shown = 0, sampled = 0, at = performance.now();
  const pc = R.pc;
  const active = () => seq === R.seq && R.pc === pc;
  const tick = (_now, md) => {
    if (!active()) return;
    if (v.videoWidth) R.frame = { w: v.videoWidth, h: v.videoHeight };
    shown = md.presentedFrames;
    // this device's part of the delay: from the picture arriving to it being on the screen (decoding, any buffer, drawing)
    if (md && md.receiveTime > 0 && md.expectedDisplayTime > 0) { const d = md.expectedDisplayTime - md.receiveTime; if (d >= 0 && d < 2000) { R.showSum += d; R.showN++; } }
    v.requestVideoFrameCallback(tick);
  };
  const frameCount = () => {
    if (v.requestVideoFrameCallback) return shown;
    const q = v.getVideoPlaybackQuality?.();
    return q ? q.totalVideoFrames - q.droppedVideoFrames : null;
  };
  // presentedFrames belongs to the video element and can span connections. Start with the first observed counter.
  if (v.requestVideoFrameCallback) v.requestVideoFrameCallback((now, md) => {
    if (active()) { sampled = md.presentedFrames - 1; tick(now, md); }
  });
  else sampled = frameCount();
  const sample = async () => {
    if (!active()) return;
    const now = performance.now(), total = frameCount();
    const fps = total == null ? null : Math.max(0, Math.round((total - sampled) * 1000 / (now - at)));
    sampled = total; at = now;
    if (v.videoWidth) R.frame = { w: v.videoWidth, h: v.videoHeight };
    try { await liveStats(fps); }
    finally { if (active()) R.statsTimer = setTimeout(sample, 1000); }
  };
  R.statsTimer = setTimeout(sample, 1000);
}

// the bar: frames per second, the codec, and how long a picture takes to arrive (the network's round trip, and the time it waits
// to be decoded), so a slow spot can be told apart
async function liveStats(fps) {
  const show = R.showN ? R.showSum / R.showN : null;
  const pcs = performance.now() - R.pcStatAt < 5000 ? R.pcStat : null;
  R.showSum = 0; R.showN = 0;
  let t = fps == null ? "Live" : "Live · " + fps + " fps", delay = null, parts = "";
  try {
    const pc = R.pc;
    const st = [...(await pc.getStats()).values()];
    if (R.pc !== pc) return;
    const i = st.find((x) => x.type === "inbound-rtp" && x.kind === "video") || {};
    const c = st.find((x) => x.type === "codec" && x.id === i.codecId) || {};
    const transport = st.find(x => x.type === "transport" && x.id === i.transportId);
    const pair = st.find(x => x.type === "candidate-pair" && x.id === transport?.selectedCandidatePairId)
      || st.find(x => x.type === "candidate-pair" && x.nominated && x.state === "succeeded") || {};
    const rtt = Number.isFinite(pair.currentRoundTripTime) && pair.currentRoundTripTime >= 0 ? Math.round(pair.currentRoundTripTime * 1000) : null;
    if (rtt !== null) lastPing = { ms: rtt, at: Date.now() };
    // the delay from the PC's screen to this one, added up: encoding and waiting to be sent on the PC (it reports them), half the
    // network's round trip, and arriving to shown here (the screen capture itself, a few ms, isn't in it)
    if (Number.isFinite(pcs?.enc) && Number.isFinite(pcs.wait) && show != null && rtt != null) {
      delay = Math.round(pcs.enc + pcs.wait + rtt / 2 + show);
      parts = "Delay about " + delay + " ms: PC encoding " + Math.round(pcs.enc) + " + waiting to send " + Math.round(pcs.wait) + " + network " + Math.round(rtt / 2) + " + this device decoding and showing " + Math.round(show) + " · ";
      t += " · " + delay + " ms video";
      parts += "Input and video network travel together ≈ " + rtt + " ms. Windows input and screen capture time are unmeasured. ";
    }
    const previous = R.inboundSample;
    R.inboundSample = i;
    function recentMs(total, count) {
      if (!previous || previous.id !== i.id) return null;
      const n = i[count] - previous[count], seconds = i[total] - previous[total];
      return n > 0 && seconds >= 0 ? Math.round(1000 * seconds / n) : null;
    }
    const buf = recentMs("jitterBufferDelay", "jitterBufferEmittedCount");
    const decode = recentMs("totalDecodeTime", "framesDecoded");
    const elapsed = previous && previous.id === i.id ? (i.timestamp - previous.timestamp) / 1000 : 0;
    const decoded = elapsed > 0 && Number.isFinite(i.framesDecoded - previous.framesDecoded) ? Math.round((i.framesDecoded - previous.framesDecoded) / elapsed) : null;
    const lost = elapsed > 0 ? Math.max(0, i.packetsLost - previous.packetsLost) : 0;
    const received = elapsed > 0 ? i.packetsReceived - previous.packetsReceived : 0;
    const loss = received >= 0 && lost + received >= 25 ? lost / (lost + received) : null;
    const loc = st.find((x) => x.id === pair.localCandidateId) || {}, rem = st.find((x) => x.id === pair.remoteCandidateId) || {};
    const routes = [loc.candidateType, rem.candidateType];
    const via = routes.includes("relay") ? "relayed" : routes.includes("srflx") || routes.includes("prflx") ? "via the internet" : "direct";
    if (rtt != null) t += " · RTT " + rtt + " ms";
    if (decode != null) parts += "Recent decode " + decode + " ms/frame. ";
    if (Number.isFinite(pcs?.fps)) parts += "PC captured " + pcs.fps + " fps. ";
    if (pcs?.capture === "gdi") parts += "Using alternate Windows screen capture. ";
    if (Number.isFinite(pcs?.sent)) parts += "PC sent " + pcs.sent + " fps. ";
    if (decoded != null) parts += "Viewer decoded " + decoded + " fps. ";
    if (loss != null) parts += "Recent packet loss " + Math.round(100 * loss) + "%. ";
    if (c.mimeType) t += " · " + c.mimeType.replace("video/", "");
    t += " · " + via;
    let tune = null;
    // Keep headroom for input and bursts on internet links. Use separate thresholds to avoid
    // switching frame rates on every small bandwidth fluctuation.
    if (!R.route || R.route.id !== pair.id) R.route = { id: pair.id, minRtt: Infinity, constrainedUntil: 0 };
    if (rtt != null) R.route.minRtt = Math.min(R.route.minRtt, rtt);
    const queueGrowing = buf > 50 && rtt > R.route.minRtt + Math.max(35, R.route.minRtt * .5);
    const congested = loss >= .03 || queueGrowing || pcs?.wait > 30;
    const limited = pcs?.limit === "bandwidth" && pcs.available > 0 && pcs.available < 6e6;
    const starved = pcs?.fps >= 10 && decoded != null && decoded < Math.min(pcs.fps, R.fpsWant) * .55
      && (congested || pcs.limit === "bandwidth" || pcs.limit === "cpu" || pcs.sent >= 10 || performance.now() - R.inputAt < 2000);
    // Both ends can have host candidates on routed IPv6 or a VPN, even at low RTT.
    // Use observed congestion on these paths too.
    if (pair.id && (congested || limited || starved || (remotePC() && rtt >= 60))) R.route.constrainedUntil = Date.now() + 12000;
    const longRoute = via !== "direct" || Date.now() < R.route.constrainedUntil;
    if (pair.id && live() && longRoute && (R.quality === "auto" || R.quality === "fast")) {
      const available = pcs && pcs.available;
      const smooth = !congested && !starved && available >= (R.tuned && R.fpsWant === 60 ? 8e6 : 12e6) && pcs.wait < 25 && pcs.enc < 16;
      const target = smooth ? 60 : 30;
      const ceiling = Math.min(VQUAL[R.quality].bitrate, smooth ? 10e6 : 8e6);
      let bitrate = Math.min(R.rateCap || ceiling, ceiling);
      if (pcs && pcs !== R.rateSample) {
        R.rateSample = pcs;
        if (congested || (pcs.limit === "bandwidth" && available > 0 && available < bitrate)) {
          const budget = Math.min(available > 0 ? available * .85 : bitrate, congested ? bitrate * .75 : bitrate);
          bitrate = Math.max(R.adaptiveVideo ? 25e4 : 5e5, Math.min(bitrate, Math.floor(budget / 50000) * 50000));
        } else if (pcs.wait != null && pcs.wait < 15 && !starved && pcs.limit !== "bandwidth") {
          // Probe for recovered bandwidth over successive reports. A clear
          // queue immediately after a cut does not mean the upload got faster.
          bitrate = Math.min(ceiling, bitrate + Math.max(1e5, Math.round(bitrate * .15)));
        }
      }
      if (!R.tuned || R.fpsWant !== target || R.rateCap !== bitrate) {
        R.fpsWant = target;
        R.rateCap = bitrate; tune = { fps: target, bitrate };
      }
      R.tuned = true;
    } else if (R.rateCap && pair.id && live() && !longRoute) {
      const q = vq();
      R.rateCap = 0; R.rateSample = null; R.fpsWant = q.fps;
      tune = { fps: q.fps, bitrate: q.bitrate };
    } else if (!R.tuned && pair.id && live()) {
      R.tuned = true;
      if (longRoute && R.fpsWant >= 100) { R.fpsWant = 60; tune = { fps: 60, bitrate: (VQUAL[R.quality] || VQUAL.auto).bitrate }; }
    }
    // 120 frames a second, checked while the PC really sends 90 or more (the screen moves): this device falls behind when it decodes
    // fewer than 80% of them, drops more than 5%, or its screen shows fewer than 75% of the decoded ones. Twice in a row: back to 60
    // (and 60 here for the next 14 days)
    const now = performance.now(), hw = R.hiWin;
    R.hiWin = { t: now, dec: i.framesDecoded || 0, drop: i.framesDropped || 0 };
    const hiOn = R.fpsWant >= 100 && R.pcFps >= 100;
    if (hiOn && !R.hiOff && live() && hw && pcs && pcs.fps >= 90 && now - hw.t > 500) {
      const dec = R.hiWin.dec - hw.dec, drop = R.hiWin.drop - hw.drop, decFps = dec * 1000 / (now - hw.t);
      R.hiBad = decFps < pcs.fps * 0.8 || drop > dec * 0.05 || (fps != null && fps < decFps * 0.75) ? R.hiBad + 1 : 0;
      if (R.hiBad >= 2) {
        R.hiOff = true; R.fpsWant = 60;
        tune = { fps: 60, bitrate: (VQUAL[R.quality] || VQUAL.auto).bitrate };
        try { localStorage.setItem("burrow.rd120off", String(Date.now())); } catch {}
      }
    }
    // Reduce pixels per frame when encoding, sending or displaying them takes too long.
    // Require three fresh low-delay samples before restoring detail.
    if (live() && pcs && pcs !== R.scaleSample && (R.quality === "auto" || R.quality === "fast")) {
      R.scaleSample = pcs;
      const budget = 1000 / R.fpsWant;
      const renderLate = show > 65 && (buf == null || show - buf > 45) && (fps == null || decoded == null || fps < decoded * .75);
      const late = pcs.enc > 18 || renderLate || decode > budget || congested || starved;
      const clear = !late && pcs.enc != null && pcs.enc < 10 && pcs.wait != null && pcs.wait < 12 && (decode == null || decode < budget * .7);
      R.clearSamples = clear ? R.clearSamples + 1 : 0;
      // Size moving pictures to the link. At 1 Mbit/s a full HD stream can fit a
      // sharp still, but spending that budget on every scroll frame stalls it.
      const scales = R.adaptiveVideo && longRoute ? [1, 1.5, 2, 3, 4] : [1, 1.5, 2];
      let floor = 1;
      if (longRoute && pcs.available > 0 && (limited || congested || starved)) {
        const pixels = pcs.sourceWidth * pcs.sourceHeight;
        const need = Math.sqrt(pixels * Math.min(30, R.fpsWant) * .065 / pcs.available);
        floor = scales.find(s => s >= need) || (pixels > 0 ? scales[scales.length - 1] : 1);
      }
      const index = scales.indexOf(R.videoScale);
      const step = index < 0 ? scales.length - 1 : Math.max(0, Math.min(scales.length - 1, index + (late ? 1 : R.clearSamples >= 3 ? -1 : 0)));
      const scale = Math.max(floor, scales[step]);
      if (scale !== R.videoScale) {
        R.videoScale = scale; R.clearSamples = 0;
      }
      // A landscape desktop letterboxed on a portrait phone may occupy only
      // a fraction of the display. Recheck after rotation and in fullscreen.
      let outputScale = scale;
      if (R.quality === "auto" && pcs.sourceWidth && pcs.sourceHeight) {
        const bounds = $("#rdStage").getBoundingClientRect();
        if (bounds.width && bounds.height) {
          const ratio = Math.max(pcs.sourceWidth / bounds.width, pcs.sourceHeight / bounds.height) / (devicePixelRatio || 1);
          outputScale = Math.max(scale, ratio >= 2 ? 2 : ratio >= 1.5 ? 1.5 : 1);
        }
      }
      if (outputScale !== R.sentScale) {
        R.sentScale = outputScale;
        if (!tune) tune = { fps: R.fpsWant };
        tune.scale = outputScale;
      }
      const motion = longRoute && (limited || congested || starved || scale > 1);
      if (R.adaptiveVideo && R.motion !== motion) {
        R.motion = motion;
        if (!tune) tune = { fps: R.fpsWant };
        tune.motion = motion;
      }
    }
    if (tune) R.dc.send(JSON.stringify({ t: "tune", ...tune }));
    const kbps = previous?.id === i.id && i.timestamp > previous?.timestamp ? Math.round((i.bytesReceived - previous.bytesReceived) * 8 / (i.timestamp - previous.timestamp)) : null;
    $("#rdStat").title = parts + (hiOn ? "up to 120 frames a second · " : R.hiOff ? "back to 60 frames a second: this device didn't keep up with 120 · " : "") + (pcs && pcs.limit && pcs.limit !== "none" ? "PC held back by " + pcs.limit + " · " : "") + (kbps != null ? kbps + " kbit/s · " : "") + (i.frameWidth ? i.frameWidth + "×" + i.frameHeight + " · " : "") + "network round trip " + (rtt ?? "?") + " ms · waiting before showing " + (buf ?? "?") + " ms · decoder " + (i.decoderImplementation || "?") + " · frames dropped " + (i.framesDropped ?? 0);
  } catch {}
  if (R.video) {
    $("#rdStat").textContent = t;
    if (!$("#rdDetails").hidden) $("#rdDetails span").textContent = $("#rdStat").title;
  }
}

// ---------- the pictures ----------
let pageHidden = false;
const validRdpAddress = value => typeof value === "string" && /^[a-z\d][a-z\d.-]*:\d{1,5}$/i.test(value) && Number(value.split(":")[1]) <= 65535;
function viewerVisible() { return R.open && !document.hidden && !pageHidden && !R.locked; }
let lockGeneration = 0, lockTimer;
function monitorLock() {
  const generation = ++lockGeneration;
  clearTimeout(lockTimer);
  if (!R.open || pageHidden || document.hidden) return;
  async function check() {
    try {
      const peer = desktopPeer(), state = await pcCall("/pc/lock", null, "GET");
      if (generation !== lockGeneration || peer !== desktopPeer() || typeof state.locked !== "boolean") return;
      if (state.locked) {
        $("#rdNative").hidden = !validRdpAddress(state.rdp);
        $("#rdAddress").textContent = validRdpAddress(state.rdp) ? state.rdp : "";
      }
      if (R.locked !== state.locked) {
        R.locked = state.locked;
        $("#rdLocked").hidden = !R.locked;
        for (const id of ["#rdStage","#rdDrawer","#rdTab"]) $(id).inert = R.locked;
        if (R.locked) {
          stopWatching(); R.frame = null; $("#rdImg").removeAttribute("src");
          $("#rdLockTitle").focus({preventScroll:true});
        } else {
          msg("Reconnecting to the desktop…"); syncViewer(); $("#rdStage").focus({preventScroll:true});
        }
      }
    } catch { /* Older hosts can still stream the desktop. */ }
    finally { if (generation === lockGeneration) lockTimer = setTimeout(check, 4000); }
  }
  check();
}
function stopWatching() {
  ++R.seq;
  clearTimeout(fitTimer); requestedFit = null;
  R.retryLive = null;
  R.ctrl?.abort(); R.ctrl = null;
  R.cancelTouch?.();
  rtcStop();
}
function syncViewer() {
  if (viewerVisible()) {
    if (!R.ctrl) watch();
  } else if (R.ctrl) {
    stopWatching();
  }
}
document.addEventListener("visibilitychange", () => { syncViewer(); monitorLock(); });
window.addEventListener("pagehide", () => { pageHidden = true; syncViewer(); monitorLock(); });
window.addEventListener("pageshow", () => { pageHidden = false; syncViewer(); monitorLock(); });

async function watch() {
  if (!viewerVisible()) return;
  R.cancelAim?.(); R.closeWindows?.();
  $("#rdRetry").hidden = true;
  $("#rdStat").title = "";
  $("#rdDetails span").textContent = "Connecting…";
  if (R.ctrl) R.ctrl.abort();
  rtcStop();
  const seq = ++R.seq;
  const ctrl = R.ctrl = new AbortController();
  R.fpsT = Date.now(); R.frames = 0;
  $("#rdStat").textContent = "Connecting…";
  R.rtcWhy = "Connecting live video"; R.frame = null;
  let preview = window.RTCPeerConnection ? new AbortController() : null;
  if (preview) ctrl.signal.addEventListener("abort", () => preview?.abort(), { once: true });
  pictures(preview || ctrl, !!preview);
  let trying = false;
  const attempt = async (retry = false) => {
    if (trying || ctrl.signal.aborted || !R.open) return;
    trying = true;
    $("#rdRetry").hidden = true;
    const ok = await rtcStart(seq, !retry);
    if (seq !== R.seq || !R.open) return;
    if (ok) { ctrl.abort(); R.retryLive = null; return; }
    if (preview) { preview.abort(); preview = null; pictures(ctrl, false); }
    trying = false;
    $("#rdStat").title = R.rtcWhy; $("#rdDetails span").textContent = R.rtcWhy;
    $("#rdRetry").hidden = !window.RTCPeerConnection;
    if (!retry && window.RTCPeerConnection && !/isn't open|unavailable in this viewer/i.test(R.rtcWhy)) {
      const timer = setTimeout(() => attempt(true), 2500);
      ctrl.signal.addEventListener("abort", () => clearTimeout(timer), { once: true });
    }
  };
  R.retryLive = () => attempt(true);
  await attempt();
}
async function pictures(ctrl, preview) {
  let fails = 0;
  while (R.open && !ctrl.signal.aborted) {
    try {
      const q = preview ? { fps: 2, max: 800, q: 35 } : settings();
      const res = await pcStream("/pc/deskstream", { screen: R.screen, display: viewedDisplay(), ...q }, ctrl.signal);
      if (!res.ok) throw new Error(res.status === 404 ? "This PC's Moonbase is too old for remote desktop: update it." : "HTTP " + res.status);
      const rd = res.body.getReader(), dec = new TextDecoder(); let buf = ""; fails = 0;
      for (;;) {
        const { value, done } = await rd.read(); if (done) break;
        buf += dec.decode(value, { stream: true });
        if (ctrl.signal.aborted) return;
        let k, latest = null;
        while ((k = buf.indexOf("\n")) >= 0) {
          const line = buf.slice(0, k); buf = buf.slice(k + 1);
          if (!line.trim()) continue;
          let o; try { o = JSON.parse(line); } catch { continue; }
          if (o.rtcTrickle) { R.trickleKnown = true; R.turn = o.turn; R.gatherReady?.(); }
          if (o.screens) { R.inputBatch = o.inputBatch === true; screensList(o.screens, o.screen); }
          if (o.img) latest = o;
          if (o.error) { latest = null; msg(o.error); }
        }
        if (latest) frame(latest);
      }
    } catch (e) { if (ctrl.signal.aborted) return; fails++; msg(fails > 2 ? "Can't reach the PC's screen: " + e.message : "Connecting to the PC's screen…"); }
    if (!R.open) return;
    await new Promise((r) => setTimeout(r, Math.min(4000, 500 * (fails + 1))));
  }
}
function msg(t) { const m = $("#rdMsg"); if (!m) return; m.hidden = !t; m.textContent = t || ""; if (t) $("#rdStat").textContent = "Not connected"; }
function frame(o) {
  const first = !R.frame;
  R.frame = { w: o.w, h: o.h };
  $("#rdImg").src = "data:image/jpeg;base64," + o.img;
  msg("");
  if (first) { $("#rdStat").textContent = "Pictures"; $("#rdStat").title = R.rtcWhy; $("#rdDetails span").textContent = R.rtcWhy; }
  R.frames++;
  const now = Date.now();
  if (now - R.fpsT > 2000) {
    // the slow way: say so, and why there's no live video (so it's never mistaken for it)
    $("#rdStat").textContent = "Pictures (slow) · " + Math.round(R.frames * 1000 / (now - R.fpsT || 1)) + " fps";
    R.frames = 0; R.fpsT = now;
  }
}
function screensList(list, cur) {
  const previous = viewedDisplay();
  R.screens = list || []; R.screen = cur ?? null;
  if (previous && previous !== viewedDisplay()) R.closeWindows?.();
  const sel = $("#rdScreen");
  sel.hidden = R.screens.length < 2;
  sel.innerHTML = R.screens.map((s) => `<option value="${s.i}">Screen ${s.i + 1}${s.primary ? " (main)" : ""} · ${s.w}×${s.h}</option>`).join("");
  sel.value = String(R.screen);
}

// ---------- mouse, touch and keyboard ----------
// where in the picture (0..1) a pointer is; null outside the picture (the black bars of a different shape), or with clamp the
// nearest edge
function at(e, clamp) {
  const img = R.video ? $("#rdVid") : $("#rdImg"), r = img.getBoundingClientRect();
  const width = (R.video ? img.videoWidth : img.naturalWidth) || R.frame?.w;
  const height = (R.video ? img.videoHeight : img.naturalHeight) || R.frame?.h;
  if (!width || !height || !r.width || !r.height) return null;
  // the picture keeps its shape inside the stage (object-fit: contain): work out where it really is
  const k = Math.min(r.width / width, r.height / height), w = width * k, h = height * k, x0 = r.left + (r.width - w) / 2, y0 = r.top + (r.height - h) / 2;
  const x = (e.clientX - x0) / w, y = (e.clientY - y0) / h;
  return !clamp && (x < -0.01 || y < -0.01 || x > 1.01 || y > 1.01) ? null : { x: Math.max(0, Math.min(1, x)), y: Math.max(0, Math.min(1, y)) };
}
function moveSoon(p) {
  R.lastMove = p;
  send({ t: "move", ...p });
}
// ---------- fingers as fingers ----------
// With live video and a new enough Windows app, a finger here is a finger on the PC's screen: Windows touch input, as on a touchscreen
// laptop (tap, drag to scroll, pinch to zoom, press and hold for the right-click; Chrome Remote Desktop does the same). Windows hides
// the mouse pointer while you touch, so it isn't in the picture. Without that, touch imitates the mouse (in wireInput).
const fingers = new Map();        // pointerId -> { id (0..9 on the PC), x, y }
let fingerSent = 0, fingerBeat = 0;
const fingerMode = () => R.video && live() && R.touch;
// one frame: every finger that's down, where it is now; the one that just went down or up says so
function fingerFrame(changed) {
  // A later frame contains every active finger's current coordinates. Send
  // contact transitions immediately and let the heartbeat deliver a final move.
  if (!changed && R.dc?.bufferedAmount >= 2048) return;
  const pts = [...fingers.values()].map((f) => ({ id: f.id, x: f.x, y: f.y, s: "move" }));
  if (changed) { const i = pts.findIndex((f) => f.id === changed.id); if (i >= 0) pts[i] = changed; else pts.push(changed); }
  if (!pts.length) return;
  if (live()) { send({ t: "touch", pts }); fingerSent = Date.now(); }
}
// a finger held still is sent again every 100 ms, so it stays down on the PC (press and hold for the right-click needs that)
function fingerBeatOn() {
  if (fingerBeat) return;
  fingerBeat = setInterval(() => { if (!fingers.size || !live()) { clearInterval(fingerBeat); fingerBeat = 0; return; } if (Date.now() - fingerSent > 90) fingerFrame(null); }, 100);
}
function fingerDown(e, p) {
  if (fingers.size >= 10) return;
  const used = new Set([...fingers.values()].map((f) => f.id)); let id = 0; while (used.has(id)) id++;
  const f = { id, x: p.x, y: p.y }; fingers.set(e.pointerId, f);
  fingerFrame({ ...f, s: "down" }); fingerBeatOn();
}
function fingerMove(e) { const f = fingers.get(e.pointerId), p = at(e, true); if (!f || !p) return; f.x = p.x; f.y = p.y; fingerFrame(null); }
function fingerUp(e) {
  const f = fingers.get(e.pointerId); if (!f) return false;
  const p = at(e, true); if (p) { f.x = p.x; f.y = p.y; }
  fingers.delete(e.pointerId); fingerFrame({ ...f, s: "up" });
  return true;
}
function fingersLift() { for (const [k, f] of [...fingers]) { fingers.delete(k); fingerFrame({ ...f, s: "up" }); } }

// a mouse or trackpad here (an iPad's, a laptop's): the PC hides its own pointer (on its monitor and in the video), so there's one
// pointer, this device's own, which moves without any delay
function mouseHere(e) {
  if (e.pointerType !== "mouse" || R.ptrSent || !R.canPointer || !live()) return;
  R.ptrSent = true; try { R.dc.send(JSON.stringify({ t: "pointer", hide: true })); } catch {}
}
function wireInput() {
  const st = $("#rdStage");
  const BTN = ["left", "middle", "right"];
  const aim = $("#rdAim");
  let aiming = false, zoomed = false, held = null;
  const cancelAim = R.cancelAim = () => {
    aiming = zoomed = false; held = null;
    for (const media of st.querySelectorAll("img, video")) {
      media.style.transform = ""; media.style.transformOrigin = "";
    }
    aim.textContent = "Precision click"; aim.setAttribute("aria-pressed", "false");
  };
  aim.onclick = () => {
    if (aiming) return cancelAim();
    aiming = true; aim.setAttribute("aria-pressed", "true");
    aim.textContent = "Tap a spot to magnify · Cancel";
  };
  for (const type of ["pointerdown", "pointermove", "pointerup", "pointercancel"]) {
    st.addEventListener(type, (e) => {
      if (!aiming) return;
      e.preventDefault(); e.stopImmediatePropagation();
      if (type === "pointerdown" && e.isPrimary && e.button === 0 && at(e)) {
        held = e.pointerId; st.setPointerCapture(held);
      }
      if (held !== e.pointerId) return;
      if (type === "pointercancel") { held = null; return; }
      if (type !== "pointerup") return;
      held = null;
      const p = at(e); if (!p) return;
      if (zoomed) { cancelAim(); send({ t: "click", button: "left", ...p }); return; }
      const media = R.video ? $("#rdVid") : $("#rdImg"), bounds = media.getBoundingClientRect();
      media.style.transformOrigin = (e.clientX - bounds.left) + "px " + (e.clientY - bounds.top) + "px";
      media.style.transform = "scale(3)"; zoomed = true;
      aim.textContent = "Tap target to click · Cancel";
    }, true);
  }
  let touch = null;
  st.addEventListener("contextmenu", (e) => e.preventDefault());
  st.addEventListener("pointerdown", (e) => {
    mouseHere(e);
    const p = at(e); if (!p) return;
    e.preventDefault();
    if (document.activeElement !== $("#rdType")) st.focus({ preventScroll: true });
    if (e.pointerType === "touch" && fingerMode()) { fingerDown(e, p); return; }
    if (e.pointerType === "touch") {
      // touch: decided when the finger lifts (tap, long press) or moves (drag)
      touch = { id: e.pointerId, start: p, t: Date.now(), moved: false, dragging: false, long: setTimeout(() => { if (touch && !touch.moved) { touch.longDone = true; send({ t: "click", button: "right", ...p }); if (navigator.vibrate) navigator.vibrate(15); } }, 550) };
      return;
    }
    st.setPointerCapture(e.pointerId);
    R.down = BTN[e.button] || "left";
    send({ t: "down", button: R.down, ...p });
  });
  st.addEventListener("pointermove", (e) => {
    if (e.pointerType === "touch" && fingers.has(e.pointerId)) { fingerMove(e); return; }
    const p = at(e, !!R.down || !!touch?.dragging); if (!p) return;
    if (e.pointerType === "touch" && touch && touch.id === e.pointerId) {
      if (!touch.moved && Math.hypot(p.x - touch.start.x, p.y - touch.start.y) > 0.01) { touch.moved = true; clearTimeout(touch.long); if (!touch.longDone) { touch.dragging = true; send({ t: "down", button: "left", ...touch.start }); } }
      if (touch.dragging) moveSoon(p);
      return;
    }
    if (e.pointerType !== "touch") { mouseHere(e); moveSoon(p); }
  });
  const up = (e) => {
    if (e.pointerType === "touch" && fingerUp(e)) return;
    const p = at(e, !!R.down || !!touch?.dragging) || R.lastMove || { x: 0.5, y: 0.5 };
    if (e.pointerType === "touch" && touch && touch.id === e.pointerId) {
      clearTimeout(touch.long);
      if (touch.dragging) { send({ t: "up", button: "left", ...p }); }
      else if (!touch.longDone) send({ t: "click", button: "left", ...touch.start });
      touch = null; return;
    }
    if (!R.down) return;
    send({ t: "up", button: R.down, ...p }); R.down = null;
  };
  st.addEventListener("pointerup", up);
  st.addEventListener("pointercancel", up);
  // two-finger tap: right-click; two-finger drag: scroll
  let two = null;
  R.cancelTouch = () => {
    if (touch) {
      clearTimeout(touch.long);
      if (touch.dragging) send({ t: "up", button: "left", ...(R.lastMove || touch.start) });
    }
    touch = two = null;
  };
  st.addEventListener("touchstart", (e) => { if (aiming || fingerMode()) return; if (e.touches.length === 2) { if (touch) { clearTimeout(touch.long); touch = null; } const y = (e.touches[0].clientY + e.touches[1].clientY) / 2; two = { y, y0: y, t: Date.now(), p: at(e.touches[0]) }; } }, { passive: true });
  st.addEventListener("touchmove", (e) => {
    if (!two || e.touches.length !== 2) return;
    e.preventDefault();
    const y = (e.touches[0].clientY + e.touches[1].clientY) / 2, d = y - two.y;
    if (Math.abs(d) > 12) { two.y = y; send({ t: "wheel", dy: Math.round(d * 4), ...(two.p || { x: 0.5, y: 0.5 }) }); }
  }, { passive: false });
  st.addEventListener("touchend", (e) => { if (two && e.touches.length === 0) { if (Date.now() - two.t < 300 && Math.abs(two.y - two.y0) < 10 && two.p) send({ t: "click", button: "right", ...two.p }); two = null; } }, { passive: true });
  st.addEventListener("wheel", (e) => { e.preventDefault(); const p = at(e); if (!p) return; const dy = -Math.round(e.deltaY * (e.deltaMode === 1 ? 40 : 1.2)); const dx = Math.round(e.deltaX * (e.deltaMode === 1 ? 40 : 1.2)); if (dy) send({ t: "wheel", dy, ...p }); if (dx) send({ t: "wheel", dy: dx, horizontal: true, ...p }); }, { passive: false });
  const ta = $("#rdType"), physical = $("#rdPhysical");
  let raw = false, composing = false, deadKey = false, pendingCommit = "";
  ta.inputMode = "none";
  st.addEventListener("focus", () => ta.focus({ preventScroll: true }));
  physical.onclick = () => {
    releaseKeys(); raw = !raw;
    physical.setAttribute("aria-pressed", String(raw)); physical.textContent = "Physical keys: " + (raw ? "on" : "off");
    st.focus({ preventScroll: true });
  };
  const flushText = (data = "") => {
    if (composing) return;
    const value = ta.value || data || pendingCommit;
    pendingCommit = ""; ta.value = ""; deadKey = false;
    for (let start = 0; start < value.length;) {
      let end = Math.min(value.length, start + 2000);
      if (end < value.length && /[\uD800-\uDBFF]/.test(value[end - 1])) end--;
      send({ t: "text", text: value.slice(start, end) });
      start = end;
    }
  };
  ta.addEventListener("compositionstart", () => { composing = true; pendingCommit = ""; });
  ta.addEventListener("compositionend", e => {
    composing = false; deadKey = false; pendingCommit = e.data || ta.value;
    setTimeout(() => { if (pendingCommit) flushText(); }, 0);
  });
  ta.addEventListener("input", e => { if (!e.isComposing) flushText(e.data || ""); });
  ta.addEventListener("beforeinput", e => {
    if (!raw && !composing && !e.isComposing && !ta.value && e.inputType === "deleteContentBackward") {
      e.preventDefault(); send({ t: "combo", combo: "backspace" });
    }
  });
  const lift = id => {
    const code = R.keysDown.get(id);
    if (code) { R.keysDown.delete(id); send(keyMsg(code, false)); }
  };
  st.addEventListener("keydown", e => {
    const id = e.code || e.key;
    if (ta.inputMode === "text" && e.key === "Escape" && !composing) {
      e.preventDefault(); ta.inputMode = "none"; ta.blur(); st.focus({ preventScroll: true }); return;
    }
    if (e.ctrlKey && e.altKey && e.code === "KeyX" && !e.getModifierState("AltGraph")) return;
    if (!raw) {
      // Windows can report AltGr as Ctrl followed by Right Alt. Keep composing locally.
      const altGraph = e.key === "AltGraph" || e.getModifierState("AltGraph");
      const optionText = e.altKey && !e.ctrlKey && !e.metaKey && /Mac|iPad|iPhone/.test(navigator.platform);
      if (altGraph || optionText) {
        for (const key of R.keysDown.keys()) if (/^(Control|Alt)/.test(key)) lift(key);
        if (e.key === "AltGraph" || e.key === "Alt") return;
      }
      if (e.key === "Dead") deadKey = true;
      if (e.isComposing || composing || e.keyCode === 229 || ["Dead", "Process", "Unidentified"].includes(e.key)) return;
      if ([...e.key].length === 1 && (altGraph || optionText || !(e.ctrlKey || e.altKey || e.metaKey))) {
        // A hardware key already contains the viewer's translated character. A soft
        // keyboard or dead-key sequence commits its text through the editable field.
        if (e.target !== ta || (e.code && ta.inputMode !== "text" && !deadKey)) {
          e.preventDefault(); send({ t: "text", text: e.key });
        }
        return;
      }
    }
    e.preventDefault();
    // Ctrl+Z uses the logical letter on a QWERTZ keyboard. Keyup must release
    // the same virtual key even when the modifier was released first.
    const code = R.keysDown.get(id) || (!raw && /^[a-z]$/i.test(e.key) ? "Key" + e.key.toUpperCase() : SCAN_KEYS.test(id) ? "sc:" + id : id);
    R.keysDown.set(id, code);
    send(keyMsg(code, true));
  });
  st.addEventListener("keyup", e => { const id = e.code || e.key; if (R.keysDown.has(id)) { e.preventDefault(); lift(id); } });
  st.addEventListener("focusout", e => { if (!st.contains(e.relatedTarget)) releaseKeys(); });

}
// keys whose character depends on the layout go by position ("sc:" + code, sent with scan: true): the PC's own layout makes the character
const SCAN_KEYS = /^(Key[A-Z]|Digit[0-9]|Minus|Equal|BracketLeft|BracketRight|Backslash|Semicolon|Quote|Comma|Period|Slash|Backquote|IntlBackslash|IntlRo|IntlYen)$/;
const keyMsg = (code, down) => code.startsWith("sc:") ? { t: "key", code: code.slice(3), scan: true, down } : { t: "key", code, down };
function releaseKeys() { fingersLift(); for (const code of R.keysDown.values()) send(keyMsg(code, false)); R.keysDown.clear(); if (R.down) { send({ t: "up", button: R.down, ...(R.lastMove || { x: 0.5, y: 0.5 }) }); R.down = null; } }
window.addEventListener("blur", releaseKeys);

let fitObserver, fitTimer, requestedFit;
function stagePixels() {
  const stage = $("#rdStage");
  if (!stage || !stage.clientWidth || !stage.clientHeight) return null;
  const scale = window.devicePixelRatio || 1;
  return { w: Math.round(stage.clientWidth * scale), h: Math.round(stage.clientHeight * scale) };
}

function syncVisibleHeight() {
  const viewport = window.visualViewport;
  if (!viewport || viewport.scale !== 1) return;
  page().style.setProperty("--rd-visible-height", viewport.height + "px");
  stageResized();
}

function stageResized() {
  clearTimeout(fitTimer);
  fitTimer = setTimeout(() => {
    const size = stagePixels();
    if (R.open && R.fitWant && requestedFit && size && (size.w !== requestedFit.w || size.h !== requestedFit.h)) watch();
  }, 400);
}

window.remoteOpen = function () {
  if (R.open) return;
  if (sessionPeer !== desktopPeer()) { R.screens = []; R.screen = null; }
  sessionPeer = desktopPeer();
  lastPing = null;
  R.open = true;
  R.locked = false;
  R.trickleKnown = false; R.turn = null;
  try { R.quality = JSON.parse(localStorage.getItem("burrow.rdQuality")) || "auto"; } catch { R.quality = "auto"; }
  try { R.coverWant = JSON.parse(localStorage.getItem("burrow.rdCover")) === true; } catch { R.coverWant = false; }
  try { R.fitWant = JSON.parse(localStorage.getItem("burrow.rdFit")) === true; } catch { R.fitWant = false; }
  shell();
  if (!connected) { msg("Connect to your PC first (Home → Connect)."); R.open = false; return; }
  syncVisibleHeight();
  window.visualViewport?.addEventListener("resize", syncVisibleHeight);
  if (window.ResizeObserver) {
    fitObserver = new ResizeObserver(stageResized);
    fitObserver.observe($("#rdStage"));
  } else window.addEventListener("resize", stageResized);
  R.hzP = screenHz().then((h) => { R.hz = h; });
  monitorLock();
  syncViewer();
  setTimeout(() => $("#rdStage") && $("#rdStage").focus({ preventScroll: true }), 80);
};
window.remoteClose = function () {
  if (!R.open) return;
  fitObserver?.disconnect();
  window.visualViewport?.removeEventListener("resize", syncVisibleHeight);
  page().style.removeProperty("--rd-visible-height");
  window.removeEventListener("resize", stageResized);
  R.open = false;
  monitorLock(); R.locked = false;
  R.closeWindows?.();
  stopWatching();
  if (document.fullscreenElement === page()) document.exitFullscreen().catch(() => {});
};
})();
