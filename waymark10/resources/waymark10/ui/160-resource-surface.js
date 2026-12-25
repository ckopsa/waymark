/* ── resource screen ───────────────────────────────────────────────── */
function label(name, entry) { return entry.display?.label || title(name); }

/* a row as it stood (GET /api/<plural>/<id>?as-of=): the log's own
   document, never an envelope, so nothing on it is a door. A film's
   day opens it; the quiet note names the day, and the id crumb leads
   to the row as it stands now. */
function renderAsOf(view, doc, hints) {
  const d = doc.data || {};
  const of = d.of || doc.self.split("?")[0];
  const panel = el("div", {class:"panel"});
  panel.append(el("div", {class:"crumbs"},
    el("a", {href:"#"}, "Workspace"), " / ",
    el("a", {href:"#"+of.split("/").slice(0, 3).join("/")}, titles(d.kind || "row")),
    el("span", {class:"idsep"}, " / "),
    el("a", {class:"id", href:"#"+of, title:"this row as it stands now"},
      String(d.id || of.split("/").pop()).slice(0, 8))));
  const at = new Date(d.as_of);
  const day = isNaN(at) ? String(d.as_of)
    : at.toLocaleDateString(undefined, {weekday: "long"});
  /* the band: which day this page is, before anything on it */
  const when = isNaN(at) ? String(d.as_of)
    : at.toLocaleDateString(undefined, {weekday: "long", year: "numeric",
                                        month: "long", day: "numeric"}) +
      " " + at.toLocaleTimeString(undefined, {hour: "2-digit", minute: "2-digit"});
  panel.append(el("div", {class:"asof-band"}, `As of ${when}`));
  panel.append(el("h2", {class:"prose"}, d.summary || doc.summary));
  /* the held call pending then: whose tap the row was waiting on */
  const h = d.held;
  if (h) panel.append(el("div", {class:"asof-band waiting"},
    `Waiting on ${h.who || h.owner || "a person"}'s tap: ` +
    title(h.action || "allow") + (h.why ? ` — ${h.why}` : "")));
  panel.append(el("div", {},
    el("span", {class:"statechip", title: d.kind || ""},
      d.existed ? humanize(d.state) : "not yet"),
    el("span", {class:"version", title: `read-only: this row as of ${d.as_of}`},
      `as of ${day}`)));
  if (d.data && typeof d.data === "object") panel.append(kvTable(d.data, hints || {}));
  view.append(panel);
}

/* the band on a live row some held call waits on (ticket f6808194):
   "Waiting on your tap: <action> <row>", the AI's reason under it, and
   Allow and Deny — the held call's own doors, drawn only when its
   envelope affords them to this viewer. After Allow it says who
   allowed, until the page refreshes with the move. */
function heldBand(doc) {
  const band = el("div", {class: "asof-band waiting held-band", "data-focus": "held",
                          "data-surface": "held"});
  const what = String(doc.summary || "").split(" · ")[0];
  for (const h of doc.held || []) {
    const line = el("div", {class: "held-call"});
    const tap = el("div", {}, `Waiting on your tap: ${h.label || title(h.action || "allow")} ${what}`.trim());
    /* a caller's own why is the first line, in the AI's words, and the
       law's hold sentence beneath it, smaller (ticket 0ee7ab2d) */
    if (h.rule) line.append(el("div", {class: "held-why"}, h.why || ""),
                            el("div", {class: "muted held-rule"}, h.rule), tap);
    else {
      line.append(tap);
      if (h.why) line.append(el("div", {class: "muted"}, h.why));
    }
    band.append(line);
    api(`/api/held_calls/${h.id}`).then(({ok, body}) => {
      const acts = (ok && body && body.actions) || {};
      /* nobody can allow it (ticket 0e1fe0d3): the row's sentence in
         place of the Allow nobody would be offered */
      if (!acts.allow && !acts.refuse) {
        const nobody = ((body && body.data) || {}).nobody_allows;
        if (nobody) line.append(el("div", {class: "muted", "data-held-nobody": h.id}, nobody));
        return;
      }
      const bar = el("div", {class: "actions"});
      /* several doors on one held call (ticket 42e85f0c): one Allow for
         each choice, the proposed one marked, sending its index */
      const allow = (choice) => async () => {
        const a = acts.allow, hd = {};
        if (a.safety?.fence && body.meta?.etag) hd["If-Match"] = body.meta.etag;
        if (a.safety && a.safety.idempotent === false) hd["Idempotency-Key"] = uuid();
        const r = choice === undefined ? await invokeBare(a, body)
          : await api(a.href, {method: a.method || "POST", headers: hd,
                               body: JSON.stringify({choice})});
        if (!r.ok) { toast((r.body || {}).detail || "Allow was refused"); return; }
        const decider = ((r.body || {}).data || {}).decided_by || viewerId();
        bar.replaceWith(el("div", {class: "muted", "data-held-allowed": h.id},
          "Allowed by ", deciderRef(decider)));
      };
      const choices = ((body && body.data) || {}).choices || [];
      const proposed = ((body && body.data) || {}).proposed;
      if (acts.allow && choices.length) choices.forEach((c, i) =>
        bar.append(el("button", {class: i === proposed ? "primary" : "",
          "data-held-allow": h.id, "data-held-choice": String(i),
          "data-surface": "held.allow",
          title: i === proposed ? "proposed" : "",
          onclick: allow(i)},
          (c.label || title(String(c.door || "allow"))) + (i === proposed ? " (proposed)" : "")
            + (c.summary ? " · " + c.summary : ""))));
      else if (acts.allow) bar.append(el("button", {class: "primary", "data-held-allow": h.id,
        "data-surface": "held.allow",
        onclick: async () => { await allow()(); }}, "Allow"));
      if (acts.refuse) bar.append(el("button", {class: "danger", "data-held-deny": h.id,
        "data-surface": "held.deny",
        onclick: async () => {
          const reason = (window.prompt("Why not? One sentence the caller reads.") || "").trim();
          if (!reason) return;
          const r = await api(acts.refuse.href, {method: acts.refuse.method || "POST",
                                                 body: JSON.stringify({reason})});
          if (!r.ok) { toast((r.body || {}).detail || "Deny was refused"); return; }
          render();
        }}, "Deny"));
      line.append(bar);
    }).catch(() => {});
  }
  return band;
}

/* a seat's page leads with the seat in words (ticket 9935e3a3): its
   charter's first sentence, what wakes it and what it may do, spelled
   by the server as the org's law page spells them, and the queues it
   works, each a link with the rows waiting in a state it can move */
function seatReadsAs(r) {
  const box = el("div", {class:"seat-reads", "data-seat-reads": ""});
  for (const k of ["charter", "wakes", "may"])
    if (r[k]) box.append(el("p", {class:"prose"}, r[k]));
  const works = r.works || [];
  if (works.length) {
    const line = el("p", {class:"prose"}, "Works: ");
    works.forEach((w, i) => {
      if (i) line.append(", ");
      line.append(el("a", {href:"#"+w.href, title: w.kind}, w.label));
    });
    line.append(".");
    box.append(line);
  }
  if (r.sitting)
    box.append(el("p", {class:"prose"},
      el("a", {href:"#"+r.sitting.href, "data-seat-sitting": ""}, r.sitting.label)));
  return box;
}

/* a sitting's page leads with the seat at work (ticket ff5bfbb9): its
   name, Working or Done, and its calls in the owner's words, newest
   last. While it works the page asks for the row again and appends
   the calls that landed since */
function sittingAtWork(doc) {
  const box = el("div", {class:"sitting-at-work", "data-sitting-at-work": ""});
  const lead = el("p", {class:"prose"});
  const list = el("ol", {class:"prose", "data-sitting-calls": ""});
  box.append(lead, list);
  let shown = 0;
  const paint = (w) => {
    lead.replaceChildren(el("strong", {}, w.lead || ""));
    for (const c of (w.calls || []).filter(c => c.n > shown)) {
      list.append(el("li", {"data-call": String(c.n), title: c.outcome},
        c.href ? el("a", {href:"#"+c.href}, c.text) : c.text));
      shown = Math.max(shown, c.n);
    }
  };
  paint(doc.data.at_work);
  if (doc.data.at_work.working) {
    const tick = setInterval(async () => {
      if (!box.isConnected) { clearInterval(tick); return; }
      const {ok, body} = await api(doc.self);
      const w = ok && body && body.data && body.data.at_work;
      if (w) paint(w);
      if (!box.isConnected || (ok && !(w && w.working))) clearInterval(tick);
    }, 4000);
  }
  return box;
}

async function renderResource(view, doc, hints) {
  hints = hints || {};
  /* the ref labels this envelope carries, before any cell asks */
  noteRefs(doc);
  const panel = el("div", {class:"panel"});
  const kind = doc.kind;
  const colHref = collectionPathOf(doc.self);
  panel.append(el("div", {class:"crumbs"},
    el("a", {href:"#"}, "Workspace"), " / ",
    el("a", {href:"#"+colHref}, titles(kind)),
    el("span", {class:"idsep"}, " / "),
    el("span", {class:"id", title: doc.self},
      doc.self.split("/").pop().slice(0, 8))));
  /* a remote row names its peer beside the title (R-12.5) */
  const peer = remotePeer(doc);
  panel.append(el("h2", {class:"prose"}, doc.summary || title(kind), peer
    ? el("span", {class: "peer-name", "data-surface": "peer-name",
                  style: "opacity:.6;font-weight:400;margin-left:.5em"}, peer.name)
    : null));
  if (kind === "seat" && doc.data?.reads_as)
    panel.append(seatReadsAs(doc.data.reads_as));
  if (kind === "sitting" && doc.data?.at_work)
    panel.append(sittingAtWork(doc));
  const meta = doc.meta || {};
  panel.append(el("div", {},
    el("span", {class:"statechip", title: kind}, humanize(doc.state)),
    el("span", {class:"version"},
      `v${meta.version}` +
      (meta.law_revision != null ? ` · law r${meta.law_revision}` : "") +
      (meta.updated_at ? ` · ${localStamp(meta.updated_at, {seconds: true})}` : ""))));
  /* the row's filled values, on the first screen: nothing to open */
  const keys = keyValues(doc, hints);
  if (keys) panel.append(keys);
  /* a held call waiting on this row: the person's tap, up top */
  if ((doc.held || []).length) panel.append(heldBand(doc));
  /* the row's own path is the crumb's title, on every kind, and is
     not header text */
  /* the viewing dots: who else is looking at this screen right now
     (painted from the known truth on mount — a presence that arrived
     before this screen rendered still shows — then repainted as
     frames arrive) */
  panel.append(el("div", {"data-presence": ""}));
  setTimeout(paintPresence, 0);   /* after this panel mounts */

  /* the read surface up front: declared links (badges riding) and the
     surfaces this row anchors — scent before the scroll */
  /* a walk's export is drawn below as ⬇ Export, which also marks the
     walk exported in this browser: the strip leaves that rel out */
  const chips = linksStrip(doc, walkExportHref(doc) ? ["export"] : []);
  if (chips) panel.append(chips);
  const surfBox = el("div", {});
  panel.append(surfBox);
  surfaceChips(doc).then(c => { if (c) surfBox.append(c); }).catch(() => {});

  /* buttons = actions, ordered by display.order. Parts are a
     REFINEMENT, not a replacement (the v10 envelope doctrine): a
     placed action renders here with its full schema AND re-renders
     per item below with the scope key const-bound. */
  /* suggested actions (co-presence): remedies on this doc's refusals
     may name a same-kind action that IS here — the way out gains a
     ring; nothing is demoted */
  const suggested = new Set();
  for (const entry of Object.values(doc.unavailable || {}))
    for (const t of entry.remedies || []) {
      const dot = String(t).indexOf(".");
      if (dot > 0 && t.slice(0, dot) === kind && (doc.actions || {})[t.slice(dot + 1)])
        suggested.add(t.slice(dot + 1));
    }
  const bar = el("div", {class:"actions"});
  const entries = Object.entries(doc.actions || {}).sort(doorOrder);
  for (const [name, entry] of entries) {
    const btn = actionButton({name, entry, doc, onDone: out => {
      /* approving an ask ANYWHERE follows its requester — the agent
         hands its human a link straight to the ask envelope, so the
         hand-off must not depend on the Access panel */
      const decision = ((wellKnownNow || {}).resources || {})[kind]?.decision;
      if (decision && decision.by && name === "approve")
        followRequester(doc.data?.[decision.by]);
      if (out && out.self && out.self !== doc.self) go(out.self);
      else render();
    }});
    if (suggested.has(name)) {
      btn.classList.add("suggested");
      btn.append(el("span", {class:"suggest-chip",
        title: "a refusal on this page names this action as the remedy"},
        "suggested"));
    }
    bar.append(btn);
  }
  /* refused actions keep their seats in the bar, dimmed; their honest
     reasons render just below, at the point of intent */
  const {blocked, grouped, gated} = splitRefusals(doc);
  /* one that names a way out is a tap away from a quest (shutDoor) */
  for (const [name, entry] of
       blocked.concat(gated, reachGrouped(grouped, doc)).sort(doorOrder))
    bar.append(shutDoor(name, entry, doc));
  /* the grant scope (wire 10): a grant row is a scope SELECTOR its
     audience presents via X-Waymark-Grant — this session can put it on */
  if (kind === "grant") {
    const gid = doc.self.split("/").pop();
    const on = localStorage.getItem("wm10.grant") === gid;
    bar.append(el("button", {
      title: on ? "stop reading through this grant"
                : "send X-Waymark-Grant with this grant's id on every request "
                  + "— the principal must be the grant's audience",
      onclick: () => {
        if (on) localStorage.removeItem("wm10.grant");
        else localStorage.setItem("wm10.grant", gid);
        grantChip(); render();
      }}, on ? "✓ scoped to this grant" : "🔭 act under this grant"));
    /* the grant names its audience — the principal working under it.
       Follow them from the page where the trust was granted, and this
       screen goes where they look (the member page's affordance,
       offered at the moment you'd want it) */
    const aud = doc.data?.audience;
    if (aud) bar.append(el("button", {
      title: `follow ${aud} — this screen navigates where they look`,
      onclick: () => { follow({id: aud, display: aud});
                       toast(`following ${aud}`); }},
      `👁 Follow ${aud}`));
  }
  /* a sealed walk plays on this screen, read-only: its export is the
     one read the replay makes (200-events-follow.js). The row names
     that export under links.export, and a row that does not carry the
     link offers neither control */
  if (walkExportHref(doc))
    bar.append(el("button", {"data-replay-walk": "",
      title: "play this recording on this screen, read-only — nothing is written",
      onclick: () => replayWalk(doc)}, "▶ Replay"));
  /* …and leaves as a file: the download is the only copy that outlives
     a demo engine (docs/spec-demo-clones.md §3) */
  if (walkExportHref(doc))
    bar.append(el("button", {"data-export-walk": "",
      title: "download this recording as a .ndjson file",
      onclick: () => exportWalk(doc)}, "⬇ Export"));
  /* a walkthrough's row page lists every step's note in order: the
     person sees the whole path before they agree to it
     (docs/spec-walkthrough.md §5; 200-events-follow.js) */
  if (kind === "walkthrough") panel.append(walkthroughSteps(doc));
  /* a quest's row page shows its plan as a checklist, with Go on the
     step to take now (docs/spec-quests.md; 200-events-follow.js) */
  if (kind === "quest") panel.append(questPlan(doc));
  /* a peer's page says where its pairing is; an agent's held proposal
     of a peer says what it would connect (195-peer-connect.js) */
  if (kind === "peer") panel.append(peerPairing(doc), peerAsks(doc));
  /* a secret's page copies its value for the person who entered it
     (196-secret-copy.js) */
  if (kind === "secret") panel.append(secretCopy(doc));
  /* a peer's held ask: what it asks to do here, and what it may do now */
  if (kind === "held_call" && doc.data?.tool === "peer.restate" &&
      / asks to do this here: /.test(String(doc.data?.shown || "")))
    panel.append(peerAskHeld(doc));
  if (kind === "held_call" && doc.data?.tool === "peer.create")
    panel.append(peerProposal(doc));
  /* an open invitation addressed to this viewer: one tap lands on the
     invited row with its door open in their own hand */
  if (kind === "invitation" && doc.state === "open" &&
      doc.data?.subject && doc.data.subject === viewerId())
    bar.prepend(el("button", {class: "primary", "data-invite-open": "",
      onclick: () => openInvitation(doc)}, "Take this step"));
  /* the follow affordance: a member envelope names a principal —
     follow them and this screen goes where they LOOK (the presence
     stream) as well as where they write (the firehose) */
  if (kind === "member") {
    const mid = doc.data?.subject || doc.self.split("/").pop();
    const mname = doc.data?.display || mid;
    bar.append(el("button", {
      title: `follow ${mname} — this screen navigates where they look`,
      onclick: () => { follow({id: mid, display: mname});
                       toast(`following ${mname}`); }},
      "👁 Follow"));
  }
  /* an uploaded attachment: offer its bytes back (the bytes route is
     the engine's static /api/attachments/{id}/bytes) */
  if (kind === "attachment" && doc.state === "uploaded") {
    const id = doc.self.split("/").pop();
    if (isViewable(doc.data?.media_type))
      bar.append(el("button", {title:"open in a new tab",
        onclick: () => viewAttachment(id)}, "View"));
    bar.append(el("button", {class:"primary", title:"save the file",
      onclick: () => downloadAttachment(id, doc.data?.name)}, "↓ Download"));
  }
  panel.append(bar);
  const notes = blockedNotes(blocked, doc);
  /* a kind whose law marks everyday doors folds the other shut ones,
     and the reasons with them, under one line (foldDoors) */
  const more = foldDoors(bar, notes, doc);
  if (more) panel.append(more);
  else if (notes) panel.append(notes);

  /* the data document: fields a parts group re-renders (with buttons)
     leave the kv table */
  const partPaths = new Set(Object.keys(doc.parts || {}));
  const plainData = Object.fromEntries(
    Object.entries(doc.data || {}).filter(([k]) => !partPaths.has(k)));
  /* a worksheet row: the report IS the page — the staged lines and
     the raw report leave the kv table for their own panel */
  if (kind === "worksheet")
    for (const k of ["lines", "report", "tally"]) delete plainData[k];
  /* a quest row: the checklist above already draws the plan, so it
     leaves the kv table (ticket bdd37958) */
  if (kind === "quest") delete plainData.plan;
  /* …and so do the goal's own words (action_label, input_labels): they
     are said in the action and input rows below, and are no rows */
  const goalDoorLabel = kind === "quest" ? plainData.action_label : null;
  const goalInputLabels = (kind === "quest" && plainData.input_labels) || {};
  if (kind === "quest")
    for (const k of ["action_label", "input_labels"]) delete plainData[k];
  /* a seat said in words above: the words leave the kv table, and its
     raw scope folds below it, closed */
  const seatRaw = {};
  /* …and a sitting's calls, said above: its raw fields fold, closed */
  if (kind === "sitting") delete plainData.at_work;
  if (kind === "seat") {
    delete plainData.reads_as;
    if ("scope" in plainData) { seatRaw.scope = plainData.scope; delete plainData.scope; }
  }
  /* a held edit leads with what it changes (ticket dcaebbf2): its
     `changes` row comes first, and the whole call it would replay
     folds below, closed, one tap away */
  const heldBody = {};
  if (kind === "held_call" && plainData.changes && typeof plainData.changes === "object" &&
      Object.keys(plainData.changes).length && "call" in plainData) {
    heldBody.call = plainData.call; delete plainData.call;
    const {changes, ...rest} = plainData;
    for (const k of Object.keys(plainData)) delete plainData[k];
    Object.assign(plainData, {changes}, rest);
  }
  view.append(panel);
  if (kind === "worksheet")
    view.append(el("div", {class:"panel"},
      el("h3", {}, doc.state === "applied"
        ? "What the apply did"
        : "The plan — what apply would do"),
      worksheetReport(doc)));
  view.append(...partsSections(doc));
  if (kind !== "scheduled_action") view.append(scheduledSection(doc));
  const dataTable = kvTable(plainData, hints);
  /* …and its goal row is drawn in words, as the checklist draws a
     step's row (questRow, 120-nav-home.js): the path is never text */
  if (kind === "quest" && plainData.self)
    for (const tr of dataTable.children)
      if (tr.firstChild.getAttribute("title") === "self")
        tr.lastChild.replaceChildren(questRow(plainData.self));
  /* …and its goal door and what the door was given are said by their
     display labels, as the checklist says a step's (questStep,
     200-events-follow.js): the envelope's own labels first, then the
     ones that ride the goal's own step */
  if (kind === "quest") {
    const goal = ((doc.data || {}).plan || []).find(s =>
      s.self === plainData.self && s.door === plainData.action) || {};
    const needs = (goal.needs || []).flat();
    const given = plainData.input;
    for (const tr of dataTable.children) {
      const key = tr.firstChild.getAttribute("title");
      if (key === "action" && plainData.action)
        tr.lastChild.replaceChildren(
          el("span", {"data-quest-door": "", title: plainData.action},
            goalDoorLabel ||
            goal.door_label || title(plainData.action)));
      if (key === "input" && given && typeof given === "object" &&
          !Array.isArray(given) && Object.keys(given).length)
        tr.lastChild.replaceChildren(el("table", {class:"kv"},
          Object.entries(given).map(([k, v]) => el("tr", {},
            el("td", {class:"k", title: k},
              goalInputLabels[k] ||
              (goal.needs_labels || [])[needs.indexOf(k)] || title(k)),
            el("td", {}, valueCell(v, {}))))));
    }
  }
  const dataPanel = el("div", {class:"panel"},
    el("details", {class:"rowdata", open:""},
      el("summary", {class:"muted"}, "Data"),
      dataTable));
  /* a sitting leads with its calls: its raw data starts folded */
  if (kind === "sitting") dataPanel.firstChild.removeAttribute("open");
  if (Object.keys(seatRaw).length)
    dataPanel.append(el("details", {class:"rowdata", "data-seat-raw": ""},
      el("summary", {class:"muted"}, "What it opens and what wakes it, as declared"),
      kvTable(seatRaw, hints)));
  if (Object.keys(heldBody).length)
    dataPanel.append(el("details", {class:"rowdata", "data-held-body": ""},
      el("summary", {class:"muted"}, "The whole call"),
      kvTable(heldBody, hints)));
  for (const sec of await embeddedSections(doc, hints)) dataPanel.append(sec);
  /* the resource's own history: its transition log, replayed from the
     events stream (Last-Event-ID 0), collapsed by default */
  dataPanel.append(historySection(`${doc.self}/-/events`));
  const footer = notNowFooter(grouped, gated, doc);
  if (footer) dataPanel.append(footer);
  view.append(dataPanel);
  wireNotYet(view);
  watchScope({self: doc.self});
  paintPresence();
}

/* ── a row's pending scheduled actions (docs/spec-scheduled-actions.md
   R-7.3): the calls waiting on this row, each with its reschedule and
   cancel doors. The kind filters by state and by scheduler, not by
   target, so the page reads the viewer's pending rows — the own
   surface answers them, and one scheduler holds at most 100 — and
   keeps the ones aimed at this row. The panel stays hidden while there
   are none, and for a viewer the collection does not answer. ──────── */
const VALIDITY_WORDS = {strict: "only if nothing about it changes",
                        state: "as long as its state holds",
                        conditions: "only if its conditions hold"};
function scheduledSection(doc) {
  const box = el("div", {class: "panel", "data-scheduled": "",
                         style: "display:none"});
  const id = doc.self.split("?")[0].split("/").pop();
  api("/api/scheduled_actions?state=scheduled&page%5Bsize%5D=100").then(res => {
    const mine = ((res.ok && (res.body || {}).items) || []).filter(item => {
      const t = (item.fields || {}).target || {};
      return t.kind === doc.kind && t.id === id;
    });
    if (!mine.length) return;
    box.append(el("h3", {}, "Scheduled"));
    for (const item of mine) {
      const f = item.fields || {}, acts = item.actions || {};
      const conds = Object.entries(f.conditions || {})
        .map(([k, v]) => `${k}=${v}`).join(", ");
      /* the time as this viewer's clock reads it, the way the picker
         that wrote it did */
      const at = localStamp(f.run_at);
      box.append(el("div", {class: "actions", "data-scheduled-row": item.self},
        el("a", {href: "#" + item.self}, `${pretty(f.target.action)} · ${at}`),
        el("span", {class: "muted"},
          ` ${VALIDITY_WORDS[f.validity] || f.validity || ""}` +
          (conds ? ` (${conds})` : "")),
        acts.reschedule
          ? el("button", {"data-scheduled-reschedule": "", onclick: () =>
              actionDialog({name: "reschedule", entry: acts.reschedule, doc: item,
                prefill: {run_at: at.replace(" ", "T"),
                          zone: Intl.DateTimeFormat().resolvedOptions().timeZone},
                onDone: () => render()})}, "Reschedule")
          : null,
        acts.cancel
          ? el("button", {class: "danger", "data-scheduled-cancel": "",
              onclick: async () => {
                const res = await invokeBare(acts.cancel, item);
                if (res.ok) { toast("Cancelled"); render(); }
                else box.append(problemBox(res.body));
              }}, "Cancel")
          : null));
    }
    box.style.display = "";
  }).catch(() => {});
  return box;
}

/* ── the surface screen: the composed decision view (wire 10 shape:
   {name, anchor: the full envelope, members, showcase, attention}) ── */
async function renderSurface(view, doc) {
  const anchor = doc.anchor || {};
  const panel = el("div", {class:"panel"});
  panel.append(el("div", {class:"crumbs"},
    el("a", {href:"#"}, "Workspace"),
    anchor.self ? [" / ", el("a", {href:"#"+anchor.self, title: anchor.self},
                             title(anchor.kind || "anchor"))] : null,
    " / ", el("span", {class:"surface-mark", title: doc.self},
      "⧉ " + pretty(doc.name || "surface"))));
  panel.append(el("h2", {}, title(doc.name || "surface")));
  if (anchor.summary)
    panel.append(el("div", {class:"summary"}, anchor.summary));
  const flags = Object.entries(doc.attention || {});
  if (flags.length)
    panel.append(el("div", {class:"chips"}, flags.map(([f, up]) =>
      el("span", {class: "flag " + (up ? "up" : "down"),
                  title: up ? "attention: the declared value holds"
                            : "quiet"}, f + (up ? " ⚑" : " ·")))));
  /* showcased actions first and prominent; the anchor's other actions
     follow, and then its shut doors — order is the declaration's
     (doorOrder), not this client's, and the bar folds as the row
     page's does (foldDoors) */
  const showcase = new Set(doc.showcase || []);
  const bar = el("div", {class:"actions"});
  for (const name of doc.showcase || []) {
    const entry = (anchor.actions || {})[name];
    if (!entry) continue;
    const btn = actionButton({name, entry, doc: anchor, onDone: () => render()});
    btn.classList.add("primary", "suggested");
    btn.append(el("span", {class:"suggest-chip",
      title: "showcased by this surface's definition"}, "showcased"));
    bar.append(btn);
  }
  for (const [name, entry] of Object.entries(anchor.actions || {}).sort(doorOrder))
    if (!showcase.has(name))
      bar.append(actionButton({name, entry, doc: anchor, onDone: () => render()}));
  const {blocked, grouped, gated} = splitRefusals(anchor);
  for (const [name, entry] of
       blocked.concat(reachGrouped(grouped, anchor)).sort(doorOrder))
    bar.append(shutDoor(name, entry, anchor));
  panel.append(bar);
  const notes = blockedNotes(blocked, anchor);
  const anchorMore = foldDoors(bar, notes, anchor);
  if (anchorMore) panel.append(anchorMore);
  else if (notes) panel.append(notes);
  wireNotYet(panel);
  if (anchor.self)
    panel.append(el("div", {class:"embed"},
      el("div", {class:"embed-head"}, el("b", {}, "Anchor"),
        el("a", {class:"open", href:"#"+anchor.self}, "open ↗")),
      el("div", {},
        el("span", {class:"statechip"}, humanize(anchor.state)), " ",
        el("a", {href:"#"+anchor.self, class:"prose"}, anchor.summary))));
  view.append(panel);
  /* members arrive pre-embedded, in the declared order — each table
     gets its target kind's schema hints (from the items' own :kind),
     so refs render as live-labeled links here exactly as they do on
     the kind's own screens */
  for (const [mname, m] of Object.entries(doc.members || {})) {
    const items = m.items || [];
    const hints = items.length && items[0].kind
      ? await kindSchema(items[0].kind) : {};
    /* a collection member says its truthful count — the queue can
       outrun the items page, and the header should not undersell it */
    view.append(el("div", {},
      el("h3", {class:"sect"},
        title(mname) + (m.count != null ? " · " + m.count : "")),
      el("div", {class:"panel", style:"padding:10px 14px"},
        items.length ? itemTable(items, {hints})
                     : el("p", {class:"muted"}, "Nothing here."))));
  }
  if (anchor.self) {
    const dataPanel = el("div", {class:"panel"});
    kindSchema(anchor.kind || "").then(schema => {
      const partPaths = new Set(Object.keys(anchor.parts || {}));
      const plain = Object.fromEntries(
        Object.entries(anchor.data || {}).filter(([k]) => !partPaths.has(k)));
      dataPanel.append(el("details", {class:"rowdata", open:""},
        el("summary", {class:"muted"}, "Data"), kvTable(plain, schema)));
      dataPanel.append(historySection(`${anchor.self}/-/events`));
      const footer = notNowFooter(grouped, gated, anchor);
      if (footer) dataPanel.append(footer);
      wireNotYet(view);
    });
    view.append(dataPanel);
    watchScope({self: anchor.self});
  }
}

