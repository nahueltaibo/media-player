// Catalog and stream plugin for archive.org audio collections.
// An album is an archive item; a song is one audio file in it, with id "<item>/<file>".

const API = "https://archive.org";
const AUDIO_FORMATS = ["VBR MP3", "MP3", "128Kbps MP3", "64Kbps MP3", "Flac", "Ogg Vorbis"];

async function getJson(url) {
  const res = await host.fetch(url);
  if (!res.ok) throw new Error("archive.org answered " + res.status);
  return JSON.parse(res.body);
}

const first = (v) => (Array.isArray(v) ? v[0] : v);

/** Drops quotes and backslashes so user text can't break the search query syntax. */
const clean = (s) => String(s).replace(/["\\]/g, " ");

function seconds(length) {
  if (!length) return null;
  const parts = String(length).split(":").map(Number);
  const s = parts.reduce((acc, n) => acc * 60 + n, 0);
  return Number.isFinite(s) ? Math.round(s * 1000) : null;
}

async function searchItems(query, rows) {
  // Restricted items need an archive.org login, so their files answer 401.
  const q = encodeURIComponent(`(${query}) AND mediatype:(audio) AND -access-restricted-item:true`);
  const url = `${API}/advancedsearch.php?q=${q}&fl[]=identifier&fl[]=title&fl[]=creator&fl[]=year&rows=${rows}&output=json`;
  return (await getJson(url)).response.docs;
}

function albumOf(doc) {
  return {
    id: doc.identifier,
    title: first(doc.title) ?? doc.identifier,
    artist: first(doc.creator) ?? null,
    year: doc.year ? Number(String(first(doc.year)).slice(0, 4)) : null,
    artworkUrl: `${API}/services/img/${doc.identifier}`,
  };
}

/** One song per track, preferring the most compatible format of each. */
async function songsOf(identifier) {
  const meta = await getJson(`${API}/metadata/${identifier}`);
  const info = meta.metadata ?? {};
  if (String(info["access-restricted-item"]) === "true") return [];
  const byTrack = new Map();
  for (const f of meta.files ?? []) {
    const rank = AUDIO_FORMATS.indexOf(f.format);
    if (rank < 0) continue;
    const key = (f.title ?? f.name.replace(/\.[^.]+$/, "")).toLowerCase();
    const known = byTrack.get(key);
    if (!known || rank < known.rank) byTrack.set(key, { rank, f });
  }
  return [...byTrack.values()]
    .map(({ f }) => f)
    .sort((a, b) => (Number(a.track) || 0) - (Number(b.track) || 0) || a.name.localeCompare(b.name))
    .map((f) => ({
      id: `${identifier}/${f.name}`,
      title: f.title ?? f.name.replace(/\.[^.]+$/, ""),
      artist: f.creator ?? f.artist ?? first(info.creator) ?? null,
      artistId: f.creator ?? f.artist ?? first(info.creator) ?? null,
      album: f.album ?? first(info.title) ?? identifier,
      albumId: identifier,
      genre: first(info.subject) ?? null,
      durationMs: seconds(f.length),
      artworkUrl: `${API}/services/img/${identifier}`,
    }));
}

export default {
  async search(query) {
    const field = { artist: "creator", title: "title", genre: "subject" }[query.field];
    const text = clean(query.text);
    const docs = await searchItems(field ? `${field}:"${text}"` : text, 20);
    const albums = docs.map(albumOf);
    const songLists = await Promise.all(docs.slice(0, 4).map((d) => songsOf(d.identifier).catch(() => [])));
    const needle = text.toLowerCase();
    const songs = songLists.flat().filter((s) => query.field !== "title" || s.title.toLowerCase().includes(needle));
    const artists = [...new Set(albums.map((a) => a.artist).filter(Boolean))].map((name) => ({ id: name, name }));
    return { songs: songs.slice(0, 40), artists, albums };
  },

  async album(id) {
    const songs = await songsOf(id);
    const docs = await searchItems(`identifier:${id}`, 1);
    const album = docs[0] ? albumOf(docs[0]) : { id, title: songs[0]?.album ?? id };
    return { album, songs };
  },

  async artist(name) {
    const docs = await searchItems(`creator:"${clean(name)}"`, 50);
    const albums = docs.map(albumOf);
    const topSongs = docs[0] ? (await songsOf(docs[0].identifier)).slice(0, 10) : [];
    return { artist: { id: name, name }, topSongs, albums };
  },

  async streams(song) {
    if (song.pluginId !== "internet-archive") return [];
    const slash = song.id.indexOf("/");
    const item = song.id.slice(0, slash);
    const file = song.id.slice(slash + 1);
    const direct = {
      source: { kind: "url", url: `${API}/download/${item}/${file.split("/").map(encodeURIComponent).join("/")}` },
      quality: file.split(".").pop(),
    };
    const torrent = {
      source: { kind: "torrent", torrentUrl: `${API}/download/${item}/${item}_archive.torrent`, fileName: file.split("/").pop() },
      quality: "torrent",
    };
    return host.settings.prefer === "torrent" ? [torrent] : [direct, torrent];
  },
};
