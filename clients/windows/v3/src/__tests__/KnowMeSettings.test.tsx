import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, expect, it, vi } from "vitest";
import { KnowMeSettings } from "../components/KnowMeSettings";

const km = vi.hoisted(() => vi.fn());
vi.mock("../km", () => ({ km }));

beforeEach(() => {
  km.mockImplementation(async (path: string, body?: object) => {
    if (path === "/api/local/config" && !body) {
      return {ok:true, config:{ write_url:"https://upload.example", private_url:"https://hub.example",
        device_token_set:true, private_token_set:true, hud_enabled:true, blacklist_domains:["example.com"] }};
    }
    if (path === "/api/local/storage_info") return {ok:true, data_dir:"D:\\test", total_bytes:1024, icon_cache_bytes:1024, db_bytes:1024};
    if (path === "/api/local/erase") return {ok:true, erased_local_sessions:3};
    return {ok:true};
  });
});

afterEach(() => {
  cleanup();
  km.mockReset();
});

async function show(title: string) {
  render(<KnowMeSettings state={{paused:false, paused_until_s:0}} refreshState={async () => {}} />);
  fireEvent.click(await screen.findByText(title));
}

it("checks Xiaomi sync only when expanded and submits the 30-day background request", async () => {
  render(<KnowMeSettings state={null} refreshState={async () => {}} />);
  const group = await screen.findByText("小米运动健康");
  expect(km.mock.calls.some(([path]) => path.includes("mihealth"))).toBe(false);
  fireEvent.click(group);
  await waitFor(() => expect(screen.getByText("同步近 30 天")).toBeEnabled());
  fireEvent.click(screen.getByText("同步近 30 天"));
  expect(await screen.findByText("小米健康同步完成")).toBeVisible();
  expect(km).toHaveBeenCalledWith("/api/remote/mihealth/sync?days=30&background=true",{});
});

it("keeps the hub's stored tokens unless a change is explicit", async () => {
  await show("私有中枢与同步");
  expect(screen.getByLabelText("私有令牌")).toHaveValue("");
  fireEvent.click(screen.getByText("保存中枢连接"));
  expect(await screen.findByText("已保存中枢连接")).toBeInTheDocument();
  expect(km).toHaveBeenCalledWith("/api/local/config", {
    private_url:"https://hub.example", write_url:"https://upload.example",
  });
  fireEvent.click(screen.getByLabelText("清除设备令牌"));
  fireEvent.click(screen.getByText("保存中枢连接"));
  await waitFor(() => expect(km).toHaveBeenCalledWith("/api/local/config", {
    private_url:"https://hub.example", write_url:"https://upload.example", device_token:"",
  }));
});

it("normalizes the privacy list and keeps the HUD preference independent of sync credentials", async () => {
  await show("悬浮窗、影音与隐私屏蔽");
  fireEvent.change(screen.getByLabelText("屏蔽域名"), {target:{value:"EXAMPLE.com\n example.com，docs.example.com"}});
  fireEvent.click(screen.getByLabelText("显示悬浮窗"));
  fireEvent.click(screen.getByText("保存记录偏好"));
  await waitFor(() => expect(km).toHaveBeenCalledWith("/api/local/config", {
    hud_enabled:false, media_limit_min:120, blacklist_exes:[], blacklist_domains:["example.com","docs.example.com"],
    blacklist_keywords:[],
  }));
});

it("requires confirmation every time and never reuses the remote erase choice", async () => {
  await show("暂停与擦除");
  const remote = screen.getByLabelText("同时删除中枢对应记录");
  fireEvent.click(remote);
  fireEvent.click(screen.getByText("擦除记录…"));
  expect(km.mock.calls.find(([path]) => path === "/api/local/erase")).toBeUndefined();
  fireEvent.click(screen.getByText("取消"));
  expect(remote).not.toBeChecked();
  fireEvent.click(screen.getByText("擦除记录…"));
  fireEvent.click(screen.getByText("确认永久删除"));
  expect(await screen.findByText("已擦除 3 段本机记录")).toBeInTheDocument();
  expect(km).toHaveBeenCalledWith("/api/local/erase", {minutes:15, remote:false});
});

it("shows rejected operations and does not report success", async () => {
  await show("暂停与擦除");
  await screen.findByText("生活记录与日记目录");
  km.mockResolvedValueOnce({ok:false, error:"请先退出旧版 KnowMe"});
  fireEvent.click(screen.getByText("暂停软件计时和生活记录"));
  expect(await screen.findByRole("alert")).toHaveTextContent("请先退出旧版 KnowMe");
  expect(screen.queryByText("已暂停软件计时和生活记录")).toBeNull();
});
