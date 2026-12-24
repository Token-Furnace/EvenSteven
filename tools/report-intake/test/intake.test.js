// Runs the real Worker in workerd, the Workers runtime, with a local D1 database.
import assert from 'node:assert/strict';
import { createHash, createHmac, generateKeyPairSync, randomUUID, sign } from 'node:crypto';
import { execFile } from 'node:child_process';
import { readdirSync, readFileSync } from 'node:fs';
import { after, before, beforeEach, test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { promisify } from 'node:util';
import { Miniflare } from 'miniflare';
import { expire, LIMITS, networkOf } from '../src/index.js';
import { redact } from '../src/redact.js';

const path = (name) => fileURLToPath(new URL(`../${name}`, import.meta.url));
const CERT = 'ab'.repeat(32);
const TLS = { certVerified: 'SUCCESS', certRevoked: '0', certPresented: '1', certFingerprintSHA256: CERT };
const DAY = 86_400_000;

function start(burst, secrets = {}) {
  return new Miniflare({
    cf: { tlsClientAuth: TLS }, // for calls over HTTP, as smoke.sh makes them
    modules: ['src/index.js', 'src/redact.js'].map((name) => ({ type: 'ESModule', path: path(name) })),
    modulesRoot: path('src'),
    compatibilityDate: '2026-01-01',
    d1Databases: { DB: 'test' },
    ratelimits: { BURST: { namespace_id: '828', simple: { limit: burst, period: 60 } } },
    bindings: { CHALLENGE_SECRET: 'x'.repeat(40), ALLOWED_CERT_SHA256: CERT.toUpperCase(), ...secrets },
  });
}

let mf;
let db;
// Apply the named migrations in order, as the D1 migration runner would.
async function applyMigrations(targetDb, names) {
  for (const name of names) {
    const sql = readFileSync(path(`migrations/${name}`), 'utf8').replace(/--.*$/gm, '');
    for (const statement of sql.split(';').map((s) => s.trim()).filter(Boolean)) await targetDb.prepare(statement).run();
  }
}
const allMigrations = () => readdirSync(path('migrations')).filter((name) => name.endsWith('.sql')).sort();
before(async () => {
  mf = start(100_000);
  db = await mf.getD1Database('DB');
  await applyMigrations(db, allMigrations());
});
after(() => mf.dispose());
beforeEach(async () => {
  for (const table of ['reports', 'used_challenges', 'counters', 'blocked_keys']) await db.exec(`DELETE FROM ${table}`);
  await db.exec("UPDATE settings SET value = 'on'");
});

const newInstall = () => generateKeyPairSync('ec', { namedCurve: 'P-256' });
const spki = (install) => install.publicKey.export({ type: 'spki', format: 'der' });
const keyIdOf = (install) => createHash('sha256').update(spki(install).subarray(-65)).digest('hex');
const post = (url, init = {}, tls = TLS, server = mf) =>
  server.dispatchFetch(`https://reports.test${url}`, { method: 'POST', cf: { tlsClientAuth: tls }, ...init });
const newChallenge = async (server = mf) => (await (await post('/v1/challenge', {}, TLS, server)).json()).challenge;
const report = (text = 'The dialer froze.', submissionId = randomUUID()) => ({ submissionId, text });
const reportWithEmail = (text = 'The dialer froze.', email = 'reporter@example.com', submissionId = randomUUID()) =>
  ({ submissionId, text, email });
const rows = async () => (await db.prepare('SELECT * FROM reports').all()).results;

async function send(install, value, { challenge, sent, headers, server = mf } = {}) {
  challenge ??= await newChallenge(server);
  const body = typeof value === 'string' ? value : JSON.stringify(value);
  const hash = createHash('sha256').update(body).digest('hex');
  const signature = sign('sha256', Buffer.from(`evensteven-report-v1\n${challenge}\n${hash}`), install.privateKey);
  const response = await post('/v1/reports', {
    body: sent ?? body,
    headers: {
      'Content-Type': 'application/json',
      'X-ES-Key': spki(install).toString('base64'),
      'X-ES-Challenge': challenge,
      'X-ES-Signature': signature.toString('base64'),
      ...headers,
    },
  }, TLS, server);
  const answer = await response.json();
  return { ...answer, status: response.status, answer: `${response.status} ${answer.error ?? answer.status}` };
}

test('stores a report and gives a receipt', async () => {
  const install = newInstall();
  const result = await send(install, report('Froze on 2026-12-23 at 04:09\nat org.evensteven.phone.Main.run(Main.kt:12)'));
  assert.equal(result.answer, '201 accepted');
  assert.match(result.receipt, /^ES-[0-9A-HJKMNP-TV-Z]{8}$/);
  const [row] = await rows();
  assert.equal(row.receipt, result.receipt);
  assert.equal(row.text, 'Froze on 2026-12-23 at 04:09\nat org.evensteven.phone.Main.run(Main.kt:12)');
  assert.equal(row.key_id, keyIdOf(install));
  assert.equal(row.expires_at - row.created_at, 30 * DAY);
});

test('signatures of every DER length are read', async () => {
  // r and s lose leading zero bytes or gain one at random; 60 rounds cover both.
  for (let i = 0; i < 60; i++) assert.equal((await send(newInstall(), report())).status, 201);
});

test('refuses callers without the pinned, valid certificate', async () => {
  for (const tls of [undefined, null, { ...TLS, certVerified: 'NONE' }, { ...TLS, certRevoked: '1' },
    { ...TLS, certFingerprintSHA256: 'cd'.repeat(32) }, { ...TLS, certFingerprintSHA256: '' }]) {
    for (const url of ['/v1/challenge', '/v1/reports', '/']) {
      const response = await mf.dispatchFetch(`https://reports.test${url}`, { method: 'POST', cf: { tlsClientAuth: tls } });
      assert.equal(response.status, 403);
    }
  }
});

test('missing secrets close the intake', async () => {
  const bare = start(100, { ALLOWED_CERT_SHA256: '', CHALLENGE_SECRET: '' });
  const weak = start(100, { CHALLENGE_SECRET: 'short' });
  try {
    assert.equal((await post('/v1/challenge', {}, TLS, bare)).status, 403);
    assert.equal((await post('/v1/challenge', {}, { ...TLS, certFingerprintSHA256: '' }, bare)).status, 403);
    assert.equal((await post('/v1/challenge', {}, TLS, weak)).status, 503);
  } finally {
    await Promise.all([bare.dispose(), weak.dispose()]);
  }
});

test('only the two POST addresses exist', async () => {
  assert.equal((await post('/v1/reports/ES-12345678')).status, 404);
  assert.equal((await mf.dispatchFetch('https://reports.test/v1/reports', { cf: { tlsClientAuth: TLS } })).status, 405);
});

test('refuses an altered body, a wrong key and broken signatures', async () => {
  const value = report();
  const altered = JSON.stringify({ ...value, text: 'Something else.' });
  assert.equal((await send(newInstall(), value, { sent: altered })).answer, '401 bad_signature');
  const otherKey = { 'X-ES-Key': spki(newInstall()).toString('base64') };
  assert.equal((await send(newInstall(), value, { headers: otherKey })).answer, '401 bad_signature');
  for (const bad of ['', '!!', 'MAA=', 'MAYCAQECAQE=']) {
    assert.equal((await send(newInstall(), value, { headers: { 'X-ES-Signature': bad } })).answer, '401 bad_signature');
    assert.equal((await send(newInstall(), value, { headers: { 'X-ES-Key': bad } })).answer, '401 bad_signature');
  }
  assert.equal((await rows()).length, 0);
});

test('a challenge works once, only when genuine, and not after five minutes', async () => {
  const install = newInstall();
  const challenge = await newChallenge();
  assert.equal((await send(install, report(), { challenge })).status, 201);
  assert.equal((await send(install, report(), { challenge })).answer, '409 challenge_used');
  // The last Base64 letter has two unused bits: other spellings of a used challenge.
  const letters = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_';
  const last = letters.indexOf(challenge.at(-1));
  for (let i = 1; i < 4; i++) {
    const respelled = challenge.slice(0, -1) + letters[last ^ i];
    assert.equal((await send(install, report(), { challenge: respelled })).answer, '409 challenge_used');
  }
  const [expiry, random, mac] = (await newChallenge()).split('.');
  for (const fake of ['', 'x', `${Number(expiry) + 1}.${random}.${mac}`, `${expiry}.${random}.${'A'.repeat(43)}`]) {
    assert.equal((await send(install, report(), { challenge: fake })).answer, '401 bad_challenge');
  }
  const old = `${Date.now() - 1}.${random}`;
  const oldMac = createHmac('sha256', 'x'.repeat(40)).update(old).digest('base64url');
  assert.equal((await send(install, report(), { challenge: `${old}.${oldMac}` })).answer, '401 bad_challenge');
});

test('sending the same report again returns the first receipt', async () => {
  const install = newInstall();
  const value = report();
  const first = await send(install, value);
  const again = await send(install, value);
  assert.equal(again.status, 200);
  assert.equal(again.receipt, first.receipt);
  assert.equal((await send(install, { ...value, text: 'Changed' })).answer, '409 submission_changed');
  // Another install cannot learn or block a receipt by guessing the submission ID.
  assert.notEqual((await send(newInstall(), value)).receipt, first.receipt);
  assert.equal((await rows()).length, 2);
});

test('stores a keyed hash, not a plain hash of the text and e-mail', async () => {
  const install = newInstall();
  const value = reportWithEmail('Froze on 2026-12-23.', 'reporter@example.com');
  const first = await send(install, value);
  assert.equal(first.status, 201);
  const [row] = await rows();
  const payload = `1\n${row.text}\n${value.email}`;
  assert.notEqual(row.text_hash, createHash('sha256').update(payload).digest('hex'));
  assert.equal(row.text_hash, createHmac('sha256', 'x'.repeat(40))
    .update(`evensteven-report-hash-v1\n${payload}`).digest('hex'));
  // The same report still returns its first receipt; other content is refused.
  const again = await send(install, value);
  assert.equal(again.status, 200);
  assert.equal(again.receipt, first.receipt);
  assert.equal((await send(install, { ...value, text: 'Changed' })).answer, '409 submission_changed');

  const noEmail = report('Froze on 2026-12-23.');
  assert.equal((await send(install, noEmail)).status, 201);
  const plain = createHash('sha256').update(`0\n${noEmail.text}`).digest('hex');
  const saved = (await rows()).find((entry) => entry.submission_id === noEmail.submissionId);
  assert.notEqual(saved.text_hash, plain);
});

// --- optional contact e-mail (#828) ---

test('stores an e-mail when given and never echoes it', async () => {
  const install = newInstall();
  const email = 'reporter+tag@example.co.uk';
  const result = await send(install, reportWithEmail('Froze on 2026-12-23.', email));
  assert.equal(result.status, 201);
  assert.ok(!JSON.stringify(result).includes(email), 'the response must not contain the e-mail');
  const [row] = await rows();
  assert.equal(row.email, email);
  assert.equal(row.text, 'Froze on 2026-12-23.');
});

test('stores no e-mail when none was given', async () => {
  const install = newInstall();
  const result = await send(install, report('Froze.'));
  assert.equal(result.status, 201);
  const [row] = await rows();
  assert.equal(row.email, null);
});

test('a database from the first migration gains the e-mail column from the second', async () => {
  // A D1 created before the e-mail existed has only 0001 applied. The second
  // migration, not an edited 0001, must add the column there.
  const old = start(100_000);
  try {
    const oldDb = await old.getD1Database('DB');
    await applyMigrations(oldDb, ['0001_intake.sql']);
    const install = newInstall();
    assert.equal((await send(install, report('Froze.'), { server: old })).status, 503);
    await applyMigrations(oldDb, ['0002_add_email.sql']);
    assert.equal((await send(install, reportWithEmail('Froze.', 'reporter@example.com'), { server: old })).status, 201);
    assert.equal((await send(install, report('Froze again.'), { server: old })).status, 201);
    const saved = (await oldDb.prepare('SELECT email FROM reports ORDER BY created_at').all()).results;
    assert.deepEqual(saved.map((row) => row.email), ['reporter@example.com', null]);
  } finally {
    await old.dispose();
  }
});

test('refuses an invalid e-mail', async () => {
  const install = newInstall();
  const invalid = [
    '', // the app omits the key instead of sending an empty address
    null,
    'a',
    'ab@c', // no dot in the domain
    'a@b.', // empty last label
    'a@.b', // empty first label
    'a@b..c', // empty label
    'a b@c.d', // space
    'a\tb@c.d', // control
    'a\nb@c.d', // control
    'a<b@c.d', 'a>b@c.d', 'a(b)c@d.e', 'a,b@c.d', 'a;b@c.d', 'a:b@c.d',
    'a"b@c.d', 'a[b]@c.d', 'a\\b@c.d', // forbidden characters
    'a@b@c.d', // more than one @
    '@b.c', // empty local part
    'a@b.c\n', // trailing control
    'a@b.c\u007f', // DEL
    'üser@example.com', // non-ASCII
    `${'a'.repeat(255)}@b.c`, // over 254 characters
  ];
  for (const email of invalid) {
    assert.equal((await send(install, reportWithEmail('Froze.', email, randomUUID()))).answer,
      '400 bad_request', JSON.stringify(email));
  }
  assert.equal((await rows()).length, 0);
});

test('accepts an e-mail at the length limits', async () => {
  const install = newInstall();
  const longest = 'a'.repeat(250) + '@b.c'; // 254 characters
  assert.equal((await send(install, reportWithEmail('Froze.', longest, randomUUID()))).status, 201);
  const tooLong = 'a'.repeat(251) + '@b.c'; // 255 characters
  assert.equal((await send(install, reportWithEmail('Froze.', tooLong, randomUUID()))).answer, '400 bad_request');
});

test('refuses the same submission id with another e-mail', async () => {
  const install = newInstall();
  const submissionId = randomUUID();
  const first = await send(install, reportWithEmail('Froze.', 'one@example.com', submissionId));
  assert.equal(first.status, 201);
  const sameAgain = await send(install, reportWithEmail('Froze.', 'one@example.com', submissionId));
  assert.equal(sameAgain.status, 200);
  assert.equal(sameAgain.receipt, first.receipt);
  assert.equal((await send(install, reportWithEmail('Froze.', 'two@example.com', submissionId))).answer,
    '409 submission_changed');
  assert.equal((await send(install, report('Froze.', submissionId))).answer, '409 submission_changed');
  assert.equal((await rows()).length, 1);
  assert.equal((await rows())[0].email, 'one@example.com');
});

test('a text ending in an address and that address as e-mail are two reports', async () => {
  // The app seeds submissionId with a "0"/"1" prefix for the two shapes; on
  // the server both shapes must store, each under its own submission id.
  const install = newInstall();
  const address = 'reporter@example.com';
  assert.equal((await send(install, report(`Froze.\n${address}`))).status, 201);
  assert.equal((await send(install, reportWithEmail('Froze.', address))).status, 201);
  const saved = await rows();
  assert.equal(saved.length, 2);
  assert.deepEqual(saved.map((row) => row.email).sort(), [null, address]);
});

test('does not redact the e-mail but still redacts the text', async () => {
  const install = newInstall();
  const email = 'anna@example.org';
  const result = await send(install, reportWithEmail('Contact anna@example.org if it happens again.', email));
  assert.equal(result.status, 201);
  const [row] = await rows();
  assert.equal(row.email, email);
  assert.equal(row.text, 'Contact [removed] if it happens again.');
});

test('deletes the e-mail with the report on expiry', async () => {
  const install = newInstall();
  await send(install, reportWithEmail('Froze.', 'gone@example.com'));
  assert.equal((await rows())[0].email, 'gone@example.com');
  await expire(db, Date.now() + LIMITS.retentionMs + 1);
  assert.equal((await rows()).length, 0);
  assert.equal((await db.prepare("SELECT count(*) AS n FROM reports WHERE email = 'gone@example.com'").first()).n, 0);
});

test('the same report sent at once is stored once', async () => {
  const install = newInstall();
  const value = report();
  const results = await Promise.all(Array.from({ length: 5 }, () => send(install, value)));
  assert.equal(new Set(results.map((r) => r.receipt)).size, 1);
  assert.equal((await rows()).length, 1);
});

test('checks shape and size', async () => {
  const install = newInstall();
  for (const bad of ['', 'null', '[]', '{', '{"text":"x"}', JSON.stringify({ ...report(), extra: 1 }),
    JSON.stringify(report(' ')), JSON.stringify(report('x', 'not-an-id')), JSON.stringify(report(5))]) {
    assert.equal((await send(install, bad)).answer, '400 bad_request', bad);
  }
  assert.equal((await send(install, report(), { headers: { 'Content-Type': 'text/plain' } })).status, 400);
  assert.equal((await send(install, report('é'.repeat(LIMITS.textBytes / 2)))).status, 201);
  assert.equal((await send(install, report('é'.repeat(LIMITS.textBytes / 2) + 'x'))).answer, '413 too_large');
  assert.equal((await send(install, report('x'.repeat(LIMITS.bodyBytes)))).answer, '413 too_large');
  assert.equal((await send(install, report('a@b '.repeat(4000)))).answer, '413 too_large');
});

test('one install can be blocked alone', async () => {
  const [abuser, other] = [newInstall(), newInstall()];
  await db.prepare('INSERT INTO blocked_keys VALUES (?, 0)').bind(keyIdOf(abuser)).run();
  assert.equal((await send(abuser, report())).answer, '403 not_allowed');
  // The compressed form of the same key must not get a second identity.
  const point = spki(abuser).subarray(-64);
  const compressed = Buffer.concat([
    Buffer.from('3039301306072a8648ce3d020106082a8648ce3d030107032200', 'hex'),
    Buffer.from([2 + (point[63] & 1)]), point.subarray(0, 32),
  ]).toString('base64');
  assert.notEqual((await send(abuser, report(), { headers: { 'X-ES-Key': compressed } })).status, 201);
  assert.equal((await send(other, report())).status, 201);
});

test('daily limits: per install, new installs, all', async () => {
  const known = newInstall();
  for (let i = 0; i < LIMITS.perKeyPerDay; i++) assert.equal((await send(known, report())).status, 201);
  const dump = async () => JSON.stringify([
    (await db.prepare('SELECT * FROM used_challenges ORDER BY hash').all()).results,
    (await db.prepare('SELECT * FROM counters ORDER BY scope').all()).results,
  ]);
  const before = await dump();
  assert.equal((await send(known, report())).answer, '429 rate_limited');
  assert.equal(await dump(), before, 'a refused report writes nothing');

  const second = newInstall();
  await send(second, report());
  await db.prepare('UPDATE reports SET created_at = created_at - ? WHERE key_id = ?').bind(DAY, keyIdOf(second)).run();
  await db.exec(`UPDATE counters SET n = ${LIMITS.newSendersPerDay} WHERE scope = 'new'`);
  assert.equal((await send(newInstall(), report())).answer, '429 rate_limited');
  assert.equal((await send(second, report())).status, 201);
  await db.exec(`UPDATE counters SET n = ${LIMITS.reportsPerDay} WHERE scope = 'all'`);
  assert.equal((await send(second, report())).answer, '429 rate_limited');
});

test('a burst from one address is slowed down', async () => {
  const slow = start(2);
  try {
    const slowDb = await slow.getD1Database('DB');
    await slowDb.exec('CREATE TABLE settings (name TEXT, value TEXT)');
    await slowDb.exec("INSERT INTO settings VALUES ('intake', 'on')");
    const statuses = [];
    for (let i = 0; i < 3; i++) statuses.push((await post('/v1/challenge', {}, TLS, slow)).status);
    assert.deepEqual(statuses, [200, 200, 429]);
  } finally {
    await slow.dispose();
  }
});

test('an IPv6 network counts as one address', () => {
  assert.equal(networkOf('203.0.113.9'), '203.0.113.9');
  assert.equal(networkOf('2001:db8:1:2:aaaa::1'), '2001:db8:1:2');
  assert.equal(networkOf('2001:0db8:1:2:3:4:5:6'), '2001:db8:1:2');
  assert.equal(networkOf('2001:db8::1'), '2001:db8:0:0');
  assert.equal(networkOf('::1'), '0:0:0:0');
});

test('hostile text does not make redaction slow', () => {
  for (const piece of ['x', '1', 'a.', 'a:', '1 ', '(', 'a+', '1.', ':', '@', 'www.']) {
    const text = piece.repeat(LIMITS.textBytes / piece.length);
    const started = performance.now();
    redact(text);
    const ms = performance.now() - started;
    console.log(`# redact ${JSON.stringify(piece)} ${ms.toFixed(1)} ms`);
    assert.ok(ms < 100, `${piece}: ${ms} ms`); // wide, for busy machines; quadratic would be far above
  }
});

test('the off switch closes both addresses', async () => {
  const challenge = await newChallenge();
  await db.exec("UPDATE settings SET value = 'off'");
  assert.equal((await post('/v1/challenge')).status, 503);
  assert.equal((await send(newInstall(), report(), { challenge })).answer, '503 unavailable');
  assert.equal((await rows()).length, 0);
});

test('expiry removes old reports and abuse-control data', async () => {
  await send(newInstall(), report());
  await expire(db, Date.now() + LIMITS.challengeMs + 1);
  assert.equal((await rows()).length, 1);
  assert.equal((await db.prepare('SELECT count(*) AS n FROM used_challenges').first()).n, 0);
  await expire(db, Date.now() + 30 * DAY + 1);
  assert.equal((await rows()).length, 0);
  assert.equal((await db.prepare('SELECT count(*) AS n FROM counters').first()).n, 0);
});

test('stores no address and removes private details again', async () => {
  const seeded = ['sip:anna@pbx.example.com', 'anna@example.org', '192.168.4.20', '2001:db8::17', 'fe80:1:2:3:4:5:6:7',
    '+1 902 555 0147', '(902) 555-0148', '9025550149', 'https://example.org/x?y', 'password: hunter2', '+49 30 1234567'];
  await send(newInstall(), report(seeded.join(' | ')), { headers: { 'CF-Connecting-IP': '203.0.113.9' } });
  const dump = [];
  for (const table of ['reports', 'used_challenges', 'counters', 'blocked_keys']) {
    dump.push(...(await db.prepare(`SELECT * FROM ${table}`).all()).results);
  }
  for (const value of [...seeded, '203.0.113.9', 'hunter2']) assert.ok(!JSON.stringify(dump).includes(value), value);
});

test('removes addresses with commas and semicolons whole', () => {
  assert.equal(redact('at https://maps.example/@44.6488,-63.5752,17z now'), 'at [removed] now');
  assert.equal(redact('sip:anna@pbx.example;user=bob'), '[removed]');
});

test('leaves dates, versions and stack lines readable', () => {
  const text = 'Time: 2026-12-23 04:09 UTC\nBuild: 1.2.0-beta.3 (120), Android API 36\n' +
    'java.lang.IllegalStateException\nat androidx.core.a.b(SourceFile:1234)\n#02 pc 00000000000412ab /lib/libre.so';
  // The one accepted loss: a native address of seven or more plain digits.
  assert.equal(redact(text), text.replace('00000000000412', '[removed]'));
});

test('smoke.sh, used after a deployment, works against the Worker', async () => {
  const url = (await mf.ready).origin;
  const { stdout } = await promisify(execFile)(path('smoke.sh'), [url]);
  const [row] = await rows();
  assert.equal(stdout, `PASS ${row.receipt}\n`);
  assert.equal(row.text, 'Smoke test, please delete. Number [removed]');
});
