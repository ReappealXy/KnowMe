(() => {
  "use strict";
  // Keep the one-time display in its own document, away from the dashboard's map SDK.
  if (window.top !== window.self) return;
  const generate = document.getElementById("generate");
  const revoke = document.getElementById("revoke");
  const status = document.getElementById("status");
  const secret = document.getElementById("routeSecret");
  const code = document.getElementById("routeCode");
  const scope = document.getElementById("scope");
  const scopes = {
    route: "只可读取今天和前 6 天的路线与停留位置。",
    health: "只可查看健康记录、趋势和同步状态，不能访问日记、轨迹和设备记录。",
    life: "可查看健康、设备使用、历史足迹和时间轴，还能读写同步日记、管理常用地点。持码人可访问这些私人数据，请妥善保管。",
  };
  function describe() {
    clearDisplay();
    status.textContent = "";
    document.getElementById("scopeInfo").textContent = scopes[scope.value];
    document.getElementById("instructions").textContent = scope.value === "route"
      ? "在手机「设置 → 高级设置 → 旧版轨迹」粘贴轨迹只读授权码，点「保存并查看」。旧版本入口为「设置 → 电脑轨迹」。"
      : "在手机「设置 → 高级设置 → 独立授权」确认 HTTPS 地址，粘贴下方授权码并连接。1.6.0 入口为「设置 → 手机授权」。";
  }
  let generation = 0;

  function clearDisplay() {
    generation++;
    if (!secret.hidden) status.textContent = "已清除显示，授权仍然有效。";
    code.textContent = "";
    secret.hidden = true;
  }

  async function update(create) {
    if (generate.disabled || document.hidden) return;
    const kind = scope.value;
    const name = scope.selectedOptions[0].textContent;
    const message = create
      ? "确定生成「" + name + "」授权码？同类型旧码会立即失效。\n" + scopes[kind]
      : "确定撤销「" + name + "」授权？此码将立即失效。";
    if (!confirm(message)) return;

    clearDisplay();
    const current = generation;
    scope.disabled = generate.disabled = revoke.disabled = true;
    status.textContent = create ? "正在生成…" : "正在撤销…";
    try {
      const token = (localStorage.getItem("knowme_token") || "").trim();
      if (!token) {
        status.textContent = "请先在私网看板登录，再打开授权管理。";
        return;
      }
      const endpoint = kind === "route" ? "route-token" : "access-token/" + kind;
      const response = await fetch("/api/v1/mobile/" + endpoint, {
        method: create ? "POST" : "DELETE",
        headers: { "X-Token": token },
        cache: "no-store", mode: "same-origin", credentials: "omit", redirect: "error",
      });
      if (response.status === 401) {
        status.textContent = "私网验证失败，请返回看板重新登录。";
        return;
      }
      if (!response.ok) throw new Error();
      const data = await response.json();
      if (data.ok !== true) throw new Error();
      if (!create) {
        status.textContent = data.revoked ? "已撤销「" + name + "」授权。" : "当前没有该类型的有效授权。";
      } else if (current !== generation || document.hidden) {
        status.textContent = "授权码已生成。离开页面后无法再次查看，如有需要请重新生成。";
      } else {
        if (typeof data.token !== "string" || !/^km_(route|health|life)_[A-Za-z0-9_-]{43}$/.test(data.token)
          || !data.token.startsWith("km_" + kind + "_")) throw new Error();
        code.textContent = data.token;
        secret.hidden = false;
        status.textContent = "授权码仅显示这一次。关闭或切换标签页后将清除显示。";
      }
    } catch {
      status.textContent = create
        ? "未能确认生成结果，请检查私网连接后重新生成。"
        : "未能确认撤销结果，请检查私网连接后再次撤销。";
    } finally {
      scope.disabled = generate.disabled = revoke.disabled = false;
    }
  }
  scope.addEventListener("change", describe);
  describe();
  generate.addEventListener("click", () => update(true));
  revoke.addEventListener("click", () => update(false));
  document.getElementById("dismiss").addEventListener("click", clearDisplay);
  document.addEventListener("visibilitychange", () => { if (document.hidden) clearDisplay(); });
  window.addEventListener("pagehide", clearDisplay);
})();
