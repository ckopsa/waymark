(ns waymark10.server.mcp-client
  "The three MCP clients an `mcp_server` row can hold (docs/spec-mcp-
  servers.md R-3), and nothing about rows or grants.

  A client is one function, (fn [method params]) → the JSON-RPC
  :result, and it throws an `unreachable` problem when the server did
  not answer. Each client wears two functions as metadata:

  • `::close` stops it (a stdio client kills its process);
  • `::dead?` says whether the failure that just happened is the
    kind the row must go dark for. A problem that carries its own
    verdict (`judged`) is judged by that, whoever called since: an
    http row's calls run side by side. The http client answers true on
    every failure: a server that did not answer over the wire is
    dark until a person marks it live (R-8). The stdio client
    answers true only after `max-deaths` deaths inside one window,
    because a process that died once is restarted, not abandoned.

  THE HTTP AND STDIO CLIENTS live in the `mcpclient` library
  (mcpclient/, `mcpclient.core`), on the JDK and jsonista alone, so
  localfire can require them too. Here they are wrapped as this
  engine's (`engine-client`): the library's plain `unreachable`
  becomes the 502 problem below, carrying what the server said and the
  client's verdict, and `*call-timeout-ms*` reaches the library's bound.
  The http client's `headers-fn` is called on every request so an
  authorization header is read from the environment at call time and
  never held (R-9).

  THE RELAY CLIENT puts the call on a relay's queue and waits for the
  answer the relay posts (`relay-client`, docs/spec-relay.md §4). It
  never marks a row dark: a relay that is away is the relay's, read
  from its `seen_at`, and not the server's.

  `with-timeout` bounds any client that has no timeout of its own
  (the in-process fake the tests register): the call runs on a
  future, and the caller gets `unreachable` when the future has not
  answered in time (R-12). `*call-timeout-ms*` stretches that bound
  for the calls made inside its binding, on every client at once."
  (:require [mcpclient.core :as mcp]
            [waymark10.server.problems :as p]
            [waymark10.server.relay-calls :as relay-calls]
            [waymark10.time :refer [instant-of]])
  (:import (clojure.lang ExceptionInfo)
           (java.time Instant)))

(set! *warn-on-reflection* true)

(def ^:dynamic *call-timeout-ms*
  "The bound for the calls made inside its binding, in place of the
  client's own `timeout-ms`; nil keeps the client's. A caller that
  knows its one call is slow (the sit's bench prepare) binds it, and
  every other caller keeps the bound the row's client was built with."
  nil)

(defn- timeout-of
  "The bound of this call: `*call-timeout-ms*` when it is bound, else
  the client's own."
  [timeout-ms]
  (long (or *call-timeout-ms* timeout-ms)))

;; ── the refusal ─────────────────────────────────────────────────────

(defn saying
  "The same problem, carrying what the server itself said when it
  refused: `words` is {:sentence :context}, the server's own sentence
  and the engine's short account of where it read it. The words ride
  the problem's cause and not its data, because a problem's data is
  its wire body. nil words answer the problem as it came."
  [problem words]
  (if words
    (ex-info (ex-message problem) (ex-data problem)
             (ex-info (str (:sentence words)) {::said words}))
    problem))

(defn said
  "What the server itself said on the refusal `e`, as `saying` put it
  there: {:sentence :context}, or nil when it said nothing."
  [e]
  (some-> e ex-cause ex-data ::said))

(defn unreachable
  "The 502 every client throws when the server did not answer. The
  type keeps the name `gate-unreachable` the surface has always
  spoken, so a caller that reads it reads the same word. `words` is
  what the server itself said, when it said anything (`saying`)."
  ([detail] (unreachable detail nil))
  ([detail words]
   (saying
    (p/problem :gate-unreachable 502 "Server unreachable"
               {:detail (str "The server did not answer this engine: " detail
                             " Nothing was read and nothing was done; the"
                             " grant was judged here either way.")})
    words)))

(defn- judged
  "The same problem, carrying the client's own verdict on it: `fatal`
  says whether the row must go dark for this failure. The verdict
  rides the problem's cause, beside what the server said (`saying`),
  so the call that failed is judged by what it threw and not by state
  another call may have written since."
  [problem fatal]
  (let [c (ex-cause problem)]
    (ex-info (ex-message problem) (ex-data problem)
             (ex-info (str (some-> c ex-message))
                      (assoc (some-> c ex-data) ::fatal (boolean fatal))))))

(defn dead?
  "Should the row go dark for the failure this client just had? `e` is
  the problem the call threw: the verdict its client put on it
  (`judged`) answers. A problem with no verdict, and no problem at
  all, ask the client about its last failure."
  ([client] (dead? client nil))
  ([client e]
   (let [d (some-> e ex-cause ex-data)]
     (cond
       (contains? d ::fatal) (boolean (::fatal d))
       :else (if-some [f (::dead? (meta client))] (boolean (f)) true)))))

(defn close!
  "Stop a client. A client with nothing to stop ignores it."
  [client]
  (when-some [f (::close (meta client))] (f))
  nil)

;; ── the library's clients, as this engine's ──────────────────────────

(defn- problem-of
  "The refusal a call to a library client threw, as this engine's: the
  library's `unreachable` becomes the 502 above with the same detail,
  carrying what the server said and the client's verdict on it; any
  other throw answers as it came."
  [e]
  (if-some [detail (mcp/unreachable-detail e)]
    (let [problem (unreachable detail (mcp/said e))
          fatal (mcp/verdict e)]
      (if (some? fatal) (judged problem fatal) problem))
    e))

(defn- engine-client
  "`client`, a caller the library built, as this engine's: it throws
  `problem-of`'s refusals, `*call-timeout-ms*` bounds its calls when
  it is bound, and it wears `m` as its metadata."
  [client m]
  (with-meta
    (fn rpc [method params]
      (try
        (binding [mcp/*call-timeout-ms* (or *call-timeout-ms*
                                            mcp/*call-timeout-ms*)]
          (client method params))
        (catch ExceptionInfo e
          (throw (problem-of e)))))
    m))

(defn- worn
  "The metadata this engine reads off a library client: `dead?` and
  `close!` ask the library's own."
  [client]
  {::dead? (fn [] (mcp/dead? client))
   ::close (fn [] (mcp/close! client))})

(defn http-client
  "A JSON-RPC caller over streamable HTTP (`mcpclient.core/http-client`):
  (fn [method params]) → the :result. `headers-fn` answers the extra
  request headers on every call (nil for none). A JSON-RPC error or a
  transport failure surfaces as the 502 problem, and a refusal the
  server put a sentence on carries it (`said`)."
  ([url] (http-client url nil))
  ([url opts]
   (let [c (mcp/http-client url opts)]
     (engine-client c (worn c)))))

(defn stdio-client
  "A JSON-RPC caller over a child process's stdin and stdout
  (`mcpclient.core/stdio-client`): (fn [method params]) → the :result.

  `timeout-ms` bounds one call. `max-deaths` inside `window-ms` is
  when `dead?` starts answering true; the row's caller marks the row
  dark then, and `close!` kills what is left."
  [opts]
  (let [c (mcp/stdio-client opts)]
    (engine-client c (worn c))))

;; ── the timeout every client wears ──────────────────────────────────

(defn with-timeout
  "The same client, with every call bounded by `timeout-ms`
  (`mcpclient.core/with-timeout`): a call that has not answered in time
  throws `unreachable`, and the caller is free even when the server is
  hung. The client's own metadata rides along, so `dead?` and `close!`
  still reach it."
  [client timeout-ms]
  (let [m (meta client)
        timed (mcp/with-timeout
                (vary-meta client assoc ::mcp/dead? (::dead? m))
                timeout-ms)]
    (engine-client timed
                   (assoc m ::dead? (fn [] (mcp/dead? timed))))))

;; ── through a relay ───────────────────────────────────────────────────────

(def relay-away-seconds
  "How long ago a relay may have been seen before a call through it
  refuses at once."
  60)

(defn relay-client
  "A JSON-RPC caller through relay `relay` (docs/spec-relay.md §4):
  (fn [method params]) → the :result the relay posted. `relay-fn` reads
  the relay's row afresh on every call, and `now-fn` the engine's
  clock. A relay that is retired, has never connected, or was last
  seen more than `relay-away-seconds` ago refuses at once with
  `unreachable`, and nothing is queued. Otherwise the call goes on the
  relay's queue with the server's name, the method, the params and
  `caller-fn`'s caller, and waits for the answer up to the call's
  bound; a bound that runs out is `unreachable`, and so is an error
  the relay posts, carrying its sentence (`said`).

  `::dead?` answers false, always, and every refusal says so
  (`judged`): away is the relay's, not a state of the server's row."
  [{:keys [relay server relay-fn now-fn caller-fn timeout-ms]
    :or {timeout-ms 30000}}]
  (with-meta
    (fn rpc [method params]
      (let [row (relay-fn)
            nm (or (some-> (get-in row [:data :name]) str not-empty) (str relay))
            refuse! (fn refuse!
                      ([detail] (refuse! detail nil))
                      ([detail words]
                       (throw (judged (unreachable detail words) false))))
            ^Instant now (or (instant-of (when now-fn (now-fn))) (Instant/now))
            ^Instant seen (instant-of (get-in row [:data :seen_at]))]
        (cond
          (nil? row) (refuse! (str "relay " nm " is not known to this engine."))
          (not= "live" (some-> (:state row) name)) (refuse! (str "relay " nm " is retired."))
          (nil? seen) (refuse! (str "relay " nm " has never connected."))
          (.isBefore seen (.minusSeconds now (long relay-away-seconds)))
          (refuse! (str "relay " nm " is away, last seen " seen "."))
          :else nil)
        (let [bound (timeout-of timeout-ms)
              {:keys [id answer]} (relay-calls/offer! relay
                                                      {:server server
                                                       :method method
                                                       :params params
                                                       :caller (when caller-fn (caller-fn))})
              out (deref answer bound ::timeout)]
          (cond
            (identical? ::timeout out)
            (do (relay-calls/forget! id)
                (refuse! (str method " did not come back through relay " nm
                              " in " bound " ms.")))

            (contains? out :error)
            (let [s (str (:error out))]
              (refuse! (str "relay " nm " answered with an error.")
                       {:sentence (subs s 0 (min (count s) (long mcp/sentence-limit)))
                        :context (str "relay " nm ", server " server)}))

            :else (:result out)))))
    {::dead? (constantly false)}))
