(() => {
  "use strict";
  // Keep the one-time display in its own document, away from the dashboard's map SDK.
  if (window.top !== window.self) return;
  const generate = document.getElementById("generate");
  const revoke = document.getElementById("revoke");
  const status = document.getElementById("status");
  const secret = document.getElementById("routeSecret");
  const code = document.getElementById("routeCode");
  let generation = 0;

  function clearDisplay() {
    generation++;
    if (!secret.hidden) status.textContent = "已清除显示，授权仍然有效。";
    code.textContent = "";
    secret.hidden = true;
  }

  async function update(create) {
    if (generate.disabled || document.hidden) return;
    const message = create
      ? "确定生成新的轨迹只读授权码？已有授权码会立即失效。"
      : "确定撤销授权？使用此码的手机将无法继续读取电脑轨迹。";
    if (!confirm(message)) return;

    clearDisplay();
    const current = generation;
    generate.disabled = revoke.disabled = true;
    status.textContent = create ? "正在生成…" : "正在撤销…";
    try {
      const token = (localStorage.getItem("knowme_token") || "").trim();
      if (!token) {
        status.textContent = "请先在私网看板登录，再打开授权管理。";
        return;
      }
      const response = await fetch("/api/v1/mobile/route-token", {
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
        status.textContent = data.revoked ? "已撤销手机轨迹授权。" : "当前没有有效的手机轨迹授权。";
      } else if (current !== generation || document.hidden) {
        status.textContent = "授权码已生成。离开页面后无法再次查看，如有需要请重新生成。";
      } else {
        if (typeof data.token !== "string" || !/^km_route_[A-Za-z0-9_-]{43}$/.test(data.token)) throw new Error();
        code.textContent = data.token;
        secret.hidden = false;
        status.textContent = "授权码仅显示这一次。关闭或切换标签页后将清除显示。";
      }
    } catch {
      status.textContent = create
        ? "未能确认生成结果，请检查私网连接后重新生成。"
        : "未能确认撤销结果，请检查私网连接后再次撤销。";
    } finally {
      generate.disabled = revoke.disabled = false;
    }
  }
  generate.addEventListener("click", () => update(true));
  revoke.addEventListener("click", () => update(false));
  document.getElementById("dismiss").addEventListener("click", clearDisplay);
  document.addEventListener("visibilitychange", () => { if (document.hidden) clearDisplay(); });
  window.addEventListener("pagehide", clearDisplay);
})();
