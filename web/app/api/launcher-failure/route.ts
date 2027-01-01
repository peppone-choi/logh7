import { portalRequest } from "../portal-request";

export function POST(request: Request) {
  // Sent by launcher/src/report.rs, which names this portal as its Origin. LauncherFailures.kt uses the same limit.
  return portalRequest(request, "/launcher-failure", {
    200: ["counted"],
    400: ["invalid_request"],
    429: ["retry_later"],
  }, 128);
}
