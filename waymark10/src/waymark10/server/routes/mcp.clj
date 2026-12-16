(ns waymark10.server.routes.mcp
  "The MCP surface's Streamable HTTP transport: one route, two methods.

  POST /api/-/mcp carries a JSON-RPC 2.0 message and gets a JSON
  response — the simple half of MCP's Streamable HTTP transport.

  IT KEEPS A SESSION ID NOW, and only just barely (spec-seat.md
  R-12.14). `initialize` answers an Mcp-Session-Id header and a client
  that sends it back on later messages is recognised; a client that
  sends none is served exactly as it always was, stateless, because
  identity rides the bearer and the surface is the grant's projection.
  The ONE thing the id buys is `waymark_sit`: every session of a
  person's connector is the same delegate on the same bearer, so
  binding a seat to one Routine and not to the person's chats needs
  something that tells the sessions apart, and the id is it. An
  unknown or expired id on any message but `initialize` answers 404,
  which is the protocol's own way of saying start a new session. The
  sessions are engine state, never law: over Postgres a table both
  allocations of a deploy share (waymark10.server.mcp-sessions), so a
  deploy answers no live client 404, and over the in-memory twin the
  engine's :mcp-sessions atom.

  GET /api/-/mcp with `Accept: text/event-stream` is the other half,
  and it carries exactly ONE kind of server-initiated frame:
  notifications/tools/list_changed, pushed when a grant the caller
  wears (or an ask the caller filed) moves — the transition
  dispatcher's own feed, filtered to the caller's leash. It exists
  because the ask-then-approve loop the surface is built around was
  broken at the last step: an agent filed an approval_request from
  inside a session, the person tapped approve within the minute, the
  grant widened at once — and the connector's tool list stayed the
  seven fixed tools until it reconnected, because the client had been
  told the list never changes. Since waymark-912p the tool list IS
  static — the admitted Gate tools are read through waymark_powers,
  live, so an approval needs no re-list at all — and the notice
  remains as the nudge that the powers document is worth reading
  again. Row events stay the SSE doors' business
  (/api/-/events and /api/{plural}/{id}/-/events); a GET without the
  SSE accept still answers 405, saying where the streams are.

  Everything else about the exchange is waymark10.server.mcp: the
  fixed tools, the session map's own fns and the JSON-RPC message
  layer all live there, so a stdio server for a local agent is that
  namespace with a read-line loop, and this file is the only thing it
  would not reuse — `mcp/message` keeps its signature, and the session
  id is minted out here, where the header that carries it is.

  AUTH IS THE ROUTER'S, UNCHANGED. This is a route inside the router's
  own assembly, so `wrap-identity` has already run: the bearer (or the
  RP session, or the invite the agent door minted) resolved a
  principal, the members gate has had its say, and the presented
  X-Waymark-Grant became the visibility that every tool below will
  wear. Nothing here authenticates anybody. It only refuses the
  anonymous — the same 401 `/api/-/grant-check` answers, for the same
  reason: an unnamed caller has no grant to project a surface from,
  and a tool list assembled for nobody is the one thing this surface
  must never serve.

  THE DOOR SAYS WHERE TO LOG IN (docs/spec-connector-door.md). That
  anonymous 401 carries the engine's one WWW-Authenticate challenge
  (oidc/challenge), whose resource_metadata parameter points at the
  RFC 9728 protected-resource document this module also serves — at
  the root well-known address and at the path-inserted spelling for
  this door — naming the authorization server a client should log in
  at. The document is the MCP door's own metadata, which is why it
  lives in this module's static routes: a deployment assembled
  without :mcp has no resource to advertise. Without an external base
  URL (:app-url) there is nothing to name, and the address 404s.

  A PULL RUN COMES IN ON ITS LINK'S TOKEN (ticket 9ef6e515). A run a
  localfire starts from a pulled fire holds no bearer on a hosted
  engine. An anonymous request that presents a live pull runner link's
  token in `Waymark-Runner-Token` (the header the pull doors read) is
  let in as NOBODY: it reads no kind, and every tool but `waymark_sit`
  answers that it must sit first. The sit then binds the session to
  the seat as any sit does, with the link's owner as the person behind
  it, and the session wears the seat's grant. A wrong token, or one of
  a dark or push link, is a 401 without the OAuth challenge."
  (:require [clojure.string :as str]
            [org.httpkit.server :as http]
            [waymark10.server.events :as events]
            [waymark10.server.gate-proxy :as gate]
            [waymark10.server.grants :as grants]
            [waymark10.server.mcp :as mcp]
            [waymark10.server.members :as members]
            [waymark10.server.oidc :as oidc]
            [waymark10.server.problems :as p]
            [waymark10.server.router :as router]
            [waymark10.server.routes.runner-links :as rlr]
            [waymark10.server.runtime :as runtime]
            [waymark10.server.store :as store]
            [waymark10.types :as t]
            [waymark10.wire :as wire]))

(set! *warn-on-reflection* true)

(defn- named-principal!
  [eng req]
  (let [principal (router/principal-of req)]
    (when (or (nil? principal) (= (:id principal) (:id t/anonymous)))
      (throw (p/problem :unauthenticated 401 "Unauthenticated"
                        {:detail (str "The MCP surface is for named principals "
                                      "— present a credential. An agent with "
                                      "none knocks at /agentInvite and reads "
                                      "/api/-/welcome.")
                         ;; the challenge, so an OAuth-capable client
                         ;; starts discovery from the refusal itself
                         :waymark10/headers
                         {"WWW-Authenticate" (oidc/challenge (:oidc eng))}})))
    principal))

(defn- runner-token
  "The pull runner link's token a request presents, or nil."
  [req]
  (some-> (get-in req [:headers rlr/token-header]) str str/trim not-empty))

(def ^:private must-sit
  (str "This session came in on a pull runner link's token and is nobody "
       "until it sits: call waymark_sit first, with the Seat and Key lines "
       "its fire text carries."))

(def ^:private nobody-visibility
  "What a pull run reads before it sits: no kind at all."
  {:kind? (constantly false)})

(defn- caller!
  "Who is calling: {:principal} for a named principal, as it always was.
  An anonymous request with no bearer that presents a runner token is a
  pull run: {:principal anonymous :runner link} on a live pull link
  whose token it is, and otherwise the 401 any bad credential gets —
  without the challenge, which would send the run off to sign a person
  in. Anything else is named-principal!'s refusal."
  [eng req]
  (let [principal (router/principal-of req)
        token (runner-token req)]
    (if (and token
             (nil? (get-in req [:headers "authorization"]))
             (or (nil? principal) (= (:id principal) (:id t/anonymous))))
      (if-some [link (rlr/live-pull-link eng token)]
        {:principal t/anonymous :runner link}
        (throw (p/problem :unauthenticated 401 "Unauthenticated"
                          {:detail (str "The Waymark-Runner-Token header opens "
                                        "no live pull runner link here.")})))
      {:principal (named-principal! eng req)})))

(defn- protected-resource [eng]
  (fn [_req]
    (if-some [doc (oidc/protected-resource (:oidc eng))]
      (router/json-response 200 doc)
      (throw (p/problem :not-found 404 "Not found"
                        {:detail (str "This engine advertises no OAuth "
                                      "protected resource: it runs without an "
                                      "identity provider, or knows no external "
                                      "base URL (WAYMARK10_OIDC_APP_URL).")})))))

(def ^:private no-registration
  (str "This engine answers no OAuth client registration: it runs without "
       "an identity provider, knows no external base URL "
       "(WAYMARK10_OIDC_APP_URL), or names no delegate client for Claude "
       "(WAYMARK10_OIDC_DELEGATE_CLIENTS)."))

(defn- authorization-server [eng]
  (fn [_req]
    (if-some [doc (oidc/authorization-server (:oidc eng))]
      (router/json-response 200 doc)
      (throw (p/problem :not-found 404 "Not found" {:detail no-registration})))))

(defn- register [eng]
  (fn [req]
    (let [o (:oidc eng)]
      (if (oidc/authorization-server o)
        (let [[status body] (oidc/register o (router/read-body req))]
          (router/json-response status body "application/json"
                                {"Cache-Control" "no-store"}))
        (throw (p/problem :not-found 404 "Not found" {:detail no-registration}))))))

(defn- oauth-door
  "One of the engine's authorization-server doors (oidc/authorize,
  oidc/callback, oidc/token): served only where its metadata is."
  [eng door]
  (fn [req]
    (let [o (:oidc eng)]
      (if (oidc/authorization-server o)
        (door o req)
        (throw (p/problem :not-found 404 "Not found" {:detail no-registration}))))))

(def ^:private session-header
  "MCP's own spelling for the response; ring lowercases what a client
  sends, so the READ is \"mcp-session-id\" and the WRITE is this."
  "Mcp-Session-Id")

(defn- unknown-session!
  "MCP's Streamable HTTP contract: a 404 on a message carrying a
  session id the server does not know tells the client to start a new
  session. An expired id and an id from a previous process answer the
  same way, because they mean the same thing."
  []
  (throw (p/problem :not-found 404 "Not found"
                    {:detail (str "This MCP session is not known here; "
                                  "initialize again.")})))

(defn- sitter-session
  "The session a BOUND MCP session runs as (spec-seat.md R-12.15).

  `named-principal!` has already run on the BEARER — the person's
  connector token is what let this request in at all, and nothing here
  weakens that. What changes after it is WHO the request is: the
  sitter's principal replaces the delegate's, and the sitter's own
  visibility replaces the delegate's worn one, so every tool call this
  message makes is the seat's.

  The visibility is resolved exactly as the identity boundary resolves
  an agent's (grants/unscoped-visibility's two branches, spelled here
  because the sitter is not the request's principal): the worn seat
  grant, accepted as the audience on arrival, and the bootstrap
  surface when nothing stands — a sitter whose grant was revoked keeps
  the asking door and nothing else.

  `mind-the-wall!` runs again here, for the sitter's seat. wrap-identity
  already ran it for the bearer, whose visibility cites no seat; R-7.7
  wants the halt written by the request that MET the wall, and this is
  the request."
  [eng bound]
  (let [;; the sitter row's roles, read now rather than frozen at the
        ;; sit: an assignment made after the bind is worn on the next
        ;; call, and one taken away is gone from it
        sitter (let [s (:sitter bound)]
                 (assoc s :roles (members/held-roles eng (:id s))))
        ;; the bound sitting is the calling one: the per-sitting wall
        ;; judges ITS fuel, not the newest sibling's (ticket 8358b658)
        vis (or (grants/worn-visibility eng sitter
                                        (some-> (:sitting bound) str not-empty))
                (grants/bootstrap-visibility eng sitter))]
    (router/mind-the-wall! eng (:seat vis))
    {:principal sitter :visibility vis}))

(defn- origin-of
  "The scheme and host this request arrived under, the router's
  agent-invite reading one door over: a forwarded scheme first, then
  the request's own. An engine that knows its public address better
  says so with [:services :transcripts :public-origin], which the sit
  reads first."
  [req]
  (let [proto (or (get-in req [:headers "x-forwarded-proto"])
                  (some-> (:scheme req) name)
                  "https")
        host (get-in req [:headers "host"] "")]
    (str proto "://" host)))

(defn- rpc-post [eng call gate-rpc]
  (fn [req]
    (let [{:keys [principal runner]} (caller! eng req)
          body (router/read-body req)
          init? (and (map? body) (= "initialize" (str (:method body))))
          ;; ring lowercases a request header; a client that sends none
          ;; is the stateless caller this door has always served, and
          ;; nothing below changes for it
          sid (some-> (get-in req [:headers "mcp-session-id"])
                      str str/trim not-empty)
          entry (when sid (mcp/touch-session! eng sid))
          _ (when (and sid (nil? entry) (not init?)) (unknown-session!))
          minted (when init?
                   (mcp/open-session! eng (mcp/app-declaration (:params body))))
          session (cond-> (cond
                            (:bound entry) (sitter-session eng (:bound entry))
                            ;; a pull run before its sit: nobody, reading
                            ;; nothing, with its link's owner kept for the
                            ;; sit alone
                            runner {:principal principal
                                    :visibility nobody-visibility
                                    :runner-link (str (:id runner))
                                    :runner-owner (some-> (get-in runner [:data :owner])
                                                          str not-empty)}
                            :else {:principal principal
                                   :visibility (router/visibility-of req)})
                    ;; waymark_sit binds THIS session, so it has to know
                    ;; which one it is
                    sid (assoc :mcp-session-id sid)
                    ;; …and which sitting it sat in, so every door call
                    ;; it makes is counted there (ticket f6c8d5ce)
                    (:sitting (:bound entry))
                    (assoc :sitting (str (:sitting (:bound entry))))
                    ;; …and where it arrived: the sit answers the
                    ;; transcript door as an absolute address, because
                    ;; the hook that posts to it has no other way to
                    ;; learn one (docs/spec-transcript.md R-4.2)
                    true (assoc :origin (origin-of req))
                    ;; …and the principal the BEARER resolved: the app tools
                    ;; read the person from it (docs/spec-mcp-apps.md § 2)
                    true (assoc :bearer principal)
                    ;; …and, on a session bound to a sat seat, the person
                    ;; its sitter acts for: the app tools' other person
                    ;; (ticket 7ad0416a)
                    (get-in entry [:bound :sitter :acts-for])
                    (assoc :sat-for (str (get-in entry [:bound :sitter :acts-for])))
                    (:app-ui entry) (assoc :app-ui true)
                    ;; …and the clientInfo it named, which the sit copies
                    ;; onto the sitting (ticket b9f90987) and `app-session?`
                    ;; reads against :app-undeclared-clients
                    (:client-name entry) (assoc :client-name (:client-name entry))
                    (:client-version entry)
                    (assoc :client-version (:client-version entry)))
          with-session (fn [resp]
                         (cond-> resp
                           minted (assoc-in [:headers session-header] minted)))]
      (cond
        ;; JSON-RPC batching left MCP with the 2025-06-18 revision, and
        ;; supporting it here would be inventing a compatibility
        ;; surface nobody asked for.
        (vector? body)
        (with-session
          (router/json-response
           200 {:jsonrpc "2.0" :id nil
                :error {:code -32600
                        :message (str "Batched JSON-RPC is not supported — MCP "
                                      "removed it in " mcp/protocol-version
                                      "; send one message per request.")}}))

        (not (map? body))
        (with-session
          (router/json-response
           200 {:jsonrpc "2.0" :id nil
                :error {:code -32600
                        :message "Expected one JSON-RPC 2.0 object."}}))

        ;; a pull run that has not sat may call waymark_sit and nothing
        ;; else
        (and (:runner-link session)
             (= "tools/call" (str (:method body)))
             (not= "waymark_sit" (str (get-in body [:params :name]))))
        (with-session
          (router/json-response
           200 {:jsonrpc "2.0" :id (:id body)
                :result {:content [{:type "text" :text must-sit}]
                         :isError true}}))

        :else
        (if-some [answer (mcp/message eng call gate-rpc session body)]
          (with-session (router/json-response 200 answer))
          ;; a notification: nothing to say, and the transport says so
          ;; with a status rather than an empty body pretending to be one
          (with-session {:status 202 :headers {} :body ""}))))))

(defn- no-stream
  "A GET that did not ask for the stream: 405, with the sentence that
  says what the door does push and where row events live."
  [_req]
  {:status 405
   :headers {"Content-Type" "application/problem+json" "Allow" "POST, GET"}
   :body (:body (p/->response
                 (p/problem :stream-unavailable 405 "Method not allowed"
                            {:detail (str "This engine speaks MCP over POST. "
                                          "GET with Accept: text/event-stream "
                                          "opens the notice stream, which "
                                          "carries only "
                                          "notifications/tools/list_changed; "
                                          "for row events use the SSE doors at "
                                          "/api/-/events and "
                                          "/api/{plural}/{id}/-/events.")})))})

(defn- wants-stream? [req]
  (some-> (get-in req [:headers "accept"]) str/lower-case
          (str/includes? "text/event-stream")))

(def ^:private stream-headers
  {"Content-Type" "text/event-stream"
   "Cache-Control" "no-cache"
   "X-Accel-Buffering" "no"})

(def ^:private list-changed-frame
  "The one SSE frame this stream ever carries: MCP's spelling is an
  `event: message` whose data is the JSON-RPC message itself."
  (str "event: message\n"
       "data: " (wire/write-json mcp/list-changed) "\n\n"))

(defn- moved-for?
  "Did this transition move the caller's tool list? The log record
  carries the row's address, not the row, so the row is read once
  here — grant transitions are rare, and the read is the same
  load-row the envelope door makes."
  [eng t pid]
  (when (and (contains? #{:grant :approval_request} (:kind t))
             (:resource-id t))
    (let [st (:storage eng)
          row (try (store/with-tx st
                     (fn [tx] (store/load-row st tx (:kind t) (:resource-id t) {})))
                   (catch Exception _ nil))]
      (and row (mcp/grant-moved-for? (:kind t) row pid)))))

(defn- notice-stream
  "The GET stream: subscribe to grant and approval_request transitions
  on the engine's dispatcher, push list_changed for each one that is
  the caller's, heartbeat between. The dispatcher is a fact about a
  started process — a bare handler answers the same 503 the events
  doors do."
  [eng req principal]
  (let [d (or (runtime/surface eng :dispatcher)
              (throw (p/problem :events-unavailable 503 "Event stream unavailable"
                                {:detail (str "This engine is not started; the "
                                              "events dispatcher is not running.")})))
        pid (:id principal)
        hb-ms (:sse-heartbeat-ms eng 15000)
        sub (events/subscribe d {:kinds #{:grant :approval_request}})
        done (atom false)
        cleanup! (fn []
                   (when (compare-and-set! done false true)
                     (events/unsubscribe d sub)))]
    (http/as-channel
     req
     {:on-open
      (fn [ch]
        (http/send! ch {:status 200 :headers stream-headers
                        :body ": stream open\n\n"}
                    false)
        (let [t (Thread.
                 ^Runnable
                 (fn []
                   (try
                     (loop []
                       (let [evt (events/take-event sub hb-ms)]
                         (cond
                           (= ::events/closed evt) nil
                           (nil? evt)
                           (when (and (http/send! ch ": hb\n\n" false)
                                      (events/channel-alive? ch))
                             (recur))
                           (moved-for? eng evt pid)
                           (when (and (http/send! ch list-changed-frame false)
                                      (events/channel-alive? ch))
                             (recur))
                           :else (recur))))
                     (finally (cleanup!))))
                 (str "waymark10-mcp-notice-" (:id sub)))]
          (doto ^Thread t (.setDaemon true) (.start))))
      :on-close
      (fn [_ch _status]
        (cleanup!))})))

(defn- rpc-get
  "GET on the door: the notice stream for a client that asked for it,
  405 for one that did not — both only for a named principal, since
  a stream for nobody would announce nobody's leash."
  [eng]
  (fn [req]
    (let [{:keys [principal runner]} (caller! eng req)]
      ;; a pull run has no leash to announce: 405, the stream refused
      (if (and (wants-stream? req) (nil? runner))
        (notice-stream eng req principal)
        (no-stream req)))))

(defn routes
  "/api/-/mcp — static, and it has to be: three segments under /api is
  /api/{plural}/{id}'s own shape, so mounted after the plural grammar
  this address would be read as row \"mcp\" of a collection named
  \"-\".

  The door is built ONCE per engine, here, rather than per request:
  it is a reitit router over core's routes, and assembling one per
  tool call would make every agent read pay for the routing table."
  [eng]
  (let [call (mcp/door eng)
        ;; the power dispatcher, built ONCE here exactly as
        ;; routes/gate.clj builds its own — gate-proxy/rpc-of over the
        ;; engine's mcp_server rows (spec-mcp-servers), each row holding
        ;; its one client — so a server's session is opened lazily and
        ;; reused across requests rather than re-shaken per message.
        gate-rpc (gate/rpc-of eng)
        ;; the MCP Apps page: a missing fragment fails startup
        _ @mcp/app-page]
    {:module :mcp
     :static [["/api/-/mcp" {:post (rpc-post eng call gate-rpc)
                             :get (rpc-get eng)}]
              ;; RFC 9728, both spellings a client may derive: the root
              ;; document, and the path-inserted one for this door. Root
              ;; addresses are core-static's precedent (/agentInvite)
              ["/.well-known/oauth-protected-resource"
               {:get (protected-resource eng)}]
              ["/.well-known/oauth-protected-resource/api/-/mcp"
               {:get (protected-resource eng)}]
              ;; RFC 8414: the engine is the authorization server a
              ;; registering connector reads (oidc/authorization-server),
              ;; at both addresses a client may try for an issuer with
              ;; no path, and the registration it names
              ["/.well-known/oauth-authorization-server"
               {:get (authorization-server eng)}]
              ["/.well-known/openid-configuration"
               {:get (authorization-server eng)}]
              [oidc/registration-path {:post (register eng)}]
              ;; …and the sign-in it carries through to the provider
              ;; (ticket f7e1722d), so the response's iss is the engine's
              [oidc/authorize-path {:get (oauth-door eng oidc/authorize)}]
              [oidc/callback-path {:get (oauth-door eng oidc/callback)}]
              [oidc/token-path {:post (oauth-door eng oidc/token)}]]}))
