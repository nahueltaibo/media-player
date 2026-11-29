package ca.taibo.mediaplayer.runtime

/**
 * Runs as the instance's main module. It wraps the raw `__host` bindings into the
 * documented `host` API, then serves requests from the app until the app stops it.
 * Requests run concurrently, so a slow call never blocks the others.
 */
internal const val BOOTSTRAP = """
import plugin from "plugin";

const h = globalThis.__host;
const json = (v) => JSON.stringify(v === undefined ? null : v);
const u8 = (b) => (b instanceof Uint8Array ? b : new Uint8Array(b));
// The bridge reads a typed array's whole buffer, so views must be copied out first.
const raw = (b) => {
  const v = b instanceof Uint8Array ? b : new Uint8Array(b);
  return v.byteOffset === 0 && v.byteLength === v.buffer.byteLength ? v : v.slice();
};

class TcpSocket {
  constructor(id) { this.id = id; }
  write(bytes) { return h.tcpWrite(this.id, raw(bytes)); }
  async read(max) { return u8(await h.tcpRead(this.id, max ?? 65536)); }
  close() { return h.tcpClose(this.id); }
}

class UdpSocket {
  constructor(id) { this.id = id; }
  send(address, port, bytes) { return h.udpSend(this.id, address, port, raw(bytes)); }
  async receive() { const [address, port, bytes] = await h.udpReceive(this.id); return { address, port, bytes: u8(bytes) }; }
  close() { return h.udpClose(this.id); }
}

globalThis.host = Object.freeze({
  async fetch(url, options) {
    return JSON.parse(await h.fetch(String(url), json(options ?? {})));
  },
  async fetchBytes(url, options) {
    const [status, headers, bytes] = await h.fetchBytes(String(url), json(options ?? {}));
    return { status, ok: status >= 200 && status < 300, headers: JSON.parse(headers), bytes: u8(bytes) };
  },
  settings: Object.freeze(JSON.parse(h.settings())),
  storage: Object.freeze({
    get: (key) => h.storageGet(String(key)),
    set: (key, value) => h.storageSet(String(key), value == null ? null : String(value)),
  }),
  log: (...parts) => h.log(parts.map(String).join(" ")),
  connection: () => h.connection(),
  crypto: Object.freeze({ sha1: (bytes) => u8(h.sha1(raw(bytes))) }),
  net: Object.freeze({
    tcp: async (address, port) => new TcpSocket(await h.tcpOpen(String(address), port)),
    udp: async () => new UdpSocket(await h.udpOpen()),
  }),
  files: Object.freeze({
    write: (name, offset, bytes) => h.fileWrite(String(name), offset, raw(bytes)),
    read: async (name, offset, length) => u8(await h.fileRead(String(name), offset, length)),
    size: (name) => h.fileSize(String(name)),
    remove: (name) => h.fileRemove(String(name)),
    list: () => JSON.parse(h.fileList()),
  }),
});

while (true) {
  const message = await h.next();
  if (message === null) break;
  const request = JSON.parse(message);
  (async () => {
    try {
      const fn = plugin[request.method];
      if (typeof fn !== "function") throw new Error("plugin has no " + request.method + "()");
      h.reply(request.id, json({ ok: await fn.apply(plugin, request.args) ?? null }));
    } catch (e) {
      h.reply(request.id, json({ error: String((e && e.message) || e) }));
    }
  })();
}
"""
