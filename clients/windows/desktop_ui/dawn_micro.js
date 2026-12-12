/* ============================================================================
 * DawnUI Micro-Interaction Engine for KnowMe Desktop Cockpit (v2.1)
 * Adapted from csuyincs-creator/dawnui (Plain HTML/CSS/JS, Zero Dependencies)
 * License: PolyForm Noncommercial 1.0.0 (Personal Self-Hosted Use)
 *
 * Includes 9 Instrument & Elastic Micro-Interactions:
 *   1. Sub-stepped 240Hz UIKit/SwiftUI Damped Spring + On-Demand 0%-Idle rAF Clock
 *   2. Worm-Stretch Leading/Trailing Elastic Pills (Vertical Rail & Horizontal SegTabs)
 *   3. Mechanical Directional Slot-Machine Counter Roll (KPIs & Timers)
 *   4. 07-32 Shortcut Reveal (Hold Alt 0.35s -> 3D physical keycaps rise over controls)
 *   5. 07-04 Weber-Fechner Logarithmic Magnetic Detent Duration Slider (5m -> 12h Pause)
 *   6. 07-30 Aircraft 3D Flip-Up Guarded Switch with 4s Perimeter Countdown (Privacy Eraser)
 *   7. 07-34 Non-Shifting Undoable Dismiss Chips with FLIP Gap Collapse (Privacy Blacklist)
 *   8. 07-06 Interactive 360-Degree Radial Ring Dial (5m -> 90m Pomodoro Focus Timer)
 *   9. 07-18 Letter-by-Letter Esc Rewind & Draw-Check Feedback + Damped Vernier Laser
 * ============================================================================ */
(() => {
  "use strict";

  const TAU = Math.PI * 2;
  const SPRING_EASE = "cubic-bezier(.22,1,.36,1)";
  const FAST_EASE = "cubic-bezier(.5,0,.2,1)";
  const clamp = (x, a = 0, b = 1) => Math.max(a, Math.min(b, x));
  const lerp = (a, b, t) => a + (b - a) * t;
  const smooth = (a, b, x) => {
    const t = clamp((x - a) / (b - a));
    return t * t * (3 - 2 * t);
  };
  const reducedMotion = () => window.matchMedia && window.matchMedia("(prefers-reduced-motion: reduce)").matches;

  /* 1. Damped Spring (240Hz internal sub-stepping, continuous velocity retargeting) */
  class Spring {
    constructor(v = 0, response = 0.28, damping = 0.82) {
      this.v = this.t = v;
      this.vel = 0;
      this.tune(response, damping);
    }
    tune(response, damping) {
      this.k = (TAU / response) ** 2;
      this.c = 2 * damping * TAU / response;
      return this;
    }
    to(t, vel) {
      this.t = t;
      if (vel !== undefined) this.vel = vel;
      wakeClock();
      return this;
    }
    jump(v) {
      this.v = this.t = v;
      this.vel = 0;
      return this;
    }
    step(dt) {
      if (reducedMotion()) return this.jump(this.t).v;
      if (this.v === this.t && this.vel === 0) return this.v;
      const n = Math.max(1, Math.ceil(dt * 240));
      const h = dt / n;
      for (let i = 0; i < n; i++) {
        this.vel += (-this.k * (this.v - this.t) - this.c * this.vel) * h;
        this.v += this.vel * h;
      }
      const eps = Math.max(1, Math.abs(this.t)) * 2.5e-4;
      if (Math.abs(this.v - this.t) < eps && Math.abs(this.vel) < eps * 10) {
        this.v = this.t;
        this.vel = 0;
      }
      return this.v;
    }
    get rest() {
      return this.v === this.t && this.vel === 0;
    }
  }

  /* On-Demand Animation Clock: runs at monitor refresh rate ONLY while tasks are active */
  const activeTasks = new Set();
  let rafId = null;
  let lastTs = null;

  function tickLoop(nowMs) {
    const nowS = nowMs / 1000;
    const dt = lastTs == null ? 1 / 60 : clamp(nowS - lastTs, 0.001, 0.05);
    lastTs = nowS;

    for (const fn of [...activeTasks]) {
      const keepGoing = fn(dt, nowS);
      if (keepGoing === false) activeTasks.delete(fn);
    }

    if (activeTasks.size > 0) {
      rafId = requestAnimationFrame(tickLoop);
    } else {
      rafId = null;
      lastTs = null;
    }
  }

  function addFrameTask(fn) {
    activeTasks.add(fn);
    wakeClock();
  }

  function wakeClock() {
    if (rafId == null && activeTasks.size > 0) {
      rafId = requestAnimationFrame(tickLoop);
    }
  }

  /* 2. Directional Slot-Machine Counter Roll (DawnUI kit.js roll) */
  function rollText(el, nextText, dir = 1) {
    if (!el) return;
    const str = String(nextText ?? "");
    if (el._dawnVal === str) return;
    const prevStr = el._dawnVal;
    el._dawnVal = str;

    if (reducedMotion() || prevStr === undefined) {
      el.textContent = str;
      return;
    }

    el.classList.add("dawn-roll-host");
    const oldSpan = el.querySelector(".dawn-roll-curr");
    const newSpan = document.createElement("span");
    newSpan.className = "dawn-roll-curr";
    newSpan.textContent = str;

    if (oldSpan) {
      oldSpan.className = "dawn-roll-exit";
      oldSpan.animate(
        [
          { transform: "translateY(0)", opacity: 1 },
          { transform: `translateY(${-dir * 68}%)`, opacity: 0 },
        ],
        { duration: 190, easing: "ease-in", fill: "forwards" }
      ).onfinish = () => oldSpan.remove();
    } else {
      el.textContent = "";
    }

    el.appendChild(newSpan);
    newSpan.animate(
      [
        { transform: `translateY(${dir * 68}%)`, opacity: 0 },
        { transform: "translateY(0)", opacity: 1 },
      ],
      { duration: 250, easing: "cubic-bezier(.2,.8,.2,1)" }
    );
  }

  /* 3. Worm-Stretch Elastic Pills (Horizontal & Vertical leading/trailing edge physics) */
  function stretchHorizontal(pill, leftPx, rightPx, dir, fast = 0.22, slow = 0.42) {
    if (!pill) return;
    if (reducedMotion()) {
      pill.style.transition = "none";
      pill.style.left = `${leftPx}px`;
      pill.style.right = `${rightPx}px`;
      return;
    }
    const lead = dir >= 0 ? "right" : "left";
    const trail = dir >= 0 ? "left" : "right";
    pill.style.transition = `${lead} ${fast}s ${FAST_EASE}, ${trail} ${slow}s ${SPRING_EASE} 0.04s`;
    pill.style.left = `${leftPx}px`;
    pill.style.right = `${rightPx}px`;
  }

  function stretchVertical(pill, topPx, bottomPx, dir, fast = 0.20, slow = 0.42) {
    if (!pill) return;
    pill.style.height = "auto";
    pill.style.transform = "none";
    if (reducedMotion()) {
      pill.style.transition = "none";
      pill.style.top = `${topPx}px`;
      pill.style.bottom = `${bottomPx}px`;
      return;
    }
    const lead = dir >= 0 ? "bottom" : "top";
    const trail = dir >= 0 ? "top" : "bottom";
    pill.style.transition = `${lead} ${fast}s ${FAST_EASE}, ${trail} ${slow}s ${SPRING_EASE} 0.045s`;
    pill.style.top = `${topPx}px`;
    pill.style.bottom = `${bottomPx}px`;
  }

  function updateRailWorm(menuEl, pillEl, targetIdx, prevIdx) {
    if (!menuEl || !pillEl) return;
    const buttons = [...menuEl.querySelectorAll(".nav-item")];
    const btn = buttons[targetIdx];
    if (!btn) return;
    const totalH = menuEl.offsetHeight;
    const topPx = btn.offsetTop;
    const bottomPx = Math.max(0, totalH - (topPx + btn.offsetHeight));
    const dir = targetIdx >= prevIdx ? 1 : -1;
    stretchVertical(pillEl, topPx, bottomPx, dir);
  }

  function enhanceSegGroups() {
    document.querySelectorAll(".seg-group").forEach((grp) => {
      if (grp.dataset.dawnSeg === "1") return;
      grp.dataset.dawnSeg = "1";
      grp.classList.add("dawn-seg-host");
      const pill = document.createElement("i");
      pill.className = "dawn-seg-pill";
      grp.prepend(pill);

      const buttons = [...grp.querySelectorAll(".seg-btn")];
      let lastIdx = Math.max(0, buttons.findIndex((b) => b.classList.contains("is-on")));

      const syncPill = (nextIdx, animate) => {
        const btn = buttons[nextIdx];
        if (!btn) return;
        const w = grp.clientWidth;
        const l = btn.offsetLeft;
        const r = Math.max(2, w - (l + btn.offsetWidth));
        if (!animate || w === 0) {
          pill.style.transition = "none";
          pill.style.left = `${l}px`;
          pill.style.right = `${r}px`;
        } else {
          stretchHorizontal(pill, l, r, nextIdx >= lastIdx ? 1 : -1);
        }
        lastIdx = nextIdx;
      };

      buttons.forEach((btn, idx) => {
        btn.addEventListener("click", () => {
          requestAnimationFrame(() => syncPill(idx, true));
        });
      });

      const ro = new ResizeObserver(() => {
        const activeIdx = Math.max(0, buttons.findIndex((b) => b.classList.contains("is-on")));
        syncPill(activeIdx, false);
      });
      ro.observe(grp);
      requestAnimationFrame(() => syncPill(lastIdx, false));
    });
  }

  /* 4. DawnUI 07-32: Shortcut Reveal (Hold Alt 0.35s -> 3D keycaps rise above tools) */
  function initShortcutReveal() {
    const bindings = [
      { sel: '.nav-item[data-idx="0"]', cap: "Alt 1" },
      { sel: '.nav-item[data-idx="1"]', cap: "Alt 2" },
      { sel: '.nav-item[data-idx="2"]', cap: "Alt 3" },
      { sel: '.nav-item[data-idx="3"]', cap: "Alt 4" },
      { sel: '.nav-item[data-idx="4"]', cap: "Alt 5" },
      { sel: '.nav-item[data-idx="5"]', cap: "Alt 6" },
      { sel: "#btnToggleRail", cap: "Ctrl B" },
      { sel: "#btnPrevDay", cap: "Alt ←" },
      { sel: "#btnNextDay", cap: "Alt →" },
      { sel: "#btnOpenCmdPalette", cap: "Ctrl K" },
    ];

    const capEls = [];
    bindings.forEach(({ sel, cap }) => {
      const host = document.querySelector(sel);
      if (!host) return;
      host.classList.add("dawn-kc-anchor");
      const badge = document.createElement("span");
      badge.className = "dawn-keycap";
      badge.textContent = cap;
      badge.dataset.cap = cap;
      host.appendChild(badge);
      capEls.push(badge);
    });

    let altHeld = false;
    let comboUsed = false;
    let timer = null;

    const hideCaps = () => {
      altHeld = false;
      comboUsed = false;
      if (timer) {
        clearTimeout(timer);
        timer = null;
      }
      document.documentElement.classList.remove("dawn-reveal-keys");
    };

    document.addEventListener("keydown", (e) => {
      if (e.key === "Alt") {
        if (!altHeld) {
          altHeld = true;
          comboUsed = false;
          timer = setTimeout(() => {
            if (altHeld && !comboUsed) {
              document.documentElement.classList.add("dawn-reveal-keys");
            }
          }, 340);
        }
      } else if (altHeld) {
        comboUsed = true;
        // Depress matching keycap briefly if already revealed
        const matchLabel = e.key === "ArrowLeft" ? "Alt ←" : e.key === "ArrowRight" ? "Alt →" : `Alt ${e.key}`;
        const hit = capEls.find((c) => c.dataset.cap === matchLabel);
        if (hit) {
          hit.classList.add("is-pressed");
          setTimeout(() => hit.classList.remove("is-pressed"), 150);
        }
      }
    });

    document.addEventListener("keyup", (e) => {
      if (e.key === "Alt") hideCaps();
    });
    window.addEventListener("blur", hideCaps);
  }

  /* 5. DawnUI 07-04: Logarithmic Magnetic Detent Duration Slider (Pause Collector 5m -> 12h) */
  function createLogDurationSlider(container, { onApplyPause, onResume }) {
    if (!container) return null;
    const MIN = 5;
    const MAX = 720; // 12 hours
    const LN0 = Math.log(MIN);
    const LN1 = Math.log(MAX);
    const DETENTS = [
      { m: 15, label: "15分" },
      { m: 30, label: "30分" },
      { m: 60, label: "1小时" },
      { m: 120, label: "2小时" },
      { m: 240, label: "4小时" },
      { m: 480, label: "8小时" },
    ];

    const tOf = (m) => (Math.log(clamp(m, MIN, MAX)) - LN0) / (LN1 - LN0);
    const mOf = (t) => Math.exp(lerp(LN0, LN1, clamp(t, 0, 1)));
    const niceMins = (raw) => {
      if (raw < 60) return Math.max(MIN, Math.round(raw / 5) * 5);
      if (raw < 240) return Math.round(raw / 15) * 15;
      return Math.round(raw / 30) * 30;
    };
    const fmtHuman = (mm) => {
      if (mm < 60) return `${mm} 分钟`;
      const h = Math.floor(mm / 60);
      const r = mm % 60;
      return r > 0 ? `${h} 小时 ${r} 分` : `${h} 小时`;
    };
    const fmtResumeAt = (mm) => {
      const d = new Date(Date.now() + mm * 60000);
      return `→ 预计 ${String(d.getHours()).padStart(2, "0")}:${String(d.getMinutes()).padStart(2, "0")} 自动恢复采集`;
    };

    container.innerHTML = `
      <div class="dawn-ld-card">
        <div class="dawn-ld-head">
          <div>
            <span class="dawn-ld-caption">对数刻度磁吸暂停时长 (拖动滑块自动吸附常用档位)</span>
            <div class="dawn-ld-readout-row">
              <strong class="dawn-ld-big" id="dawnLdBig">30 分钟</strong>
              <span class="dawn-ld-until" id="dawnLdUntil"></span>
            </div>
          </div>
          <div class="dawn-ld-actions">
            <button type="button" class="btn-primary btn-sm" id="dawnLdApplyBtn">按此时长暂停</button>
            <button type="button" class="btn-subtle btn-sm" id="dawnLdResumeBtn">立即恢复记录</button>
          </div>
        </div>
        <div class="dawn-ld-track-stage" id="dawnLdStage" tabindex="0" role="slider" aria-label="暂停采集时长">
          <div class="dawn-ld-rail"></div>
          <div class="dawn-ld-fill" id="dawnLdFill"></div>
          ${DETENTS.map(
            (d, i) => `
            <button type="button" class="dawn-ld-tick" data-idx="${i}" style="left:${(tOf(d.m) * 100).toFixed(2)}%">
              <i></i><span>${d.label}</span>
            </button>`
          ).join("")}
          <div class="dawn-ld-thumb" id="dawnLdThumb"></div>
        </div>
      </div>
    `;

    const stage = container.querySelector("#dawnLdStage");
    const fill = container.querySelector("#dawnLdFill");
    const thumb = container.querySelector("#dawnLdThumb");
    const bigEl = container.querySelector("#dawnLdBig");
    const untilEl = container.querySelector("#dawnLdUntil");
    const ticks = [...container.querySelectorAll(".dawn-ld-tick")];

    let mins = 30;
    let dragging = false;
    const sp = new Spring(tOf(mins), 0.22, 0.82);

    const paintFrame = () => {
      const pct = clamp(sp.v, 0, 1) * 100;
      thumb.style.left = `${pct.toFixed(3)}%`;
      fill.style.width = `${pct.toFixed(3)}%`;
      thumb.classList.toggle("is-drag", dragging);
      thumb.classList.toggle("is-mag", DETENTS.some((d) => d.m === mins));
      ticks.forEach((tk, idx) => {
        tk.classList.toggle("is-on", DETENTS[idx].m === mins);
        tk.classList.toggle("is-past", DETENTS[idx].m < mins);
      });
    };

    const syncSpringLoop = () => {
      addFrameTask((dt) => {
        sp.step(dt);
        paintFrame();
        return !sp.rest || dragging;
      });
    };

    const updateReadout = (prevM) => {
      rollText(bigEl, fmtHuman(mins), mins >= prevM ? 1 : -1);
      untilEl.textContent = fmtResumeAt(mins);
      stage.setAttribute("aria-valuetext", fmtHuman(mins));
    };

    const resolveFromClientX = (clientX) => {
      const rect = stage.getBoundingClientRect();
      const w = Math.max(1, rect.width);
      const rawT = clamp((clientX - rect.left) / w, 0, 1);
      let snapIdx = -1;
      let bestPx = 11; // 11px magnetic capture radius
      DETENTS.forEach((d, idx) => {
        const dx = Math.abs(tOf(d.m) * w - (clientX - rect.left));
        if (dx < bestPx) {
          bestPx = dx;
          snapIdx = idx;
        }
      });
      if (snapIdx >= 0) {
        const detM = DETENTS[snapIdx].m;
        const magT = lerp(rawT, tOf(detM), smooth(11, 2.5, bestPx));
        return { m: detM, t: magT };
      }
      const rounded = clamp(niceMins(mOf(rawT)), MIN, MAX);
      return { m: rounded, t: rawT };
    };

    ticks.forEach((tk) => {
      tk.addEventListener("click", (e) => {
        e.stopPropagation();
        const prev = mins;
        mins = DETENTS[Number(tk.dataset.idx)].m;
        sp.to(tOf(mins));
        updateReadout(prev);
        syncSpringLoop();
      });
    });

    stage.addEventListener("pointerdown", (e) => {
      if (e.target.closest(".dawn-ld-tick")) return;
      dragging = true;
      try {
        stage.setPointerCapture(e.pointerId);
      } catch (_e) {}
      const prev = mins;
      const r = resolveFromClientX(e.clientX);
      mins = r.m;
      sp.to(r.t);
      updateReadout(prev);
      syncSpringLoop();
    });

    stage.addEventListener("pointermove", (e) => {
      if (!dragging) return;
      const prev = mins;
      const r = resolveFromClientX(e.clientX);
      mins = r.m;
      sp.jump(r.t);
      if (mins !== prev) updateReadout(prev);
      paintFrame();
    });

    const endDrag = () => {
      if (!dragging) return;
      dragging = false;
      sp.to(tOf(mins));
      syncSpringLoop();
    };
    stage.addEventListener("pointerup", endDrag);
    stage.addEventListener("pointercancel", endDrag);

    stage.addEventListener("keydown", (e) => {
      if (e.key !== "ArrowRight" && e.key !== "ArrowLeft") return;
      e.preventDefault();
      const prev = mins;
      const dir = e.key === "ArrowRight" ? 1 : -1;
      const detList = DETENTS.map((d) => d.m);
      mins = dir > 0 ? detList.find((x) => x > mins) ?? MAX : [...detList].reverse().find((x) => x < mins) ?? MIN;
      sp.to(tOf(mins));
      updateReadout(prev);
      syncSpringLoop();
    });

    container.querySelector("#dawnLdApplyBtn").addEventListener("click", () => {
      if (onApplyPause) onApplyPause(mins);
    });
    container.querySelector("#dawnLdResumeBtn").addEventListener("click", () => {
      if (onResume) onResume();
    });

    updateReadout(mins);
    paintFrame();
    return { getMinutes: () => mins };
  }

  /* 6. DawnUI 07-30: 3D Flip-Up Aircraft Safety Guarded Eraser (4s Perimeter Countdown) */
  function createGuardedEraser(container, { onErase }) {
    if (!container) return null;
    const OPEN_SECS = 4.0;
    let selectedMins = 15;
    let guardOpen = false;
    let closeAtS = 0;

    container.innerHTML = `
      <div class="dawn-gs-wrap">
        <div class="dawn-gs-info">
          <div class="sub-heading">隐私时间橡皮擦 · 座舱防误触保险开关</div>
          <div class="help-copy" id="dawnGsHint">先选择回溯抹除范围，再掀开右侧透明防误触护盖（4 秒未操作自动合上）</div>
          <div class="seg-group" id="dawnEraseScopeSeg" style="margin-top:6px">
            <button type="button" class="seg-btn is-on" data-em="15">近 15 分钟</button>
            <button type="button" class="seg-btn" data-em="60">近 1 小时</button>
            <button type="button" class="seg-btn" data-em="180">近 3 小时</button>
          </div>
        </div>

        <div class="dawn-gs-housing" id="dawnGsHousing">
          <div class="dawn-gs-hazard">
            <button type="button" class="dawn-gs-fire-btn" id="dawnGsFireBtn" tabindex="-1">
              <span>确认抹除</span>
            </button>
          </div>
          <i class="dawn-gs-hinge"></i>
          <button type="button" class="dawn-gs-cover" id="dawnGsCover" aria-label="掀开防误触保险护盖">
            <svg class="dawn-gs-ring" viewBox="0 0 116 46" preserveAspectRatio="none">
              <rect x="1.5" y="1.5" width="113" height="43" rx="8" pathLength="1" stroke-dasharray="0 1" id="dawnGsRect" />
            </svg>
            <span class="dawn-gs-cover-lbl">掀开保险护盖</span>
          </button>
        </div>
      </div>
    `;

    const cover = container.querySelector("#dawnGsCover");
    const fireBtn = container.querySelector("#dawnGsFireBtn");
    const rectSvg = container.querySelector("#dawnGsRect");
    const hintEl = container.querySelector("#dawnGsHint");

    container.querySelectorAll("#dawnEraseScopeSeg .seg-btn").forEach((btn) => {
      btn.addEventListener("click", () => {
        container.querySelectorAll("#dawnEraseScopeSeg .seg-btn").forEach((b) => b.classList.remove("is-on"));
        btn.classList.add("is-on");
        selectedMins = Number(btn.dataset.em);
        if (guardOpen) {
          hintEl.textContent = `护盖已掀开：点击红色「确认抹除」立即清除最近 ${selectedMins >= 60 ? selectedMins / 60 + " 小时" : selectedMins + " 分钟"} 本机记录`;
        }
      });
    });

    const closeGuard = () => {
      guardOpen = false;
      cover.classList.remove("is-lifted");
      fireBtn.tabIndex = -1;
      rectSvg.setAttribute("stroke-dasharray", "0 1");
      hintEl.textContent = "先选择回溯抹除范围，再掀开右侧透明防误触护盖（4 秒未操作自动合上）";
    };

    const liftGuard = () => {
      guardOpen = true;
      const nowS = performance.now() / 1000;
      closeAtS = nowS + OPEN_SECS;
      cover.classList.add("is-lifted");
      fireBtn.tabIndex = 0;
      const label = selectedMins >= 60 ? `${selectedMins / 60} 小时` : `${selectedMins} 分钟`;
      hintEl.textContent = `护盖已掀开：点击红色按钮立即抹除近 ${label} 记录，否则护盖将自动合拢`;

      addFrameTask((_dt, curS) => {
        if (!guardOpen) return false;
        const rem = closeAtS - curS;
        if (rem <= 0) {
          closeGuard();
          return false;
        }
        rectSvg.setAttribute("stroke-dasharray", `${clamp(rem / OPEN_SECS, 0, 1).toFixed(3)} 1`);
        return true;
      });
    };

    cover.addEventListener("click", () => {
      if (!guardOpen) liftGuard();
      else closeGuard();
    });

    fireBtn.addEventListener("click", async () => {
      if (!guardOpen) return;
      const minsToErase = selectedMins;
      fireBtn.classList.add("is-fired");
      setTimeout(() => {
        fireBtn.classList.remove("is-fired");
        closeGuard();
      }, 280);
      if (onErase) await onErase(minsToErase);
    });
  }

  /* 7. DawnUI 07-34: Non-Shifting Undoable Dismiss Chips with FLIP Gap Collapse */
  function renderDismissChips(container, items, onCommitList, emptyHint) {
    if (!container) return;
    if (!items || !items.length) {
      container.innerHTML = `<span class="help-copy" style="margin:0">${emptyHint}</span>`;
      return;
    }

    const UNDO_SECS = 3.8;
    const stateList = items.map((text) => ({ text, slot: false, removedAt: 0, el: null }));
    let pointerInside = false;

    container.innerHTML = "";
    const commitActiveList = () => {
      const active = stateList.filter((it) => !it.slot).map((it) => it.text);
      if (onCommitList) onCommitList(active);
    };

    const buildNormalHtml = (txt) => `
      <span class="dawn-chip-txt">${txt.replace(/&/g, "&amp;").replace(/</g, "&lt;")}</span>
      <button type="button" class="dawn-chip-x" title="移除">×</button>
    `;

    const collapseExpired = () => {
      const expired = stateList.filter((it) => it.slot && performance.now() / 1000 - it.removedAt >= UNDO_SECS);
      if (!expired.length) return;

      // Measure first positions for FLIP glide
      const survivors = stateList.filter((it) => !expired.includes(it));
      const firstRects = new Map(survivors.map((it) => [it.el, it.el.getBoundingClientRect()]));

      expired.forEach((it) => {
        it.el.remove();
        const idx = stateList.indexOf(it);
        if (idx >= 0) stateList.splice(idx, 1);
      });

      if (!stateList.length) {
        container.innerHTML = `<span class="help-copy" style="margin:0">${emptyHint}</span>`;
        return;
      }

      if (!reducedMotion()) {
        survivors.forEach((it) => {
          const f = firstRects.get(it.el);
          const l = it.el.getBoundingClientRect();
          if (f && (Math.abs(f.left - l.left) > 0.5 || Math.abs(f.top - l.top) > 0.5)) {
            it.el.animate(
              [{ transform: `translate(${f.left - l.left}px, ${f.top - l.top}px)` }, { transform: "none" }],
              { duration: 320, easing: "cubic-bezier(.2,.8,.2,1)" }
            );
          }
        });
      }
    };

    stateList.forEach((item) => {
      const chip = document.createElement("span");
      chip.className = "dawn-chip";
      chip.innerHTML = buildNormalHtml(item.text);
      item.el = chip;

      const bindRemove = () => {
        chip.querySelector(".dawn-chip-x")?.addEventListener("click", (e) => {
          e.stopPropagation();
          const fixedW = Math.max(66, Math.round(chip.getBoundingClientRect().width));
          item.slot = true;
          item.removedAt = performance.now() / 1000;
          chip.style.width = `${fixedW}px`;
          chip.classList.add("is-slot");
          chip.innerHTML = `<span class="dawn-chip-undo">↺ 撤销</span><b class="dawn-chip-drain"></b>`;
          commitActiveList();

          addFrameTask((_dt, nowS) => {
            if (!item.slot || !chip.isConnected) return false;
            const u = clamp((nowS - item.removedAt) / UNDO_SECS, 0, 1);
            const bar = chip.querySelector(".dawn-chip-drain");
            if (bar) bar.style.transform = `scaleX(${(1 - u).toFixed(3)})`;
            if (u >= 1 && !pointerInside) {
              collapseExpired();
              return false;
            }
            return true;
          });
        });
      };

      chip.addEventListener("click", () => {
        if (!item.slot) return;
        item.slot = false;
        chip.style.width = "";
        chip.classList.remove("is-slot");
        chip.innerHTML = buildNormalHtml(item.text);
        chip.classList.remove("is-pop");
        void chip.offsetWidth;
        chip.classList.add("is-pop");
        bindRemove();
        commitActiveList();
      });

      bindRemove();
      container.appendChild(chip);
    });

    container.onmouseenter = () => {
      pointerInside = true;
    };
    container.onmouseleave = () => {
      pointerInside = false;
      collapseExpired();
    };
  }

  /* 8. DawnUI 07-06: Interactive 360° Radial Ring Dial for Pomodoro Sprint (5m -> 90m) */
  function createRadialPomodoro(container, { onStart, onStop }) {
    if (!container) return null;
    const SIZE = 112;
    const CX = 56;
    const CY = 56;
    const R = 42;
    const MAX_M = 90;
    const STEP_M = 5;

    const ptOnRing = (mins, rad = R) => {
      const ang = (clamp(mins, 0, MAX_M) / MAX_M) * TAU;
      return [CX + Math.sin(ang) * rad, CY - Math.cos(ang) * rad];
    };

    let ticksSvg = "";
    for (let m = 0; m < MAX_M; m += 5) {
      const major = m % 15 === 0;
      const [x1, y1] = ptOnRing(m, R + 5);
      const [x2, y2] = ptOnRing(m, R + (major ? 9 : 7));
      ticksSvg += `<line x1="${x1.toFixed(1)}" y1="${y1.toFixed(1)}" x2="${x2.toFixed(1)}" y2="${y2.toFixed(1)}" class="dawn-ring-tk ${major ? "is-maj" : ""}" />`;
    }

    container.innerHTML = `
      <div class="dawn-pomo-widget">
        <div class="dawn-ring-stage" id="dawnPomoDial" title="沿圆环拖动指针可自由设定 5~90 分钟冲刺时长">
          <svg width="${SIZE}" height="${SIZE}" viewBox="0 0 ${SIZE} ${SIZE}">
            <circle cx="${CX}" cy="${CY}" r="${R}" class="dawn-ring-trk" />
            ${ticksSvg}
            <path class="dawn-ring-arc" id="dawnPomoArc" />
            <circle class="dawn-ring-knob" id="dawnPomoKnob" r="6" />
          </svg>
          <div class="dawn-ring-center">
            <strong id="dawnPomoClock">25:00</strong>
            <span id="dawnPomoUnit">拖动调时</span>
          </div>
        </div>

        <div class="dawn-pomo-controls">
          <div class="dawn-pomo-presets">
            <button type="button" class="btn-chip" data-pm="25">25m</button>
            <button type="button" class="btn-chip" data-pm="45">45m</button>
            <button type="button" class="btn-chip" data-pm="60">60m</button>
          </div>
          <div class="dawn-pomo-sub" id="dawnPomoDesc">拨动刻度环或点击快捷档开启心流</div>
          <div style="display:flex;gap:8px;margin-top:6px">
            <button type="button" class="btn-primary btn-sm" id="dawnPomoGoBtn">开始专注冲刺</button>
            <button type="button" class="btn-subtle btn-sm" id="dawnPomoStopBtn" hidden>结束</button>
          </div>
        </div>
      </div>
    `;

    const dial = container.querySelector("#dawnPomoDial");
    const arc = container.querySelector("#dawnPomoArc");
    const knob = container.querySelector("#dawnPomoKnob");
    const clockEl = container.querySelector("#dawnPomoClock");
    const unitEl = container.querySelector("#dawnPomoUnit");
    const descEl = container.querySelector("#dawnPomoDesc");
    const goBtn = container.querySelector("#dawnPomoGoBtn");
    const stopBtn = container.querySelector("#dawnPomoStopBtn");

    let targetMins = 25;
    let runningEndMs = 0;
    let dragging = false;
    const sp = new Spring(targetMins, 0.24, 0.84);

    const drawArc = (valMins) => {
      const m = clamp(valMins, 0.2, MAX_M - 0.01);
      const [x0, y0] = ptOnRing(0);
      const [x1, y1] = ptOnRing(m);
      const largeArc = m > MAX_M / 2 ? 1 : 0;
      arc.setAttribute("d", `M ${x0.toFixed(2)} ${y0.toFixed(2)} A ${R} ${R} 0 ${largeArc} 1 ${x1.toFixed(2)} ${y1.toFixed(2)}`);
      knob.setAttribute("cx", x1.toFixed(2));
      knob.setAttribute("cy", y1.toFixed(2));
      knob.setAttribute("r", dragging ? "7.2" : "5.8");
    };

    const syncDialSpring = () => {
      addFrameTask((dt) => {
        sp.step(dt);
        drawArc(sp.v);
        return !sp.rest || dragging;
      });
    };

    const setDialMinutes = (m) => {
      if (runningEndMs > 0) return;
      const next = clamp(Math.round(m / STEP_M) * STEP_M, 5, MAX_M);
      const dir = next >= targetMins ? 1 : -1;
      targetMins = next;
      sp.to(targetMins);
      rollText(clockEl, `${String(targetMins).padStart(2, "0")}:00`, dir);
      syncDialSpring();
    };

    const minsFromEvent = (e) => {
      const rect = dial.getBoundingClientRect();
      const px = e.clientX - rect.left - CX;
      const py = e.clientY - rect.top - CY;
      let ang = Math.atan2(px, -py);
      if (ang < 0) ang += TAU;
      return (ang / TAU) * MAX_M;
    };

    dial.addEventListener("pointerdown", (e) => {
      if (runningEndMs > 0) return;
      dragging = true;
      try {
        dial.setPointerCapture(e.pointerId);
      } catch (_e) {}
      setDialMinutes(minsFromEvent(e));
    });

    dial.addEventListener("pointermove", (e) => {
      if (!dragging || runningEndMs > 0) return;
      setDialMinutes(minsFromEvent(e));
    });

    const stopDrag = () => {
      if (!dragging) return;
      dragging = false;
      syncDialSpring();
    };
    dial.addEventListener("pointerup", stopDrag);
    dial.addEventListener("pointercancel", stopDrag);

    container.querySelectorAll("[data-pm]").forEach((btn) => {
      btn.addEventListener("click", () => {
        if (runningEndMs > 0) runningEndMs = 0;
        setDialMinutes(Number(btn.dataset.pm));
        startSprint();
      });
    });

    const startSprint = () => {
      runningEndMs = Date.now() + targetMins * 60000;
      unitEl.textContent = "心流中";
      descEl.textContent = `${targetMins} 分钟专注倒计时进行中`;
      goBtn.hidden = true;
      stopBtn.hidden = false;
      knob.style.opacity = "0.4";
      if (onStart) onStart(targetMins);
    };

    const stopSprint = (finished = false) => {
      runningEndMs = 0;
      knob.style.opacity = "1";
      goBtn.hidden = false;
      stopBtn.hidden = true;
      unitEl.textContent = finished ? "已达成" : "拖动调时";
      descEl.textContent = finished ? "恭喜完成一轮深度心流冲刺！" : "拨动刻度环或点击快捷档开启心流";
      sp.to(targetMins);
      rollText(clockEl, `${String(targetMins).padStart(2, "0")}:00`, -1);
      syncDialSpring();
      if (!finished && onStop) onStop();
    };

    goBtn.addEventListener("click", startSprint);
    stopBtn.addEventListener("click", () => stopSprint(false));

    drawArc(targetMins);

    return {
      tick() {
        if (runningEndMs <= 0) return;
        const remMs = runningEndMs - Date.now();
        if (remMs <= 0) {
          stopSprint(true);
          return;
        }
        const remMinsFloat = remMs / 60000;
        sp.to(remMinsFloat);
        syncDialSpring();
        const totS = Math.ceil(remMs / 1000);
        const mm = String(Math.floor(totS / 60)).padStart(2, "0");
        const ss = String(totS % 60).padStart(2, "0");
        clockEl.textContent = `${mm}:${ss}`;
      },
      isRunning: () => runningEndMs > 0,
    };
  }

  /* 9. DawnUI 07-18: Letter-by-Letter Esc Rewind on Inline Inputs */
  async function rewindInputTo(inputEl, originalText, onComplete) {
    if (!inputEl) return;
    if (reducedMotion()) {
      inputEl.value = originalText;
      if (onComplete) onComplete();
      return;
    }
    inputEl.disabled = true;
    let cur = inputEl.value;
    const orig = String(originalText || "");
    let prefix = 0;
    while (prefix < cur.length && prefix < orig.length && cur[prefix] === orig[prefix]) {
      prefix++;
    }
    const waitStep = () => new Promise((r) => setTimeout(r, 20));
    while (cur.length > prefix) {
      cur = cur.slice(0, -1);
      inputEl.value = cur;
      await waitStep();
    }
    while (cur.length < orig.length) {
      cur = orig.slice(0, cur.length + 1);
      inputEl.value = cur;
      await waitStep();
    }
    inputEl.disabled = false;
    if (onComplete) onComplete();
  }

  window.DawnUI = {
    Spring,
    addFrameTask,
    rollText,
    stretchHorizontal,
    stretchVertical,
    updateRailWorm,
    enhanceSegGroups,
    initShortcutReveal,
    createLogDurationSlider,
    createGuardedEraser,
    renderDismissChips,
    createRadialPomodoro,
    rewindInputTo,
  };
})();
