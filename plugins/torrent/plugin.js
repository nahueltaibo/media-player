// Torrent transport plugin. Streams one file of a torrent in play order.
// Contract: open(source) -> { session, file, size }, available(session, offset), close(session).

const BLOCK = 16384;
const PIPELINE = 8;
const AUDIO = ["mp3", "flac", "ogg", "opus", "m4a", "aac", "wav"];
const DEFAULT_TRACKERS = [
  "udp://tracker.opentrackr.org:1337/announce",
  "udp://open.stealth.si:80/announce",
  "udp://tracker.torrent.eu.org:451/announce",
];

// ---------- bytes and text ----------

function concat(a, b) {
  const out = new Uint8Array(a.length + b.length);
  out.set(a, 0);
  out.set(b, a.length);
  return out;
}

function utf8Encode(s) {
  const out = [];
  for (const ch of s) {
    let c = ch.codePointAt(0);
    if (c < 0x80) out.push(c);
    else if (c < 0x800) out.push(0xc0 | (c >> 6), 0x80 | (c & 63));
    else if (c < 0x10000) out.push(0xe0 | (c >> 12), 0x80 | ((c >> 6) & 63), 0x80 | (c & 63));
    else out.push(0xf0 | (c >> 18), 0x80 | ((c >> 12) & 63), 0x80 | ((c >> 6) & 63), 0x80 | (c & 63));
  }
  return new Uint8Array(out);
}

function utf8Decode(b) {
  let s = "";
  for (let i = 0; i < b.length; ) {
    const c = b[i++];
    let cp;
    if (c < 0x80) cp = c;
    else if (c < 0xe0) cp = ((c & 31) << 6) | (b[i++] & 63);
    else if (c < 0xf0) cp = ((c & 15) << 12) | ((b[i++] & 63) << 6) | (b[i++] & 63);
    else cp = ((c & 7) << 18) | ((b[i++] & 63) << 12) | ((b[i++] & 63) << 6) | (b[i++] & 63);
    s += String.fromCodePoint(cp);
  }
  return s;
}

const hex = (b) => Array.from(b, (x) => x.toString(16).padStart(2, "0")).join("");
const fromHex = (s) => new Uint8Array(s.match(/../g).map((h) => parseInt(h, 16)));
const u32 = (b, i) => ((b[i] << 24) >>> 0) + (b[i + 1] << 16) + (b[i + 2] << 8) + b[i + 3];
const u16 = (b, i) => (b[i] << 8) + b[i + 1];

function putU32(b, i, v) {
  b[i] = (v >>> 24) & 255;
  b[i + 1] = (v >>> 16) & 255;
  b[i + 2] = (v >>> 8) & 255;
  b[i + 3] = v & 255;
}

function base32ToHex(s) {
  const alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
  let bits = "";
  for (const c of s.toUpperCase()) bits += alphabet.indexOf(c).toString(2).padStart(5, "0");
  return bits.match(/.{8}/g).map((b) => parseInt(b, 2).toString(16).padStart(2, "0")).join("");
}

// ---------- bencode ----------

function bdecode(buf) {
  let i = 0;
  let infoStart = -1;
  let infoEnd = -1;
  function parse(depth) {
    const c = buf[i];
    if (c === 0x69) { // i
      const end = buf.indexOf(0x65, i);
      const n = Number(utf8Decode(buf.subarray(i + 1, end)));
      i = end + 1;
      return n;
    }
    if (c === 0x6c) { // l
      i++;
      const list = [];
      while (buf[i] !== 0x65) list.push(parse(depth + 1));
      i++;
      return list;
    }
    if (c === 0x64) { // d
      i++;
      const dict = {};
      while (buf[i] !== 0x65) {
        const key = utf8Decode(parse(depth + 1));
        const valueStart = i;
        dict[key] = parse(depth + 1);
        if (depth === 0 && key === "info") { infoStart = valueStart; infoEnd = i; }
      }
      i++;
      return dict;
    }
    const colon = buf.indexOf(0x3a, i);
    const len = Number(utf8Decode(buf.subarray(i, colon)));
    const start = colon + 1;
    i = start + len;
    return buf.subarray(start, i);
  }
  const value = parse(0);
  return { value, end: i, info: infoStart >= 0 ? buf.subarray(infoStart, infoEnd) : null };
}

function bencode(v) {
  if (typeof v === "number") return utf8Encode("i" + Math.trunc(v) + "e");
  if (typeof v === "string") v = utf8Encode(v);
  if (v instanceof Uint8Array) return concat(utf8Encode(v.length + ":"), v);
  if (Array.isArray(v)) {
    let list = utf8Encode("l");
    for (const x of v) list = concat(list, bencode(x));
    return concat(list, utf8Encode("e"));
  }
  let out = utf8Encode("d");
  for (const key of Object.keys(v).sort()) out = concat(concat(out, bencode(key)), bencode(v[key]));
  return concat(out, utf8Encode("e"));
}

const str = (b) => (b instanceof Uint8Array ? utf8Decode(b) : b);

/** The parts of a torrent's info dictionary this plugin needs. */
function parseInfo(infoBytes, infoHash, extra) {
  const info = bdecode(infoBytes).value;
  const name = str(info["name.utf-8"] ?? info.name);
  let offset = 0;
  const files = (info.files ?? [{ length: info.length, path: [] }]).map((f) => {
    const parts = (f["path.utf-8"] ?? f.path).map(str);
    const file = { path: info.files ? [name, ...parts] : [name], length: f.length, offset };
    offset += f.length;
    return file;
  });
  return {
    infoHash,
    name,
    pieceLength: info["piece length"],
    pieces: info.pieces,
    pieceCount: info.pieces.length / 20,
    files,
    total: offset,
    multiFile: !!info.files,
    trackers: extra.trackers ?? [],
    webSeeds: extra.webSeeds ?? [],
  };
}

function parseTorrentFile(bytes) {
  const decoded = bdecode(bytes);
  const t = decoded.value;
  const trackers = [];
  if (t.announce) trackers.push(str(t.announce));
  for (const tier of t["announce-list"] ?? []) for (const url of tier) trackers.push(str(url));
  const urlList = t["url-list"];
  const webSeeds = urlList == null ? [] : (Array.isArray(urlList) ? urlList : [urlList]).map(str).filter((u) => u.startsWith("http"));
  return { info: decoded.info, trackers, webSeeds };
}

// ---------- trackers ----------

const PEER_ID = utf8Encode("-MP0001-" + Math.random().toString(36).slice(2, 14).padEnd(12, "0"));

function compactPeers(bytes) {
  const peers = [];
  for (let i = 0; i + 6 <= bytes.length; i += 6) {
    peers.push({ ip: `${bytes[i]}.${bytes[i + 1]}.${bytes[i + 2]}.${bytes[i + 3]}`, port: u16(bytes, i + 4) });
  }
  return peers;
}

function urlEncodeBytes(b) {
  return Array.from(b, (x) => {
    const c = String.fromCharCode(x);
    return /[A-Za-z0-9.\-_~]/.test(c) ? c : "%" + x.toString(16).padStart(2, "0").toUpperCase();
  }).join("");
}

async function announceHttp(url, infoHash, left) {
  const sep = url.includes("?") ? "&" : "?";
  const query = `info_hash=${urlEncodeBytes(infoHash)}&peer_id=${urlEncodeBytes(PEER_ID)}&port=6881&uploaded=0&downloaded=0&left=${left}&compact=1&event=started&numwant=60`;
  const res = await host.fetchBytes(url + sep + query);
  if (!res.ok) throw new Error("tracker HTTP " + res.status);
  const reply = bdecode(res.bytes).value;
  if (reply["failure reason"]) throw new Error(str(reply["failure reason"]));
  const peers = reply.peers;
  if (peers instanceof Uint8Array) return compactPeers(peers);
  return (peers ?? []).map((p) => ({ ip: str(p.ip), port: p.port }));
}

async function announceUdp(url, infoHash, left) {
  const m = url.match(/^udp:\/\/([^:/]+):(\d+)/);
  if (!m) throw new Error("bad tracker " + url);
  const [, address, port] = m;
  const sock = await host.net.udp();
  try {
    const tx = () => Math.floor(Math.random() * 0xffffffff);
    const connect = new Uint8Array(16);
    putU32(connect, 0, 0x417);
    putU32(connect, 4, 0x27101980);
    const t1 = tx();
    putU32(connect, 12, t1);
    await sock.send(address, Number(port), connect);
    const c = (await sock.receive()).bytes;
    if (u32(c, 0) !== 0 || u32(c, 4) !== t1) throw new Error("tracker refused");
    const announce = new Uint8Array(98);
    announce.set(c.subarray(8, 16), 0);
    putU32(announce, 8, 1);
    const t2 = tx();
    putU32(announce, 12, t2);
    announce.set(infoHash, 16);
    announce.set(PEER_ID, 36);
    putU32(announce, 64, Math.floor(left / 4294967296));
    putU32(announce, 68, left >>> 0);
    putU32(announce, 80, 2); // event: started
    putU32(announce, 92, 0xffffffff); // num_want: default
    announce[96] = 0x1a;
    announce[97] = 0xe1; // port 6881
    await sock.send(address, Number(port), announce);
    const r = (await sock.receive()).bytes;
    if (u32(r, 0) !== 1 || u32(r, 4) !== t2) throw new Error("bad announce reply");
    return compactPeers(r.subarray(20));
  } finally {
    await sock.close();
  }
}

async function findPeers(trackers, infoHash, left) {
  const results = await Promise.all(trackers.map(async (url) => {
    try {
      return url.startsWith("udp://") ? await announceUdp(url, infoHash, left) : await announceHttp(url, infoHash, left);
    } catch (e) {
      host.log("tracker " + url + ": " + e.message);
      return [];
    }
  }));
  const seen = new Set();
  return results.flat().filter((p) => {
    const key = p.ip + ":" + p.port;
    if (p.port === 0 || seen.has(key)) return false;
    seen.add(key);
    return true;
  });
}

// ---------- peer wire ----------

const MSG = { choke: 0, unchoke: 1, interested: 2, notInterested: 3, have: 4, bitfield: 5, request: 6, piece: 7, cancel: 8, extended: 20 };

function message(id, payload) {
  const body = payload ?? new Uint8Array(0);
  const out = new Uint8Array(5 + body.length);
  putU32(out, 0, 1 + body.length);
  out[4] = id;
  out.set(body, 5);
  return out;
}

class Peer {
  constructor(owner, ip, port) {
    this.owner = owner;
    this.ip = ip;
    this.port = port;
    this.buffer = new Uint8Array(0);
    this.choked = true;
    this.has = null;
    this.requests = [];
    this.alive = true;
    this.utMetadata = 0;
    this.metadataSize = 0;
  }

  async connect(infoHash) {
    this.sock = await host.net.tcp(this.ip, this.port);
    const hs = new Uint8Array(68);
    hs[0] = 19;
    hs.set(utf8Encode("BitTorrent protocol"), 1);
    hs[25] = 0x10; // extension protocol
    hs.set(infoHash, 28);
    hs.set(PEER_ID, 48);
    await this.sock.write(hs);
    const reply = await this.readExactly(68);
    if (hex(reply.subarray(28, 48)) !== hex(infoHash)) throw new Error("wrong torrent");
    if (reply[25] & 0x10) {
      await this.send(MSG.extended, concat(new Uint8Array([0]), bencode({ m: { ut_metadata: 1 } })));
    }
  }

  async readExactly(n) {
    while (this.buffer.length < n) {
      const chunk = await this.sock.read(65536);
      if (chunk.length === 0) throw new Error("peer closed");
      this.buffer = concat(this.buffer, chunk);
    }
    const out = this.buffer.slice(0, n);
    this.buffer = this.buffer.subarray(n);
    return out;
  }

  async next() {
    const len = u32(await this.readExactly(4), 0);
    if (len === 0) return null; // keep-alive
    const body = await this.readExactly(len);
    return { id: body[0], payload: body.subarray(1) };
  }

  send(id, payload) {
    return this.sock.write(message(id, payload));
  }

  close() {
    this.alive = false;
    this.owner.releaseRequests(this);
    if (this.sock) this.sock.close().catch(() => {});
  }
}

// ---------- sessions ----------

const sessions = {};
let nextSession = 1;

class Session {
  constructor(meta, fileIndex) {
    this.meta = meta;
    this.file = meta.files[fileIndex];
    this.fileIndex = fileIndex;
    const pl = meta.pieceLength;
    this.first = Math.floor(this.file.offset / pl);
    this.last = Math.floor((this.file.offset + this.file.length - 1) / pl);
    this.have = new Uint8Array(meta.pieceCount);
    this.pending = new Map(); // piece -> { data, blocks: Uint8Array state per block }
    this.readPos = 0;
    this.running = true;
    this.peers = [];
    const ext = this.file.path[this.file.path.length - 1].split(".").pop().toLowerCase();
    this.path = `${hex(meta.infoHash)}/${fileIndex}.${AUDIO.includes(ext) ? ext : "bin"}`;
  }

  pieceSize(p) {
    return Math.min(this.meta.pieceLength, this.meta.total - p * this.meta.pieceLength);
  }

  complete() {
    for (let p = this.first; p <= this.last; p++) if (!this.have[p]) return false;
    return true;
  }

  /** Pieces still needed, starting where playback reads and wrapping around. */
  wanted() {
    const start = Math.max(this.first, Math.floor((this.file.offset + this.readPos) / this.meta.pieceLength));
    const order = [];
    for (let p = start; p <= this.last; p++) if (!this.have[p]) order.push(p);
    for (let p = this.first; p < start; p++) if (!this.have[p]) order.push(p);
    return order;
  }

  nextBlock(peer) {
    for (const p of this.wanted().slice(0, 32)) {
      if (peer && peer.has && !peer.has[p]) continue;
      let entry = this.pending.get(p);
      if (entry === null) continue; // a web seed is fetching this piece
      if (!entry) {
        const size = this.pieceSize(p);
        entry = { data: new Uint8Array(size), blocks: new Uint8Array(Math.ceil(size / BLOCK)) };
        this.pending.set(p, entry);
      }
      const b = entry.blocks.indexOf(0);
      if (b < 0) continue;
      entry.blocks[b] = 1;
      return { index: p, begin: b * BLOCK, length: Math.min(BLOCK, entry.data.length - b * BLOCK) };
    }
    return null;
  }

  releaseRequests(peer) {
    for (const r of peer.requests) {
      const entry = this.pending.get(r.index);
      if (entry) entry.blocks[r.begin / BLOCK] = 0;
    }
    peer.requests = [];
  }

  async onBlock(index, begin, data) {
    const entry = this.pending.get(index);
    if (!entry) return;
    entry.data.set(data, begin);
    entry.blocks[begin / BLOCK] = 2;
    if (entry.blocks.every((s) => s === 2)) {
      this.pending.delete(index);
      await this.acceptPiece(index, entry.data);
    }
  }

  async acceptPiece(index, data) {
    if (this.have[index]) return;
    const expected = hex(this.meta.pieces.subarray(index * 20, index * 20 + 20));
    if (hex(host.crypto.sha1(data)) !== expected) {
      host.log("piece " + index + " failed its check, fetching again");
      return;
    }
    const pieceStart = index * this.meta.pieceLength;
    const from = Math.max(pieceStart, this.file.offset);
    const to = Math.min(pieceStart + data.length, this.file.offset + this.file.length);
    if (to > from) await host.files.write(this.path, from - this.file.offset, data.subarray(from - pieceStart, to - pieceStart));
    this.have[index] = 1;
    const have = new Uint8Array(4);
    putU32(have, 0, index);
    for (const peer of this.peers) if (peer.alive) peer.send(MSG.have, have).catch(() => {});
    if (this.complete()) {
      host.log("download complete, stopping");
      this.stop();
    }
  }

  available(offset) {
    this.readPos = offset;
    return this.readyAt(offset);
  }

  readyAt(offset) {
    if (offset >= this.file.length) return 0;
    const pl = this.meta.pieceLength;
    let p = Math.floor((this.file.offset + offset) / pl);
    if (!this.have[p]) return 0;
    while (p + 1 <= this.last && this.have[p + 1]) p++;
    return Math.min((p + 1) * pl, this.file.offset + this.file.length) - (this.file.offset + offset);
  }

  /** Bytes of this file already fetched, counting only verified pieces. */
  downloaded() {
    const pl = this.meta.pieceLength;
    const start = this.file.offset;
    const end = start + this.file.length;
    let total = 0;
    for (let p = this.first; p <= this.last; p++) {
      if (this.have[p]) total += Math.min((p + 1) * pl, end) - Math.max(p * pl, start);
    }
    return total;
  }

  status() {
    return {
      peers: this.peers.filter((p) => p.alive).length,
      downloaded: this.downloaded(),
      readPos: this.readPos,
      ready: this.readyAt(this.readPos),
      sharing: this.mayShare(),
    };
  }

  stop() {
    this.running = false;
    for (const peer of this.peers) peer.close();
    this.peers = [];
  }

  async start(trackers) {
    for (let i = 0; i < Math.min(2, this.meta.webSeeds.length); i++) this.webSeedWorker(i).catch((e) => host.log("web seed: " + e.message));
    if (host.connection() === "none") return;
    const peers = await findPeers(trackers, this.meta.infoHash, this.file.length);
    host.log(`found ${peers.length} peers`);
    const max = Number(host.settings.maxPeers) || 25;
    let cursor = 0;
    const launch = () => {
      while (this.running && cursor < peers.length && this.peers.filter((p) => p.alive).length < max) {
        const p = peers[cursor++];
        this.runPeer(new Peer(this, p.ip, p.port)).finally(launch);
      }
    };
    launch();
  }

  async runPeer(peer) {
    this.peers.push(peer);
    try {
      await peer.connect(this.meta.infoHash);
      await peer.send(MSG.interested);
      while (this.running && peer.alive) {
        const msg = await peer.next();
        if (!msg) continue;
        await this.handle(peer, msg);
      }
    } catch (e) {
      // Peers come and go; a failed one just frees its requests.
    } finally {
      peer.close();
      this.peers = this.peers.filter((p) => p !== peer);
    }
  }

  async handle(peer, { id, payload }) {
    switch (id) {
      case MSG.unchoke:
        peer.choked = false;
        break;
      case MSG.choke:
        peer.choked = true;
        this.releaseRequests(peer);
        return;
      case MSG.have:
        (peer.has ??= new Uint8Array(this.meta.pieceCount))[u32(payload, 0)] = 1;
        break;
      case MSG.bitfield:
        peer.has = new Uint8Array(this.meta.pieceCount);
        for (let i = 0; i < this.meta.pieceCount; i++) peer.has[i] = (payload[i >> 3] >> (7 - (i & 7))) & 1;
        break;
      case MSG.interested:
        if (this.mayShare()) await peer.send(MSG.unchoke);
        return;
      case MSG.request:
        await this.serve(peer, u32(payload, 0), u32(payload, 4), u32(payload, 8));
        return;
      case MSG.piece: {
        const index = u32(payload, 0);
        const begin = u32(payload, 4);
        peer.requests = peer.requests.filter((r) => !(r.index === index && r.begin === begin));
        await this.onBlock(index, begin, payload.subarray(8));
        break;
      }
      default:
        return;
    }
    await this.pump(peer);
  }

  async pump(peer) {
    while (!peer.choked && peer.alive && peer.requests.length < PIPELINE) {
      const block = this.nextBlock(peer);
      if (!block) return;
      peer.requests.push(block);
      const req = new Uint8Array(12);
      putU32(req, 0, block.index);
      putU32(req, 4, block.begin);
      putU32(req, 8, block.length);
      await peer.send(MSG.request, req);
    }
  }

  /** Shares pieces only while downloading and only on Wi-Fi. */
  mayShare() {
    return this.running && host.connection() === "wifi";
  }

  async serve(peer, index, begin, length) {
    if (!this.mayShare() || !this.have[index] || length > BLOCK) return;
    const pieceStart = index * this.meta.pieceLength;
    const from = pieceStart + begin;
    // Only pieces fully inside the file are on disk.
    if (from < this.file.offset || from + length > this.file.offset + this.file.length) return;
    const data = await host.files.read(this.path, from - this.file.offset, length);
    const out = new Uint8Array(8 + data.length);
    putU32(out, 0, index);
    putU32(out, 4, begin);
    out.set(data, 8);
    await peer.send(MSG.piece, out);
  }

  /** BEP 19: fetches whole pieces from HTTP mirrors with Range requests. */
  async webSeedWorker(n) {
    const base = this.meta.webSeeds[n % this.meta.webSeeds.length];
    while (this.running) {
      const p = this.wanted().find((x) => !this.pending.has(x));
      if (p === undefined) return;
      this.pending.set(p, null);
      try {
        await this.acceptPiece(p, await this.fetchPiece(base, p));
      } finally {
        if (this.pending.get(p) === null) this.pending.delete(p);
      }
    }
  }

  async fetchPiece(base, p) {
    const start = p * this.meta.pieceLength;
    const end = start + this.pieceSize(p);
    const out = new Uint8Array(end - start);
    for (const f of this.meta.files) {
      const from = Math.max(start, f.offset);
      const to = Math.min(end, f.offset + f.length);
      if (to <= from) continue;
      const path = f.path.map(encodeURIComponent).join("/");
      const url = base.endsWith("/") ? base + path : (this.meta.multiFile ? base + "/" + path : base);
      const res = await host.fetchBytes(url, { headers: { Range: `bytes=${from - f.offset}-${to - f.offset - 1}` } });
      if (!res.ok) throw new Error("HTTP " + res.status + " from web seed");
      const body = res.status === 206 ? res.bytes : res.bytes.subarray(from - f.offset, to - f.offset);
      out.set(body.subarray(0, to - from), from - start);
    }
    return out;
  }
}

// ---------- metadata ----------

/** BEP 9: downloads the info dictionary from peers when only the hash is known. */
async function metadataFromPeers(infoHash, trackers) {
  const peers = await findPeers(trackers, infoHash, 1);
  if (peers.length === 0) throw new Error("No peers found for this torrent");
  const tryPeer = async ({ ip, port }) => {
    const peer = new Peer({ releaseRequests() {} }, ip, port);
    try {
      await peer.connect(infoHash);
      let pieces = null;
      for (let i = 0; i < 200; i++) {
        const msg = await peer.next();
        if (!msg || msg.id !== MSG.extended) continue;
        const kind = msg.payload[0];
        const { value, end } = bdecode(msg.payload.subarray(1));
        if (kind === 0) {
          peer.utMetadata = value.m?.ut_metadata ?? 0;
          peer.metadataSize = value.metadata_size ?? 0;
          if (!peer.utMetadata || !peer.metadataSize) throw new Error("no metadata support");
          pieces = new Array(Math.ceil(peer.metadataSize / BLOCK)).fill(null);
          for (let n = 0; n < pieces.length; n++) {
            await peer.send(MSG.extended, concat(new Uint8Array([peer.utMetadata]), bencode({ msg_type: 0, piece: n })));
          }
        } else if (pieces && value.msg_type === 1) {
          pieces[value.piece] = msg.payload.subarray(1 + end);
          if (pieces.every((x) => x)) {
            const info = pieces.reduce(concat, new Uint8Array(0)).subarray(0, peer.metadataSize);
            if (hex(host.crypto.sha1(info)) !== hex(infoHash)) throw new Error("metadata didn't match");
            return info;
          }
        } else if (value.msg_type === 2) {
          throw new Error("peer refused metadata");
        }
      }
      throw new Error("no metadata");
    } finally {
      peer.close();
    }
  };
  const batch = peers.slice(0, 12);
  return await new Promise((resolve, reject) => {
    let failed = 0;
    for (const p of batch) {
      tryPeer(p).then(resolve, () => { if (++failed === batch.length) reject(new Error("No peer shared the torrent's details")); });
    }
  });
}

function trackerList(source, fromFile) {
  const extra = String(host.settings.trackers ?? "").split(",").map((s) => s.trim()).filter(Boolean);
  return [...new Set([...(source.trackers ?? []), ...fromFile, ...extra, ...DEFAULT_TRACKERS])];
}

function parseMagnet(magnet) {
  const out = { trackers: [] };
  for (const part of magnet.replace(/^magnet:\?/, "").split("&")) {
    const [k, v] = part.split("=");
    const value = decodeURIComponent(v ?? "");
    if (k === "xt" && value.startsWith("urn:btih:")) out.infoHash = value.slice(9);
    if (k === "tr") out.trackers.push(value);
  }
  return out;
}

function pickFile(meta, source) {
  if (Number.isInteger(source.fileIndex) && meta.files[source.fileIndex]) return source.fileIndex;
  if (source.fileName) {
    const i = meta.files.findIndex((f) => f.path[f.path.length - 1] === source.fileName);
    if (i >= 0) return i;
  }
  let best = -1;
  meta.files.forEach((f, i) => {
    const ext = f.path[f.path.length - 1].split(".").pop().toLowerCase();
    if (AUDIO.includes(ext) && (best < 0 || f.length > meta.files[best].length)) best = i;
  });
  if (best < 0) throw new Error("The torrent has no audio file");
  return best;
}

export default {
  async open(source) {
    let infoBytes;
    let fromFile = { trackers: [], webSeeds: [] };
    let hash = source.infoHash;
    if (source.magnet) {
      const m = parseMagnet(source.magnet);
      hash ??= m.infoHash;
      source = { ...source, trackers: [...(source.trackers ?? []), ...m.trackers] };
    }
    if (source.torrentUrl) {
      const res = await host.fetchBytes(source.torrentUrl);
      if (!res.ok) throw new Error("Couldn't download the .torrent file: HTTP " + res.status);
      fromFile = parseTorrentFile(res.bytes);
      infoBytes = fromFile.info;
    }
    if (!infoBytes && !hash) throw new Error("A torrent source needs an infoHash, magnet or torrentUrl");
    let infoHash = infoBytes ? host.crypto.sha1(infoBytes) : null;
    if (!infoHash) infoHash = fromHex(hash.length === 32 ? base32ToHex(hash) : hash.toLowerCase());
    const trackers = trackerList(source, fromFile.trackers);
    if (!infoBytes) infoBytes = await metadataFromPeers(infoHash, trackers);

    const meta = parseInfo(infoBytes, infoHash, { trackers, webSeeds: [...fromFile.webSeeds, ...(source.webSeeds ?? [])] });
    const session = new Session(meta, pickFile(meta, source));
    const id = "s" + nextSession++;
    sessions[id] = session;
    session.start(trackers).catch((e) => host.log("start: " + e.message));
    host.log(`streaming ${session.file.path.join("/")} (${session.file.length} bytes, pieces ${session.first}-${session.last})`);
    return { session: id, file: session.path, size: session.file.length };
  },

  async available(id, offset) {
    const session = sessions[id];
    if (!session) throw new Error("Unknown session " + id);
    return session.available(offset);
  },

  async status(id) {
    const session = sessions[id];
    if (!session) throw new Error("Unknown session " + id);
    return session.status();
  },

  async close(id) {
    sessions[id]?.stop();
    delete sessions[id];
  },
};

// Exposed for tests.
export const internals = { bdecode, bencode, parseInfo, parseTorrentFile, parseMagnet, compactPeers, base32ToHex };
