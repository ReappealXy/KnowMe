"use strict";

chrome.runtime.sendMessage({ type: "GET_STATUS" }, (st) => {
  const badge = document.getElementById("statusBadge");
  const dom = document.getElementById("curDomain");
  const tit = document.getElementById("curTitle");
  if (!st || !st.connected) {
    badge.textContent = "桌面端未运行";
    badge.className = "badge off";
    dom.textContent = "等待连接 127.0.0.1:18910";
    tit.textContent = "请确保本机 KnowMe.exe 已启动（托盘常驻即可）";
    return;
  }
  badge.textContent = st.audible ? "音视频防休眠中" : "已连接";
  badge.className = "badge";
  dom.textContent = st.domain || "浏览器页面";
  tit.textContent = st.title || "当前标签页已实时接入 KnowMe";
});
