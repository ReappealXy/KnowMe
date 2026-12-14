import { invoke } from "@tauri-apps/api/core";

/** The native host owns the private data connection. No HTTP listener for the UI. */
export async function km<T = any>(path: string, body?: object): Promise<T> {
  try {
    if (path === "/api/local/state" && !location.pathname.endsWith("hud.html")
        && "__TAURI_INTERNALS__" in window) {
      void invoke("take_navigation").then(detail => {
        if (detail) window.dispatchEvent(new CustomEvent("knowme-open", { detail }));
      }).catch(() => {});
    }
    return await invoke<T>("knowme_request", { path, body: body ?? null });
  } catch (error) {
    throw error instanceof Error ? error : new Error(String(error));
  }
}
