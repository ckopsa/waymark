/* ── a peer: connect to another engine (docs/spec-peering.md R-12.8,
   R-12.9; ticket c00f64b9) ──────────────────────────────────────────
   The create of `peer` is one form, "Connect to another engine", in
   place of the generic one: the address of the other engine first,
   then two choices in plain words, use its kinds here (mount) and let
   it use this engine's (serve), and with serve on, what it gets. An
   engine with no public address pairs by a code, behind one link. The
   row page says where the pairing is, and an agent's held proposal of
   a peer says what it would connect. */

function isPeerCreate(name, entry) {
  return name === "create" && /^\/api\/peers(\?|$)/.test(entry?.href || "");
}

/* a peer name from the address: its host and port, in the letters a
   name admits. The person may write another. */
function peerNameOf(url) {
  let u;
  try { u = new URL(url); } catch (_e) { return ""; }
  return (u.hostname + (u.port ? "_" + u.port : "")).toLowerCase()
    .replace(/[^a-z0-9]+/g, "_").replace(/^_+/, "").slice(0, 40).replace(/_+$/, "");
}

/* what a serve scope gives, in words */
function scopeWords(scope) {
  if (!Array.isArray(scope) || !scope.length) return "nothing";
  return scope.map(s => {
    const kind = s.kind === "*" ? "every kind" : String(s.kind);
    const acts = Array.isArray(s.actions) ? s.actions : [];
    return acts.length ? `${kind}: read, and ${acts.join(", ")}` : `${kind}: read only`;
  }).join("; ");
}

/* read only, on every kind the owner may read here: the first offer */
const PEER_READ_ONLY = [{kind: "*", actions: []}];

function peerConnectDialog({entry, doc, prefill, onDone}) {
  prefill = prefill || {};
  const props = entry.input?.properties || {};
  const idemKey = uuid();
  const errBox = el("div", {"data-surface": "refusal"});
  const url = el("input", {type: "url", "data-surface": "peer-connect.url",
    placeholder: "https://other.example", style: "width:100%", value: prefill.url || ""});
  const nm = el("input", {"data-surface": "peer-connect.name", style: "width:100%",
    value: prefill.name || ""});
  /* the name follows the address until the person writes one */
  let named = !!prefill.name;
  nm.addEventListener("input", () => { named = nm.value.trim() !== ""; });
  url.addEventListener("input", () => {
    if (!named) nm.value = peerNameOf(url.value.trim());
  });
  const choice = (attrs, label, help, on) => {
    const box = el("input", {type: "checkbox", ...attrs});
    box.checked = !!on;
    return {box, node: el("div", {class: "field"},
      el("label", {}, box, " ", el("b", {}, label)),
      el("div", {class: "muted"}, help))};
  };
  const mount = choice({"data-surface": "peer-connect.mount"}, "Use its kinds and powers here",
    "This engine lists what the other engine publishes, and your calls go there.",
    prefill.mount ?? true);
  const serve = choice({"data-surface": "peer-connect.serve"}, "Let it use kinds of this engine",
    "The other engine reads here, and does what you choose below, as you allow it.",
    prefill.serve ?? false);
  /* what it gets: read only first, the scope form the other way */
  const readOnly = el("input", {type: "radio", name: "peer_gets", "data-surface": "peer-connect.read-only"});
  const chosen = el("input", {type: "radio", name: "peer_gets", "data-surface": "peer-connect.chosen"});
  readOnly.checked = true;
  const scopeSchema = {properties: {serve_scope: props.serve_scope || {type: "array"}},
                       required: ["serve_scope"]};
  const scopeForm = buildForm(scopeSchema, {}, "peer");
  const gets = el("div", {class: "field", "data-surface": "peer-connect.gets"},
    el("label", {}, el("b", {}, "What it gets here")),
    el("div", {}, el("label", {}, readOnly,
      " Read only: it reads the kinds you may read here, and changes nothing")),
    el("div", {}, el("label", {}, chosen, " Choose the kinds, and what it may do")),
    scopeForm);
  /* what this engine wants from it, with mount on (R-12.10): kind names
     typed, since the other engine has published nothing yet */
  const wantsPick = scopePicker({surface: "peer-connect.wants-picker", words: null,
    value: prefill.wants || [], verdict: e => askVerdict(e, null, nm.value.trim())});
  const wantsPart = el("div", {class: "field", "data-surface": "peer-connect.wants"},
    el("label", {}, el("b", {}, "What this engine wants from it")),
    el("div", {class: "muted"},
      "The kinds of the other engine this engine needs, as it names them; a kind with no "
      + "action is read only. Leave it empty to take what its person chooses."),
    wantsPick.node);
  /* what it may give itself here (R-12.12): off, a list, or everything */
  const ceilingRadio = (s, label) => {
    const r = el("input", {type: "radio", name: "peer_ceiling", "data-surface": s});
    return {r, node: el("div", {}, el("label", {}, r, " ", label))};
  };
  const ceilOff = ceilingRadio("peer-connect.ceiling-off", "Off: each wider ask waits for your tap");
  const ceilList = ceilingRadio("peer-connect.ceiling-list", "These kinds, with these actions");
  const ceilAll = ceilingRadio("peer-connect.ceiling-all", "Everything on this engine");
  ceilOff.r.checked = true;
  const ceilingPick = scopePicker({surface: "peer-connect.ceiling-picker", words: null, value: []});
  const ceilingConfirm = el("input", {type: "checkbox", "data-surface": "peer-connect.ceiling-confirm"});
  const ceilingAllBox = el("div", {"data-surface": "peer-connect.ceiling-sentence"},
    el("p", {}, CEILING_ALL_SENTENCE),
    el("label", {}, ceilingConfirm, " I confirm this"));
  const ceilingPart = el("div", {class: "field", "data-surface": "peer-connect.ceiling"},
    el("label", {}, el("b", {}, "What it may give itself")),
    el("div", {class: "muted"},
      "An ask from the other engine within this applies here with no tap; a wider one waits for yours."),
    ceilOff.node, ceilList.node, ceilingPick.node, ceilAll.node, ceilingAllBox);
  const audience = el("select", {"data-surface": "peer-connect.audience"},
    el("option", {value: "owner"}, "Only me, and those acting for me"),
    el("option", {value: "engine"}, "Every member of this engine, once an administrator approves"));
  audience.value = prefill.audience || "owner";
  /* the code path, for an engine with no public address (R-1.28) */
  const code = el("textarea", {rows: "3", "data-surface": "peer-connect.code",
    style: "width:100%;font-family:var(--mono)",
    placeholder: "The code the other engine showed"});
  const codeBox = el("div", {class: "field", "data-surface": "peer-connect.code-path",
                             style: "display:none"},
    el("label", {}, el("b", {}, "Pairing code")),
    el("div", {class: "muted"},
      "Paste the code the other engine showed. Or leave it empty: this engine "
      + "shows its own code one time, for a person to give the other engine."),
    code);
  let byCode = false;
  const codeLink = el("a", {href: "#", "data-surface": "peer-connect.no-address",
    onclick: e => {
      e.preventDefault();
      byCode = !byCode;
      codeBox.style.display = byCode ? "" : "none";
      codeLink.textContent = byCode ? "The other engine has a public address"
                                    : "The other engine has no public address";
      refresh();
    }}, "The other engine has no public address");
  const hint = el("div", {class: "muted", "data-surface": "peer-connect.hint"});
  const connect = el("button", {class: "primary", "data-surface": "peer-connect.submit"},
    "Connect");
  function refresh() {
    const s = serve.box.checked;
    gets.style.display = s ? "" : "none";
    scopeForm.style.display = s && chosen.checked ? "" : "none";
    wantsPart.style.display = mount.box.checked ? "" : "none";
    ceilingPick.node.style.display = ceilList.r.checked ? "" : "none";
    ceilingAllBox.style.display = ceilAll.r.checked ? "" : "none";
    const why = !mount.box.checked && !s
        ? "Choose at least one: use its kinds here, or let it use this engine's."
      : ceilAll.r.checked && !ceilingConfirm.checked
        ? "Confirm that it may give itself any access here, or choose another ceiling."
      : !byCode && !url.value.trim() ? "Write the address of the other engine."
      : !nm.value.trim() ? "Give it a name here."
      : "";
    hint.textContent = why;
    connect.disabled = !!why;
  }
  nm.addEventListener("input", () => wantsPick.repaint());
  for (const n of [url, nm, code, mount.box, serve.box, readOnly, chosen,
                   ceilOff.r, ceilList.r, ceilAll.r, ceilingConfirm]) {
    n.addEventListener("input", refresh);
    n.addEventListener("change", refresh);
  }
  const dlg = el("dialog", {"data-surface": "peer-connect"},
    el("div", {class: "dlghead"}, el("h3", {}, "Connect to another engine"),
      el("p", {class: "metaline"},
        "Write its address here, and this engine's address there: the two engines do the rest.")),
    el("div", {class: "dlgbody"},
      el("div", {class: "field"}, el("label", {}, el("b", {}, "Its address")), url),
      el("div", {class: "field"}, el("label", {}, el("b", {}, "Its name here")),
        el("div", {class: "muted"}, props.name?.["x-display"]?.help || ""), nm),
      mount.node, wantsPart, serve.node, gets, ceilingPart,
      el("div", {class: "field"}, el("label", {}, el("b", {}, "Who uses it")), audience),
      el("div", {class: "field"}, codeLink), codeBox, hint, errBox),
    el("div", {class: "dlgfoot"},
      el("button", {"data-surface": "peer-connect.cancel", onclick: () => dlg.close()}, "Cancel"),
      connect));
  connect.addEventListener("click", async () => {
    refresh();
    if (connect.disabled) return;
    const s = serve.box.checked;
    const input = {name: nm.value.trim(), mount: mount.box.checked, serve: s,
                   audience: audience.value};
    if (url.value.trim()) input.url = url.value.trim();
    if (s) input.serve_scope = chosen.checked
      ? (collectValues(scopeForm, scopeSchema).serve_scope || []) : PEER_READ_ONLY;
    if (byCode && code.value.trim()) input.pairing_code = code.value.trim();
    const wanted = wantsPick.value();
    if (input.mount && wanted.length) input.wants = wanted;
    const ceilingList = ceilList.r.checked ? ceilingPick.value() : [];
    if (ceilingList.length) input.ask_ceiling = ceilingList;
    errBox.replaceChildren();
    connect.disabled = true;
    const h = {};
    if (entry.safety && entry.safety.idempotent === false) h["Idempotency-Key"] = idemKey;
    const res = await api(entry.href, {method: "POST", body: JSON.stringify(input), headers: h});
    if (!res.ok) {
      connect.disabled = false;
      errBox.replaceChildren(problemBox(res.body));
      return;
    }
    /* Everything on this engine: its confirm door, after the create (R-12.12) */
    if (ceilAll.r.checked) {
      const oc = res.body?.actions?.open_ceiling;
      const opened = oc ? await peerAct(oc, res.body, {}) : null;
      if (!opened || !opened.ok) toast("the peer is made; open its ceiling on its page");
    }
    dlg.close();
    /* the receipt, and the code this one time when the code path made one */
    maybeUndoToast("create", doc || {}, res.body || {});
    onDone && onDone(res.body);
  });
  document.body.append(dlg);
  dlg.addEventListener("close", () => dlg.remove());
  refresh();
  dlg.showModal();
  url.focus();
  return dlg;
}

/* the page of a peer: where the pairing is, in one sentence, the
   address to write on the other engine while it waits, that the
   address was proven, and the two public keys (R-12.7, R-12.9) */
function peerPairing(doc) {
  const d = doc.data || {};
  const paired = !!d.paired_at;
  const when = t => t ? new Date(t).toLocaleString() : "";
  const said = [];
  /* a peer that polls and answers nothing, or leaves the ask
     unanswered, leads with what it does not do (R-12.14) */
  const leads = !!d.refused && (d.link === "unanswering"
    || / has not answered what this engine asked of it;/.test(String(d.refused)));
  if (leads) said.push(String(d.refused));
  if (paired)
    said.push(leads ? "Paired; its polls arrive."
      : d.link === "connected" ? "Paired and connected."
      : d.link === "away" ? `Paired; the other engine is away, last seen ${when(d.seen_at)}.`
      : "Paired; the other engine has not been heard yet.");
  if (d.refused && !leads) said.push(String(d.refused));
  if (!said.length) said.push("Not paired yet.");
  const address = !paired && d.own_url
    ? el("div", {class: "field", "data-surface": "peer-pairing.address"},
        el("label", {}, el("b", {}, "The address to write on the other engine")),
        el("div", {class: "actions"},
          el("code", {class: "mono"}, String(d.own_url)),
          el("button", {"data-surface": "peer-pairing.copy", onclick: () =>
            navigator.clipboard?.writeText(String(d.own_url)).then(
              () => toast("address copied"),
              () => toast("select the address and copy it"))}, "Copy")))
    : null;
  const proof = d.paired_by === "address"
    ? `The address was proven ${when(d.paired_at)}: each engine proved its key at the address its person wrote.`
    : paired ? `Paired by a code ${when(d.paired_at)}.` : null;
  return el("div", {class: "panel", "data-surface": "peer-pairing"},
    el("h3", {}, "The pairing"),
    el("p", {"data-surface": "peer-pairing.sentence", "data-paired": paired ? "yes" : "no"},
      said.join(" ")),
    address,
    proof ? el("p", {"data-surface": "peer-pairing.proof"}, proof) : null,
    el("div", {class: "field", "data-surface": "peer-pairing.keys"},
      el("label", {}, el("b", {}, "The two public keys")),
      el("div", {class: "muted"},
        "A person on each engine may compare them, to be sure each paired with the right engine."),
      el("div", {class: "mono"}, "This engine: " + (d.own_public_key || "none yet")),
      el("div", {class: "mono"}, "The other engine: " + (d.peer_public_key || "not known yet"))));
}

/* an agent's proposal of a peer, held for a person's tap: the same
   summary the form asks for (R-12.9) */
function peerProposal(doc) {
  const c = doc.data?.call || {};
  const inp = c.input && typeof c.input === "object" ? c.input : c;
  const line = (key, label, value) =>
    el("div", {"data-peer-proposal": key}, el("b", {}, label + ": "), String(value));
  return el("div", {class: "panel", "data-surface": "peer-proposal"},
    el("h3", {}, "Connect to another engine"),
    line("url", "Its address", inp.url || "none: it pairs by a code"),
    line("mount", "Use its kinds and powers here", inp.mount ? "yes" : "no"),
    line("serve", "Let it use kinds of this engine", inp.serve ? "yes" : "no"),
    line("serve_scope", "What it gets here", inp.serve ? scopeWords(inp.serve_scope) : "nothing"),
    line("wants", "What this engine wants from it",
         inp.mount && Array.isArray(inp.wants) && inp.wants.length ? scopeWords(inp.wants) : "nothing named"),
    line("ask_ceiling", "What it may give itself",
         Array.isArray(inp.ask_ceiling) && inp.ask_ceiling.length ? scopeWords(inp.ask_ceiling) : "off"),
    line("audience", "Who uses it", inp.audience || "owner"));
}

/* ── what this engine wants from the other, and what the other may give
   itself here (docs/spec-peering.md R-12.10 to R-12.13; ticket 76df9f14)
   On the mounting engine, the owner names the kinds of the other engine
   it needs (`wants`): typed before the other engine published its words
   to ask with, a picker of its kinds after. On the serving engine, the
   owner writes the ceiling (`ask_ceiling`, or the whole engine with
   open_ceiling), and taps Allow or Refuse on a held ask. The server
   judges each of these; the page says them in words. */

const CEILING_ALL_SENTENCE =
  "This peer can give itself any access to the rows of this engine, with no tap here.";

/* one scope entry, its actions in one order */
function scopeEntry(kind, actions) {
  return {kind: String(kind),
          actions: [...new Set((Array.isArray(actions) ? actions : []).map(String))].sort()};
}

const scopeKey = s => JSON.stringify((Array.isArray(s) ? s : [])
  .map(e => scopeEntry(e.kind, e.actions))
  .sort((a, b) => a.kind < b.kind ? -1 : a.kind > b.kind ? 1 : 0));

/* the other engine's publication, as the row keeps it in `surface`: its
   words to ask with (R-1.18g), its ceiling (R-1.18l), and the kinds it
   serves now. Each is null while it has published nothing. */
function peerPublished(d) {
  let pub = null;
  try { pub = d && d.surface ? JSON.parse(String(d.surface)) : null; } catch (_e) { pub = null; }
  if (!pub || typeof pub !== "object") return {ask: null, ceiling: null, served: null};
  const disc = pub.discovery && typeof pub.discovery === "object" ? pub.discovery : null;
  const served = disc
    ? [...new Set([...(Array.isArray(disc.kinds) ? disc.kinds : []),
                   ...Object.keys(disc.resources || {})].map(String))]
    : null;
  return {ask: Array.isArray(pub.ask) ? pub.ask : null,
          ceiling: pub.ceiling === undefined ? null : pub.ceiling,
          served};
}

/* is scope entry `e` within `ceiling` ("all", "none", or a list)? */
function withinCeiling(e, ceiling) {
  if (ceiling === "all") return e.kind !== "*" || !e.actions.length;
  if (!Array.isArray(ceiling)) return false;
  return ceiling.some(c => {
    const acts = Array.isArray(c.actions) ? c.actions.map(String) : [];
    if (String(c.kind) === "*") return !e.actions.length;
    return String(c.kind) === e.kind && e.actions.every(a => acts.includes(a));
  });
}

/* what will happen to one asked entry, from the published ceiling */
function askVerdict(e, ceiling, peerName) {
  return withinCeiling(e, ceiling) ? "applies at once"
    : `waits for a person on ${peerName || "the other engine"}`;
}

/* a list of scope entries, each a kind and its actions. With `words`
   ([{kind, actions}]) it is a picker of those kinds, each with its
   actions, and a picked kind with no action ticked is read only;
   without, the person types kind names and actions. `verdict(entry)`
   says beside each picked entry what will happen. */
function scopePicker({surface, words, value, verdict}) {
  const box = el("div", {"data-surface": surface});
  const listeners = [];
  let read = () => [];
  let paint = () => {};
  const changed = () => { paint(); for (const f of listeners) f(); };
  if (Array.isArray(words) && words.length) {
    const have = new Map((Array.isArray(value) ? value : [])
      .map(e => [String(e.kind), (e.actions || []).map(String)]));
    const rows = words.map(w => {
      const kind = String(w.kind);
      const pick = el("input", {type: "checkbox", "data-pick": kind});
      pick.checked = have.has(kind);
      const acts = (Array.isArray(w.actions) ? w.actions : []).map(String).map(a => {
        const b = el("input", {type: "checkbox", "data-action": a});
        b.checked = (have.get(kind) || []).includes(a);
        return {name: a, b, node: el("label", {style: "margin-right:10px"}, b, " ", a)};
      });
      const said = el("span", {class: "muted", "data-verdict": kind});
      const actsBox = el("div", {style: "margin-left:22px"},
        el("span", {class: "muted"}, acts.length ? "Read, and: " : "Read only"),
        ...acts.map(a => a.node));
      for (const n of [pick, ...acts.map(a => a.b)])
        n.addEventListener("change", () => {
          if (n !== pick && n.checked) pick.checked = true;
          changed();
        });
      box.append(el("div", {class: "field", "data-kind": kind},
        el("label", {}, pick, " ", el("b", {}, kind)), " ", said, actsBox));
      return {pick, said, actsBox,
              entry: () => scopeEntry(kind, acts.filter(a => a.b.checked).map(a => a.name))};
    });
    read = () => rows.filter(r => r.pick.checked).map(r => r.entry());
    paint = () => rows.forEach(r => {
      r.actsBox.style.display = r.pick.checked ? "" : "none";
      r.said.textContent = r.pick.checked && verdict ? "· " + verdict(r.entry()) : "";
    });
  } else {
    const list = el("div", {});
    const rows = [];
    const add = e => {
      const kind = el("input", {"data-typed-kind": "", placeholder: "a kind name",
                                value: e ? String(e.kind) : ""});
      const acts = el("input", {"data-typed-actions": "", style: "width:16em",
                                placeholder: "actions, by commas; none reads only",
                                value: e && Array.isArray(e.actions) ? e.actions.join(", ") : ""});
      const said = el("span", {class: "muted", "data-verdict": ""});
      const r = {said};
      const node = el("div", {class: "actions", "data-typed": ""}, kind, acts, said,
        el("button", {type: "button", title: "take this kind out", onclick: () => {
          rows.splice(rows.indexOf(r), 1); node.remove(); changed(); }}, "✕"));
      r.entry = () => scopeEntry(kind.value.trim(),
        acts.value.split(",").map(s => s.trim()).filter(Boolean));
      for (const n of [kind, acts]) n.addEventListener("input", changed);
      rows.push(r);
      list.append(node);
    };
    const given = Array.isArray(value) ? value : [];
    given.forEach(add);
    if (!given.length) add(null);
    box.append(list, el("button", {type: "button", "data-surface": surface + ".add",
      onclick: () => { add(null); changed(); }}, "Add a kind"));
    read = () => rows.map(r => r.entry()).filter(e => e.kind);
    paint = () => rows.forEach(r => {
      const e = r.entry();
      r.said.textContent = e.kind && verdict ? "· " + verdict(e) : "";
    });
  }
  paint();
  return {node: box, value: () => read(), repaint: () => paint(),
          onChange: f => listeners.push(f)};
}

/* one call of a door on a row, with the headers its safety asks for */
async function peerAct(entry, doc, input) {
  const s = entry.safety || {};
  const h = {};
  if (s.fence && (doc.meta || {}).etag) h["If-Match"] = doc.meta.etag;
  if (s.idempotent === false) h["Idempotency-Key"] = uuid();
  if (s.confirm) {
    const c = s.consequence || entry.display?.description || "";
    if (/^[\x20-\x7e\xa0-\xff]*$/.test(c)) h["Waymark-Confirm"] = c;
  }
  return api(entry.href, {method: "POST", body: JSON.stringify(input || {}), headers: h});
}

/* a small form that edits one scope list and saves it with `onSave` */
function peerScopeDialog({title, help, surface, picker, onSave}) {
  const errBox = el("div", {"data-surface": "refusal"});
  const save = el("button", {class: "primary", "data-surface": surface + ".save"}, "Save");
  const dlg = el("dialog", {"data-surface": surface},
    el("div", {class: "dlghead"}, el("h3", {}, title), el("p", {class: "metaline"}, help)),
    el("div", {class: "dlgbody"}, picker.node, errBox),
    el("div", {class: "dlgfoot"},
      el("button", {"data-surface": surface + ".cancel", onclick: () => dlg.close()}, "Cancel"),
      save));
  save.addEventListener("click", async () => {
    save.disabled = true;
    errBox.replaceChildren();
    const res = await onSave(picker.value());
    if (!res.ok) {
      save.disabled = false;
      errBox.replaceChildren(problemBox(res.body));
      return;
    }
    dlg.close();
    render();
  });
  document.body.append(dlg);
  dlg.addEventListener("close", () => dlg.remove());
  dlg.showModal();
  return dlg;
}

/* "Change what this engine wants" (R-12.10): the restate door with `wants` */
function peerWantsDialog(doc) {
  const d = doc.data || {};
  const pub = peerPublished(d);
  const name = String(d.name || "the other engine");
  const picker = scopePicker({surface: "peer-wants-edit.picker", words: pub.ask, value: d.wants,
                              verdict: e => askVerdict(e, pub.ceiling, name)});
  return peerScopeDialog({
    title: `What this engine wants from ${name}`,
    help: pub.ask
      ? "Pick its kinds, and what this engine may do on each: a kind with no action ticked is read only."
      : "It has not published its kinds yet: write each kind as it names it, without the peer~ prefix.",
    surface: "peer-wants-edit", picker,
    onSave: v => peerAct(doc.actions.restate, doc, {wants: v})});
}

/* "What it may give itself" as a list (R-12.12): the restate door with
   `ask_ceiling`; an empty list is no ceiling */
function peerCeilingDialog(doc) {
  const d = doc.data || {};
  const picker = scopePicker({surface: "peer-ceiling-edit.picker", words: null,
                              value: d.ask_ceiling});
  return peerScopeDialog({
    title: "What it may give itself",
    help: "An ask from the other engine within this list applies here with no tap. "
      + "A narrower list takes nothing back. Leave it empty for no ceiling.",
    surface: "peer-ceiling-edit", picker,
    onSave: v => peerAct(doc.actions.restate, doc, {ask_ceiling: v})});
}

/* where this engine's ask is, in words (R-1.18f) */
function wantsStateWords(d, name) {
  const wants = Array.isArray(d.wants) ? d.wants : [];
  switch (String(d.wants_state || "")) {
    case "sent": return "Sent; the other engine has not answered yet.";
    case "waiting": return `Waiting for a person on ${name}.`;
    case "given": return "Given.";
    case "refused": return "Refused: " + String(d.refused || "the other engine said no.");
    default: return wants.length ? "Not sent yet." : "Nothing asked: it serves what its person chose.";
  }
}

/* the held ask on the serving engine, with its two doors (R-12.13) */
function peerHeldAsk(d) {
  const box = el("div", {class: "field", "data-surface": "peer-ask.held"},
    el("span", {class: "muted"}, "…"));
  api(`/api/held_calls/${encodeURIComponent(String(d.ask_hold))}`).then(res => {
    const hc = res.ok ? res.body : null;
    if (!hc || String(hc.state) !== "held") return box.replaceChildren();
    const acts = hc.actions || {};
    box.replaceChildren(
      el("label", {}, el("b", {}, "It asks for more")),
      el("p", {"data-surface": "peer-ask.sentence"}, String(hc.data?.shown || "")),
      el("div", {class: "actions"},
        acts.allow ? el("button", {class: "primary", "data-surface": "peer-ask.allow",
          onclick: async e => {
            e.target.disabled = true;
            const r = await peerAct(acts.allow, hc, {});
            if (!r.ok) { e.target.disabled = false; box.append(problemBox(r.body)); return; }
            render();
          }}, "Allow") : null,
        acts.refuse ? el("button", {"data-surface": "peer-ask.refuse",
          onclick: () => actionDialog({name: "refuse", entry: acts.refuse, doc: hc,
                                       onDone: () => render()})}, "Refuse") : null));
  }).catch(() => box.replaceChildren());
  return box;
}

/* the page of a peer: what this engine wants from the other, and what
   the other may do and give itself here (R-12.10 to R-12.13) */
function peerAsks(doc) {
  const d = doc.data || {};
  const acts = doc.actions || {};
  const name = String(d.name || "the other engine");
  const when = t => t ? new Date(t).toLocaleString() : "";
  const panel = el("div", {class: "panel", "data-surface": "peer-asks"});
  if (d.mount) {
    const pub = peerPublished(d);
    const wants = Array.isArray(d.wants) ? d.wants : [];
    const named = new Set(wants.map(e => String(e.kind)));
    const more = wants.length && pub.served ? pub.served.filter(k => !named.has(k)) : [];
    panel.append(el("div", {class: "field", "data-surface": "peer-wants"},
      el("h3", {}, "What this engine wants from it"),
      el("div", {"data-surface": "peer-wants.scope"}, wants.length ? scopeWords(wants) : "nothing named"),
      el("div", {"data-surface": "peer-wants.state", "data-state": String(d.wants_state || "none")},
        wantsStateWords(d, name)),
      more.length
        ? el("div", {"data-surface": "peer-wants.more"},
            `It serves more than this engine wants: ${more.join(", ")}. `,
            acts.want ? el("button", {"data-surface": "peer-wants.only", onclick: async e => {
              e.target.disabled = true;
              const r = await peerAct(acts.want, doc,
                {wants: wants.map(w => scopeEntry(w.kind, w.actions))});
              if (!r.ok) { e.target.disabled = false; toast("the ask was not sent"); return; }
              render();
            }}, "Ask it to serve only these") : null)
        : null,
      acts.restate
        ? el("div", {class: "actions"}, el("button", {"data-surface": "peer-wants.change",
            onclick: () => peerWantsDialog(doc)}, "Change what this engine wants"))
        : null));
  }
  const asked = Array.isArray(d.asked_scope) ? d.asked_scope : [];
  const list = Array.isArray(d.ask_ceiling) ? d.ask_ceiling : [];
  const serving = d.serve || asked.length || list.length || d.ask_ceiling_all || d.ask_hold;
  if (serving || acts.open_ceiling) {
    const serves = d.serve && Array.isArray(d.serve_scope) ? d.serve_scope : [];
    const ceiling = d.ask_ceiling_all ? "all" : list.length ? list : "none";
    const wider = !!d.ceiling_by && ceiling !== "all" &&
      serves.some(e => !withinCeiling(scopeEntry(e.kind, e.actions), ceiling));
    panel.append(
      el("div", {class: "field", "data-surface": "peer-serve"},
        el("h3", {}, "What it may do here"),
        el("div", {"data-surface": "peer-serve.scope"}, d.serve ? scopeWords(serves) : "nothing"),
        asked.length && scopeKey(asked) !== scopeKey(serves)
          ? el("div", {"data-surface": "peer-ask.asked"}, "It asks for: " + scopeWords(asked))
          : null,
        d.ask_hold ? peerHeldAsk(d) : null),
      el("div", {class: "field", "data-surface": "peer-ceiling"},
        el("h3", {}, "What it may give itself"),
        el("div", {"data-surface": "peer-ceiling.scope",
                   "data-ceiling": d.ask_ceiling_all ? "all" : list.length ? "list" : "off"},
          d.ask_ceiling_all ? "Everything on this engine."
            : list.length ? scopeWords(list) : "Off: each wider ask waits for a tap here."),
        d.ceiling_by
          ? el("div", {class: "muted", "data-surface": "peer-ceiling.by"},
              `Written by ${d.ceiling_by}, ${when(d.ceiling_at)}.`)
          : null,
        wider
          ? el("div", {"data-surface": "peer-ceiling.wider"},
              "It may do more here than its ceiling gives: a narrower ceiling takes nothing back. "
              + "To take access back, restate what it may do here.")
          : null,
        el("div", {class: "actions"},
          acts.restate ? el("button", {"data-surface": "peer-ceiling.change",
            onclick: () => peerCeilingDialog(doc)}, "Change what it may give itself") : null,
          !d.ask_ceiling_all && acts.open_ceiling ? el("button", {"data-surface": "peer-ceiling.all",
            title: CEILING_ALL_SENTENCE,
            onclick: () => actionDialog({name: "open_ceiling", entry: acts.open_ceiling, doc,
                                         onDone: () => render()})}, "Everything on this engine") : null,
          d.ask_ceiling_all && acts.close_ceiling ? el("button", {"data-surface": "peer-ceiling.close",
            onclick: async () => {
              const r = await peerAct(acts.close_ceiling, doc, {});
              if (!r.ok) toast("the ceiling did not close");
              render();
            }}, "Only the list") : null)));
  }
  return panel;
}

/* a held ask on the held call's own page: what the peer asks to do
   here, and what it may do now (R-12.13) */
function peerAskHeld(doc) {
  return el("div", {class: "panel", "data-surface": "peer-ask-held"},
    el("h3", {}, "A peer asks for more here"),
    el("p", {"data-surface": "peer-ask-held.sentence"}, String(doc.data?.shown || "")),
    el("div", {class: "muted"},
      "Allow gives it exactly this. Refuse leaves what it may do here as it is."));
}
