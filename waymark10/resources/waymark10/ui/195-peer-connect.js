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
    const why = !mount.box.checked && !s
        ? "Choose at least one: use its kinds here, or let it use this engine's."
      : !byCode && !url.value.trim() ? "Write the address of the other engine."
      : !nm.value.trim() ? "Give it a name here."
      : "";
    hint.textContent = why;
    connect.disabled = !!why;
  }
  for (const n of [url, nm, code, mount.box, serve.box, readOnly, chosen]) {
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
      mount.node, serve.node, gets,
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
  if (paired)
    said.push(d.link === "connected" ? "Paired and connected."
      : d.link === "away" ? `Paired; the other engine is away, last seen ${when(d.seen_at)}.`
      : "Paired; the other engine has not been heard yet.");
  if (d.refused) said.push(String(d.refused));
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
    line("audience", "Who uses it", inp.audience || "owner"));
}
