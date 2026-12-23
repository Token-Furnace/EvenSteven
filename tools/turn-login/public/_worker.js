// Issue #53: hands a known phone a short-lived Cloudflare TURN login, so the key that
// makes logins never has to be inside the app. Setup and limits: ../README.md.
// Nothing here writes a log.

export const TTL_SECONDS = 4 * 3600; // the app renews below 3 h, so a call starts with at least that
export const PER_DEVICE_PER_HOUR = 12;
const HOUR_MS = 3_600_000;
const TOKEN = /^Bearer ([a-z0-9]{1,24})\.([\w-]{43})$/;

export default {
  async fetch(request, env) {
    try {
      return await route(request, env);
    } catch {
      return json(503, { error: 'unavailable' });
    }
  },
};

async function route(request, env) {
  const url = new URL(request.url);
  // Pages keeps every old deployment reachable under its own name, with the device list it
  // had then. Only the current one may answer, or a removed phone could still get in there.
  if (!env.PUBLIC_HOST || url.hostname !== env.PUBLIC_HOST) return json(404, { error: 'not_found' });
  if (url.pathname !== '/v1/turn') return json(404, { error: 'not_found' });
  if (request.method !== 'POST') return json(405, { error: 'method_not_allowed' });
  const device = await knownDevice(request.headers.get('Authorization') ?? '', env);
  if (!device) return json(401, { error: 'not_allowed' });
  if (!(await underLimit(device, Date.now()))) return json(429, { error: 'rate_limited' });
  return issue(device, env);
}

/** @returns the device's name, or null. DEVICE_<NAME> holds the SHA-256 of its token, never the token. */
async function knownDevice(header, env) {
  const [, name, secret] = TOKEN.exec(header) ?? [];
  if (!name) return null;
  const stored = env[`DEVICE_${name.toUpperCase()}`];
  if (!/^[0-9a-f]{64}$/.test(stored ?? '')) return null;
  const digest = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(`${name}.${secret}`));
  const given = Array.from(new Uint8Array(digest), (byte) => byte.toString(16).padStart(2, '0')).join('');
  return given === stored ? name : null;
}

/**
 * Counts per device and hour in Cloudflare's cache: approximate (one count per Cloudflare
 * location, and simultaneous calls can slip through). It stops a phone stuck in a loop.
 */
async function underLimit(device, now) {
  const hour = Math.floor(now / HOUR_MS);
  const key = `https://turn-login.invalid/count/${device}/${hour}`;
  const used = Number((await (await caches.default.match(key))?.text()) ?? 0);
  if (used >= PER_DEVICE_PER_HOUR) return false;
  await caches.default.put(key, new Response(String(used + 1), { headers: { 'Cache-Control': 'max-age=3600' } }));
  return true;
}

// https://developers.cloudflare.com/realtime/turn/generate-credentials/
async function issue(device, env) {
  const answer = await fetch(
    `https://rtc.live.cloudflare.com/v1/turn/keys/${env.TURN_KEY_ID}/credentials/generate-ice-servers`,
    {
      method: 'POST',
      headers: { Authorization: `Bearer ${env.TURN_KEY_SECRET}`, 'Content-Type': 'application/json' },
      body: JSON.stringify({ ttl: TTL_SECONDS, customIdentifier: device }),
    },
  );
  if (!answer.ok) return json(502, { error: 'provider' });
  const login = (await answer.json()).iceServers?.find((server) => server.username && server.credential);
  if (!login) return json(502, { error: 'provider' });
  return json(200, { username: login.username, credential: login.credential, ttl: TTL_SECONDS });
}

function json(status, body) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json', 'Cache-Control': 'no-store', 'X-Content-Type-Options': 'nosniff' },
  });
}
