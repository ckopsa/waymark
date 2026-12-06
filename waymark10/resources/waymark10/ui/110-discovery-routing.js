/* ── discovery: well-known drives everything ───────────────────────── */
let wellKnownCache = null;   // caches the PROMISE: concurrent callers share
/* the RESOLVED document, kept synchronously beside the promise. A field
   cell renders in one pass and cannot await, so the address rule (150)
   reads this when discovery is warm — which it is for every render
   after the first — and upgrades its cells in place when it is not. */
let wellKnownNow = null;
function wellKnown() {
  if (!wellKnownCache)
    wellKnownCache = api("/api/.well-known/waymark").then(
      r => { if (!r.ok) throw new Error("no discovery");
             reflectIdentity(r.body.principal);
             wellKnownNow = r.body;
             return r.body; },
      err => { wellKnownCache = null; throw err; });
  return wellKnownCache;
}
/* nav rides the wire: well-known stamps each resource with its nav
   tier (secondary = a domain kind behind the ⋯ menu, system = the
   engine's own machinery, grouped apart in the same menu) and, under
   a multi-domain deployable, its domain — plus a top-level ordered
   domains list. The old client-side ENGINE_KINDS set is retired; the
   engine's own kinds declare :nav :system and fold behind the ⋯ from
   the wire alone. */
function navTier(r) { return (r || {}).nav || "primary"; }
/* decision kinds ride the wire too: every queue a verdict drains.
   The ask kind is the one the :ask door posts to — how sight is
   negotiated — so the chrome never names it */
function decisionKinds(w) {
  return Object.entries((w || {}).resources || {})
    .filter(([, r]) => r.decision).map(([k]) => k);
}
function askKind(w) {
  const href = (((w || {}).doors || {}).ask || {}).href;
  return decisionKinds(w).find(k => w.resources[k].href === href) || null;
}
function domainOf(w, href) {
  for (const r of Object.values(w.resources || {}))
    if (r.href === href && r.domain) return r.domain;
  return null;
}
function domainHome(w, d) {
  for (const r of Object.values(w.resources || {}))
    if (r.domain === d && navTier(r) === "primary") return r.href;
  for (const r of Object.values(w.resources || {}))
    if (r.domain === d) return r.href;
  return null;
}
/* the kind source (docs/spec-peering.md R-12.1): each page, form, queue
   and nav entry reads a kind through this ONE interface, never through
   the entry itself. kindSource(idx, kind) answers {kind, entry, peer,
   href, schemaHref}, or null for a kind the index does not list. The
   local source: the entry well-known publishes, the schema at
   /api/schemas/{kind}. The remote source, for an entry that carries
   `peer` (R-4.5): the href the engine rewrote onto its mount, and the
   forwarded schema at /api/-/via/{peer}/schemas/{remote kind} (R-5.3,
   section 3). A remote kind is `<peer>~<kind>`, split at the first ~. */
function localKindSource(kind, entry) {
  return {kind, entry, peer: null, href: (entry || {}).href || null,
          schemaHref: `/api/schemas/${kind}`};
}
function remoteKindSource(kind, entry) {
  const bare = kind.slice(kind.indexOf("~") + 1);
  return {kind, entry, peer: entry.peer, href: entry.href || null,
          schemaHref: `/api/-/via/${entry.peer.name}/schemas/${bare}`};
}
function kindSource(idx, kind) {
  const entry = (((idx || {}).resources) || {})[kind];
  if (!entry) return null;
  return entry.peer && entry.peer.name ? remoteKindSource(String(kind), entry)
                                       : localKindSource(kind, entry);
}
/* the peers the person can use (R-12.2): each one the index lists a
   kind of. A peer the grant admits nothing on lists no kind, so it is
   absent here — absence, not refusal. */
function peersOf(w) {
  const out = new Map();
  for (const [kind, r] of Object.entries(((w || {}).resources) || {})) {
    if (!r || !r.peer || !r.peer.name) continue;
    const p = out.get(r.peer.name) ||
      {name: r.peer.name, state: r.peer.state, seen_at: r.peer.seen_at,
       domains: [], kinds: []};
    p.kinds.push(kind);
    if (r.domain && !p.domains.includes(r.domain)) p.domains.push(r.domain);
    out.set(r.peer.name, p);
  }
  return [...out.values()].sort((a, b) => a.name.localeCompare(b.name));
}
function peerHome(w, p) {
  const rs = (w || {}).resources || {};
  const k = p.kinds.find(k => navTier(rs[k]) === "primary") || p.kinds[0];
  return k ? rs[k].href : null;
}
/* `connected` or `away`, and when the peer was last seen */
function peerStateTag(p) {
  return el("span", {class: "peer-state", "data-state": p.state || "away",
                     style: "opacity:.7;font-weight:400"},
    p.state === "connected" ? "connected" : "away",
    p.seen_at ? ` · seen ${p.seen_at}` : "");
}
/* the page of an away peer (R-12.4): a banner with seen_at and no rows.
   The local engine keeps no copy, so nothing old is shown. */
function awayBanner(peer) {
  return el("div", {class: "panel peer-away", "data-surface": "peer-away"},
    el("h2", {}, `${peer.name} is away`),
    el("div", {class: "metaline"},
      peer.seen_at ? `Last seen ${peer.seen_at}. ` : "Not seen yet. ",
      "Its rows show again when it connects; this engine keeps no copy of them."));
}
function peerAwayProblem(body) {
  return /peer-away$/.test(String((body || {}).type || ""));
}
/* the peer a forwarded document is of (R-12.3, R-12.5): its kind's
   source, else the mount its self is read through; null for a local row */
function remotePeer(doc) {
  const src = kindSource(wellKnownNow, String((doc || {}).kind || ""));
  if (src && src.peer) return src.peer;
  const m = /^\/api\/-\/via\/([^/?]+)\//.exec(String((doc || {}).self || ""));
  return m ? {name: decodeURIComponent(m[1])} : null;
}
/* remote prose is text (R-12.5): a field the peer declares prose loses
   the widget that sends it to the markdown renderer, so a link or a
   script it carries shows as the words it is */
function plainProse(schema) {
  return JSON.parse(JSON.stringify(schema || {}), (_, v) =>
    v && typeof v === "object" && v.widget === "prose"
      ? Object.fromEntries(Object.entries(v).filter(([k]) => k !== "widget"))
      : v);
}
/* the collection path an href is under: /api/{plural}, or a remote
   kind's /api/-/via/{peer}/{plural} */
function collectionPathOf(href) {
  const p = String(href).split("?")[0].split("/");
  return p.slice(0, p[2] === "-" && p[3] === "via" ? 6 : 3).join("/");
}
function collectionHref(idx, kind) {
  return (kindSource(idx, kind) || {}).href || null;
}
/* collectionHref read backwards: which kind does "/api/<plural>" name?
   The legal plurals are the ENGINE's own registry, straight off
   well-known's resources — this page keeps no list of its own, so a
   deployable that serves a plural and one that does not are told apart
   by the wire and never by a name kept here. */
function kindAtHref(idx, href) {
  for (const [kind, r] of Object.entries(((idx || {}).resources) || {}))
    if (r && r.href === href) return kind;
  return null;
}
/* a kind's plural for a person to read — Studies, not Studys. The
   plural a kind declares rides its collection's href on discovery;
   where it declared none, the engine's default (the name and an s) is
   no English word, and English's own rules make it: a consonant's y
   is -ies, a hiss is -es, a word already ending in s stays as it is.
   The address itself is the declaration's and is never made here. */
const PLURAL_ES = /(?:ss|us|x|z|ch|sh)$/;
const PLURAL_AS_IS = /s$/;
const PLURAL_IES = /[^aeiou]y$/;
function pluralWord(w) {
  w = String(w);
  return PLURAL_ES.test(w) ? w + "es"
    : PLURAL_AS_IS.test(w) ? w
    : PLURAL_IES.test(w) ? w.slice(0, -1) + "ies"
    : w + "s";
}
function kindPlural(kind) {
  const k = String(kind);
  const m = /^\/api\/(?:-\/via\/[^/?]+\/)?([^/?]+)$/
    .exec(collectionHref(wellKnownNow, k) || "");
  /* a remote kind reads as its own name; its peer shows beside it */
  const bare = k.slice(k.indexOf("~") + 1);
  if (bare !== k) return m && m[1] !== bare + "s" ? m[1] : pluralWord(bare);
  return m && m[1] !== k + "s" ? m[1] : pluralWord(k);
}
const titles = kind => title(kindPlural(kind));

/* published data schemas: x-display hints per kind */
const dataHintsCache = {};
async function kindSchema(kind) {
  /* a replay's screens read the schema their walk carries */
  if (apiHeld && replay && replay.schemas[kind]) return replay.schemas[kind];
  /* a held read is not an answer: nothing is remembered from it */
  if (apiHeld) return dataHintsCache[kind] || {};
  if (!(kind in dataHintsCache)) {
    try {
      const src = kindSource(wellKnownNow, kind) || localKindSource(kind, null);
      const {ok, body} = await api(src.schemaHref);
      dataHintsCache[kind] = ok ? body : {};
    } catch { dataHintsCache[kind] = {}; }
  }
  return dataHintsCache[kind];
}
function xdisplay(schema, field) {
  const prop = ((schema || {}).properties || {})[field] || {};
  return prop["x-display"] || schemaProp(prop)["x-display"] || {};
}
function xref(prop) {
  if (!prop || typeof prop !== "object") return null;
  const sub = schemaProp(prop);
  const r = prop["x-ref"] || sub["x-ref"];
  /* the wire spells the declaration's :kind-from as kind_from */
  if (r && r.kind_from && !r["kind-from"]) return {...r, "kind-from": r.kind_from};
  return r ||
    (prop.format === "waymark-ref" || sub.format === "waymark-ref" ? {} : null);
}
/* a field's human label: the declared x-display label, else — for a
   ref, whose cell shows the target's live summary — the bare thing
   ("fund_id" → "Fund", "member_ids" → "Members"), else the field
   name in words (humanize). */
function fieldLabel(hints, f) {
  const xd = xdisplay(hints, f);
  if (xd.label) return xd.label;
  if (xref(((hints || {}).properties || {})[f])) {
    const m = /^(.*?)_(ids?)$/.exec(f);
    if (m) return title(m[1]) + (m[2] === "ids" ? "s" : "");
  }
  return humanize(f);
}
function fieldHidden(hints, f) { return !!xdisplay(hints, f).hidden; }

/* ── routing: the URL hash IS the resource href ────────────────────── */
function go(href) { location.hash = href; }
window.addEventListener("hashchange", render);

/* ── collection view renderers: kind → (view, body, hints, viewDecl).
   The registry is the dispatch seam — the deck (swipe-triage) and feed
   (sequential) renderers register here when they land; an advertised
   view whose kind has no entry falls back to renderCollection. */
const VIEW_RENDERERS = {};

/* view=<name> is CLIENT state, never a query param: it names which of
   the envelope's advertised views renders this collection, and the
   server would 422 it as an unknown parameter — so it is parsed OUT of
   the hash query before the fetch. Returns {href, viewName}. */
function splitViewParam(href) {
  if (!href || !href.includes("?")) return {href, viewName: null};
  const [path, q] = href.split("?");
  const p = new URLSearchParams(q);
  const viewName = p.get("view");
  if (viewName === null) return {href, viewName: null};
  p.delete("view");
  return {href: path + (p.toString() ? "?" + p : ""), viewName};
}

let renderSeq = 0;
async function render() {
  const seq = ++renderSeq;               // fetch first, swap after — a
  const raw = location.hash.slice(1) || null;
  const {href, viewName} = splitViewParam(raw);
  const view = $("#view");               // superseded render never blanks
  /* film mode (200-events-follow.js): the film's own address is no
     screen. It stays blank under the title card, and the walk's frames
     name every screen after it */
  if (filmWalkOf(raw)) {
    clearLiveTimers(); view.textContent = ""; lawStamp(null);
    if (!replay) renderNav(null);
    return;
  }
  /* a replay holds the screen (200-events-follow.js): a row or a
     collection is drawn from the recording, never from a read */
  if (replay && href && /^\/api\//.test(href)) {
    clearLiveTimers(); view.textContent = ""; lawStamp(null);
    /* the replay counts this screen's stillness from the end of its draw */
    return replayDrawn(replay, renderReplay(view, href));
  }
  renderNav(href ? collectionPathOf(href) : null);
  /* home is the viewer's held watches as cards (docs/spec-watch.md §6);
     the dashboard that once stood here is Everything */
  if (!href || href === "dashboard") { lawStamp(null); return renderHome(view, seq); }
  if (href === "everything") { lawStamp(null); return renderEverything(view, seq); }
  if (href === "access") {
    lawStamp(null);
    return renderAccess(view, seq);
  }
  /* the In flight screen (137): the read's own address, filters and all */
  if (/^\/api\/-\/in-flight(\?|$)/.test(href)) {
    lawStamp(null);
    return renderInFlight(view, href, seq);
  }
  /* the link page (138): an outside party's rows and their doors */
  if (/^\/api\/-\/named(\?|$)/.test(href)) {
    lawStamp(null);
    return renderNamed(view, href, seq);
  }
  if (/^\/api\/surfaces\//.test(href)) {
    const {ok, body} = await api(href);
    if (seq !== renderSeq) return;
    clearLiveTimers(); view.textContent = ""; lawStamp(null);
    if (!ok) return view.append(problemBox(body));
    return renderSurface(view, body);
  }
  /* a remote kind of an away peer: the banner, and no read at all */
  const idx = await wellKnown().catch(() => null);
  const src = kindSource(idx, kindAtHref(idx, collectionPathOf(href)));
  if (src && src.peer && src.peer.state === "away") {
    if (seq !== renderSeq) return;
    clearLiveTimers(); view.textContent = ""; lawStamp(null);
    return view.append(awayBanner(src.peer));
  }
  const {ok, body} = await api(href);
  let hints = {};
  if (ok && body && body.kind)
    hints = await kindSchema(body.kind === "as_of" ? String(body.data?.kind)
                             : String(body.kind).replace(/_collection$/, ""));
  if (ok && remotePeer(body)) hints = plainProse(hints);
  if (seq !== renderSeq) return;
  clearLiveTimers();
  view.textContent = "";
  lawStamp(ok ? body : null);
  /* the peer went away since discovery was read: the engine's 503
     names the peer and seen_at (R-2.10) */
  if (!ok && peerAwayProblem(body))
    return view.append(awayBanner({name: body.peer, seen_at: body.seen_at}));
  if (!ok) return view.append(problemBox(body));
  if (body.kind === "definition_collection") renderDeployHistory(view, body);
  else if (body.kind && body.kind.endsWith("_collection")) {
    /* view dispatch: the envelope must advertise the named view AND a
       renderer for its kind must be registered — anything less falls
       back to the table, gracefully */
    const decl = viewName &&
      (body.views || []).find(v => v.name === viewName) || null;
    const renderer = decl && VIEW_RENDERERS[decl.kind];
    if (renderer) renderer(view, body, hints, decl);
    else renderCollection(view, body, hints);
  }
  /* the dashboard fork (waymark-ggw), the deploy-history tradition:
     kind picks the renderer — but only when the envelope carries the
     framework kind's render contract (the embedded :slots link), so
     an app's own unrelated "dashboard" kind keeps its kv table */
  else if (body.kind === "dashboard" && ((body.links || {}).slots || {}).embedded)
    renderDashboard(view, body);
  else if (body.kind === "as_of") renderAsOf(view, body, hints);
  else renderResource(view, body, hints);
}

/* ── the law stamp: the envelope's own meta.law_revision, read straight
   off the wire — the deploy history is one click away ──────────────── */
function lawStamp(doc) {
  const box = $("#lawstamp");
  box.textContent = "";
  const rev = doc?.meta?.law_revision;
  if (rev == null || !doc.kind) return;
  const kind = String(doc.kind).replace(/_collection$/, "");
  wellKnown().then(w => {
    const col = collectionHref(w, "definition");
    if (!col || !document.contains(box)) return;
    box.append(el("a",
      {href: `#${col}?target_kind=${encodeURIComponent(kind)}`,
       title: `the law in force for ${pretty(kind)} — revision ${rev}. `
            + `Click for the deploy history.`},
      `⚖ rev ${rev}`));
  }).catch(() => {});
}

