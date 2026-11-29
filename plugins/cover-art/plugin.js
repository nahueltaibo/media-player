// Finds artwork through MusicBrainz ids: album covers from the Cover Art Archive,
// artist photos from the Wikidata image linked to the artist.
const MB = "https://musicbrainz.org/ws/2";
// MusicBrainz blocks clients that don't identify themselves.
const HEADERS = { "User-Agent": "MediaPlayer/1.0 (ca.taibo.mediaplayer)", Accept: "application/json" };
// Search hits below this score are usually a different album or artist.
const MIN_SCORE = 90;

// Lucene phrase: only quotes and backslashes need escaping inside one.
const quote = (s) => '"' + String(s).replace(/(["\\])/g, "\\$1") + '"';

async function get(url) {
  const r = await host.fetch(url, { headers: HEADERS });
  if (r.status === 404) return null;
  // A 503 is MusicBrainz's rate limit. Failing lets the app try again later instead of caching "no artwork".
  if (!r.ok) throw new Error("HTTP " + r.status + " from " + url);
  return JSON.parse(r.body);
}

async function search(entity, query) {
  const data = await get(`${MB}/${entity}/?fmt=json&limit=5&query=${encodeURIComponent(query)}`);
  const key = entity === "release-group" ? "release-groups" : entity + "s";
  return (data?.[key] ?? []).filter((x) => (x.score ?? 0) >= MIN_SCORE);
}

const cover = (releaseGroupId) => releaseGroupId && { url: `https://coverartarchive.org/release-group/${releaseGroupId}/front-250` };

async function albumCover(artist, album) {
  if (!album) return null;
  const q = `releasegroup:${quote(album)}` + (artist ? ` AND artist:${quote(artist)}` : "");
  return cover((await search("release-group", q))[0]?.id);
}

async function songCover({ mbid, title, artist, album }) {
  if (mbid) {
    const rec = await get(`${MB}/recording/${encodeURIComponent(mbid)}?fmt=json&inc=releases+release-groups`);
    const id = rec?.releases?.find((r) => r["release-group"])?.["release-group"].id;
    if (id) return cover(id);
  }
  const byAlbum = await albumCover(artist, album);
  if (byAlbum || !title) return byAlbum;
  const q = `recording:${quote(title)}` + (artist ? ` AND artist:${quote(artist)}` : "");
  const hit = (await search("recording", q)).find((r) => r.releases?.some((x) => x["release-group"]));
  return cover(hit?.releases.find((x) => x["release-group"])["release-group"].id);
}

async function artistPhoto({ mbid, artist }) {
  const id = mbid || (artist && (await search("artist", `artist:${quote(artist)}`))[0]?.id);
  if (!id) return null;
  const data = await get(`${MB}/artist/${encodeURIComponent(id)}?fmt=json&inc=url-rels`);
  const wikidata = data?.relations?.find((r) => r.type === "wikidata")?.url?.resource;
  const qid = wikidata?.match(/(Q\d+)$/)?.[1];
  if (!qid) return null;
  const entity = (await get(`https://www.wikidata.org/wiki/Special:EntityData/${qid}.json`))?.entities?.[qid];
  const file = entity?.claims?.P18?.[0]?.mainsnak?.datavalue?.value;
  return file ? { url: `https://commons.wikimedia.org/wiki/Special:FilePath/${encodeURIComponent(file)}?width=300` } : null;
}

export default {
  async artwork(request) {
    switch (request.type) {
      case "album": return albumCover(request.artist, request.album);
      case "artist": return artistPhoto(request);
      case "song": return songCover(request);
      default: return null;
    }
  },
};
