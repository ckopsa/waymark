/* ── the dashboard screen (waymark-ggw): a user-composed surface ────
   A dashboard envelope is an ordinary resource envelope whose kind is
   "dashboard" and whose links.slots embed carries the ACTIVE
   dashboard_slot parts (the server's render contract — the router
   splices them). render() forks here by kind, the deploy-history
   tradition; an envelope without the embed falls back to the kv table.

   Each slot is one panel: label, live count, a handful of top rows
   (one small-page collection GET with the slot's stored where params),
   and a click-through to the full collection (+ view= when the slot
   deep-links one — client state, splitViewParam strips it before any
   fetch). Panels fill CONCURRENTLY and degrade alone: a slot whose
   target/where no longer resolves renders as a problem panel wearing
   the collection's own refusal, with the slot's edit door and a retry
   — never a broken page, never its neighbors' problem.

   A slot with a :measure (dashboard measures 3/3) draws a number
   instead of rows: its /-/measure read's value for the latest window,
   large; the previous window's value beside it with the change; and
   the current window's buckets as one inline SVG sparkline path. A slot
   naming a declared measure (docs/spec-measures.md §5) answers the
   same three from its readings, plus its goal and verdict: the panel
   paints red when the verdict is missed. */

/* the slot's target — kind name or plural, saved_view's spelling —
   resolved to its collection href off discovery */
function dashTargetHref(w, target) {
  const t = String(target || "");
  if (!t || !w) return null;
  for (const [kind, r] of Object.entries(w.resources || {}))
    if (kind === t || (r.href || "").split("/").pop() === t) return r.href;
  return null;
}

/* the stored wire params string ("state=pending&owner=ana") as a
   plain object mergeParams can stamp onto the collection href — a
   malformed pair drops rather than crashes (the guard gated the
   write; a redeploy may have stranded the string) */
function dashWhereParams(where) {
  const out = {};
  try {
    for (const [k, v] of new URLSearchParams(String(where || "")))
      if (k) out[k] = v;
  } catch { /* unparseable: filter nothing, the count stays honest */ }
  return out;
}

/* a measure's number as the panel shows it: null (an empty window's
   median or p90) reads as a dash, a fraction keeps two places */
function dashNumber(v) {
  return v == null ? "—"
    : Number(v).toLocaleString(undefined, {maximumFractionDigits: 2});
}

/* the buckets, oldest left, as ONE inline SVG path scaled to its own
   range; a null bucket lifts the pen rather than drawing it as zero */
function dashSparkline(buckets) {
  const ns = "http://www.w3.org/2000/svg", w = 120, h = 28, pad = 2;
  const vals = (buckets || []).map(b => (b ? b.value : null));
  const nums = vals.filter(v => v != null).map(Number);
  const svg = document.createElementNS(ns, "svg");
  svg.setAttribute("class", "slot-spark");
  svg.setAttribute("viewBox", `0 0 ${w} ${h}`);
  svg.setAttribute("width", String(w));
  svg.setAttribute("height", String(h));
  svg.setAttribute("aria-hidden", "true");
  if (!nums.length) return svg;
  const lo = Math.min(...nums), span = (Math.max(...nums) - lo) || 1;
  const step = vals.length > 1 ? (w - 2 * pad) / (vals.length - 1) : 0;
  let d = "", pen = false;
  vals.forEach((v, i) => {
    if (v == null) { pen = false; return; }
    const x = pad + i * step;
    const y = h - pad - ((Number(v) - lo) / span) * (h - 2 * pad);
    d += `${pen ? "L" : "M"}${x.toFixed(1)} ${y.toFixed(1)} `;
    pen = true;
  });
  const path = document.createElementNS(ns, "path");
  path.setAttribute("class", "slot-spark-line");
  path.setAttribute("d", d.trim());
  svg.append(path);
  return svg;
}

async function fillMeasurePanel(panel, slot, openHref, problem) {
  let m;
  try {
    const {ok, body} = await api(`${slot.self}/-/measure`);
    if (!ok)
      return problem((body && (body.detail || body.title)) ||
                     "The measure could not be read.", true);
    m = body || {};
  } catch (e) {
    return problem("Fetch failed: " + ((e && e.message) || e), true);
  }
  panel.classList.toggle("slot-missed", m.verdict === "missed");
  const value = dashNumber(m.value);
  panel.append(el("div", {class: "slot-count slot-measure"},
    openHref
      ? el("a", {href: "#" + openHref,
                 title: `${m.stat || "measure"} over the latest window — open the collection`},
          value)
      : value));
  const delta = m.value != null && m.previous != null
    ? Number(m.value) - Number(m.previous) : null;
  panel.append(el("div", {class: "slot-previous muted"},
    `previous ${dashNumber(m.previous)}`,
    delta == null ? null
      : el("span", {class: "slot-delta"},
          (delta > 0 ? "+" : delta < 0 ? "−" : "±") +
          dashNumber(Math.abs(delta)))));
  if (m.goal)
    panel.append(el("div", {class: "slot-goal muted"},
      `goal ${m.goal.op === "<=" ? "≤" : "≥"} ${dashNumber(m.goal.target)}`,
      m.verdict ? el("span", {class: "slot-verdict"}, m.verdict) : null));
  panel.append(dashSparkline(m.buckets));
}

/* the dashboard's tiles (GET {dashboard}/-/tiles, docs/spec-peering.md
   R-14.23), keyed by slot id. Null when the route does not answer: every
   panel then reads its own collection, as it did before the route */
async function dashTiles(dashSelf) {
  try {
    const {ok, body} = await api(`${dashSelf}/-/tiles`);
    if (!ok) return null;
    const out = {};
    for (const t of (body && body.tiles) || []) out[t.slot] = t;
    return out;
  } catch { return null; }
}

/* a slot on a peer's kind, drawn from its tile: the other engine's live
   count, `away` with when the peer was last seen, the refusal's problems
   (a filter the peer no longer publishes, R-14.25), or gone */
function fillRemotePanel(panel, tile, openHref, problem) {
  const peer = tile.peer || String(tile.target || "").split("~")[0];
  if (tile.state === "ok") {
    const total = tile.total ?? 0;
    panel.append(el("div", {class: "slot-count"},
      openHref
        ? el("a", {href: "#" + openHref,
                   title: `${total} matching on ${peer} — open the full collection`},
            String(total))
        : String(total)));
    panel.append(el("div", {class: "slot-none muted"}, `live from ${peer}`));
    return;
  }
  if (tile.state === "away") {
    const seen = tile.seen_at ? new Date(tile.seen_at) : null;
    panel.append(el("div", {class: "slot-count slot-away"},
      el("span", {class: "statechip", title: `${peer} gave no answer`}, "away")));
    panel.append(el("div", {class: "slot-seen muted", title: tile.seen_at || ""},
      seen && !isNaN(seen)
        ? `${peer} last seen ${seen.toLocaleString()}`
        : `${peer} not seen yet`));
    return;
  }
  if (tile.state === "refused")
    return problem((tile.problems || []).length
      ? tile.problems.map(m => el("div", {class: "slot-problem-line"}, String(m)))
      : `${peer} refused this slot's query.`, true);
  return problem(`target “${pretty(String(tile.target || ""))}” is gone: ` +
                 "no peer publishes it to you now.", true);
}

async function fillSlotPanel(panel, slot, dashSelf, tilesP) {
  const f = slot.fields || {};
  panel.textContent = "";
  const name = f.label || pretty(String(f.target || "slot"));
  const problem = (msg, retry) => {
    panel.append(el("div", {class: "slot-problem"},
      el("div", {}, msg),
      el("div", {class: "slot-foot"},
        retry ? el("button", {onclick: () => fillSlotPanel(
                   panel, slot, dashSelf, dashSelf ? dashTiles(dashSelf) : null)},
                   "Retry") : null,
        el("a", {href: "#" + slot.self,
                 title: "open this slot to revise or remove it"},
          "fix the slot ↗"))));
  };
  let w = null;
  try { w = await wellKnown(); } catch {}
  const colHref = dashTargetHref(w, f.target);
  const openParams = dashWhereParams(f.where);
  if (f.view) openParams.view = f.view;   // client state, hash-only
  const openHref = colHref ? mergeParams(colHref, openParams) : null;
  const head = el("div", {class: "slot-head"},
    el("b", {class: "slot-name"},
      openHref ? el("a", {href: "#" + openHref}, name) : name),
    el("a", {class: "slot-edit", href: "#" + slot.self,
             title: "open this slot (revise / remove)"}, "✎"));
  panel.append(head);
  const tiles = tilesP ? await tilesP : null;
  const tile = tiles && tiles[String(slot.self || "").split("/").pop()];
  if (tile && tile.state && tile.state !== "local")
    return fillRemotePanel(panel, tile, openHref, problem);
  if (!w) return problem("Cannot reach /api/.well-known/waymark.", true);
  if (!colHref)
    return problem(`target “${pretty(String(f.target || ""))}” names no ` +
                   "collection this engine serves — a redeploy may have " +
                   "retired it.", false);
  if (f.measure) return fillMeasurePanel(panel, slot, openHref, problem);
  let env;
  try {
    const fetchParams = dashWhereParams(f.where);
    fetchParams["page[size]"] = "5";
    const {ok, body} = await api(mergeParams(colHref, fetchParams));
    if (!ok)
      return problem((body && (body.detail || body.title)) ||
                     "The collection refused this slot's filter.", true);
    env = body;
  } catch (e) {
    return problem("Fetch failed: " + ((e && e.message) || e), true);
  }
  const items = (env.data || {}).items || [];
  const total = (env.data || {}).total ?? items.length;
  panel.append(el("div", {class: "slot-count"},
    el("a", {href: "#" + openHref,
             title: `${total} matching — open the full collection`},
      String(total))));
  if (!items.length)
    panel.append(el("div", {class: "slot-none"}, "Nothing here."));
  else
    panel.append(el("div", {class: "slot-rows"}, items.map(item =>
      el("a", {class: "slot-row", href: "#" + (item.self || openHref)},
        item.summary || item.self))));
  if (total > items.length)
    panel.append(el("a", {class: "slot-more", href: "#" + openHref},
      `all ${total} ↗`));
}

async function renderDashboard(view, doc) {
  const panel = el("div", {class: "panel"});
  const colHref = doc.self.split("/").slice(0, 3).join("/");
  panel.append(el("div", {class: "crumbs"},
    el("a", {href: "#"}, "Workspace"), " / ",
    el("a", {href: "#" + colHref}, "Dashboards"),
    el("span", {class: "idsep"}, " / "),
    el("span", {class: "id", title: doc.self},
      doc.self.split("/").pop().slice(0, 8))));
  const data = doc.data || {};
  panel.append(el("h2", {class: "prose"},
    data.label || doc.summary || "Dashboard"));
  const meta = doc.meta || {};
  panel.append(el("div", {},
    el("span", {class: "statechip", title: "dashboard"}, humanize(doc.state)),
    el("span", {class: "version"},
      `v${meta.version}` +
      (meta.law_revision != null ? ` · law r${meta.law_revision}` : ""))));
  if (data.description)
    panel.append(el("p", {class: "prose slot-desc"}, data.description));
  const bar = el("div", {class: "actions"});
  const entries = Object.entries(doc.actions || {}).sort(doorOrder);
  for (const [name, entry] of entries)
    bar.append(actionButton({name, entry, doc, onDone: out => {
      if (out && out.self && out.self !== doc.self) go(out.self);
      else render();
    }}));
  const {blocked, grouped, gated} = splitRefusals(doc);
  for (const [name, entry] of
       blocked.concat(gated, reachGrouped(grouped, doc)).sort(doorOrder))
    bar.append(shutDoor(name, entry, doc));
  const slotsLink = (doc.links || {}).slots || {};
  if (slotsLink.href)
    bar.append(el("a", {class: "slot-manage", href: "#" + slotsLink.href,
      title: "this dashboard's slots as an ordinary collection — " +
             "add, revise, remove"}, "Slots ↗"));
  panel.append(bar);
  const notes = blockedNotes(blocked, doc);
  /* the bar folds as the row page's does (foldDoors) */
  const dashMore = foldDoors(bar, notes, doc);
  if (dashMore) panel.append(dashMore);
  else if (notes) panel.append(notes);
  view.append(panel);

  /* the slot grid: embedded ACTIVE parts (the link's own :where), in
     seat-then-label order; each panel fills concurrently and owns its
     failures */
  const slots = (slotsLink.embedded || [])
    .filter(s => s.state === "active")
    .sort((a, b) => {
      const fa = a.fields || {}, fb = b.fields || {};
      const sa = fa.seat ?? Infinity, sb = fb.seat ?? Infinity;
      return sa - sb ||
        String(fa.label || "").localeCompare(String(fb.label || ""));
    });
  if (!slots.length)
    view.append(el("div", {class: "panel"},
      el("p", {class: "muted"}, "No slots yet",
        slotsLink.href
          ? [" — ", el("a", {href: "#" + slotsLink.href}, "add the first"),
             "."]
          : ".")));
  else {
    const grid = el("div", {class: "slot-grid"});
    /* the author's own width (data.columns, 1..6): that many equal
       tracks. Absent, the stylesheet's responsive default stands */
    const cols = Number(data.columns);
    if (Number.isInteger(cols) && cols >= 1 && cols <= 6) {
      grid.classList.add("slot-grid-cols");
      grid.style.setProperty("--slot-cols", String(cols));
    }
    view.append(grid);
    /* one tiles read for the grid: a remote slot draws from its tile,
       a local one reads its collection itself */
    const tilesP = dashTiles(doc.self);
    for (const s of slots) {
      const p = el("div", {class: "slot-panel"},
        el("div", {class: "muted"}, "…"));
      grid.append(p);
      fillSlotPanel(p, s, doc.self, tilesP);   /* no await: the panels race, each alone */
    }
  }
  const dataPanel = el("div", {class: "panel"});
  dataPanel.append(historySection(`${doc.self}/-/events`));
  const footer = notNowFooter(grouped, gated, doc);
  if (footer) dataPanel.append(footer);
  view.append(dataPanel);
  wireNotYet(view);
  watchScope({self: doc.self});
}
