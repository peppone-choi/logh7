import { portalRequest } from "../portal-request";

export function POST(request: Request) {
  // Two 1,000-character texts take at most 18,000 bytes percent-encoded; PlayerRegistration.kt uses the same limit.
  return portalRequest(request, "/inquiry", {
    201: /^received:\d{1,18}$/,
    401: ["invalid_credentials"],
    409: ["too_many_open"],
    422: ["invalid_body", "invalid_launcher_error"],
    429: ["retry_later"],
    503: ["full"],
  }, 20 * 1024);
}
