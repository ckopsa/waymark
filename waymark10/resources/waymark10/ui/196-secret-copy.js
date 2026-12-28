/* ── a secret: copy its value (ticket c33f3cc1) ──────────────────────
   The person who entered a secret's value copies it from the row's own
   page. This page fetches the value itself, with the person's own
   session cookie, from POST /api/secrets/{id}/copy, and hands it to the
   clipboard: it is never drawn, and the page says "Copied". Anyone else
   gets the engine's 404, and the page says the cause the engine named
   in `copy_refused`, or, with none, that the call was not a person's own
   browser session (ticket 4854db7a). A value nobody may copy shows no
   control, and the row's own sentence says why.
   The copy and the show post to the row's own `self` with /copy or
   /show behind it: the envelope carries no `id` field, and reading one
   posted to /api/secrets/undefined/copy (ticket 5007e5d2). Each failure
   says which it was: not found, refused and why, or the clipboard.

   Show value (ticket 84de092e), for the same person: the page fetches
   the value from POST /api/secrets/{id}/show, the copy's twin, and
   draws it in a plain box, selectable, for SECRET_SHOW_MS, or until
   Hide or leaving the row. Then the box is removed from the page, not
   hidden. A re-render of the row's page (its own `shown` transition
   draws one) draws the box again from `secretShown` while it lasts.

   Nothing this page shares carries the box, so none of it is refused
   while the value is shown: share my screen, Record and a walk carry
   the `ui` part (the dialog, its fields, the collection, the focused
   row and the quest's sheet, 200-events-follow.js); presence and its
   gaze carry the address; a guided follower draws the row from its own
   document, so the panel there is blank. A film reads the screen's
   text, and skips [data-secret]. An assistant on this row, or one this
   tab follows, is named on the page first, and the person presses
   again to show it anyway. It is warned, not refused: Waymark sends
   none of them the value, and only the person knows whether one reads
   this browser itself. */
const SECRET_SHOW_MS = 30000;
let secretShown = null;   // {self, value, timer}
function secretUnshow() {
  if (secretShown) clearTimeout(secretShown.timer);
  secretShown = null;
  for (const s of document.querySelectorAll('[data-surface="secret-show"]'))
    s.replaceChildren();
}
window.addEventListener("hashchange", () => {
  if (secretShown && hereHref() !== secretShown.self) secretUnshow();
});
window.addEventListener("pagehide", secretUnshow);

/* who besides the person could see this tab: an agent or a seat on
   this row (presence, 220-boot.js), and the one this tab follows when
   they are not known to be a person */
function secretWatchers(self) {
  const me = viewerId();
  const names = [...PRESENCE.values()]
    .filter(p => p.self === self && p.principal && p.principal.id !== me &&
                 (p.principal.type || "human") !== "human")
    .map(p => presenceName(p.principal));
  if (followId) {
    const f = PRESENCE.get(followId);
    if ((f?.principal?.type || "") !== "human")
      names.push(`${followName || followId}, whom this tab follows`);
  }
  return [...new Set(names)];
}

/* what the page says when the door `verb` answered `res` with no value */
function secretFailed(verb, res, body) {
  const not = verb === "show" ? "Not shown" : "Not copied";
  const why = body?.copy_refused;
  if (why) return `Refused: ${why}`;
  if (res.ok) return `${not}: Waymark answered without a value.`;
  if (res.status === 404)
    return `Not found: Waymark has no ${verb} here for this secret. It answers that to a secret it does not know, and to a call that is not a person signed in here as themselves, in their own browser.`;
  const said = body?.detail || body?.title;
  return `${not}: Waymark answered ${res.status}${said ? `: ${said}` : ""}.`;
}

/* the value from the person-only door `verb` (copy or show) behind the
   row's own href `self`, or what the page says instead */
async function secretFetch(doc, verb) {
  const not = verb === "show" ? "Not shown" : "Not copied";
  const self = String(doc.self || "").split("?")[0];
  if (!/\/secrets\/[^/]+$/.test(self))
    return {said: `${not}: this page does not know which secret it shows.`};
  let res = null, body = null;
  try {
    res = await fetch(`${self}/${verb}`,
      {method: "POST", credentials: "same-origin", cache: "no-store",
       headers: {[verb === "show" ? "X-Waymark-Show" : "X-Waymark-Copy"]: "1"}});
    body = await res.json().catch(() => null);
  } catch (_e) {
    return {said: `${not}: the ${verb} did not reach Waymark. Try again.`};
  }
  if (res.ok && typeof body?.value === "string") return {value: body.value};
  return {said: secretFailed(verb, res, body)};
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
  const copy = async () => {
    said.textContent = "";
    let {value, said: why} = await secretFetch(doc, "copy");
    if (typeof value !== "string") { said.textContent = why; return; }
    try {
      await navigator.clipboard.writeText(value);
      said.textContent = "Copied";
    } catch (e) {
      said.textContent = "Not copied: the browser would not write to the clipboard" +
        (e?.message ? ` (${e.message}).` : ".");
    }
    value = null;
  };
  const slot = el("div", {"data-surface": "secret-show"});
  const draw = () => {
    slot.replaceChildren();
    if (!secretShown || secretShown.self !== doc.self) return;
    slot.append(
      el("pre", {class: "mono", "data-secret": "", "data-surface": "secret-show.box"},
        secretShown.value),
      el("div", {class: "actions"},
        el("button", {"data-surface": "secret-show.hide", onclick: secretUnshow}, "Hide"),
        " ", el("span", {class: "muted"},
          `It leaves this page in ${SECRET_SHOW_MS / 1000} seconds, or when you leave this row.`)));
  };
  const show = async anyway => {
    said.textContent = "";
    const watchers = secretWatchers(doc.self);
    if (watchers.length && anyway !== true) {
      slot.replaceChildren(
        el("p", {"data-surface": "secret-show.warn"},
          `An assistant can see this page: ${watchers.join(", ")}. Waymark does not send it the value, but one that reads this browser could read it.`),
        el("div", {class: "actions"},
          el("button", {"data-surface": "secret-show.anyway", onclick: () => show(true)},
            "Show it anyway")));
      return;
    }
    const got = await secretFetch(doc, "show");
    if (typeof got.value !== "string") { slot.replaceChildren(); said.textContent = got.said; return; }
    secretUnshow();
    secretShown = {self: doc.self, value: got.value,
                   timer: setTimeout(secretUnshow, SECRET_SHOW_MS)};
    draw();
  };
  box.append(el("div", {class: "actions"},
    el("button", {"data-surface": "secret-copy.copy", onclick: copy}, "Copy value"),
    " ",
    el("button", {"data-surface": "secret-show.show", onclick: show}, "Show value"),
    " ", said), slot);
  draw();
  if (d.copied_at)
    box.append(el("p", {class: "muted", "data-surface": "secret-copy.last"},
      `Last copied ${new Date(d.copied_at).toLocaleString()}.`));
  if (d.shown_at)
    box.append(el("p", {class: "muted", "data-surface": "secret-show.last"},
      `Last shown ${new Date(d.shown_at).toLocaleString()}.`));
  return box;
}
