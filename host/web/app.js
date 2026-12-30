'use strict';

(() => {
  const CHUNK = 4 * 1024 * 1024; // protocol maximum for one PUT
  const HASH_STEP = 1024 * 1024; // hash this much before letting the page breathe
  const TEXT_LIMIT = 65536;
  const MAX_ATTEMPTS = 4; // consecutive failures without new progress

  // ---------------------------------------------------------------- SHA-256
  // Incremental, because crypto.subtle is absent on plain HTTP and cannot stream.

  const K = new Int32Array([
    0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
    0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
    0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
    0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
    0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
    0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
    0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
    0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2
  ]);
  const W = new Int32Array(64);

  class Sha256 {
    constructor() {
      this.h = new Int32Array([
        0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19
      ]);
      this.tail = new Uint8Array(64);
      this.used = 0;
      this.bytes = 0;
    }

    update(data) {
      let at = 0;
      this.bytes += data.length;
      if (this.used) {
        at = Math.min(64 - this.used, data.length);
        this.tail.set(data.subarray(0, at), this.used);
        this.used += at;
        if (this.used < 64) return this;
        this.blocks(this.tail, 0, 64);
        this.used = 0;
      }
      const end = at + Math.floor((data.length - at) / 64) * 64;
      this.blocks(data, at, end);
      this.tail.set(data.subarray(end));
      this.used = data.length - end;
      return this;
    }

    // Finalizes the state; call once.
    hex() {
      const pad = new Uint8Array(this.used < 56 ? 64 : 128);
      pad.set(this.tail.subarray(0, this.used));
      pad[this.used] = 0x80;
      const view = new DataView(pad.buffer);
      view.setUint32(pad.length - 8, Math.floor(this.bytes / 0x20000000));
      view.setUint32(pad.length - 4, (this.bytes % 0x20000000) * 8);
      this.blocks(pad, 0, pad.length);
      return Array.from(this.h, (word) => (word >>> 0).toString(16).padStart(8, '0')).join('');
    }

    blocks(data, at, end) {
      const h = this.h;
      let h0 = h[0], h1 = h[1], h2 = h[2], h3 = h[3], h4 = h[4], h5 = h[5], h6 = h[6], h7 = h[7];
      for (; at < end; at += 64) {
        for (let i = 0, p = at; i < 16; i++, p += 4) {
          W[i] = (data[p] << 24) | (data[p + 1] << 16) | (data[p + 2] << 8) | data[p + 3];
        }
        for (let i = 16; i < 64; i++) {
          const x = W[i - 15], y = W[i - 2];
          const s0 = ((x >>> 7) | (x << 25)) ^ ((x >>> 18) | (x << 14)) ^ (x >>> 3);
          const s1 = ((y >>> 17) | (y << 15)) ^ ((y >>> 19) | (y << 13)) ^ (y >>> 10);
          W[i] = (W[i - 16] + s0 + W[i - 7] + s1) | 0;
        }
        let a = h0, b = h1, c = h2, d = h3, e = h4, f = h5, g = h6, k = h7;
        for (let i = 0; i < 64; i++) {
          const s1 = ((e >>> 6) | (e << 26)) ^ ((e >>> 11) | (e << 21)) ^ ((e >>> 25) | (e << 7));
          const t1 = (k + s1 + (g ^ (e & (f ^ g))) + K[i] + W[i]) | 0;
          const s0 = ((a >>> 2) | (a << 30)) ^ ((a >>> 13) | (a << 19)) ^ ((a >>> 22) | (a << 10));
          const t2 = (s0 + ((a & b) | (c & (a | b)))) | 0;
          k = g; g = f; f = e; e = (d + t1) | 0;
          d = c; c = b; b = a; a = (t1 + t2) | 0;
        }
        h0 = (h0 + a) | 0; h1 = (h1 + b) | 0; h2 = (h2 + c) | 0; h3 = (h3 + d) | 0;
        h4 = (h4 + e) | 0; h5 = (h5 + f) | 0; h6 = (h6 + g) | 0; h7 = (h7 + k) | 0;
      }
      h[0] = h0; h[1] = h1; h[2] = h2; h[3] = h3; h[4] = h4; h[5] = h5; h[6] = h6; h[7] = h7;
    }
  }

  // ---------------------------------------------------------------- Helpers

  const byteLength = (text) => new TextEncoder().encode(text).length;
  const isOffset = (value, size) => Number.isSafeInteger(value) && value >= 0 && value <= size;
  const cleanCode = (value) => value.normalize('NFKC').replace(/[^0-9]/g, '').slice(0, 6);
  const baseName = (name) => name.split(/[\\/]/).pop() || '未命名文件';

  /** The name offered to the browser: no paths, hidden files, reserved names or direction tricks. */
  function safeName(name) {
    const clean = String(name)
      .replace(/[\u0000-\u001f\u007f-\u009f\u200e\u200f\u202a-\u202e\u2066-\u2069]/g, '')
      .replace(/[<>:"/\\|?*]/g, '_')
      .replace(/^[. ]+|[. ]+$/g, '');
    if (!clean) return '未命名文件';
    return /^(con|prn|aux|nul|com\d|lpt\d)(\.|$)/i.test(clean) ? `_${clean}` : clean;
  }

  /** A lone absolute HTTP(S) address is a url; everything else is text, kept verbatim. */
  function classify(raw) {
    const text = raw.trim();
    if (/^https?:\/\/\S+$/i.test(text)) {
      try {
        if (new URL(text).hostname) return { kind: 'url', text };
      } catch { /* not an address after all */ }
    }
    return { kind: 'text', text: raw };
  }

  /** Files win over links (dragged web images carry both), links win over their plain-text twin. */
  function readDrop(transfer) {
    const files = [];
    let folders = 0;
    for (const item of Array.from(transfer.items || [])) {
      if (item.kind !== 'file') continue;
      const entry = item.webkitGetAsEntry ? item.webkitGetAsEntry() : null;
      if (entry && entry.isDirectory) { folders++; continue; }
      const file = item.getAsFile();
      if (file) files.push(file);
    }
    if (!files.length && !folders) files.push(...Array.from(transfer.files || []));
    if (files.length || folders) return { files, folders, texts: [] };
    const links = transfer.getData('text/uri-list').split(/\r?\n/)
      .filter((line) => line && !line.startsWith('#') && classify(line).kind === 'url');
    const plain = transfer.getData('text/plain');
    return { files, folders, texts: links.length ? links : plain.trim() ? [plain] : [] };
  }

  // Unlike setTimeout, a message port is not throttled to once a second in background tabs.
  // An upload and a download can both be waiting, so each message wakes exactly one of them.
  let channel;
  const resting = [];
  const breathe = () => new Promise((resolve) => {
    if (!channel) {
      channel = new MessageChannel();
      channel.port1.onmessage = () => resting.shift()();
    }
    resting.push(resolve);
    channel.port2.postMessage(0);
  });

  const pause = (ms, signal) => new Promise((resolve, reject) => {
    const stop = () => { clearTimeout(timer); reject(new SendError('aborted')); };
    const timer = setTimeout(() => { signal.removeEventListener('abort', stop); resolve(); }, ms);
    if (signal.aborted) stop();
    else signal.addEventListener('abort', stop, { once: true });
  });

  // ---------------------------------------------------------------- Protocol

  class SendError extends Error {
    /** code: network | aborted | http | protocol | file | unsure | digest */
    constructor(code, { status = 0, detail = '', offset, again = false } = {}) {
      super(code);
      Object.assign(this, { code, status, detail, offset, again });
    }
  }

  function explain(error) {
    switch (error.code) {
      case 'network': return '连接中断，没有发完';
      case 'file': return '读不到这个文件，可能已被移动或修改，请重新选择';
      case 'unsure': return '没收到确认，可能已经送达。请先在头显里看一眼，再决定是否重发';
      case 'digest': return '校验不一致，没有保存，请重新下载';
      case 'protocol': return '接收端的回应无法识别，请确认两端版本一致';
    }
    switch (error.status) {
      case 413: return '超过接收端允许的大小';
      case 422: return '校验不一致，接收端已丢弃，请重新发送';
      case 507: return error.detail === 'Tray full'
        ? '头显托盘已满，请先在头显里清理，再重试' : '接收端空间不足';
      case 502: case 503: case 504: return '接收端暂时不可用，请确认头显里的 PicoDrop 已打开';
    }
    return `接收端没有接受（${error.status}）${error.detail ? `：${error.detail}` : ''}`;
  }

  /**
   * Asks again after a pause, never twice at once. Failures double the pause up to [max].
   * Once stopped it schedules nothing, whatever a request still in flight comes back with.
   */
  function createPoller({ ask, onResult = () => {}, base = 5000, max = 60000 }) {
    let on = false;
    let asking = false;
    let timer = 0;
    let delay = base;

    async function run() {
      clearTimeout(timer);
      if (!on || asking) return;
      asking = true;
      let problem = null;
      try { await ask(); } catch (error) { problem = error; }
      asking = false;
      if (!on) return;
      delay = problem ? Math.min(delay * 2, max) : base;
      onResult(problem);
      timer = setTimeout(run, delay);
    }

    return {
      start() { if (!on) { on = true; delay = base; } return run(); },
      stop() { on = false; clearTimeout(timer); }
    };
  }

  /**
   * Owns the bearer token and the queue. The token lives only in this closure:
   * it is never returned, stored, logged or placed in a URL.
   */
  function createSender({
    fetch, onChange = () => {}, onSession = () => {}, onOutbox = () => {}, onStatus = () => {}, save = () => {}, backoff = 800
  }) {
    const items = [];
    const outbox = new Map(); // what the headset offers, by id
    let downloading = false;
    const busy = { file: false, message: false };
    let session = null;
    let nextKey = 1;

    async function request(method, path, { body, type, token, signal, timeout = 20000 } = {}) {
      const stop = new AbortController();
      const relay = () => stop.abort();
      if (signal) {
        if (signal.aborted) throw new SendError('aborted');
        signal.addEventListener('abort', relay, { once: true });
      }
      const timer = setTimeout(relay, timeout);
      const headers = {};
      if (type) headers['Content-Type'] = type;
      if (token) headers.Authorization = `Bearer ${token}`;
      let response, raw;
      try {
        response = await fetch(path, {
          method, headers, body, signal: stop.signal,
          cache: 'no-store', credentials: 'omit', redirect: 'error', referrerPolicy: 'no-referrer'
        });
        raw = await response.text();
      } catch {
        throw signal && signal.aborted ? new SendError('aborted') : new SendError('network', { again: true });
      } finally {
        clearTimeout(timer);
        if (signal) signal.removeEventListener('abort', relay);
      }
      let data = null;
      try { data = JSON.parse(raw); } catch { /* judged below */ }
      if (!data || typeof data !== 'object') data = null;
      if (!response.ok) {
        const { status } = response;
        throw new SendError('http', {
          status,
          detail: data && typeof data.error === 'string' ? data.error.slice(0, 120) : '',
          offset: data ? data.offset : undefined,
          again: status === 408 || status === 429 || (status >= 500 && status !== 501 && status !== 507)
        });
      }
      if (!data) throw new SendError('protocol');
      return data;
    }

    const json = (method, path, value, options) =>
      request(method, path, { ...options, body: JSON.stringify(value), type: 'application/json' });

    // ---- session

    async function info() {
      const { mode } = await request('GET', '/v1/info', { timeout: 8000 });
      if (mode !== 'headset' && mode !== 'relay') throw new SendError('protocol');
      return mode;
    }

    async function pair(code) {
      const reply = await json('POST', '/v1/pair', { code });
      if (typeof reply.token !== 'string' || !reply.token) throw new SendError('protocol');
      session = { token: reply.token, runs: new Set() };
      onSession({ paired: true, expiresAt: Number(reply.expiresAt) || 0 });
      pump('file');
      pump('message');
    }

    function endSession(reason) {
      const old = session;
      if (!old) return;
      session = null;
      for (const run of old.runs) run.abort();
      outbox.clear();
      onStatus(null);
      onSession({ paired: false, reason });
    }

    // ---- queue

    function add(fields) {
      const item = { key: nextKey++, state: 'waiting', note: '', size: 0, sent: 0, hashed: 0, rate: 0, removed: false, ...fields };
      items.push(item);
      onChange(item);
      pump(item.lane);
      return item;
    }

    const addFile = (file) => add({
      lane: 'file', kind: 'file', file, name: baseName(file.name), size: file.size,
      upload: null, hasher: new Sha256(), digest: '', completing: false
    });

    /** Returns an error message, or '' once queued. */
    function addText(raw) {
      const { kind, text } = classify(raw);
      if (!text.trim()) return '没有可发送的文字';
      if (byteLength(text) > TEXT_LIMIT) return '文字超过 64 KB，请存成文件再发';
      add({ lane: 'message', kind, text, name: text.trim().slice(0, 200).replace(/\s+/g, ' ') });
      return '';
    }

    function retry(item) {
      if (item.state !== 'failed' && item.state !== 'unsure') return;
      if (item.state === 'unsure' && item.lane === 'file') Object.assign(item, { upload: null, completing: false, sent: 0 });
      Object.assign(item, { state: 'waiting', note: '' });
      onChange(item);
      pump(item.lane);
    }

    function remove(item) {
      if (item.state === 'finishing') return; // the receiver may already be publishing it
      item.removed = true;
      items.splice(items.indexOf(item), 1);
      if (item.run) item.run.abort(); // pump() discards the upload once the PUT has stopped
      else discard(item);
      onChange(item);
    }

    /** Best effort: tells the receiver to delete a partial upload nobody will finish. */
    function discard(item) {
      const upload = item.upload;
      item.upload = null;
      if (!upload || item.state === 'done' || item.state === 'unsure') return;
      // The protocol wants Content-Length on DELETE; fetch only guarantees it for a nonempty body.
      json('DELETE', uploadPath(upload), {}, { token: upload.session.token }).catch(() => {});
    }

    async function pump(lane) {
      if (busy[lane] || !session) return;
      const item = items.find((one) => one.lane === lane && one.state === 'waiting');
      if (!item) return;
      const mine = session;
      const run = new AbortController();
      busy[lane] = true;
      mine.runs.add(run);
      Object.assign(item, { run, state: 'sending', note: '', rate: 0 });
      onChange(item);
      try {
        await (lane === 'file' ? sendFile : sendMessage)(item, mine, run.signal);
        Object.assign(item, { state: 'done', file: null, text: null, hasher: null, upload: null });
      } catch (error) {
        settle(item, mine, error instanceof SendError ? error : new SendError('protocol'));
      } finally {
        mine.runs.delete(run);
        item.run = null;
        busy[lane] = false;
        onChange(item);
        pump(lane);
      }
    }

    function settle(item, mine, error) {
      if (item.removed) return discard(item);
      if (error.status === 401 && session === mine) endSession('expired');
      const lost = error.status === 401 || error.code === 'aborted';
      const maybeDelivered = item.lane === 'file' ? lost && item.completing : error.code !== 'http' || error.status >= 500;
      if (error.code === 'unsure' || maybeDelivered) {
        Object.assign(item, { state: 'unsure', note: explain(new SendError('unsure')) });
      } else if (lost) {
        // The queue survives a lost session; a new token needs a new upload id.
        if (error.status !== 401) discard(item);
        Object.assign(item, { state: 'waiting', upload: null, completing: false, sent: 0 });
      } else {
        Object.assign(item, { state: 'failed', note: explain(error) });
      }
    }

    // ---- transfers

    async function sendMessage(item, mine, signal) {
      // No automatic retry: messages have no id to deduplicate by.
      const reply = await json('POST', '/v1/messages', { kind: item.kind, text: item.text }, { token: mine.token, signal });
      if (typeof reply.id !== 'string') throw new SendError('protocol');
    }

    async function sendFile(item, mine, signal) {
      let failures = 0;
      let best = item.sent;
      for (;;) {
        try {
          return await uploadFile(item, mine, signal);
        } catch (error) {
          if (item.sent > best) { best = item.sent; failures = 0; }
          if (!error.again || ++failures >= MAX_ATTEMPTS) throw error;
          Object.assign(item, { state: 'sending', note: `连接不稳，正在重试（${failures}/${MAX_ATTEMPTS - 1}）`, rate: 0 });
          onChange(item);
          await pause(backoff * 2 ** (failures - 1), signal);
        }
      }
    }

    const uploadPath = (upload) => `/v1/uploads/${encodeURIComponent(upload.id)}`;

    /** One pass: create or resume, then hash and send each slice, then verify. */
    async function uploadFile(item, mine, signal) {
      const auth = { token: mine.token, signal };
      const { file, size } = item;

      if (item.upload && item.upload.session !== mine) item.upload = null;
      if (item.upload) {
        try {
          const { offset } = await request('GET', uploadPath(item.upload), auth);
          if (!isOffset(offset, size)) throw new SendError('protocol');
          item.sent = offset;
        } catch (error) { throw missing(item, error); }
      } else {
        if (await alreadyThere(item, mine, signal)) return;
        const reply = await json('POST', '/v1/uploads',
          { name: item.name, size, mime: file.type || 'application/octet-stream' }, auth);
        if (typeof reply.id !== 'string' || !reply.id || !isOffset(reply.offset, size)) throw new SendError('protocol');
        item.upload = { id: reply.id, session: mine };
        item.sent = reply.offset;
      }
      item.note = '';
      onChange(item);

      let conflicts = 0;
      while (item.sent < size) {
        const from = item.sent;
        const to = Math.min(from + CHUNK, size);
        const began = Date.now();
        await hashUpTo(item, from, signal);
        const bytes = await readSlice(file, from, to);
        await hashBytes(item, bytes.subarray(Math.min(item.hashed - from, bytes.length)), signal);
        try {
          const { offset } = await request('PUT', `${uploadPath(item.upload)}?offset=${from}`,
            { ...auth, body: bytes, type: 'application/octet-stream', timeout: 120000 });
          if (offset !== to) throw new SendError('protocol');
          item.sent = to;
          const rate = (to - from) / Math.max(1, Date.now() - began) * 1000;
          item.rate = item.rate ? item.rate * 0.7 + rate * 0.3 : rate;
        } catch (error) {
          if (error.status !== 409 || !isOffset(error.offset, size) || ++conflicts > 5) throw missing(item, error);
          item.sent = error.offset; // the receiver's count is authoritative
        }
        onChange(item);
      }

      await hashUpTo(item, size, signal);
      item.digest ||= item.hasher.hex();
      Object.assign(item, { state: 'finishing', completing: true });
      onChange(item);
      let reply;
      try {
        reply = await json('POST', `${uploadPath(item.upload)}/complete`, { sha256: item.digest }, { ...auth, timeout: 600000 });
      } catch (error) {
        // A clear refusal means it was not published. Silence or a gateway error proves nothing.
        if (error.code === 'http' && error.status < 500 && error.status !== 404) item.completing = false;
        if (error.status === 422) resetFile(item);
        if (error.status === 409) error.again = true;
        throw missing(item, error);
      }
      if (reply.sha256 !== item.digest) throw new SendError('protocol');
      if (reply.duplicate === true) item.twin = typeof reply.name === 'string' ? reply.name : item.name;
      item.completing = false;
    }

    /** Asks by size first, so a file is only read ahead of sending when it may be there already. */
    async function alreadyThere(item, mine, signal) {
      if (item.size <= CHUNK || mine.noLookup) return false;
      const auth = { token: mine.token, signal };
      try {
        const hint = await json('POST', '/v1/duplicates', { size: item.size }, auth);
        if (hint.found !== true) return false;
        item.note = '头显里有同样大小的文件，正在比对内容';
        onChange(item);
        await hashUpTo(item, item.size, signal);
        item.digest ||= item.hasher.hex();
        const match = await json('POST', '/v1/duplicates', { size: item.size, sha256: item.digest }, auth);
        if (match.found !== true) return false;
        item.twin = typeof match.name === 'string' ? match.name : item.name;
        return true;
      } catch (error) {
        if (error.status === 401 || error.code === 'aborted' || error.code === 'file') throw error;
        // The host relay and older headsets have no lookup. Sending the file always works.
        if (error.status === 404) mine.noLookup = true;
        return false;
      }
    }

    /** 404 means the upload is gone: restart it, unless it may have been published already. */
    function missing(item, error) {
      if (error.status !== 404) return error;
      if (item.completing) return new SendError('unsure');
      item.upload = null;
      error.again = true;
      return error;
    }

    function resetFile(item) {
      Object.assign(item, { upload: null, hasher: new Sha256(), digest: '', hashed: 0, sent: 0 });
    }

    async function readSlice(file, from, to) {
      let buffer;
      try { buffer = await file.slice(from, to).arrayBuffer(); } catch { throw new SendError('file'); }
      if (buffer.byteLength !== to - from) throw new SendError('file');
      return new Uint8Array(buffer);
    }

    async function hashUpTo(item, end, signal) {
      while (item.hashed < end) {
        await hashBytes(item, await readSlice(item.file, item.hashed, Math.min(item.hashed + CHUNK, end)), signal);
      }
    }

    async function hashBytes(item, bytes, signal) {
      for (let at = 0; at < bytes.length; at += HASH_STEP) {
        if (signal.aborted) throw new SendError('aborted');
        const part = bytes.subarray(at, at + HASH_STEP);
        item.hasher.update(part);
        item.hashed += part.length;
        onChange(item);
        await breathe();
      }
    }

    // ---- headset to browser

    /** Keeps the state of known entries. A revoked token ends the session here at the latest. */
    async function refreshOutbox() {
      const mine = session;
      if (!mine) return;
      let reply;
      try {
        reply = await request('GET', '/v1/outbox', { token: mine.token });
      } catch (error) {
        if (error.status === 401 && session === mine) endSession('expired');
        throw error;
      }
      if (session !== mine) return;
      if (!Array.isArray(reply.items)) throw new SendError('protocol');
      const seen = new Set();
      for (const raw of reply.items) {
        const entry = readEntry(raw);
        if (!entry) continue;
        seen.add(entry.id);
        if (!outbox.has(entry.id)) outbox.set(entry.id, entry);
      }
      for (const [id, entry] of outbox) if (!seen.has(id) && entry.state !== 'loading') outbox.delete(id);
      onOutbox();
    }

    /** Tray room and what became of this browser's own deliveries. */
    async function refreshStatus() {
      const mine = session;
      if (!mine || mine.noStatus) return;
      const run = new AbortController();
      mine.runs.add(run);
      try {
        const reply = await request('GET', '/v1/status', { token: mine.token, signal: run.signal });
        if (session === mine) onStatus(readStatus(reply));
      } catch (error) {
        if (error.status === 404) { mine.noStatus = true; return; }
        if (error.status === 401 && session === mine) endSession('expired');
        throw error;
      } finally {
        mine.runs.delete(run);
      }
    }

    function readStatus({ capacity, remaining, receipts }) {
      if (!isOffset(capacity, 1e6) || !isOffset(remaining, capacity) || !Array.isArray(receipts)) throw new SendError('protocol');
      return {
        capacity, remaining,
        receipts: receipts.slice(0, 6)
          .filter((one) => one && typeof one.name === 'string' && typeof one.state === 'string')
          .map(({ name, state, receivedAt }) => ({ name, state, receivedAt: Number(receivedAt) || 0 }))
      };
    }

    function readEntry(raw) {
      if (!raw || typeof raw.id !== 'string' || !/^[\w~-][\w.~-]*$/.test(raw.id)) return null;
      const shared = { id: raw.id, kind: String(raw.kind), createdAt: Number(raw.createdAt) || 0, state: 'idle', note: '', received: 0 };
      if (typeof raw.text === 'string') return { ...shared, text: raw.text, name: raw.text.trim().slice(0, 200).replace(/\s+/g, ' ') };
      if (typeof raw.name !== 'string' || !/^[0-9a-f]{64}$/.test(raw.sha256) || !isOffset(raw.size, Number.MAX_SAFE_INTEGER)) return null;
      return { ...shared, name: raw.name, size: raw.size, sha256: raw.sha256 };
    }

    function download(entry) {
      if (!session || !entry.sha256 || entry.state === 'queued' || entry.state === 'loading') return;
      Object.assign(entry, { state: 'queued', note: '', received: 0 });
      onOutbox();
      pumpDownloads();
    }

    function cancelDownload(entry) {
      if (entry.run) entry.run.abort();
      else if (entry.state === 'queued') entry.state = 'idle';
      onOutbox();
    }

    async function pumpDownloads() {
      if (downloading || !session) return;
      const entry = Array.from(outbox.values()).find((one) => one.state === 'queued');
      if (!entry) return;
      const mine = session;
      const run = new AbortController();
      downloading = true;
      mine.runs.add(run);
      Object.assign(entry, { run, state: 'loading' });
      onOutbox();
      try {
        save(await fetchFile(entry, mine, run.signal), safeName(entry.name));
        entry.state = 'done';
      } catch (raw) {
        const error = raw instanceof SendError ? raw : new SendError('protocol');
        if (error.status === 401 && session === mine) endSession('expired');
        if (error.code === 'aborted') entry.state = 'idle';
        else Object.assign(entry, { state: 'failed', note: explainDownload(error) });
        // Revoking cuts the stream short, which looks like a network fault. Asking again tells them apart.
        if (error.code === 'network' || error.status === 404) refreshOutbox().catch(() => {});
      } finally {
        mine.runs.delete(run);
        entry.run = null;
        downloading = false;
        onOutbox();
        pumpDownloads();
      }
    }

    /** The token travels in a header, so the bytes come through fetch rather than a plain link. */
    async function fetchFile(entry, mine, signal) {
      const stop = new AbortController();
      const relay = () => stop.abort();
      signal.addEventListener('abort', relay, { once: true });
      let timer;
      const alive = () => { clearTimeout(timer); timer = setTimeout(relay, 30000); };
      const hasher = new Sha256();
      const parts = [];
      let batch = [];
      let held = 0;
      try {
        if (signal.aborted) throw new SendError('aborted');
        alive();
        const response = await fetch(`/v1/outbox/${encodeURIComponent(entry.id)}`, {
          method: 'GET', headers: { Authorization: `Bearer ${mine.token}` }, signal: stop.signal,
          cache: 'no-store', credentials: 'omit', redirect: 'error', referrerPolicy: 'no-referrer'
        });
        if (!response.ok) throw new SendError('http', { status: response.status });
        const reader = response.body.getReader();
        for (;;) {
          alive();
          const { done, value } = await reader.read();
          if (done) break;
          entry.received += value.length;
          if (entry.received > entry.size) throw new SendError('protocol');
          hasher.update(value);
          batch.push(value);
          held += value.length;
          if (held >= CHUNK) {
            // Blobs can leave the script heap, so a long video does not have to fit in it.
            parts.push(new Blob(batch));
            batch = [];
            held = 0;
            await breathe();
          }
          onOutbox();
        }
      } catch (error) {
        stop.abort();
        if (signal.aborted) throw new SendError('aborted');
        throw error instanceof SendError ? error : new SendError('network');
      } finally {
        clearTimeout(timer);
        signal.removeEventListener('abort', relay);
      }
      if (entry.received !== entry.size) throw new SendError('network');
      if (hasher.hex() !== entry.sha256) throw new SendError('digest');
      return new Blob([...parts, ...batch], { type: 'application/octet-stream' });
    }

    function explainDownload(error) {
      if (error.code === 'network') return '连接中断，没有下完，请重新下载';
      if (error.status === 404) return '头显里已经没有这个文件了';
      if (error.status === 409) return '另一台设备正在取回这个文件，请稍后再试';
      return explain(error);
    }

    return {
      outbox, refreshOutbox, refreshStatus, download, cancelDownload,
      items, info, pair, forget: () => endSession('forgotten'), addFile, addText, retry, remove
    };
  }

  // Command-line checks load the logic without a page. Browsers never take this branch.
  if (typeof document === 'undefined') {
    module.exports = { Sha256, classify, cleanCode, safeName, readDrop, createSender, createPoller, explain, CHUNK };
    return;
  }

  // ---------------------------------------------------------------- Page

  const $ = (id) => document.getElementById(id);
  const page = document.body;
  const codeInput = $('code');
  const cells = Array.from(document.querySelectorAll('.cells i'));
  const textInput = $('text');
  const rows = new Map();
  const dirty = new Set();
  let mode = '';
  let pairing = false;
  let paired = false;
  const offers = new Map();
  let outboxTimer = 0;
  const sender = createSender({
    fetch: (...args) => window.fetch(...args),
    onChange(item) {
      if (!dirty.size) setTimeout(paint, 60);
      dirty.add(item);
    },
    onOutbox() {
      if (!outboxTimer) outboxTimer = setTimeout(paintOutbox, 60);
    },
    onStatus: paintStatus,
    save: saveFile,
    onSession
  });

  const say = (text) => { $('live').textContent = text; };

  const poller = createPoller({
    async ask() {
      await sender.refreshOutbox();
      await sender.refreshStatus();
    },
    onResult(error) {
      $('returns-note').textContent = !error ? ''
        : error.code === 'network' ? '暂时连不上头显，会自动重试' : explain(error);
    }
  });
  document.addEventListener('visibilitychange', syncOutbox);
  $('refresh').addEventListener('click', () => poller.start());

  // ---- connection and pairing

  const codeSource = () => mode === 'relay'
    ? '在运行 pico-drop web 的主机终端里查看六位码，五分钟内有效，只能用一次。'
    : mode === 'headset'
      ? '戴上头显，在 PicoDrop 窗口里查看六位码，五分钟内有效，只能用一次。'
      : '在头显的 PicoDrop 窗口或主机终端里查看六位码。';

  function showLink(state, text) {
    page.dataset.link = state;
    $('link-text').textContent = text;
  }

  async function connect() {
    $('reconnect').hidden = true;
    showLink('unpaired', '正在连接');
    try {
      mode = await sender.info();
      if (!paired) showLink('unpaired', mode === 'relay' ? '已连上主机，等待配对' : '已连上头显，等待配对');
    } catch {
      if (!paired) {
        showLink('offline', '连接不上');
        $('reconnect').hidden = false;
      }
    }
    $('pair-help').textContent = codeSource();
    syncOutbox();
  }

  function showCode() {
    const { value } = codeInput;
    cells.forEach((cell, index) => {
      cell.textContent = value[index] || '';
      cell.classList.toggle('next', index === Math.min(value.length, 5));
    });
    $('pair-submit').disabled = pairing || value.length !== 6;
  }

  function pairProblem(error) {
    if (error.code === 'network') return '没有收到回应。请检查是否在同一个局域网，然后重试；如果提示码无效，请换一个新码。';
    if (error.status === 429) return '试得太频繁了，请稍等再试。';
    if (error.status >= 400 && error.status < 500) {
      return `六位码不对或已失效。请在${mode === 'relay' ? '主机终端' : mode === 'headset' ? '头显' : '头显或主机'}上取一个新码。`;
    }
    return explain(error);
  }

  async function submitCode() {
    if (pairing || codeInput.value.length !== 6) return;
    pairing = true;
    $('pair-error').textContent = '';
    $('pair-submit').textContent = '正在配对';
    showCode();
    try {
      await sender.pair(codeInput.value);
    } catch (error) {
      $('pair-error').textContent = pairProblem(error);
      codeInput.focus();
    } finally {
      pairing = false;
      codeInput.value = '';
      $('pair-submit').textContent = '配对';
      showCode();
    }
  }

  function onSession({ paired: now, expiresAt, reason }) {
    paired = now;
    $('pair').hidden = now;
    $('compose').hidden = !now;
    $('forget').hidden = !now;
    if (now) {
      const until = expiresAt && new Date(expiresAt).toLocaleString('zh-CN',
        { month: 'numeric', day: 'numeric', hour: '2-digit', minute: '2-digit' });
      showLink('paired', until ? `已配对，${until} 前有效` : '已配对');
      say('配对成功，可以发送了');
      $('pick').focus({ preventScroll: true });
    } else {
      showLink('unpaired', '等待配对');
      $('pair-error').textContent = reason === 'expired' ? '授权已失效，请用新的六位码重新配对。没发完的内容还在，配对后会继续。' : '';
      codeInput.focus();
    }
    for (const item of sender.items) dirty.add(item);
    paint();
    if (now && !mode) connect();
    else syncOutbox();
  }

  codeInput.addEventListener('input', (event) => {
    if (event.isComposing) return;
    codeInput.value = cleanCode(codeInput.value);
    $('pair-error').textContent = '';
    showCode();
    submitCode();
  });
  codeInput.addEventListener('compositionend', () => {
    codeInput.value = cleanCode(codeInput.value);
    showCode();
    submitCode();
  });
  $('pair-form').addEventListener('submit', (event) => { event.preventDefault(); submitCode(); });
  $('reconnect').addEventListener('click', connect);
  $('forget').addEventListener('click', () => sender.forget());

  // ---- adding things

  function addFiles(files, folders = 0) {
    for (const file of files) sender.addFile(file);
    const added = files.length ? `已加入 ${files.length} 个文件` : '';
    const skipped = folders ? '文件夹不能直接发送，请先压缩成一个文件' : '';
    notice(skipped);
    say([added, skipped].filter(Boolean).join('。'));
  }

  function addTexts(texts) {
    const problem = texts.map((text) => sender.addText(text)).find(Boolean) || '';
    notice(problem);
    say(problem || '已加入发送');
  }

  const trayHelp = Array.from($('tray-help').childNodes);
  function notice(problem) {
    $('tray-help').classList.toggle('error', Boolean(problem));
    if (problem) $('tray-help').textContent = problem;
    else $('tray-help').replaceChildren(...trayHelp);
  }

  function noteText() {
    const { value } = textInput;
    const blank = !value.trim();
    const over = byteLength(value) > TEXT_LIMIT;
    const note = $('text-note');
    note.classList.toggle('over', over);
    note.textContent = over ? '超过 64 KB，请存成文件再发'
      : blank ? '' : classify(value).kind === 'url' ? '会作为网址发送' : '会作为文字发送';
    $('text-submit').disabled = blank || over;
    $('text-submit').textContent = !blank && classify(value).kind === 'url' ? '发送网址' : '发送文字';
  }

  function sendText() {
    if ($('text-submit').disabled) return;
    addTexts([textInput.value]);
    textInput.value = '';
    noteText();
    textInput.focus();
  }

  textInput.addEventListener('input', noteText);
  textInput.addEventListener('keydown', (event) => {
    if (event.key === 'Enter' && (event.ctrlKey || event.metaKey) && !event.isComposing) {
      event.preventDefault();
      sendText();
    }
  });
  $('text-form').addEventListener('submit', (event) => { event.preventDefault(); sendText(); });

  const picker = $('files');
  $('tray').addEventListener('click', () => picker.click());
  picker.addEventListener('click', (event) => event.stopPropagation());
  picker.addEventListener('change', () => {
    addFiles(Array.from(picker.files));
    picker.value = ''; // so the same file can be picked again
  });

  const has = (transfer, type) => Array.from(transfer ? transfer.types : []).includes(type);
  const editable = (target) => target instanceof Element && target.closest('textarea, input');
  // Text dropped into a field belongs to that field. Files never do.
  const ours = (event) => has(event.dataTransfer, 'Files') || (!editable(event.target)
    && (has(event.dataTransfer, 'text/plain') || has(event.dataTransfer, 'text/uri-list')));
  const dragging = (on) => { if (on) page.dataset.drag = ''; else delete page.dataset.drag; };

  for (const type of ['dragenter', 'dragover']) {
    document.addEventListener(type, (event) => {
      const take = ours(event);
      dragging(take);
      if (!take) return;
      event.preventDefault();
      event.dataTransfer.dropEffect = 'copy';
    });
  }
  document.addEventListener('dragleave', (event) => { if (!event.relatedTarget) dragging(false); });
  document.addEventListener('dragend', () => dragging(false));
  document.addEventListener('drop', (event) => {
    dragging(false);
    if (!ours(event)) return;
    event.preventDefault();
    const { files, folders, texts } = readDrop(event.dataTransfer);
    if (files.length || folders) addFiles(files, folders);
    else if (texts.length) addTexts(texts);
  });
  document.addEventListener('dragstart', (event) => event.preventDefault());

  document.addEventListener('paste', (event) => {
    const data = event.clipboardData;
    if (!data) return;
    const text = data.getData('text/plain');
    if (data.files.length && !text) {
      event.preventDefault();
      addFiles(Array.from(data.files));
    } else if (text && paired && !editable(event.target)) {
      event.preventDefault();
      textInput.value += text;
      noteText();
      textInput.focus();
    }
  });

  // ---- queue

  function formatSize(bytes) {
    if (bytes < 1024) return `${bytes} B`;
    const unit = bytes < 1024 ** 2 ? 1 : bytes < 1024 ** 3 ? 2 : 3;
    const value = bytes / 1024 ** unit;
    return `${value.toFixed(value < 100 ? 1 : 0)} ${['', 'KB', 'MB', 'GB'][unit]}`;
  }

  function formatLeft(seconds) {
    if (seconds < 60) return `约剩 ${Math.max(1, Math.ceil(seconds))} 秒`;
    if (seconds < 3600) return `约剩 ${Math.ceil(seconds / 60)} 分钟`;
    return `约剩 ${(seconds / 3600).toFixed(1)} 小时`;
  }

  const percent = (part, whole) => whole ? Math.floor(part / whole * 100) : 100;

  function describe(item) {
    const isFile = item.lane === 'file';
    switch (item.state) {
      case 'waiting': return `${isFile ? `${formatSize(item.size)}，` : ''}${paired ? '排队中' : '等待配对'}`;
      case 'finishing': return '已传完，正在核对完整性';
      case 'done': if (item.twin) return `头显里已有相同内容「${item.twin}」，没有重复存放`;
        return isFile ? `${formatSize(item.size)}，已送达，校验一致（${item.digest.slice(0, 8)}）` : '已送达';
      case 'failed': case 'unsure': return item.note;
    }
    if (!isFile) return '正在发送';
    if (item.note) return item.note;
    const parts = [
      `已发 ${formatSize(item.sent)} / ${formatSize(item.size)}`,
      `已校验 ${percent(item.hashed, item.size)}%`
    ];
    if (item.rate) parts.push(`${formatSize(Math.round(item.rate))}/s`, formatLeft((item.size - item.sent) / item.rate));
    return parts.join('，');
  }

  function badge(item) {
    if (item.kind === 'url') return '网址';
    if (item.kind === 'text') return '文字';
    const match = /\.([a-z0-9]{1,4})$/i.exec(item.name);
    return match ? match[1].toUpperCase() : '文件';
  }

  const KINDS = [
    ['comic', /\.(cbz|cbr|cb7)$/i], ['pdf', /\.pdf$/i], ['app', /\.apk$/i],
    ['video', /\.(mp4|mkv|mov|webm|avi|m4v|ts)$/i], ['image', /\.(png|jpe?g|gif|webp|heic|avif|bmp|svg)$/i]
  ];

  /** Only picks the colour of a small dot; the receiver decides the real type. */
  function tint(item) {
    if (item.kind !== 'file') return item.kind;
    const match = KINDS.find(([, pattern]) => pattern.test(item.name));
    return match ? match[0] : 'file';
  }

  function makeRow(item) {
    const root = $('item-template').content.firstElementChild.cloneNode(true);
    const part = (name) => root.querySelector(`.${name}`);
    const row = { root, meta: part('meta'), bar: part('bar'), hashed: part('hashed'), sent: part('sent'), retry: part('retry'), drop: part('drop'), state: '' };
    part('badge').textContent = badge(item);
    part('kind').dataset.kind = tint(item);
    part('title').textContent = item.name;
    part('name').title = item.name;
    row.bar.setAttribute('aria-label', `${item.name} 的发送进度`);
    row.retry.setAttribute('aria-label', `重试 ${item.name}`);
    row.retry.addEventListener('click', () => { sender.retry(item); row.drop.focus(); });
    row.drop.addEventListener('click', () => {
      const near = root.nextElementSibling || root.previousElementSibling;
      sender.remove(item);
      const target = near && near.querySelector('.drop:not([hidden])');
      (target || $('pick')).focus({ preventScroll: true });
    });
    $('items').prepend(root); // newest first
    rows.set(item, row);
    return row;
  }

  function paint() {
    for (const item of dirty) {
      const row = rows.get(item);
      if (item.removed) {
        if (row) row.root.remove();
        rows.delete(item);
      } else {
        paintRow(item, row || makeRow(item));
      }
    }
    dirty.clear();
    const count = (...states) => sender.items.filter((item) => states.includes(item.state)).length;
    $('queue').hidden = !sender.items.length;
    $('retry-all').hidden = count('failed') < 2;
    $('clear-done').hidden = !count('done');
    $('cancel-all').hidden = count('waiting', 'sending') < 2;
    paintTotal();
    $('keep-open').hidden = !count('sending', 'finishing');
  }

  /** One line for the whole batch, once there is more than one file to add up. */
  function paintTotal() {
    const files = sender.items.filter((item) => item.lane === 'file');
    const size = files.reduce((sum, item) => sum + item.size, 0);
    const sent = files.reduce((sum, item) => sum + (item.state === 'done' ? item.size : item.sent), 0);
    const done = files.filter((item) => item.state === 'done').length;
    $('total').hidden = files.length < 2;
    const parts = [`${files.length} 个文件，已送达 ${done} 个`, `${formatSize(sent)} / ${formatSize(size)}`];
    const active = files.find((item) => item.state === 'sending' && item.rate);
    if (active) {
      const left = files.filter((item) => item.state === 'sending' || item.state === 'waiting')
        .reduce((sum, item) => sum + item.size - item.sent, 0);
      parts.push(`${formatSize(Math.round(active.rate))}/s`, formatLeft(left / active.rate));
    }
    $('total').textContent = parts.join('，');
  }

  function paintRow(item, row) {
    const isFile = item.lane === 'file';
    const { state } = item;
    row.meta.textContent = describe(item);
    row.bar.hidden = !isFile || state === 'done' || state === 'unsure';
    if (isFile) {
      const share = item.size ? item.sent / item.size : Number(state === 'finishing');
      row.hashed.style.transform = `scaleX(${item.size ? item.hashed / item.size : 1})`;
      row.sent.style.transform = `scaleX(${share})`;
      row.bar.setAttribute('aria-valuenow', String(Math.floor(share * 100)));
    }
    if (state === row.state) return;
    row.state = state;
    row.root.dataset.state = state;
    row.retry.hidden = state !== 'failed' && state !== 'unsure';
    row.retry.textContent = state === 'unsure' ? '重发' : '重试';
    row.retry.setAttribute('aria-label', `${row.retry.textContent} ${item.name}`);
    row.drop.hidden = state === 'finishing';
    row.drop.textContent = state === 'waiting' || state === 'sending' ? '取消' : '移除';
    row.drop.setAttribute('aria-label', `${row.drop.textContent} ${item.name}`);
    if (state === 'done') say(item.twin ? `${item.name}：头显里已有相同内容` : `${item.name} 已送达`);
    if (state === 'failed' || state === 'unsure') say(`${item.name}：${item.note}`);
  }

  $('retry-all').addEventListener('click', () => {
    // Items that may already have arrived are left for the user to decide one by one.
    sender.items.filter((item) => item.state === 'failed').forEach(sender.retry);
    $('pick').focus({ preventScroll: true });
  });
  $('cancel-all').addEventListener('click', () => {
    sender.items.filter((item) => item.state === 'waiting' || item.state === 'sending').forEach(sender.remove);
    say('已取消没有发完的内容');
    $('pick').focus({ preventScroll: true });
  });
  $('clear-done').addEventListener('click', () => {
    sender.items.filter((item) => item.state === 'done').forEach(sender.remove);
    $('pick').focus({ preventScroll: true });
  });

  // ---- what the headset sends back

  /** Only the headset itself offers returns; the relay token can upload and nothing else. */
  function syncOutbox() {
    const show = paired && mode === 'headset';
    $('returns').hidden = !show;
    paintOutbox();
    if (show && !document.hidden) poller.start();
    else poller.stop();
  }

  function paintStatus(status) {
    $('room').hidden = !status;
    const receipts = status ? status.receipts : [];
    $('receipts-title').hidden = $('receipts').hidden = !receipts.length;
    if (!status) return $('receipts').replaceChildren();
    const used = status.capacity - status.remaining;
    $('room').textContent = status.remaining
      ? `托盘已用 ${used} / ${status.capacity}，还能放 ${status.remaining} 项` : '托盘已满，请先在头显里清理';
    const states = { waiting: '已收到', done: '已处理', removed: '已移除', missing: '文件已失效' };
    $('receipts').replaceChildren(...receipts.map((receipt) => {
      const row = document.createElement('li');
      const name = document.createElement('span');
      const state = document.createElement('span');
      name.className = 'title';
      name.textContent = name.title = receipt.name;
      state.className = 'soft';
      state.textContent = states[receipt.state] || '已收到';
      row.append(name, state);
      return row;
    }));
  }

  function saveFile(blob, name) {
    const link = document.createElement('a');
    link.href = URL.createObjectURL(blob);
    link.download = name;
    document.body.append(link);
    link.click();
    link.remove();
    setTimeout(() => URL.revokeObjectURL(link.href), 60000);
  }

  /** navigator.clipboard is missing on plain HTTP, so fall back to the older copy command. */
  async function copyText(text) {
    if (navigator.clipboard) {
      try {
        await navigator.clipboard.writeText(text);
        return true;
      } catch { /* try the command below */ }
    }
    const before = document.activeElement;
    const field = document.createElement('textarea');
    field.className = 'sr';
    field.readOnly = true;
    field.value = text;
    document.body.append(field);
    field.select();
    field.setSelectionRange(0, text.length);
    const verbatim = (event) => {
      event.preventDefault();
      event.clipboardData.setData('text/plain', text);
    };
    document.addEventListener('copy', verbatim);
    let copied = false;
    try { copied = document.execCommand('copy'); } catch { /* reported by the caller */ }
    document.removeEventListener('copy', verbatim);
    field.remove();
    if (before) before.focus({ preventScroll: true });
    return copied;
  }

  function makeOffer(entry) {
    const root = $('return-template').content.firstElementChild.cloneNode(true);
    const part = (name) => root.querySelector(`.${name}`);
    const row = { root, meta: part('meta'), bar: part('bar'), sent: part('sent'), act: part('act') };
    const file = Boolean(entry.sha256);
    const label = { kind: file ? 'file' : entry.kind, name: entry.name };
    part('badge').textContent = badge(label);
    part('kind').dataset.kind = tint(label);
    part('title').textContent = entry.name;
    part('name').title = entry.name;
    row.bar.setAttribute('aria-label', `${entry.name} 的下载进度`);
    row.act.addEventListener('click', async () => {
      if (file) {
        if (entry.state === 'queued' || entry.state === 'loading') sender.cancelDownload(entry);
        else sender.download(entry);
        return;
      }
      const copied = await copyText(entry.text);
      entry.note = copied ? '已复制' : '浏览器不允许复制，请长按或选中文字手动复制';
      say(entry.note);
      paintOffer(entry, row);
      setTimeout(() => { entry.note = ''; paintOffer(entry, row); }, copied ? 2000 : 6000);
    });
    offers.set(entry.id, row);
    return row;
  }

  function paintOutbox() {
    clearTimeout(outboxTimer);
    outboxTimer = 0;
    for (const [id, row] of offers) {
      if (sender.outbox.has(id)) continue;
      row.root.remove();
      offers.delete(id);
    }
    const entries = Array.from(sender.outbox.values()).sort((a, b) => b.createdAt - a.createdAt);
    entries.forEach((entry, index) => {
      const row = offers.get(entry.id) || makeOffer(entry);
      const place = $('return-items').children[index];
      if (place !== row.root) $('return-items').insertBefore(row.root, place || null);
      paintOffer(entry, row);
    });
    $('returns-empty').hidden = entries.length > 0;
  }

  function paintOffer(entry, row) {
    const file = Boolean(entry.sha256);
    const busy = entry.state === 'queued' || entry.state === 'loading';
    const share = percent(entry.received, entry.size);
    const changed = row.state !== entry.state;
    row.state = entry.state;
    row.root.dataset.state = entry.state;
    row.bar.hidden = entry.state !== 'loading';
    if (file) {
      row.sent.style.transform = `scaleX(${share / 100})`;
      row.bar.setAttribute('aria-valuenow', String(share));
      row.meta.textContent = {
        queued: '排队下载',
        loading: `已下载 ${formatSize(entry.received)} / ${formatSize(entry.size)}，${share}%`,
        done: `${formatSize(entry.size)}，校验一致，已交给浏览器保存`,
        failed: entry.note
      }[entry.state] || formatSize(entry.size);
      row.act.textContent = busy ? '取消' : entry.state === 'failed' ? '重试' : entry.state === 'done' ? '再次下载' : '下载';
    } else {
      row.meta.textContent = entry.note || (entry.kind === 'url' ? '网址' : '文字');
      row.act.textContent = '复制';
    }
    row.act.setAttribute('aria-label', `${row.act.textContent} ${entry.name}`);
    if (changed && entry.state === 'done') say(`${entry.name} 已下载`);
    if (changed && entry.state === 'failed') say(`${entry.name}：${entry.note}`);
  }

  window.addEventListener('beforeunload', (event) => {
    const moving = Array.from(sender.outbox.values()).some((entry) => entry.state === 'queued' || entry.state === 'loading');
    if (!moving && !sender.items.some((item) => ['waiting', 'sending', 'finishing'].includes(item.state))) return;
    event.preventDefault();
    event.returnValue = ''; // older Safari and WebView
  });

  showCode();
  connect();
})();
