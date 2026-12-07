(ns waymark10.peer-dev
  "The peer UI-drive engines: two engines in one JVM, each on its own
  memory store (no database), paired in direct mode as
  peering_mount_test pairs them. The laptop serves and publishes its
  `ticket` kind; the hosted engine mounts it as peer `laptop`, which
  Colton owns, and serves the UI on `port`. The laptop answers on
  port + 1 as well, so the drive reads its log straight from it. The
  boot seeds three laptop tickets: one the drive completes, one whose
  title holds a script tag and a Markdown link, and one the drive
  scraps through the confirm door (ticket af4af217).

    clojure -Sdeps '{:aliases {:fx {:extra-paths [\"test\"]}}}' -M:fx \\
      -e \"(do ((requiring-resolve 'waymark10.peer-dev/start!) 8126) nil) @(promise)\""
  (:require [org.httpkit.server :as http]
            [waymark10.resource :as r]
            [waymark10.server.engine :as engine]
            [waymark10.server.invoke :as inv]
            [waymark10.server.peering.address :as address]
            [waymark10.server.peering.asks :as asks]
            [waymark10.server.peering.remote :as remote]
            [waymark10.server.peers :as peers]
            [waymark10.server.store :as store]
            [waymark10.server.store.memory :as memory]
            [waymark10.types :as t]))

(def ^:private colton (t/principal {:id "colton" :display "Colton"}))

(def ^:private sam (t/principal {:id "sam" :display "Sam"}))

(def scrap-sentence
  "The laptop's ticket is scrapped for good.")

(def ^:private scope [{:kind "ticket" :actions ["complete" "scrap"]}])

(def ^:private ticket
  (r/resource
   {:kind :ticket
    :plural "tickets"
    :states [:open :done :scrapped]
    :initial :open
    :terminal #{:done :scrapped}
    :summary "{data.title} · {state}"
    :schema [:map [:title [:string {:min 1 :max 200}]]]
    :filterable {:state #{:eq :in}}
    :actions
    {:complete {:from #{:open} :to :done
                :safety {:idempotent true :reversible false :confirm false
                         :one-way "Completing is acknowledged."}
                :display {:label "Complete" :order 1 :description "Complete this ticket"}}
     :scrap {:from #{:open} :to :scrapped
             :safety {:idempotent true :reversible false :confirm true
                      :consequence scrap-sentence}
             :display {:label "Scrap" :order 2 :description scrap-sentence}}}}))

(def ^:private note
  (r/resource
   {:kind :note
    :plural "notes"
    :states [:open :done]
    :initial :open
    :terminal #{:done}
    :summary "{data.title} · {state}"
    :schema [:map [:title [:string {:min 1 :max 200}]]]
    :filterable {:state #{:eq :in}}
    :actions
    {:complete {:from #{:open} :to :done
                :safety {:idempotent true :reversible false :confirm false
                         :one-way "Completing is acknowledged."}
                :display {:label "Complete" :order 1 :description "Complete this note"}}}}))

(defn- grant!
  "A live grant of `scope` on `eng` for `p`."
  [eng p scope]
  (let [g (:row (inv/create! eng :grant {:audience (:id p) :scope scope} {:principal sam}))]
    (inv/invoke! eng :grant (str (:id g)) :accept {} {:principal p})))

(defn- address-engine!
  "An engine at http://localhost:`port`, which is its public address
  (pairing by address, R-1.30a): served there, and reachable there in
  the JVM."
  ([port] (address-engine! port [ticket]))
  ([port resources]
   (let [url (str "http://localhost:" port)
         eng (engine/engine {:storage (memory/storage) :resources resources
                             :peering {:public-url url}})]
     (swap! peers/handlers assoc url (engine/handler eng))
     (engine/start! eng port)
     eng)))

(defn- live-serving
  "The ids of the peer rows on `eng` that serve and are live."
  [eng]
  (let [st (:storage eng)]
    (for [row (store/with-tx st #(store/query-rows st % :peer {} {:limit 50}))
          :when (and (= "live" (some-> (:state row) name))
                     (true? (get-in row [:data :serve])))]
      (str (:id row)))))

(defn start-address!
  "Two engines with public addresses and no peer, for the drive to
  connect with the form on each (ticket c00f64b9): east on `port`, west
  on port + 1. West holds one ticket. Colton holds no grant on either:
  a person with no grant is judged by role, the whole engine here, so
  the form shows on each and west's serve is within what Colton holds
  (a grant would narrow Colton to it and hide the create). Each 2 s,
  each engine says its hellos and publishes its
  surface to each live peer it serves; publish! sends only when the
  other engine has not yet taken that surface, so a push refused while
  the other side was not yet live is sent again."
  [port]
  (let [east (address-engine! port)
        west (address-engine! (inc port))]
    (inv/create! west :ticket {:title "Water the west garden"} {:principal colton})
    (future
      (while true
        (Thread/sleep 2000)
        (doseq [eng [east west]]
          (try (address/greet-each! eng)
               (doseq [id (live-serving eng)]
                 (remote/publish! eng id))
               (catch Exception e (println "address:" (ex-message e)))))))
    (println (str "east engine: http://localhost:" port "/api/-/ui"))
    (println (str "west engine: http://localhost:" (inc port) "/api/-/ui"))
    [east west]))

(defn start-asks!
  "Two more engines with public addresses and no peer, for the drive's
  stories of the ask (ticket 76df9f14): east on `port`, west on port +
  1, each with `ticket` and `note`. West holds one of each. Each 2 s,
  each engine says its hellos, publishes its surface to each live peer
  it serves, and sends its ask again while the other engine has not
  answered it or holds it for its person (asks/sweep!, the minute tick
  of a deployment)."
  [port]
  (let [east (address-engine! port [ticket note])
        west (address-engine! (inc port) [ticket note])]
    (inv/create! west :ticket {:title "Water the west garden"} {:principal colton})
    (inv/create! west :note {:title "Mind the west gate"} {:principal colton})
    (future
      (while true
        (Thread/sleep 2000)
        (doseq [eng [east west]]
          (try (address/greet-each! eng)
               (doseq [id (live-serving eng)]
                 (remote/publish! eng id))
               (asks/sweep! eng)
               (catch Exception e (println "asks:" (ex-message e)))))))
    (println (str "ask east engine: http://localhost:" port "/api/-/ui"))
    (println (str "ask west engine: http://localhost:" (inc port) "/api/-/ui"))
    [east west]))

(defn start!
  "Pair the two engines, seed the laptop's tickets and serve both:
  the hosted engine on `port`, the laptop on port + 1. A hello every
  30 s keeps the laptop seen while the drive runs."
  [port]
  (let [hosted-url (str "http://localhost:" port)
        laptop-url (str "http://localhost:" (inc port))
        hosted (engine/engine {:storage (memory/storage) :resources [ticket]})
        laptop (engine/engine {:storage (memory/storage) :resources [ticket]})
        _ (swap! peers/handlers assoc
                 hosted-url (engine/handler hosted)
                 laptop-url (engine/handler laptop))
        h (#(assoc (:row %) :answer (:answer %)) (inv/create! hosted :peer {:name "laptop" :mount true :serve false
                                           :url laptop-url}
                             {:principal colton}))
        _ (grant! laptop colton scope)
        l (:row (inv/create! laptop :peer {:name "hosted" :url hosted-url
                                           :pairing_code (get-in h [:answer :pairing_code])
                                           :mount false :serve true :serve_scope scope}
                             {:principal colton}))
        lid (str (:id l))
        seed! (fn [title]
                (str (:id (:row (inv/create! laptop :ticket {:title title}
                                             {:principal colton})))))
        ids {:complete (seed! "Fix the gate")
             :markup (seed! "<script>window.__peerPwned = 1</script> see [the gate](https://evil.example/)")
             :scrap (seed! "Drop the old router")}]
    (inv/invoke! laptop :peer lid :approve {} {:principal colton})
    (remote/publish! laptop lid)
    (start-address! (+ port 2))
    (start-asks! (+ port 4))
    (http/run-server (engine/handler laptop) {:port (inc port) :legacy-return-value? false})
    (engine/start! hosted port)
    (future
      (while true
        (Thread/sleep 30000)
        (try (peers/hello! laptop lid)
             (catch Exception e (println "hello:" (ex-message e))))))
    (println (str "hosted engine: " hosted-url "/api/-/ui"))
    (println (str "laptop engine: " laptop-url))
    (println (str "seeded: " (pr-str ids)))
    hosted))
