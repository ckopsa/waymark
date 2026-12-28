(ns waymark10.server.routes.ui
  "The generic UI's routes: the root, its back-compat spelling, and
  the lite page.

  A module's route set, mounted through waymark10.modules — the
  router knows this namespace by nothing but the vector it answers
  with. THE ROOT LIVES HERE, and that is a deliberate reading of the
  core line: `/` is not an address core has anything to say at; it is
  the UI asset's canonical URL and nothing else. An engine assembled
  without the generic UI has no page to serve there, and a 404 is the
  honest answer — the same answer this module already gives when the
  asset is off the classpath."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [waymark10.markdown :as markdown]
            [waymark10.server.problems :as p]
            [waymark10.server.router :as router]
            [waymark10.server.ui-assembly :as ui-assembly]
            [waymark10.types :as t])
  (:import (java.nio.charset StandardCharsets)))

(set! *warn-on-reflection* true)

(defn- mobile-ua?
  "A phone-shaped User-Agent. `Mobi` is the token every mobile
  browser ships (Android Chrome, iOS Safari, Firefox Mobile);
  iPad/Android keep tablets in the net."
  [req]
  (boolean (re-find #"(?i)mobi|android|iphone|ipad"
                    (get-in req [:headers "user-agent"] ""))))

(defn- ui-page
  "GET / and /api/-/ui (and /api/-/ui-lite): the envelope-driven
  generic UI — the root is its canonical address; /api/-/ui stays
  as the back-compat spelling existing deep links (source_ui_href,
  bookmarks) already carry. One self-contained page (vanilla JS, no
  external hosts) that renders whatever the wire declares: kinds
  from well-known,
  collections from the query grammar, envelopes as forms. A static
  asset, served to anyone — a scoped request's DATA stays projected
  by the API it drives. The full client (the waymark9 generic UI,
  ported to wire 10) assembles from resources/waymark10/ui/;
  ui_lite.html preserves the original phase-10 page.

  A mobile User-Agent gets the SAME page stamped <html data-ui=
  \"mobile\"> — one client, two shells; the page's own CSS/JS key the
  mobile chrome (bottom tab nav, card rows, sheet dialogs) off the
  stamp. ?ui=mobile|desktop overrides the sniff, and the page's ⋯
  menu links the switch.

  Takes the page as a STRING (or nil → 404) — the full client arrives
  pre-assembled from fragments by ui-assembly/assemble; ui_lite.html
  is still slurped whole at the call site."
  [_eng page]
  (let [mobile (some-> page
                       (str/replace-first
                        "<html lang=\"en\">"
                        "<html lang=\"en\" data-ui=\"mobile\">"))]
    (fn [req]
      (if page
        {:status 200
         :headers {"Content-Type" "text/html; charset=utf-8"}
         :body (if (case (get (router/query-params req) "ui")
                     "mobile"  true
                     "desktop" false
                     (mobile-ua? req))
                 mobile
                 page)}
        (throw (p/problem :not-found 404 "Not found"
                          {:detail "The UI asset is not on the classpath."}))))))

(def render-max-texts
  "The most texts one render call carries."
  50)

(def render-max-bytes
  "The most UTF-8 bytes, all texts together, one render call carries."
  (* 200 1024))

(defn- utf8-length [^String s]
  (alength (.getBytes s StandardCharsets/UTF_8)))

(defn- render-markdown
  "POST /api/-/render/markdown {texts: [string …]} → {html: [string …]}
  in the same order: the prose fields' markdown as safe HTML
  (waymark10.markdown). A batch, so a page asks once for all its prose
  fields. It reads no rows, only the texts it is handed, so any
  signed-in principal may call it; anonymous gets the concealment 404
  the other doors give. The row envelope itself carries no HTML."
  [_eng]
  (fn [req]
    (let [principal (router/principal-of req)]
      (when (or (nil? principal)
                (= (:id principal) (:id t/anonymous)))
        (throw (p/problem :not-found 404 "Not found"
                          {:detail "No such route."})))
      (let [texts (:texts (router/read-body req))]
        (when-not (and (sequential? texts) (every? string? texts))
          (throw (p/problem :invalid-params 422 "Invalid parameters"
                            {:detail "texts must be a list of strings."})))
        (when (or (> (count texts) (long render-max-texts))
                  (> (long (reduce + 0 (map utf8-length texts)))
                     (long render-max-bytes)))
          (throw (p/problem :too-large 413 "Too large"
                            {:detail (str "One call renders at most " render-max-texts
                                          " texts and " render-max-bytes
                                          " bytes. Send the rest in another call.")})))
        (router/json-response 200 {:html (mapv markdown/render texts)})))))

(def surfaces
  "The names the page's interactive surfaces carry in `data-surface`,
  each with one line of what it is: what a scene or a drive addresses
  in place of a selector (docs/spec-agent-demo-walks.md § 8a). A name
  that ends in <…> is a stem the page completes: `door:complete`,
  `nav.ticket`. The page's own code is the source, and
  waymark10.ui-test fails when this list and the page part."
  [{:name "nav.<kind>"
    :is "A kind's tab in the navigation bar, or its line in the ⋯ menu when it has no tab."}
   {:name "nav-home"
    :is "The Home tab of the phone's navigation bar."}
   {:name "nav-domain"
    :is "The active application's name in the navigation bar, a link to its home."}
   {:name "nav-access"
    :is "The Access tab in the navigation bar."}
   {:name "nav-in-flight"
    :is "The In flight tab in the navigation bar: every open row by who it waits on."}
   {:name "nav-everything"
    :is "The Everything tab in the navigation bar: the kinds grid, the attention strip, Seasons and the chip rows the root once led with."}
   {:name "nav-peer.<name>"
    :is "A peer's entry in the navigation bar or its section in the drawer: its name, connected or away, and when it was last seen."}
   {:name "peer-away"
    :is "The banner on a remote kind's page while its peer is away: when it was last seen, and no rows."}
   {:name "peer-name"
    :is "The peer's name beside a remote kind's title on its collection page."}
   {:name "in-flight.filter"
    :is "One filter of the In flight screen; data-row names it: domain, repo, kind or holder."}
   {:name "in-flight.row"
    :is "One row of the In flight screen; data-row carries the row's address."}
   {:name "in-flight.door"
    :is "A one-tap door on a 'Waiting on you' row of the In flight screen; data-row carries the row's address."}
   {:name "front"
    :is "The front page, the whole of the root: the viewer's held watches as one list of cards."}
   {:name "front.card"
    :is "One card of the front page, a row a cue of the viewer's held watches matches; data-row carries the row's address."}
   {:name "front.door"
    :is "A front page card's one door, opened through the action dialog; data-row carries the row's address."}
   {:name "front.watch"
    :is "The small line naming a card's watch, shown when it is not the seeded one."}
   {:name "front.dismiss"
    :is "A card's 'Not now': its watch's dismiss door, absent on a required watch; data-row carries the row's address."}
   {:name "front.dismissed"
    :is "'Dismissed (n)' at the foot of the front page: the rows set aside, each with 'Bring back'."}
   {:name "front.undismiss"
    :is "A dismissed row's 'Bring back': its watch's undismiss door; data-row carries the row's address."}
   {:name "front.empty"
    :is "The front page's empty state: 'Nothing waits on you.', with a link to Everything."}
   {:name "front.failed"
    :is "The front page's one line when its read fails: the problem's title and a retry."}
   {:name "named.row"
    :is "One row of the link page, a row that names the outside party; data-row carries the row's address."}
   {:name "named.door"
    :is "A one-tap door on a row of the link page; data-row carries the row's address."}
   {:name "nav-more"
    :is "The navigation bar's ⋯ button, which opens the menu of the kinds without a tab."}
   {:name "nav-jump"
    :is "The ⋯ menu's 'Jump to a kind…' line, which opens the jump box."}
   {:name "jump"
    :is "The jump box, drawn only while it is open."}
   {:name "jump.query"
    :is "The jump box's input, where the kind's name is typed."}
   {:name "jump.line"
    :is "One result line of the jump box; data-row carries the address it goes to."}
   {:name "jump.home"
    :is "The jump box's line that goes home; it has no address, so it has this name."}
   {:name "nav-shell"
    :is "The ⋯ menu's Desktop view or Mobile view line, which reloads the page in the other shell."}
   {:name "row"
    :is "One row of a collection's table; data-self carries its address."}
   {:name "door:<action>"
    :is "An action's button on the shown row, open or shut; data-row carries the row's address."}
   {:name "door-shut:<action>"
    :is "The dotted 'not yet' button of a shut action that a quest can reach."}
   {:name "doors-more"
    :is "The 'More doors (n)' line under a row's buttons, on a kind that marks everyday doors: it opens the other shut doors and the reasons."}
   {:name "held"
    :is "The band on a live row some held call waits on: what waits, the AI's reason, and Allow and Deny; it carries data-focus=\"held\"."}
   {:name "held.allow"
    :is "The held band's Allow button, drawn when the held call affords it to the viewer."}
   {:name "held.deny"
    :is "The held band's Deny button, drawn when the held call affords it to the viewer."}
   {:name "dialog"
    :is "An action's open form; data-self and data-action say whose it is."}
   {:name "dialog.field:<name>"
    :is "One field of a form, its label and its input."}
   {:name "dialog.submit"
    :is "The button that writes an action's form."}
   {:name "dialog.cancel"
    :is "The button that closes an action's form and writes nothing."}
   {:name "dialog.check"
    :is "The form's Check button, which rehearses the write."}
   {:name "dialog.discard"
    :is "The form's Discard draft button."}
   {:name "dialog.later"
    :is "The form's Do this later button."}
   {:name "dialog.decline"
    :is "The form's Decline button for an invitation; it reads Skip in a led walk."}
   {:name "dialog.stop"
    :is "The form's Stop button in a led walk."}
   {:name "dialog.accept"
    :is "The form's Accept as quest button, offered under a refusal."}
   {:name "secret"
    :is "The dialog that shows a secret one time, with its Copy button; its value field has no name, so a scene cannot read the secret."}
   {:name "secret.copy"
    :is "The secret dialog's first Copy button."}
   {:name "secret.copy-other"
    :is "The secret dialog's second copy button, where the dialog has one."}
   {:name "secret.close"
    :is "The secret dialog's Done button, which closes it."}
   {:name "secret-copy"
    :is "The panel on a secret row's own page that copies its value to the clipboard, or shows it for thirty seconds; a shown value is marked data-secret, so a scene cannot read it."}
   {:name "secret-copy.copy"
    :is "The panel's Copy value button."}
   {:name "secret-copy.said"
    :is "The line the panel says after a copy: Copied, or why it did not."}
   {:name "secret-copy.why"
    :is "The sentence the panel shows in place of the button when the value cannot be copied."}
   {:name "secret-copy.last"
    :is "The line that says when the value was last copied."}
   {:name "secret-show.show"
    :is "The panel's Show value button, beside Copy value."}
   {:name "secret-show"
    :is "The place under the buttons where a shown value is drawn; empty when none is."}
   {:name "secret-show.box"
    :is "The plain box holding the shown value, selectable; removed after thirty seconds, Hide or leaving the row."}
   {:name "secret-show.hide"
    :is "The Hide button beside a shown value, which removes it from the page."}
   {:name "secret-show.warn"
    :is "The line that names an assistant who can see this page, said before a value is shown."}
   {:name "secret-show.anyway"
    :is "The button under that line that shows the value anyway."}
   {:name "secret-show.last"
    :is "The line that says when the value was last shown."}
   {:name "report"
    :is "The dialog that reports a bulk action's verdicts."}
   {:name "report.row"
    :is "A refused row's link in the report dialog's table; data-row carries the row's address."}
   {:name "report.close"
    :is "The report dialog's Close button."}
   {:name "upload"
    :is "The dialog that uploads a file as an attachment."}
   {:name "upload.file"
    :is "The upload dialog's file input."}
   {:name "upload.submit"
    :is "The upload dialog's Upload button, shut until a file is chosen."}
   {:name "upload.cancel"
    :is "The upload dialog's Cancel button."}
   {:name "sheet"
    :is "The quest sheet a tap on a dotted button opens."}
   {:name "sheet.step:<n>"
    :is "The sheet's step n of the plan, counted from 1."}
   {:name "sheet.accept"
    :is "The sheet's Accept quest button."}
   {:name "sheet.decline"
    :is "The sheet's Not now button."}
   {:name "tracker"
    :is "The bar that shows the pinned quest."}
   {:name "tracker.go"
    :is "The tracker's Go button, for the step at the plan's head."}
   {:name "tracker.next"
    :is "The tracker's line for the step at the plan's head."}
   {:name "tracker.more"
    :is "The tracker's ⋯ menu; the quest's own actions inside it are door:<action>."}
   {:name "quest.go"
    :is "The Go button of the next step on a quest's own page."}
   {:name "peer-connect"
    :is "The Connect to another engine dialog, a peer's create."}
   {:name "peer-connect.url"
    :is "The other engine's address."}
   {:name "peer-connect.name"
    :is "The peer's name, which follows the address until written."}
   {:name "peer-connect.mount"
    :is "The Use its kinds and powers here box."}
   {:name "peer-connect.serve"
    :is "The Let it use kinds of this engine box."}
   {:name "peer-connect.gets"
    :is "What the other engine gets here, with serve on."}
   {:name "peer-connect.read-only"
    :is "The Read only choice of what it gets."}
   {:name "peer-connect.chosen"
    :is "The choice to name the kinds and what it may do."}
   {:name "peer-connect.audience"
    :is "Who the peer is for: its owner, or every member."}
   {:name "peer-connect.no-address"
    :is "The link to the code path, for an engine with no public address."}
   {:name "peer-connect.code-path"
    :is "The code path's field."}
   {:name "peer-connect.code"
    :is "The pairing code the other engine showed."}
   {:name "peer-connect.hint"
    :is "The line that says what the form still needs."}
   {:name "peer-connect.submit"
    :is "The dialog's Connect button."}
   {:name "peer-connect.cancel"
    :is "The dialog's Cancel button."}
   {:name "peer-pairing"
    :is "The panel on a peer's page that says where its pairing is."}
   {:name "peer-pairing.sentence"
    :is "The pairing's sentence; data-paired says yes or no."}
   {:name "peer-pairing.address"
    :is "This engine's address, to write on the other engine."}
   {:name "peer-pairing.copy"
    :is "The button that copies that address."}
   {:name "peer-pairing.proof"
    :is "How the pairing was proven."}
   {:name "peer-pairing.keys"
    :is "The two public keys."}
   {:name "peer-proposal"
    :is "An agent's held proposal of a peer, in words."}
   {:name "peer-connect.wants"
    :is "What this engine wants from the other, with mount on."}
   {:name "peer-connect.ceiling"
    :is "What the other engine may give itself here, with serve on."}
   {:name "peer-connect.ceiling-sentence"
    :is "The sentence an everything ceiling must be confirmed with."}
   {:name "peer-connect.ceiling-confirm"
    :is "The box that confirms that sentence."}
   {:name "peer-asks"
    :is "The panel on a peer's page: what this engine wants, and what the other may do here."}
   {:name "peer-wants"
    :is "What this engine wants from the other engine."}
   {:name "peer-wants.scope"
    :is "The kinds and doors this engine wants, in words."}
   {:name "peer-wants.state"
    :is "Where this engine's ask is; data-state says none, sent, waiting, given or refused."}
   {:name "peer-wants.more"
    :is "The line that says the other engine serves more than this one wants."}
   {:name "peer-wants.only"
    :is "The Ask it to serve only these button."}
   {:name "peer-wants.change"
    :is "The Change what this engine wants button."}
   {:name "peer-serve"
    :is "What the other engine may do here."}
   {:name "peer-serve.scope"
    :is "What it may do here now, in words."}
   {:name "peer-ask.asked"
    :is "What the other engine asks for, when it differs from what it may do."}
   {:name "peer-ask.held"
    :is "The other engine's held ask, with its two doors."}
   {:name "peer-ask.sentence"
    :is "The held ask's sentence: what it asks to do here, and what it may do now."}
   {:name "peer-ask.allow"
    :is "The held ask's Allow button."}
   {:name "peer-ask.refuse"
    :is "The held ask's Refuse button."}
   {:name "peer-ceiling"
    :is "What the other engine may give itself here with no tap."}
   {:name "peer-ceiling.scope"
    :is "The ceiling in words; data-ceiling says all, list or off."}
   {:name "peer-ceiling.by"
    :is "Who wrote the ceiling, and when."}
   {:name "peer-ceiling.wider"
    :is "The line that says it may do more here than its ceiling gives."}
   {:name "peer-ceiling.change"
    :is "The Change what it may give itself button."}
   {:name "peer-ceiling.all"
    :is "The Everything on this engine button."}
   {:name "peer-ceiling.close"
    :is "The Only the list button, which closes an everything ceiling."}
   {:name "peer-ask-held"
    :is "A peer's held ask on the held call's own page."}
   {:name "peer-ask-held.sentence"
    :is "That held ask's sentence."}
   {:name "caption"
    :is "The caption band of a replay."}
   {:name "refusal"
    :is "The line a refused write is said in, in a form or in the sheet."}])

(defn- ui-surfaces
  "GET /api/-/ui/surfaces: the list above, as static as the page and
  served to anyone the page is."
  [_eng]
  (fn [_req]
    (router/json-response 200 {:surfaces surfaces})))

(defn routes
  "Three static addresses for one page: the page assembles ONCE here,
  as it always did, and the root and /api/-/ui share the very same
  handler. Beside them, the render door the page calls for its prose
  fields."
  [eng]
  (let [ui (ui-page eng (ui-assembly/assemble))]
    {:module :ui
     :static [["/" {:get ui}]
              ["/api/-/ui" {:get ui}]
              ["/api/-/ui-lite"
               {:get (ui-page eng (some-> (io/resource "waymark10/ui_lite.html")
                                          slurp))}]
              ["/api/-/ui/surfaces" {:get (ui-surfaces eng)}]
              ["/api/-/render/markdown" {:post (render-markdown eng)}]]}))
