import { getCorsHeaders } from "../_shared/cors.ts";
import { createServiceRoleClient } from "../_shared/supabaseAdmin.ts";
import { handleFcmWorkerRequest } from "./worker.ts";

Deno.serve(async (req: Request) => {
  return await handleFcmWorkerRequest(req, {
    getEnv: (name: string) => Deno.env.get(name),
    createAdminClient: createServiceRoleClient,
    fetchFn: fetch,
    getCorsHeaders,
  });
});
