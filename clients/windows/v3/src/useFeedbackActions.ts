import { useCallback } from "react";
import { openFeedbackLink, type FeedbackLink } from "./api";
import type { ToastMessage } from "./components/Toast";

type ShowToast = (message: string, extra?: Omit<ToastMessage, "id" | "message">) => void;

export function useFeedbackActions(showToast: ShowToast) {
  const open = useCallback(
    (link: FeedbackLink) => {
      void openFeedbackLink(link).catch(() => showToast("无法打开浏览器", { tone: "error" }));
    },
    [showToast],
  );

  return { open };
}
