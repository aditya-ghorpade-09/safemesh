/**
 * Strict CORS helper for SafeMesh Edge Functions.
 * Configure ALLOWED_ORIGIN in Supabase Edge Function secrets for production.
 */
export function getCorsHeaders(req: Request): Record<string, string> {
  const configuredOrigin = Deno.env.get("ALLOWED_ORIGIN")?.trim();
  const requestOrigin = req.headers.get("origin") ?? "";

  let allowOrigin = "";
  if (configuredOrigin) {
    const allowedList = configuredOrigin
      .split(",")
      .map((item) => item.trim())
      .filter(Boolean);
    if (allowedList.includes(requestOrigin)) {
      allowOrigin = requestOrigin;
    } else if (allowedList.length === 1) {
      allowOrigin = allowedList[0];
    }
  }

  const headers: Record<string, string> = {
    "Access-Control-Allow-Headers":
      "authorization, x-client-info, apikey, content-type, x-cron-secret",
    "Access-Control-Allow-Methods": "POST, OPTIONS",
    "Vary": "Origin",
  };

  if (allowOrigin) {
    headers["Access-Control-Allow-Origin"] = allowOrigin;
  }

  return headers;
}

export function jsonResponse(
  req: Request,
  status: number,
  body: Record<string, unknown>,
): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: {
      ...getCorsHeaders(req),
      "Content-Type": "application/json",
    },
  });
}
