(ns waymark10.held-preview-test
  "The held call's deck and its preview (ticket f442815b): a tool's
  registered hook lands on the held call, a hook that throws or is
  missing stores the fallback, a secret-marked argument reaches neither
  the hook nor the card, and the held_call deck view passes the view
  battery with its countdown."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [waymark10.checks.views :as views]
            [waymark10.server.capabilities :as caps]
            [waymark10.server.engine :as engine]
            [waymark10.server.held-calls :as held]
            [waymark10.server.held-preview :as preview]
            [waymark10.server.invoke :as inv]
            [waymark10.server.store.memory :as memory]
            [waymark10.usability :as u]))

(defn- fresh-engine []
  (engine/engine {:storage (memory/storage) :resources [caps/capability]}))

(def ^:private send-schema
  {:type "object"
   :properties {:to {:type "string"}
                :text {:type "string"}
                :token {:type "string" :writeOnly true}}})

(defn- hold-send!
  "One held call to `tool`, its token secret → the row."
  [eng tool]
  (:row (held/hold! eng {:tool tool
                         :entry {:power "email.send" :tools ["send"]
                                 :approval "person" :shown ["to" "token"]}
                         :schema send-schema
                         :why "The household asked."
                         :caller "mail-clerk"
                         :input {:to "otto@example.test" :text "On my way."
                                 :token "s3cr3t-value"}
                         :forward {:to "otto@example.test"}})))

(deftest a-registered-hook-lands-on-the-held-call
  (let [tool "previewtest__send"
        saw (atom nil)]
    (preview/register! tool
                       (fn [input]
                         (reset! saw input)
                         {:target (:to input) :change "send one message"
                          :counts {:before 0 :after 1}
                          :warnings ["It goes out at once."] :risk "low"}))
    (try
      (let [p (get-in (hold-send! (fresh-engine) tool) [:data :preview])]
        (is (= "low" (:risk p)))
        (is (= "otto@example.test" (:target p)))
        (is (= "send one message" (:change p)))
        (is (= 0 (get-in p [:counts :before])))
        (is (= 1 (get-in p [:counts :after])))
        (is (= ["It goes out at once."] (:warnings p))))
      (testing "the hook never reads a secret-marked argument"
        (is (= "otto@example.test" (:to @saw)))
        (is (not (contains? @saw :token))))
      (finally (preview/unregister! tool)))))

(deftest a-throwing-or-missing-hook-stores-the-fallback
  (let [tool "previewtest__boom"]
    (preview/register! tool (fn [_] (throw (ex-info "no" {}))))
    (try
      (is (= preview/fallback
             (get-in (hold-send! (fresh-engine) tool) [:data :preview])))
      (finally (preview/unregister! tool))))
  (testing "a tool nobody registered"
    (is (= preview/fallback
           (get-in (hold-send! (fresh-engine) "previewtest__none")
                   [:data :preview]))))
  (testing "an answer that is not a map"
    (let [tool "previewtest__odd"]
      (preview/register! tool (fn [_] "fine"))
      (try
        (is (= preview/fallback
               (get-in (hold-send! (fresh-engine) tool) [:data :preview])))
        (finally (preview/unregister! tool))))))

(deftest a-secret-never-reaches-the-card
  (let [row (hold-send! (fresh-engine) "previewtest__secret")
        card (pr-str (select-keys (:data row)
                                  [:tool :shown :why :caller :expires_at :preview]))]
    (is (str/includes? (get-in row [:data :shown]) "to=otto@example.test"))
    (is (not (str/includes? card "s3cr3t-value"))
        "the entry marks token shown, and the line still leaves it out")))

(deftest the-held-call-deck-passes-the-view-checks
  (let [rdef (get (inv/resources (fresh-engine)) :held_call)
        deck (first (filter #(= :deck (:name %)) (:views rdef)))]
    (is (some? deck))
    (is (= [] (vec (views/view-problems rdef deck))))
    (is (= 10 (views/commit-seconds deck)))
    (is (= [:allow :refuse_swipe] [(:right deck) (:left deck)]))
    (is (some? (get-in rdef [:actions :refuse_swipe])))
    (is (= [] (filterv #(str/starts-with? % "[gesture-duties]")
                       (u/warnings rdef))))
    (is (= {:state "held"} (:where deck)))
    (is (some #{:preview} (:card deck)))))
