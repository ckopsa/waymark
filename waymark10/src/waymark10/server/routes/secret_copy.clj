(ns waymark10.server.routes.secret-copy
  "A secret's one copy (ticket c33f3cc1): POST /api/secrets/{id}/copy
  answers the value to the person who entered it, in their own browser,
  so the row's page puts it on their clipboard.

  THE TRANSPORT IS JUDGED, NOT ONLY THE PRINCIPAL. An MCP app act runs
  as a plain human principal, and dev headers can name one, so the
  person is read here off the signed session cookie itself
  (oidc-rp/resolve-session), and the call must carry no bearer, no
  X-Waymark-Grant, no guest grant on the session, and come from no peer
  and no delegate. The page sends X-Waymark-Copy, which a cross-site
  form cannot, and a cross-site fetch is refused on Sec-Fetch-Site. Any
  other caller gets the 404 an unknown route gets: to them the door is
  absent, not refused. The person in their own browser whom the row
  refuses gets that 404 with `copy_refused`, the one cause that
  applied (secrets/refusal), so the page says it (ticket 4854db7a).

  The answer is the value alone, never cached. The copy is recorded on
  the row by secrets/copy! (who and when); the value is in no row
  document, query, history, event or log.

  POST /api/secrets/{id}/show (ticket 84de092e) is the same door for
  the same person, judged the same way, with X-Waymark-Show in place of
  X-Waymark-Copy: the page draws the value for a short time, and
  secrets/show! records the show. Its refusal rides `copy_refused` too:
  the rule is the copy's, said in the show's word (ticket 20c7c7d8)."
  (:require [clojure.string :as str]
            [waymark10.server.oidc-rp :as oidc-rp]
            [waymark10.server.problems :as p]
            [waymark10.server.router :as router]
            [waymark10.server.secrets :as secrets]
            [waymark10.wire :as wire]))

(set! *warn-on-reflection* true)

(defn- absent []
  (p/problem :not-found 404 "Not found" {:detail "No such route."}))

(defn- refused [why]
  (p/problem :not-found 404 "Not found" {:detail why :copy_refused why}))

(defn- browser-person
  "The id of the signed-in person whose own browser made this call, or
  nil when anything else made it. `asks` is the header the page sends."
  [eng req asks]
  (let [h (:headers req)
        principal (router/principal-of req)
        session (oidc-rp/resolve-session (:oidc eng) req)]
    (when (and (nil? (:waymark10/peer-call req))
               (str/blank? (get h "authorization"))
               (str/blank? (get h "x-waymark-grant"))
               (= "1" (get h asks))
               (contains? #{nil "same-origin"} (get h "sec-fetch-site"))
               session
               (= :human (:type session))
               (nil? (:session-grant session))
               (nil? (:acts-for principal))
               (= :human (:type principal))
               (= (str (:id session)) (str (:id principal))))
      (some-> (:id session) str not-empty))))

(defn- hand-out
  "The handler that answers the value to the person `browser-person`
  finds behind header `asks`, through `give` (secrets/copy! or
  secrets/show!), which records it. A refusal says `verb`."
  [eng verb asks give]
  (fn [req]
    (let [id (get-in req [:path-params :id])
          pid (browser-person eng req asks)
          v (when pid (give eng id pid))]
      (when-not v
        (throw (if-some [why (when pid (secrets/refusal eng id pid verb))]
                 (refused why)
                 (absent))))
      {:status 200
       :headers {"Content-Type" "application/json"
                 "Cache-Control" "no-store"
                 "Pragma" "no-cache"}
       :body (wire/write-json {:value v})})))

(defn routes [eng]
  {:module :secret-copy
   :static [["/api/secrets/:id/copy" {:post (hand-out eng "copy" "x-waymark-copy" secrets/copy!)}]
            ["/api/secrets/:id/show" {:post (hand-out eng "show" "x-waymark-show" secrets/show!)}]]})
