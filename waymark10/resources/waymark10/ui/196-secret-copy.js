/* ── a secret: copy its value (ticket c33f3cc1) ──────────────────────
   The person who entered a secret's value copies it from the row's own
   page. This page fetches the value itself, with the person's own
   session cookie, from POST /api/secrets/{id}/copy, and hands it to the
   clipboard: it is never drawn, and the page says "Copied". Anyone else
   gets the engine's 404, and the page says who may. A value nobody may
   copy shows no control, and the row's own sentence says why. */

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
  const copy = async () => {
    said.textContent = "";
    let value = null;
    try {
      const res = await fetch(`/api/secrets/${encodeURIComponent(doc.id)}/copy`,
        {method: "POST", credentials: "same-origin", cache: "no-store",
         headers: {"X-Waymark-Copy": "1"}});
      if (res.ok) value = (await res.json())?.value;
    } catch (_e) { value = null; }
    if (typeof value !== "string") {
      said.textContent = "Only the person who entered this value copies it, signed in here in their own browser.";
      return;
    }
    try {
      await navigator.clipboard.writeText(value);
      said.textContent = "Copied";
    } catch (_e) {
      said.textContent = "The browser did not let this page use the clipboard.";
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
