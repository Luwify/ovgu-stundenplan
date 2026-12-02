// Types for `cloudflare:workers` (`env`, `exports`) in this project.
declare namespace Cloudflare {
  interface GlobalProps {
    mainModule: typeof import("./index");
  }
  interface Env {
    MAILBOXES: KVNamespace;
    /** Comma-separated origins allowed by CORS (the web app). */
    ALLOWED_ORIGINS: string;
    /** Cloudflare rate-limit bindings; when missing, writes fall back to a short-lived per-IP counter in KV. */
    RL_READ?: RateLimit;
    RL_WRITE?: RateLimit;
  }
}
