import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { beforeEach, test } from 'node:test';
import worker, { PER_DEVICE_PER_HOUR, TTL_SECONDS } from '../public/_worker.js';

const TOKEN = `phone1.${'a'.repeat(43)}`;
const HOST = 'login.example';
const env = {
  PUBLIC_HOST: HOST,
  TURN_KEY_ID: 'key-id',
  TURN_KEY_SECRET: 'key-secret',
  DEVICE_PHONE1: createHash('sha256').update(TOKEN).digest('hex'),
};
let sent;
let provider;

beforeEach(() => {
  sent = [];
  const counts = new Map();
  provider = () => Response.json(
    { iceServers: [{ urls: ['stun:x'] }, { urls: ['turns:x'], username: 'u', credential: 'c' }] },
    { status: 201 },
  );
  globalThis.caches = {
    default: {
      match: async (key) => counts.get(key)?.clone(),
      put: async (key, value) => void counts.set(key, value),
    },
  };
  globalThis.fetch = async (url, init) => {
    sent.push({ url, init });
    return provider();
  };
});

const call = ({ token = TOKEN, host = HOST, method = 'POST', path = '/v1/turn', settings = env } = {}) =>
  worker.fetch(new Request(`https://${host}${path}`, {
    method, headers: token ? { Authorization: `Bearer ${token}` } : {},
  }), settings);

test('a known phone gets a short-lived login and nothing about the key', async () => {
  const answer = await call();
  assert.equal(answer.status, 200);
  assert.equal(answer.headers.get('Cache-Control'), 'no-store');
  const text = await answer.text();
  assert.doesNotMatch(text, /key-id|key-secret/);
  const body = JSON.parse(text);
  assert.deepEqual(body, { username: 'u', credential: 'c', ttl: TTL_SECONDS });
  assert.deepEqual(JSON.parse(sent[0].init.body), { ttl: TTL_SECONDS, customIdentifier: 'phone1' });
});

test('unknown, wrong, missing and removed tokens get nothing', async () => {
  const removed = { ...env, DEVICE_PHONE1: undefined };
  for (const options of [
    { token: null }, { token: 'phone1' }, { token: `phone1.${'b'.repeat(43)}` },
    { token: `phone2.${'a'.repeat(43)}` }, { settings: removed },
  ]) assert.equal((await call(options)).status, 401);
  assert.equal(sent.length, 0);
});

test('an old deployment name does not answer, even to a known phone', async () => {
  assert.equal((await call({ host: `abc123.${HOST}` })).status, 404);
  assert.equal((await call({ settings: { ...env, PUBLIC_HOST: undefined } })).status, 404);
  assert.equal(sent.length, 0);
});

test('only POST /v1/turn', async () => {
  assert.equal((await call({ method: 'GET' })).status, 405);
  assert.equal((await call({ path: '/' })).status, 404);
});

test('a phone in a loop is stopped', async () => {
  for (let i = 0; i < PER_DEVICE_PER_HOUR; i++) assert.equal((await call()).status, 200);
  assert.equal((await call()).status, 429);
  assert.equal(sent.length, PER_DEVICE_PER_HOUR);
});

test('provider failures are not a login and leak nothing', async () => {
  provider = () => new Response('key-secret', { status: 500 });
  assert.equal(await (await call()).text(), '{"error":"provider"}');
  provider = () => Response.json({ iceServers: [] });
  assert.equal((await call()).status, 502);
  provider = () => { throw new Error('key-secret'); };
  assert.equal(await (await call()).text(), '{"error":"unavailable"}');
});
