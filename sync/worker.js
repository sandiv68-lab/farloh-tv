// Farloh TV sync. Stores each household's favourites, history, resume points and shared settings under a sync
// code, so its devices can share them. No server logins are ever sent here.
const DAY = 86_400_000;
const MAX_BODY = 1_000_000;      // one request
const MAX_CHANGES = 400;         // per request
const MAX_VALUE = 60_000;        // one record
const MAX_BYTES = 5_000_000;     // one household
const PAGE = 1000;               // records sent back per request
const CODE = /^[A-HJ-NP-Z2-9]{8}$/;

const json = (o, status = 200) => new Response(JSON.stringify(o), { status, headers: { "content-type": "application/json", "cache-control": "no-store" } });
const fail = (status, error) => json({ error }, status);

async function fingerprint(code) {
  const d = await crypto.subtle.digest("SHA-256", new TextEncoder().encode("farloh-sync:" + code));
  return [...new Uint8Array(d)].map((b) => b.toString(16).padStart(2, "0")).join("");
}

export default {
  async fetch(req, env) {
    try {
      return await handle(req, env);
    } catch (e) {
      const m = String(e && e.message);
      // The free plan's daily allowance is used up: the app tries again later.
      if (/limit|quota|exceeded/i.test(m)) return fail(503, "busy");
      console.error(m);
      return fail(500, "error");
    }
  },
  async scheduled(_event, env) { await cleanUp(env.DB, Date.now()); },
};

async function handle(req, env) {
  const path = new URL(req.url).pathname;
  if (path === "/") return new Response("Farloh TV sync");
  if (req.method !== "POST") return fail(405, "method");
  if (env.LIMIT) {
    const ip = req.headers.get("cf-connecting-ip") || "?";
    if (!(await env.LIMIT.limit({ key: ip })).success) return fail(429, "slow");
  }
  const code = (req.headers.get("authorization") || "").replace(/^Bearer /, "");
  if (!CODE.test(code)) return fail(400, "code");
  const text = await req.text();
  if (text.length > MAX_BODY) return fail(413, "size");
  let body;
  try { body = JSON.parse(text || "{}"); } catch { return fail(400, "json"); }
  if (!body || typeof body !== "object") return fail(400, "json");

  const db = env.DB, now = Date.now(), id = await fingerprint(code);
  const home = await db.prepare("SELECT hid, created, used, bytes, revoked FROM households WHERE code = ?").bind(id).first();
  if (home && home.revoked) return fail(410, "changed");

  if (path === "/v1/start") {
    // A new code, or one cleaned up after months without use being filled again by a device that still has it.
    if (!home) await db.prepare("INSERT INTO households (code, created, used) VALUES (?1, ?2, ?2) ON CONFLICT (code) DO NOTHING").bind(id, now).run();
    return json({ ok: true, existed: !!home, now });
  }
  if (!home) return fail(404, "unknown");
  if (path === "/v1/sync") return sync(db, home, body, now);
  if (path === "/v1/change") {
    if (!CODE.test(body.code || "")) return fail(400, "code");
    const next = await fingerprint(body.code);
    if (await db.prepare("SELECT 1 FROM households WHERE code = ?").bind(next).first()) return fail(409, "taken");
    // The old code stays as a tiny "no longer valid" marker.
    await db.batch([
      db.prepare("UPDATE households SET code = ?1 WHERE hid = ?2").bind(next, home.hid),
      db.prepare("INSERT INTO households (code, created, used, revoked) VALUES (?1, ?2, ?2, 1)").bind(id, now),
    ]);
    return json({ ok: true });
  }
  if (path === "/v1/delete") {
    await db.batch([
      db.prepare("DELETE FROM records WHERE hid = ?").bind(home.hid),
      // The code stays marked as no longer valid, or another device would put everything back.
      db.prepare("UPDATE households SET revoked = 1, bytes = 0 WHERE hid = ?").bind(home.hid),
    ]);
    return json({ ok: true });
  }
  return fail(404, "path");
}

async function sync(db, home, body, now) {
  const since = Number.isSafeInteger(body.since) && body.since > 0 ? body.since : 0;
  const list = Array.isArray(body.changes) ? body.changes : [];
  if (list.length > MAX_CHANGES) return fail(413, "size");
  // The device's clock may be wrong: what counts is how long ago it changed something, by its own clock.
  const shift = Number.isFinite(body.now) ? now - body.now : 0;
  const changes = new Map();
  for (const r of list) {
    if (!r || typeof r.k !== "string" || !r.k || r.k.length > 300) continue;
    const x = r.x ? 1 : 0;
    const v = x ? null : JSON.stringify(r.v === undefined ? null : r.v);
    if (v && v.length > MAX_VALUE) continue;
    // 0 = "from before syncing": never replaces anything newer.
    const c = Number.isFinite(r.c) && r.c > 0 ? Math.min(now, Math.max(1, Math.round(r.c + shift))) : 0;
    changes.set(r.k, { k: r.k, v, c, x });
  }
  const mine = [...changes.values()];
  const added = mine.reduce((n, r) => n + r.k.length + (r.v ? r.v.length : 0), 0);
  const full = mine.length > 0 && home.bytes + added > MAX_BYTES * 1.2;

  // All in one go, so two devices syncing at the same moment can't miss each other's changes.
  const steps = [db.prepare("SELECT k, v, c, x, seq FROM records WHERE hid = ? AND seq > ? ORDER BY seq LIMIT ?").bind(home.hid, since, PAGE + 1)];
  const write = mine.length > 0 && !full;
  if (write) {
    const all = JSON.stringify(mine);
    steps.push(db.prepare("UPDATE households SET seq = seq + 1, used = ?, bytes = bytes + ? WHERE hid = ?").bind(now, added, home.hid));
    steps.push(db.prepare(`INSERT INTO records (hid, k, v, c, x, seq)
      SELECT ?1, json_extract(value, '$.k'), json_extract(value, '$.v'), json_extract(value, '$.c'), json_extract(value, '$.x'),
        (SELECT seq FROM households WHERE hid = ?1) FROM json_each(?2) WHERE true
      ON CONFLICT (hid, k) DO UPDATE SET v = excluded.v, c = excluded.c, x = excluded.x, seq = excluded.seq
      WHERE excluded.c > records.c
        OR (excluded.c = 0 AND records.c = 0 AND records.k LIKE '%|pos|%'
          AND json_extract(excluded.v, '$.p') * 1.0 / max(1, json_extract(excluded.v, '$.d')) > json_extract(records.v, '$.p') * 1.0 / max(1, json_extract(records.v, '$.d')))`).bind(home.hid, all));
    // Changes that lost to a newer one from another device: send that one back.
    steps.push(db.prepare(`SELECT k, v, c, x, seq FROM records WHERE hid = ?1 AND seq < (SELECT seq FROM households WHERE hid = ?1)
      AND k IN (SELECT json_extract(value, '$.k') FROM json_each(?2))`).bind(home.hid, all));
  } else if (now - home.used > DAY) {
    steps.push(db.prepare("UPDATE households SET used = ? WHERE hid = ?").bind(now, home.hid));
  }
  steps.push(db.prepare("SELECT seq FROM households WHERE hid = ?").bind(home.hid));
  const res = await db.batch(steps);

  let rows = res[0].results;
  let cursor = res[res.length - 1].results[0].seq, more = false;
  if (rows.length > PAGE) {
    // Stop between two arrivals, never in the middle of one (an arrival has at most MAX_CHANGES records).
    more = true;
    const last = rows[rows.length - 1].seq;
    rows = rows.filter((r) => r.seq < last);
    cursor = last - 1;
  }
  const out = new Map(rows.map((r) => [r.k, r]));
  if (write) {
    // What was found above is from before this device's own changes: where those won, the old one mustn't go back to it.
    for (const k of changes.keys()) out.delete(k);
    for (const r of res[3].results) out.set(r.k, r);
  }
  return json({
    now, cursor, more, full,
    copy: home.created, // another number = started again after a clean-up: devices then send everything again
    changes: [...out.values()].map((r) => (r.x ? { k: r.k, c: r.c, x: 1 } : { k: r.k, c: r.c, v: r.v === null ? null : JSON.parse(r.v) })),
  });
}

// Once a day: forget codes nobody used for 6 months and old "deleted" markers, and keep every household within its size.
async function cleanUp(db, now) {
  await db.batch([
    db.prepare("DELETE FROM records WHERE hid IN (SELECT hid FROM households WHERE revoked = 0 AND used < ?)").bind(now - 180 * DAY),
    db.prepare("DELETE FROM households WHERE revoked = 0 AND used < ?").bind(now - 180 * DAY),
    db.prepare("DELETE FROM records WHERE x = 1 AND c < ?").bind(now - 90 * DAY),
    // Only the ones used since yesterday can have changed size.
    db.prepare("UPDATE households SET bytes = (SELECT coalesce(sum(length(k) + coalesce(length(v), 0)), 0) FROM records WHERE records.hid = households.hid) WHERE revoked = 0 AND used > ?").bind(now - 2 * DAY),
  ]);
  const big = await db.prepare("SELECT hid, bytes FROM households WHERE bytes > ? LIMIT 20").bind(MAX_BYTES).all();
  for (const h of big.results) {
    // Half-watched titles not touched for the longest time go first; watched ones keep their full bar.
    const n = Math.ceil((h.bytes - MAX_BYTES * 0.9) / 150);
    await db.prepare(`DELETE FROM records WHERE hid = ?1 AND k IN (SELECT k FROM records WHERE hid = ?1 AND k LIKE '%|pos|%' AND x = 0
      ORDER BY (json_extract(v, '$.p') >= json_extract(v, '$.d') * 0.9), c LIMIT ?2)`).bind(h.hid, n).run();
  }
}
