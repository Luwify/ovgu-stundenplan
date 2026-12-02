// Entry point of the mailbox Worker. The main module may export only handlers; the logic is in mailbox.ts.
import { handle, type Env } from "./mailbox";

export default {
  fetch(request: Request, env: Env): Promise<Response> {
    return handle(request, env);
  },
} satisfies ExportedHandler<Env>;
