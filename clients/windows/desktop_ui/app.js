(() => {
  "use strict";

  const params = new URLSearchParams(location.search);
  const IS_HUD = params.get("mode") === "hud";

  // ── Formatting Helpers ───────────────────────────────────────────────────
  function todayStr() {
    const d = new Date();
    return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, "0")}-${String(d.getDate()).padStart(2, "0")}`;
  }

  function fmtHm(ms) {
    if (!ms) return "--:--";
    const d = new Date(ms);
    return `${String(d.getHours()).padStart(2, "0")}:${String(d.getMinutes()).padStart(2, "0")}`;
  }

  function fmtClockSec(ms) {
    const totalS = Math.max(0, Math.floor((ms || 0) / 1000));
    const m = Math.floor(totalS / 60);
    const s = totalS % 60;
    if (m >= 60) {
      const h = Math.floor(m / 60);
      return `${h}h ${String(m % 60).padStart(2, "0")}m`;
    }
    return `${String(m).padStart(2, "0")}:${String(s).padStart(2, "0")}`;
  }

  function fmtDurMs(ms) {
    if (!ms || ms <= 0) return "0m";
    const sec = Math.floor(ms / 1000);
    if (sec < 60) return `${sec}s`;
    const mins = Math.round(sec / 60);
    const h = Math.floor(mins / 60);
    const m = mins % 60;
    return h > 0 ? `${h}h ${m}m` : `${m}m`;
  }

  function fmtDurSec(sec) {
    return fmtDurMs((sec || 0) * 1000);
  }

  function esc(str) {
    return String(str ?? "")
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;");
  }

  function iconUrl(exe, name) {
    return `/api/local/icon?exe=${encodeURIComponent(exe || "")}&name=${encodeURIComponent(name || exe || "App")}`;
  }

  function toast(msg) {
    const host = document.getElementById("toastHost");
    if (!host) return;
    const el = document.createElement("div");
    el.className = "toast-msg";
    el.textContent = msg;
    host.appendChild(el);
    setTimeout(() => {
      el.style.opacity = "0";
      el.style.transition = "opacity 220ms ease";
      setTimeout(() => el.remove(), 240);
    }, 2600);
  }

  async function jget(url) {
    const r = await fetch(url, { cache: "no-store" });
    return r.json();
  }

  async function jpost(url, body = {}) {
    const r = await fetch(url, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(body),
    });
    return r.json();
  }

  function winCtl(action, extra = {}) {
    return jpost("/api/local/win_ctl", Object.assign({ action }, extra)).catch(() => ({ ok: false }));
  }

  // =========================================================================
  // MODE B: SINGLE-CLICK SYSTEM TRAY MINI POPOVER HUD
  // =========================================================================
  if (IS_HUD) {
    let lastPaused = false;
    async function tickHud() {
      try {
        const st = await jget("/api/local/state");
        lastPaused = !!st.paused;
        const dot = document.getElementById("hudPulseDot");
        const lbl = document.getElementById("hudStateLabel");
        if (st.paused) {
          dot.className = "pulse-dot is-paused";
          const rm = Math.max(1, Math.ceil((st.paused_rem_s || 0) / 60));
          lbl.textContent = `已暂停记录 (${rm}m 后恢复)`;
          document.getElementById("hudPauseTxt").textContent = "恢复记录";
        } else {
          dot.className = "pulse-dot is-live";
          lbl.textContent = st.state_code === "active" ? "正在记录电脑专注" : st.state_label;
          document.getElementById("hudPauseTxt").textContent = "暂停 30m";
        }

        document.getElementById("hudTodayTotal").textContent = fmtDurMs(st.today_total_ms);
        document.getElementById("hudSwitches").textContent = `切换 ${st.switches_today || 0} 次`;
        document.getElementById("hudQueueInfo").textContent = `待传 ${st.queue_depth || 0} 条 · ${st.last_sync_ok || ""}`;

        if (st.cur_app) {
          document.getElementById("hudCurIcon").src = st.cur_app.fav_icon || iconUrl(st.cur_app.exe, st.cur_app.app_name);
          document.getElementById("hudCurApp").textContent = st.cur_app.url_domain
            ? `${st.cur_app.app_name} · ${st.cur_app.url_domain}`
            : st.cur_app.app_name;
          document.getElementById("hudCurDur").textContent = fmtClockSec(st.cur_app.cur_dur_ms);
          document.getElementById("hudCurTitle").textContent = st.cur_app.win_title || st.cur_app.exe;
        } else {
          document.getElementById("hudCurApp").textContent = st.state_label || "当前无活跃焦点";
          document.getElementById("hudCurDur").textContent = "--:--";
          document.getElementById("hudCurTitle").textContent = "操作任意软件后自动恢复计时";
        }

        const remainPct = Math.max(0, Math.min(100, (1 - (st.idle_s || 0) / (st.idle_cutoff_s || 300)) * 100));
        document.getElementById("hudIdleFill").style.width = `${st.paused ? 0 : remainPct}%`;

        const apps = st.top_apps_short || [];
        const box = document.getElementById("hudTopApps");
        if (!apps.length) {
          box.innerHTML = `<div class="hud-caption">今日刚开始统计，切换窗口后自动展示排行</div>`;
        } else {
          const maxMs = Math.max(1, apps[0].duration_ms);
          box.innerHTML = apps.slice(0, 3).map((a, idx) => {
            const w = Math.max(4, Math.round((a.duration_ms / maxMs) * 100));
            return `
              <div class="hud-bar-item">
                <img src="${iconUrl(a.exe, a.app_name)}" alt="" class="app-ico-sm" />
                <div style="flex:1;min-width:0">
                  <div style="display:flex;justify-content:space-between;margin-bottom:3px">
                    <span class="hud-bar-name">${esc(a.app_name)}</span>
                    <span class="app-dur">${fmtDurMs(a.duration_ms)}</span>
                  </div>
                  <div class="bar-track"><div class="bar-fill ${idx === 0 ? "is-top1" : ""}" style="width:${w}%"></div></div>
                </div>
              </div>`;
          }).join("");
        }
      } catch (_e) {}
    }

    document.getElementById("btnHudOpenMain").addEventListener("click", () => winCtl("hud_open_main", { tab: "overview" }));
    document.getElementById("btnHudDeepScreen").addEventListener("click", () => winCtl("hud_open_main", { tab: "screen" }));
    document.getElementById("btnHudJournal").addEventListener("click", () => winCtl("hud_open_main", { tab: "journal" }));
    document.getElementById("btnHudPause").addEventListener("click", async () => {
      await jpost("/api/local/pause", { minutes: lastPaused ? 0 : 30 });
      tickHud();
    });
    document.getElementById("btnHudErase15").addEventListener("click", async () => {
      await jpost("/api/local/erase", { minutes: 15 });
      tickHud();
    });
    document.getElementById("btnHudSync").addEventListener("click", async () => {
      await jpost("/api/local/sync");
      tickHud();
    });

    tickHud();
    setInterval(tickHud, 1200);
    return;
  }

  // =========================================================================
  // MODE A: MAIN FRAMELESS DARK OBSIDIAN LIFELOG COCKPIT
  // =========================================================================
  const TAB_ORDER = ["overview", "screen", "map", "health", "journal", "settings"];

  function fmtBytes(bytes) {
    const b = Number(bytes || 0);
    if (b < 1024) return `${b} B`;
    if (b < 1048576) return `${(b / 1024).toFixed(1)} KB`;
    return `${(b / 1048576).toFixed(2)} MB`;
  }

  const state = {
    tab: "overview",
    date: todayStr(),
    tlRange: [0, 24],
    hourlyFilter: "all",
    openHours: new Set(),
    screenDev: "pc",
    openApps: new Set(),
    openDomains: new Set(),
    bioCurveMode: "both",
    mapView: "matched",
    localState: null,
    pcDay: null,
    pcTrends: [],
    remoteDay: null,
    remoteStatus: null,
    uiConfig: null,
    localCfg: null,
    editingStayIdx: null,
    // Pomodoro radial widget instance
    pomoWidget: null,
    dateRollDir: 1,
    // Trajectory playback state
    mapInstance: null,
    mapBeacon: null,
    trackTimelinePts: [],
    playPlaying: false,
    playProgress: 0,
    playSpeed: 1,
    playRaf: null,
    lastFrameTs: 0,
  };

  const shellEl = document.getElementById("mainApp");
  const datePicker = document.getElementById("datePicker");
  datePicker.value = state.date;

  if (localStorage.getItem("knowme_rail_collapsed") === "1") {
    shellEl.classList.add("is-collapsed");
  }

  // ── 240Hz Native Hardware Window Drag, 8-Edge Resize & Controls ──────────
  function bindFramelessChrome() {
    const dragSurfaces = [
      document.getElementById("customTitlebar"),
      document.getElementById("sidebar"),
    ];

    dragSurfaces.forEach((el) => {
      if (!el) return;
      el.addEventListener("mousedown", (e) => {
        if (e.button !== 0) return;
        if (e.target.closest("button, input, a, select, textarea, label, .seg-group, .mesh-capsule")) return;
        winCtl("drag");
      });
    });

    document.getElementById("customTitlebar")?.addEventListener("dblclick", (e) => {
      if (e.target.closest("button, input, a, select, textarea, label, .seg-group")) return;
      winCtl("toggle_maximize");
    });

    document.querySelectorAll(".rz-handle").forEach((h) => {
      h.addEventListener("mousedown", (e) => {
        if (e.button !== 0) return;
        e.preventDefault();
        e.stopPropagation();
        winCtl("resize", { edge: h.dataset.edge || "" });
      });
    });

    document.getElementById("btnWinMin").addEventListener("click", () => winCtl("minimize"));
    document.getElementById("btnWinMax").addEventListener("click", async () => {
      const r = await winCtl("toggle_maximize");
      if (r && typeof r.maximized === "boolean") syncMaxButtonIcon(r.maximized);
    });
    document.getElementById("btnWinClose").addEventListener("click", () => {
      toast("已最小化至右下角系统托盘常驻");
      setTimeout(() => winCtl("hide_to_tray"), 100);
    });
  }

  let lastMaxIconState = null;
  function syncMaxButtonIcon(isMax) {
    if (lastMaxIconState === isMax) return;
    lastMaxIconState = isMax;
    const btn = document.getElementById("btnWinMax");
    if (!btn) return;
    btn.innerHTML = isMax
      ? `<svg class="ico-win" viewBox="0 0 12 12"><rect x="1.8" y="3.5" width="6.7" height="6.7" rx="0.8"/><path d="M3.8 3.5V2a.8.8 0 0 1 .8-.8h5.2a.8.8 0 0 1 .8.8v5.2a.8.8 0 0 1-.8.8H8.5"/></svg>`
      : `<svg class="ico-win" viewBox="0 0 12 12"><rect x="2" y="2" width="8" height="8" rx="1"/></svg>`;
  }
  bindFramelessChrome();

  // ── Theme & Sidebar Collapse ─────────────────────────────────────────────
  function applyTheme(theme) {
    document.documentElement.dataset.theme = theme;
    localStorage.setItem("knowme_desktop_theme", theme);
    const ico = document.getElementById("icoTheme");
    if (theme === "light") {
      ico.innerHTML = `<circle cx="12" cy="12" r="4"/><path d="M12 2v2M12 20v2m-7.07-14.93 1.41 1.41m11.32 11.32 1.41 1.41M2 12h2m16 0h2M6.34 17.66l-1.41 1.41M19.07 4.93l-1.41 1.41"/>`;
    } else {
      ico.innerHTML = `<path d="M12 3a6 6 0 0 0 9 9 9 9 0 1 1-9-9Z"/>`;
    }
    if (state.mapInstance) {
      state.mapInstance.setMapStyle(theme === "light" ? "amap://styles/normal" : "amap://styles/darkblue");
    }
  }
  applyTheme(document.documentElement.dataset.theme || "dark");

  document.getElementById("btnToggleTheme").addEventListener("click", () => {
    const next = document.documentElement.dataset.theme === "light" ? "dark" : "light";
    applyTheme(next);
    jpost("/api/local/config", { theme: next });
  });

  function toggleSidebar() {
    const collapsed = shellEl.classList.toggle("is-collapsed");
    localStorage.setItem("knowme_rail_collapsed", collapsed ? "1" : "0");
  }
  document.getElementById("btnToggleRail").addEventListener("click", toggleSidebar);

  // ── Navigation, DawnUI Worm-Stretch Pill & Choreographed Transitions ─────
  function updateRailPill(idx, prevIdx = idx) {
    const menu = document.getElementById("railMenu");
    const pill = document.getElementById("railActivePill");
    if (window.DawnUI && menu && pill) {
      window.DawnUI.updateRailWorm(menu, pill, idx, prevIdx);
    } else if (pill) {
      pill.style.transform = `translateY(${idx * 42}px)`;
    }
  }

  function switchTab(tab) {
    const targetPane = document.getElementById(`view-${tab}`);
    if (!targetPane) return;
    const oldIdx = Math.max(0, TAB_ORDER.indexOf(state.tab));
    const newIdx = Math.max(0, TAB_ORDER.indexOf(tab));
    state.tab = tab;

    updateRailPill(newIdx, oldIdx);
    document.querySelectorAll(".nav-item").forEach((b) => b.classList.toggle("is-active", b.dataset.tab === tab));
    document.querySelectorAll(".view-pane").forEach((p) => {
      p.classList.remove("is-active", "dir-up");
    });
    if (newIdx < oldIdx) targetPane.classList.add("dir-up");
    void targetPane.offsetWidth; // Reflow to trigger spring transition cleanly
    targetPane.classList.add("is-active");
    document.getElementById("mainViewport").scrollTop = 0;

    if (tab === "screen") renderScreenDeepView();
    if (tab === "map") renderMapCockpit();
    if (tab === "health") renderHealthView();
    if (tab === "journal") loadJournalStudio();
    if (tab === "settings") loadSettingsView();
  }

  document.querySelectorAll(".nav-item").forEach((btn) => {
    btn.addEventListener("click", () => switchTab(btn.dataset.tab));
  });
  document.querySelectorAll("[data-jump]").forEach((btn) => {
    btn.addEventListener("click", () => switchTab(btn.dataset.jump));
  });

  function shiftDate(delta) {
    state.dateRollDir = delta >= 0 ? 1 : -1;
    const dt = new Date(state.date + "T12:00:00");
    dt.setDate(dt.getDate() + delta);
    state.date = dt.toISOString().slice(0, 10);
    datePicker.value = state.date;
    state.openHours.clear();
    refreshAllData();
  }

  document.getElementById("btnPrevDay").addEventListener("click", () => shiftDate(-1));
  document.getElementById("btnNextDay").addEventListener("click", () => shiftDate(1));
  document.getElementById("btnYesterday")?.addEventListener("click", () => {
    const dt = new Date();
    dt.setDate(dt.getDate() - 1);
    const nextD = `${dt.getFullYear()}-${String(dt.getMonth() + 1).padStart(2, "0")}-${String(dt.getDate()).padStart(2, "0")}`;
    state.dateRollDir = nextD >= state.date ? 1 : -1;
    state.date = nextD;
    datePicker.value = state.date;
    state.openHours.clear();
    refreshAllData();
  });
  document.getElementById("btnToday").addEventListener("click", () => {
    const nextD = todayStr();
    state.dateRollDir = nextD >= state.date ? 1 : -1;
    state.date = nextD;
    datePicker.value = state.date;
    refreshAllData();
  });
  datePicker.addEventListener("change", () => {
    if (datePicker.value) {
      state.dateRollDir = datePicker.value >= state.date ? 1 : -1;
      state.date = datePicker.value;
      state.openHours.clear();
      refreshAllData();
    }
  });

  document.addEventListener("keydown", (e) => {
    if (e.ctrlKey && e.key.toLowerCase() === "k") {
      e.preventDefault();
      toggleCmdPalette();
    } else if (e.key === "Escape" && !document.getElementById("cmdPaletteOverlay").hidden) {
      e.preventDefault();
      closeCmdPalette();
    } else if (e.ctrlKey && e.key.toLowerCase() === "b") {
      e.preventDefault();
      toggleSidebar();
    } else if (e.altKey && e.key === "ArrowLeft") {
      e.preventDefault();
      shiftDate(-1);
    } else if (e.altKey && e.key === "ArrowRight") {
      e.preventDefault();
      shiftDate(1);
    } else if (e.altKey && e.key >= "1" && e.key <= "6") {
      e.preventDefault();
      switchTab(TAB_ORDER[Number(e.key) - 1]);
    } else if (e.ctrlKey && e.key.toLowerCase() === "s" && state.tab === "journal") {
      e.preventDefault();
      saveJournalNow();
    }
  });

  document.getElementById("btnQuickPause").addEventListener("click", async () => {
    const paused = !!(state.localState && state.localState.paused);
    await jpost("/api/local/pause", { minutes: paused ? 0 : 30 });
    toast(paused ? "已恢复电脑专注记录" : "已暂停记录 30 分钟");
    tickLiveState();
  });

  document.getElementById("btnSyncAll").addEventListener("click", async () => {
    toast("正在同步本机队列并请求中枢精算…");
    await jpost("/api/local/sync");
    try {
      await jpost(`/api/remote/recompute/${state.date}`);
    } catch (_e) {}
    setTimeout(refreshAllData, 500);
  });

  // ── Live 1.5s Topbar & Local Focus Tick (Flicker-Free) ───────────────────
  async function tickLiveState() {
    try {
      const st = await jget("/api/local/state");
      state.localState = st;
      syncMaxButtonIcon(!!st.is_maximized);

      if (st.pending_nav) {
        if (st.pending_nav.date) {
          state.date = st.pending_nav.date;
          datePicker.value = state.date;
        }
        if (st.pending_nav.tab) switchTab(st.pending_nav.tab);
        if (st.pending_nav.toast) toast(st.pending_nav.toast);
        refreshAllData();
      }

      const pDot = document.getElementById("topPulseDot");
      const btnPause = document.getElementById("btnQuickPause");
      if (st.paused) {
        pDot.className = "pulse-dot is-paused";
        const rm = Math.max(1, Math.ceil((st.paused_rem_s || 0) / 60));
        document.getElementById("topCurApp").textContent = `已暂停 (${rm}m)`;
        document.getElementById("topCurTimer").textContent = "";
        btnPause.textContent = "恢复";
        document.getElementById("dotPc").className = "mesh-dot is-warn";
        document.getElementById("meshPcVal").textContent = "暂停";
      } else {
        pDot.className = "pulse-dot is-live";
        btnPause.textContent = "暂停";
        document.getElementById("dotPc").className = "mesh-dot is-ok";
        document.getElementById("meshPcVal").textContent = st.queue_depth > 0 ? `待传 ${st.queue_depth}` : "采集中";
        if (st.cur_app) {
          const icoSrc = st.cur_app.fav_icon || iconUrl(st.cur_app.exe, st.cur_app.app_name);
          const topIco = document.getElementById("topCurIcon");
          if (topIco.getAttribute("src") !== icoSrc) topIco.src = icoSrc;
          document.getElementById("topCurApp").textContent = st.cur_app.url_domain
            ? `${st.cur_app.url_domain}`
            : st.cur_app.app_name;
          document.getElementById("topCurTimer").textContent = fmtClockSec(st.cur_app.cur_dur_ms);
        } else {
          document.getElementById("topCurApp").textContent = st.state_label || "静置等待中";
          document.getElementById("topCurTimer").textContent = "";
        }
      }

      // Circular SVG idle countdown ring (circumference 56.55)
      const ratio = st.paused ? 1 : Math.min(1, (st.idle_s || 0) / (st.idle_cutoff_s || 300));
      document.getElementById("topIdleCircle").setAttribute("stroke-dashoffset", (ratio * 56.55).toFixed(2));

      if (st.browser_ext) {
        const extBadge = document.getElementById("browserExtBadge");
        if (extBadge) {
          if (st.browser_ext.connected) {
            extBadge.textContent = `已连接 · ${st.browser_ext.browser || "浏览器"}${st.browser_ext.audible ? " (音视频播放中)" : ""}`;
          } else {
            extBadge.textContent = "待加载扩展 (当前标题兜底)";
          }
        }
      }
      if (state.date === todayStr()) {
        document.getElementById("roPcFocus").textContent = fmtDurMs(st.today_total_ms);
        document.getElementById("roPcSub").textContent = `切换 ${st.switches_today || 0} 次 · 队列 ${st.queue_depth || 0} 条`;
      }
      tickPomodoro();
    } catch (_e) {}
  }

  // ── Non-Blocking Progressive Data Fetch (Zero UI Lag!) ───────────────────
  let refreshToken = 0;
  async function refreshAllData() {
    const myTok = ++refreshToken;
    const d = state.date;

    // Stage 1: Instant local SQLite fetch (< 10ms) -> renders UI immediately without waiting for network!
    const [pcDay, pcTrends] = await Promise.all([
      jget(`/api/local/pc_day?date=${encodeURIComponent(d)}`).catch(() => null),
      jget("/api/local/pc_trends?days=7").catch(() => null),
    ]);
    if (myTok !== refreshToken) return;
    if (pcDay && pcDay.ok) state.pcDay = pcDay;
    if (pcTrends && pcTrends.ok) state.pcTrends = pcTrends.days || [];

    renderOverviewReadouts();
    renderWeekTrendMini();
    renderScrubberTimeline();
    renderHourlyAccordion();
    renderOverviewSidePanels();
    if (state.tab === "screen") renderScreenDeepView();

    // Stage 2: Asynchronous background remote SER7 Private Core fetch
    const [remDay, remStat] = await Promise.all([
      jget(`/api/remote/day/${encodeURIComponent(d)}`).catch(() => null),
      jget("/api/remote/status").catch(() => null),
    ]);
    if (myTok !== refreshToken) return;
    state.remoteDay = (remDay && remDay.ok) ? remDay : null;
    state.remoteStatus = (remStat && remStat.ok) ? remStat : null;

    renderMeshStatus();
    renderOverviewReadouts();
    renderScrubberTimeline();
    renderHourlyAccordion();
    renderOverviewSidePanels();

    if (state.tab === "screen") renderScreenDeepView();
    if (state.tab === "map") renderMapCockpit();
    if (state.tab === "health") renderHealthView();
  }

  function renderMeshStatus() {
    const st = state.remoteStatus;
    const dotHub = document.getElementById("dotHub");
    const valHub = document.getElementById("meshHubVal");
    const dotPhone = document.getElementById("dotPhone");
    const valPhone = document.getElementById("meshPhoneVal");
    const dotWatch = document.getElementById("dotWatch");
    const valWatch = document.getElementById("meshWatchVal");

    if (!st) {
      dotHub.className = "mesh-dot is-warn";
      valHub.textContent = "本地离线模式";
      dotPhone.className = "mesh-dot";
      valPhone.textContent = "--";
      dotWatch.className = "mesh-dot";
      valWatch.textContent = "--";
      return;
    }

    dotHub.className = "mesh-dot is-ok";
    valHub.textContent = `${st.total_events || 0} 事件`;

    const phoneSrc = (st.sources || []).find((s) => s.source_id.includes("android") || s.source_id.includes("phone") || s.source_id.includes("xiaomi"));
    if (phoneSrc) {
      dotPhone.className = "mesh-dot is-ok";
      valPhone.textContent = fmtHm(phoneSrc.last_occurred_ms);
    } else {
      dotPhone.className = "mesh-dot";
      valPhone.textContent = "暂无上报";
    }

    if (st.mihealth && st.mihealth.configured) {
      dotWatch.className = "mesh-dot is-ok";
      valWatch.textContent = "已绑定";
    } else {
      dotWatch.className = "mesh-dot is-warn";
      valWatch.textContent = "待扫码";
    }
  }

  function setRollMetric(id, text) {
    const el = document.getElementById(id);
    if (!el) return;
    if (window.DawnUI) window.DawnUI.rollText(el, text, state.dateRollDir);
    else el.textContent = text;
  }

  function renderOverviewReadouts() {
    const pcMs = state.pcDay ? state.pcDay.total_ms : 0;
    const pcSw = state.pcDay ? state.pcDay.switches : 0;
    setRollMetric("roPcFocus", fmtDurMs(pcMs));
    document.getElementById("roPcSub").textContent = `窗口切换 ${pcSw} 次 · 本机实测`;

    const rd = state.remoteDay;
    if (!rd) {
      setRollMetric("roScreenUnion", fmtDurMs(pcMs));
      document.getElementById("roScreenSub").textContent = `本机 ${fmtDurMs(pcMs)} · 中枢未连接`;
      setRollMetric("roSpatial", "-- km");
      document.getElementById("roSpatialSub").textContent = "连接 SER7 中枢后显示足迹";
      setRollMetric("roSleep", "--");
      document.getElementById("roSleepSub").textContent = "连接中枢后显示睡眠分期";
      setRollMetric("roHealth", "--");
      document.getElementById("roHealthSub").textContent = "连接中枢后显示手环体征";
      return;
    }

    const t = rd.totals || {};
    const hs = rd.health_summary || {};
    const effectivePcMs = Math.max(pcMs, t.pc_active_ms || 0);
    const unionMs = Math.max(t.combined_screen_union_ms || 0, effectivePcMs);

    setRollMetric("roScreenUnion", fmtDurMs(unionMs));
    document.getElementById("roScreenSub").textContent = `手机 ${fmtDurMs(t.phone_active_ms)} · 电脑 ${fmtDurMs(effectivePcMs)}`;

    setRollMetric("roSpatial", `${((t.trip_distance_m || 0) / 1000).toFixed(2)} km`);
    document.getElementById("roSpatialSub").textContent = `${t.stays_count || 0} 处停留 · ${t.valid_location_points || 0} 个定位点`;

    const sleeps = rd.sleep || [];
    const totalSleepMin = sleeps.reduce((a, s) => a + (s.total_min || 0), 0);
    const mainSleep = sleeps.find((s) => !s.is_nap) || sleeps[0];
    if (totalSleepMin > 0 && mainSleep) {
      const napMin = sleeps.filter((s) => s.is_nap).reduce((a, s) => a + (s.total_min || 0), 0);
      setRollMetric("roSleep", fmtDurMs(totalSleepMin * 60000));
      document.getElementById("roSleepSub").textContent =
        `深 ${mainSleep.deep_min || 0}m · 浅 ${mainSleep.light_min || 0}m · REM ${mainSleep.rem_min || 0}m${napMin ? ` · 憩 ${napMin}m` : ""}`;
    } else {
      setRollMetric("roSleep", "暂无记录");
      document.getElementById("roSleepSub").textContent = "当日无睡眠分期数据";
    }

    setRollMetric("roHealth", hs.steps != null ? `${hs.steps.toLocaleString()} 步` : "-- 步");
    document.getElementById("roHealthSub").textContent =
      `心率 ${hs.hr_latest ?? hs.hr_avg ?? "--"} · 压力 ${hs.stress_latest ?? hs.stress_avg ?? "--"} · 血氧 ${hs.spo2_latest ?? hs.spo2_avg ?? "--"}%`;
  }

  // ── 24-Hour Multi-Track Interactive Laser Time-Scrubber ──────────────────
  let scrubberModel = { dStart: 0, wStart: 0, wSpan: 86400000, tracks: [], hrSeries: [], stressSeries: [] };

  document.querySelectorAll("#tlScopeTabs .seg-btn").forEach((btn) => {
    btn.addEventListener("click", () => {
      document.querySelectorAll("#tlScopeTabs .seg-btn").forEach((b) => b.classList.remove("is-on"));
      btn.classList.add("is-on");
      state.tlRange = btn.dataset.range.split(",").map(Number);
      renderScrubberTimeline();
    });
  });

  function getMergedPcTimeline() {
    const localTl = (state.pcDay && state.pcDay.timeline) ? state.pcDay.timeline : [];
    const remTl = (state.remoteDay && state.remoteDay.screen_usage && state.remoteDay.screen_usage.pc_timeline)
      ? state.remoteDay.screen_usage.pc_timeline
      : [];
    return localTl.length >= remTl.length ? localTl : remTl;
  }

  function renderScrubberTimeline() {
    const d0 = new Date(state.date + "T00:00:00").getTime();
    const [hStart, hEnd] = state.tlRange;
    const wStart = d0 + hStart * 3600000;
    const wEnd = d0 + hEnd * 3600000;
    const wSpan = Math.max(3600000, wEnd - wStart);

    const rd = state.remoteDay || {};
    const pcTl = getMergedPcTimeline();
    const phoneTl = (rd.screen_usage && rd.screen_usage.phone_timeline) || [];
    const spatial = rd.spatial_segments || [];
    const sleeps = rd.sleep || [];
    const workouts = rd.workouts || [];

    const tracks = [
      {
        key: "sleep",
        label: "睡眠分期",
        jump: "health",
        items: sleeps.map((s) => ({
          s: s.bed_ms,
          e: s.wake_ms,
          cls: s.is_nap ? "c-sleep-rem" : "c-sleep",
          text: `${s.is_nap ? "午间小憩" : "夜间主睡"} (${fmtDurMs((s.total_min || 0) * 60000)})`,
        })),
      },
      {
        key: "spatial",
        label: "空间足迹",
        jump: "map",
        items: spatial.map((seg) => ({
          s: seg.start_ms,
          e: seg.end_ms,
          cls: seg.seg_type === "trip" ? "c-trip" : (seg.seg_type === "gap" ? "c-gap" : "c-stay"),
          text: seg.seg_type === "trip"
            ? `移动 ${((seg.distance_m || 0) / 1000).toFixed(2)}km`
            : (seg.place_name || seg.gap_reason || "停留"),
        })),
      },
      {
        key: "pc",
        label: "电脑专注",
        jump: "screen",
        items: pcTl.map((u) => ({
          s: u.start_ms,
          e: u.end_ms,
          cls: "c-pc",
          text: u.win_title ? `${u.app_name} · ${u.win_title}` : u.app_name,
        })),
      },
      {
        key: "phone",
        label: "手机屏幕",
        jump: "screen",
        items: phoneTl.map((u) => ({
          s: u.start_ms,
          e: u.end_ms,
          cls: "c-phone",
          text: `${u.app_name} (${fmtDurMs(u.duration_ms)})`,
        })),
      },
      {
        key: "sport",
        label: "运动锻炼",
        jump: "health",
        items: workouts.map((w) => ({
          s: w.start_ms,
          e: w.end_ms,
          cls: "c-sport",
          text: `${w.sport_name} · ${Math.round(w.calories_kcal || 0)} kcal`,
        })),
      },
    ];

    scrubberModel = {
      dStart: d0,
      wStart,
      wSpan,
      tracks,
      hrSeries: (rd.health_summary && rd.health_summary.hr_series) || [],
      stressSeries: (rd.health_summary && rd.health_summary.stress_series) || [],
    };

    const pct = (ms) => ((ms - wStart) / wSpan) * 100;

    document.getElementById("scrubberTracks").innerHTML = tracks.map((tr) => {
      const blocks = tr.items
        .filter((it) => it.e > wStart && it.s < wEnd)
        .map((it) => {
          const l = Math.max(0, pct(it.s));
          const r = Math.min(100, pct(it.e));
          const w = Math.max(0.32, r - l);
          return `<div class="t-block ${it.cls}" data-jump="${tr.jump}" style="left:${l.toFixed(2)}%;width:${w.toFixed(2)}%"></div>`;
        })
        .join("");
      return `<div class="t-row"><div class="t-label">${tr.label}</div><div class="t-lane">${blocks}</div></div>`;
    }).join("");

    // Render precision vernier ticks + axis labels
    const axisEl = document.getElementById("scrubberAxis");
    let vernierEl = document.getElementById("scrubberVernier");
    if (!vernierEl && axisEl) {
      vernierEl = document.createElement("div");
      vernierEl.id = "scrubberVernier";
      vernierEl.className = "scrubber-vernier";
      axisEl.parentNode.insertBefore(vernierEl, axisEl);
    }
    if (vernierEl) {
      const spanHrs = hEnd - hStart;
      const vTicks = [];
      const subSteps = spanHrs * 2;
      for (let i = 0; i <= subSteps; i++) {
        vTicks.push(`<i class="${i % 2 === 0 ? "is-hr" : ""}"></i>`);
      }
      vernierEl.innerHTML = vTicks.join("");
    }
    const ticks = [];
    const step = (hEnd - hStart) <= 8 ? 1 : 4;
    for (let h = hStart; h <= hEnd; h += step) {
      ticks.push(`<span>${String(h).padStart(2, "0")}:00</span>`);
    }
    document.getElementById("scrubberAxis").innerHTML = ticks.join("");

    document.querySelectorAll("#scrubberTracks .t-block").forEach((el) => {
      el.addEventListener("click", () => switchTab(el.dataset.jump));
    });
  }

  (function bindScrubberLaser() {
    const stage = document.getElementById("scrubberStage");
    const laser = document.getElementById("scrubberLaser");
    const hud = document.getElementById("scrubberHud");
    const LABEL_OFFSET = 80;
    const laserSp = window.DawnUI ? new window.DawnUI.Spring(LABEL_OFFSET, 0.14, 0.88) : null;
    let activeHover = false;

    stage.addEventListener("mousemove", (e) => {
      const rect = stage.getBoundingClientRect();
      const laneW = rect.width - LABEL_OFFSET;
      const relX = e.clientX - rect.left - LABEL_OFFSET;
      if (relX < 0 || relX > laneW || laneW <= 10) {
        activeHover = false;
        laser.hidden = true;
        hud.hidden = true;
        return;
      }
      const ratio = relX / laneW;
      const hoverMs = scrubberModel.wStart + ratio * scrubberModel.wSpan;
      const pxLeft = LABEL_OFFSET + relX;

      if (!activeHover && laserSp) laserSp.jump(pxLeft);
      activeHover = true;
      laser.hidden = false;
      hud.hidden = false;

      if (laserSp && window.DawnUI) {
        laserSp.to(pxLeft);
        window.DawnUI.addFrameTask((dt) => {
          if (!activeHover) return false;
          const x = laserSp.step(dt);
          laser.style.left = `${x.toFixed(2)}px`;
          const clampedHudX = Math.max(150, Math.min(rect.width - 150, x));
          hud.style.left = `${clampedHudX.toFixed(2)}px`;
          return !laserSp.rest;
        });
      } else {
        laser.style.left = `${pxLeft}px`;
        const clampedHudX = Math.max(150, Math.min(rect.width - 150, pxLeft));
        hud.style.left = `${clampedHudX}px`;
      }

      const lines = [];
      scrubberModel.tracks.forEach((tr) => {
        const hit = tr.items.find((it) => hoverMs >= it.s && hoverMs <= it.e);
        if (hit) {
          lines.push(`<div class="sh-line"><b>${tr.label}：</b>${esc(hit.text)}</div>`);
        }
      });

      // Nearest heart-rate sample within 15 minutes
      let nearestHr = null;
      let minDiff = 15 * 60000;
      for (const pt of scrubberModel.hrSeries) {
        const df = Math.abs(pt[0] - hoverMs);
        if (df < minDiff) {
          minDiff = df;
          nearestHr = pt[1];
        }
      }
      if (nearestHr != null) {
        lines.push(`<div class="sh-line"><b>实时体征：</b>心率 ${nearestHr} bpm</div>`);
      }

      if (!lines.length) {
        lines.push(`<div class="sh-line" style="color:var(--fg-muted)">该时刻无活跃记录切片</div>`);
      }

      hud.innerHTML = `<div class="sh-time">${fmtHm(hoverMs)} 时刻切片</div>${lines.join("")}`;
    });

    stage.addEventListener("mouseleave", () => {
      activeHover = false;
      laser.hidden = true;
      hud.hidden = true;
    });
  })();

  // ── Beayy-Style Hourly Accordion Stream ──────────────────────────────────
  document.querySelectorAll("#hourlyFilterTabs .seg-btn").forEach((btn) => {
    btn.addEventListener("click", () => {
      document.querySelectorAll("#hourlyFilterTabs .seg-btn").forEach((b) => b.classList.remove("is-on"));
      btn.classList.add("is-on");
      state.hourlyFilter = btn.dataset.hf;
      renderHourlyAccordion();
    });
  });

  function renderHourlyAccordion() {
    const d0 = new Date(state.date + "T00:00:00").getTime();
    const buckets = Array.from({ length: 24 }, (_, h) => ({
      hour: h,
      pcMs: 0,
      phoneMs: 0,
      places: new Set(),
      events: [],
    }));

    const addSpan = (kind, sMs, eMs, title, durTxt, badgeCls) => {
      if (state.hourlyFilter !== "all" && state.hourlyFilter !== kind) return;
      const h = Math.max(0, Math.min(23, Math.floor((sMs - d0) / 3600000)));
      const b = buckets[h];
      const dur = Math.max(0, eMs - sMs);
      if (kind === "pc") b.pcMs += dur;
      if (kind === "phone") b.phoneMs += dur;
      if (kind === "spatial") b.places.add(title);
      b.events.push({ sMs, title, durTxt, badgeCls });
    };

    getMergedPcTimeline().forEach((u) => {
      const lbl = u.win_title ? `${u.app_name} — ${u.win_title}` : u.app_name;
      addSpan("pc", u.start_ms, u.end_ms, lbl, fmtDurMs(u.duration_ms), "tag-pc");
    });

    const rd = state.remoteDay || {};
    ((rd.screen_usage && rd.screen_usage.phone_timeline) || []).forEach((u) => {
      addSpan("phone", u.start_ms, u.end_ms, `手机 · ${u.app_name}`, fmtDurMs(u.duration_ms), "tag-phone");
    });

    (rd.spatial_segments || []).forEach((seg) => {
      if (seg.seg_type === "gap") return;
      const title = seg.seg_type === "trip"
        ? `出行 (${((seg.distance_m || 0) / 1000).toFixed(2)} km)`
        : (seg.place_name || "停留点");
      addSpan("spatial", seg.start_ms, seg.end_ms, title, fmtDurSec(seg.duration_s), seg.seg_type === "trip" ? "tag-trip" : "tag-stay");
    });

    const activeBuckets = buckets.filter((b) => b.events.length > 0).reverse();
    const box = document.getElementById("hourlyStream");
    if (!activeBuckets.length) {
      box.innerHTML = `<div class="help-copy" style="padding:12px 4px">当日该分类暂无分时事件流水</div>`;
      return;
    }

    if (state.openHours.size === 0 && activeBuckets.length > 0) {
      state.openHours.add(activeBuckets[0].hour);
    }

    box.innerHTML = activeBuckets.map((b) => {
      b.events.sort((a, c) => a.sMs - c.sMs);
      const isOpen = state.openHours.has(b.hour);
      const topSummaries = [...new Set(b.events.map((e) => e.title.split(" — ")[0]))].slice(0, 4).join(" · ");
      const tags = [];
      if (b.places.size) tags.push(`<span class="mini-tag tag-stay">${esc([...b.places][0])}</span>`);
      if (b.pcMs > 0) tags.push(`<span class="mini-tag tag-pc">电脑 ${fmtDurMs(b.pcMs)}</span>`);
      if (b.phoneMs > 0) tags.push(`<span class="mini-tag tag-phone">手机 ${fmtDurMs(b.phoneMs)}</span>`);

      const details = b.events.slice(0, 18).map((ev) => `
        <div class="hour-detail-row">
          <span class="mono" style="font-size:11.5px;color:var(--fg-muted)">${fmtHm(ev.sMs)}</span>
          <span class="hour-detail-title">${esc(ev.title)}</span>
          <span class="mini-tag ${ev.badgeCls}">${esc(ev.durTxt)}</span>
        </div>`).join("");

      return `
        <div class="hour-group">
          <button class="hour-summary-btn" data-hr="${b.hour}" aria-expanded="${isOpen}">
            <span class="hour-stamp">${String(b.hour).padStart(2, "0")}:00</span>
            <span class="hour-headline">${esc(topSummaries)}</span>
            <span class="hour-badges">${tags.join("")}</span>
          </button>
          <div class="hour-drawer" ${isOpen ? "" : "hidden"}>${details}</div>
        </div>`;
    }).join("");

    box.querySelectorAll(".hour-summary-btn").forEach((btn) => {
      btn.addEventListener("click", () => {
        const hr = Number(btn.dataset.hr);
        if (state.openHours.has(hr)) state.openHours.delete(hr);
        else state.openHours.add(hr);
        renderHourlyAccordion();
      });
    });
  }

  function renderOverviewSidePanels() {
    const apps = (state.pcDay && state.pcDay.apps) ? state.pcDay.apps : [];
    const pcBox = document.getElementById("ovPcTopList");
    if (!apps.length) {
      pcBox.innerHTML = `<div class="help-copy">正在监听电脑前台窗口，专注几秒后自动生成排行</div>`;
    } else {
      const maxMs = Math.max(1, apps[0].duration_ms);
      pcBox.innerHTML = apps.slice(0, 7).map((a, idx) => {
        const w = Math.max(3, Math.round((a.duration_ms / maxMs) * 100));
        return `
          <div class="app-row-btn" data-jump-app="${esc(a.exe)}">
            <img src="${iconUrl(a.exe, a.app_name)}" alt="" class="app-ico" />
            <div class="app-main">
              <div class="app-top-line">
                <span class="app-name">${esc(a.app_name)}</span>
                <span class="app-dur">${fmtDurMs(a.duration_ms)}</span>
              </div>
              <div class="bar-track"><div class="bar-fill ${idx === 0 ? "is-top1" : ""}" style="width:${w}%"></div></div>
            </div>
          </div>`;
      }).join("");
      pcBox.querySelectorAll("[data-jump-app]").forEach((row) => {
        row.addEventListener("click", () => {
          state.openApps.add(row.dataset.jumpApp);
          switchTab("screen");
        });
      });
    }

    const stays = ((state.remoteDay && state.remoteDay.spatial_segments) || []).filter((s) => s.seg_type === "stay" || s.seg_type === "brief_stop");
    const stayBox = document.getElementById("ovStayQuickList");
    if (!stays.length) {
      stayBox.innerHTML = `<div class="help-copy">当日暂无已聚类的空间停留记录</div>`;
    } else {
      stayBox.innerHTML = stays.slice(0, 5).map((s) => `
        <div class="spatial-row">
          <div class="sp-top">
            <span>${fmtHm(s.start_ms)} – ${fmtHm(s.end_ms)}</span>
            <span class="mini-tag tag-stay">${fmtDurSec(s.duration_s)}</span>
          </div>
          <div class="sp-place">${esc(s.place_name || "未知停留点")}</div>
          ${s.address ? `<div class="sp-addr">${esc(s.address)}</div>` : ""}
        </div>`).join("");
    }
  }

  // ── VIEW 2: SCREEN DEEP-DIVE (24H RHYTHM SVG + WINDOW DRILL-DOWN) ────────
  document.querySelectorAll("#screenDeviceTabs .seg-btn").forEach((btn) => {
    btn.addEventListener("click", () => {
      document.querySelectorAll("#screenDeviceTabs .seg-btn").forEach((b) => b.classList.remove("is-on"));
      btn.classList.add("is-on");
      state.screenDev = btn.dataset.sdev;
      renderScreenDeepView();
    });
  });

  function renderScreenDeepView() {
    const isWebMode = state.screenDev === "web";
    const hrs = isWebMode
      ? ((state.pcDay && state.pcDay.web_hourly_mins) ? state.pcDay.web_hourly_mins : new Array(24).fill(0))
      : ((state.pcDay && state.pcDay.hourly_mins) ? state.pcDay.hourly_mins : new Array(24).fill(0));
    const chartWrap = document.getElementById("hourlyRhythmChart");
    const W = 900, H = 128, padB = 22;
    const colW = W / 24;

    const noteEl = document.getElementById("screenSummaryNote");
    if (noteEl) {
      if (isWebMode) {
        const webTot = (state.pcDay && state.pcDay.web_total_ms) || 0;
        const siteCnt = ((state.pcDay && state.pcDay.websites) || []).length;
        noteEl.textContent = `今日网页浏览累计 ${fmtDurMs(webTot)} · 共识别 ${siteCnt} 个站点（点击任意站点可展开具体网页明细）`;
      } else {
        noteEl.textContent = "统计本机每小时有效键鼠在场分钟数（锁屏与满 5 分钟静置自动剔除，看视频出声智能防截断）";
      }
    }

    const barsSvg = hrs.map((mins, h) => {
      const clamped = Math.min(60, mins);
      const bh = Math.max(2, (clamped / 60) * (H - padB - 14));
      const x = h * colW + 6;
      const y = H - padB - bh;
      const fill = clamped >= 40 ? "var(--emerald)" : (clamped > 0 ? "var(--cyan)" : "var(--border-subtle)");
      return `
        <g>
          <title>${String(h).padStart(2, "0")}:00 — 活跃 ${mins} 分钟</title>
          <rect x="${x.toFixed(1)}" y="${y.toFixed(1)}" width="${(colW - 12).toFixed(1)}" height="${bh.toFixed(1)}" rx="4" fill="${fill}" opacity="${clamped > 0 ? 0.9 : 0.35}" />
          ${mins >= 5 ? `<text x="${(h * colW + colW / 2).toFixed(1)}" y="${(y - 4).toFixed(1)}" text-anchor="middle" fill="var(--fg-secondary)" font-size="10">${Math.round(mins)}m</text>` : ""}
          <text x="${(h * colW + colW / 2).toFixed(1)}" y="${H - 5}" text-anchor="middle" fill="var(--fg-muted)" font-size="10.5">${String(h).padStart(2, "0")}</text>
        </g>`;
    }).join("");
    chartWrap.innerHTML = `<svg class="rhythm-svg" viewBox="0 0 ${W} ${H}" preserveAspectRatio="none">${barsSvg}</svg>`;

    const listBox = document.getElementById("screenDeepList");

    if (isWebMode) {
      const sites = (state.pcDay && state.pcDay.websites) || [];
      if (!sites.length) {
        listBox.innerHTML = `
          <div class="help-copy" style="display:flex;align-items:center;justify-content:space-between;gap:12px;flex-wrap:wrap">
            <span>当日暂无已识别的浏览器网页记录（在 Chrome / Edge 浏览网页后自动按站点聚合；加载内置扩展可获得 100% 精确网址与网站图标）。</span>
            <button type="button" class="btn-primary btn-sm" id="btnQuickOpenExtFromScreen">一键打开浏览器扩展目录</button>
          </div>`;
        document.getElementById("btnQuickOpenExtFromScreen")?.addEventListener("click", async () => {
          await jpost("/api/local/open_path", { target: "browser_ext_dir" });
          toast("已打开扩展文件夹并将路径复制到剪贴板");
        });
        return;
      }

      const webTotalMs = Math.max(1, sites.reduce((acc, s) => acc + s.duration_ms, 0));
      const webMaxMs = Math.max(1, sites[0].duration_ms);

      listBox.innerHTML = sites.map((s, idx) => {
        const pctMax = Math.max(2, Math.round((s.duration_ms / webMaxMs) * 100));
        const share = Math.round((s.duration_ms / webTotalMs) * 100);
        const isOpen = state.openDomains.has(s.domain);
        const fallbackIco = iconUrl("", s.domain);
        const favSrc = s.fav_icon ? esc(s.fav_icon) : fallbackIco;

        let drawerHtml = "";
        if (isOpen) {
          const pageRows = (s.pages || []).map((p) => `
            <div class="sub-title-row">
              <div style="min-width:0;flex:1;padding-right:10px">
                <div class="sub-win-name">${esc(p.title)}</div>
                ${p.url ? `<div class="mono" style="font-size:12px;color:var(--fg-muted);overflow:hidden;text-overflow:ellipsis;white-space:nowrap">${esc(p.url)}</div>` : ""}
              </div>
              <span class="app-dur">${fmtDurMs(p.duration_ms)}</span>
            </div>`).join("") || `<div class="help-copy">暂无具体网页条目</div>`;

          drawerHtml = `
            <div class="app-sub-drawer">
              ${pageRows}
              <div class="sub-drawer-foot">
                <span class="help-copy" style="margin:0">来源浏览器：${esc((s.browsers || []).join(" / ") || "浏览器")}</span>
                <button class="btn-danger-soft btn-sm" data-ban-domain="${esc(s.domain)}">屏蔽该网站域名</button>
              </div>
            </div>`;
        }

        return `
          <div class="app-item">
            <button class="app-row-btn" data-toggle-domain="${esc(s.domain)}">
              <img src="${favSrc}" data-fb="${fallbackIco}" alt="" class="app-ico" />
              <div class="app-main">
                <div class="app-top-line">
                  <span class="app-name">
                    ${esc(s.domain)}
                    <span class="app-meta-sub">${(s.pages || []).length} 个网页 · 访问 ${s.visits_count || 1} 次 · 占比 ${share}%</span>
                  </span>
                  <span class="app-dur">${fmtDurMs(s.duration_ms)}</span>
                </div>
                <div class="bar-track">
                  <div class="bar-fill ${idx === 0 ? "is-top1" : ""}" style="width:${pctMax}%"></div>
                </div>
              </div>
            </button>
            ${drawerHtml}
          </div>`;
      }).join("");

      listBox.querySelectorAll("img[data-fb]").forEach((img) => {
        img.addEventListener("error", () => {
          if (img.src !== img.dataset.fb) img.src = img.dataset.fb;
        }, { once: true });
      });

      listBox.querySelectorAll("[data-toggle-domain]").forEach((btn) => {
        btn.addEventListener("click", () => {
          const dom = btn.dataset.toggleDomain;
          if (state.openDomains.has(dom)) state.openDomains.delete(dom);
          else state.openDomains.add(dom);
          renderScreenDeepView();
        });
      });

      listBox.querySelectorAll("[data-ban-domain]").forEach((btn) => {
        btn.addEventListener("click", async (e) => {
          e.stopPropagation();
          const dom = btn.dataset.banDomain;
          await jpost("/api/local/blacklist_domain_add", { domain: dom });
          toast(`已将 ${dom} 加入隐私屏蔽域名，今后访问不再记录`);
        });
      });
      return;
    }

    const pcApps = ((state.pcDay && state.pcDay.apps) || []).map((a) => ({ ...a, dev: "pc" }));
    const phoneApps = ((state.remoteDay && state.remoteDay.screen_usage && state.remoteDay.screen_usage.phone_top_apps) || [])
      .map((a) => ({ exe: a.app_id, app_name: a.app_name, duration_ms: a.duration_ms, sessions_count: 0, titles: [], dev: "phone" }));

    let list = pcApps;
    if (state.screenDev === "phone") list = phoneApps;
    else if (state.screenDev === "both") list = [...pcApps, ...phoneApps].sort((a, b) => b.duration_ms - a.duration_ms);

    if (!list.length) {
      listBox.innerHTML = `<div class="help-copy">当前筛选维度下暂无应用活跃记录</div>`;
      return;
    }

    const totalMs = Math.max(1, list.reduce((acc, x) => acc + x.duration_ms, 0));
    const maxMs = Math.max(1, list[0].duration_ms);

    listBox.innerHTML = list.map((a, idx) => {
      const pctMax = Math.max(2, Math.round((a.duration_ms / maxMs) * 100));
      const share = Math.round((a.duration_ms / totalMs) * 100);
      const isPc = a.dev === "pc";
      const isOpen = isPc && state.openApps.has(a.exe);

      let drawerHtml = "";
      if (isOpen) {
        const titleRows = (a.titles || []).map((t) => `
          <div class="sub-title-row">
            <span class="sub-win-name">${esc(t.title)}</span>
            <span class="app-dur">${fmtDurMs(t.duration_ms)}</span>
          </div>`).join("") || `<div class="help-copy">暂无细分窗口标题</div>`;

        drawerHtml = `
          <div class="app-sub-drawer">
            ${titleRows}
            <div class="sub-drawer-foot">
              <span class="help-copy" style="margin:0">进程标识：${esc(a.exe)}</span>
              <button class="btn-danger-soft btn-sm" data-ban-exe="${esc(a.exe)}">加入隐私黑名单</button>
            </div>
          </div>`;
      }

      return `
        <div class="app-item">
          <button class="app-row-btn" data-toggle-exe="${isPc ? esc(a.exe) : ""}">
            <img src="${iconUrl(isPc ? a.exe : "", a.app_name)}" alt="" class="app-ico" />
            <div class="app-main">
              <div class="app-top-line">
                <span class="app-name">
                  ${esc(a.app_name)}
                  <span class="app-meta-sub">${isPc ? `切换 ${a.sessions_count || 1} 次 · 占比 ${share}%` : `Android 手机 · 占比 ${share}%`}</span>
                </span>
                <span class="app-dur">${fmtDurMs(a.duration_ms)}</span>
              </div>
              <div class="bar-track">
                <div class="bar-fill ${!isPc ? "is-phone" : (idx === 0 ? "is-top1" : "")}" style="width:${pctMax}%"></div>
              </div>
            </div>
          </button>
          ${drawerHtml}
        </div>`;
    }).join("");

    listBox.querySelectorAll("[data-toggle-exe]").forEach((btn) => {
      const exe = btn.dataset.toggleExe;
      if (!exe) return;
      btn.addEventListener("click", () => {
        if (state.openApps.has(exe)) state.openApps.delete(exe);
        else state.openApps.add(exe);
        renderScreenDeepView();
      });
    });

    listBox.querySelectorAll("[data-ban-exe]").forEach((btn) => {
      btn.addEventListener("click", async (e) => {
        e.stopPropagation();
        const exe = btn.dataset.banExe;
        await jpost("/api/local/blacklist_add", { exe });
        toast(`已将 ${exe} 加入隐私黑名单，今后不再记录`);
      });
    });
  }

  // ── VIEW 3: VECTOR AMAP & ANIMATED TRAJECTORY PLAYBACK ───────────────────
  const SRC_BADGE = {
    label: ["常去围栏", "tag-stay"],
    override: ["已校准", "tag-stay"],
    amap_wifi_poi: ["现场 Wi-Fi 认店", "tag-trip"],
    llm_judge: ["AI 常识裁判", "tag-pc"],
    amap_regeo: ["高德逆地理", "tag-phone"],
  };

  document.querySelectorAll("#mapLayerTabs .seg-btn").forEach((btn) => {
    btn.addEventListener("click", () => {
      document.querySelectorAll("#mapLayerTabs .seg-btn").forEach((b) => b.classList.remove("is-on"));
      btn.classList.add("is-on");
      state.mapView = btn.dataset.mview;
      document.getElementById("mapStatsNote").textContent =
        state.mapView === "matched" ? "高德道路纠偏贴路视图" : "手机原始定位观测视图";
      renderMapCockpit();
    });
  });

  document.getElementById("btnExportGpx").addEventListener("click", () => {
    window.open(`/api/remote/track/${encodeURIComponent(state.date)}?fmt=gpx&view=${state.mapView}`, "_blank");
  });

  async function ensureAmapLoaded() {
    if (window.AMap) return true;
    if (!state.uiConfig) {
      try {
        state.uiConfig = await jget("/api/remote/ui_config");
      } catch (_e) {
        return false;
      }
    }
    if (!state.uiConfig || !state.uiConfig.amap_js_key) return false;
    window._AMapSecurityConfig = {
      serviceHost: `${location.origin}/_AMapService`,
    };
    return new Promise((resolve) => {
      const sc = document.createElement("script");
      sc.src = `https://webapi.amap.com/maps?v=2.0&key=${encodeURIComponent(state.uiConfig.amap_js_key)}`;
      sc.onload = () => resolve(true);
      sc.onerror = () => resolve(false);
      document.head.appendChild(sc);
    });
  }

  async function renderMapCockpit() {
    renderSpatialSidebar();
    stopPlayback();

    const stage = document.getElementById("amapStage");
    const ok = await ensureAmapLoaded();
    if (!ok || !window.AMap) {
      stage.innerHTML = `<div class="help-copy">私网中枢或高德矢量组件暂不可达，连接 SER7 后自动渲染全天交互轨迹</div>`;
      return;
    }

    const isLight = document.documentElement.dataset.theme === "light";
    if (!state.mapInstance) {
      stage.innerHTML = "";
      state.mapInstance = new window.AMap.Map("amapStage", {
        zoom: 14,
        viewMode: "2D",
        mapStyle: isLight ? "amap://styles/normal" : "amap://styles/darkblue",
      });
    }
    state.mapInstance.clearMap();
    state.mapBeacon = null;
    state.trackTimelinePts = [];

    let geo = null;
    try {
      geo = await jget(`/api/remote/track/${encodeURIComponent(state.date)}?view=${state.mapView}&fmt=geojson&coord=gcj02`);
    } catch (_e) {
      return;
    }

    const overlays = [];
    let stayIdx = 0;

    (geo.features || []).forEach((f) => {
      if (f.geometry.type === "LineString") {
        const coords = f.geometry.coordinates || [];
        const line = new window.AMap.Polyline({
          path: coords,
          strokeColor: f.properties.road_matched ? "#06b6d4" : "#10b981",
          strokeWeight: 5,
          strokeOpacity: 0.92,
          showDir: true,
        });
        state.mapInstance.add(line);
        overlays.push(line);

        const sMs = f.properties.start_ms || 0;
        const eMs = f.properties.end_ms || sMs + 1000;
        coords.forEach((c, idx) => {
          const t = sMs + (coords.length > 1 ? (idx / (coords.length - 1)) * (eMs - sMs) : 0);
          state.trackTimelinePts.push({ lon: c[0], lat: c[1], ts: t });
        });
      } else if (f.geometry.type === "Point") {
        stayIdx += 1;
        const p = f.properties;
        const c = f.geometry.coordinates;
        state.trackTimelinePts.push({ lon: c[0], lat: c[1], ts: p.start_ms });
        state.trackTimelinePts.push({ lon: c[0], lat: c[1], ts: p.end_ms });

        const marker = new window.AMap.Marker({
          position: c,
          title: `${p.place_name} (${fmtDurSec(p.duration_s)})`,
          label: {
            content: `<div style="background:#0b101c;color:#f1f5fb;border:1px solid #10b981;padding:3px 8px;border-radius:7px;font-size:12px"><b>#${stayIdx} ${esc(p.place_name || "停留")}</b> · ${fmtDurSec(p.duration_s)}</div>`,
            direction: "top",
          },
        });
        state.mapInstance.add(marker);
        overlays.push(marker);
      }
    });

    state.trackTimelinePts.sort((a, b) => a.ts - b.ts);
    if (overlays.length) {
      state.mapInstance.setFitView(overlays);
    }
    if (state.trackTimelinePts.length > 0) {
      document.getElementById("playTimeLabel").textContent = fmtHm(state.trackTimelinePts[0].ts);
    }
  }

  function setPlaybackFrame(norm0to1) {
    const pts = state.trackTimelinePts;
    if (!pts.length || !state.mapInstance || !window.AMap) return;
    const clamped = Math.max(0, Math.min(1, norm0to1));
    state.playProgress = clamped;
    document.getElementById("playSlider").value = String(Math.round(clamped * 1000));

    const tMin = pts[0].ts;
    const tMax = pts[pts.length - 1].ts;
    const curTs = tMin + clamped * Math.max(1, tMax - tMin);
    document.getElementById("playTimeLabel").textContent = fmtHm(curTs);

    let p0 = pts[0], p1 = pts[pts.length - 1];
    for (let i = 0; i < pts.length - 1; i++) {
      if (curTs >= pts[i].ts && curTs <= pts[i + 1].ts) {
        p0 = pts[i];
        p1 = pts[i + 1];
        break;
      }
    }
    const segSpan = Math.max(1, p1.ts - p0.ts);
    const f = Math.max(0, Math.min(1, (curTs - p0.ts) / segSpan));
    const lon = p0.lon + (p1.lon - p0.lon) * f;
    const lat = p0.lat + (p1.lat - p0.lat) * f;

    if (!state.mapBeacon) {
      state.mapBeacon = new window.AMap.CircleMarker({
        center: [lon, lat],
        radius: 9,
        strokeColor: "#ffffff",
        strokeWeight: 2.5,
        fillColor: "#10b981",
        fillOpacity: 1,
        zIndex: 120,
      });
      state.mapInstance.add(state.mapBeacon);
    } else {
      state.mapBeacon.setCenter([lon, lat]);
    }

    // Sync highlight on right spatial stream
    document.querySelectorAll("#mapSpatialList .spatial-row").forEach((el) => {
      const s = Number(el.dataset.start || 0);
      const e = Number(el.dataset.end || 0);
      el.classList.toggle("is-playing", curTs >= s && curTs <= e);
    });
  }

  function stopPlayback() {
    state.playPlaying = false;
    if (state.playRaf) cancelAnimationFrame(state.playRaf);
    state.playRaf = null;
    document.getElementById("icoPlayTrack").innerHTML = `<polygon points="6 3 20 12 6 21 6 3" fill="currentColor"/>`;
  }

  document.getElementById("btnPlayTrack").addEventListener("click", () => {
    if (!state.trackTimelinePts.length) {
      toast("当日暂无可回放轨迹点");
      return;
    }
    if (state.playPlaying) {
      stopPlayback();
      return;
    }
    if (state.playProgress >= 0.995) state.playProgress = 0;
    state.playPlaying = true;
    state.lastFrameTs = performance.now();
    document.getElementById("icoPlayTrack").innerHTML = `<rect x="6" y="4" width="4" height="16" fill="currentColor"/><rect x="14" y="4" width="4" height="16" fill="currentColor"/>`;

    const step = (now) => {
      if (!state.playPlaying) return;
      const dt = (now - state.lastFrameTs) / 1000;
      state.lastFrameTs = now;
      // Full day finishes in 16s at 1x speed
      const next = state.playProgress + (dt / 16) * state.playSpeed;
      if (next >= 1) {
        setPlaybackFrame(1);
        stopPlayback();
        return;
      }
      setPlaybackFrame(next);
      state.playRaf = requestAnimationFrame(step);
    };
    state.playRaf = requestAnimationFrame(step);
  });

  document.getElementById("playSlider").addEventListener("input", (e) => {
    stopPlayback();
    setPlaybackFrame(Number(e.target.value) / 1000);
  });

  document.getElementById("btnPlaySpeed").addEventListener("click", (e) => {
    state.playSpeed = state.playSpeed === 1 ? 2 : (state.playSpeed === 2 ? 4 : 1);
    e.target.textContent = `${state.playSpeed}×`;
  });

  function renderSpatialSidebar() {
    const segs = (state.remoteDay && state.remoteDay.spatial_segments) || [];
    const box = document.getElementById("mapSpatialList");
    if (!segs.length) {
      box.innerHTML = `<div class="help-copy">当日暂无空间行程或停留记录</div>`;
      return;
    }

    box.innerHTML = segs.map((s, idx) => {
      const spanTxt = `${fmtHm(s.start_ms)} – ${fmtHm(s.end_ms)} · ${fmtDurSec(s.duration_s)}`;
      if (s.seg_type === "stay" || s.seg_type === "brief_stop") {
        const [bTxt, bCls] = SRC_BADGE[s.name_source] || [s.name_source || "定位", "tag-stay"];
        const cands = (s.candidates || []).slice(0, 4).map((c) =>
          `<button class="cand-pill" data-cidx="${idx}" data-cname="${esc(c.name)}">${esc(c.name)} (${c.distance_m}m)</button>`
        ).join("");
        return `
          <div class="spatial-row" data-start="${s.start_ms}" data-end="${s.end_ms}">
            <div class="sp-top">
              <span>${spanTxt}</span>
              <div style="display:flex;gap:6px;align-items:center">
                <span class="mini-tag ${bCls}">${esc(bTxt)}</span>
                <button class="link-btn" data-edit-stay="${idx}">校准</button>
              </div>
            </div>
            <div class="sp-place">${esc(s.place_name || "未知停留点")}</div>
            ${s.address ? `<div class="sp-addr">${esc(s.address)}</div>` : ""}
            ${cands ? `<div class="cand-wrap">${cands}</div>` : ""}
          </div>`;
      }
      if (s.seg_type === "trip") {
        const modeTxt = { vehicle: "驾车/乘车", bike: "骑行", walk: "步行" }[s.mode_guess] || "移动";
        return `
          <div class="spatial-row" data-start="${s.start_ms}" data-end="${s.end_ms}">
            <div class="sp-top">
              <span>${modeTxt} · ${spanTxt}</span>
              <span class="mini-tag tag-trip">${s.matched_path ? "已贴路纠偏" : "原始轨迹"}</span>
            </div>
            <div class="sp-place" style="font-size:13px">行程 ${((s.distance_m || 0) / 1000).toFixed(2)} km (${s.point_count || 0} 个采样点)</div>
          </div>`;
      }
      return `
        <div class="spatial-row" style="opacity:0.65">
          <div class="sp-top"><span>信号缺口 · ${spanTxt}</span><span>${esc(s.gap_reason || "")}</span></div>
        </div>`;
    }).join("");

    box.querySelectorAll("[data-edit-stay]").forEach((btn) => {
      btn.addEventListener("click", () => openStayEditor(Number(btn.dataset.editStay)));
    });
    box.querySelectorAll("[data-cidx]").forEach((btn) => {
      btn.addEventListener("click", () => {
        openStayEditor(Number(btn.dataset.cidx), btn.dataset.cname);
      });
    });
  }

  let stayEditOrigText = "";
  function openStayEditor(idx, prefillName) {
    const seg = ((state.remoteDay && state.remoteDay.spatial_segments) || [])[idx];
    if (!seg) return;
    state.editingStayIdx = idx;
    const drawer = document.getElementById("stayEditDrawer");
    drawer.hidden = false;
    document.getElementById("stayEditHeader").textContent = `校准 ${fmtHm(seg.start_ms)}–${fmtHm(seg.end_ms)} 停留点 (Esc 逐字倒带撤回)`;
    const inp = document.getElementById("stayEditInput");
    stayEditOrigText = seg.place_name || "";
    inp.value = prefillName || stayEditOrigText;
    inp.focus();
  }

  document.getElementById("stayEditInput")?.addEventListener("keydown", (e) => {
    if (e.key === "Enter") {
      e.preventDefault();
      document.getElementById("btnSaveStayEdit")?.click();
    } else if (e.key === "Escape") {
      e.preventDefault();
      const inp = document.getElementById("stayEditInput");
      if (window.DawnUI) {
        window.DawnUI.rewindInputTo(inp, stayEditOrigText, () => {
          document.getElementById("stayEditDrawer").hidden = true;
          toast("↺ 已撤回地点修改");
        });
      } else {
        document.getElementById("stayEditDrawer").hidden = true;
      }
    }
  });

  document.getElementById("btnCancelStayEdit").addEventListener("click", () => {
    document.getElementById("stayEditDrawer").hidden = true;
  });

  document.getElementById("btnSaveStayEdit").addEventListener("click", async () => {
    const idx = state.editingStayIdx;
    const seg = ((state.remoteDay && state.remoteDay.spatial_segments) || [])[idx];
    const newName = document.getElementById("stayEditInput").value.trim();
    if (!seg || !newName) return;

    const asGeofence = document.getElementById("stayEditGeofence").checked;
    try {
      if (asGeofence) {
        await jpost("/api/remote/places", {
          label: newName,
          category: "custom",
          lat: seg.center_lat,
          lon: seg.center_lon,
          coord_sys: "gcj02",
          radius_m: 90,
          address: seg.address || null,
        });
      } else {
        await jpost("/api/remote/overrides", {
          start_ms: seg.start_ms,
          end_ms: seg.end_ms,
          custom_name: newName,
        });
      }
      await jpost(`/api/remote/recompute/${encodeURIComponent(state.date)}`);
      document.getElementById("stayEditDrawer").hidden = true;
      toast(`已更新地点为「${newName}」`);
      refreshAllData();
    } catch (e) {
      toast("保存地点失败：" + e.message);
    }
  });

  // ── VIEW 4: SLEEP SPECTRUM, DUAL HR/STRESS SVG CURVE & 11 BIOMETRICS ─────
  document.querySelectorAll("#bioCurveTabs .seg-btn").forEach((btn) => {
    btn.addEventListener("click", () => {
      document.querySelectorAll("#bioCurveTabs .seg-btn").forEach((b) => b.classList.remove("is-on"));
      btn.classList.add("is-on");
      state.bioCurveMode = btn.dataset.curve;
      renderBioCurve();
    });
  });

  document.getElementById("btnSyncMiQuick").addEventListener("click", async () => {
    toast("正在从小米运动健康增量拉取最新体征…");
    await jpost("/api/remote/mihealth/sync?days=7");
    refreshAllData();
  });

  function renderHealthView() {
    const rd = state.remoteDay || {};
    const sleeps = rd.sleep || [];
    const sBox = document.getElementById("sleepSpectrumBox");

    if (!sleeps.length) {
      sBox.innerHTML = `<div class="help-copy">当日暂无睡眠分期记录（绑定小米运动健康后自动同步）</div>`;
    } else {
      const totalMin = Math.max(1, sleeps.reduce((a, s) => a + (s.total_min || 0), 0));
      const deepMin = sleeps.reduce((a, s) => a + (s.deep_min || 0), 0);
      const lightMin = sleeps.reduce((a, s) => a + (s.light_min || 0), 0);
      const remMin = sleeps.reduce((a, s) => a + (s.rem_min || 0), 0);
      const napMin = sleeps.filter((s) => s.is_nap).reduce((a, s) => a + (s.total_min || 0), 0);
      const otherMin = Math.max(0, totalMin - deepMin - lightMin - remMin);

      sBox.innerHTML = `
        <div style="display:flex;justify-content:space-between;align-items:baseline">
          <div class="bio-val">${fmtDurMs(totalMin * 60000)}</div>
          <div class="help-copy" style="margin:0">${sleeps.map((s) => `${s.is_nap ? "小憩" : "夜间"} ${fmtHm(s.bed_ms)}–${fmtHm(s.wake_ms)}`).join("  ·  ")}</div>
        </div>
        <div class="sleep-spectrum-bar">
          <div style="width:${(deepMin / totalMin) * 100}%;background:#4338ca" title="深睡 ${deepMin}m"></div>
          <div style="width:${(lightMin / totalMin) * 100}%;background:#6366f1" title="浅睡 ${lightMin}m"></div>
          <div style="width:${(remMin / totalMin) * 100}%;background:#06b6d4" title="REM ${remMin}m"></div>
          <div style="width:${(otherMin / totalMin) * 100}%;background:#10b981" title="小憩/清醒 ${otherMin}m"></div>
        </div>
        <div class="sleep-kpis">
          <span><i class="lg-dot" style="background:#4338ca"></i>深睡 <b>${deepMin}m</b> (${Math.round((deepMin / totalMin) * 100)}%)</span>
          <span><i class="lg-dot" style="background:#6366f1"></i>浅睡 <b>${lightMin}m</b> (${Math.round((lightMin / totalMin) * 100)}%)</span>
          <span><i class="lg-dot" style="background:#06b6d4"></i>REM <b>${remMin}m</b> (${Math.round((remMin / totalMin) * 100)}%)</span>
          ${napMin > 0 ? `<span><i class="lg-dot" style="background:#10b981"></i>午睡小憩 <b>${napMin}m</b></span>` : ""}
        </div>`;
    }

    const wos = rd.workouts || [];
    const wBox = document.getElementById("workoutsBox");
    if (!wos.length) {
      wBox.innerHTML = `<div class="help-copy">当日无专项运动记录，日常步数与中高强度活动已计入下方矩阵</div>`;
    } else {
      wBox.innerHTML = wos.map((w) => `
        <div class="spatial-row" style="margin-bottom:8px">
          <div class="sp-top">
            <span>${fmtHm(w.start_ms)} – ${fmtHm(w.end_ms)}</span>
            <span class="mini-tag tag-sport">${esc(w.sport_name)}</span>
          </div>
          <div class="sp-place" style="font-size:13.5px">
            时长 ${fmtDurSec(w.duration_s)} · 消耗 ${Math.round(w.calories_kcal || 0)} kcal
            ${w.distance_m ? ` · ${(w.distance_m / 1000).toFixed(2)} km` : ""}
            ${w.avg_hr ? ` · 均心率 ${w.avg_hr} bpm` : ""}
          </div>
        </div>`).join("");
    }

    renderBioCurve();

    const hs = rd.health_summary || {};
    const tiles = [
      ["全天步数", hs.steps != null ? `${hs.steps.toLocaleString()} 步` : "--", "日常步行累计"],
      ["活动热量", hs.active_kcal != null ? `${hs.active_kcal} kcal` : "--", "动态千卡消耗"],
      ["中高强度锻炼", hs.intensity_min != null ? `${hs.intensity_min} 分钟` : "--", "心率达标运动时长"],
      ["有效站立", hs.valid_stand_hours != null ? `${hs.valid_stand_hours} 小时` : "--", "全天起身活动达标"],
      ["心率区间", hs.hr_avg != null ? `${hs.hr_avg} bpm` : "--", `全天 ${hs.hr_min ?? "--"}~${hs.hr_max ?? "--"} · 最新 ${hs.hr_latest ?? "--"}`],
      ["静息心率", hs.resting_hr != null ? `${hs.resting_hr} bpm` : "--", "清醒安静基线心率"],
      ["血氧饱和度", hs.spo2_latest != null ? `${hs.spo2_latest}%` : "--", `全天均值 ${hs.spo2_avg ?? "--"}%`],
      ["精神压力", hs.stress_avg != null ? `${hs.stress_avg}` : "--", `最高 ${hs.stress_max ?? "--"} · 最新 ${hs.stress_latest ?? "--"}`],
      ["体重记录", hs.weight_kg != null ? `${hs.weight_kg} kg` : "--", "最近一次体脂秤/记录"],
      ["耳机听音时长", hs.headset_min != null ? fmtDurMs(hs.headset_min * 60000) : "--", "蓝牙耳机佩戴听音"],
      ["7 日元气值", hs.vitality_7d != null ? `${hs.vitality_7d}` : "--", "小米运动健康活力指数"],
    ];

    document.getElementById("biometricMatrix").innerHTML = tiles.map(([lbl, val, sub]) => `
      <div class="bio-tile">
        <div class="bio-label">${lbl}</div>
        <div class="bio-val">${val}</div>
        <div class="bio-sub">${sub}</div>
      </div>`).join("");
  }

  function renderBioCurve() {
    const stage = document.getElementById("bioCurveStage");
    const hs = (state.remoteDay && state.remoteDay.health_summary) || {};
    const hrPts = hs.hr_series || [];
    const stPts = hs.stress_series || [];

    if (!hrPts.length && !stPts.length) {
      stage.innerHTML = `<div class="help-copy" style="padding-top:24px">当日暂无分钟级心率与压力采样序列</div>`;
      return;
    }

    const d0 = new Date(state.date + "T00:00:00").getTime();
    const span = 86400000;
    const W = 960, H = 195, padL = 36, padR = 20, padT = 14, padB = 24;
    const plotW = W - padL - padR;
    const plotH = H - padT - padB;

    const toX = (ts) => padL + Math.max(0, Math.min(1, (ts - d0) / span)) * plotW;
    const toYHr = (v) => padT + (1 - Math.max(0, Math.min(1, (v - 40) / 130))) * plotH;
    const toYSt = (v) => padT + (1 - Math.max(0, Math.min(1, v / 100))) * plotH;

    const buildPath = (pts, yFn) => {
      if (pts.length < 2) return { line: "", area: "" };
      const coords = pts.map((p) => [toX(p[0]), yFn(p[1])]);
      const d = coords.map((c, i) => `${i === 0 ? "M" : "L"}${c[0].toFixed(1)},${c[1].toFixed(1)}`).join(" ");
      const area = `${d} L${coords[coords.length - 1][0].toFixed(1)},${(padT + plotH).toFixed(1)} L${coords[0][0].toFixed(1)},${(padT + plotH).toFixed(1)} Z`;
      return { line: d, area };
    };

    const showHr = state.bioCurveMode !== "stress" && hrPts.length > 1;
    const showSt = state.bioCurveMode !== "hr" && stPts.length > 1;
    const hrP = showHr ? buildPath(hrPts, toYHr) : null;
    const stP = showSt ? buildPath(stPts, toYSt) : null;

    const gridLines = [60, 90, 120, 150].map((bpm) => {
      const y = toYHr(bpm).toFixed(1);
      return `<line x1="${padL}" y1="${y}" x2="${W - padR}" y2="${y}" stroke="var(--border-subtle)" stroke-dasharray="3 3" />
              <text x="${padL - 6}" y="${Number(y) + 3}" text-anchor="end" fill="var(--fg-muted)" font-size="10">${bpm}</text>`;
    }).join("");

    const hourLabels = [0, 4, 8, 12, 16, 20, 24].map((h) => {
      const x = (padL + (h / 24) * plotW).toFixed(1);
      return `<text x="${x}" y="${H - 5}" text-anchor="middle" fill="var(--fg-muted)" font-size="10.5">${String(h).padStart(2, "0")}:00</text>`;
    }).join("");

    stage.innerHTML = `
      <svg id="bioSvg" viewBox="0 0 ${W} ${H}" style="width:100%;height:100%;overflow:visible">
        <defs>
          <linearGradient id="gradHr" x1="0" y1="0" x2="0" y2="1">
            <stop offset="0%" stop-color="#f43f5e" stop-opacity="0.34"/>
            <stop offset="100%" stop-color="#f43f5e" stop-opacity="0.0"/>
          </linearGradient>
          <linearGradient id="gradSt" x1="0" y1="0" x2="0" y2="1">
            <stop offset="0%" stop-color="#06b6d4" stop-opacity="0.26"/>
            <stop offset="100%" stop-color="#06b6d4" stop-opacity="0.0"/>
          </linearGradient>
        </defs>
        ${gridLines}
        ${stP ? `<path d="${stP.area}" fill="url(#gradSt)" /><path d="${stP.line}" fill="none" stroke="#06b6d4" stroke-width="1.8" />` : ""}
        ${hrP ? `<path d="${hrP.area}" fill="url(#gradHr)" /><path d="${hrP.line}" fill="none" stroke="#f43f5e" stroke-width="2.1" />` : ""}
        ${hourLabels}
      </svg>`;
  }

  // ── VIEW 5: DUAL-PANE MARKDOWN DAILY JOURNAL STUDIO ──────────────────────
  let currentAutoBlock = "";

  async function loadJournalStudio() {
    try {
      const res = await jget(`/api/local/journal?date=${encodeURIComponent(state.date)}`);
      currentAutoBlock = res.auto_block || "";
      document.getElementById("journalAutoPreview").textContent =
        currentAutoBlock || "（连接 SER7 私网中枢后自动生成当日客观轨迹与体征区块）";
      document.getElementById("journalEditor").value = res.handwritten || "";
      document.getElementById("journalPathNote").textContent = res.file_path
        ? `文件：${res.file_path}`
        : `保存后写入本地日志目录 (${state.date}.md)`;
    } catch (e) {
      document.getElementById("journalAutoPreview").textContent = "加载失败：" + e.message;
    }
  }

  async function saveJournalNow() {
    const handwritten = document.getElementById("journalEditor").value;
    const res = await jpost("/api/local/journal", {
      date: state.date,
      handwritten,
      auto_block: currentAutoBlock,
    });
    if (res.ok) {
      document.getElementById("journalPathNote").textContent = `已保存：${res.file_path}`;
      toast("已安全保存今日 Markdown 日志（手写段落受保护）");
    }
  }

  document.getElementById("btnSaveJournal").addEventListener("click", saveJournalNow);
  document.getElementById("btnRefreshJournalAuto").addEventListener("click", loadJournalStudio);
  document.getElementById("btnOpenJournalDir").addEventListener("click", () => jpost("/api/local/open_path", { target: "journal_dir" }));

  // ── VIEW 6: STORAGE MANAGER, PRIVACY ERASER, ICON GALLERY & CONNECTIONS ──
  async function loadStorageStats() {
    try {
      const st = await jget("/api/local/storage_info");
      if (!st.ok) return;
      document.getElementById("storageTotalTag").textContent = `总占用 ${fmtBytes(st.total_bytes)}`;
      document.getElementById("stDbSize").textContent = fmtBytes(st.db_bytes);
      document.getElementById("stIconSize").textContent = fmtBytes(st.icon_cache_bytes);
      document.getElementById("stIconCount").textContent = `${st.icon_count || 0} 个软件图标`;
      document.getElementById("stDiskFree").textContent = `${st.disk_free_gb} GB`;
      document.getElementById("cfgDataDir").value = st.data_dir || "";
    } catch (_e) {}
  }

  async function loadSettingsView() {
    loadStorageStats();
    const res = await jget("/api/local/config");
    if (res.ok && res.config) {
      const c = res.config;
      state.localCfg = c;
      document.getElementById("cfgAutostart").checked = !!c.autostart;
      document.getElementById("cfgWriteUrl").value = c.write_url || "";
      document.getElementById("cfgDeviceToken").value = c.device_token || "";
      document.getElementById("cfgPrivateUrl").value = c.private_url || "";
      document.getElementById("cfgPrivateToken").value = c.private_token || "";
      document.getElementById("cfgJournalDir").value = c.journal_dir || "";
      renderBlacklistChips();
    }

    const gal = await jget("/api/local/icons_gallery");
    if (gal.ok) {
      renderIconGallery(gal.items, gal.selected);
    }

    try {
      const [mi, llm] = await Promise.all([
        jget("/api/remote/mihealth/status"),
        jget("/api/remote/llm/config"),
      ]);
      const miTag = document.getElementById("miAuthTag");
      if (mi && mi.configured) {
        miTag.textContent = `已绑定 (${mi.user_id || "免密续期中"})`;
      } else {
        miTag.textContent = "未绑定";
      }
      if (llm && llm.config) {
        document.getElementById("llmBaseUrl").value = llm.config.base_url || "";
        document.getElementById("llmModel").value = llm.config.model || "";
        document.getElementById("llmKeyHint").textContent = llm.config.has_api_key
          ? `已存密钥 ${llm.config.api_key_masked || ""}`
          : "未配置密钥";
      }
    } catch (_e) {}
  }

  function renderIconGallery(items, selectedSlug) {
    const box = document.getElementById("iconGalleryGrid");
    box.innerHTML = items.map((it, idx) => `
      <button class="icon-card-btn ${it.slug === selectedSlug ? "is-selected" : ""}" data-icon-slug="${esc(it.slug)}">
        <img src="/icon_candidates/${esc(it.slug)}.png" alt="${esc(it.title)}" />
        <span class="icon-card-title">#${idx + 1} ${esc(it.title.split(" · ")[0])}</span>
      </button>`).join("");

    box.querySelectorAll("[data-icon-slug]").forEach((btn) => {
      btn.addEventListener("click", async () => {
        const slug = btn.dataset.iconSlug;
        const r = await jpost("/api/local/select_icon", { slug });
        if (r.ok) {
          document.getElementById("mainBrandLogo").src = `/assets/app_icon.png?t=${Date.now()}`;
          toast("已切换软件与右下角托盘图标");
          loadSettingsView();
        }
      });
    });
  }

  function renderBlacklistChips() {
    const c = state.localCfg || {};
    const exes = (c.blacklist_exes || []).slice();
    const kws = (c.blacklist_keywords || []).slice();
    const doms = (c.blacklist_domains || []).slice();

    const exeBox = document.getElementById("blacklistExeChips");
    const kwBox = document.getElementById("blacklistKwChips");
    const domBox = document.getElementById("blacklistDomainChips");

    if (window.DawnUI) {
      window.DawnUI.renderDismissChips(
        exeBox,
        exes,
        async (nextList) => {
          if (state.localCfg) state.localCfg.blacklist_exes = nextList;
          await jpost("/api/local/config", { blacklist_exes: nextList });
        },
        "暂未添加自定义黑名单软件"
      );
      window.DawnUI.renderDismissChips(
        domBox,
        doms,
        async (nextList) => {
          if (state.localCfg) state.localCfg.blacklist_domains = nextList;
          await jpost("/api/local/config", { blacklist_domains: nextList });
        },
        "暂未添加隐私屏蔽域名"
      );
      window.DawnUI.renderDismissChips(
        kwBox,
        kws,
        async (nextList) => {
          if (state.localCfg) state.localCfg.blacklist_keywords = nextList;
          await jpost("/api/local/config", { blacklist_keywords: nextList });
        },
        "默认已保护：无痕 / InPrivate / 1Password / Bitwarden / KeePass"
      );
      return;
    }
  }

  document.getElementById("btnAddBlacklistExe").addEventListener("click", async () => {
    const inp = document.getElementById("inputBlacklistExe");
    let v = inp.value.trim().toLowerCase();
    if (!v) return;
    if (!v.endsWith(".exe")) v += ".exe";
    const list = (state.localCfg?.blacklist_exes || []).slice();
    if (!list.includes(v)) list.push(v);
    state.localCfg.blacklist_exes = list;
    inp.value = "";
    await jpost("/api/local/config", { blacklist_exes: list });
    renderBlacklistChips();
    toast(`已屏蔽 ${v}`);
  });

  document.getElementById("btnAddBlacklistDomain")?.addEventListener("click", async () => {
    const inp = document.getElementById("inputBlacklistDomain");
    let v = (inp.value || "").trim().toLowerCase();
    if (!v) return;
    v = v.replace(/^https?:\/\//, "").split("/")[0].replace(/^www\./, "");
    if (!v) return;
    const list = (state.localCfg?.blacklist_domains || []).slice();
    if (!list.includes(v)) list.push(v);
    if (state.localCfg) state.localCfg.blacklist_domains = list;
    inp.value = "";
    await jpost("/api/local/config", { blacklist_domains: list });
    renderBlacklistChips();
    toast(`已屏蔽域名 ${v}`);
  });

  document.getElementById("inputBlacklistDomain")?.addEventListener("keydown", (e) => {
    if (e.key === "Enter") document.getElementById("btnAddBlacklistDomain")?.click();
  });

  document.getElementById("btnOpenBrowserExtDir")?.addEventListener("click", async () => {
    const r = await jpost("/api/local/open_path", { target: "browser_ext_dir" });
    toast(`已打开扩展目录并复制路径：${r.ext_dir || ""}`);
  });

  document.getElementById("btnAddBlacklistKw").addEventListener("click", async () => {
    const inp = document.getElementById("inputBlacklistKw");
    const v = inp.value.trim();
    if (!v) return;
    const list = (state.localCfg?.blacklist_keywords || []).slice();
    if (!list.includes(v)) list.push(v);
    state.localCfg.blacklist_keywords = list;
    inp.value = "";
    await jpost("/api/local/config", { blacklist_keywords: list });
    renderBlacklistChips();
    toast(`已添加脱敏词「${v}」`);
  });

  // Mount DawnUI 07-04 Log Duration Slider & 07-30 Aircraft Flip-Up Guarded Eraser
  if (window.DawnUI) {
    window.DawnUI.createLogDurationSlider(document.getElementById("dawnPauseSliderMount"), {
      onApplyPause: async (m) => {
        await jpost("/api/local/pause", { minutes: m });
        toast(`已按对数档位暂停采集 ${m >= 60 ? (m / 60).toFixed(m % 60 ? 1 : 0) + " 小时" : m + " 分钟"}`);
        tickLiveState();
      },
      onResume: async () => {
        await jpost("/api/local/pause", { minutes: 0 });
        toast("已立即恢复屏幕专注采集");
        tickLiveState();
      },
    });

    window.DawnUI.createGuardedEraser(document.getElementById("dawnGuardedEraserMount"), {
      onErase: async (mins) => {
        const r = await jpost("/api/local/erase", { minutes: mins });
        const spanLbl = mins >= 60 ? `${mins / 60} 小时` : `${mins} 分钟`;
        toast(`已安全抹除近 ${spanLbl} 记录 (${r.erased_local_sessions || 0} 段会话)`);
        refreshAllData();
      },
    });
  }

  document.getElementById("btnSaveLocalCfg").addEventListener("click", async () => {
    const payload = {
      autostart: document.getElementById("cfgAutostart").checked,
      write_url: document.getElementById("cfgWriteUrl").value.trim(),
      device_token: document.getElementById("cfgDeviceToken").value.trim(),
      private_url: document.getElementById("cfgPrivateUrl").value.trim(),
      private_token: document.getElementById("cfgPrivateToken").value.trim(),
      journal_dir: document.getElementById("cfgJournalDir").value.trim(),
    };
    const r = await jpost("/api/local/config", payload);
    if (r.ok) {
      toast("本机连接与开机自启配置已保存");
      refreshAllData();
    } else {
      toast("保存失败：" + (r.error || ""));
    }
  });

  document.getElementById("btnPickDataDir").addEventListener("click", async () => {
    const cur = document.getElementById("cfgDataDir").value.trim();
    const r = await winCtl("pick_folder", { initial_dir: cur });
    if (r && r.folder) document.getElementById("cfgDataDir").value = r.folder;
  });

  document.getElementById("btnMigrateStorage").addEventListener("click", async () => {
    const newDir = document.getElementById("cfgDataDir").value.trim();
    if (!newDir) {
      toast("请先填写或浏览选择目标存储文件夹");
      return;
    }
    toast("正在安全迁移数据库与缓存目录…");
    const r = await jpost("/api/local/migrate_storage", { new_dir: newDir });
    if (r.ok) {
      toast(r.unchanged ? "当前已在该目录无需迁移" : `已无损迁移至 ${r.data_dir}`);
      loadStorageStats();
    } else {
      toast("迁移失败：" + (r.error || ""));
    }
  });

  document.getElementById("btnCleanCache").addEventListener("click", async () => {
    const r = await jpost("/api/local/clean_cache");
    if (r.ok) {
      toast(`已清理临时图标与日志缓存，释放 ${fmtBytes(r.freed_bytes)}`);
      loadStorageStats();
    }
  });

  document.getElementById("btnPickJournalDir").addEventListener("click", async () => {
    const cur = document.getElementById("cfgJournalDir").value.trim();
    const r = await winCtl("pick_folder", { initial_dir: cur });
    if (r && r.folder) document.getElementById("cfgJournalDir").value = r.folder;
  });

  document.getElementById("btnOpenAppDir").addEventListener("click", () => jpost("/api/local/open_path", { target: "app_dir" }));
  document.getElementById("btnOpenWebDash").addEventListener("click", () => jpost("/api/local/open_path", { target: "web_dashboard" }));
  document.getElementById("btnOpenIconFolder").addEventListener("click", () => jpost("/api/local/open_path", { target: "icon_dir" }));

  // ── Pomodoro Focus Sprint & 7-Day Trend Bar ──────────────────────────────
  function renderWeekTrendMini() {
    const box = document.getElementById("weekTrendMini");
    if (!box) return;
    const days = state.pcTrends || [];
    if (!days.length) {
      box.innerHTML = "";
      return;
    }
    const maxMs = Math.max(1800000, ...days.map((d) => d.total_ms || 0));
    box.innerHTML = days.map((d) => {
      const hPct = Math.max(8, Math.round(((d.total_ms || 0) / maxMs) * 48));
      const label = d.date.slice(8);
      const isSel = d.date === state.date;
      return `
        <button class="wt-col ${isSel ? "is-sel" : ""}" data-tdate="${d.date}" title="${d.date}：专注 ${fmtDurMs(d.total_ms)}${d.top_app ? " · 首选 " + esc(d.top_app) : ""}">
          <div class="wt-bar" style="height:${hPct}px"></div>
          <span>${label}日</span>
        </button>`;
    }).join("");

    box.querySelectorAll("[data-tdate]").forEach((btn) => {
      btn.addEventListener("click", () => {
        state.date = btn.dataset.tdate;
        datePicker.value = state.date;
        state.openHours.clear();
        refreshAllData();
      });
    });
  }

  function tickPomodoro() {
    if (state.pomoWidget) {
      state.pomoWidget.tick();
      const badge = document.getElementById("pomoBadge");
      if (badge) badge.textContent = state.pomoWidget.isRunning() ? "冲刺中" : "待命";
    }
  }

  if (window.DawnUI) {
    state.pomoWidget = window.DawnUI.createRadialPomodoro(document.getElementById("dawnPomoMount"), {
      onStart: (mins) => {
        document.getElementById("pomoBadge").textContent = "冲刺中";
        toast(`已开启 ${mins} 分钟深度专注冲刺`);
      },
      onStop: () => {
        document.getElementById("pomoBadge").textContent = "待命";
      },
    });
  }

  // ── Ctrl+K Global Command Palette ────────────────────────────────────────
  function buildCommandItems(query) {
    const q = (query || "").trim().toLowerCase();
    const base = [
      { title: "前往：今日全景 (一天的形状)", sub: "页面跳转", run: () => switchTab("overview") },
      { title: "前往：屏幕深潜 (软件与窗口级时长拆解)", sub: "页面跳转", run: () => switchTab("screen") },
      {
        title: "前往：浏览器网页与站点时长排行榜",
        sub: "网页统计",
        run: () => {
          state.screenDev = "web";
          document.querySelectorAll("#screenDeviceTabs .seg-btn").forEach((b) => b.classList.toggle("is-on", b.dataset.sdev === "web"));
          switchTab("screen");
        },
      },
      { title: "前往：足迹地图与动态轨迹回放", sub: "页面跳转", run: () => switchTab("map") },
      { title: "前往：运动、睡眠分期与心率压力曲线", sub: "页面跳转", run: () => switchTab("health") },
      { title: "前往：记忆日志双栏 Markdown 工作台", sub: "页面跳转", run: () => switchTab("journal") },
      { title: "前往：本地缓存目录迁移、隐私黑名单与设置", sub: "设置管理", run: () => switchTab("settings") },
      { title: "开启 25 分钟番茄专注冲刺", sub: "专注工具", run: () => document.querySelector('[data-pm="25"]')?.click() },
      { title: "切换 暗曜流光 / 极简昼白 主题", sub: "外观切换", run: () => document.getElementById("btnToggleTheme")?.click() },
      { title: "立即同步本机队列并触发服务器 AI 精算", sub: "数据同步", run: () => document.getElementById("btnSyncAll")?.click() },
      { title: "隐私后悔药：前往掀开保险盖回溯擦除记录", sub: "隐私保护", run: () => switchTab("settings") },
      { title: "清理本地软件图标缓存并压缩数据库", sub: "空间释放", run: () => document.getElementById("btnCleanCache")?.click() },
      { title: "回到今天视图", sub: "日期切换", run: () => document.getElementById("btnToday")?.click() },
      { title: "查看昨天记录", sub: "日期切换", run: () => shiftDate(-1) },
    ];
    ((state.pcDay && state.pcDay.apps) || []).forEach((a) => {
      base.push({
        title: `软件深潜：${a.app_name} (${fmtDurMs(a.duration_ms)})`,
        sub: a.exe,
        run: () => {
          state.openApps.add(a.exe);
          switchTab("screen");
        },
      });
    });
    return q ? base.filter((it) => it.title.toLowerCase().includes(q) || it.sub.toLowerCase().includes(q)) : base;
  }

  let cmdFiltered = [];
  let cmdSelIdx = 0;
  function renderCmdResults(q) {
    cmdFiltered = buildCommandItems(q);
    cmdSelIdx = 0;
    paintCmdList();
  }
  function paintCmdList() {
    const box = document.getElementById("cmdResultList");
    const vis = cmdFiltered.slice(0, 12);
    if (cmdSelIdx >= vis.length) cmdSelIdx = Math.max(0, vis.length - 1);
    box.innerHTML = vis.map((it, idx) => `
      <button class="cmd-item ${idx === cmdSelIdx ? "is-focus" : ""}" data-cmd-idx="${idx}">
        <span>${esc(it.title)}</span>
        <span class="cmd-item-sub">${esc(it.sub)}</span>
      </button>`).join("") || `<div class="help-copy" style="padding:12px">无匹配命令或软件</div>`;

    box.querySelectorAll("[data-cmd-idx]").forEach((btn) => {
      btn.addEventListener("click", () => {
        const fn = cmdFiltered[Number(btn.dataset.cmdIdx)]?.run;
        closeCmdPalette();
        if (fn) fn();
      });
    });
  }

  function toggleCmdPalette() {
    const ov = document.getElementById("cmdPaletteOverlay");
    if (!ov.hidden) {
      closeCmdPalette();
      return;
    }
    ov.hidden = false;
    const inp = document.getElementById("cmdSearchInput");
    inp.value = "";
    renderCmdResults("");
    setTimeout(() => inp.focus(), 20);
  }

  function closeCmdPalette() {
    document.getElementById("cmdPaletteOverlay").hidden = true;
  }

  document.getElementById("btnOpenCmdPalette").addEventListener("click", toggleCmdPalette);
  document.getElementById("cmdPaletteOverlay").addEventListener("click", (e) => {
    if (e.target.id === "cmdPaletteOverlay") closeCmdPalette();
  });
  document.getElementById("cmdSearchInput").addEventListener("input", (e) => renderCmdResults(e.target.value));
  document.getElementById("cmdSearchInput").addEventListener("keydown", (e) => {
    const visLen = Math.min(12, cmdFiltered.length);
    if (e.key === "ArrowDown" && visLen > 0) {
      e.preventDefault();
      cmdSelIdx = (cmdSelIdx + 1) % visLen;
      paintCmdList();
    } else if (e.key === "ArrowUp" && visLen > 0) {
      e.preventDefault();
      cmdSelIdx = (cmdSelIdx - 1 + visLen) % visLen;
      paintCmdList();
    } else if (e.key === "Enter" && visLen > 0) {
      e.preventDefault();
      const fn = cmdFiltered[cmdSelIdx]?.run;
      closeCmdPalette();
      if (fn) fn();
    }
  });

  // Xiaomi Health Live QR Viewport inside Settings
  let miPollTimer = null;
  document.getElementById("btnMiQrStart").addEventListener("click", async () => {
    const box = document.getElementById("miQrViewport");
    box.hidden = false;
    toast("正在启动小主机官方扫码会话…");
    const r = await jpost("/api/remote/mihealth/browser/start", { mode: "qrcode", phone: "" });
    if (r.screenshot_b64) {
      document.getElementById("miLiveImg").src = "data:image/jpeg;base64," + r.screenshot_b64;
    }
    if (miPollTimer) clearInterval(miPollTimer);
    miPollTimer = setInterval(async () => {
      if (state.tab !== "settings" || box.hidden) return;
      const v = await jget("/api/remote/mihealth/browser/view");
      if (v.screenshot_b64) {
        document.getElementById("miLiveImg").src = "data:image/jpeg;base64," + v.screenshot_b64;
      }
      if (v.authorized) {
        clearInterval(miPollTimer);
        box.hidden = true;
        toast("小米运动健康扫码绑定成功！");
        loadSettingsView();
        refreshAllData();
      }
    }, 2200);
  });

  document.getElementById("miLiveImg").addEventListener("click", async (e) => {
    const img = e.target;
    const rect = img.getBoundingClientRect();
    const rx = (e.clientX - rect.left) / Math.max(1, rect.width);
    const ry = (e.clientY - rect.top) / Math.max(1, rect.height);
    const r = await jpost("/api/remote/mihealth/browser/click", { x: rx, y: ry });
    if (r.screenshot_b64) img.src = "data:image/jpeg;base64," + r.screenshot_b64;
  });

  document.getElementById("btnMiSync30").addEventListener("click", async () => {
    toast("正在同步近 30 天运动与睡眠数据…");
    await jpost("/api/remote/mihealth/sync?days=30");
    toast("手环数据同步完成");
    refreshAllData();
  });

  document.getElementById("btnSaveLlmCfg").addEventListener("click", async () => {
    const keyVal = document.getElementById("llmApiKey").value.trim();
    await jpost("/api/remote/llm/config", {
      base_url: document.getElementById("llmBaseUrl").value.trim(),
      model: document.getElementById("llmModel").value.trim(),
      enabled: true,
      api_key: keyVal || null,
    });
    document.getElementById("llmApiKey").value = "";
    toast("大模型配置已更新至 SER7 中枢");
    loadSettingsView();
  });

  document.getElementById("btnTestLlmCfg").addEventListener("click", async () => {
    const msgEl = document.getElementById("llmTestMsg");
    msgEl.textContent = "测试中…";
    const r = await jpost("/api/remote/llm/test");
    msgEl.textContent = r.ok ? `连通正常 (${r.latency_ms}ms)` : `失败：${r.error || "不可达"}`;
  });

  // ── Boot Sequence ────────────────────────────────────────────────────────
  if (window.DawnUI) {
    window.DawnUI.enhanceSegGroups();
    window.DawnUI.initShortcutReveal();
    requestAnimationFrame(() => updateRailPill(0, 0));
  }
  tickLiveState();
  refreshAllData();
  setInterval(tickLiveState, 1500);
  setInterval(refreshAllData, 25000);
})();
