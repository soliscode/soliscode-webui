/**
 * The monolith's base URL for this run — the dev endpoints a fixture calls, and the page it opens.
 *
 * <p>One place, honouring `SC_E2E_SWP_PORT` (#219), because the alternative was on display: the port
 * was written out ten times across two apps, so moving the gateway moved the server and the shell and
 * left every fixture calling `/dev/...` on 8080. A knob that works for some of a suite is worse than
 * one that does not exist — the failure looks like a product bug.
 */
export const SWP_PORT = process.env.SC_E2E_SWP_PORT ?? '8080';

/** e.g. `http://localhost:8080` — no trailing slash. */
export const MONOLITH_BASE = `http://localhost:${SWP_PORT}`;
