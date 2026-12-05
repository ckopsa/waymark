(ns waymark10.server.oidc-rp
  "The OIDC relying-party browser flow — oidc.clj's recorded punt,
  now ported: authorization-code + PKCE against the IdP, a signed
  session cookie as the browser's credential, RP-initiated logout.
  Bearer verification stays the API's path; this namespace exists so
  a browser can obtain a principal without ever handling a token.

  Engine opts — :oidc gains an :rp sub-map (validated in oidc/config):

    {:oidc {… bearer config …
            :rp {:client-id \"company-tools\"
                 :client-secret \"…\"
                 :app-url \"https://tools.example.com\" ; external base
                 :session-secret \"…\"                 ; HS256 key
                 :frontend-issuer \"…\"   ; browser-facing; default :issuer
                 :session-ttl-s 28800     ; cap; exp = min(token exp, ttl)
                 :cookie-name \"waymark_session\"
                 :login-redirect? false   ; 302 anonymous HTML ui GETs
                 ;; endpoint overrides (tests, non-Keycloak IdPs);
                 ;; defaults are the Keycloak realm shapes
                 :auth-endpoint … :token-endpoint … :logout-endpoint …}}}

  Routes (composed via engine/start!'s :wrap-handler seam — the
  router table stays untouched):

    GET /auth/login?return-to=/          302 → the IdP; state + PKCE
        verifier ride a short-lived signed cookie — no server state;
        an ?invite=TOKEN (the welcome doc's sign_in link) rides it too
        and binds at the callback
    GET /auth/callback?code=…&state=…    code exchange, the access
        token verified through the SAME JWKS path as bearer
        (oidc/verify), session cookie minted
    GET /auth/logout                     session cleared, 302 → the
        IdP's RP-initiated logout
    POST /auth/agent                     the agent door, two
        resolutions, each rate-paced in its own window (members/
        reentry-door-paced! + invite-door-paced!, decoupled — N1). An invite
        token binds its member row to its own id and answers with an
        engine-minted session — the link is the whole key, once (the
        invite's pre-existing spelling accepts ?invite=TOKEN or the
        body). A live re-entry token (members :offer_reentry) re-admits
        its ACTIVE member as the same stable id, one shot — and it
        rides the JSON body ONLY, never a query string, where a
        credential would land in access and proxy logs
    POST /auth/agent/renew               a LIVE session (the cookie)
        answers with a fresh one; lapsed = a new invitation

  Both agent doors take an optional `model` besides — the harness's
  declaration of which model runs the session (spec-seat.md § 9),
  minted into the token as a claim and verified by nobody.

  The session cookie is an HS256 JWT of the principal's own claims —
  sub, roles, actor type, display, the declared model — never the
  IdP's tokens: nothing stored server-side, nothing worth stealing
  beyond the session itself (HttpOnly, SameSite=Lax, Secure under
  https). Recorded punt this round: refresh tokens — session expiry
  re-runs /auth/login, which the IdP's SSO cookie answers silently."
  (:require [buddy.sign.jwt :as jwt]
            [clojure.string :as str]
            [org.httpkit.client :as http]
            [waymark10.server.grants :as grants]
            [waymark10.server.members :as members]
            [waymark10.server.oidc :as oidc]
            [waymark10.server.quiet :as quiet]
            [waymark10.types :as t]
            [waymark10.wire :as wire]))

(set! *warn-on-reflection* true)

;; ── small cloth: randomness, digests, wire shapes ───────────────────

(def ^:private ^java.util.Base64$Encoder b64url
  (.withoutPadding (java.util.Base64/getUrlEncoder)))

(defn- b64 ^String [^bytes bs] (.encodeToString b64url bs))

(defn rand-token
  "32 random bytes, base64url — a state or a PKCE verifier. Public
  for the sibling OAuth doors an app composes beside this one
  (workqueue10's reconsent door) — shared cloth, never copied."
  []
  (let [bs (byte-array 32)]
    (.nextBytes (java.security.SecureRandom.) bs)
    (b64 bs)))

(defn s256
  "The PKCE S256 challenge: BASE64URL(SHA-256(verifier))."
  [^String verifier]
  (b64 (.digest (java.security.MessageDigest/getInstance "SHA-256")
                (.getBytes verifier "US-ASCII"))))

(defn- now-secs [] (quot (System/currentTimeMillis) 1000))

(defn- url-encode [s] (java.net.URLEncoder/encode (str s) "UTF-8"))

(defn query-str
  "{param value} → an encoded query string."
  [m]
  (str/join "&" (map (fn [[k v]] (str k "=" (url-encode v))) m)))

(defn query-params
  "The request's query string as a {string string} map."
  [req]
  (into {}
        (keep #(let [[k v] (str/split % #"=" 2)]
                 (when v [k (java.net.URLDecoder/decode ^String v "UTF-8")])))
        (str/split (or (:query-string req) "") #"&")))

(defn cookies
  "The request's Cookie header as a {name value} map."
  [req]
  (into {}
        (keep #(let [[k v] (str/split (str/trim %) #"=" 2)]
                 (when v [k v])))
        (str/split (or (get-in req [:headers "cookie"]) "") #";")))

(defn- secure? [rp] (str/starts-with? (str (:app-url rp)) "https"))

(defn set-cookie
  "One Set-Cookie value: HttpOnly, SameSite=Lax, Secure when the rp
  config's :app-url is https. Max-age 0 with an empty value clears."
  [rp cname value max-age path]
  (str cname "=" value
       "; Path=" path
       "; Max-Age=" max-age
       "; HttpOnly; SameSite=Lax"
       (when (secure? rp) "; Secure")))

(defn- clear-cookie [rp cname path] (set-cookie rp cname "" 0 path))

(defn problem
  "These routes sit OUTSIDE wrap-problems (the :wrap-handler seam), so
  refusals are built responses, not thrown ones. extra keys ride into
  the body — the knock remedy on a dark invite, and nothing secret."
  ([status title detail] (problem status title detail nil))
  ([status title detail extra]
   {:status status
    :headers {"Content-Type" "application/problem+json"}
    :body (wire/write-json (merge {:type "about:blank" :status status
                                   :title title :detail detail}
                                  extra))}))

(def ^:private knock-remedy
  "The one remedy a dark invite may name without leaking: /agentInvite
  is anonymous, paced, and exists precisely for the principal holding
  nothing — the same sentence whether the token was spent, wrong, or
  never existed (hospitality audit, agent walk #8)."
  {:href "/agentInvite" :method "POST"
   :note "no invitation? knock — name yourself and the door answers with a fresh one"})

;; ── the IdP's doors (Keycloak realm shapes, overridable) ────────────

(defn- frontend-issuer [oidc]
  (or (get-in oidc [:rp :frontend-issuer]) (:issuer oidc)))

(defn- auth-endpoint [oidc]
  (or (get-in oidc [:rp :auth-endpoint])
      (str (frontend-issuer oidc) "/protocol/openid-connect/auth")))

(defn- token-endpoint
  "The back-channel exchange talks to the BACKEND issuer — inside the
  cluster the frontend URL may not even resolve."
  [oidc]
  (or (get-in oidc [:rp :token-endpoint])
      (str (:issuer oidc) "/protocol/openid-connect/token")))

(defn- logout-endpoint [oidc]
  (or (get-in oidc [:rp :logout-endpoint])
      (str (frontend-issuer oidc) "/protocol/openid-connect/logout")))

(defn- redirect-uri [rp] (str (:app-url rp) "/auth/callback"))

;; ── /auth/login ─────────────────────────────────────────────────────

(defn- sanitize-return-to
  "Same-origin relative paths only — an absolute return-to is an open
  redirect wearing a query param."
  [s]
  (if (and s (str/starts-with? s "/") (not (str/starts-with? s "//")))
    s
    "/"))

(defn- login [oidc req]
  (let [rp (:rp oidc)
        state (rand-token)
        verifier (rand-token)
        query (query-params req)
        invite (get query "invite")
        stash (jwt/sign (cond-> {:state state :verifier verifier
                                 :return-to (sanitize-return-to
                                             (get query "return-to"))
                                 :exp (+ (now-secs) 300)}
                          ;; a welcome link's invite survives the IdP
                          ;; round trip on the stash, nowhere else
                          (not (str/blank? invite)) (assoc :invite invite))
                        (:session-secret rp) {:alg :hs256})]
    {:status 302
     :headers {"Location"
               (str (auth-endpoint oidc) "?"
                    (query-str {"response_type" "code"
                                "client_id" (:client-id rp)
                                "redirect_uri" (redirect-uri rp)
                                "scope" "openid"
                                "state" state
                                "code_challenge" (s256 verifier)
                                "code_challenge_method" "S256"}))
               ;; Path=/auth: the stash rides ONLY the callback
               "Set-Cookie" (set-cookie rp "waymark_auth" stash 300 "/auth")}
     :body ""}))

;; ── /auth/callback ──────────────────────────────────────────────────

(defn- unstash
  "The login stash back off the cookie: nil on absence, expiry, or
  tamper — every failure is the same 'start again'."
  [rp req]
  (when-some [c (get (cookies req) "waymark_auth")]
    (try (jwt/unsign c (:session-secret rp) {:alg :hs256})
         (catch Exception _ nil))))

(defn token-exchange
  "The generic authorization-code back-channel: code + PKCE verifier +
  the client pair as one plain form POST against ANY authorization
  server's token endpoint — Keycloak's callback below and a sibling
  door's Google exchange (workqueue10's reconsent) both speak exactly
  this shape. The parsed token response, nil when the server refuses."
  [{:keys [endpoint client-id client-secret redirect-uri code verifier]}]
  (let [{:keys [status body error]}
        @(http/post endpoint
                    {:timeout 10000
                     :form-params
                     {"grant_type" "authorization_code"
                      "code" code
                      "redirect_uri" redirect-uri
                      "client_id" client-id
                      "client_secret" client-secret
                      "code_verifier" verifier}})]
    (when (and (nil? error) (= 200 status))
      (wire/read-json (if (string? body) body (slurp body))))))

(defn- exchange-code
  "The back-channel POST: code + verifier → the IdP's token response,
  or nil when the IdP refuses."
  [oidc code verifier]
  (token-exchange {:endpoint (token-endpoint oidc)
                   :client-id (get-in oidc [:rp :client-id])
                   :client-secret (get-in oidc [:rp :client-secret])
                   :redirect-uri (redirect-uri (:rp oidc))
                   :code code
                   :verifier verifier}))

(defn- mint-session
  "The session cookie's JWT: the principal's OWN claims, living
  :session-ttl-s — NOT the access token's minutes-long exp. The
  session is the app's own credential, minted after identity was
  verified once; capping it at the IdP token's lifetime would bounce
  every browser through the IdP every few minutes and, worse, let a
  mid-flight session silently expire between form load and submit.
  The trade (recorded): a session can outlive the IdP's own session;
  the ttl bounds it and /auth/logout ends both.

  THE MODEL IS A CLAIM (spec-seat.md R-9.4, R-9.6). `model` rides
  beside `actor_type` when the principal carries one, and it says
  only what the harness DECLARED at the door it was minted at. The
  engine cannot verify it: no token, no handshake and no probe tells
  an engine which model is on the other end of a session. So the law
  that reads it — a seat held for one model — is a fence around a
  declaration, and the check that the declaration is true is against
  the harness, never here. A session that declared nothing has no
  model, which is the honest thing for it to say."
  ([rp principal] (mint-session rp principal nil))
  ([rp principal extra]
   (let [now (now-secs)
         exp (+ now (:session-ttl-s rp))]
     {:exp exp
      :token (jwt/sign (cond-> (merge {:sub (:id principal)
                                       :roles (vec (:roles principal))
                                       :actor_type (name (:type principal))
                                       :display (:display principal)
                                       :iat now :exp exp}
                                      ;; the guest door's scope selector
                                      ;; rides the session — strictly
                                      ;; narrowing, so a forged claim
                                      ;; could only conceal
                                      (select-keys extra [:grant]))
                         (:model principal) (assoc :model (:model principal)))
                       (:session-secret rp) {:alg :hs256})})))

(defn- bind-carried-invite!
  "The invite a welcome link carried through /auth/login binds HERE, at
  first sight of the IdP-verified principal — the browser cannot send
  X-Waymark-Invite, so without this an invited person signing in on an
  invited-only engine met the gate's 403 on their first request. The
  bind is the gate's own (members/gate! with the token). A refusal (a
  spent token) is not the callback's to answer: the session still
  mints, and the first gated request answers with the gate's 403."
  [eng principal invite]
  (when-not (str/blank? (str invite))
    (try (members/gate! eng principal invite)
         (catch Exception _ nil))))

(defn- callback [eng oidc req]
  (let [rp (:rp oidc)
        {:strs [code state]} (query-params req)
        stash (unstash rp req)]
    (cond
      (nil? stash)
      (problem 400 "Login expired"
               "No live login attempt rides this browser — start again at /auth/login.")

      (or (str/blank? (str code)) (not= state (:state stash)))
      (problem 400 "Login refused"
               "The callback's state does not match the login attempt.")

      :else
      (if-some [tokens (exchange-code oidc code (:verifier stash))]
        (try
          (let [{:keys [principal]} (oidc/verify oidc (:access_token tokens))
                {:keys [exp token]} (mint-session rp principal)]
            (bind-carried-invite! eng principal (:invite stash))
            {:status 302
             :headers {"Location" (:return-to stash)
                       "Set-Cookie" [(set-cookie rp (:cookie-name rp) token
                                                 (- exp (now-secs)) "/")
                                     (clear-cookie rp "waymark_auth" "/auth")]}
             :body ""})
          (catch Exception e
            (problem 401 "Unauthenticated"
                     (str "The IdP's token did not verify: " (ex-message e)))))
        (problem 502 "Token exchange failed"
                 "The IdP's token endpoint refused the code — the login cannot complete.")))))

;; ── /auth/logout ────────────────────────────────────────────────────

(defn- logout [oidc _req]
  (let [rp (:rp oidc)]
    {:status 302
     :headers {"Location"
               (str (logout-endpoint oidc) "?"
                    (query-str {"client_id" (:client-id rp)
                                ;; land on login, not the root — the
                                ;; URI IdP clients already register
                                ;; (and a fresh login is the honest
                                ;; post-logout state anyway)
                                "post_logout_redirect_uri"
                                (str (:app-url rp) "/auth/login")}))
               "Set-Cookie" (clear-cookie rp (:cookie-name rp) "/")}
     :body ""}))

;; ── the resolver wrap-identity consults ─────────────────────────────

(defn resolve-session
  "The session resolver, slotted between bearer and dev headers: the
  signed session cookie → a Principal; nil on ANYTHING else — a stale
  or tampered cookie must fall through, never lock out a bearer
  client with a 401."
  [oidc req]
  (when-some [rp (:rp oidc)]
    (when-some [c (get (cookies req) (:cookie-name rp))]
      (try
        (let [{:keys [sub roles actor_type display grant model]}
              (jwt/unsign c (:session-secret rp) {:alg :hs256})
              at (some-> actor_type str str/lower-case keyword)]
          (when-not (str/blank? (str sub))
            (cond-> (t/principal {:id (str sub)
                                  ;; system stays engine-internal, same as bearer
                                  :type (if (contains? #{:human :agent} at) at :human)
                                  :roles (set (map str roles))
                                  :display (or display (str sub))
                                  ;; the declared model, back off the
                                  ;; token that carried it (R-9.5) —
                                  ;; nil when the session declared none
                                  :model model})
              ;; the guest door's worn scope: wrap-identity falls back
              ;; to it when no X-Waymark-Grant header is presented
              (not (str/blank? (str grant)))
              (assoc :session-grant (str grant)))))
        (catch Exception _ nil)))))

;; ── /auth/agent: the invite link is the whole key ───────────────────

(defn- session-response
  "The door's answer: the session token, how to wear it (the SAME
  cookie the browser flow mints — resolve-session already reads it,
  so an agent with curl and this header is a full citizen), and the
  way to stay alive. extra rides into mint-session — the re-entry
  branch's standing grant, when one lives."
  ([rp principal] (session-response rp principal nil))
  ([rp principal extra]
   (let [{:keys [exp token]} (mint-session rp principal extra)]
     {:status 200
      :headers {"Content-Type" "application/json"}
      :body (wire/write-json
             (cond-> {:waymark "10"
                      :agent {:id (:id principal) :display (:display principal)}
                      :session {:token token
                                :expires_at exp
                                :use {:header "Cookie"
                                      :value (str (:cookie-name rp) "=" token)
                                      :note (str "send this Cookie header on every "
                                                 "request — it is your credential")}}
                      :renew {:href "/auth/agent/renew" :method "POST"
                              :note (str "POST with the LIVE session cookie for a "
                                         "fresh token; a lapsed session needs a "
                                         "fresh invitation from the human")}}
               ;; the standing rotation's one-time seam (waymark-53u):
               ;; the raw token crosses HERE and never again — the row
               ;; stores it :secret, the transition log holds a digest
               (:reentry extra)
               (assoc :reentry
                      (let [{t :token e :expires_at} (:reentry extra)]
                        {:token t
                         :expires_at (str e)
                         :use {:body "{\"invite\": \"<token>\"}"
                               :note (str "the one-shot way home after a lapse — "
                                          "POST /auth/agent with this token in the "
                                          "JSON body; it rotates on every use and "
                                          "on renew, so keep THIS one and discard "
                                          "the last")}}))))})))

(defn- body-claims
  "The door's JSON body, parsed ONCE — an empty map on absence or
  garbage. A ring body is an InputStream that slurps exactly once, so
  both things the agent doors read from it are read here: the token
  that resolves the session (:invite) and the model the harness
  declares (:model)."
  [req]
  (let [m (try (some-> (:body req) slurp not-empty wire/read-json)
               (catch Exception _ nil))]
    (if (map? m) m {})))

(def ^:private model-claim-max 64)

(defn- declared-model
  "The model this session declares (spec-seat.md R-9.4): a string of
  1 to 64 characters, the same spelling a `model` row's `name`
  carries. nil when nothing was declared — a session may run
  undeclared, and its token then says nothing. ::refused when what
  arrived is not a name: the SHAPE is the door's to hold, but the
  truth of the claim is nobody's (R-9.6)."
  [v]
  (cond
    (nil? v) nil
    (not (string? v)) ::refused
    (str/blank? v) nil
    (<= (count (str/trim v)) model-claim-max) (str/trim v)
    :else ::refused))

(def ^:private model-refused
  (problem 400 "Model claim refused"
           (str "`model` names the model running this session — one string of "
                "1 to 64 characters, spelled the way the model's own row is. "
                "Declare nothing and the session simply carries no model.")))

(defn- agent-session
  "POST /auth/agent — two resolutions, one door, rate-paced. The
  signed-URL onboarding closed end to end (waymark-b4y's
  distinct-identity form, no pre-shared secret): an agent holding
  ONLY the link binds its invited member row and walks away with an
  engine-minted session; the link goes dark behind it. That invite's
  token keeps its pre-existing spelling — ?invite=TOKEN or the body.
  And the homecoming (waymark-4zj.8): an ACTIVE member holding a live
  re-entry token spends it and the session names its STABLE id — a
  fresh member is never minted, which is the whole point (a new id
  owns none of the story a welcome hands back). The re-entry token
  rides the JSON BODY ONLY (waymark-4zj.8.2 R5): a query-string
  credential lands in access logs, proxy traces and shell history,
  and an uncredentialed GET of such a URL would copy the live token
  into a login-bounce Location header without even spending it. The
  returning member wears its standing grant when one lives (the guest
  door's own courtesy), but homecoming never REQUIRES one — the
  welcome's :home is own-surface and owes nothing to a grant. An
  unknown, spent or expired token answers the welcome document's own
  404, before anything spends, and says nothing; each flow is paced in
  its OWN rolling-hour window (members/reentry-door-paced! and
  invite-door-paced!, kept separate — N1) so that 404 can't be guessed
  against, and a flood of one flow can never lock out the other.

  The door is also where a harness DECLARES its model (spec-seat.md
  R-9.4): an optional `model`, minted into the session token as a
  claim beside the actor type. The engine never verifies it (R-9.6)."
  [eng oidc req]
  (let [rp (:rp oidc)
        now (java.time.Instant/now)
        ;; body-claims slurps the request body's InputStream, so read
        ;; it ONCE. The invite token keeps its pre-existing shape
        ;; (query or body); the re-entry token is read from the BODY
        ;; alone (waymark-4zj.8.2 R5) — never off the query string
        body (body-claims req)
        query (query-params req)
        body-token (:invite body)
        query-token (get query "invite")
        invite-token (or query-token body-token)
        ;; the model claim (R-9.4), either spelling: it is a
        ;; DECLARATION, not a credential, so unlike the re-entry token
        ;; it is safe on a query string — and a harness arriving with
        ;; nothing but a signed link has only the query to declare in
        model (declared-model (or (:model body) (get query "model")))
        ;; N1: the two flows are paced in SEPARATE buckets so a flood
        ;; of one can never lock out the other. A query ?invite= is
        ;; unambiguously invite onboarding → the invite bucket; a body
        ;; token is the re-entry spelling (and the legacy body-borne
        ;; invite path) → the re-entry bucket. Each is charged
        ;; whatever the token's fate, so the pace leaks nothing about
        ;; which tokens exist; both windows are generous globals
        ;; (members' pacing block explains why no per-source key is
        ;; trustworthy here).
        invite-ok (or (nil? query-token)
                      (members/invite-door-paced! eng now))
        reentry-ok (or (nil? body-token)
                       (members/reentry-door-paced! eng now))
        paced (problem 429 "The door is paced"
                       (str "This door is rate-limited; try again when the "
                            "window reopens.")
                       {:knock knock-remedy})]
    (cond
      (not invite-ok) paced
      (not reentry-ok) paced
      (= ::refused model) model-refused
      :else
      (if-some [row (members/bind-agent! eng invite-token)]
        ;; the standing rotation at bind (waymark-53u): best-effort —
        ;; the door's guards decide (an invite-born guest is refused
        ;; by the durable guard and the response simply carries no
        ;; way home; a durable agent walks away holding one)
        (let [reentry (members/rotate-reentry! eng (:id row))]
          (session-response rp {:id (:id row)
                                :type :agent
                                :roles (set (get-in row [:data :roles]))
                                :display (or (get-in row [:data :display])
                                             (:id row))
                                :model model}
                            (when reentry {:reentry reentry})))
        (if-some [row (members/spend-reentry! eng body-token)]
          (let [principal (t/principal
                           {:id (:id row)
                            :type :agent
                            :roles (set (get-in row [:data :roles]))
                            :display (or (get-in row [:data :display])
                                         (:id row))
                            :model model})
                grant (some-> (grants/standing-grant-for eng (:id row))
                              (as-> g (grants/accept-as-audience!
                                       eng g principal)))
                ;; homecoming rotates (waymark-53u): the spent token
                ;; nulled on the way in, a fresh one minted on the way
                ;; out — the standing agent's loop closes with no
                ;; human hand, and the mint is audited like any other
                reentry (members/rotate-reentry! eng (:id row))]
            (session-response rp principal
                              (cond-> nil
                                (and grant (= :accepted (:state grant)))
                                (assoc :grant (:id grant))
                                reentry
                                (assoc :reentry reentry))))
          (problem 404 "Not found" "No standing invitation."
                   {:knock knock-remedy}))))))

(defn- agent-renew
  "POST /auth/agent/renew — possession of a LIVE session renews it
  (the sliding capability); anything else is the honest 401, and a
  fresh invitation is the human's to hand out. A living AGENT also
  keeps its way home fresh (waymark-53u): the standing re-entry
  credential rotates when past half its life — so a renew loop that
  ticks hourly writes the member row every few days, not every tick
  — and the response carries the new token through the same one-time
  seam the bind uses. Best-effort: a refusal (a guest, a human
  session) is a quiet nil and the renewal stands alone.

  The renew is a declaration door too (spec-seat.md R-9.4): a
  `model` in the body (or the query) re-declares which model runs
  this session from here on, so a harness that swaps models mid-leash
  says so at the next tick. Declaring nothing carries the live
  session's own claim forward — a renewal is a slide, not an amnesia,
  and the ticking leash keeper that sends no body keeps what it had."
  [eng oidc req]
  (let [declared (declared-model (or (:model (body-claims req))
                                     (get (query-params req) "model")))]
    (if (= ::refused declared)
      model-refused
      (if-some [principal (resolve-session oidc req)]
        (let [principal (cond-> principal
                          declared (assoc :model declared))
              reentry (when (= :agent (:type principal))
                        (members/rotate-reentry-when-stale!
                         eng (:id principal)))]
          (session-response (:rp oidc) principal
                            (when reentry {:reentry reentry})))
        (problem 401 "Unauthenticated"
                 "No live session rides this request — renewal is for the living.")))))

;; ── the wrap engine/start! composes ─────────────────────────────────

(defn guest-landing
  "Where the guest door sends an arrival: an outside party (spec-teams
  §7) to the link page — the rows that name them and their doors —
  every other guest to the house's home."
  [member]
  (if (= "outside" (str (get-in member [:data :actor_type])))
    "/#/api/-/named"
    "/"))

(defn- guest-entry
  "GET /auth/guest?invite=TOKEN — the magic link, browser-shaped: the
  human mints a member + a grant scoped to exactly what a visitor
  needs, and texts them one URL. First arrival binds (the
  credential-less bind) and ACCEPTS the standing grant as its
  audience; the session minted carries the grant id, so the visitor
  lands already scoped — no header to know, no panel to find. While
  that grant stays live the SAME link re-admits its holder (a lapsed
  cookie is not a lapsed welcome — the link is the credential for
  its window, deliberately); the grant dead or absent, the link is
  dark: one identical 404, before anything binds, saying nothing.

  The guest member rides actor_type agent — the leash-by-default
  type: even a shed session-grant falls to the bootstrap surface,
  never to full sight."
  [eng oidc req]
  (let [rp (:rp oidc)
        token (get (query-params req) "invite")
        dark (problem 404 "Not found" "No standing invitation."
                      {:knock knock-remedy})
        admit (fn [member]
                (let [principal (t/principal
                                 {:id (:id member) :type :agent
                                  :display (get-in member [:data :display])})
                      grant (some-> (grants/standing-grant-for eng (:id member))
                                    (as-> g (grants/accept-as-audience!
                                             eng g principal)))]
                  (if-not (and grant (= :accepted (:state grant)))
                    dark
                    (let [{:keys [exp token]} (mint-session
                                               rp principal
                                               {:grant (:id grant)})]
                      {:status 302
                       :headers {"Location" (guest-landing member)
                                 "Set-Cookie" (set-cookie
                                               rp (:cookie-name rp) token
                                               (- exp (now-secs)) "/")}
                       :body ""}))))]
    (cond
      ;; first arrival: the grant must stand BEFORE the token spends —
      ;; a link minted without its grant stays unspent, not half-used
      (some? (members/invited-by-token eng token))
      (if (nil? (grants/standing-grant-for
                 eng (:id (members/invited-by-token eng token))))
        dark
        (if-some [member (members/bind-agent! eng token)]
          (admit member)
          dark))

      ;; the return path: the same link, while the grant lives
      :else
      (if-some [member (members/re-enterable-by-token eng token)]
        (admit member)
        dark))))

(defn- ui-redirect?
  "An anonymous HTML GET on the ui: a browser that should be sent to
  login, not shown a 401 problem. API requests keep honest 401s —
  the Accept header is the tell. The session is RESOLVED, not merely
  present: a stale or tampered cookie must bounce to login, not
  slip past the door because it exists."
  [oidc req]
  (and (:login-redirect? (:rp oidc))
       (or (= "/" (:uri req))
           (str/starts-with? (:uri req) "/api/-/ui"))
       (some-> (get-in req [:headers "accept"]) (str/includes? "text/html"))
       (nil? (get-in req [:headers "authorization"]))
       (nil? (resolve-session oidc req))))

(defn- login-bounce [req]
  ;; the WHOLE address rides along — path and query; a deep link
  ;; (?follow=…) must survive the bounce or every link a knocking
  ;; agent hands its human dies on a cold browser (waymark-0hh). The
  ;; fragment never reaches a server; browsers carry it across the
  ;; 302 chain themselves.
  {:status 302
   :headers {"Location" (str "/auth/login?return-to="
                             (url-encode
                              (str (:uri req)
                                   (when-some [q (:query-string req)]
                                     (str "?" q)))))}
   :body ""})

(defn- credentialed?
  "Does a credential ride this request at all? A Bearer header counts
  by SHAPE — `Bearer <token>` — not mere presence: wrap-identity only
  judges headers the bearer resolver matches, so a malformed or empty
  Authorization would otherwise fall through to anonymous and slip
  the gate entirely. Shaped-but-invalid still gets its honest 401
  from verification. Dev headers deliberately do NOT count: a header
  anyone can type is not a credential."
  [oidc req]
  (or (some? (some->> (get-in req [:headers "authorization"])
                      (re-matches #"(?i)bearer\s+\S+")))
      (some? (resolve-session oidc req))))

(defn- refuse-anonymous
  "The require-auth gate's no: browsers (an HTML GET) go to login,
  everything else gets the honest 401 — carrying the engine's one
  challenge (oidc/challenge), so an OAuth-capable client learns where
  to log in from the refusal itself."
  [oidc req]
  (if (and (= :get (:request-method req))
           (some-> (get-in req [:headers "accept"])
                   (str/includes? "text/html")))
    (login-bounce req)
    (assoc-in (problem 401 "Unauthenticated"
                       "This engine requires a credential — Authorization: Bearer, or the session cookie /auth/login mints.")
              [:headers "WWW-Authenticate"]
              (oidc/challenge oidc))))

(defn wrap
  "The ring wrap engine/start! composes: the three /auth doors in
  front, everything else through to the engine. No :rp config = the
  identity wrap, untouched. :rp {:require-auth? true} closes the
  whole surface to anonymous requests — only the /auth doors stay
  open (compose the health probe OUTSIDE this wrap)."
  [eng]
  (let [oidc (:oidc eng)
        rp (:rp oidc)]
    (fn [handler]
      (if (nil? rp)
        handler
        (fn [req]
          (let [get? (= :get (:request-method req))
                post? (= :post (:request-method req))]
            (cond
              (and get? (= (:uri req) "/auth/login")) (login oidc req)
              (and get? (= (:uri req) "/auth/callback")) (callback eng oidc req)
              (and get? (= (:uri req) "/auth/logout")) (logout oidc req)

              ;; the agent doors: an invite link is the whole key, and
              ;; a live session renews itself
              (and post? (= (:uri req) "/auth/agent"))
              (agent-session eng oidc req)
              (and post? (= (:uri req) "/auth/agent/renew"))
              (agent-renew eng oidc req)

              ;; the magic link (guest-entry): browser-shaped, and
              ;; open by the same logic as the invite doors — it
              ;; exists precisely for a visitor holding nothing else
              (and get? (= (:uri req) "/auth/guest"))
              (guest-entry eng oidc req)

              ;; the welcome document is token-gated BY DESIGN (the
              ;; invite is the secret; router.clj welcome-doc) — the
              ;; gate must not close what the link exists to open
              (and get? (= (:uri req) "/api/-/welcome")) (handler req)

              ;; the knock (self-service invite, router.clj
              ;; agent-invite-*): exists precisely for the principal
              ;; that holds nothing yet — the gate must not close the
              ;; door whose whole purpose is arriving without a key.
              ;; What a knock can DO is paced and inert by design
              ;; (members/knock!): unclaimed :invited rows, nothing
              ;; more.
              (contains? #{"/agentInvite" "/api/-/agent-invite"}
                         (:uri req))
              (handler req)

              ;; the transcript door (docs/spec-transcript.md R-5.1):
              ;; a hook in a cloud run holds no bearer and must hold
              ;; none, and the key in its header is the whole
              ;; credential — 128 random bits that answer for one
              ;; transcript's lines and nothing else, compared in
              ;; constant time behind the door. POST only: the door
              ;; has no other method, and nothing else here opens.
              (and post? (= (:uri req) "/api/-/sittings/transcript"))
              (handler req)

              ;; the inbox door (spec-seat.md R-12.38), the transcript
              ;; door's sibling: a cloud session tails its seat's inbox
              ;; with its sitting's inbox key and holds no bearer. The
              ;; key answers for one open sitting and reads only what
              ;; its grant reads. GET only, as the door has no other.
              (and get? (= (:uri req) "/api/-/sittings/inbox"))
              (handler req)

              ;; the close, the transcript door's sibling (spec-seat.md
              ;; R-12.17): the same hook closes its own sitting with
              ;; the same transcript key, or a standing seat key, and
              ;; the door refuses anything else with one sentence.
              ;; POST only, as above; the tally stays behind the gate.
              (and post? (= (:uri req) "/api/-/sittings/close"))
              (handler req)

              ;; the usage report, the close's sibling (spec-spend.md
              ;; §3): the same hook reports each turn's cumulative
              ;; counts with the same key, through `report_usage`.
              ;; POST only, as above.
              (and post? (= (:uri req) "/api/-/sittings/usage"))
              (handler req)

              ;; a pull runner link's two doors (pull-mode epic
              ;; 54360702, piece 1b, routes/runner_links.clj): a
              ;; localfire holds no bearer, and the link's token in its
              ;; Waymark-Runner-Token header is the whole credential,
              ;; compared in constant time behind the door, which
              ;; answers 401 itself. GET the fires, POST one's answer.
              (or (and get? (some? (re-matches #"/api/-/runner-links/[^/]+/fires"
                                               (str (:uri req)))))
                  (and post? (some? (re-matches #"/api/-/runner-links/[^/]+/fires/[^/]+"
                                                (str (:uri req))))))
              (handler req)

              ;; a relay's routes (docs/spec-relay.md,
              ;; routes/relays.clj): a relay holds no bearer, and its
              ;; Ed25519 signature over the request is the whole
              ;; credential, judged behind the door, which answers 401
              ;; itself. Any method: piece 2 adds the posts. A peer's
              ;; routes are judged the same way (spec-peering R-2.1).
              (some? (re-matches #"/api/-/(relays|peers)/[^/]+/.+" (str (:uri req))))
              (handler req)

              ;; the MCP door on the same token (ticket 9ef6e515): a run
              ;; a localfire starts from a pulled fire holds no bearer,
              ;; and the door itself judges the token in constant time,
              ;; answers 401 for a wrong or dark one, and lets the run
              ;; in as nobody until it sits. A bearer goes the bearer's
              ;; way.
              (and (or get? post?) (= (:uri req) "/api/-/mcp")
                   (some? (get-in req [:headers "waymark-runner-token"]))
                   (nil? (get-in req [:headers "authorization"])))
              (handler req)

              ;; the key check (spec-seat.md § 16): the caller is a
              ;; service, not a member, and holds no bearer. The secret
              ;; of an active subscription in its header is the whole
              ;; credential, compared in constant time behind the door,
              ;; which answers 401 itself and reads no seat without it.
              ;; Behind the gate the door could never answer: the gate
              ;; refused the inbox before its secret was read. POST only.
              (and post? (= (:uri req) "/api/-/seats/verify"))
              (handler req)

              ;; an integration's receiver (docs/spec-integrations.md
              ;; § 3, routes/integrations.clj): the source is no
              ;; principal of the house and holds no bearer. Its
              ;; signature over the body is the whole credential,
              ;; judged in integrations/receive!, which refuses an
              ;; unsigned or mis-signed body itself and stores nothing.
              ;; POST to one name only: the firehose GET /api/-/events
              ;; and a row's /-/events stay behind the gate.
              (and post? (some? (re-matches #"/api/-/events/[^/]+"
                                            (str (:uri req)))))
              (handler req)

              ;; OAuth discovery (routes/mcp.clj, RFC 9728): the
              ;; document that tells an anonymous client where to stop
              ;; being anonymous. Closing it behind the gate would make
              ;; the 401's own resource_metadata pointer a dead end.
              (and get? (str/starts-with? (:uri req)
                                          "/.well-known/oauth-protected-resource"))
              (handler req)

              ;; …and the engine's own authorization-server metadata and
              ;; client registration (oidc/authorization-server): a
              ;; connector registers before it has anyone to sign in
              (and get? (contains? #{"/.well-known/oauth-authorization-server"
                                     "/.well-known/openid-configuration"}
                                   (:uri req)))
              (handler req)

              (and post? (contains? #{oidc/registration-path oidc/token-path}
                                    (:uri req)))
              (handler req)

              ;; …and the sign-in it carries to the provider: the person
              ;; arrives from Claude with no session, by definition
              (and get? (contains? #{oidc/authorize-path oidc/callback-path}
                                   (:uri req)))
              (handler req)

              (and (:require-auth? rp) (not (credentialed? oidc req)))
              (refuse-anonymous oidc req)

              (and get? (ui-redirect? oidc req)) (login-bounce req)

              :else (handler req))))))))

(defn wrap-handler
  "The engine/start! :wrap-handler an app composes in one move: wrap's
  /auth doors and require-auth gate, with the orchestrator's health
  probe OUTSIDE the gate — a liveness check carries no credential and
  must not need one, so GET /healthz answers 200 to the anonymous
  before the gate can refuse it. The probe tells liveness only: the
  process is up and serving — never authenticated state. No :oidc
  :rp config = the probe alone in front of the untouched handler. A
  quiet engine (server/quiet) answers {ok: true, quiet: true} as JSON
  instead, so a check of green can see it is quiet."
  [eng & [{:keys [health-path] :or {health-path "/healthz"}}]]
  (let [auth (wrap eng)
        probe (if (quiet/quiet? eng)
                {:status 200
                 :headers {"Content-Type" "application/json"}
                 :body (wire/write-json {:ok true :quiet true})}
                {:status 200
                 :headers {"Content-Type" "text/plain"}
                 :body "ok"})]
    (fn [handler]
      (let [inner (auth handler)]
        (fn [req]
          (if (and (= :get (:request-method req))
                   (= health-path (:uri req)))
            probe
            (inner req)))))))
