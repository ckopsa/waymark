(ns waymark10.read-rule-test
  "A kind-level row read rule (ticket 59a3ff4e): `:read-rule` hides a
  row from an unscoped person and from a grant-holder alike, in a
  query, its total, its facets, a row GET and a history — and shows it
  to the caller the rule admits; and (ticket 84a5e76d) on the as-of
  reads, the bulk where, the worksheet, a measure and in-flight; and
  (ticket 17c700bd) on a live transition, presence and a walk frame.
  Memory storage, the real ring handler, no database."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [waymark10.resource :as r]
            [waymark10.server.collections :as collections]
            [waymark10.server.engine :as engine]
            [waymark10.server.events :as events]
            [waymark10.server.in-flight :as in-flight]
            [waymark10.server.invoke :as inv]
            [waymark10.server.measure :as measure]
            [waymark10.server.presence :as presence]
            [waymark10.server.read-rule :as read-rule]
            [waymark10.server.store.memory :as memory]
            [waymark10.server.walks :as walks]
            [waymark10.server.worksheet :as worksheet]
            [waymark10.server.xlsx :as xlsx]
            [waymark10.types :as t]
            [waymark10.wire :as wire])
  (:import (java.time Instant)))

(def ^:private note
  "A note a `keeper` may keep to themselves: kept, only the keeper
  reads it; unkept, everyone does."
  (r/resource
   {:kind :rr_note
    :plural "rr_notes"
    :states [:open :closed]
    :initial :open
    :terminal #{:closed}
    :summary "{data.name} · {state}"
    :schema [:map
             [:name [:string {:min 1 :max 60}]]
             [:keeper {:optional true} [:maybe [:string {:max 60}]]]]
    :filterable {:state #{:eq :in}}
    :faceted [:state]
    :expected-age {:open 3600}
    :worksheet {:columns [{:field :name}]}
    :read-rule (fn [_eng principal row]
                 (let [k (get-in row [:data :keeper])]
                   (or (nil? k) (= k (:id principal)))))
    :actions
    {:close {:from #{:open} :to :closed
             :safety {:idempotent true :reversible false :confirm false
                      :one-way "A closed note is history."}}}}))

(def ^:private as-owner {"x-waymark-principal" "owner"})
(def ^:private as-keeper {"x-waymark-principal" "keeper"})
(def ^:private as-agent {"x-waymark-principal" "agent-7"
                         "x-waymark-actor-type" "agent"})

(defn- call!
  [eng method uri & {:keys [body query headers]}]
  (let [resp ((engine/handler eng)
              (cond-> {:request-method method :uri uri
                       :headers (merge {"content-type" "application/json"}
                                       (or headers as-owner))}
                query (assoc :query-string query)
                body (assoc :body (wire/write-json body))))
        text (let [b (:body resp)]
               (cond (nil? b) "" (string? b) b :else (slurp b)))]
    (assoc resp :text text
           :doc (when-not (str/blank? text) (wire/read-json text)))))

(defn- id-of [r] (last (str/split (str (get-in r [:doc :self])) #"/")))

(defn- boot
  "An engine with two open notes, one kept by `keeper`: [eng kept-id]."
  []
  (let [eng (engine/engine {:storage (memory/storage) :resources [note]})
        _ (is (= 201 (:status (call! eng :post "/api/rr_notes"
                                     :body {:name "plain"}))))
        kept (call! eng :post "/api/rr_notes"
                    :body {:name "kept" :keeper "keeper"})]
    (is (= 201 (:status kept)) (pr-str (:doc kept)))
    [eng (id-of kept)]))

(defn- wear!
  "Mint and accept a grant over the whole kind for agent-7: its headers."
  [eng]
  (let [minted (call! eng :post "/api/grants"
                      :body {:audience "agent-7"
                             :scope [{:kind "rr_note" :actions []}]})
        _ (is (= 201 (:status minted)) (pr-str (:doc minted)))
        gid (id-of minted)
        accepted (call! eng :post (str "/api/grants/" gid "/-/accept")
                        :headers as-agent)]
    (is (= 200 (:status accepted)) (pr-str (:doc accepted)))
    (assoc as-agent "x-waymark-grant" gid)))

(defn- reads
  "What a caller wearing `headers` reads of the kind and of `kept`."
  [eng headers kept]
  (let [coll (call! eng :get "/api/rr_notes" :headers headers)]
    {:status (:status coll)
     :names (set (map (comp str/lower-case :summary)
                      (get-in coll [:doc :data :items])))
     :total (get-in coll [:doc :data :total])
     :facet (get-in coll [:doc :actions :query :input :properties
                          :state :x-facets :open])
     :get (:status (call! eng :get (str "/api/rr_notes/" kept)
                          :headers headers))
     :history (:status (call! eng :get (str "/api/rr_notes/" kept "/-/history")
                              :headers headers))}))

(deftest a-read-rule-hides-the-row-from-every-caller-it-refuses
  (let [[eng kept] (boot)
        agent (wear! eng)]
    (testing "an unscoped person misses the kept row everywhere"
      (let [s (reads eng as-owner kept)]
        (is (= 200 (:status s)))
        (is (= #{"plain · open"} (:names s)))
        (is (= 1 (:total s)))
        (is (= 1 (:facet s)))
        (is (= 404 (:get s)))
        (is (= 404 (:history s)))))
    (testing "a grant-holder over the whole kind misses it the same"
      (let [s (reads eng agent kept)]
        (is (= 200 (:status s)))
        (is (= #{"plain · open"} (:names s)))
        (is (= 1 (:total s)))
        (is (= 1 (:facet s)))
        (is (= 404 (:get s)))
        (is (= 404 (:history s)))))
    (testing "the caller the rule admits reads both rows"
      (let [s (reads eng as-keeper kept)]
        (is (= #{"plain · open" "kept · open"} (:names s)))
        (is (= 2 (:total s)))
        (is (= 2 (:facet s)))
        (is (= 200 (:get s)))
        (is (= 200 (:history s)))))))

(deftest the-rule-holds-on-the-other-read-paths
  (let [[eng kept] (boot)
        rdef (get (inv/resources eng) :rr_note)
        owner {:id "owner"}
        keeper {:id "keeper"}
        as-of (str "as-of=" (Instant/now))]
    (testing "the as-of collection and the as-of row"
      (let [ids (fn [headers]
                  (let [r (call! eng :get "/api/rr_notes" :query as-of
                                 :headers headers)]
                    (is (= 200 (:status r)) (:text r))
                    (set (map (comp str :id) (get-in r [:doc :data :items])))))]
        (is (= 1 (count (ids as-owner))))
        (is (not (contains? (ids as-owner) kept)))
        (is (contains? (ids as-keeper) kept)))
      (is (= 404 (:status (call! eng :get (str "/api/rr_notes/" kept)
                                 :query as-of :headers as-owner))))
      (is (= 200 (:status (call! eng :get (str "/api/rr_notes/" kept)
                                 :query as-of :headers as-keeper)))))
    (testing "the bulk where"
      (let [ids (fn [p] (set (collections/where-ids eng rdef :close {} nil p 10)))]
        (is (= 1 (count (ids owner))))
        (is (not (contains? (ids owner) kept)))
        (is (contains? (ids keeper) kept))))
    (testing "the worksheet export"
      (let [names (fn [p]
                    (set (map #(nth % 3)
                              (rest (xlsx/read-sheet
                                     (:body (worksheet/export eng rdef {} nil p)))))))]
        (is (= #{"plain"} (names owner)))
        (is (= #{"plain" "kept"} (names keeper)))))
    (testing "in-flight"
      (let [ids (fn [p]
                  (set (map (comp str :id)
                            (mapcat :rows (:groups (in-flight/read-all
                                                    eng nil {:kind "rr_note"} p))))))]
        (is (= 1 (count (ids owner))))
        (is (not (contains? (ids owner) kept)))
        (is (contains? (ids keeper) kept))))
    (testing "a measure counts no transition of a hidden row"
      (is (= 200 (:status (call! eng :post (str "/api/rr_notes/" kept "/-/close")
                                 :body {} :headers as-keeper))))
      (let [slot {:data {:target "rr_note"
                         :measure {:stat "count" :at "transition:close"
                                   :window_seconds 86400 :buckets 1}}}
            n (fn [p] (:value (measure/report eng slot nil p)))]
        (is (== 0 (n owner)))
        (is (== 1 (n keeper)))))))

(deftest the-rule-holds-on-the-streamed-reads
  (let [[eng kept] (boot)
        owner (t/principal {:id "owner"})
        keeper (t/principal {:id "keeper"})
        self (str "/api/rr_notes/" kept)]
    (testing "a live transition, as a walk and the firehose judge it"
      (let [payload {"kind" "rr_note" "self" self "action" "close"}
            evt {:kind :rr_note :resource-id kept}]
        (is (nil? (events/visible-transition
                   nil payload (read-rule/live-shown-fn eng owner))))
        (is (nil? (events/visible-transition
                   {:row? (constantly true)} payload
                   (read-rule/live-shown-fn eng owner))))
        (is (= payload (events/visible-transition
                        nil payload (read-rule/live-shown-fn eng keeper))))
        (is (false? (events/shown-event? (read-rule/live-shown-fn eng owner) evt)))
        (is (true? (events/shown-event? (read-rule/live-shown-fn eng keeper) evt)))))
    (testing "presence and a guided-follow ui frame"
      (is (false? ((presence/self-visible? eng nil owner) self)))
      (is (false? ((presence/self-visible? eng {:row? (constantly true)} owner) self)))
      (is (true? ((presence/self-visible? eng nil keeper) self)))
      (is (true? ((presence/self-visible? eng nil owner) "/api/rr_notes")))
      (let [f {:event "ui" :self self :ui {:dialog {:self self :action "close"}}}]
        (is (nil? (:ui ((presence/ui-redactor eng nil owner) f))))
        (is (= self (get-in ((presence/ui-redactor eng nil keeper) f)
                            [:ui :dialog :self])))))
    (testing "a walk frame"
      (let [walk (fn [p]
                   (:id (:row (inv/create! eng :walk
                                           {:followed "planner" :title "Notes"}
                                           {:principal p}))))
            ow (walk owner)
            kw (walk keeper)
            moved {:type "move" :body {:self self}}
            closed {:type "transition"
                    :body {:kind "rr_note" :self self :action "close"}}]
        (is (nil? (walks/record-frame! eng ow owner nil closed)))
        (is (nil? (walks/record-frame! eng ow owner nil moved)))
        (is (nil? (walks/record-frame! eng ow nil moved))
            "the four-argument call judges the walk's own recorder")
        (is (some? (walks/record-frame! eng kw keeper nil closed)))
        (is (some? (walks/record-frame! eng kw nil moved)))
        (testing "and its export (ticket 2171a429)"
          (inv/invoke! eng :walk (str kw) :seal {} {:principal keeper})
          (let [selves (fn [& exporter]
                         (->> (apply walks/export eng kw nil exporter)
                              str/split-lines
                              rest
                              (map wire/read-json)
                              (keep :self)
                              set))]
            (is (contains? (selves keeper) self))
            (is (not (contains? (selves owner) self)))
            (is (not (contains? (selves) self))
                "the three-argument export judges the rule too")))))))

(deftest a-caller-that-is-not-known-is-judged-by-the-rule
  (let [[eng kept] (boot)
        keeper (t/principal {:id "keeper"})
        self (str "/api/rr_notes/" kept)
        f {:event "ui" :self "/api/rr_notes"
           :ui {:dialog {:self self :action "close"}}}]
    (testing "presence judges the rule for a nil principal"
      (is (false? ((presence/self-visible? eng nil nil) self)))
      (is (true? ((presence/self-visible? eng nil nil) "/api/rr_notes")))
      (is (= "move" (:event ((presence/ui-redactor eng nil nil) f))))
      (is (true? ((presence/self-visible? eng nil presence/every-row) self)))
      (is (= f ((presence/ui-redactor eng nil presence/every-row) f))))
    (testing "a walk export with no exporter leaves the hidden row's dialog out"
      (let [w (str (:id (:row (inv/create! eng :walk
                                           {:followed "planner" :title "Notes"}
                                           {:principal keeper}))))
            _ (is (some? (walks/record-frame!
                          eng w keeper nil
                          {:type "ui" :body (select-keys f [:self :ui])})))
            _ (inv/invoke! eng :walk w :seal {} {:principal keeper})
            lines (fn [text] (mapv wire/read-json (rest (str/split-lines text))))
            dialogs (fn [ls] (keep #(get-in % [:ui :dialog :self]) ls))
            anon (lines (walks/export eng w nil))]
        (is (= ["move"] (mapv :type anon)) (pr-str anon))
        (is (empty? (dialogs anon)))
        (is (= [self] (dialogs (lines (walks/export eng w nil keeper)))))))))
