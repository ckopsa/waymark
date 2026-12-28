/* ── a secret: copy its value (ticket c33f3cc1) ──────────────────────
   The person who entered a secret's value copies it from the row's own
   page. This page fetches the value itself, with the person's own
   session cookie, from POST /api/secrets/{id}/copy, and hands it to the
   clipboard: it is never drawn, and the page says "Copied". Anyone else
   gets the engine's 404, and the page says the cause the engine named
   in `copy_refused`, or, with none, that the call was not a person's own
   browser session (ticket 4854db7a). A value nobody may copy shows no
   control, and the row's own sentence says why.
   The copy posts to the row's own `self` with /copy behind it: the
   envelope carries no `id` field, and reading one posted to
   /api/secrets/undefined/copy (ticket 5007e5d2). Each failure says
   which it was: not found, refused and why, or the clipboard. */

function secretCopyFailed(res, body) {
  const why = body?.copy_refused;
  if (why) return `Refused: ${why}`;
  if (res.ok) return "Not copied: Waymark answered without a value.";
  if (res.status === 404)
    return "Not found: Waymark has no copy here for this secret. It answers that to a secret it does not know, and to a call that is not a person signed in here as themselves, in their own browser.";
  const said = body?.detail || body?.title;
  return `Not copied: Waymark answered ${res.status}${said ? `: ${said}` : ""}.`;
}

function secretCopy(doc) {
  const d = doc.data || {};
  const box = el("div", {class: "panel", "data-surface": "secret-copy"},
    el("h3", {}, "The value"));
  const why = text => box.append(el("p", {"data-surface": "secret-copy.why"}, text));
  if (d.not_copyable) { why(String(d.not_copyable)); return box; }
  if (doc.state !== "active" || !d.value_set_at) {
    why("No value is entered, so there is nothing to copy.");
    return box;
  }
  const said = el("span", {class: "muted", "data-surface": "secret-copy.said"});
  const self = String(doc.self || "").split("?")[0];
  const copy = async () => {
    said.textContent = "";
    if (!/\/secrets\/[^/]+$/.test(self)) {
      said.textContent = "Not copied: this page does not know which secret it shows.";
      return;
    }
    let res = null, body = null;
    try {
      res = await fetch(`${self}/copy`,
        {method: "POST", credentials: "same-origin", cache: "no-store",
         headers: {"X-Waymark-Copy": "1"}});
      body = await res.json().catch(() => null);
    } catch (_e) {
      said.textContent = "Not copied: the copy did not reach Waymark. Try again.";
      return;
    }
    let value = res.ok ? body?.value : null;
    if (typeof value !== "string") {
      said.textContent = secretCopyFailed(res, body);
      return;
    }
    body = null;
    try {
      await navigator.clipboard.writeText(value);
      said.textContent = "Copied";
    } catch (e) {
      said.textContent = "Not copied: the browser would not write to the clipboard" +
        (e?.message ? ` (${e.message}).` : ".");
    }
    value = null;
  };
  box.append(el("div", {class: "actions"},
    el("button", {"data-surface": "secret-copy.copy", onclick: copy}, "Copy value"),
    " ", said));
  if (d.copied_at)
    box.append(el("p", {class: "muted", "data-surface": "secret-copy.last"},
      `Last copied ${new Date(d.copied_at).toLocaleString()}.`));
  return box;
}
