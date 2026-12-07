(ns waymark10.ui-assembly-test
  "The assembled UI page: every fragment resolves off the classpath and
  concatenation yields ONE self-contained page — one <style>, one
  <script>, the mobile-stamp anchor intact. Serving behavior (mobile
  stamp, ?ui= overrides, no external hosts) stays covered by
  waymark10.ui-test through the real handler."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [waymark10.server.ui-assembly :as sut]))

(deftest every-fragment-is-on-the-classpath
  (doseq [f sut/fragments]
    (is (some? (io/resource f)) f)))

(deftest assembles-one-self-contained-page
  (let [page (sut/assemble)]
    (is (str/starts-with? page "<!DOCTYPE html>"))
    (is (str/ends-with? page "</html>\n"))
    (is (= 1 (count (re-seq #"<style>" page))) "exactly one <style> block")
    (is (= 1 (count (re-seq #"<script>" page))) "exactly one <script> block")
    (is (= 1 (count (re-seq #"<script id=\"theme-boot\">" page)))
        "…plus the head's theme boot, the one script outside that block")
    (is (str/includes? page "<html lang=\"en\">") "the mobile-stamp anchor")
    (is (str/includes? page "\"use strict\";"))
    (is (str/includes? page "render();"))
    (is (str/includes? page "html[data-ui=\"mobile\"]"))))

(deftest kinds-are-read-through-one-kind-source
  ;; docs/spec-peering.md R-12.1: a collection's href and a kind's schema
  ;; are read off the kind source, so a remote source lands behind it
  (let [page (sut/assemble)]
    (is (str/includes? page "function kindSource(idx, kind)"))
    (is (str/includes? page "return (kindSource(idx, kind) || {}).href || null;")
        "collectionHref reads the source, not the entry")
    (is (str/includes? page "await api(src.schemaHref)")
        "kindSchema fetches the schema href the source names")
    (is (not (str/includes? page "await api(`/api/schemas/${kind}`)"))
        "no page builds a kind's schema path itself")
    (is (str/includes? page "schemaHref: `/api/-/via/${entry.peer.name}/schemas/${bare}`")
        "the remote source reads the forwarded schema (R-5.3)")))

(deftest peers-show-in-the-nav-and-away-pages-show-no-rows
  ;; docs/spec-peering.md R-12.2, R-12.4, R-12.5
  (let [page (sut/assemble)]
    (is (str/includes? page "for (const p of peersOf(w))")
        "the drawer has one section for each peer")
    (is (str/includes? page "\"nav-peer.\" + p.name"))
    (is (str/includes? page "return view.append(awayBanner(src.peer));")
        "an away peer's page is the banner, read before any rows")
    (is (str/includes? page "\"peer-name\"")
        "a remote list names its peer beside the title")))

(deftest a-remote-row-is-its-forwarded-envelope-shown-as-text
  ;; docs/spec-peering.md R-12.3, R-12.5, R-5.5
  (let [page (sut/assemble)]
    (is (str/includes? page "const peer = remotePeer(doc);")
        "a remote row names its peer beside the title")
    (is (str/includes? page "if (ok && remotePeer(body)) hints = plainProse(hints);")
        "remote prose never reaches the markdown renderer")
    (is (str/includes? page "h[\"Waymark-Confirm\"] = consequence;")
        "a confirm door sends back the sentence its envelope shows")
    (is (str/includes? page "el(\"b\", {}, \"Confirm: \"), consequence)")
        "the dialog shows that same sentence")
    (is (str/includes? page "if (peerAwayProblem(problem)) { closeDlg(); render(); return; }")
        "a peer gone away takes the form with it")))

(deftest the-deck-renderer-registers-against-the-dispatch-seam
  ;; order matters in one flat <script>: the registry (110) must be
  ;; initialized before 133 assigns into it — const, not hoisted
  (let [page (sut/assemble)]
    (is (str/includes? page "VIEW_RENDERERS.deck"))
    (is (< (str/index-of page "const VIEW_RENDERERS = {};")
           (str/index-of page "VIEW_RENDERERS.deck"))
        "the registry is declared before the deck registers")))

(deftest the-feed-renderer-rides-the-page
  ;; the :feed collection view (waymark-h50): the fragment registers on
  ;; the dispatch seam and its snap-scroll CSS survives assembly
  (let [page (sut/assemble)]
    (is (str/includes? page "VIEW_RENDERERS.feed"))
    (is (str/includes? page "scroll-snap-type: y mandatory"))))

(deftest the-prefill-refetches-a-summary-doc
  ;; a collection row is an envelope-summary and render.clj drops
  ;; "data" from those, so an :edit {:prefill} action opened from the
  ;; grid (or a feed card) read an absent projection and built a blank
  ;; form. The dialog fetches the row's :self first when the doc it
  ;; holds carries no data.
  (let [page (sut/assemble)]
    (is (str/includes? page "!doc.data && doc.self"))
    (is (str/includes? page "prefillFromDoc(source, {properties:"))
    (is (str/includes? page "prefillFromDoc(source, input)")
        "the draft branch reads the refetched source too")))

(deftest a-list-of-refs-is-a-row-of-pickers
  ;; waymark-fp62.7.8. :kind rides the ENTRY, so a [:vector
  ;; :waymark/ref] field advertised its picker at the array level and
  ;; buildForm drew ONE select from it: the seed was a list of ids, no
  ;; option ever equalled it, and the seat's restate opened with
  ;; held_for and substitute_for empty although the prefill carried
  ;; them. The projection now carries the advertisement onto the items
  ;; and the form reads it there — one select per row, seeded from its
  ;; own id, and the collection fetched once for the whole field.
  (let [page (sut/assemble)]
    (is (str/includes? page "function refItems"))
    (is (str/includes? page "if (refItems(rawProp)) return refListWidget(name, prop, value);")
        "an array is judged by its items before the comma-separated box")
    (is (str/includes? page "if (xref(rawProp) && prop.type !== \"array\") {")
        "the single picker is for a single ref; a list goes to fieldWidget")
    (is (str/includes? page "function refListWidget"))
    (is (str/includes? page "return listWidget(name, prop, items, value, makeRow);")
        "the rows are the list widget's, the row itself is a select")
    (is (str/includes? page "async function refEntries")
        "the fetch is apart from the seating, so one field is one request")
    (is (str/includes? page "choices.then(c => seatRefSelect(select, c, current));")
        "every row waits on the one promise the field opened")
    (is (str/includes? page "function seatRefSelect"))))

(deftest home-is-the-dashboard
  ;; the feed document — and the day screen and card census that
  ;; rendered it (135-feed-screen.js, 137-day.js) — was retired
  ;; 2026-09. The empty hash lands on the dashboard, which keeps its own
  ;; address too, and the page asks no feed door whether it is mounted.
  (let [page (sut/assemble)]
    (is (str/includes? page "if (!href || href === \"dashboard\") { lawStamp(null); return renderHome(view, seq); }"))
    (doseq [word ["renderFeedScreen" "renderLanding" "/api/-/feed"]]
      (is (not (str/includes? page word))
          (str "the retired feed screen left " word " behind")))))

(deftest the-dashboard-renderer-rides-the-page
  ;; the dashboard screen (waymark-ggw): render() forks by kind to
  ;; renderDashboard (function declarations hoist across the one flat
  ;; <script>, so fragment order does not gate the call), and the slot
  ;; grid CSS survives assembly in both stylesheets
  (let [page (sut/assemble)]
    (is (str/includes? page "async function renderDashboard"))
    (is (str/includes? page "renderDashboard(view, body)")
        "the dispatch seam calls it")
    (is (str/includes? page ".slot-grid"))
    (is (str/includes? page "html[data-ui=\"mobile\"] .slot-grid"))))

(deftest a-dashboard-with-columns-draws-that-many-tracks
  ;; a dashboard's :columns (1..6) reaches the grid as --slot-cols, and
  ;; the stylesheet turns it into that many equal tracks: columns 2 is
  ;; repeat(2, minmax(0, 1fr)). No columns, no class: the default grid
  (let [page (sut/assemble)]
    (is (str/includes? page "const cols = Number(data.columns);"))
    (is (str/includes? page "grid.classList.add(\"slot-grid-cols\");"))
    (is (str/includes? page "grid.style.setProperty(\"--slot-cols\", String(cols));"))
    (is (str/includes? page "grid-template-columns: repeat(var(--slot-cols), minmax(0, 1fr));"))
    (is (str/includes? page ".slot-grid.slot-grid-cols { grid-template-columns: 1fr; }")
        "a narrow screen still collapses to one column")
    (is (str/includes? page "grid-template-columns: repeat(auto-fill, minmax(260px, 1fr));")
        "the default grid is unchanged")))

(deftest a-measured-panel-rides-the-page
  ;; dashboard measures 3/3: a slot with a :measure forks to
  ;; fillMeasurePanel (its /-/measure read: value, previous, one SVG
  ;; path over the buckets); a list slot keeps the rows fetch
  (let [page (sut/assemble)]
    (is (str/includes? page "if (f.measure) return fillMeasurePanel(")
        "the fork sits in fillSlotPanel")
    (is (str/includes? page "/-/measure`"))
    (is (str/includes? page "dashNumber(m.value)"))
    (is (str/includes? page "previous ${dashNumber(m.previous)}"))
    (is (= 1 (count (re-seq #"createElementNS\(ns, \"path\"\)" page)))
        "one path element: the one series")
    (is (str/includes? page "fetchParams[\"page[size]\"] = \"5\"")
        "a list slot still fetches its top rows")
    (is (str/includes? page ".slot-spark-line"))))

(deftest a-remote-tile-rides-the-page
  ;; peering piece 10: the grid reads /-/tiles once; a slot whose tile
  ;; is not `local` draws from it (away with seen_at, a refusal's
  ;; problems), and a local one still reads its collection
  (let [page (sut/assemble)]
    (is (str/includes? page "/-/tiles`"))
    (is (str/includes? page "const tilesP = dashTiles(doc.self);"))
    (is (str/includes? page "return fillRemotePanel(panel, tile, openHref, problem);")
        "the remote fork sits in fillSlotPanel")
    (is (str/includes? page "tile.seen_at"))
    (is (str/includes? page "tile.problems.map("))))

;; ── addresses and hands in a field cell (waymark-tx8n) ────────────
;; Fields that hold a row's address rendered as dead strings: "What is
;; it about" on a hypothesis screen listed /api/people/01H… and left
;; the reader to retype it. The rule lands in the GENERIC field
;; renderer, so it is asserted the way this page's other generic
;; affordances are — the seam, the source of its vocabulary, and the
;; one line no application name may cross.

(defn- js-regex
  "A regex LITERAL out of the assembled page, compiled as a Java
  pattern. The two dialects agree on everything these literals use,
  so the rule the browser applies is the rule this test exercises —
  string assertions alone would prove the code is present and nothing
  about what it matches."
  [page nm]
  (let [src (second (re-find (re-pattern (str "const " nm " = /(.*)/;")) page))]
    (is (some? src) (str nm " is a regex literal"))
    (re-pattern src)))

(deftest an-address-is-the-whole-value-or-it-is-not-an-address
  ;; the anchoring IS the design: a field value that IS an address is a
  ;; reference spelled longhand and becomes a link; an address sitting
  ;; inside a sentence is prose, and a page that linkified substrings
  ;; would be inventing an affordance out of somebody's words.
  (let [re (js-regex (sut/assemble) "WM_ADDRESS")]
    (doseq [addr ["/api/people/01HZQ7Y7F2R3W4V5X6Y7Z8A9B0"
                  "/api/insights/01HZQ7Y7F2R3W4V5X6Y7Z8A9B0"
                  "/api/approval_requests/01HZQ7Y7F2R3W4V5X6Y7Z8A9B0"
                  "/api/members/sous"]]      ; an id need not be a uuid
      (is (re-find re addr) addr))
    (doseq [not-an-address
            ["the row at /api/people/01HZQ7Y7F2R3W4V5X6Y7Z8A9B0 is the one"
             "/api/people"                    ; a collection, not a row
             "/api/people/01HZQ7Y7F2R3W4V5X6Y7Z8A9B0/atoms"
             "/api/people/01HZQ7Y7F2R3W4V5X6Y7Z8A9B0?depth=summary"
             "/API/People/01HZQ"
             "https://elsewhere.example/api/people/01HZQ"
             ""]]
      (is (not (re-find re not-an-address)) not-an-address))))

(deftest the-plural-set-is-the-engines-own-registry
  ;; which plurals are linkable is a question only the running engine
  ;; can answer, and it already answers it: well-known's resources. A
  ;; list kept on this page would be a second registry to drift.
  (let [page (sut/assemble)]
    (is (str/includes? page "function kindAtHref"))
    (is (str/includes? page "(idx || {}).resources")
        "the plurals come off the discovery document")
    (is (str/includes? page "kindAtHref(idx, \"/api/\" + m[1])")
        "an address resolves through that registry, never a literal")
    (is (str/includes? page "resourceRef(warm.kind, warm.id)")
        "…and renders through the same ref cell every other link uses")
    (doseq [word ["people" "hypothes" "observed_by" "offer_href"]]
      (is (not (str/includes? page word))
          (str "the generic page never learns an application's plural or"
               " field — found " word)))))

(deftest a-kinds-plural-reads-as-english
  ;; the page cannot run here, so the rule is read off its own regex
  ;; literals and applied in pluralWord's order
  (let [page (sut/assemble)
        es (js-regex page "PLURAL_ES")
        as-is (js-regex page "PLURAL_AS_IS")
        ies (js-regex page "PLURAL_IES")
        plural (fn [w] (cond (re-find es w) (str w "es")
                             (re-find as-is w) w
                             (re-find ies w) (str (subs w 0 (dec (count w))) "ies")
                             :else (str w "s")))]
    (is (= ["studies" "batches" "classes" "days" "invoices" "studies" "boxes"]
           (map plural ["study" "batch" "class" "day" "invoice" "studies" "box"])))
    (is (str/includes? page "collectionHref(wellKnownNow, k)")
        "a declared plural is read off the kind's collection href")
    (is (str/includes? page "m[1] !== k + \"s\" ? m[1] : pluralWord(k)")
        "…unless it is the engine's default, which English rules replace")
    (is (not (str/includes? page "title(kind) + \"s\""))
        "no kind's name is pluralised by appending an s"))
  (is (not (str/includes? (slurp (io/resource "waymark10/ui_lite.html")) "title(kind) + \"s\""))
      "the lite page pluralises the same way"))

(deftest prose-keeps-its-words
  ;; the address branch sits AFTER the prose branch in valueCell: a
  ;; field declared prose is a person's words and stays their words,
  ;; whatever shape they happen to take.
  (let [page (sut/assemble)]
    (is (< (str/index-of page "(xd || {}).widget === \"prose\"")
           (str/index-of page "if (isAddress(v)) return addressCell(v);"))
        "prose is answered first")
    (is (str/includes? page "xd.widget !== \"prose\"")
        "…and a prose field is never mistaken for a principal token either")))

(deftest a-hand-is-asked-about-never-assumed
  ;; `observed_by` and kin hold a principal id, and a member's id IS
  ;; the principal id — so the roster can be asked. The name pattern
  ;; only picks WHO to ask about; the engine's answer is what makes the
  ;; link, so a `_by` field holding a word nobody enrolled stays text.
  (let [page (sut/assemble)]
    (is (str/includes? page "function principalField"))
    (is (str/includes? page "/_by$/.test(String(f))"))
    (is (str/includes? page "rowSummary(\"member\", id)")
        "the roster is read through the ordinary summary ride — no new route")
    (is (str/includes? page "memberSeen[id] || (memberSeen[id] = ")
        "one fetch per distinct principal, not one per row")
    (is (str/includes? page "if (!s) return;")
        "no member row, no link — the text stands")
    (is (< (str/index-of page "if (ref && value && !Array.isArray(value))")
           (str/index-of page "if (principalField(field)"))
        "a DECLARED x-ref always wins over the name pattern")
    (is (str/includes? page "!isAddress(value) && PRINCIPAL_TOKEN.test(value)")
        "…and so does an address: a field named for a hand may still hold a row")))

;; ── the theme (waymark-88k) ───────────────────────────────────────
;; One palette, restated: the light tokens on :root, the dark ones
;; under prefers-color-scheme AND under an explicit data-theme, and a
;; head script that stamps the stored choice before the first paint.

(defn- stylesheet
  "The page's one <style> block — the three CSS fragments as served."
  [page]
  (second (re-find #"(?s)<style>(.*?)</style>" page)))

(defn- block
  "The declarations of the rule opening at `selector`, as a set of
  \"prop: value\" strings — no nesting inside a token block, so the
  first } after the selector closes it, and indentation is flattened
  so a rule nested in a media query compares to a top-level one."
  [css selector]
  (let [start (+ (str/index-of css selector) (count selector))
        body  (subs css start (+ start (str/index-of (subs css start) "}")))]
    (->> (str/split body #";")
         (map #(str/replace (str/trim %) #"\s+" " "))
         (remove str/blank?)
         set)))

(deftest the-page-dresses-for-light-and-dark
  ;; the whole switch, end to end: the meta that lets native chrome
  ;; follow, the before-first-paint stamp, both dark blocks, and the
  ;; three-seat control in the shell
  (let [page (sut/assemble)]
    (is (str/includes? page "<meta name=\"color-scheme\" content=\"light dark\">")
        "native controls and scrollbars follow the page")
    (is (< (str/index-of page "<script id=\"theme-boot\">")
           (str/index-of page "<style>"))
        "the stamp lands before the stylesheet — no flash of the other theme")
    (is (str/includes? page "localStorage.getItem(\"waymark.theme\")")
        "one storage key, shared with ui_lite.html")
    (is (str/includes? page "@media (prefers-color-scheme: dark)")
        "the system's preference applies with nothing stored")
    (is (str/includes? page ":root:not([data-theme=\"light\"])")
        "an explicit light beats a dark system")
    (is (str/includes? page ":root[data-theme=\"dark\"]")
        "an explicit dark beats a light system")
    (is (str/includes? page "id=\"themepick\"") "the shell carries the control")
    (doseq [seat ["system" "light" "dark"]]
      (is (str/includes? page (str "data-theme-choice=\"" seat "\"")) seat))
    (is (str/includes? page "localStorage.removeItem(\"waymark.theme\")")
        "\"system\" is the absence of a stored word, not a third colour")))

(deftest the-two-dark-blocks-say-the-same-thing
  ;; CSS cannot share one body across a media boundary, so the dark
  ;; palette is written twice — once for the system's preference, once
  ;; for the explicit choice. A drifted copy is a theme that changes
  ;; when you toggle it away and back, so the two are compared here
  ;; rather than trusted to a reviewer's eye.
  (let [css (stylesheet (sut/assemble))]
    (is (= (block css ":root:not([data-theme=\"light\"]) {")
           (block css ":root[data-theme=\"dark\"] {")))))

(deftest no-colour-escapes-the-palette
  ;; every colour the page paints is named in the token blocks and
  ;; read back through var(): a literal anywhere else is a spot that
  ;; would keep its light value under a dark theme. The three blocks
  ;; are contiguous (light :root, the media block, the explicit one),
  ;; so cutting from the first to the close of the last leaves exactly
  ;; the stylesheet that must be token-only.
  (let [css     (stylesheet (sut/assemble))
        dark    (str/index-of css ":root[data-theme=\"dark\"] {")
        close   (+ dark (str/index-of (subs css dark) "}") 1)
        outside (str (subs css 0 (str/index-of css ":root {"))
                     (subs css close))]
    ;; a hex colour is a VALUE, so it ends the declaration or an
    ;; argument list — which is what keeps #feed and friends out
    (is (empty? (re-seq #"#[0-9a-fA-F]{3,8}[;,)]" outside))
        "no literal hex outside the palette")
    (is (empty? (re-seq #"\b(rgba?|hsla?)\(" outside))
        "no literal rgb()/hsl() outside the palette")))

(deftest a-nested-map-is-a-form-within-the-form
  ;; waymark-au42. A decision's launch is a :map of four labelled
  ;; fields, and the projection carries every label to the wire; the
  ;; generic form used to hand the person a textarea reading "JSON
  ;; object" regardless. A nested map with declared properties renders
  ;; as a sub-form of its own widgets, named parent.child, and the
  ;; collector folds them back into one object. The JSON box survives
  ;; only for an object the schema left property-less.
  (let [page (sut/assemble)]
    (is (str/includes? page "function subformWidget"))
    (is (str/includes? page "return subformWidget(name, prop, value);"))
    (is (str/includes? page "placeholder: xd[\"spelled-by-hand\"] || \"JSON object\"")
        "the property-less object keeps its box, wearing the declaration's reason when it has one")
    (is (str/includes? page "function parsePath")
        "a widget's name is a path of keys and indices (waymark-ylat)")
    (is (str/includes? page "setAt(values, segs, v);")
        "each leaf lands at its path, typed by walking the schema")
    (is (str/includes? page ".subform {") "its own CSS survives assembly")
    ;; waymark-jtd7: a list of maps is rows of the item's sub-form —
    ;; recipes and all since waymark-fp62.7.9, pinned below
    (is (str/includes? page "function listWidget"))
    (is (str/includes? page "return listWidget(name, prop, itemSchema, value);"))
    (is (str/includes? page "return compact(values);")
        "a blank row is a hole the compaction closes")
    ;; waymark-x0aw: a field that belongs to one of a sibling's choices
    ;; shows only under it, at the top level and inside a sub-form; a
    ;; hidden field keeps its typed values and is not collected
    (is (str/includes? page "function wireWhen"))
    (is (str/includes? page "\"data-when\": w ? w.sib : null,"))
    (is (str/includes? page "if (node.closest(\".field.off\")) continue;")
        "the other branch's field is never sent")
    (is (str/includes? page ".subform.list .listrow {") "the rows' CSS survives assembly")))

(deftest a-row-of-a-list-hosts-its-own-chips
  ;; waymark-fp62.7.9. A list of maps whose item fields carry an
  ;; x-options recipe fell past the rows to a JSON textarea with a row
  ;; of chips beside it, so the seat's scope, its substitute_drop and
  ;; its wake_on (a field since retired) asked a person for JSON — the
  ;; three declarations
  ;; answered the spelled-by-hand policy with a sentence that waived
  ;; it. A row IS a sub-form: its fields are each other's siblings, and
  ;; the hole lookup answers {kind} from the row it was typed in
  ;; (waymark-z8u4). So the rows host the chips, the clause that kept
  ;; the box is gone, and the textarea's own chip machinery retires
  ;; with it.
  (let [page (sut/assemble)]
    (is (str/includes?
         page
         "if (itemSchema.properties && Object.keys(itemSchema.properties).length)")
        "a list of maps is rows whether or not an item field carries a recipe")
    (is (not (str/includes? page "itemOptionFields"))
        "the box those chips stood beside is gone, and so are they")
    (is (not (str/includes? page "attachItemOptions")))
    (is (str/includes? page "markOptions(widget, subRaw);")
        "a row's sub-field carries its recipe the way any sub-field does")
    (is (str/includes? page "if (root) wireOptions(root, row);")
        "a row landing in a form already standing is wired as it lands")
    (is (str/includes? page "wireOptions(form, form);")
        "and the rows a form opens with are wired by the form's own walk")
    (is (str/includes? page
                       "if (lastSeg(n.getAttribute(\"name\")) === hole) return n;")
        "a row's {kind} is answered inside the row, by the last path segment")))

(deftest the-undo-stack-rides-the-page-and-names-no-kind
  ;; waymark-qmo6, docs/spec-undo.md. The stack holds the last few taps
  ;; this page made and offers each row's own way-back door — and the
  ;; whole of its design is that it holds NO OPINION about the law: no
  ;; window, no door name, no kind. It reads the inverse edge off the
  ;; envelope (`effect.to` equal to the state we just left) and asks
  ;; the engine, entry by entry, whether that door is still among the
  ;; row's `actions`. A number here would be a second copy of the
  ;; window, wrong the first time the household changed it.
  (let [page (sut/assemble)]
    (is (str/includes? page "function recordUndoable"))
    (is (str/includes? page "function undoDoorFor"))
    (is (str/includes? page "a.effect?.to === backTo")
        "the inverse door is read off the envelope, never declared here")
    (is (str/includes? page "#undostack {") "its own CSS survives assembly")
    ;; waymark-q1an: Element.append takes nodes as separate arguments —
    ;; handed the array itself it renders "[object HTMLDivElement]",
    ;; which is what the stack showed from the day it shipped until the
    ;; owner's first reversible tap on a phone. The entries are spread.
    (is (str/includes? page "box.append(...undoStack.map(undoItemNode));")
        "the entries reach the DOM one by one, not as an array's toString")
    (is (not (str/includes? page "box.append(undoStack.map(undoItemNode));")))
    (is (str/includes? page "id=\"undostack\"") "and its slot in the shell")
    (is (str/includes? page "html[data-ui=\"mobile\"] #undostack")
        "a fixed panel clears the tab bar on a phone")
    ;; the call sites still funnel through the one function, so the
    ;; card surface and the deck's swipe get the stack without either
    ;; knowing it exists (the feed's chips and the day's Go were two
    ;; more until the feed screen was retired, 2026-09). The deck has
    ;; two: the bare swipe, and the swipe whose countdown ran out.
    (is (= 5 (count (re-seq #"maybeUndoToast\(" page)))
        "one definition and the four taps that reach it (the fourth: Connect)")
    ;; A REFUSAL IS NEWS AND AN EXPIRY IS NOT: an entry the person
    ;; never touched leaves when its door does; one they tapped and the
    ;; house refused keeps its place and shows the wall's own sentence
    (is (str/includes? page "item.problem = res.body || {};"))
    (is (str/includes? page "if (item.problem) node.append(problemBox(item.problem));"))
    ;; …and the page learns neither the kind this was built for nor the
    ;; doors it declares nor the number the window is. (These three are
    ;; the ones only an undo could have dragged in.)
    (doseq [word ["hypothes" "unretire" "fifteen"]]
      (is (not (str/includes? page word))
          (str "the generic page must not learn " word)))))

(deftest a-recipe-reaches-a-sibling-inside-a-sub-form
  ;; waymark-z8u4: a decision's launch.from carries an :x-options
  ;; recipe whose {subject} hole names a field one level UP. A hole is
  ;; resolved by the bare name at the top of the form first, then among
  ;; the sub-form's own siblings by the last segment of their path
  ;; (scope[2].kind answers {kind} from its own row — the list-of-maps
  ;; limit, lifted by the same lookup); an address filling a hole is
  ;; the path it is, never escaped, because the :places recipe's href
  ;; IS the row with /-/places behind it. A sub-field's recipe waits
  ;; for the whole form like a top-level one, and the chips follow the
  ;; hole when the subject is retyped. The page learns no application
  ;; word for any of it.
  (let [page (sut/assemble)]
    (is (str/includes? page "function holeNode"))
    (is (str/includes? page "const top = form.querySelector('[name=\"' + hole + '\"]');")
        "the bare name at the top of the form first")
    (is (str/includes? page "const box = input.closest(\"[data-subform]\");")
        "then the sub-form's own siblings")
    (is (str/includes? page "if (lastSeg(n.getAttribute(\"name\")) === hole) return n;")
        "…by the last segment of their path")
    (is (str/includes? page "return encode && !isAddress(v) ? encodeURIComponent(v) : String(v);")
        "an address fills a hole as the path it is")
    (is (str/includes? page "function markOptions"))
    (is (str/includes? page "function wireOptions"))
    (is (str/includes? page "markOptions(widget, subRaw);")
        "a sub-field's recipe waits for the whole form")
    (is (str/includes? page "wireOptions(form, form);")
        "…and one walk wires the finished form")
    (is (str/includes? page "if (root) wireOptions(root, row);")
        "a list row landing later is wired as it lands")
    (is (str/includes? page "const form = el(\"div\", {\"data-form\": \"\"});")
        "the root a hole resolves against")
    (is (str/includes? page "const sib = holeNode(form, input, f);")
        "the chips follow the hole")
    (is (str/includes? page "optionTokens(xo, holeValues(form, input, xo))"))
    (is (not (str/includes? page "pendingOptions")))
    (is (not (str/includes? page "flickr"))
        "the generic page never learns whose chapters these are")))

(deftest the-jump-box-answers-to-typing
  ;; waymark-sv9v. The ⋯ menu is a list to scan; past a couple of dozen
  ;; kinds a deployable is faster to type at. ⌘K (ctrl-K off a Mac)
  ;; opens one filter over the destinations the nav ALREADY builds from
  ;; well-known — so a grant that admits nothing extra offers nothing
  ;; extra here, and the page still learns no kind of its own.
  (let [page (sut/assemble)]
    (is (str/includes? page "id=\"jump\"") "the shell carries the box")
    (is (str/includes? page "placeholder=\"jump to a kind…\""))
    (is (str/includes? page "aria-controls=\"jumplist\"")
        "the input owns the list it filters")
    (is (str/includes? page "try { w = await wellKnown(); } catch { return []; }")
        "the targets come off discovery, never a list kept here")
    (is (str/includes? page "if ((ev.metaKey || ev.ctrlKey) && !ev.altKey")
        "either modifier opens it; the hint names the reader's own")
    (is (str/includes? page "jumpIsOpen() ? jumpClose() : jumpOpen();\n  }\n}, true);")
        "caught on the way DOWN: the deck and the feed view hold keys of their own")
    (is (str/includes? page "function jumpFuzzy")
        "every letter in order, anywhere in the label")
    (is (str/includes? page "score += at === last + 1 ? 0 : (at === 0 ? 1 : 4 + Math.min(at - from, 9));")
        "a run that continues is free, a hit at the start is cheapest")
    (is (str/includes? page "if (t.href) go(t.href);")
        "⏎ goes to the address the wire advertised")
    (is (str/includes? page "if (jumpReturn && jumpReturn.isConnected) jumpReturn.focus();")
        "esc gives the focus back where it came from")
    (is (str/includes? page "\"data-nav\": \"jump\"")
        "a phone has no ⌘K, so the ⋯ menu opens the same box")
    (is (< (str/index-of page "const JUMPKEY")
           (str/last-index-of page "render();"))
        "wired before boot paints: the ⋯ menu reads JUMPKEY as it builds")
    ;; the box is a filter over the wire's kinds, not a menu of its own
    (doseq [word ["\"Recipes\"" "\"Chores\"" "\"Queues\""]]
      (is (not (str/includes? page word))
          (str "the generic page must not learn " word)))))

(deftest the-jump-box-is-capped-and-scrolls
  ;; a filter that lists everything is a list that must not run off the
  ;; screen — the same lesson the ⋯ menu learned (waymark-t3tx)
  (let [css (stylesheet (sut/assemble))]
    (is (contains? (block css ".jump {") "max-height: 72dvh"))
    (is (contains? (block css ".jump-list {") "overflow-y: auto"))
    (is (contains? (block css ".jump-list {") "overscroll-behavior: contain")
        "scrolling the list never drags the page behind it")
    (is (contains? (block css ".nav-menu {") "overflow-y: auto")
        "…and the menu it grew out of stays capped too")))

(deftest refs-the-value-names-label-like-a-kind-ref
  ;; 8ca09ba7. The page is not executed here, so this pins the seams:
  ;; each x-ref form reaches the live-summary path a :kind ref takes,
  ;; and a read that fails leaves the bare value
  (let [page (sut/assemble)]
    (testing "principal: member:/seat: or a bare member id"
      (is (str/includes? page "/^(member|seat):"))
      (is (str/includes? page "if (ref.principal) return principalRef(value);")))
    (testing "typed address: a served kind, a pull request, else text"
      (is (str/includes? page "if (ref.address) return typedAddressCell(value);"))
      (is (str/includes? page "\"/pull/\""))
      (is (str/includes? page "collectionHref(wellKnownNow, m[1])")))
    (testing "kind-from: the sibling's value is the kind"
      (is (str/includes? page "row[ref[\"kind-from\"]]"))
      (is (str/includes? page "fieldCell(schema, k, v, obj)")))
    (testing "nested maps label their own entries' refs"
      (is (str/includes? page "return kvTable(value, inner);"))
      (is (str/includes? page "fieldCell(schema, c, r[c], r)")))
    (testing "a target the reader cannot read stays the bare value"
      (is (str/includes? page "if (s) span.replaceWith(resourceRef(kind, id, s));")))))

(deftest a-refusal-with-remedies-offers-accept-as-quest
  ;; 063c43b4 (docs/spec-quests.md). The page is not executed here, so
  ;; this pins the seams: the offer is made beside the remedy chips and
  ;; under a refusal's own box, never without a remedy, only when the
  ;; quests collection affords create, and the click creates the quest
  ;; from this row, this door and the form, then pins it
  (let [page (sut/assemble)]
    (testing "a refused door with remedies shows the button"
      (is (= 2 (count (re-seq #"questOffer\(w\.remedies\)" page)))
          "beside the chips of a rehearsal's warning and of a warned submit")
      (is (str/includes? page "const offer = questOffer((problem || {}).remedies);")
          "and under a refusal's own box")
      (is (str/includes? page "\"Accept as quest\"")))
    (testing "a refusal without remedies does not"
      (is (str/includes? page "if (!remedies || !remedies.length || bulkIds) return null;")))
    (testing "the grant decides: the create door is read off the collection"
      (is (str/includes? page "const col = collectionHref(w, \"quest\");"))
      (is (str/includes? page "const create = res.ok && ((res.body || {}).actions || {}).create;"))
      (is (str/includes? page "if (!create) return;")))
    (testing "clicking creates a quest whose goal is the door and its input"
      (is (str/includes? page "const goal = {self: doc.self.split(\"?\")[0], action: name};"))
      (is (str/includes? page "if (Object.keys(values).length) goal.input = values;"))
      (is (str/includes? page "body: JSON.stringify(goal), headers: h});")))
    (testing "then pins it, and a refusal of either is shown in the dialog"
      (is (str/includes? page "const pinned = await invokeBare(pin, quest);"))
      (is (str/includes? page "if (!made.ok) { showErrors(made.body); return; }"))
      (is (str/includes? page "if (!pinned.ok) { showErrors(pinned.body); return; }")))
    (testing "a refusal of the quest's own create or pin offers no second quest"
      (is (str/includes? page "if (questAccepting) return null;"))
      (is (str/includes? page "finally { questAccepting = false; }")))
    (testing "the click shows the tracker, in place of the toast"
      (is (re-find #"closeDlg\(\);\s+await refreshQuest\(\);" page))
      (is (not (str/includes? page "Quest accepted and pinned"))))))

(deftest a-shut-door-with-remedies-is-a-tap-from-a-quest
  ;; 525f4038 (docs/spec-quests.md). The page is not executed here, so
  ;; this pins the seams: a refused action with remedies is drawn as a
  ;; reachable button and one without stays disabled, the tap creates
  ;; and pins a quest with no input, the reason line describes the
  ;; button, and a replay presses it for the quest's create
  (let [page (sut/assemble)]
    (testing "only a door on one row that names a remedy is reachable"
      (is (str/includes? page "return !!(entry.remedies || []).length && !!doc.self &&"))
      (is (str/includes? page "if (!questReach(entry, doc))")))
    (testing "it is aria-disabled, not disabled, and flagged"
      (is (str/includes? page "\"aria-disabled\": \"true\", \"data-quest-door\": name,"))
      (is (str/includes? page "\" ⚑\"")))
    (testing "every bar draws its shut doors through it"
      (is (= 3 (count (re-seq #"bar\.append\(shutDoor\(name, entry, " page)))))
    (testing "the tap makes the quest from the row and the door, with no input, and pins it"
      (is (str/includes? page "btn.addEventListener(\"click\", () => questFromDoor(btn, name, doc));"))
      (is (str/includes? page "if (!pinned.ok) { refused(pinned.body); return; }"))
      (is (str/includes? page "if (replay || btn.hasAttribute(\"data-quest-busy\")) return;")
          "and a replay writes nothing"))
    (testing "the reason line describes the button and says what a tap does"
      (is (str/includes? page "btn.setAttribute(\"aria-describedby\", line.id);"))
      (is (str/includes? page "\" Not yet. Tap to see the quest.\"")))
    (testing "it is dashed, and 44px tall under a thumb"
      (is (str/includes? page "border: 1px dashed var(--verdigris);"))
      (is (str/includes? page "#questbar button, .questoffer button, button.notyet {")))
    (testing "a replay presses it for the quest's create, and walks to no quest row"
      (is (str/includes? page "return replayNotice(replay, f) ? null : replayQuestDoor(replay, f);"))
      (is (str/includes? page "if (f.type === \"transition\" && !replayNotice(r, f) && replayGestureTarget(f)) return null;")))))

(deftest a-row-folds-the-doors-that-are-not-everyday-ones
  ;; f66dd175, cf624ed4. The page is not executed here, so this pins the
  ;; seams: the marks are read from the row's own entries, open and shut,
  ;; a row with none keeps its bar, a lit door is never folded, and an
  ;; everyday door or the pinned quest's door stays in the bar while it
  ;; is shut
  (let [page (sut/assemble)]
    (testing "the marks are the row's, and a row with none is unchanged"
      (is (str/includes? page "return Object.entries({...(doc.actions || {}), ...(doc.unavailable || {})})"))
      (is (str/includes? page ".filter(([, entry]) => (entry.display || {}).everyday)"))
      (is (str/includes? page "const every = everydayDoors(doc);"))
      (is (not (str/includes? page "{}).everyday || [];")))
      (is (str/includes? page "if (!every.length) return null;"))
      (is (str/includes? page "else if (notes) panel.append(notes);")))
    (testing "only a shut door folds, and not an everyday one or the quest's"
      (is (str/includes? page "[...bar.querySelectorAll(\"button.blocked[data-surface]\")]"))
      (is (str/includes? page "return !every.includes(name) && !pinned.has(name);"))
      (is (str/includes? page "if (d.self === self && d.action) out.add(d.action);"))
      (is (str/includes? page "if (head && head.self === self && head.door) out.add(head.door);")))
    (testing "the rest and the reasons are under one closed line, with their names"
      (is (str/includes? page "`More doors (${rest.length})`),"))
      (is (str/includes? page "el(\"div\", {class: \"actions\"}, rest), notes);"))
      (is (str/includes? page "el(\"summary\", {class: \"muted\", \"data-surface\": \"doors-more\"},"))
      (is (not (str/includes? page "el(\"details\", {class: \"moredoors\", open"))))
    (testing "the row page draws the bar, and then folds it"
      (is (str/includes? page "const more = foldDoors(bar, notes, doc);")))
    (testing "the dashboard's and the surface's bars fold as the row page's does"
      (is (str/includes? page "const dashMore = foldDoors(bar, notes, doc);"))
      (is (str/includes? page "const anchorMore = foldDoors(bar, notes, anchor);")))
    (testing "the three bars put their doors, open and shut, in one order"
      (is (= 3 (count (re-seq #"\(\w+\.actions \|\| \{\}\)\.sort\(doorOrder\)" page))))
      (is (= 3 (count (re-seq #"\)\.sort\(doorOrder\)\)\n +bar\.append\(shutDoor\(" page)))))))

(deftest a-replay-and-a-late-quest-reach-a-folded-door
  ;; 44b59909. The page is not executed here, so this pins the seams: a
  ;; replay opens the line before it points at a folded door, and the
  ;; tracker's draw moves the quest's door from the fold into the bar
  (let [page (sut/assemble)]
    (testing "a replay opens 'More doors' for a door that is not drawn"
      (is (str/includes? page "const more = node && node.closest(\"details.moredoors:not([open])\");"))
      (is (str/includes? page "if (more) more.open = true;"))
      (is (str/includes? page "all.map(unfoldDoor).find(seen) || null;")))
    (testing "the tracker's draw lifts the quest's door, live and in a replay"
      (is (str/includes? page "return questDoors(b.getAttribute(\"data-row\") || \"\").has(name);"))
      (is (str/includes? page "bar.append(...lifted);"))
      (is (str/includes? page "if (left) more.querySelector(\"summary\").textContent = `More doors (${left})`;"))
      (is (= 2 (count (re-seq #"\n  +liftQuestDoors\(\);" page)))))))

(deftest a-door-the-quest-lets-go-returns-to-the-fold
  ;; f82b5683. The page is not executed here, so this pins the seams: the
  ;; bar keeps the kind's marks, the tracker's draw sinks a shut door the
  ;; quest no longer names and that is not an everyday one, and the line
  ;; is drawn again and counts what it holds
  (let [page (sut/assemble)]
    (testing "the bar keeps the marks the fold read"
      (is (str/includes? page "bar.setAttribute(\"data-everyday\", every.join(\" \"));"))
      (is (str/includes? page "document.querySelectorAll(\"#view .actions[data-everyday]\")")))
    (testing "the tracker's draw sinks what the quest let go"
      (is (str/includes? page "\n  sinkQuestDoors();\n}"))
      (is (str/includes? page "!questDoors(b.getAttribute(\"data-row\") || \"\").has(name);"))
      (is (str/includes? page "box.append(...sunk);")))
    (testing "the line comes back with the reasons, and counts the doors"
      (is (str/includes? page "if (notes) more.append(notes);"))
      (is (str/includes? page "more.querySelector(\"summary\").textContent = `More doors (${n})`;")))))

(deftest the-lite-dialog-shows-no-machinery
  ;; ui_lite.html is one file, not assembled, and the bench check skips
  ;; it: the four internal strings ticket 78effb3b took out of its
  ;; action dialog stay out only while this reads the file
  (let [lite (slurp (io/resource "waymark10/ui_lite.html"))]
    (doseq [s ["fenced (If-Match)" "idempotency-key attached"
               "saved on blur" "server: "]]
      (is (not (str/includes? lite s)) s))))
