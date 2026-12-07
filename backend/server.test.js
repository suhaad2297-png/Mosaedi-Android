'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const http = require('node:http');
const { createServer, loadConfig, sanitizeMessages } = require('./server');

const SECRET_KEY = 'sk-test-SECRET-KEY-123';

function listen(server) {
  return new Promise((r) => server.listen(0, '127.0.0.1', () => r(server.address().port)));
}

async function setup(overrides = {}) {
  const seen = [];
  const upstream = http.createServer((req, res) => {
    const chunks = [];
    req.on('data', (c) => chunks.push(c));
    req.on('end', () => {
      seen.push({ headers: req.headers, body: JSON.parse(Buffer.concat(chunks).toString()) });
      if (overrides.upstreamStatus) { res.writeHead(overrides.upstreamStatus); return res.end('{"error":"x"}'); }
      res.writeHead(200, { 'content-type': 'application/json' });
      res.end(JSON.stringify({ content: [{ type: 'text', text: 'أهلًا بك! أنا بخير.' }] }));
    });
  });
  const upPort = await listen(upstream);
  const cfg = { ...loadConfig({}), apiKey: SECRET_KEY, appToken: 'app-token', upstream: `http://127.0.0.1:${upPort}`, ...overrides.cfg };
  const app = createServer(cfg);
  const port = await listen(app);
  const call = (path, { method = 'POST', body, token = 'app-token' } = {}) => fetch(`http://127.0.0.1:${port}${path}`, {
    method,
    headers: { 'content-type': 'application/json', ...(token ? { authorization: `Bearer ${token}` } : {}) },
    body: body === undefined ? undefined : (typeof body === 'string' ? body : JSON.stringify(body)),
  });
  const close = () => { app.close(); upstream.close(); };
  return { call, seen, close };
}

test('health يعمل بدون توكن ويُظهر حالة الإعداد', async () => {
  const s = await setup();
  const r = await s.call('/health', { method: 'GET', token: null });
  const j = await r.json();
  assert.equal(r.status, 200);
  assert.equal(j.aiConfigured, true);
  assert.equal(j.tokenRequired, true);
  assert.ok(!JSON.stringify(j).includes(SECRET_KEY));
  s.close();
});

test('الدردشة تُرجع رد المزوّد وترسل المفتاح للمزوّد فقط', async () => {
  const s = await setup();
  const r = await s.call('/v1/chat', { body: { messages: [{ role: 'user', content: 'مرحبا' }] } });
  const text = await r.text();
  assert.equal(r.status, 200);
  assert.equal(JSON.parse(text).reply, 'أهلًا بك! أنا بخير.');
  assert.ok(!text.includes(SECRET_KEY), 'المفتاح يجب ألا يظهر في الرد');
  assert.equal(s.seen.length, 1);
  assert.equal(s.seen[0].headers['x-api-key'], SECRET_KEY);
  assert.equal(s.seen[0].body.messages[0].content, 'مرحبا');
  assert.ok(s.seen[0].body.system.includes('مساعدي'));
  s.close();
});

test('رفض الطلب بدون توكن أو بتوكن خاطئ', async () => {
  const s = await setup();
  assert.equal((await s.call('/v1/chat', { token: null, body: { messages: [{ role: 'user', content: 'x' }] } })).status, 401);
  assert.equal((await s.call('/v1/chat', { token: 'wrong', body: { messages: [{ role: 'user', content: 'x' }] } })).status, 401);
  assert.equal(s.seen.length, 0);
  s.close();
});

test('503 عندما لا يوجد مفتاح ذكاء اصطناعي', async () => {
  const s = await setup({ cfg: { apiKey: '' } });
  const r = await s.call('/v1/chat', { body: { messages: [{ role: 'user', content: 'x' }] } });
  assert.equal(r.status, 503);
  assert.equal((await r.json()).error, 'ai_not_configured');
  s.close();
});

test('رسائل غير صالحة و JSON غير صالح', async () => {
  const s = await setup();
  assert.equal((await s.call('/v1/chat', { body: { messages: [] } })).status, 400);
  assert.equal((await s.call('/v1/chat', { body: { messages: [{ role: 'system', content: 'x' }] } })).status, 400);
  assert.equal((await s.call('/v1/chat', { body: { messages: [{ role: 'assistant', content: 'x' }] } })).status, 400);
  assert.equal((await s.call('/v1/chat', { body: '{bad json' })).status, 400);
  s.close();
});

test('خطأ المزوّد يتحول إلى 502 بدون تسريب تفاصيل', async () => {
  const s = await setup({ upstreamStatus: 500 });
  const r = await s.call('/v1/chat', { body: { messages: [{ role: 'user', content: 'x' }] } });
  const t = await r.text();
  assert.equal(r.status, 502);
  assert.ok(!t.includes(SECRET_KEY));
  s.close();
});

test('تحديد المعدل 429', async () => {
  const s = await setup({ cfg: { ratePerMinute: 2 } });
  const b = { messages: [{ role: 'user', content: 'x' }] };
  assert.equal((await s.call('/v1/chat', { body: b })).status, 200);
  assert.equal((await s.call('/v1/chat', { body: b })).status, 200);
  assert.equal((await s.call('/v1/chat', { body: b })).status, 429);
  s.close();
});

test('sanitizeMessages: دمج المتتالية وحذف البداية غير الصالحة', () => {
  const out = sanitizeMessages([
    { role: 'assistant', content: 'a0' },
    { role: 'user', content: 'u1' },
    { role: 'user', content: 'u2' },
    { role: 'assistant', content: 'a1' },
    { role: 'user', content: 'u3' },
  ]);
  assert.deepEqual(out, [
    { role: 'user', content: 'u1\nu2' },
    { role: 'assistant', content: 'a1' },
    { role: 'user', content: 'u3' },
  ]);
  assert.equal(sanitizeMessages([{ role: 'user', content: 'x' }, { role: 'assistant', content: 'y' }]), null);
});
