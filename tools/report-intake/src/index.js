// Issue #828: private intake for problem reports the user reviewed and chose to
// send. Contract, privacy and operation: README.md. Nothing here writes a log,
// and nothing reads a report back out: the maintainer uses the D1 console.
import { redact } from './redact.js';

export const LIMITS = {
  bodyBytes: 24_000, // JSON with escapes; the text itself has its own limit
  textBytes: 16_000,
  storedBytes: 24_000, // redaction can make a text longer
  challengeMs: 5 * 60_000,
  retentionMs: 30 * 86_400_000,
  perKeyPerDay: 10,
  newSendersPerDay: 300, // reports from installs without a report from an earlier day
  reportsPerDay: 500, // 500 x 24 KB x 30 days stays under D1's 500 MB on the free plan
};

const encoder = new TextEncoder();

class Refusal extends Error {
  constructor(status, code) {
    super(code);
    this.status = status;
  }
}

export default {
  async fetch(request, env) {
    try {
      return await route(request, env);
    } catch (error) {
      if (error instanceof Refusal) return json(error.status, { error: error.message });
      // Storage failure, daily free quota used up, missing setting: never claim delivery.
      return json(503, { error: 'unavailable' });
    }
  },

  async scheduled(_event, env) {
    await expire(env.DB, Date.now());
  },
};

async function route(request, env) {
  requireOfficialBuild(request.cf?.tlsClientAuth, env.ALLOWED_CERT_SHA256);
  const { pathname } = new URL(request.url);
  if (pathname !== '/v1/challenge' && pathname !== '/v1/reports') throw new Refusal(404, 'not_found');
  if (request.method !== 'POST') throw new Refusal(405, 'method_not_allowed');
  // Cloudflare counts this in memory for a minute. The address is not stored by us.
  const address = networkOf(request.headers.get('CF-Connecting-IP') ?? 'none');
  if (!(await env.BURST.limit({ key: address })).success) throw new Refusal(429, 'rate_limited');
  return pathname === '/v1/challenge' ? issueChallenge(env) : acceptReport(request, env);
}

/**
 * First filter only. The certificate ships inside the app, so somebody can copy
 * it out: it keeps out scanners and does not prove who is calling. The
 * fingerprint is pinned because Cloudflare accepts any certificate of the account.
 */
function requireOfficialBuild(tls, allowed) {
  const plain = (value) => (value ?? '').replaceAll(':', '').trim().toLowerCase();
  const pinned = (allowed ?? '').split(',').map(plain).filter(Boolean);
  const ok = tls?.certVerified === 'SUCCESS' && tls.certRevoked !== '1' &&
    pinned.includes(plain(tls.certFingerprintSHA256));
  if (!ok) throw new Refusal(403, 'not_allowed');
}

/** One IPv6 customer has at least a /64 (RFC 6177), so its first four groups count as one caller. */
export function networkOf(address) {
  if (!address.includes(':')) return address;
  const [head, tail] = address.split('::').map((half) => half.split(':').filter(Boolean));
  const zeros = tail ? Array(Math.max(0, 8 - head.length - tail.length)).fill('0') : [];
  return [...head, ...zeros, ...(tail ?? [])].slice(0, 4).map((group) => parseInt(group, 16).toString(16)).join(':');
}

async function issueChallenge(env) {
  await requireOpen(env.DB);
  const expiresAt = Date.now() + LIMITS.challengeMs;
  const random = toBase64Url(crypto.getRandomValues(new Uint8Array(16)));
  const payload = `${expiresAt}.${random}`;
  const mac = await crypto.subtle.sign('HMAC', await challengeKey(env), encoder.encode(payload));
  return json(200, { challenge: `${payload}.${toBase64Url(new Uint8Array(mac))}`, expiresAt });
}

// The app derives submissionId from the text and, when there is one, the e-mail.
// Hash the same two parts (the text after redaction) with a key derived from
// CHALLENGE_SECRET so a retry with either changed is refused, and so a reader of
// the stored row cannot test guesses offline. The leading "0"/"1" separates
// "no e-mail" from "e-mail present", so a text ending in "\n<address>" cannot
// hash like the same text with that address as its e-mail; repeated() also
// compares the e-mail itself. The prefix separates this MAC from the challenge MAC.
async function reportHash(text, email, env) {
  const payload = email ? `1\n${text}\n${email}` : `0\n${text}`;
  const message = `evensteven-report-hash-v1\n${payload}`;
  const mac = await crypto.subtle.sign('HMAC', await challengeKey(env), encoder.encode(message));
  return hex(new Uint8Array(mac));
}

async function acceptReport(request, env) {
  if (request.headers.get('Content-Type')?.split(';')[0].trim() !== 'application/json') {
    throw new Refusal(400, 'bad_request');
  }
  const challenge = request.headers.get('X-ES-Challenge') ?? '';
  const { challengeId, challengeExpiry } = await checkChallenge(challenge, env);
  const body = await readCapped(request, LIMITS.bodyBytes);
  const report = parseReport(body);
  const keyId = await checkSignature(request.headers, challenge, await sha256Hex(body));
  const text = redact(report.text);
  if (encoder.encode(text).length > LIMITS.storedBytes) throw new Refusal(413, 'too_large');
  // Of the redacted text: a hash of the original would let a removed number be guessed.
  // Keyed, so the stored hash cannot be brute-forced offline. The e-mail is not
  // redacted by design; it is hashed with the text so a retry with a different one
  // is refused.
  const textHash = await reportHash(text, report.email, env);
  return store(env.DB, {
    submissionId: report.submissionId, text, textHash, email: report.email, keyId, challengeId, challengeExpiry,
  });
}

async function checkChallenge(challenge, env) {
  const parts = /^(\d{13})\.([\w-]{22})\.([\w-]{43})$/.exec(challenge);
  if (!parts) throw new Refusal(401, 'bad_challenge');
  const genuine = await crypto.subtle.verify(
    'HMAC', await challengeKey(env), fromBase64(parts[3]), encoder.encode(`${parts[1]}.${parts[2]}`),
  );
  const expiry = Number(parts[1]);
  if (!genuine || expiry <= Date.now()) throw new Refusal(401, 'bad_challenge');
  // Not the whole string: Base64 can spell the same code in several ways.
  return { challengeId: await sha256Hex(encoder.encode(`${parts[1]}.${parts[2]}`)), challengeExpiry: expiry };
}

/** @returns the key's id: SHA-256 of its public half, the only sender mark we keep. */
async function checkSignature(headers, challenge, bodyHash) {
  try {
    const spki = fromBase64(headers.get('X-ES-Key') ?? '');
    const key = await crypto.subtle.importKey(
      'spki', spki, { name: 'ECDSA', namedCurve: 'P-256' }, true, ['verify'],
    );
    const signature = derToRaw(fromBase64(headers.get('X-ES-Signature') ?? ''));
    const message = encoder.encode(`evensteven-report-v1\n${challenge}\n${bodyHash}`);
    if (await crypto.subtle.verify({ name: 'ECDSA', hash: 'SHA-256' }, key, signature, message)) {
      // Hash the point, not the bytes received: one key must have one id.
      return await sha256Hex(new Uint8Array(await crypto.subtle.exportKey('raw', key)));
    }
  } catch {
    // Malformed key or signature: same answer as a wrong one.
  }
  throw new Refusal(401, 'bad_signature');
}

/**
 * One plain address, not a display name, list or quoted string. RFC 5322
 * section 3.4.1 defines an addr-spec as local-part "@" domain, and RFC 5322
 * sections 3.2.1-3.2.2 allow only atext in an atom; atext excludes the
 * specials ()<>@,;:"[] and whitespace/controls, which would need quoting or a
 * comment here (the single @ is the addr-spec separator, not part of either
 * atom). RFC 5321 section 4.5.3.1 caps a path at 256 characters
 * including the angle brackets SMTP adds, so the address itself is at most
 * 254. The intake also asks for a dot and non-empty domain labels, so a bare
 * hostname is not a usable reply-to.
 */
export function isValidEmail(value) {
  if (typeof value !== 'string') return false;
  if (value.length < 3 || value.length > 254) return false;
  // Printable ASCII only: no space, no control, no non-ASCII.
  if (!/^[\x21-\x7e]*$/.test(value)) return false;
  if (/[<>(),;:"[\]\\]/.test(value)) return false;
  const at = value.indexOf('@');
  if (at < 0 || value.indexOf('@', at + 1) !== -1) return false; // exactly one @
  const local = value.slice(0, at);
  const domain = value.slice(at + 1);
  if (local === '') return false; // non-empty local part
  const labels = domain.split('.');
  return labels.length >= 2 && labels.every((label) => label !== ''); // dot, non-empty labels
}

function isValidReport(value) {
  if (value === null || typeof value !== 'object' || Array.isArray(value)) return false;
  const keys = Object.keys(value).sort().join();
  return (keys === 'submissionId,text' || keys === 'email,submissionId,text') &&
    typeof value.submissionId === 'string' &&
    /^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$/.test(value.submissionId) &&
    typeof value.text === 'string' && value.text.trim() !== '' &&
    (value.email === undefined || isValidEmail(value.email));
}

function parseReport(body) {
  let value;
  try {
    value = JSON.parse(new TextDecoder('utf-8', { fatal: true }).decode(body));
  } catch {
    throw new Refusal(400, 'bad_request');
  }
  if (!isValidReport(value)) throw new Refusal(400, 'bad_request');
  if (encoder.encode(value.text).length > LIMITS.textBytes) throw new Refusal(413, 'too_large');
  return { ...value, email: value.email === undefined ? null : value.email };
}

async function store(db, report) {
  const { keyId, submissionId, textHash, email } = report;
  const now = Date.now();
  await requireOpen(db);
  if (await db.prepare('SELECT 1 FROM blocked_keys WHERE key_id = ?').bind(keyId).first()) {
    throw new Refusal(403, 'not_allowed');
  }
  const earlier = await findSubmission(db, keyId, submissionId);
  const day = Math.floor(now / 86_400_000);
  const known = await db.prepare('SELECT 1 FROM reports WHERE key_id = ? AND created_at < ? LIMIT 1')
    .bind(keyId, day * 86_400_000).first();
  const budgets = [
    [`key:${keyId}`, LIMITS.perKeyPerDay],
    // A flood from freshly made keys uses up this part, not all of the day's budget.
    ...(known ? [] : [['new', LIMITS.newSendersPerDay]]),
    ['all', LIMITS.reportsPerDay],
  ];
  // Look before the first write: refused reports must not use up the daily free writes.
  if (!earlier) for (const [scope, limit] of budgets) await requireBudget(db, day, scope, limit);

  const used = await db.prepare('INSERT INTO used_challenges VALUES (?, ?) ON CONFLICT DO NOTHING')
    .bind(report.challengeId, report.challengeExpiry).run();
  if (used.meta.changes === 0) throw new Refusal(409, 'challenge_used');
  if (earlier) return repeated(earlier, textHash, report.email);
  for (const [scope, limit] of budgets) await count(db, day, scope, limit);

  const receipt = newReceipt();
  const expiresAt = now + LIMITS.retentionMs;
  const saved = await db.prepare(
    `INSERT INTO reports (receipt, submission_id, key_id, text_hash, text, email, created_at, expires_at)
     VALUES (?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (key_id, submission_id) DO NOTHING`,
  ).bind(receipt, submissionId, keyId, textHash, report.text, email, now, expiresAt).run();
  // The same report arrived twice at once: answer with the one that was saved.
  if (saved.meta.changes === 0) return repeated(await findSubmission(db, keyId, submissionId), textHash, report.email);
  return json(201, { receipt, status: 'accepted', expiresAt });
}

const findSubmission = (db, keyId, submissionId) => db.prepare(
  'SELECT receipt, text_hash, email, expires_at FROM reports WHERE key_id = ? AND submission_id = ?',
).bind(keyId, submissionId).first();

function repeated(row, textHash, email) {
  // The hash covers the text and, when there is one, the e-mail. Compare the
  // e-mail itself too: a text without one must not match an e-mail report
  // whose text happens to end in "\n<address>".
  if ((row.email ?? null) !== (email ?? null)) throw new Refusal(409, 'submission_changed');
  if (row.text_hash !== textHash) throw new Refusal(409, 'submission_changed');
  return json(200, { receipt: row.receipt, status: 'accepted', expiresAt: row.expires_at });
}

async function requireBudget(db, day, scope, limit) {
  const row = await db.prepare('SELECT n FROM counters WHERE day = ? AND scope = ?').bind(day, scope).first();
  if ((row?.n ?? 0) >= limit) throw new Refusal(429, 'rate_limited');
}

/** Counts one report, or refuses once [limit] is reached. One statement, so it cannot race. */
async function count(db, day, scope, limit) {
  const row = await db.prepare(
    `INSERT INTO counters VALUES (?, ?, 1)
     ON CONFLICT (day, scope) DO UPDATE SET n = n + 1 WHERE n < ? RETURNING n`,
  ).bind(day, scope, limit).first();
  if (!row) throw new Refusal(429, 'rate_limited');
}

async function requireOpen(db) {
  const row = await db.prepare("SELECT value FROM settings WHERE name = 'intake'").first();
  if (row?.value !== 'on') throw new Refusal(503, 'unavailable');
}

export async function expire(db, now) {
  await db.batch([
    db.prepare('DELETE FROM reports WHERE expires_at <= ?').bind(now),
    db.prepare('DELETE FROM used_challenges WHERE expires_at <= ?').bind(now),
    db.prepare('DELETE FROM counters WHERE day < ?').bind(Math.floor(now / 86_400_000)),
  ]);
}

/** Stops reading at the limit; a Content-Length header is only a claim. */
async function readCapped(request, limit) {
  const chunks = [];
  let size = 0;
  for await (const chunk of request.body ?? []) {
    size += chunk.length;
    if (size > limit) throw new Refusal(413, 'too_large');
    chunks.push(chunk);
  }
  const body = new Uint8Array(size);
  let offset = 0;
  for (const chunk of chunks) {
    body.set(chunk, offset);
    offset += chunk.length;
  }
  return body;
}

/**
 * Android signs in DER, WebCrypto wants r and s side by side.
 * RFC 3279 section 2.2.3: "Ecdsa-Sig-Value ::= SEQUENCE { r INTEGER, s INTEGER }"
 */
function derToRaw(der) {
  if (der[0] !== 0x30 || der[1] !== der.length - 2) throw new Error('not DER');
  const raw = new Uint8Array(64);
  let at = 2;
  for (const end of [32, 64]) {
    const length = der[at + 1];
    if (der[at] !== 0x02 || !(length >= 1 && length <= 33)) throw new Error('not DER');
    let number = der.subarray(at + 2, at + 2 + length);
    if (number.length === 33 && number[0] === 0) number = number.subarray(1);
    raw.set(number, end - number.length);
    at += 2 + length;
  }
  if (at !== der.length) throw new Error('not DER');
  return raw;
}

function challengeKey(env) {
  if ((env.CHALLENGE_SECRET ?? '').length < 32) throw new Error('CHALLENGE_SECRET missing');
  return crypto.subtle.importKey(
    'raw', encoder.encode(env.CHALLENGE_SECRET), { name: 'HMAC', hash: 'SHA-256' }, false, ['sign', 'verify'],
  );
}

/** 32 letters and digits without I, L, O, U: easy to read out. */
function newReceipt() {
  const alphabet = '0123456789ABCDEFGHJKMNPQRSTVWXYZ';
  return 'ES-' + Array.from(crypto.getRandomValues(new Uint8Array(8)), (b) => alphabet[b % 32]).join('');
}

async function sha256Hex(bytes) {
  return hex(new Uint8Array(await crypto.subtle.digest('SHA-256', bytes)));
}

const hex = (bytes) => Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('');

const fromBase64 = (text) =>
  Uint8Array.from(atob(text.replaceAll('-', '+').replaceAll('_', '/')), (c) => c.charCodeAt(0));

const toBase64Url = (bytes) =>
  btoa(String.fromCharCode(...bytes)).replaceAll('+', '-').replaceAll('/', '_').replaceAll('=', '');

const json = (status, value) => new Response(JSON.stringify(value), {
  status,
  headers: { 'Content-Type': 'application/json', 'Cache-Control': 'no-store', 'X-Content-Type-Options': 'nosniff' },
});
