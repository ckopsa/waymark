(ns waymark10.patch-test
  "An edit door takes a patch (ticket 5120da15). On a kind whose edit
  declares :prefill [:title :tags], a caller names only what changes:
  an omitted field keeps its value, a list takes {add, remove}, a stale
  version names the field that moved, a field added later takes its
  default, and a held call carries the diff rather than the row.
  Memory storage, real rows through the engine."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.walk :as walk]
            [waymark10.resource :as r]
            [waymark10.server.engine :as engine]
            [waymark10.server.held-calls :as held]
            [waymark10.server.invoke :as inv]
            [waymark10.server.patch :as patch]
            [waymark10.server.store :as store]
            [waymark10.server.store.memory :as memory]
            [waymark10.types :as t]
            [waymark10.wire :as wire]))

(r/defhandler jot-revise [row inp _ctx]
  ;; wholesale: an omitted optional is cleared
  (update row :data merge {:title (:title inp) :tags (:tags inp) :note (:note inp)}))

(def jot
  (r/resource
   {:kind :jot
    :states [:open :archived]
    :initial :open
    :terminal #{:archived}
    :summary "{data.title} · {state}"
    ;; the retained document is what names a moved field
    :retain {:data true}
    :schema [:map
             [:title [:string {:min 1 :max 40}]]
             [:tags {:optional true} [:maybe [:vector [:string {:max 20}]]]]
             [:note {:optional true} [:maybe [:string {:max 40}]]]]
    :actions
    {:revise {:from #{:open} :to :open
              :input [:map
                      [:title [:string {:min 1 :max 40}]]
                      [:tags {:optional true} [:vector [:string {:max 20}]]]
                      ;; added after the rows were written: never
                      ;; stored, never demanded, its default fills it
                      [:note {:default "none"} [:string {:max 40}]]]
              :edit {:prefill [:title :tags]}
              :safety {:idempotent true :reversible true :confirm false}
              :handler jot-revise}
     :archive {:from #{:open} :to :archived
               :safety {:idempotent true :reversible false :confirm false
                        :one-way "An archived jot rests."}}}}))

(r/defhandler desk-restate [row inp _ctx]
  (update row :data merge (select-keys inp [:title :inbox])))

(def ^:private only-schema
  "The shape of a seat's `inbox`: `only` maps a kind to its actions."
  [:maybe [:map [:only {:optional true}
                 [:map-of :keyword [:vector [:string {:min 1 :max 64}]]]]]])

(def desk
  "A seat in small: an `inbox` whose `only` is a map field."
  (r/resource
   {:kind :desk
    :states [:open :archived]
    :initial :open
    :terminal #{:archived}
    :summary "{data.title} · {state}"
    :retain {:data true}
    :schema [:map
             [:title [:string {:min 1 :max 40}]]
             [:inbox {:optional true} only-schema]]
    :actions
    {:restate {:from #{:open} :to :open
               :input [:map
                       [:title [:string {:min 1 :max 40}]]
                       [:inbox {:optional true} only-schema]]
               :edit {:prefill [:title :inbox]}
               :safety {:idempotent true :reversible true :confirm false}
               :handler desk-restate}
     :archive {:from #{:open} :to :archived
               :safety {:idempotent true :reversible false :confirm false
                        :one-way "An archived desk rests."}}}}))

(r/defhandler shelf-relabel [row inp _ctx]
  (update row :data merge (select-keys inp [:title :labels])))

(def shelf
  "One more kind with a map field, so the rule is not for seats only."
  (r/resource
   {:kind :shelf
    :states [:open :archived]
    :initial :open
    :terminal #{:archived}
    :summary "{data.title} · {state}"
    :retain {:data true}
    :schema [:map
             [:title [:string {:min 1 :max 40}]]
             [:labels {:optional true} [:maybe [:map-of :keyword [:string {:max 20}]]]]]
    :actions
    {:relabel {:from #{:open} :to :open
               :input [:map
                       [:title [:string {:min 1 :max 40}]]
                       [:labels {:optional true} [:maybe [:map-of :keyword [:string {:max 20}]]]]]
               :edit {:prefill [:title :labels]}
               :safety {:idempotent true :reversible true :confirm false}
               :handler shelf-relabel}
     :archive {:from #{:open} :to :archived
               :safety {:idempotent true :reversible false :confirm false
                        :one-way "An archived shelf rests."}}}}))

(def ^:private colton (t/principal {:id "colton" :display "Colton"}))

(defn- world [] (engine/engine {:storage (memory/storage) :resources [jot desk shelf]}))

(defn- born! [eng data]
  (str (:id (:row (inv/create! eng :jot data {:principal colton})))))

(defn- current
  "The row's etag as it stands: an edit is fenced, so every revise
  names the version it read."
  [eng id]
  (let [st (:storage eng)]
    (inv/etag :jot id (:version (store/with-tx st #(store/load-row st % :jot id {}))))))

(defn- revise!
  "The row's data after one revise, asked for as a patch."
  ([eng id body] (revise! eng id body {:if-match (current eng id)}))
  ([eng id body opts]
   (:data (:row (inv/invoke! eng :jot id :revise (assoc body :patch true)
                             (merge {:principal colton} opts))))))

(defn- refusal [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))

(defn- patched!
  "A row's data after one patch through `action`, on any kind, fenced at
  the version it stands at."
  [eng kind id action body]
  (let [st (:storage eng)
        v (:version (store/with-tx st #(store/load-row st % kind id {})))]
    (walk/stringify-keys
     (:data (:row (inv/invoke! eng kind id action (assoc body :patch true)
                               {:principal colton
                                :if-match (inv/etag kind id v)}))))))

(defn- desk! [eng only]
  (str (:id (:row (inv/create! eng :desk {:title "mayor" :inbox {:only only}}
                               {:principal colton})))))

(deftest a-patch-names-only-what-changes
  (let [eng (world)
        id (born! eng {:title "first" :tags ["p" "q"]})]
    (testing "a patch naming only title keeps tags"
      (is (= {:title "second" :tags ["p" "q"]}
             (select-keys (revise! eng id {:title "second"}) [:title :tags]))))
    (testing "a field added later with a default is filled, never demanded"
      (is (= "none" (:note (revise! eng id {:title "third"})))))
    (testing "a list delta appends"
      (is (= ["p" "q" "x"] (:tags (revise! eng id {:tags {:add ["x"]}})))))
    (testing "remove runs first, by whole value, then add"
      (is (= ["q" "x" "y"]
             (:tags (revise! eng id {:tags {:remove ["p"] :add ["y"]}})))))
    (testing "a whole input works as ever"
      (is (= {:title "whole" :tags ["z"] :note "n"}
             (select-keys (revise! eng id {:title "whole" :tags ["z"] :note "n"})
                          [:title :tags :note]))))))

(deftest without-patch-the-input-is-whole
  (let [eng (world)
        id (born! eng {:title "first" :tags ["p" "q"]})
        data (:data (:row (inv/invoke! eng :jot id :revise {:title "second"}
                                       {:principal colton
                                        :if-match (current eng id)})))]
    (testing "an omitted optional is cleared, as today"
      (is (= "second" (:title data)))
      (is (nil? (:tags data))))))

(deftest a-remove-of-an-absent-entry-refuses-patch-miss
  (let [eng (world)
        id (born! eng {:title "first" :tags ["p" "q"]})
        e (refusal #(revise! eng id {:tags {:remove ["nope"] :add ["r"]}}))]
    (is (= :patch-miss (:waymark10/problem e)))
    (is (str/includes? (:detail e) "nope"))
    (testing "and nothing moved"
      (is (= ["p" "q"] (:tags (revise! eng id {})))))))

(deftest a-patch-removes-a-key-of-a-map
  (let [eng (world)
        id (desk! eng {:sitting [] :ticket []})]
    (is (= {"ticket" ["create"]}
           (get-in (patched! eng :desk id :restate
                             {:inbox {:only {:$remove ["sitting"] :ticket ["create"]}}})
                   ["inbox" "only"]))
        "sitting is gone, ticket is set, and the title kept its value")
    (is (= "mayor" (get (patched! eng :desk id :restate {}) "title")))))

(deftest a-removal-of-an-absent-key-refuses-patch-miss
  (let [eng (world)
        id (desk! eng {:ticket []})
        e (refusal #(patched! eng :desk id :restate
                              {:inbox {:only {"$remove" ["change"]}}}))]
    (is (= :patch-miss (:waymark10/problem e)))
    (is (str/includes? (:detail e) "change") (:detail e))
    (is (str/includes? (:detail e) "inbox.only") (:detail e))
    (testing "and nothing moved"
      (is (= {"ticket" []}
             (get-in (patched! eng :desk id :restate {}) ["inbox" "only"]))))))

(deftest a-nested-key-without-a-removal-merges-as-before
  (let [eng (world)
        id (desk! eng {:ticket [] :seat []})]
    (is (= {"ticket" [] "seat" ["park"]}
           (get-in (patched! eng :desk id :restate {:inbox {:only {:seat ["park"]}}})
                   ["inbox" "only"])))))

(deftest a-removal-works-on-a-map-field-of-any-kind
  (let [eng (world)
        id (str (:id (:row (inv/create! eng :shelf {:title "top" :labels {:a "x" :b "y"}}
                                        {:principal colton}))))]
    (is (= {"b" "y" "c" "z"}
           (get (patched! eng :shelf id :relabel {:labels {:$remove ["a"] :c "z"}})
                "labels")))
    (is (= :patch-miss
           (:waymark10/problem
            (refusal #(patched! eng :shelf id :relabel {:labels {:$remove ["a"]}})))))))

(deftest a-held-removal-shows-the-map-without-the-key
  (let [eng (world)
        id (desk! eng {:sitting [] :ticket []})
        row (held/hold-door! eng {:kind :desk :action :restate :id id
                                  :body {:patch true :inbox {:only {"$remove" ["sitting"]}}}
                                  :caller "seat:jotter" :owner "colton"
                                  :why "Stop hearing sittings."
                                  :if-match (inv/etag :desk id 1)})
        change (walk/stringify-keys (get-in row [:data :changes :inbox]))]
    (is (= {"only" {"sitting" [] "ticket" []}} (get change "before")) (pr-str change))
    (is (= {"only" {"ticket" []}} (get change "after")) (pr-str change))))

(deftest the-door-shows-a-key-removal
  (let [input (patch/door-js {:type "object"
                              :properties {:title {:type "string"}
                                           :inbox {:type ["object" "null"]}}}
                             {:edit {:prefill [:title :inbox]}})]
    (is (str/includes? (:description input) "A map field (inbox)"))
    (is (str/includes? (:description input) "{\"patch\": true, \"inbox\": {\"$remove\""))))

(deftest a-stale-version-names-the-moved-field
  (let [eng (world)
        id (born! eng {:title "first" :tags ["p"]})
        read-at (inv/etag :jot id 1)]
    (revise! eng id {:title "moved"})
    (let [e (refusal #(revise! eng id {:tags {:add ["q"]}} {:if-match read-at}))]
      (is (= :stale (:waymark10/problem e)))
      (is (= ["title"] (:moved e)))
      (is (str/includes? (:detail e) "title")))
    (testing "the bare version number is the same fence"
      (is (= :stale (:waymark10/problem
                     (refusal #(revise! eng id {:tags {:add ["q"]}} {:if-match "1"}))))))
    (testing "the version as it stands writes"
      (is (= ["p" "q"] (:tags (revise! eng id {:tags {:add ["q"]}} {:if-match "2"})))))))

(deftest a-stale-wholesale-write-names-the-moved-field
  ;; ticket 760ae5f8: without `patch` the refusal stays version-conflict
  ;; and its 412, and carries the same moved list stale does
  (let [eng (world)
        id (born! eng {:title "first" :tags ["p"]})
        read-at (inv/etag :jot id 1)]
    (revise! eng id {:title "moved"})
    (let [e (refusal #(inv/invoke! eng :jot id :revise {:title "whole" :tags ["q"]}
                                   {:principal colton :if-match read-at}))]
      (is (= :version-conflict (:waymark10/problem e)))
      (is (= 412 (:status e)))
      (is (= ["title"] (:moved e)))
      (is (str/includes? (:detail e) "title")))))

(deftest the-door-says-omitted-fields-keep-their-values
  (let [eng (world)
        id (born! eng {:title "first" :tags ["p"]})
        h (engine/handler eng)
        env (wire/read-json (:body (h {:request-method :get
                                       :uri (str "/api/jots/" id)
                                       :headers {"x-waymark-principal" "colton"}})))
        input (get-in env [:actions :revise :input])]
    (is (= "boolean" (get-in input [:properties :patch :type])))
    (is (some #{"title"} (map name (:required input)))
        "without patch the input is whole, so what it requires stays required")
    (is (str/includes? (:description input) "keeps its stored value"))
    (is (str/includes? (:description input) "tags"))))

(deftest the-door-shows-a-list-delta-example
  (let [input (patch/door-js {:type "object"
                              :properties {:title {:type "string"}
                                           :tags {:type ["array" "null"]}}}
                             {:edit {:prefill [:title :tags]}})]
    (is (str/includes? (:description input) "A list field (tags)")
        "a nullable list is still a list")
    (is (str/includes? (:description input) "{\"patch\": true, \"tags\": {\"remove\""))))

(deftest a-whole-input-missing-a-field-names-patch
  (let [eng (world)
        id (born! eng {:title "first" :tags ["p" "q"]})
        e (refusal #(inv/invoke! eng :jot id :revise {:tags ["p"]}
                                 {:principal colton :if-match (current eng id)}))]
    (is (= :schema-invalid (:waymark10/problem e)))
    (is (contains? (:errors e) :title))
    (is (str/includes? (:detail e) "\"patch\": true"))
    (is (= {:patch true} (:remedy e)))))

(deftest a-list-sent-whole-a-few-entries-off-refuses-advisorily
  (let [eng (world)
        tags ["a" "b" "c" "d" "e"]
        id (born! eng {:title "first" :tags tags})
        e (refusal #(revise! eng id {:tags ["a" "b" "c" "d" "f"]}))]
    (testing "the engine names the delta to send instead"
      (is (= :warning-required (:waymark10/problem e)))
      (is (= [:list-sent-whole] (get-in e [:acknowledge :names])))
      (let [w (first (:warnings e))]
        (is (= [{:field "tags" :added ["f"] :removed ["e"]}] (:fields w)))
        (is (str/includes? (:reason w) "tags is sent whole") (:reason w))
        (is (str/includes? (:reason w) "remove") (:reason w)))
      (is (= tags (:tags (revise! eng id {}))) "nothing moved"))
    (testing "the delta itself writes"
      (is (= ["a" "b" "c" "d" "f"]
             (:tags (revise! eng id {:tags {:remove ["e"] :add ["f"]}})))))
    (testing "acknowledged, the whole list writes"
      (is (= ["a" "b" "c" "d" "g"]
             (:tags (revise! eng id {:tags ["a" "b" "c" "d" "g"]}
                             {:if-match (current eng id)
                              :acknowledged #{:list-sent-whole}})))))
    (testing "a list that changes most of its entries is no delta in disguise"
      (is (= ["x" "y"] (:tags (revise! eng id {:tags ["x" "y"]})))))))

(deftest a-held-patch-carries-its-diff
  (let [eng (world)
        id (born! eng {:title "held" :tags ["a" "b"]})
        hold #(held/hold-door! eng {:kind :jot :action :revise :id id
                                    :body {:patch true :tags {:remove ["a"] :add ["c"]}}
                                    :caller "seat:jotter" :owner "colton"
                                    :why "Swap one tag."
                                    :if-match (inv/etag :jot id 1)})
        res (try {:row (hold)}
                 (catch clojure.lang.ExceptionInfo e {:refused (ex-data e)}))
        _ (is (nil? (:refused res)))
        data (:data (:row res))]
    (testing "the person reads the change, not the row"
      (is (= {:added ["c"] :removed ["a"]}
             (update-keys (get-in data [:changes :tags]) keyword)))
      (is (str/includes? (:shown data) "tags")))
    (testing "the fence reads only the field the patch names"
      (is (= #{"tags"} (set (map name (keys (get-in data [:door :prefill_digests])))))))
    (testing "the call is the patch, and small"
      (is (nil? (:input data)) "the body is kept once, in forward")
      (is (true? (get-in data [:forward :patch])))
      (is (< (count (wire/write-json data)) 1024)))
    (testing "the envelope's call is the forward body, and the row stores none (ticket cec5bb7a)"
      (let [doc (wire/read-json ((:render-fn eng)
                                 (get (inv/resources eng) :held_call)
                                 (assoc (:row res) :kind :held_call)))]
        (is (nil? (:call data)))
        (is (= (wire/read-json (wire/write-json (:forward data)))
               (get-in doc [:data :call])))))))

(defn- hold-swap!
  "A held patch that swaps tag a for c, fenced at the row's birth."
  [eng id]
  (:id (held/hold-door! eng {:kind :jot :action :revise :id id
                             :body {:patch true :tags {:remove ["a"] :add ["c"]}}
                             :caller "seat:jotter" :owner "colton"
                             :why "Swap one tag."
                             :if-match (inv/etag :jot id 1)})))

(defn- allow!
  "The person's tap, then the engine's replay behind it. → the held
  call's row as it ends."
  [eng hid]
  (let [st (:storage eng)
        out (inv/invoke! eng :held_call (str hid) :allow {} {:principal colton})]
    (held/forward! eng (:row out))
    (store/with-tx st #(store/load-row st % :held_call (str hid) {}))))

(defn- jot-data [eng id]
  (let [st (:storage eng)]
    (:data (store/with-tx st #(store/load-row st % :jot id {})))))

(deftest a-held-patch-applies-on-allow-against-the-row-as-it-stands
  (let [eng (world)
        id (born! eng {:title "held" :tags ["a" "b"]})
        hid (hold-swap! eng id)]
    (revise! eng id {:title "moved"})
    (let [call (allow! eng hid)]
      (is (= :done (:state call)) (pr-str (get-in call [:data :reason])))
      (is (= {:title "moved" :tags ["b" "c"]}
             (select-keys (jot-data eng id) [:title :tags]))
          "the patch landed on the row as it stands, and the title kept its move"))))

(deftest a-held-patch-fails-naming-the-field-that-moved
  (let [eng (world)
        id (born! eng {:title "held" :tags ["a" "b"]})
        hid (hold-swap! eng id)]
    (revise! eng id {:tags {:add ["d"]}})
    (let [call (allow! eng hid)]
      (is (= :failed (:state call)))
      (is (str/includes? (str (get-in call [:data :reason])) "tags")
          (pr-str (get-in call [:data :reason]))))
    (is (= ["a" "b" "d"] (:tags (jot-data eng id))) "the stale patch did not land")))
