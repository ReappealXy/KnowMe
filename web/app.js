(() => {
  // Persist ?token= from URL into localStorage once and clean URL bar
  const params = new URLSearchParams(location.search);
  if (params.get("token")) {
    localStorage.setItem("knowme_token", params.get("token"));
    params.delete("token");
    const clean = location.pathname + (params.toString() ? "?" + params.toString() : "");
    history.replaceState({}, "", clean);
  }

  function getToken() {
    let t = localStorage.getItem("knowme_token") || "";
    if (!t) {
      t = prompt("请输入 KnowMe 私网访问 Token：") || "";
      if (t) localStorage.setItem("knowme_token", t.trim());
    }
    return t.trim();
  }

  async function api(path, opts = {}) {
    const headers = Object.assign({ "X-Token": getToken() }, opts.headers || {});
    if (opts.json !== undefined) {
      headers["Content-Type"] = "application/json";
      opts.body = JSON.stringify(opts.json);
      delete opts.json;
    }
    const resp = await fetch(path, Object.assign({}, opts, { headers }));
    if (resp.status === 401) {
      localStorage.removeItem("knowme_token");
      throw new Error("Token 校验未通过，请刷新重试");
    }
    return resp.json();
  }

  function todayStr() {
    const now = new Date();
    const y = now.getFullYear();
    const m = String(now.getMonth() + 1).padStart(2, "0");
    const d = String(now.getDate()).padStart(2, "0");
    return `${y}-${m}-${d}`;
  }

  function fmtHm(ms) {
    if (!ms) return "--:--";
    const d = new Date(ms);
    return `${String(d.getHours()).padStart(2, "0")}:${String(d.getMinutes()).padStart(2, "0")}`;
  }

  function fmtDurMs(ms) {
    if (!ms || ms <= 0) return "0 分";
    const totalM = Math.round(ms / 60000);
    const h = Math.floor(totalM / 60);
    const m = totalM % 60;
    return h > 0 ? `${h}h ${m}m` : `${m}m`;
  }

  function fmtDurSec(sec) {
    return fmtDurMs((sec || 0) * 1000);
  }

  let uiConfig = null;
  let currentDayData = null;
  let mapInstance = null;
  let mapViewMode = "matched";

  const datePicker = document.getElementById("datePicker");
  datePicker.value = todayStr();

  // Tab switching
  function switchTab(name) {
    document.querySelectorAll(".tab").forEach(b => b.classList.toggle("active", b.dataset.tab === name));
    document.querySelectorAll(".tab-pane").forEach(p => p.classList.toggle("active", p.id === `tab-${name}`));
    if (name === "map") renderAmap();
    if (name === "settings") loadSettingsTab();
  }
  document.querySelectorAll(".tab").forEach(btn => {
    btn.addEventListener("click", () => switchTab(btn.dataset.tab));
  });
  document.getElementById("btnJumpMiBind").addEventListener("click", () => switchTab("settings"));

  function shiftDate(deltaDays) {
    const dt = new Date(datePicker.value + "T12:00:00");
    dt.setDate(dt.getDate() + deltaDays);
    datePicker.value = dt.toISOString().slice(0, 10);
    loadOverview();
  }
  document.getElementById("btnPrevDay").addEventListener("click", () => shiftDate(-1));
  document.getElementById("btnNextDay").addEventListener("click", () => shiftDate(1));
  document.getElementById("btnToday").addEventListener("click", () => {
    datePicker.value = todayStr();
    loadOverview();
  });
  datePicker.addEventListener("change", loadOverview);

  document.getElementById("btnExportMd").addEventListener("click", () => {
    window.open(`/api/v1/journal/${datePicker.value}?fmt=md&token=${encodeURIComponent(getToken())}`, "_blank");
  });

  document.getElementById("btnRecompute").addEventListener("click", async () => {
    const btn = document.getElementById("btnRecompute");
    btn.disabled = true;
    btn.textContent = "精算中…";
    try {
      await api(`/api/v1/recompute/${datePicker.value}`, { method: "POST" });
      await loadOverview();
    } catch (e) {
      alert(e.message);
    } finally {
      btn.disabled = false;
      btn.textContent = "🔄 AI 精算今日";
    }
  });

  async function initConfig() {
    uiConfig = await api("/api/v1/ui_config");
    const miOk = uiConfig.mihealth && uiConfig.mihealth.configured;
    document.getElementById("miBanner").classList.toggle("hidden", !!miOk);
  }

  async function loadOverview() {
    try {
      const [status, day] = await Promise.all([
        api("/api/v1/status"),
        api(`/api/v1/day/${datePicker.value}`),
      ]);
      currentDayData = day;
      renderStatusStrip(status);
      renderMetrics(day);
      renderTimeline(day);
      renderSpatialList(day);
      renderAppsAndHealth(day);
      if (document.getElementById("tab-map").classList.contains("active")) {
        renderAmap();
      }
    } catch (e) {
      document.getElementById("sourceStatusStrip").textContent = "读取失败：" + e.message;
    }
  }

  function renderStatusStrip(status) {
    const parts = (status.sources || []).map(s => {
      const st = s.latest_status ? ` (${s.latest_status.state})` : "";
      return `<span>📡 <b>${s.source_id}</b>: ${s.event_count} 事件 · 最后更新 ${fmtHm(s.last_occurred_ms)}${st}</span>`;
    });
    const miTxt = status.mihealth?.configured
      ? `<span>⌚ <b>小米健康</b>: ✅ 已连接 (${status.cursors?.mihealth_last_sync?.cursor || "待同步"})</span>`
      : `<span>⌚ <b>小米健康</b>: 🔴 未绑定</span>`;
    const llmTxt = status.llm?.enabled
      ? `<span>🧠 <b>AI 裁判</b>: ✅ ${status.llm.model}</span>`
      : `<span>🧠 <b>AI 裁判</b>: ⚪ 已关闭</span>`;
    document.getElementById("sourceStatusStrip").innerHTML = parts.concat([miTxt, llmTxt]).join("");
  }

  function renderMetrics(day) {
    const t = day.totals || {};
    const hs = day.health_summary || {};
    document.getElementById("mDistance").textContent = `${((t.trip_distance_m || 0) / 1000).toFixed(2)} km`;
    document.getElementById("mStays").textContent = `${t.stays_count || 0} 处停留 · ${t.valid_location_points || 0} 个有效定位点`;

    document.getElementById("mScreenUnion").textContent = fmtDurMs(t.combined_screen_union_ms);
    document.getElementById("mScreenSplit").textContent = `手机 ${fmtDurMs(t.phone_active_ms)} · 电脑 ${fmtDurMs(t.pc_active_ms)}`;

    const sleeps = day.sleep || [];
    const mainSleep = sleeps.find(s => !s.is_nap) || sleeps[0];
    const totalSleepMin = sleeps.reduce((acc, s) => acc + (s.total_min || 0), 0);
    if (totalSleepMin > 0 && mainSleep) {
      const napMin = sleeps.filter(s => s.is_nap).reduce((a, s) => a + (s.total_min || 0), 0);
      const napTag = napMin > 0 ? ` (含小憩 ${napMin}m)` : "";
      document.getElementById("mSleepTotal").textContent = fmtDurMs(totalSleepMin * 60000);
      document.getElementById("mSleepStages").textContent =
        `深睡 ${mainSleep.deep_min || 0}m · 浅睡 ${mainSleep.light_min || 0}m · REM ${mainSleep.rem_min || 0}m${napTag}`;
    } else {
      document.getElementById("mSleepTotal").textContent = "待同步";
      document.getElementById("mSleepStages").textContent = "绑定小米运动健康后自动展示";
    }

    const stepStr = hs.steps != null ? `${hs.steps} 步` : "-- 步";
    const kcalStr = hs.active_kcal != null ? ` · ${hs.active_kcal} kcal` : "";
    const intStr = hs.intensity_min != null ? ` · 中高强 ${hs.intensity_min}m` : "";
    document.getElementById("mStepsWorkouts").textContent = `${stepStr}${kcalStr}${intStr}`;
    const standTxt = hs.valid_stand_hours != null ? ` · 站立 ${hs.valid_stand_hours}次` : "";
    const wtTxt = hs.weight_kg != null ? ` · ${hs.weight_kg}kg` : "";
    const vitTxt = hs.vitality_7d != null ? ` · 元气 ${hs.vitality_7d}` : "";
    const earTxt = hs.headset_min != null ? ` · 听音 ${fmtDurMs(hs.headset_min * 60000)}` : "";
    document.getElementById("mHeartStress").textContent =
      `心率 ${hs.hr_latest ?? hs.hr_avg ?? "--"}(静${hs.resting_hr ?? "--"}) · 压力 ${hs.stress_latest ?? hs.stress_avg ?? "--"} · 血氧 ${hs.spo2_latest ?? hs.spo2_avg ?? "--"}%${standTxt}${wtTxt}${earTxt}${vitTxt}`;
  }

  function renderTimeline(day) {
    const d0 = new Date(day.date + "T00:00:00").getTime();
    const span = 86400000;
    const pct = ms => Math.max(0, Math.min(100, ((ms - d0) / span) * 100));

    const tracks = [
      {
        label: "睡眠分期",
        items: (day.sleep || []).map(s => ({
          s: s.bed_ms, e: s.wake_ms, color: "#6366f1",
          tip: `睡眠 ${fmtHm(s.bed_ms)}-${fmtHm(s.wake_ms)} (${s.total_min}m)`
        }))
      },
      {
        label: "空间足迹",
        items: (day.spatial_segments || []).map(seg => ({
          s: seg.start_ms, e: seg.end_ms,
          color: seg.seg_type === "trip" ? "#0ea5e9" : (seg.seg_type === "gap" ? "#cbd5e1" : "#10b981"),
          tip: `${fmtHm(seg.start_ms)}-${fmtHm(seg.end_ms)} ${seg.place_name || seg.mode_guess || seg.gap_reason}`
        }))
      },
      {
        label: "手机活跃",
        items: (day.screen_usage?.phone_timeline || []).map(u => ({
          s: u.start_ms, e: u.end_ms, color: "#f59e0b",
          tip: `${u.app_name} (${fmtDurMs(u.duration_ms)})`
        }))
      },
      {
        label: "电脑专注",
        items: (day.screen_usage?.pc_timeline || []).map(u => ({
          s: u.start_ms, e: u.end_ms, color: "#8b5cf6",
          tip: `${u.app_name} (${fmtDurMs(u.duration_ms)})`
        }))
      },
      {
        label: "专项运动",
        items: (day.workouts || []).map(w => ({
          s: w.start_ms, e: w.end_ms, color: "#ef4444",
          tip: `${w.sport_name} ${fmtDurSec(w.duration_s)}`
        }))
      }
    ];

    document.getElementById("timelineTracks").innerHTML = tracks.map(tr => {
      const blocks = tr.items.map(it => {
        const left = pct(it.s);
        const width = Math.max(0.35, pct(it.e) - left);
        return `<div class="track-seg" style="left:${left}%;width:${width}%;background:${it.color}" title="${it.tip.replace(/"/g, "&quot;")}"></div>`;
      }).join("");
      return `<div class="track-row"><div class="track-label">${tr.label}</div><div class="track-bar">${blocks}</div></div>`;
    }).join("");
  }

  const SRC_LABELS = {
    label: ["私人常去围栏", "green"],
    override: ["人工确认", "green"],
    amap_wifi_poi: ["高德现场 Wi-Fi 认店", "blue"],
    llm_judge: ["DeepSeek 常识裁判", "purple"],
    amap_regeo: ["高德逆地理", ""],
  };

  function renderSpatialList(day) {
    const segs = day.spatial_segments || [];
    if (!segs.length) {
      document.getElementById("spatialList").innerHTML = `<div class="hint">该日暂无轨迹分段记录</div>`;
      return;
    }

    document.getElementById("spatialList").innerHTML = segs.map((s, idx) => {
      const tr = `${fmtHm(s.start_ms)} – ${fmtHm(s.end_ms)} (${fmtDurSec(s.duration_s)})`;
      if (s.seg_type === "stay" || s.seg_type === "brief_stop") {
        const [bTxt, bCls] = SRC_LABELS[s.name_source] || [s.name_source || "坐标", ""];
        const cands = (s.candidates || []).slice(0, 5).map(c =>
          `<span class="chip" data-idx="${idx}" data-name="${c.name.replace(/"/g, "&quot;")}">设为「${c.name}」(${c.distance_m}m)</span>`
        ).join("");
        return `
          <div class="seg-item">
            <div class="seg-top">
              <span class="seg-time">📍 ${tr}</span>
              <div>
                <span class="badge ${bCls}">${bTxt}</span>
                <button class="btn-ghost" style="padding:3px 8px;font-size:11.5px" onclick="window.__editStay(${idx})">改名/设围栏</button>
              </div>
            </div>
            <div class="seg-title">${s.place_name || "未知停留点"}</div>
            ${s.address ? `<div class="hint">${s.address}</div>` : ""}
            ${cands ? `<div class="cand-chips">${cands}</div>` : ""}
          </div>`;
      } else if (s.seg_type === "trip") {
        const modeMap = { vehicle: "🚗 乘车/驾车", bike: "🛵 骑行/电动车", walk: "🚶 步行" };
        const roadTag = s.matched_path ? `<span class="badge blue">高德已贴路纠偏</span>` : `<span class="badge">原始轨迹</span>`;
        return `
          <div class="seg-item" style="background:#f8fafc">
            <div class="seg-top">
              <span class="seg-time">${modeMap[s.mode_guess] || "移动"} · ${tr}</span>
              ${roadTag}
            </div>
            <div class="seg-title" style="font-size:13.5px">移动距离 ${(s.distance_m / 1000).toFixed(2)} km (${s.point_count} 个采样点)</div>
          </div>`;
      } else {
        return `
          <div class="seg-item" style="border-style:dashed">
            <div class="seg-time">⚪ 记录缺口 · ${tr} (${s.gap_reason})</div>
          </div>`;
      }
    }).join("");

    document.querySelectorAll(".chip[data-idx]").forEach(el => {
      el.addEventListener("click", () => promptSaveStayName(Number(el.dataset.idx), el.dataset.name));
    });
  }

  window.__editStay = (idx) => {
    const seg = currentDayData.spatial_segments[idx];
    const suggested = prompt("输入该地点的准确名称（如：家、办公室、中国移动东坡大道营业厅）：", seg.place_name || "");
    if (suggested && suggested.trim()) {
      promptSaveStayName(idx, suggested.trim());
    }
  };

  async function promptSaveStayName(idx, newName) {
    const seg = currentDayData.spatial_segments[idx];
    const permanent = confirm(`是否将「${newName}」设为常去地点围栏（以后落入附近 90 米都自动叫这个名字）？\n\n点【确定】设为常去地点；点【取消】仅修改今天这一次。`);
    if (permanent) {
      await api("/api/v1/places", {
        method: "POST",
        json: {
          label: newName,
          category: "custom",
          lat: seg.center_lat,
          lon: seg.center_lon,
          coord_sys: "gcj02",
          radius_m: 90,
          address: seg.address || null
        }
      });
    } else {
      await api("/api/v1/overrides", {
        method: "POST",
        json: { start_ms: seg.start_ms, end_ms: seg.end_ms, custom_name: newName }
      });
    }
    await api(`/api/v1/recompute/${datePicker.value}`, { method: "POST" });
    await loadOverview();
  }

  function renderAppsAndHealth(day) {
    const phoneApps = day.screen_usage?.phone_top_apps || [];
    const pcApps = day.screen_usage?.pc_top_apps || [];
    const allApps = phoneApps.map(a => ({ ...a, tag: "📱" })).concat(pcApps.map(a => ({ ...a, tag: "💻" })));
    allApps.sort((a, b) => b.duration_ms - a.duration_ms);

    if (!allApps.length) {
      document.getElementById("appUsageList").innerHTML = `<div class="hint">暂无屏幕应用记录</div>`;
    } else {
      const maxMs = Math.max(1, allApps[0].duration_ms);
      document.getElementById("appUsageList").innerHTML = allApps.slice(0, 12).map(a => {
        const w = Math.max(2, Math.round((a.duration_ms / maxMs) * 100));
        return `
          <div class="app-bar-row">
            <div class="app-bar-meta">
              <span>${a.tag} <b>${a.app_name}</b></span>
              <span>${fmtDurMs(a.duration_ms)}</span>
            </div>
            <div class="app-bar-bg"><div class="app-bar-fill" style="width:${w}%"></div></div>
          </div>`;
      }).join("");
    }

    const wos = day.workouts || [];
    const sls = day.sleep || [];
    const cards = [];
    wos.forEach(w => {
      const km = w.distance_m ? `${(w.distance_m / 1000).toFixed(2)} km · ` : "";
      const hr = w.avg_hr ? ` · 均心率 ${w.avg_hr} bpm` : "";
      cards.push(`
        <div class="seg-item">
          <div class="seg-top"><span class="seg-time">🏃 ${fmtHm(w.start_ms)} – ${fmtHm(w.end_ms)}</span><span class="badge green">${w.sport_name}</span></div>
          <div class="seg-title" style="font-size:13.5px">${km}时长 ${fmtDurSec(w.duration_s)} · 消耗 ${Math.round(w.calories_kcal || 0)} kcal${hr}</div>
        </div>`);
    });
    sls.forEach(s => {
      cards.push(`
        <div class="seg-item">
          <div class="seg-top"><span class="seg-time">🌙 ${fmtHm(s.bed_ms)} – ${fmtHm(s.wake_ms)}</span><span class="badge purple">${s.is_nap ? "午睡小憩" : "夜间睡眠"}</span></div>
          <div class="seg-title" style="font-size:13.5px">共 ${fmtDurMs(s.total_min * 60000)} (深睡 ${s.deep_min}m / 浅睡 ${s.light_min}m / REM ${s.rem_min}m)</div>
        </div>`);
    });
    document.getElementById("workoutSleepList").innerHTML = cards.length ? cards.join("") : `<div class="hint">当日暂无专项运动或睡眠卡片</div>`;
  }

  // ---- TAB 2: AMAP JS API 2.0 ----
  async function ensureAmapScript() {
    if (window.AMap) return true;
    if (!uiConfig) await initConfig();
    if (!uiConfig?.amap_js_key) return false;
    window._AMapSecurityConfig = {
      serviceHost: `${location.origin}/_AMapService`,
    };
    return new Promise((resolve) => {
      const sc = document.createElement("script");
      sc.src = `https://webapi.amap.com/maps?v=2.0&key=${encodeURIComponent(uiConfig.amap_js_key)}`;
      sc.onload = () => resolve(true);
      sc.onerror = () => resolve(false);
      document.head.appendChild(sc);
    });
  }

  async function renderAmap() {
    const box = document.getElementById("amapContainer");
    const ok = await ensureAmapScript();
    if (!ok || !window.AMap) {
      box.textContent = "高德 JS API 未能加载，请检查网络或 Key 配置";
      return;
    }
    if (!mapInstance) {
      box.innerHTML = "";
      mapInstance = new window.AMap.Map("amapContainer", { zoom: 14, viewMode: "2D" });
    }
    mapInstance.clearMap();

    const geo = await api(`/api/v1/track/${datePicker.value}?view=${mapViewMode}&fmt=geojson&coord=gcj02`);
    const overlays = [];
    let stayNo = 0;

    (geo.features || []).forEach(f => {
      if (f.geometry.type === "LineString") {
        const line = new window.AMap.Polyline({
          path: f.geometry.coordinates,
          strokeColor: f.properties.road_matched ? "#0284c7" : "#10b981",
          strokeWeight: 5,
          strokeOpacity: 0.9,
          showDir: true,
        });
        mapInstance.add(line);
        overlays.push(line);
      } else if (f.geometry.type === "Point") {
        stayNo++;
        const p = f.properties;
        const marker = new window.AMap.Marker({
          position: f.geometry.coordinates,
          title: `${p.place_name} (${fmtDurSec(p.duration_s)})`,
          label: {
            content: `<div style="background:#0f172a;color:#fff;padding:3px 7px;border-radius:6px;font-size:12px"><b>#${stayNo} ${p.place_name}</b> (${fmtDurSec(p.duration_s)})</div>`,
            direction: "top",
          }
        });
        mapInstance.add(marker);
        overlays.push(marker);
      }
    });
    if (overlays.length) mapInstance.setFitView(overlays);
  }

  document.getElementById("btnMapMatched").addEventListener("click", () => {
    mapViewMode = "matched";
    document.getElementById("btnMapMatched").className = "btn-primary";
    document.getElementById("btnMapObserved").className = "btn-ghost";
    renderAmap();
  });
  document.getElementById("btnMapObserved").addEventListener("click", () => {
    mapViewMode = "observed";
    document.getElementById("btnMapObserved").className = "btn-primary";
    document.getElementById("btnMapMatched").className = "btn-ghost";
    renderAmap();
  });
  document.getElementById("btnExportGpx").addEventListener("click", () => {
    window.open(`/api/v1/track/${datePicker.value}?fmt=gpx&token=${encodeURIComponent(getToken())}`, "_blank");
  });

  // ---- TAB 3: SETTINGS (XIAOMI BROWSER & LLM) ----
  async function loadSettingsTab() {
    const [miSt, llmSt, places] = await Promise.all([
      api("/api/v1/mihealth/status"),
      api("/api/v1/llm/config"),
      api("/api/v1/places"),
    ]);

    const miBadge = document.getElementById("miAuthBadge");
    if (miSt.configured) {
      miBadge.textContent = `✅ 已绑定 (UID: ${miSt.user_id || "已授权"})`;
      miBadge.className = "badge green";
      document.getElementById("miBanner").classList.add("hidden");
    } else {
      miBadge.textContent = "🔴 未绑定";
      miBadge.className = "badge";
    }

    const c = llmSt.config || {};
    document.getElementById("llmEnabled").checked = !!c.enabled;
    document.getElementById("llmBaseUrl").value = c.base_url || "";
    document.getElementById("llmModel").value = c.model || "";
    document.getElementById("llmKeyMasked").textContent = c.api_key_masked ? `当前已保存: ${c.api_key_masked}` : "尚未保存密钥";

    const pl = places.places || [];
    document.getElementById("savedPlacesList").innerHTML = pl.length
      ? pl.map(p => `<div class="seg-item"><b>📍 ${p.label}</b> · 半径 ${p.radius_m}m (${p.gcj_lat.toFixed(4)}, ${p.gcj_lon.toFixed(4)})</div>`).join("")
      : `<div class="hint">暂无常去地点，可在“今日全景”停留卡片点击“改名/设围栏”一键添加</div>`;
  }

  let miBusy = false;
  let miPollTimer = null;

  function stopMiPoll() {
    if (miPollTimer) {
      clearInterval(miPollTimer);
      miPollTimer = null;
    }
  }

  function ensureMiPoll() {
    if (miPollTimer) return;
    miPollTimer = setInterval(async () => {
      const wrap = document.getElementById("miBrowserWrap");
      const onSettings = document.getElementById("tab-settings").classList.contains("active");
      if (miBusy || !onSettings || wrap.classList.contains("hidden")) return;
      try {
        const res = await api("/api/v1/mihealth/browser/view");
        if (res.logged_in || res.screenshot) applyMiBrowserResp(res);
      } catch (_e) { /* ignore transient poll */ }
    }, 2500);
  }

  function applyMiBrowserResp(res) {
    const msgEl = document.getElementById("miStatusMsg");
    if (res.logged_in) {
      stopMiPoll();
      document.getElementById("miBrowserWrap").classList.add("hidden");
      msgEl.innerHTML = `<b style="color:#059669">🎉 ${res.message}</b>`;
      loadSettingsTab();
      setTimeout(loadOverview, 4000);
      return;
    }
    if (res.screenshot) {
      document.getElementById("miBrowserWrap").classList.remove("hidden");
      document.getElementById("miBrowserImg").src = res.screenshot;
      ensureMiPoll();
    } else if (res.active === false) {
      stopMiPoll();
    }
    if (res.error) msgEl.textContent = "提示：" + res.error;
  }

  async function launchMiBrowser(mode) {
    const qrBtn = document.getElementById("btnMiStartQr");
    const smsBtn = document.getElementById("btnMiStartBrowser");
    qrBtn.disabled = true;
    smsBtn.disabled = true;
    miBusy = true;
    document.getElementById("miStatusMsg").textContent =
      mode === "qrcode" ? "⏳ 正在带官方签名拉取小米扫码二维码，请稍候 3 秒…" : "⏳ 正在打开小米官方短信登录页，请稍候 3 秒…";
    try {
      const res = await api("/api/v1/mihealth/browser/start", {
        method: "POST",
        json: {
          phone: document.getElementById("miPhoneInput").value.trim(),
          mode: mode,
        }
      });
      document.getElementById("miStatusMsg").textContent =
        mode === "qrcode"
          ? "✅ 二维码已生成！请用小米手机「设置 → 小米账号 → 右上角扫码」扫下方二维码并点确认，页面会自动完成绑定"
          : "✅ 短信页已就绪：请直接点击下方画面中的「获取验证码」，收到短信后填入上方输入框再点「登录」";
      applyMiBrowserResp(res);
    } catch (e) {
      document.getElementById("miStatusMsg").textContent = "启动失败：" + e.message;
    } finally {
      miBusy = false;
      qrBtn.disabled = false;
      smsBtn.disabled = false;
    }
  }

  document.getElementById("btnMiStartQr").addEventListener("click", () => launchMiBrowser("qrcode"));
  document.getElementById("btnMiStartBrowser").addEventListener("click", () => launchMiBrowser("sms"));

  document.getElementById("miBrowserImg").addEventListener("click", async (ev) => {
    if (miBusy) return;
    const img = ev.currentTarget;
    const rect = img.getBoundingClientRect();
    // Map rendered CSS size back to 520x720 Chrome viewport
    const x = ((ev.clientX - rect.left) / rect.width) * 520;
    const y = ((ev.clientY - rect.top) / rect.height) * 720;
    miBusy = true;
    document.getElementById("miStatusMsg").textContent = "⏳ 已发送点击，正在刷新页面…";
    try {
      const res = await api("/api/v1/mihealth/browser/click", { method: "POST", json: { x, y } });
      if (!res.logged_in && !res.error) {
        document.getElementById("miStatusMsg").textContent = "✅ 点击已生效";
      }
      applyMiBrowserResp(res);
    } finally {
      miBusy = false;
    }
  });

  async function submitMiCodeInput() {
    const txt = document.getElementById("miCodeInput").value.trim();
    if (!txt || miBusy) return;
    miBusy = true;
    document.getElementById("miStatusMsg").textContent = "⏳ 正在填入验证码…";
    try {
      const res = await api("/api/v1/mihealth/browser/type", {
        method: "POST",
        json: { text: txt, press_enter: false }
      });
      document.getElementById("miCodeInput").value = "";
      if (!res.logged_in && !res.error) {
        document.getElementById("miStatusMsg").textContent = "✅ 验证码已填入网页！请点击下方网页画面中的橙色「登录」按钮";
      }
      applyMiBrowserResp(res);
    } finally {
      miBusy = false;
    }
  }

  document.getElementById("btnMiSendText").addEventListener("click", submitMiCodeInput);
  document.getElementById("miCodeInput").addEventListener("keydown", (ev) => {
    if (ev.key === "Enter") {
      ev.preventDefault();
      submitMiCodeInput();
    }
  });

  document.getElementById("btnMiRefreshView").addEventListener("click", async () => {
    if (miBusy) return;
    const res = await api("/api/v1/mihealth/browser/view");
    applyMiBrowserResp(res);
  });

  document.getElementById("btnMiSyncNow").addEventListener("click", async () => {
    document.getElementById("miStatusMsg").textContent = "正在从小米运动健康云端增量拉取…";
    const res = await api("/api/v1/mihealth/sync?days=30", { method: "POST" });
    document.getElementById("miStatusMsg").textContent = res.ok
      ? `✅ 同步完成：运动 ${res.workouts_imported} 条、睡眠 ${res.sleep_imported} 晚、分钟级指标 ${res.timeseries_points} 点`
      : `同步未成功：${res.reason || res.error}`;
    loadOverview();
  });

  document.getElementById("btnSaveLlm").addEventListener("click", async () => {
    const res = await api("/api/v1/llm/config", {
      method: "POST",
      json: {
        base_url: document.getElementById("llmBaseUrl").value.trim(),
        model: document.getElementById("llmModel").value.trim(),
        enabled: document.getElementById("llmEnabled").checked,
        api_key: document.getElementById("llmApiKey").value.trim() || null
      }
    });
    document.getElementById("llmApiKey").value = "";
    document.getElementById("llmTestResult").textContent = "✅ 模型配置已保存并立即生效！";
    loadSettingsTab();
  });

  document.getElementById("btnTestLlm").addEventListener("click", async () => {
    document.getElementById("llmTestResult").textContent = "正在连接大模型测试…";
    const res = await api("/api/v1/llm/test", { method: "POST" });
    document.getElementById("llmTestResult").textContent = res.ok
      ? `✅ 连接成功 (${res.model}) · 耗时 ${res.latency_ms} ms · 回复: ${res.reply}`
      : `❌ 连接失败: ${res.error}`;
  });

  initConfig().then(loadOverview);
})();
