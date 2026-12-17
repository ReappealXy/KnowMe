import { act, cleanup, fireEvent, render, screen } from "@testing-library/react";
import { afterEach, beforeEach, expect, it, vi } from "vitest";
import { HealthSync } from "./HealthSync";
import { Health } from "./Health";

const km = vi.hoisted(() => vi.fn());
vi.mock("../km", () => ({km}));
const status = "/api/remote/mihealth/status";
const idle = {ok:true,sync:{id:null,state:"idle"}};
const running = {ok:true,sync:{id:"abc",state:"running",stage:"fetching"}};
const done = {ok:true,sync:{id:"abc",state:"succeeded"}};
const reload = vi.fn();

beforeEach(() => {
  vi.useFakeTimers();
  km.mockResolvedValue(idle);
});
afterEach(() => {
  cleanup();
  vi.useRealTimers();
  km.mockReset();
  reload.mockClear();
});
async function mount() {
  await act(async () => { render(<HealthSync days={7} reload={reload}/>); });
}
async function start() {
  await act(async () => { fireEvent.click(screen.getByRole("button")); });
}
async function advance(ms=2500) {
  await act(() => vi.advanceTimersByTimeAsync(ms));
}

it("reports import progress, prevents duplicate requests and refreshes once after completion", async () => {
  await mount();
  km.mockResolvedValueOnce(running).mockResolvedValueOnce({ok:true,sync:{...running.sync,stage:"importing"}});
  await start();
  expect(km).toHaveBeenCalledWith("/api/remote/mihealth/sync?days=7&background=true",{});
  expect(km).toHaveBeenLastCalledWith(status+"?id=abc");
  expect(screen.getByText(/正在写入/)).toBeVisible();
  expect(screen.getByRole("button")).toBeDisabled();
  await start();
  expect(km).toHaveBeenCalledTimes(3);
  expect(reload).not.toHaveBeenCalled();
  km.mockResolvedValue(done);
  await advance();
  expect(screen.getByText(/同步完成/)).toBeVisible();
  expect(reload).toHaveBeenCalledTimes(1);
  await advance(13000);
  expect(screen.queryByRole("status")).toBeNull();
  expect(km).toHaveBeenCalledTimes(4);
});

it("resumes a running job on entry and displays its actual failure", async () => {
  km.mockResolvedValue(running);
  await mount();
  expect(screen.getByText(/正在从小米拉取/)).toBeVisible();
  km.mockResolvedValue({ok:true,sync:{id:"abc",state:"failed",error:"小米授权已失效"}});
  await advance();
  expect(screen.getByRole("alert")).toHaveTextContent("小米授权已失效");
  expect(reload).not.toHaveBeenCalled();
  expect(km.mock.calls.every(([path])=>path.startsWith(status))).toBe(true);
});

it("recovers the active job after a submission timeout and checks the same id after a lost connection", async () => {
  await mount();
  km.mockResolvedValueOnce({ok:false, timeout:true}).mockResolvedValueOnce(running)
    .mockResolvedValue({ok:false,offline:true});
  await start();
  expect(screen.getByText(/正在重试/)).toBeVisible();
  await advance(5000);
  expect(screen.getByText(/暂时无法确认/)).toBeVisible();
  km.mockResolvedValue(done);
  await start();
  expect(km).toHaveBeenLastCalledWith(status+"?id=abc");
  expect(reload).toHaveBeenCalledTimes(1);
  expect(km.mock.calls.filter(([path])=>path.includes("/sync?"))).toHaveLength(1);
});

it("ignores old successes on entry and never attributes them to an unconfirmed submission", async () => {
  km.mockResolvedValue(done);
  await mount();
  expect(screen.queryByRole("status")).toBeNull();
  km.mockResolvedValueOnce({ok:false,invalid_response:true});
  await start();
  expect(screen.getByText(/无法确认本次/)).toBeVisible();
  expect(screen.queryByText(/同步完成/)).toBeNull();
});

it("accepts direct responses from older servers and clears the preceding failure", async () => {
  await mount();
  km.mockResolvedValueOnce({ok:false,error:"服务器连接失败"}).mockResolvedValueOnce({ok:true});
  await start();
  expect(screen.getByRole("alert")).toHaveTextContent("服务器连接失败");
  await start();
  expect(screen.queryByRole("alert")).toBeNull();
  expect(reload).toHaveBeenCalledTimes(1);
});

it("does not infer an unlinked Xiaomi account from an empty sleep day", async () => {
  await act(async () => {
    render(<Health remote={{sleep:[]}} date="2026-12-12" reload={reload} format="hours_minutes"/>);
  });
  expect(screen.getByText(/当天暂无睡眠记录/)).toBeVisible();
  expect(screen.queryByText(/绑定/)).toBeNull();
});
