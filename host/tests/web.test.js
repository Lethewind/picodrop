'use strict';

// Run with: node --test host/tests/web.test.js
const test = require('node:test');
const assert = require('node:assert/strict');
const { createHash } = require('node:crypto');
const { readFileSync } = require('node:fs');
const path = require('node:path');

// An open message port would keep this process alive after the last test.
globalThis.MessageChannel = class {
  constructor() {
    this.port1 = {};
    this.port2 = { postMessage: () => setImmediate(() => this.port1.onmessage()) };
  }
};
const { createSender, createPoller, explain, safeName } = require('../web/app.js');

const sha = (bytes) => createHash('sha256').update(bytes).digest('hex');
const pages = ['index.html', 'app.js', 'style.css'].map((name) =>
  [name, readFileSync(path.join(__dirname, '../web', name), 'utf8')]);

/** An in-memory headset that speaks the v1 protocol. */
class Headset {
  constructor() {
    this.key = 'k1';
    this.uploads = new Map();
    this.received = [];
    this.outbox = [];
    this.blobs = new Map();
    this.calls = [];
    this.free = 256;
    this.tray = new Map(); // names by digest
    this.hook = null;
    this.fetch = this.fetch.bind(this);
  }

  offer(id, name, bytes, extra = {}) {
    this.outbox.push({ id, kind: 'file', name, size: bytes.length, sha256: sha(bytes), createdAt: 1, ...extra });
    this.blobs.set(id, bytes);
  }

  async fetch(url, { method, headers, body, signal }) {
    this.calls.push(`${method} ${url}`);
    const custom = this.hook && await this.hook(method, url, signal);
    if (custom) return custom;
    const reply = (value, status = 200) => new Response(JSON.stringify(value), { status });
    if (url === '/v1/pair') return reply({ token: this.key, expiresAt: 0 });
    if (headers.Authorization !== `Bearer ${this.key}`) return reply({ error: 'Unauthorized' }, 401);
    if (url === '/v1/outbox') return reply({ items: this.outbox });
    if (url.startsWith('/v1/outbox/')) return new Response(this.blobs.get(url.slice(11)));
    if (url === '/v1/status') return reply({ capacity: 256, remaining: this.free, receipts: this.received.map((name) => ({ name, state: 'waiting', receivedAt: 1 })) });
    if (url === '/v1/duplicates') {
      const { size, sha256 } = JSON.parse(body);
      const twin = [...this.tray.values()].find((one) => one.size === size && (!sha256 || one.sha256 === sha256));
      return reply(twin && sha256 ? { found: true, id: 'twin', name: twin.name } : { found: Boolean(twin) });
    }
    if (url === '/v1/uploads') {
      if (this.free <= 0) return reply({ error: 'Tray full' }, 507);
      const id = `u${this.calls.length}`;
      this.uploads.set(id, { ...JSON.parse(body), bytes: Buffer.alloc(0) });
      return reply({ id, offset: 0 });
    }
    const id = url.split('/')[3].split('?')[0];
    const upload = this.uploads.get(id);
    if (!upload) return reply({ error: 'Upload missing' }, 404);
    if (method === 'DELETE') { this.uploads.delete(id); return reply({ ok: true }); }
    if (method === 'PUT') {
      upload.bytes = Buffer.concat([upload.bytes, body]);
      return reply({ offset: upload.bytes.length });
    }
    if (method === 'GET') return reply({ offset: upload.bytes.length });
    const digest = JSON.parse(body).sha256;
    assert.equal(digest, sha(upload.bytes));
    this.uploads.delete(id);
    this.received.push(upload.name);
    this.free--;
    return reply({ id, sha256: digest });
  }
}

async function until(check) {
  for (let i = 0; i < 2000; i++) {
    if (check()) return;
    await new Promise((resolve) => setTimeout(resolve, 2));
  }
  assert.fail('condition was never met');
}

async function start(headset, options = {}) {
  const sessions = [];
  const saved = [];
  const sender = createSender({
    fetch: headset.fetch, backoff: 1,
    onSession: (event) => sessions.push(event),
    save: (blob, name) => saved.push({ blob, name }),
    ...options
  });
  await sender.pair('123456');
  return { sender, sessions, saved };
}

const file = (name, size = 10) => new File([new Uint8Array(size).fill(7)], name);
const stalled = (signal) => new Promise((_, reject) =>
  signal.addEventListener('abort', () => reject(new Error('aborted')), { once: true }));

test('the page is self-contained', () => {
  for (const [name, text] of pages) {
    const links = (text.match(/(?:https?:)?\/\/[\w-]+(?:\.[\w-]+)+/g) || []).filter((url) => !url.endsWith('//www.w3.org'));
    assert.deepEqual(links, [], name);
    assert.doesNotMatch(text, /@import|localStorage|sessionStorage|document\.cookie|\beval\(/, name);
  }
  const html = pages[0][1];
  assert.match(html, /default-src 'none'; script-src 'self'; style-src 'self'; connect-src 'self'/);
  assert.deepEqual([...html.matchAll(/(?:src|href)="([^"]+)"/g)].map((m) => m[1]).sort(), ['/app.js', '/style.css', 'data:,']);
});

test('a batch is sent one file at a time, in order, with progress', async () => {
  const headset = new Headset();
  const states = new Map();
  const { sender } = await start(headset, {
    onChange(item) {
      assert.ok(sender.items.filter((one) => one.state === 'sending' || one.state === 'finishing').length <= 1);
      states.set(item.name, [...(states.get(item.name) || []), item.sent]);
    }
  });
  const names = ['a.pdf', 'b.mp4', 'empty.txt', 'big.bin'];
  names.forEach((name, i) => sender.addFile(file(name, [10, 20, 0, 5 * 1024 * 1024][i])));
  await until(() => sender.items.every((item) => item.state === 'done'));
  assert.deepEqual(headset.received, names);
  assert.ok(states.get('big.bin').includes(4 * 1024 * 1024), 'progress after the first slice');
});

test('one file can be cancelled while the rest of the batch goes on', async () => {
  const headset = new Headset();
  headset.hook = (method, url, signal) => method === 'PUT' && headset.received.length === 0 ? stalled(signal) : null;
  const { sender } = await start(headset);
  const [first, second, third] = ['1', '2', '3'].map((name) => sender.addFile(file(name)));
  await until(() => headset.calls.some((call) => call.startsWith('PUT')));
  sender.remove(second);
  headset.hook = null;
  sender.remove(first);
  await until(() => third.state === 'done');
  assert.deepEqual(headset.received, ['3']);
  await until(() => headset.uploads.size === 0);
  assert.ok(headset.calls.some((call) => call.startsWith('DELETE')), 'the partial upload is discarded');
});

test('a full tray refuses before any bytes are sent and can be retried', async () => {
  const headset = new Headset();
  headset.free = 1;
  const { sender } = await start(headset);
  const [first, second] = ['1', '2'].map((name) => sender.addFile(file(name)));
  await until(() => second.state === 'failed');
  assert.equal(first.state, 'done');
  assert.match(second.note, /托盘已满/);
  assert.equal(headset.calls.filter((call) => call.startsWith('PUT')).length, 1);
  assert.match(explain({ code: 'http', status: 507, detail: 'Insufficient space' }), /空间不足/);
  headset.free = 5;
  sender.retry(second);
  await until(() => second.state === 'done');
});

test('returned text stays verbatim and unusable entries are ignored', async () => {
  const headset = new Headset();
  const text = '第一行\r\n  第二行 <b>';
  headset.outbox = [
    { id: 't', kind: 'text', name: '文本', text, createdAt: 2 },
    { id: '..', kind: 'text', text: 'x' }, { id: 'a/b', kind: 'text', text: 'x' },
    { id: 'nodigest', kind: 'file', name: 'x', size: 1 }, null
  ];
  const { sender } = await start(headset);
  await sender.refreshOutbox();
  assert.deepEqual([...sender.outbox.keys()], ['t']);
  assert.equal(sender.outbox.get('t').text, text);
  headset.outbox = [];
  await sender.refreshOutbox();
  assert.equal(sender.outbox.size, 0);
});

test('downloads are verified, named safely and never acknowledged by the page', async () => {
  const headset = new Headset();
  const bytes = Buffer.alloc(9 * 1024 * 1024, 'pico');
  headset.offer('f', '../../\u202Egpj.运行?.exe', bytes);
  headset.offer('bad', 'bad.bin', Buffer.from('right'));
  headset.blobs.set('bad', Buffer.from('wrong'));
  const { sender, saved } = await start(headset);
  await sender.refreshOutbox();
  sender.outbox.forEach(sender.download);
  await until(() => sender.outbox.get('bad').state === 'failed');
  assert.equal(sender.outbox.get('f').state, 'done');
  assert.match(sender.outbox.get('bad').note, /校验不一致/);
  assert.equal(saved.length, 1);
  assert.equal(saved[0].name, '_.._gpj.运行_.exe');
  assert.equal(sha(Buffer.from(await saved[0].blob.arrayBuffer())), sha(bytes));
  assert.ok(!headset.calls.some((call) => call.startsWith('DELETE')));
  assert.ok(headset.calls.every((call) => !call.includes(headset.key)), 'no token in any address');
});

test('an upload and a download can run at the same time', async () => {
  const headset = new Headset();
  headset.offer('f', 'f.bin', Buffer.alloc(24 * 1024 * 1024, 1));
  const { sender } = await start(headset);
  await sender.refreshOutbox();
  const upload = sender.addFile(file('up.bin', 24 * 1024 * 1024));
  const entry = sender.outbox.get('f');
  sender.download(entry);
  await until(() => upload.state === 'done' && entry.state === 'done');
});

test('a download can be cancelled and started again', async () => {
  const headset = new Headset();
  headset.offer('f', 'f.bin', Buffer.from('content'));
  headset.hook = (method, url, signal) => url === '/v1/outbox/f' ? stalled(signal) : null;
  const { sender, saved } = await start(headset);
  await sender.refreshOutbox();
  const entry = sender.outbox.get('f');
  sender.download(entry);
  await until(() => entry.state === 'loading');
  sender.cancelDownload(entry);
  await until(() => entry.state === 'idle');
  assert.equal(saved.length, 0);
  headset.hook = null;
  sender.download(entry);
  await until(() => entry.state === 'done');
  assert.equal(saved.length, 1);
});

test('revoking ends the session, drops the list and saves nothing', async () => {
  const headset = new Headset();
  headset.offer('f', 'f.bin', Buffer.from('content'));
  const { sender, sessions, saved } = await start(headset);
  await sender.refreshOutbox();
  // The headset cuts the stream short when the token goes away in the middle.
  headset.hook = (method, url) => {
    if (url !== '/v1/outbox/f') return null;
    headset.key = 'k2';
    return new Response('con');
  };
  sender.download(sender.outbox.get('f'));
  await until(() => sessions.at(-1).paired === false);
  assert.equal(sessions.at(-1).reason, 'expired');
  assert.equal(sender.outbox.size, 0);
  assert.equal(saved.length, 0);
});

test('a large file the tray already holds is not sent again', async () => {
  const headset = new Headset();
  const size = 5 * 1024 * 1024;
  headset.tray.set('a', { name: '原来的.mp4', size, sha256: sha(Buffer.alloc(size, 7)) });
  const { sender } = await start(headset);
  const same = sender.addFile(file('copy.mp4', size));
  await until(() => same.state === 'done');
  assert.equal(same.twin, '原来的.mp4');
  assert.ok(!headset.calls.includes('POST /v1/uploads'));
  // Equal size with other content still goes through, using the digest that is already known.
  const other = sender.addFile(new File([new Uint8Array(size).fill(8)], 'other.mp4'));
  await until(() => other.state === 'done');
  assert.equal(other.twin, undefined);
  assert.deepEqual(headset.received, ['other.mp4']);
});

test('a receiver without the lookup or status still takes files', async () => {
  const headset = new Headset();
  headset.hook = (method, url) => ['/v1/duplicates', '/v1/status'].includes(url)
    ? new Response('{"error":"x"}', { status: 404 }) : null;
  const { sender } = await start(headset);
  const items = ['1', '2'].map((name) => sender.addFile(file(name, 5 * 1024 * 1024)));
  await until(() => items.every((item) => item.state === 'done'));
  assert.equal(headset.calls.filter((call) => call.endsWith('/v1/duplicates')).length, 1);
  await sender.refreshStatus();
  await sender.refreshStatus();
  assert.equal(headset.calls.filter((call) => call.endsWith('/v1/status')).length, 1);
});

test('polling stops for good once access is revoked', async () => {
  const headset = new Headset();
  const seen = [];
  const results = [];
  let poller;
  const { sender, sessions } = await start(headset, {
    onStatus: (status) => { seen.push(status); if (!status) poller.stop(); }
  });
  poller = createPoller({ ask: sender.refreshStatus, onResult: (error) => results.push(error), base: 2 });
  poller.start();
  await until(() => seen.length >= 3);
  assert.equal(seen[0].remaining, 256);
  headset.key = 'k2';
  await until(() => sessions.at(-1).paired === false);
  assert.equal(seen.at(-1), null);
  const calls = headset.calls.length;
  await new Promise((resolve) => setTimeout(resolve, 60));
  assert.equal(headset.calls.length, calls);
  assert.ok(results.every((error) => error === null));
  assert.ok(headset.calls.every((call) => !call.includes('k1')));
});

test('polling backs off while the headset is away and never overlaps', async () => {
  let running = 0;
  const times = [];
  const poller = createPoller({
    base: 10, max: 40,
    async ask() {
      assert.equal(++running, 1);
      times.push(Date.now());
      await new Promise((resolve) => setTimeout(resolve, 1));
      running--;
      throw new Error('away');
    }
  });
  poller.start();
  poller.start();
  await until(() => times.length === 5);
  poller.stop();
  assert.ok(times[4] - times[3] >= 38, 'the pause grew');
});

test('file names lose paths, reserved names and invisible characters', () => {
  assert.equal(safeName('季度 报告.pdf'), '季度 报告.pdf');
  assert.equal(safeName('C:\\a\\b'), 'C__a_b');
  assert.equal(safeName('con.txt'), '_con.txt');
  assert.equal(safeName(' ..\u0000 '), '未命名文件');
});
