(ns factory10.bench-test
  "The bench, in the engine (bead waymark-fp62.6.3.2, acceptance 1 to
  6).

  WHAT THIS FILE OWNS is the claim the bench is FOR: that a code seat
  reads and edits a checkout through this engine's own door, judged
  and counted there, and that the four tools which decide what a
  change IS — prepare, status, submit, discard — are the engine's and
  cannot be reached by the model at all.

  THE RIG IS A FAKE, AND IT ANSWERS THE REAL CONTRACT. The bench rig
  (bead waymark-fp62.6.3.1, ckopsa/waymark-bench) answers every
  tools/call with the same JSON twice — one text part and
  `structuredContent.result` — and a refusal is that same shape with
  `isError` and a `refused` name in it. The fake below answers exactly
  that, with the rig's own refusal names, so a shape that drifts on
  either side is a test that fails here.

  THE BENCH IS A ROW HERE, as it is in a deployment
  (waymark-fp62.6.3.3): `fresh-engine` creates one `mcp_server` row
  named `bench`, whose powers map bench.find / bench.read /
  bench.edit / bench.pull to their tools and name prepare, status,
  submit and discard in NO entry. The fake rig is registered as that
  row's client through the engine's `:client-fn` seam
  (waymark10.mcp-servers-test's own pattern), so the row discovers
  the rig's tools at create and every later call rides the same fake.
  The rig speaks its BARE tool names, `read` and `submit`, and the
  row's name is the `bench__` prefix every caller sees.

  Memory storage, no database and no network: the fake rig stands
  behind the row's client seam, and the engine's own dispatcher
  stands behind the doors as `(:services :bench-rpc)`. The OIDC
  harness is mcp_sit_test's, copied whole — a locally minted keypair
  as the family IdP's signing key, so a person can sign in through the
  connector and a Routine's session can present a seat key.

  Run: cd factory10 && clojure -M:test"
  (:require [buddy.core.keys :as bkeys]
            [buddy.sign.jwt :as jwt]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [factory10.bench :as bench]
            [factory10.deploy-line :as dl]
            [factory10.main :as main]
            [factory10.mirror :as mirror]
            [factory10.org-plan-walk :as walk]
            [factory10.resources.pull-request :as pr-kind]
            [factory10.resources.ticket :as tk]
            [factory10.sources.forge :as forge]
            [waymark10.holds :as holds]
            [waymark10.resource :as r]
            [waymark10.server.capabilities :as caps]
            [waymark10.server.door-receivers :as doors]
            [waymark10.server.engine :as engine]
            [waymark10.server.gate-proxy :as gate]
            [waymark10.server.grants :as grants]
            [waymark10.server.held-calls :as held]
            [waymark10.server.invoke :as inv]
            [waymark10.server.mcp :as mcp]
            [waymark10.server.mcp.bench :as mcp-bench]
            [waymark10.server.mirror :as wm-mirror]
            [waymark10.server.members :as members]
            [waymark10.server.roles :as roles]
            [waymark10.server.schedules :as schedules]
            [waymark10.server.scheduled :as scheduled]
            [waymark10.server.seats :as seats]
            [waymark10.server.store :as store]
            [waymark10.server.store.memory :as memory]
            [waymark10.server.wakes :as wakes]
            [waymark10.types :as t]
            [waymark10.wire :as wire])
  (:import (java.security KeyPairGenerator)
           (java.time Instant)))

;; ── the fake rig, answering the contract (6.3.1) ────────────────────

(def ^:private rig-tools
  "The twelve tools the rig offers, as a live tools/list answers them:
  its OWN bare names, because the `bench__` prefix is the row's name
  and the engine puts it on. Four of them are powers a scope may
  name; the other eight — the four that decide what a change is, the
  three that decide which repositories the rig holds (bead
  waymark-fp62.6.3.7), and `feedback`, which the sit calls with the
  engine's own hand (bead waymark-fp62.6.3.9) — are named by no entry
  of the row's powers here, and that absence is what says which is
  which. The deployment's row also carries `bench.feedback` for a
  person who asks the rig again; no code seat's scope holds it, and
  that power's own narrowing is pinned in
  waymark10/test/waymark10/narrow_power_test.clj."
  (mapv (fn [nm]
          {:name nm
           :description (str "The bench's " nm ".")
           :inputSchema {:type "object"
                         :properties {:repo {:type "string"}
                                      :branch {:type "string"}}
                         :required ["repo" "branch"]}})
        ["prepare" "status" "find" "read" "edit" "pull" "submit" "discard"
         "enroll" "repos" "unenroll" "feedback" "rerun"
         ;; the merge train's five (ticket 47519515)
         "train_build" "train_checks" "train_status" "train_land"
         "train_delete"]))

(def ^:private bench-powers
  "The bench row's powers (waymark-fp62.6.3.3): the four the model may
  hold, each on its own token, and prepare, status, submit and
  discard in NO entry at all — a tool no entry names does not exist
  through the power door, whatever the rig offers. Each entry names
  the fields a grant's filter may narrow it by (waymark-fp62.6.3.5);
  the narrow power's own cases live in
  waymark10/test/waymark10/narrow_power_test.clj."
  [{:power "bench.find" :tools ["find"] :why false
    :constraints ["repo" "path"]}
   {:power "bench.read" :tools ["read"] :why false
    :constraints ["repo" "path"]}
   {:power "bench.edit" :tools ["edit"] :why false
    :constraints ["repo" "path"]}
   ;; a pull moves a whole checkout, so no path could narrow one
   {:power "bench.pull" :tools ["pull"] :why false
    :constraints ["repo"]}
   ;; re-runs the dead checks of the pushed head: a whole branch too
   {:power "bench.rerun" :tools ["rerun"] :why false
    :constraints ["repo"]}])

(def ^:private a-head "1f0c2d3e4a5b60718293a4b5c6d7e8f901234567")
(def ^:private a-commit "9a8b7c6d5e4f30291827364554637281900aabbc")

(defn- state
  "A scriptable rig: what each tool answers, and what it was asked."
  []
  (atom {:calls []
         :answers
         {"bench__prepare" {:repo "ckopsa/waymark" :branch "waymark/one"
                            :base "main" :head a-head :base_head a-head
                            :dirty 2 :created false :default_branch "main"}
          "bench__status" {:repo "ckopsa/waymark" :branch "waymark/one"
                           :head a-head :base "main" :base_head a-head
                           :dirty 2 :paths ["src/a.clj" "src/b.clj"]
                           :ahead 0 :behind 0}
          "bench__submit" {:repo "ckopsa/waymark" :branch "waymark/one"
                           :commit a-commit :pushed true :files 2
                           :lines_added 12 :lines_removed 3}
          "bench__discard" {:repo "ckopsa/waymark" :branch "waymark/one"
                            :head a-head :dirty 0 :dropped false}
          "bench__read" {:repo "ckopsa/waymark" :branch "waymark/one"
                         :path "src/a.clj" :hash "abc"
                         :lines [{:line 1 :text "(ns a)"}]
                         :total_lines 1 :eof true :dropped 900}
          ;; the three of bead waymark-fp62.6.3.7, in the rig's own
          ;; shapes: the enrolment answers what the rig now holds, and
          ;; the unenrolment says whether it kept the clone
          "bench__enroll" {:name "ckopsa/waymark"
                           :clone_url "https://github.com/ckopsa/waymark"
                           :default_branch "main" :deny ["*.env"]
                           :land "worktree" :bare true :cloned true}
          ;; what the submit caused (bead waymark-fp62.6.3.9), in the
          ;; rig's own shape: the pull request, one finding for each
          ;; red check and each review comment, and the parts of the
          ;; forge the rig could not reach
          "bench__feedback"
          {:repo "ckopsa/waymark" :branch "waymark/one" :target "main"
           :landing nil
           :pull_request {:number 31 :state "open" :head a-head
                          :url "https://github.com/ckopsa/waymark/pull/31"}
           :pipelines [] :statuses [] :comments []
           :findings [{:source "pipeline" :severity "error" :step "gate"
                       :message "FAIL in waymark10.narrow-power-test"
                       :locations [{:path "waymark10/test/waymark10/narrow_power_test.clj"
                                    :line 231}]
                       :url "https://github.com/ckopsa/waymark/actions/runs/7"}
                      {:source "review" :severity "comment" :author "colton"
                       :message "Name the rule in the comment."}]
           :unavailable ["statuses: the forge answered 403"]}
          "bench__repos" {:repos ["ckopsa/waymark"]}
          "bench__unenroll" {:repo "ckopsa/waymark" :kept true}
          ;; the merge train (ticket 47519515), in the rig's own shapes
          "bench__train_build" {:branch "train/ckopsa/waymark/31" :base_head a-head
                                :head a-commit :merged [31] :conflicted []}
          "bench__train_checks" {:run_id "7" :head a-commit}
          "bench__train_status" {:state "pending" :head a-commit
                                 :url "https://github.com/ckopsa/waymark/actions/runs/7"}
          "bench__train_land" {:landed true}
          "bench__train_delete" {:repo "ckopsa/waymark" :branch "train/ckopsa/waymark/31"}}}))

(defn- answer!
  "Script one tool's answer — a result map, or a refusal map with
  `:refused` on it."
  [st tool answer]
  (swap! st assoc-in [:answers tool] answer))

(defn- calls-of
  "Every tools/call the rig was asked, in order."
  [st tool]
  (filterv #(= tool (:tool %)) (:calls @st)))

(defn- fake-rig
  "The rig itself — `(fn [method params])`, the shape an `mcp_server`
  row's client answers, registered through the engine's `:client-fn`
  seam. It answers tools/list with the eight BARE names and tools/call
  with the scripted answer, in the rig's own two shapes: one text part
  and structuredContent.result, with isError when the answer carries a
  refusal. What it was asked is recorded under the PREFIXED name the
  callers above spell, because that is the name a reader of this file
  is asking about."
  [st]
  (fn [method params]
    (cond
      (= "tools/list" method) {:tools rig-tools}

      (= "tools/call" method)
      (let [named (str "bench__" (:name params))]
        (swap! st update :calls conj {:tool named
                                      :arguments (:arguments params)})
        (when (:down @st)
          (throw (ex-info "Gate unreachable" {})))
        (let [queued (first (get-in @st [:first-answers named]))
              _ (when queued
                  (swap! st update-in [:first-answers named] (comp vec rest)))
              answer (or queued
                         (get-in @st [:answers named]
                                 {:refused "unknown_tool"}))]
          {:isError (boolean (:refused answer))
           :content [{:type "text" :text (wire/write-json answer)}]
           :structuredContent {:result answer}}))

      :else (throw (ex-info (str "the fake rig speaks no " method) {})))))

;; ── the queue a person writes (bead waymark-fp62.6.3.10) ────────────

(def ^:private ask
  "The smallest queue of ASKS: one row that says what to build. The
  household's own `task` kind is workqueue10's and this suite boots
  the factory alone, so the walk gets a kind of its own here — shaped
  the way `task` is shaped, which is the whole point of it. Its
  lifecycle is DATA (`status`), its machine is not, and its default
  filter therefore names a field that is not `state`. A seat may walk
  it because the walk guard asks for one default filter and no
  longer for one over state."
  (r/resource
   {:kind :ask
    :plural "asks"
    :states [:open :done]
    :initial :open
    :terminal #{:done}
    :summary "{data.title} · {data.status}"
    :label-template "{data.title}"
    :schema [:map
             [:title {:examples ["Put the size ceiling on the policy form"]
                      :x-display {:label "What to build"
                                  :help "The one line a person would say out loud."}}
              [:string {:min 1 :max 200}]]
             [:status {:optional true :filter #{:eq :in}
                       :x-display {:label "Where it stands"}}
              [:maybe [:enum "open" "done"]]]
             ;; a row may name its own home (R-12.32a)
             [:repo {:optional true} [:maybe [:string {:max 200}]]]
             [:branch {:optional true} [:maybe [:string {:max 200}]]]]
    :filterable {:state #{:eq :in}}
    :default-filters {:status "open"}
    :actions
    {:complete {:from #{:open} :to :done
                :safety {:idempotent true :reversible false :confirm false
                         :one-way "Done is done."}
                :display {:label "Complete" :style :primary :order 1
                          :description "Say the ask is built"}}}}))

;; ── the house ───────────────────────────────────────────────────────

(def ^:private keypair
  (.generateKeyPair (doto (KeyPairGenerator/getInstance "RSA")
                      (.initialize 2048))))

(def ^:private issuer "https://idp.test/realms/home")
(def ^:private audience "bench-test")

(def ^:private jwks
  {:keys [(assoc (bkeys/public-key->jwk (.getPublic keypair))
                 :kid "bench-key" :alg "RS256" :use "sig")]})

(defn- mint [claims]
  (jwt/sign (merge {:iss issuer :aud audience
                    :exp (+ (quot (System/currentTimeMillis) 1000) 600)}
                   claims)
            (.getPrivate keypair)
            {:alg :rs256 :header {:kid "bench-key"}}))

(def ^:private colton-claims
  {:sub "colton" :azp "connector" :name "Colton Kopsa"})

(defn- bearer [] {"authorization" (str "Bearer " (mint colton-claims))})

(def ^:private person (t/principal {:id "colton" :display "Colton Kopsa"}))

(defn- fresh-engine
  "The factory's three kinds and the capability registry beside them,
  one fake rig registered as the `bench` row's client, and that row
  created — so every path below reaches the rig the way a deployment
  does: by the row's prefix, through the row's one client.

  The engine-ref is the knot the wiring needs: `:services` is built
  before the engine is, and the dispatcher the doors read must carry
  the engine. It is the same knot workqueue10.main ties at its boot."
  [st]
  (let [rig (fake-rig st)
        eng-ref (atom nil)
        eng (engine/engine
             {:storage (memory/storage)
              ;; the mcp_server kind is core's and enrols always
              ;; (modules.clj), so the row below needs no declaration
              ;; here
              :resources (conj (vec (main/resources)) caps/capability ask)
              :oidc {:issuer issuer :audience audience :jwks jwks
                     :app-url "https://app.test/"
                     :delegate-clients {"connector" "Claude"}}
              :services {;; the rig, as the bench row's client: no
                         ;; process, no socket, no network here
                         :mcp-servers
                         {:client-fn (fn [row]
                                       (when (= "bench"
                                                (str (get-in row [:data :name])))
                                         rig))}
                         ;; …and the engine's own dispatcher, the seam
                         ;; the change row's doors read
                         :bench-rpc (gate/rpc-of eng-ref)}})]
    (reset! eng-ref eng)
    ;; the bench, as a row: stdio beside the engine, the four powers,
    ;; and the engine-only four in no entry (waymark-fp62.6.3.3). The
    ;; create discovers the rig's tools and the row is born live.
    (inv/create! eng :mcp_server
                 {:name "bench"
                  :transport "stdio"
                  :command "python3"
                  :args ["-m" "bench" "--stdio"]
                  ;; a test that needs the deployment's wider row
                  ;; scripts its powers on the rig's state first
                  :powers (or (:powers @st) bench-powers)
                  :note "The bench, beside the engine."}
                 {:principal person})
    eng))

(def ^:private a-repository "ckopsa/waymark")

(defn- a-policy!
  [eng extra]
  (:row (inv/create! eng :repo_policy
                     (merge {:repository a-repository
                             :branch_pattern "waymark/*"
                             :base "main"
                             :max_lines 400
                             :opens_pr true
                             :auto_merge true
                             :rounds_per_change 3
                             :formatter "runner"
                             :deny ["*.env"]
                             :orientation "docs/orientation.md"}
                            extra)
                     {:principal person})))

(defn- a-change!
  "One pull request, minted by the mirror as the source would."
  [eng extra]
  (:row (inv/create! eng :change
                     (merge {:change_id "github:ckopsa/waymark#31"
                             :repository a-repository
                             :number 31
                             :title "6.3 The bench"
                             :head_branch "waymark/one"
                             :head_sha a-head}
                            extra)
                     {:principal mirror/source-principal})))

(defn- a-model! [eng nm]
  (:row (inv/create! eng :model
                     {:name nm :display "Bench 1" :vendor "anthropic"
                      :tier "strong"
                      :price_input_per_mtok 3M :price_output_per_mtok 15M
                      :price_cache_read_per_mtok 0.3M
                      :price_cache_write_per_mtok 3.75M}
                     {:principal person})))

;; ── half one: the powers, with no seat at all ───────────────────────
;;
;; waymark_powers and waymark_power are a function of the GRANT, so
;; this half needs no sit: a grant, an agent wearing it, and the
;; message layer the transport drives.

(def ^:private clerk-model "bench-clerk-model")

(def ^:private clerk
  (t/principal {:id "bench-clerk" :type :agent :display "Bench clerk"
                :model clerk-model}))

(defn- power-world
  "An engine where the four bench capabilities are registered and the
  clerk wears a grant naming `tokens`. → {:eng :session :state}."
  [tokens]
  (let [st (state)
        eng (fresh-engine st)]
    (doseq [token ["bench.read" "bench.find" "bench.edit" "bench.pull"]]
      (inv/create! eng :capability
                   {:token token
                    :description (str "The bench's " token ".")
                    :enforced_by "this engine's own gate door"}
                   {:principal person}))
    (let [grant (:row (inv/create! eng :grant
                                   {:audience (:id clerk)
                                    :scope (mapv (fn [tk] {:kind tk :actions []})
                                                 tokens)}
                                   {:principal person}))
          _ (inv/invoke! eng :grant (:id grant) :accept {} {:principal clerk})
          ;; an open sitting, so the byte counter has a row to write on
          model (a-model! eng clerk-model)
          seat (:row (inv/create! eng :seat
                                  {:name "power-seat"
                                   :charter "Read the code and say what is wrong."
                                   :scope [{:kind "capability" :actions []}]
                                   :standing_ttl_seconds 604800
                                   :cadence_seconds 3600
                                   :budget_usd_per_week 5M
                                   :sitting_budget_tokens 60000}
                                  {:principal person}))
          sitting (:row (inv/create! eng :sitting
                                     {:seat (:id seat) :model (:id model)
                                      :grant (str (:id grant))}
                                     {:principal clerk}))]
      {:eng eng
       :state st
       :sitting (:id sitting)
       :session {:principal clerk
                 :visibility (grants/visibility eng (str (:id grant)) clerk)}})))

(defn- served-line
  "The sitting's `served` line for one tool, as stored."
  [{:keys [eng sitting]} tool]
  (get-in (store/with-tx (:storage eng)
            (fn [tx] (store/load-row (:storage eng) tx :sitting
                                     (str sitting) {})))
          [:data :served (keyword tool)]))

(defn- tool!
  "One tools/call through the whole message layer — the path the
  transport drives, so the byte counter runs too."
  [{:keys [eng session]} tool-name args]
  (get-in (mcp/message eng (mcp/door eng) (gate/rpc-of eng) session
                       {:jsonrpc "2.0" :id 1 :method "tools/call"
                        :params {:name tool-name :arguments args}})
          [:result]))

(defn- text-of [result]
  (str/join " " (keep :text (:content result))))

(defn- doc-of [result]
  (wire/read-json (str (get-in result [:content 0 :text]))))

;; ── acceptance 1 ────────────────────────────────────────────────────

(deftest a-scope-of-two-bench-powers-sees-two-tools-and-not-the-other-six
  (let [w (power-world ["bench.read" "bench.find"])
        doc (doc-of (tool! w "waymark_powers" {}))
        named (into #{} (map name) (concat (keys (:links doc))
                                           (keys (:actions doc))))]
    (is (= #{"bench__read" "bench__find"} named)
        "the live tool list intersected with the grant: the two the
         scope names, and not the edit, not the pull, and not one of
         the four the engine keeps")
    (testing "and a scope naming all four powers still sees four"
      (let [w4 (power-world ["bench.read" "bench.find" "bench.edit"
                             "bench.pull"])
            doc4 (doc-of (tool! w4 "waymark_powers" {}))]
        (is (= #{"bench__read" "bench__find" "bench__edit" "bench__pull"}
               (into #{} (map name) (concat (keys (:links doc4))
                                            (keys (:actions doc4)))))
            "prepare, status, submit and discard are on no token at
             all, so no scope can ever reach them")))))

;; ── acceptance 2 ────────────────────────────────────────────────────

(deftest the-engines-four-tools-are-refused-under-every-scope
  (doseq [tokens [["bench.read" "bench.find"]
                  ["bench.read" "bench.find" "bench.edit" "bench.pull"]]]
    (let [w (power-world tokens)]
      (doseq [tool ["bench__prepare" "bench__status" "bench__submit"
                    "bench__discard"]]
        (let [r (tool! w "waymark_power" {:tool tool :arguments {}})]
          (is (true? (:isError r))
              (str tool " must be refused whatever the scope names"))
          (is (empty? (:calls @(:state w)))
              "and refused BEFORE any wire: a tool outside the map does
               not exist through this door, so nothing was asked of the
               rig"))))))

;; ── R-2 · the power door's shaping for the bench ────────────────────

(deftest a-bench-read-is-capped-and-what-the-rig-dropped-lands-on-served
  (let [w (power-world ["bench.read"])
        r (tool! w "waymark_power"
                 {:tool "bench__read"
                  :arguments {:repo a-repository :branch "waymark/one"
                              :path "src/a.clj" :max_bytes 999999}})]
    (is (false? (:isError r)) (text-of r))
    (testing "the cap the caller asked for is clamped to the rig's own"
      (is (= gate/bench-max-bytes
             (:max_bytes (:arguments (first (calls-of (:state w)
                                                      "bench__read")))))
          "a seat may read less than the rig serves, never more"))
    (testing "a cap under the ceiling passes through untouched"
      (let [w2 (power-world ["bench.read"])]
        (tool! w2 "waymark_power"
               {:tool "bench__read"
                :arguments {:repo a-repository :branch "waymark/one"
                            :path "src/a.clj" :max_bytes 4096}})
        (is (= 4096 (:max_bytes (:arguments (first (calls-of (:state w2)
                                                             "bench__read"))))))))

    (testing "and the sitting counts the bytes under the RIG's tool name"
      (let [line (served-line w "bench__read")]
        (is (= 1 (:calls line))
            "a code seat's bill reads read, find, edit and pull apart,
             where one waymark_power line would read them together")
        (is (pos? (long (:bytes line))))
        (is (= 900 (long (:dropped line)))
            "what the RIG capped lands on served beside what the shape
             removed, so served plus dropped is what the whole answer
             would have cost")))))

(deftest an-unchanged-read-counts-its-own-few-bytes-and-nothing-more
  (let [w (power-world ["bench.read"])
        _ (answer! (:state w) "bench__read"
                   {:repo a-repository :branch "waymark/one"
                    :path "src/a.clj" :unchanged true :hash "abc"})
        r (tool! w "waymark_power"
                 {:tool "bench__read"
                  :arguments {:repo a-repository :branch "waymark/one"
                              :path "src/a.clj" :if_hash "abc"}})]
    (is (false? (:isError r)))
    (is (true? (:unchanged (doc-of r)))
        "the rig says the file did not move and sends no lines")
    (is (> 400 (count (text-of r)))
        "…so the seat pays for a sentence rather than for a file")))

;; ── half two: the seat, the sit and the two doors ───────────────────

(def ^:private a-key
  "128 bits of base64url — what a machine mints and no hand types."
  "YmVuY2gtc2VhdC1rZXktMDAwMDAwMDAwMDAw")

(def ^:private charter
  "Read the change and take the door the orientation document asks for.")

(defn- open-seat!
  [eng extra]
  (let [model (a-model! eng "bench-seat-model")
        seat (:row (inv/create!
                    eng :seat
                    (merge {:name "bench-seat"
                            :charter charter
                            :scope [{:kind "change"
                                     :actions ["submit" "discard" "stall"]}]
                            :walk "change"
                            :rows_per_firing 1
                            :held_for [(:id model)]
                            :standing_ttl_seconds 604800
                            :cadence_seconds 3600
                            :budget_usd_per_week 5M
                            :sitting_budget_tokens 60000}
                           extra)
                    ;; change's default filter hides these doors' from-states,
                    ;; and the seat walks that default on purpose (ticket 086dcbfd)
                    {:principal person
                     :acknowledged #{:walk-not-hidden-by-its-default}}))]
    (schedules/ensure-schedule! eng seat)
    (inv/invoke! eng :seat (:id seat) :offer_key {:key a-key}
                 {:principal person})
    seat))

(defn- rpc
  "One JSON-RPC message at /api/-/mcp through the real handler."
  [h headers method params]
  (h {:request-method :post :uri "/api/-/mcp" :headers headers
      :body (wire/write-json (cond-> {:jsonrpc "2.0" :id 1 :method method}
                               params (assoc :params params)))}))

(defn- json [resp] (some-> (:body resp) wire/read-json))

(defn- call!
  "One tools/call at the real door, answering the parsed tool result."
  [h sid tool-name args]
  (get-in (json (rpc h (assoc (bearer) "mcp-session-id" sid)
                     "tools/call" {:name tool-name :arguments args}))
          [:result]))

(defn- world
  "An engine with the policy, one change, a seat that walks changes,
  and a session sat in it. → {:eng :state :h :sid :seat :change :answer}."
  ([] (world {} {}))
  ([policy-extra change-extra]
   (let [st (state)
         eng (fresh-engine st)
         _ (a-policy! eng policy-extra)
         change (a-change! eng change-extra)
         seat (open-seat! eng {})
         h (engine/handler eng)
         sid (get-in (rpc h (bearer) "initialize"
                          {:protocolVersion mcp/protocol-version
                           :capabilities {}
                           :clientInfo {:name "routine" :version "0"}})
                     [:headers "Mcp-Session-Id"])
         sat (call! h sid "waymark_sit" {:key a-key})]
     {:eng eng :state st :h h :sid sid :seat seat :change change
      :sat sat :answer (doc-of sat)})))

(defn- sitting-of
  "The seat's sitting row, open or closed."
  [{:keys [eng seat]}]
  (first (store/with-tx (:storage eng)
           (fn [tx] (store/query-rows (:storage eng) tx :sitting
                                      {:seat (str (:id seat))}
                                      {:limit 1 :newest-first true})))))

(defn- change-row
  [{:keys [eng change]}]
  (store/with-tx (:storage eng)
    (fn [tx] (store/load-row (:storage eng) tx :change (str (:id change)) {}))))

(defn- submit!
  [{:keys [h sid change]} input]
  (call! h sid "waymark_invoke"
         {:kind "change" :id (str (:id change)) :action "submit"
          :input input}))

(def ^:private a-harness-bill
  "One round's usage, as the harness's hook sums it off the
  transcript."
  {:input_tokens 12000 :output_tokens 3400
   :cache_read_tokens 90000 :cache_write_tokens 1500 :turns 7
   :note "One round: the seat submitted the change."})

(defn- report!
  "The harness's Stop hook, posting the bill after the run ended
  (spec-seat.md R-12.17): the seat's key in the header, the counts in
  the body, and no bearer — the session that held one is over."
  [{:keys [h]} body]
  (h {:request-method :post :uri "/api/-/sittings/close"
      :headers {"waymark-seat-key" a-key}
      :body (wire/write-json body)}))

;; ── acceptance 3 ────────────────────────────────────────────────────

(deftest the-sit-answers-the-bench-the-orientation-and-what-submit-means
  (let [w (world)
        answer (:answer w)]
    (is (false? (:isError (:sat w))) (text-of (:sat w)))

    (testing "the walk is still the walk"
      (is (= "change" (get-in answer [:walk :kind])))
      (is (= [(str (:id (:change w)))]
             (mapv :id (get-in answer [:walk :rows])))))

    (testing "and the worktree is made before the answer leaves"
      (let [prepares (calls-of (:state w) "bench__prepare")]
        (is (= 1 (count prepares))
            "one prepare for one firing — idempotent, and the engine's
             own hand rather than the seat's")
        (is (= {:repo a-repository :branch "waymark/one" :base "main"}
               (:arguments (first prepares)))
            "the change's own head branch, and the policy's base")))

    (testing "the bench rides in the answer"
      (is (= a-repository (get-in answer [:bench :repo])))
      (is (= "waymark/one" (get-in answer [:bench :branch])))
      (is (= "main" (get-in answer [:bench :base])))
      (is (= a-head (get-in answer [:bench :head])))
      (is (= 2 (get-in answer [:bench :dirty]))
          "an earlier sitting left two paths, and the seat is told so"))

    (testing "beside the path it reads first and what submit will do"
      (is (= "docs/orientation.md" (:orientation answer)))
      (is (= {:repo a-repository :branch "waymark/one"
              :path "docs/orientation.md"}
             (:arguments (first (calls-of (:state w) "bench__read"))))
          "the path is answered because the engine SAW the file: one
           read of the worktree, with the engine's own hand")
      (is (str/includes? (:submit_means answer) "pull request"))
      (is (str/includes? (:submit_means answer) "400"))
      (is (str/includes? (:submit_means answer) "3 rounds")))))

(deftest a-branch-the-change-does-not-name-is-made-from-the-policys-pattern
  (let [w (world {} {:head_branch nil})
        prepare (first (calls-of (:state w) "bench__prepare"))]
    (is (= (str "waymark/" (:id (:change w)))
           (:branch (:arguments prepare)))
        "one branch for each change, so the next sitting finds the
         work the last one left")))

(deftest a-dark-rig-costs-the-bench-and-never-the-sit
  (let [st (state)
        eng (fresh-engine st)
        _ (a-policy! eng {})
        change (a-change! eng {})
        _ (open-seat! eng {})
        h (engine/handler eng)
        sid (get-in (rpc h (bearer) "initialize"
                         {:protocolVersion mcp/protocol-version
                          :capabilities {}
                          :clientInfo {:name "routine" :version "0"}})
                    [:headers "Mcp-Session-Id"])
        _ (swap! st assoc :down true)
        sat (call! h sid "waymark_sit" {:key a-key})
        answer (doc-of sat)]
    (is (false? (:isError sat)) "the sit still answers")
    (is (nil? (:bench answer)))
    (is (string? (:bench_note answer))
        "and it says why, in one sentence about the bench")
    (is (= [(str (:id change))] (mapv :id (get-in answer [:walk :rows])))
        "the rows are still there: a seat that cannot reach the bench
         can read its queue and say so")
    (is (str/includes? (str (:orientation answer)) "no orientation file")
        "a rig that answers nothing made no worktree, so there is no
         document to send the seat to — the sentence says so and
         carries what submit means instead (R-6)")
    (is (nil? (:feedback answer))
        "and no feedback: a rig that made no worktree is asked what
         the submit caused by nobody (R-12.31)")
    (is (empty? (calls-of st "bench__feedback"))
        "the sit spends no call on a bench that is not there")))

(deftest a-prepare-the-rig-refuses-reads-as-its-reason-and-not-as-a-dark-bench
  ;; Prod, 2026-09-19: the policy's pattern was `seat/*`, and the
  ;; repository has a branch named `seat`. Git holds refs/heads/seat
  ;; and refs/heads/seat/<id> never at the same time, so the prepare
  ;; refused — and the sit answered the sentence for a bench that said
  ;; NOTHING. A refusal is an answer (bead waymark-fp62.6.3.11).
  (let [st (state)
        _ (answer! st "bench__prepare"
                   {:refused "git"
                    :command "worktree add --force"
                    :reason (str "cannot lock ref 'refs/heads/seat/01HZQ7': "
                                 "'refs/heads/seat' exists")})
        eng (fresh-engine st)
        _ (a-policy! eng {})
        change (a-change! eng {})
        _ (open-seat! eng {})
        h (engine/handler eng)
        sid (get-in (rpc h (bearer) "initialize"
                         {:protocolVersion mcp/protocol-version
                          :capabilities {}
                          :clientInfo {:name "routine" :version "0"}})
                    [:headers "Mcp-Session-Id"])
        sat (call! h sid "waymark_sit" {:key a-key})
        answer (doc-of sat)
        note (str (:bench_note answer))]
    (is (false? (:isError sat)) (text-of sat))
    (is (nil? (:bench answer))
        "a refusal is not a worktree, so no bench goes in the answer")
    (is (str/starts-with? note
                          (str "The bench refused to open the worktree: "
                               "worktree add --force — cannot lock ref "
                               "'refs/heads/seat/01HZQ7': "
                               "'refs/heads/seat' exists."))
        "the command the rig would not run and the reason it gave: the
         seat stalls the change with this, and a person reads the cause
         on the row")
    (is (not (str/includes? note "did not answer"))
        "the dark sentence is for a rig that threw and for a rig that
         answered nothing at all — this one answered")
    (is (= [(str (:id change))] (mapv :id (get-in answer [:walk :rows])))
        "and the rows still ride")))

(def ^:private a-fetch-refusal
  "The rig's refusal of 2026-10-07, as it answered it: the fetch could
  not reach the forge (ticket 2576d7a1)."
  {:refused "git"
   :command "fetch --prune origin"
   :reason (str "fatal: unable to access "
                "'https://github.com/ckopsa/waymark/': "
                "Could not resolve host: github.com")})

(defn- sit-answer
  "One sit on a fresh engine over `st`, with no wait between two tries
  of the prepare → [the sit's result, its document, the change]."
  [st]
  (with-redefs [mcp/bench-fetch-retry-pause-ms 0]
    (let [eng (fresh-engine st)
          _ (a-policy! eng {})
          change (a-change! eng {})
          _ (open-seat! eng {})
          h (engine/handler eng)
          sid (get-in (rpc h (bearer) "initialize"
                           {:protocolVersion mcp/protocol-version
                            :capabilities {}
                            :clientInfo {:name "routine" :version "0"}})
                      [:headers "Mcp-Session-Id"])
          sat (call! h sid "waymark_sit" {:key a-key})]
      [sat (doc-of sat) change])))

(deftest one-failed-fetch-then-a-good-one-leaves-no-stall-advice
  ;; Prod, 2026-10-07: the rig's fetch could not resolve the forge's
  ;; host one time, the sit said to stall the change, and one prepare a
  ;; minute later made the worktree (ticket 2576d7a1).
  (let [st (state)
        _ (swap! st assoc-in [:first-answers "bench__prepare"]
                 [a-fetch-refusal])
        [sat answer _] (sit-answer st)]
    (is (false? (:isError sat)) (text-of sat))
    (is (= 2 (count (calls-of st "bench__prepare")))
        "the sit asked for the prepare one more time")
    (is (some? (:bench answer))
        "the second prepare made the worktree, so the bench is answered")
    (is (nil? (:bench_note answer))
        "and nothing tells the seat to stall a change it can build")
    (is (not (str/includes? (text-of sat) "stall the change with"))
        "anywhere in the answer")))

(deftest a-fetch-that-fails-twice-still-reads-as-its-reason
  (let [st (state)
        _ (answer! st "bench__prepare" a-fetch-refusal)
        [sat answer _] (sit-answer st)
        note (str (:bench_note answer))]
    (is (false? (:isError sat)) (text-of sat))
    (is (= 2 (count (calls-of st "bench__prepare")))
        "one more try, and then no more")
    (is (nil? (:bench answer)))
    (is (str/includes? note "Could not resolve host: github.com")
        "a fetch that fails both times is a cause a person reads")))

(deftest a-repository-with-no-orientation-file-answers-the-sentence
  (let [st (state)
        _ (answer! st "bench__read" {:refused "path" :repo a-repository
                                     :reason "no such file"})
        eng (fresh-engine st)
        _ (a-policy! eng {})
        _ (a-change! eng {})
        _ (open-seat! eng {})
        h (engine/handler eng)
        sid (get-in (rpc h (bearer) "initialize"
                         {:protocolVersion mcp/protocol-version
                          :capabilities {}
                          :clientInfo {:name "routine" :version "0"}})
                    [:headers "Mcp-Session-Id"])
        answer (doc-of (call! h sid "waymark_sit" {:key a-key}))]
    (is (= (str "This repository has no orientation file. Submit means: "
                (:submit_means answer))
           (:orientation answer))
        "a path to a document that is not there is a call the seat
         spends and a refusal it has to reason about; one sentence
         says it, and says what submit means here")
    (is (= 1 (count (calls-of st "bench__read")))
        "and it costs ONE read of the rig")))

(deftest an-orientation-the-seats-read-filter-refuses-is-not-named
  (let [st (state)
        eng (fresh-engine st)
        _ (a-policy! eng {})
        _ (a-change! eng {})
        _ (open-seat! eng {:scope [{:kind "change"
                                    :actions ["submit" "discard" "stall"]}
                                   {:kind "bench.read" :actions []
                                    :filter {:repo a-repository
                                             :path "orgs/**"}}]})
        h (engine/handler eng)
        sid (get-in (rpc h (bearer) "initialize"
                         {:protocolVersion mcp/protocol-version
                          :capabilities {}
                          :clientInfo {:name "routine" :version "0"}})
                    [:headers "Mcp-Session-Id"])
        answer (doc-of (call! h sid "waymark_sit" {:key a-key}))]
    (is (= (str "This repository has no orientation file. Submit means: "
                (:submit_means answer))
           (:orientation answer))
        "a path the seat's own bench.read filter refuses is a 403 it
         would spend a call on, so the sit names no path (ticket f52a44e8)")
    (is (empty? (calls-of st "bench__read"))
        "and the engine asks the rig nothing about a file the seat
         could not read")))

;; ── the feedback, in the sit (bead waymark-fp62.6.3.9, R-12.31) ─────
;;
;; A SEAT THAT SUBMITS AND IS THEN BLIND is the failure this half
;; exists to prevent: the checks go red, a reviewer asks for a change,
;; and the next sitting knows neither. The rig already gathers both.
;; The engine asks it once, with its own hand, for a change that HAS a
;; submit behind it — a person's own pull request branch, or a round
;; this house already pushed — and carries the answer as it came.

(deftest a-change-on-a-pull-request-branch-reads-what-its-submit-caused
  (let [w (world)
        answer (:answer w)
        feedback (:feedback answer)
        call (first (calls-of (:state w) "bench__feedback"))]
    (is (= 1 (count (calls-of (:state w) "bench__feedback")))
        "ONE call for one firing, with the engine's own hand")
    (is (= {:repo a-repository :branch "waymark/one" :log_bytes 2048}
           (:arguments call))
        "the worktree the prepare made, and the tail of a failed step
         the seat can act on")

    (testing "the pull request the branch opened"
      (is (= 31 (get-in feedback [:pull_request :number])))
      (is (= "open" (get-in feedback [:pull_request :state])))
      (is (= "https://github.com/ckopsa/waymark/pull/31"
             (get-in feedback [:pull_request :url]))))

    (testing "and one finding for each thing the rig found, in the
              rig's own order: the engine adds nothing and orders
              nothing"
      (is (= 2 (count (:findings feedback))))
      (is (= {:source "pipeline" :severity "error"
              :message "FAIL in waymark10.narrow-power-test"
              :locations [{:path "waymark10/test/waymark10/narrow_power_test.clj"
                           :line 231}]}
             (first (:findings feedback)))
          "the source, the severity, the message and the locations")
      (is (= {:source "review" :severity "comment"
              :message "Name the rule in the comment."}
             (second (:findings feedback)))
          "and a finding the rig gave no locations carries none"))

    (testing "beside what the rig could not reach"
      (is (= ["statuses: the forge answered 403"] (:unavailable feedback))
          "a forge half-dark is a sentence the seat reads, not a
           refusal it has to reason about"))))

(deftest a-change-nobody-has-submitted-is-asked-nothing
  (let [w (world {} {:head_branch nil})
        answer (:answer w)]
    (is (nil? (:feedback answer))
        "a branch this house has not pushed has no pull request and no
         pipeline, so there is nothing for the rig to read")
    (is (empty? (calls-of (:state w) "bench__feedback"))
        "and the sit spends no call finding that out")
    (is (some? (:bench answer))
        "the worktree is still made: the seat works, it has just not
         submitted yet")))

(deftest a-change-with-a-round-behind-it-is-asked-even-with-no-head-branch
  (let [st (state)
        eng (fresh-engine st)
        _ (a-policy! eng {})
        change (a-change! eng {:head_branch nil})
        ;; the rig answers the branch it was asked for: the pattern's,
        ;; with the change's own id in it. The scripted default names
        ;; a person's branch, and the engine reads the feedback on the
        ;; branch the prepare ANSWERED, never on the one it guessed
        _ (answer! st "bench__prepare"
                   (assoc (get-in @st [:answers "bench__prepare"])
                          :branch (str "waymark/" (:id change))))
        ;; one round already pushed — the maintenance write
        ;; `bump-counter!` makes, one kind over
        _ (let [storage (:storage eng)
                id (str (:id change))]
            (store/with-tx storage
              (fn [tx]
                (let [row (store/load-row storage tx :change id {})]
                  (store/update-data! storage tx :change id
                                      (assoc (:data row) :rounds 1) nil)))))
        _ (open-seat! eng {})
        h (engine/handler eng)
        sid (get-in (rpc h (bearer) "initialize"
                         {:protocolVersion mcp/protocol-version
                          :capabilities {}
                          :clientInfo {:name "routine" :version "0"}})
                    [:headers "Mcp-Session-Id"])
        answer (doc-of (call! h sid "waymark_sit" {:key a-key}))
        call (first (calls-of st "bench__feedback"))
        prepare (first (calls-of st "bench__prepare"))]
    (is (= 1 (count (calls-of st "bench__feedback")))
        "this house pushed that branch once, so the checks on it are
         this seat's to read — a change names its own submit either by
         a person's head branch or by a round")
    (is (= (str "waymark/" (:id change)) (:branch (:arguments prepare)))
        "the worktree was asked for on the branch the policy's pattern
         made, which is the branch the round pushed")
    (is (= (str "waymark/" (:id change)) (:branch (:arguments call)))
        "and the feedback is read on the branch the prepare answered")
    (is (= 31 (get-in answer [:feedback :pull_request :number]))
        "and the answer carries what the rig said about it")))

(deftest a-rig-that-refuses-the-feedback-costs-the-key-and-never-the-sit
  (let [st (state)
        _ (answer! st "bench__feedback"
                   {:refused "unknown_repo" :repo a-repository
                    :reason "the bench does not hold this repository"})
        eng (fresh-engine st)
        _ (a-policy! eng {})
        change (a-change! eng {})
        _ (open-seat! eng {})
        h (engine/handler eng)
        sid (get-in (rpc h (bearer) "initialize"
                         {:protocolVersion mcp/protocol-version
                          :capabilities {}
                          :clientInfo {:name "routine" :version "0"}})
                    [:headers "Mcp-Session-Id"])
        sat (call! h sid "waymark_sit" {:key a-key})
        answer (doc-of sat)]
    (is (false? (:isError sat)) (text-of sat))
    (is (nil? (:feedback answer))
        "a refusal is not a reading of what the submit caused, so the
         key is absent rather than holding one")
    (is (some? (:bench answer))
        "and the worktree still rides: the seat works either way")
    (is (= [(str (:id change))] (mapv :id (get-in answer [:walk :rows]))))))

(deftest feedback-with-an-interrupted-finding-tells-the-seat-to-rerun-and-stop
  (let [st (state)
        _ (answer! st "bench__feedback"
                   (assoc (get-in @st [:answers "bench__feedback"])
                          :findings
                          [{:source "pipeline" :severity "interrupted"
                            :message "ci: interrupted: gate was cancelled"}]))
        eng (fresh-engine st)
        _ (a-policy! eng {})
        _ (a-change! eng {})
        _ (open-seat! eng {})
        h (engine/handler eng)
        sid (get-in (rpc h (bearer) "initialize"
                         {:protocolVersion mcp/protocol-version
                          :capabilities {}
                          :clientInfo {:name "routine" :version "0"}})
                    [:headers "Mcp-Session-Id"])
        note (str (get-in (doc-of (call! h sid "waymark_sit" {:key a-key}))
                          [:feedback :note]))]
    (is (str/includes? note "ci: interrupted"))
    (is (str/includes? note "rerun")
        "dead CI is answered by running the checks again")
    (is (str/includes? note "stop the sitting"))
    (is (str/includes? note "Do not stall the ticket")
        "and not by stalling a ticket the code did not fail")))

(deftest a-finding-names-no-tool-the-seat-does-not-hold
  ;; ticket 9b16e766: the rig closes a pipeline finding with `read more
  ;; with bench__log {job: …}`, and a seat whose grant holds no such
  ;; power met `No power` when it followed it
  (let [st (state)
        _ (answer! st "bench__feedback"
                   (assoc (get-in @st [:answers "bench__feedback"])
                          :findings
                          [{:source "pipeline" :severity "error"
                            :message (str "test10 (shard 4): exit 134; read "
                                          "more with bench__log "
                                          "{job: \"test10 (shard 4)\"}")}
                           {:source "pipeline" :severity "error"
                            :message (str "gate: FAIL in a-test; read more "
                                          "with bench__read {path: \"a.clj\"}")}]))
        eng (fresh-engine st)
        _ (a-policy! eng {})
        _ (a-change! eng {})
        _ (open-seat! eng {:scope [{:kind "change"
                                    :actions ["submit" "discard" "stall"]}
                                   {:kind "bench.read" :actions []
                                    :filter {:repo a-repository}}]})
        h (engine/handler eng)
        sid (get-in (rpc h (bearer) "initialize"
                         {:protocolVersion mcp/protocol-version
                          :capabilities {}
                          :clientInfo {:name "routine" :version "0"}})
                    [:headers "Mcp-Session-Id"])
        answer (doc-of (call! h sid "waymark_sit" {:key a-key}))
        said (mapv :message (get-in answer [:feedback :findings]))]
    (is (= "bench__read" (get-in answer [:bench :tools :bench.read]))
        "the seat holds the bench's read and no log read")
    (is (= "test10 (shard 4): exit 134" (first said))
        "a remedy naming a tool the grant does not hold is not carried")
    (is (= "gate: FAIL in a-test; read more with bench__read {path: \"a.clj\"}"
           (second said))
        "and a remedy naming a tool the seat holds rides as the rig said it")))

(deftest feedback-names-a-merge-trains-red-first
  ;; ticket 238f45b3: the change's own branch is green, so the rig's
  ;; feedback says nothing; the train's red rides on the change row
  (let [with-train-red #'mcp/with-train-red
        change {:data {:train_red "train/7 https://ci.example/run/9"
                       :failing_checks ["gate" "test10"]}}
        rig {"findings" [{"source" "review" "message" "nit"}]
             "unavailable" []}
        [first-finding :as findings] (get (with-train-red rig change)
                                          "findings")]
    (is (= 2 (count findings)))
    (is (= "merge-train" (get first-finding "source")))
    (is (str/includes? (get first-finding "message") "train/7"))
    (is (str/includes? (get first-finding "message") "gate, test10"))
    (is (= ["merge-train"]
           (mapv #(get % "source")
                 (get (with-train-red nil change) "findings")))
        "a rig that answered nothing still leaves the train's red")
    (is (= rig (with-train-red rig {:data {:failing_checks ["gate"]}}))
        "a change no train found red is left as the rig said it")
    (is (nil? (with-train-red nil {:data {}})))))

(deftest feedback-carries-the-ops-seats-verdicts-first
  ;; ticket 954e9d25: the ops seat's verdict and remedy on the change's
  ;; head ride in the feedback, not only as a GitHub label
  (let [with-ops-verdicts #'mcp/with-ops-verdicts
        head "1f0c2d3e4a5b60718293a4b5c6d7e8f901234567"
        change {:id "c-1" :data {:head_sha head}}
        run (fn [state verdict & [sha]]
              {:state state
               :data {:check_name "test10" :head_sha (or sha head)
                      :verdict verdict :remedy "Fix the fixture."}})
        rig {"findings" [{"source" "pipeline" "message" "test10 red"}]
             "unavailable" []}]
    (testing "a this_change run shows its remedy first"
      (let [got (with-ops-verdicts rig change [(run :classified "this_change")])
            [first-finding :as findings] (get got "findings")]
        (is (= 2 (count findings)))
        (is (= "ops-seat" (get first-finding "source")))
        (is (= "test10: this_change — Fix the fixture."
               (get first-finding "message")))
        (is (nil? (get got "note")))))
    (testing "only infra runs carry the rerun note"
      (let [note (str (get (with-ops-verdicts rig change
                                              [(run :classified "infra")
                                               (run :reclassified "infra")])
                           "note"))]
        (is (str/includes? note "rerun"))
        (is (str/includes? note "stop the sitting"))
        (is (str/includes? note "Do not stall the ticket"))))
    (testing "a base_red run carries the pull note"
      (let [note (str (get (with-ops-verdicts nil change
                                              [(run :classified "base_red")])
                           "note"))]
        (is (str/includes? note "bench.pull"))
        (is (str/includes? note "Do not stall the ticket"))))
    (testing "with no classified runs on the head the feedback is unchanged"
      (is (= rig (with-ops-verdicts rig change [])))
      (is (= rig (with-ops-verdicts rig change [(run :red nil)])))
      (is (= rig (with-ops-verdicts rig change
                   [(run :classified "this_change" "0ld")])))
      (is (nil? (with-ops-verdicts nil change [(run :superseded nil)]))))))

(deftest feedback-with-no-interrupted-finding-carries-no-rerun-note
  (let [w (world)]
    (is (some? (:feedback (:answer w))))
    (is (nil? (get-in (:answer w) [:feedback :note]))
        "a red test is a verdict about the code, and the seat fixes it")))

;; ── acceptance 4 ────────────────────────────────────────────────────

(deftest a-clean-worktree-refuses-the-submit
  (let [w (world)
        _ (answer! (:state w) "bench__status"
                   {:repo a-repository :branch "waymark/one" :head a-head
                    :base "main" :base_head a-head :dirty 0 :paths []
                    :ahead 0 :behind 0})
        r (submit! w {:why "Nothing changed, but I am trying anyway."})]
    (is (true? (:isError r)))
    (is (str/includes? (text-of r) "nothing to submit"))
    (is (str/includes? (text-of r) "bench__edit")
        "the refusal names the way out")
    (is (empty? (calls-of (:state w) "bench__submit"))
        "and nothing was committed")
    (is (= "open" (name (:state (change-row w))))
        "the row did not move")))

(deftest a-clean-worktree-whose-landing-failed-passes-the-door
  ;; ticket 4792cd3b: a push the forge refused (a token without the
  ;; workflow scope) left the commit built and the branch unpushed.
  ;; The worktree is clean, but the bench still owes the landing, so
  ;; the rig is asked to submit and the retry counts as a round.
  (let [w (world)
        _ (answer! (:state w) "bench__status"
                   {:repo a-repository :branch "waymark/one" :head a-commit
                    :base "main" :base_head a-head :dirty 0 :paths []
                    :ahead 2 :behind 0
                    :landing {:state "failed" :head a-commit}})
        r (submit! w {:why "Retry the landing the forge refused."})]
    (is (false? (:isError r)) (text-of r))
    (is (= 1 (count (calls-of (:state w) "bench__submit")))
        "the rig was asked to submit, and it decides")
    (is (= "submitted" (name (:state (change-row w)))))
    (is (= 1 (get-in (change-row w) [:data :rounds]))
        "a retried landing counts as a round like any submit")))

(deftest a-clean-worktree-with-a-landed-head-is-still-refused
  ;; the change already recorded this landing's head, so its round is
  ;; not owed again (ticket 55dacf17 records only an unrecorded one)
  (let [w (world {} {:head_sha a-commit})
        _ (answer! (:state w) "bench__status"
                   {:repo a-repository :branch "waymark/one" :head a-commit
                    :base "main" :base_head a-head :dirty 0 :paths []
                    :ahead 2 :behind 0
                    :landing {:state "landed" :head a-commit}})
        r (submit! w {:why "Nothing changed, but I am trying anyway."})]
    (is (true? (:isError r)))
    (is (str/includes? (text-of r) "nothing to submit"))
    (is (empty? (calls-of (:state w) "bench__submit"))
        "nothing is owed, so the rig is never asked")
    (is (= "open" (name (:state (change-row w)))))))

(deftest a-submit-commits-with-the-seat-and-the-sitting-on-it
  (let [w (world)
        before (sitting-of w)
        r (submit! w {:why "Fix the fixture's table list."})
        call (first (calls-of (:state w) "bench__submit"))
        row (change-row w)]
    (is (false? (:isError r)) (text-of r))

    (testing "the rig was asked to commit the seat's own sentence"
      (is (= "Fix the fixture's table list." (:message (:arguments call))))
      (is (= 400 (:max_lines (:arguments call)))
          "the ceiling is the policy's and never the model's")
      (is (= a-repository (:repo (:arguments call))))
      (is (= "waymark/one" (:branch (:arguments call)))))

    (testing "with the two trailers, so blame maps to an office"
      (let [trailers (set (:trailers (:arguments call)))]
        (is (contains? trailers (str "Waymark-Seat: " (:id (:seat w)))))
        (is (contains? trailers (str "Waymark-Sitting: " (:id before))))))

    (testing "and the row carries the round"
      (is (= "submitted" (name (:state row))))
      (is (= a-commit (get-in row [:data :head_sha])))
      (is (= 1 (get-in row [:data :rounds])))
      (is (= 0 (get-in row [:data :worktree_dirty])))
      (is (= "waymark/one" (get-in row [:data :branch]))))

    (testing "and the sitting is STILL OPEN (bead waymark-fp62.6.3.4)"
      (is (= :open (:state (sitting-of w)))
          "the submit ends the round on the change; the harness closes
           the sitting, and a fired run raises its one Stop event AFTER
           the submit (spec-seat.md R-12.17)")
      (is (= 0 (long (or (get-in (sitting-of w) [:data :input_tokens]) 0)))
          "and no bill is written here — the hook's report carries it"))

    (testing "and the harness's report, posted after the submit, lands"
      (let [resp (report! w a-harness-bill)
            doc (json resp)
            closed (sitting-of w)]
        (is (= 200 (:status resp)) (str (:body resp)))
        (is (= :closed (:state closed))
            "the harness is what closes the sitting")
        (is (= [12000 3400 90000 1500 7]
               [(long (get-in closed [:data :input_tokens]))
                (long (get-in closed [:data :output_tokens]))
                (long (get-in closed [:data :cache_read_tokens]))
                (long (get-in closed [:data :cache_write_tokens]))
                (long (get-in closed [:data :turns]))])
            "the counts of the submit round are on the row")
        (is (= "One round: the seat submitted the change."
               (get-in closed [:data :note])))
        (is (pos? (:cost_usd doc))
            "so a fired submit round shows its tokens and its cost on
             the ledger")))))

;; ── the title of the pull request (bead waymark-fp62.6.3.13) ────────

(def ^:private a-long-title
  "A title of more than 72 characters, as the mirror reads one off a
  pull request a person opened."
  (str "Reword the stale :spelled-by-hand waiver in grants.clj and "
       "feed_recipe.clj, and say why a form cannot lift it"))

(def ^:private a-long-sentence
  "The seat's own sentence: the whole story of the round, which is
  what made PR #160's title unreadable when the rig cut the commit's
  first line at 200 characters."
  (str "Reworded the stale :spelled-by-hand waiver (grants.clj twice, "
       "the feed_recipe.clj comment and decision_sugar_test.clj twice) "
       "from the old wording to the new one, because a form cannot "
       "lift the waiver on its own."))

(deftest the-pull-requests-title-is-the-changes-own-and-the-sentence-is-the-body
  (let [w (world)
        _ (submit! w {:why a-long-sentence})
        args (:arguments (first (calls-of (:state w) "bench__submit")))]
    (testing "the engine titles the pull request from the ROW"
      (is (= "6.3 The bench" (:title args))
          "the change's own title, and never the seat's sentence"))
    (testing "and the seat's sentence is the commit message and the body"
      (is (= a-long-sentence (:message args)))
      (is (= a-long-sentence (:description args))))))

(deftest a-title-longer-than-the-ceiling-is-cut-at-the-last-whole-word
  (let [w (world {} {:title a-long-title})
        _ (submit! w {:why "Fix the fixture's table list."})
        args (:arguments (first (calls-of (:state w) "bench__submit")))]
    (is (< 72 (count a-long-title)) "the fixture is long enough to cut")
    (is (>= 72 (count (:title args)))
        "a pull request title is a label, so the engine cuts it")
    (is (= "Reword the stale :spelled-by-hand waiver in grants.clj and"
           (:title args))
        "the cut keeps the front of the title AND the last whole word:
         a hard cut at 72 ended one of this house's own pull requests
         in the middle of a word (bead waymark-fp62.6.3.13)")
    (is (not (str/ends-with? (:title args) " "))
        "and the space the cut fell on goes with it"))
  (testing "a title with no space in it is cut hard, because there is
            no boundary to cut on"
    (let [long-word (apply str (repeat 90 "a"))
          w (world {} {:title long-word})
          _ (submit! w {:why "Fix the fixture's table list."})
          args (:arguments (first (calls-of (:state w) "bench__submit")))]
      (is (= (subs long-word 0 72) (:title args))))))

(deftest a-rejected-push-refuses-and-the-remedy-names-the-pull-power
  (let [w (world)
        _ (answer! (:state w) "bench__submit"
                   {:refused "push_rejected"
                    :commit a-commit
                    :reason "the remote has commits you do not have"
                    :remedy "use pull from head, then submit again"})
        r (submit! w {:why "Fix the fixture's table list."})
        said (text-of r)]
    (is (true? (:isError r)))
    (is (str/includes? said "push_rejected"))
    (is (str/includes? said "bench__pull")
        "the way out is a POWER the seat already holds")
    (is (= "open" (name (:state (change-row w))))
        "the round did not count: nothing landed")
    (is (= :open (:state (sitting-of w)))
        "and the sitting is still open — the round ends on a push that
         landed, not on one that did not")))

(defn- behind!
  "The bench reads the branch `n` commits behind its base."
  [w n & {:as more}]
  (swap! (:state w) update-in [:answers "bench__status"] merge
         (assoc more :behind n)))

(deftest a-submit-on-a-moved-base-merges-it-in-before-the-push
  ;; ticket c69b96b5: no conflict, so the branch is brought up to date
  ;; at the submit, with no model, and no round is lost to it
  (let [w (world)
        _ (behind! w 2)
        _ (answer! (:state w) "bench__pull"
                   {:repo "ckopsa/waymark" :branch "waymark/one"
                    :head a-head :merged true})
        r (submit! w {:why "Fix the fixture's table list."})
        tools (mapv :tool (:calls @(:state w)))
        pulls (calls-of (:state w) "bench__pull")]
    (is (false? (:isError r)) (text-of r))
    (is (= 1 (count pulls)))
    (is (= "base" (str (:from (:arguments (first pulls))))))
    (is (< (.indexOf ^java.util.List tools "bench__pull")
           (.indexOf ^java.util.List tools "bench__submit"))
        "the base is merged in before the commit and the push")
    (is (= "submitted" (name (:state (change-row w)))))
    (is (= 1 (get-in (change-row w) [:data :rounds])))))

(deftest a-submit-on-a-moved-base-that-conflicts-is-answered-at-once
  ;; ticket c69b96b5: the seat hears it in the sitting that wrote the
  ;; change, with the files named, and nothing is pushed
  (let [w (world)
        _ (behind! w 1)
        _ (answer! (:state w) "bench__pull"
                   {:refused "merge_conflict"
                    :reason "CONFLICT (content): Merge conflict in src/a.clj"
                    :conflicts ["src/a.clj"]})
        r (submit! w {:why "Fix the fixture's table list."})
        said (text-of r)]
    (is (true? (:isError r)))
    (is (str/includes? said "src/a.clj"))
    (is (str/includes? said "bench__edit"))
    (is (empty? (calls-of (:state w) "bench__submit"))
        "nothing was committed or pushed")
    (is (= "open" (name (:state (change-row w)))))
    (is (= :open (:state (sitting-of w))))))

(deftest a-submit-on-an-unmoved-base-asks-no-pull
  (testing "a base that has not moved is as before"
    (let [w (world)
          r (submit! w {:why "Fix the fixture's table list."})]
      (is (false? (:isError r)) (text-of r))
      (is (empty? (calls-of (:state w) "bench__pull")))
      (is (seq (calls-of (:state w) "bench__submit")))))
  (testing "a merge the seat is resolving goes out as it stands"
    (let [w (world)
          _ (behind! w 1 :merge_in_progress true)
          r (submit! w {:why "Take main."})]
      (is (false? (:isError r)) (text-of r))
      (is (empty? (calls-of (:state w) "bench__pull")))
      (is (seq (calls-of (:state w) "bench__submit"))))))

(deftest a-walled-submit-sets-the-head-its-recording-names
  ;; ticket 4977c3e9: a clone's wall answers bench__submit from the
  ;; seed's recording, {:status "done" :result {…}}, and no GitHub
  ;; event writes the head after it: the submit itself must
  (let [walled-head "9f8e7d6c5b4a39281706f5e4d3c2b1a098765432"
        w (world)
        _ (answer! (:state w) "bench__submit"
                   {:status "done"
                    :result {:repo "ckopsa/waymark" :branch "waymark/one"
                             :commit walled-head :pushed true}})
        r (submit! w {:why "Fix the fixture's table list."})]
    (is (not (:isError r)) (text-of r))
    (is (= walled-head (get-in (change-row w) [:data :head_sha])))))

(deftest the-trial-seeds-submit-recording-sets-the-head
  ;; ticket b6896893: the onboarding-trial seed's own bench__submit
  ;; recording, answered by the wall, gives the change its head
  (let [recorded (let [r (get-in (edn/read-string
                                  (slurp (io/resource "waymark10/onboarding-trial/seed.edn")))
                                 [:rehearsal :effects "bench__submit"])]
                   ;; the first round's (ticket 2f84e9d6)
                   (if (vector? r) (first r) r))
        walled-head "5eed0000000000000000000000000000000000b2"
        w (world)
        _ (answer! (:state w) "bench__submit" recorded)
        r (submit! w {:why "Write the house's org."})]
    (is (not (:isError r)) (text-of r))
    (is (= walled-head (get-in (change-row w) [:data :head_sha])))))

(deftest at-the-round-ceiling-the-door-refuses-and-the-stall-moves-the-row
  (let [w (world {:rounds_per_change 2} {})
        change-id (str (:id (:change w)))
        ;; two rounds already spent — the maintenance write
        ;; `bump-counter!` makes, one kind over
        _ (let [st (:storage (:eng w))]
            (store/with-tx st
              (fn [tx]
                (let [row (store/load-row st tx :change change-id {})]
                  (store/update-data! st tx :change change-id
                                      (assoc (:data row) :rounds 2) nil)))))
        r (submit! w {:why "One more try."})
        said (text-of r)]
    (is (true? (:isError r)))
    (is (str/includes? said "2 of the 2 rounds"))
    (is (str/includes? said "change.stall")
        "the refusal names the door that moves the row")
    (is (empty? (calls-of (:state w) "bench__submit"))
        "nothing was committed at the ceiling")

    (testing "and the door it names does move the row"
      (let [stalled (call! (:h w) (:sid w) "waymark_invoke"
                           {:kind "change" :id change-id :action "stall"
                            :input {:why "The same test fails on the base commit."}})]
        (is (false? (:isError stalled)) (text-of stalled))
        (is (= "stuck" (name (:state (change-row w)))))))))

(defn- at-the-ceiling
  "A world whose change has spent every one of its 6 rounds."
  []
  (let [w (world {:rounds_per_change 6} {})
        change-id (str (:id (:change w)))
        st (:storage (:eng w))]
    (store/with-tx st
      (fn [tx]
        (let [row (store/load-row st tx :change change-id {})]
          (store/update-data! st tx :change change-id
                              (assoc (:data row) :rounds 6) nil))))
    w))

(defn- since-push! [w merges others dirty]
  (swap! (:state w) update-in [:answers "bench__status"] assoc
         :dirty 0 :paths [] :ahead 1
         :since_push {:merges_of_base merges :other_commits others
                      :dirty_paths dirty}))

(deftest a-round-that-only-merges-the-base-passes-the-ceiling-and-does-not-count
  (let [w (at-the-ceiling)
        _ (since-push! w 1 0 0)
        r (submit! w {:why "Take main."})]
    (is (false? (:isError r)) (text-of r))
    (is (seq (calls-of (:state w) "bench__submit")))
    (is (= 6 (get-in (change-row w) [:data :rounds]))
        "a base-only round leaves the count where it was")
    (is (= "base_merge" (get-in (change-row w) [:data :last_round_kind])))))

(deftest a-round-with-other-commits-is-refused-at-the-ceiling
  (let [w (at-the-ceiling)
        _ (since-push! w 1 1 0)
        r (submit! w {:why "Take main and fix."})]
    (is (true? (:isError r)))
    (is (str/includes? (text-of r) "6 of the 6 rounds"))
    (is (empty? (calls-of (:state w) "bench__submit")))))

(deftest an-unreachable-rig-is-refused-at-the-ceiling
  (let [w (at-the-ceiling)
        _ (since-push! w 1 0 0)
        _ (swap! (:state w) assoc :down true)
        r (submit! w {:why "Take main."})]
    (is (true? (:isError r)))
    (is (str/includes? (text-of r) "6 of the 6 rounds"))
    (is (= 6 (get-in (change-row w) [:data :rounds])))))

;; ── acceptance 5 ────────────────────────────────────────────────────

(deftest a-discard-throws-the-edits-away-and-keeps-the-branch
  (let [w (world)
        r (call! (:h w) (:sid w) "waymark_invoke"
                 {:kind "change" :id (str (:id (:change w)))
                  :action "discard" :input {}})
        call (first (calls-of (:state w) "bench__discard"))]
    (is (false? (:isError r)) (text-of r))
    (is (= {:repo a-repository :branch "waymark/one"} (:arguments call))
        "no drop_branch at all: a model's discard keeps the branch")
    (is (= 0 (get-in (change-row w) [:data :worktree_dirty])))
    (is (= "open" (name (:state (change-row w))))
        "the change stands; only the worktree moved")))

(deftest the-branch-drop-wall-is-a-registered-hold
  (is (holds/hold? :only-a-person-drops-the-branch)
      "the guard's `:hold true` registered it when the module loaded"))

(deftest a-models-drop-is-held-for-its-person-and-the-allow-runs-it
  (let [w (world)
        eng (:eng w)
        change-id (str (:id (:change w)))
        r (call! (:h w) (:sid w) "waymark_invoke"
                 {:kind "change" :id change-id :action "discard"
                  :input {:drop_branch true}})
        held-id (:held_call (doc-of r))
        held-row (fn []
                   (store/with-tx (:storage eng)
                     (fn [tx] (store/load-row (:storage eng) tx :held_call
                                              (str held-id) {}))))]
    (testing "the model's drop is not served: it waits on the person"
      (is (false? (:isError r)) (text-of r))
      (is (true? (:held (doc-of r))) (text-of r))
      (is (some? held-id))
      (is (empty? (calls-of (:state w) "bench__discard"))
          "nothing reached the rig while the call waits")
      (is (= "colton" (str (get-in (held-row) [:data :owner])))
          "owned by the person the seat acts for"))
    (testing "a forged :within, naming a call nobody allowed, is refused"
      (let [e (try (inv/invoke! eng :change change-id :discard
                                {:drop_branch true}
                                {:principal (t/principal {:id "bench-seat"
                                                          :type :agent})
                                 :within {:kind :held_call :action :allow
                                          :id held-id}})
                   nil
                   (catch clojure.lang.ExceptionInfo e e))]
        (is (some? e) "the door did not open")
        (is (= :only-a-person-drops-the-branch
               (some-> (:guard (ex-data e)) name keyword))
            (pr-str (ex-data e))))
      (is (empty? (calls-of (:state w) "bench__discard"))))
    (testing "the person's Allow runs the drop exactly as written"
      (let [out (inv/invoke! eng :held_call (str held-id) :allow {}
                             {:principal person})]
        (held/after-allow! eng (get (inv/resources eng) :held_call)
                           :allow out))
      (let [calls (calls-of (:state w) "bench__discard")]
        (is (= 1 (count calls)))
        (is (true? (:drop_branch (:arguments (first calls))))))
      (is (= "done" (name (:state (held-row))))))))

(deftest a-persons-own-drop-runs-directly
  (let [w (world)
        change-id (str (:id (:change w)))]
    (inv/invoke! (:eng w) :change change-id :discard {:drop_branch true}
                 {:principal person})
    (is (true? (:drop_branch (:arguments (first (calls-of (:state w)
                                                          "bench__discard"))))))))

;; ── acceptance 6 ────────────────────────────────────────────────────

(deftest every-refusal-counts-one-on-the-open-sitting
  (let [w (world)
        _ (answer! (:state w) "bench__status"
                   {:repo a-repository :branch "waymark/one" :head a-head
                    :base "main" :base_head a-head :dirty 0 :paths []
                    :ahead 0 :behind 0})
        start (long (or (get-in (sitting-of w) [:data :refusals]) 0))]
    (is (= 0 start) "a fresh sitting has refused nothing")

    (testing "a handler's refusal counts, because it is a 409 like any other"
      (submit! w {:why "Nothing changed, but I am trying anyway."})
      (is (= 1 (long (get-in (sitting-of w) [:data :refusals])))))

    (testing "and a held call is an answer, not a refusal, so it counts nothing"
      (call! (:h w) (:sid w) "waymark_invoke"
             {:kind "change" :id (str (:id (:change w))) :action "discard"
              :input {:drop_branch true}})
      (is (= 1 (long (get-in (sitting-of w) [:data :refusals])))))

    (testing "…and the sitting is still open, so the seat may go on"
      (is (= :open (:state (sitting-of w)))))))

;; ── the enrolment (bead waymark-fp62.6.3.8) ─────────────────────────
;;
;; ONE SENTENCE ABOUT A REPOSITORY. A person writes the repo_policy
;; row; the engine tells the rig. These tests read the row the engine
;; wrote AND the call the rig heard, because a row that says it is
;; enrolled and a rig that never heard of the repository is the one
;; failure this half exists to prevent.

(defn- policy-row
  "The policy row as stored."
  [eng id]
  (store/with-tx (:storage eng)
    (fn [tx] (store/load-row (:storage eng) tx :repo_policy (str id) {}))))

(defn- actions-of
  "Every action the transition log carries for one row, by name."
  [eng kind id]
  (into #{}
        (map #(name (:action %)))
        (store/with-tx (:storage eng)
          (fn [tx] (store/transitions (:storage eng) tx
                                      {:kind kind :resource-id (str id)}
                                      {:limit 20})))))

(deftest a-policy-create-enrols-the-repository-with-the-bench
  (let [st (state)
        eng (fresh-engine st)
        row (a-policy! eng {:clone_url "https://git.example/waymark.git"})
        call (first (calls-of st "bench__enroll"))
        stored (policy-row eng (:id row))]
    (is (= {:repo a-repository
            :clone_url "https://git.example/waymark.git"
            :default_branch "main"
            :deny ["*.env"]
            :land {:target "main" :rebase false :stages []
                   :pull_request {:auto_merge true}}}
           (:arguments call))
        "the whole sentence the rig needs: the name it holds the clone
         under, where to clone it from, which branch a worktree starts
         from, the paths it never serves, and what a submit LANDS —
         without the land block the rig only pushes, and the branch
         gets no pull request at all (bead waymark-fp62.6.3.9)")
    (is (false? (get-in (:arguments call) [:land :rebase]))
        "a seat may work on a person's own pull request branch, and a
         rebase there rewrites a person's history")
    (is (true? (get-in (:arguments call) [:land :pull_request :auto_merge]))
        "the policy says a green gate merges the change, so the rig
         turns auto-merge ON for the pull request it opens and no
         person taps merge (bead waymark-fp62.6.3.15)")
    (is (some? (get-in stored [:data :enrolled_at]))
        "and the row says the bench holds this repository now")
    (is (nil? (get-in stored [:data :note]))
        "with nothing to explain")))

(deftest a-delegate-states-the-policy-and-a-model-alone-does-not
  ;; The owner's ruling, 2026-09-19: a person works with a model to add
  ;; a repository, so the wall is against a model ALONE. This lives in
  ;; the suite and not beside the kind's scenarios because a check-tier
  ;; actor carries id, roles and type, and never acts-for.
  (let [st (state)
        eng (fresh-engine st)
        row (a-policy! eng {})
        delegate (assoc (t/principal {:id "claude-for-colton" :type :agent
                                      :display "Claude for Colton"})
                        :acts-for "colton")
        ;; the restate is fenced: it wants the row's own etag, the
        ;; shape the wire spells it in
        restated (fn [who lines]
                   (let [current (policy-row eng (:id row))]
                     (inv/invoke! eng :repo_policy (str (:id row)) :restate
                                  (assoc (select-keys (:data current)
                                                      [:repository :branch_pattern :base
                                                       :max_lines :opens_pr :auto_merge
                                                       :rounds_per_change :formatter
                                                       :deny :orientation])
                                         :max_lines lines)
                                  {:principal who
                                   :if-match (inv/etag :repo_policy (:id row)
                                                       (:version current))})))]
    (testing "an agent that acts for a person is the person's hand"
      (restated delegate 600)
      (is (= 600 (get-in (policy-row eng (:id row)) [:data :max_lines]))
          "the grant it wears is the person's decision, and the row moved"))
    (testing "an agent that acts for nobody is a model alone, and the wall stands"
      (is (thrown? clojure.lang.ExceptionInfo (restated clerk 4000)))
      (is (= 600 (get-in (policy-row eng (:id row)) [:data :max_lines]))
          "a seat's sitter could otherwise raise its own ceiling"))))

(deftest only-a-manager-states-the-policy
  ;; ticket 3a5b43b3 (R-3.2): which repositories the house works and
  ;; which checks it wants. With the factory domain owned, a
  ;; contributor is refused at each door with the role named, and a
  ;; manager passes.
  (let [st (state)
        eng (fresh-engine st)
        mara (t/principal {:id "mara" :display "Mara"})
        cole (t/principal {:id "cole" :display "Cole"})
        _ (roles/ensure-factory-roles! eng)
        _ (doseq [[id role] [["mara" "manager"] ["cole" "contributor"]]]
            (inv/create! eng :member {:display id :actor_type "human" :roles [role]}
                         {:principal members/registrar :id id}))
        _ (inv/create! eng :member {:display "colton" :actor_type "human"}
                       {:principal members/registrar :id "colton"})
        d (:row (inv/create! eng :domain {:name "factory"
                                          :charter "The engine's own work."
                                          :budget_usd_per_week 40M}
                             {:principal person}))
        _ (inv/invoke! eng :domain (str (:id d)) :restate {:owner "colton"}
                       {:principal person
                        :if-match (inv/etag :domain (str (:id d)) (:version d))})
        refused (fn [thunk]
                  (try (thunk) nil
                       (catch clojure.lang.ExceptionInfo e (pr-str (ex-data e)))))
        created (fn [who repo]
                  (:row (inv/create! eng :repo_policy
                                     {:repository repo
                                      :branch_pattern "waymark/*"
                                      :base "main"
                                      :max_lines 400
                                      :opens_pr true
                                      :auto_merge true
                                      :rounds_per_change 3
                                      :formatter "runner"}
                                     {:principal who})))
        restated (fn [who id lines]
                   (let [current (policy-row eng id)]
                     (inv/invoke! eng :repo_policy (str id) :restate
                                  (assoc (select-keys (:data current)
                                                      [:repository :branch_pattern :base
                                                       :max_lines :opens_pr :auto_merge
                                                       :rounds_per_change :formatter])
                                         :max_lines lines)
                                  {:principal who
                                   :if-match (inv/etag :repo_policy id
                                                       (:version current))})))
        moved (fn [who id action]
                (inv/invoke! eng :repo_policy (str id) action {} {:principal who}))]
    (testing "create"
      (is (re-find #"`manager` role" (str (refused #(created cole "ckopsa/cole")))))
      (is (nil? (refused #(created mara "ckopsa/mara")))))
    (let [id (:id (created mara "ckopsa/kept"))]
      (testing "restate"
        (is (re-find #"`manager` role" (str (refused #(restated cole id 4000)))))
        (is (= 400 (get-in (policy-row eng id) [:data :max_lines])))
        (restated mara id 600)
        (is (= 600 (get-in (policy-row eng id) [:data :max_lines]))))
      (testing "retire"
        (is (re-find #"`manager` role" (str (refused #(moved cole id :retire)))))
        (is (nil? (refused #(moved mara id :retire)))))
      (testing "restore"
        (is (re-find #"`manager` role" (str (refused #(moved cole id :restore)))))
        (is (nil? (refused #(moved mara id :restore))))))))

(deftest the-hosted-workflows-wall-is-a-registered-hold
  (is (holds/hold? :only-a-person-widens-the-hosted-workflows)
      "the guard's `:hold true` registered it when the module loaded"))

(deftest a-delegates-added-hosted-workflow-waits-for-the-person
  ;; ticket 407323ef. In the suite and not beside the kind's scenarios
  ;; for the reason above: a check-tier agent never acts-for, so the
  ;; first wall would answer before this one.
  (let [st (state)
        eng (fresh-engine st)
        tofu ".github/workflows/tofu.yml"
        ansible ".github/workflows/ansible.yml"
        drift ".github/workflows/drift.yml"
        row (a-policy! eng {:hosted_workflows [tofu ansible]})
        delegate (assoc (t/principal {:id "claude-for-colton" :type :agent
                                      :display "Claude for Colton"})
                        :acts-for "colton")
        restated (fn [who hosted]
                   (let [current (policy-row eng (:id row))]
                     (inv/invoke! eng :repo_policy (str (:id row)) :restate
                                  (assoc (select-keys (:data current)
                                                      [:repository :branch_pattern :base
                                                       :max_lines :opens_pr :auto_merge
                                                       :rounds_per_change :formatter
                                                       :deny :orientation])
                                         :hosted_workflows hosted)
                                  {:principal who
                                   :if-match (inv/etag :repo_policy (:id row)
                                                       (:version current))})))
        hosted-now #(get-in (policy-row eng (:id row)) [:data :hosted_workflows])]
    (testing "an agent's added entry is the hold's refusal, and the row stands"
      (let [e (try (restated delegate [tofu ansible drift])
                   nil
                   (catch clojure.lang.ExceptionInfo e e))]
        (is (some? e) "the door did not open")
        (is (= :only-a-person-widens-the-hosted-workflows
               (some-> (:guard (ex-data e)) name keyword))
            (pr-str (ex-data e)))
        (is (= [tofu ansible] (hosted-now)))))
    (testing "an agent's restate that leaves the list as it stands is not held"
      (restated delegate [ansible tofu])
      (is (= [ansible tofu] (hosted-now))))
    (testing "an agent's removal narrows the exception and is not held"
      (restated delegate [tofu])
      (is (= [tofu] (hosted-now))))
    (testing "the person's own added entry runs directly"
      (restated person [tofu drift])
      (is (= [tofu drift] (hosted-now))))))

(deftest the-merge-gate-wall-is-a-registered-hold
  (is (holds/hold? :only-a-person-loosens-the-merge-gate)
      "the guard's `:hold true` registered it when the module loaded"))

(deftest a-delegates-loosened-merge-gate-waits-for-the-person
  ;; ticket 68643356. In the suite for the reason above.
  (let [st (state)
        eng (fresh-engine st)
        row (a-policy! eng {:auto_merge false :required_checks ["gate" "lint"]})
        delegate (assoc (t/principal {:id "claude-for-colton" :type :agent
                                      :display "Claude for Colton"})
                        :acts-for "colton")
        restated (fn [who changed]
                   (let [current (policy-row eng (:id row))]
                     (inv/invoke! eng :repo_policy (str (:id row)) :restate
                                  (merge (select-keys (:data current)
                                                      [:repository :branch_pattern :base
                                                       :max_lines :opens_pr :auto_merge
                                                       :required_checks
                                                       :rounds_per_change :formatter
                                                       :deny :orientation])
                                         changed)
                                  {:principal who
                                   :if-match (inv/etag :repo_policy (:id row)
                                                       (:version current))})))
        held-by (fn [changed]
                  (try (restated delegate changed)
                       nil
                       (catch clojure.lang.ExceptionInfo e
                         (some-> (:guard (ex-data e)) name keyword))))
        gate-now #(select-keys (:data (policy-row eng (:id row)))
                               [:auto_merge :required_checks])]
    (testing "an agent's auto_merge turned on is the hold's refusal, and the row stands"
      (is (= :only-a-person-loosens-the-merge-gate (held-by {:auto_merge true})))
      (is (= {:auto_merge false :required_checks ["gate" "lint"]} (gate-now))))
    (testing "an agent's dropped required check is the hold's refusal, and the row stands"
      (is (= :only-a-person-loosens-the-merge-gate
             (held-by {:required_checks ["gate"]})))
      (is (= {:auto_merge false :required_checks ["gate" "lint"]} (gate-now))))
    (testing "an agent's added required check narrows the gate and is not held"
      (restated delegate {:required_checks ["lint" "gate" "deploy"]})
      (is (= {:auto_merge false :required_checks ["lint" "gate" "deploy"]}
             (gate-now))))
    (testing "the person's own loosening runs directly"
      (restated person {:auto_merge true :required_checks ["gate"]})
      (is (= {:auto_merge true :required_checks ["gate"]} (gate-now))))
    (testing "an agent's auto_merge turned off narrows the gate and is not held"
      (restated delegate {:auto_merge false})
      (is (= {:auto_merge false :required_checks ["gate"]} (gate-now))))))

(deftest the-hosted-ok-wall-is-a-registered-hold
  (is (holds/hold? :only-a-person-turns-hosted-ok-on)
      "the guard's `:hold true` registered it when the module loaded"))

(deftest a-delegates-hosted-ok-turned-on-waits-for-the-person
  ;; ticket d39b224b. In the suite for the reason above.
  (let [st (state)
        eng (fresh-engine st)
        row (a-policy! eng {})
        delegate (assoc (t/principal {:id "claude-for-colton" :type :agent
                                      :display "Claude for Colton"})
                        :acts-for "colton")
        restated (fn [who changed]
                   (let [current (policy-row eng (:id row))]
                     (inv/invoke! eng :repo_policy (str (:id row)) :restate
                                  (merge (select-keys (:data current)
                                                      [:repository :branch_pattern :base
                                                       :max_lines :opens_pr :auto_merge
                                                       :rounds_per_change :formatter
                                                       :deny :orientation])
                                         changed)
                                  {:principal who
                                   :if-match (inv/etag :repo_policy (:id row)
                                                       (:version current))})))
        held-by (fn [changed]
                  (try (restated delegate changed)
                       nil
                       (catch clojure.lang.ExceptionInfo e
                         (some-> (:guard (ex-data e)) name keyword))))
        hosted-ok-now #(get-in (policy-row eng (:id row)) [:data :hosted_ok])]
    (testing "an agent's hosted_ok turned on is the hold's refusal, and the row stands"
      (is (= :only-a-person-turns-hosted-ok-on (held-by {:hosted_ok true})))
      (is (not (true? (hosted-ok-now)))))
    (testing "the person's own hosted_ok turned on runs directly"
      (restated person {:hosted_ok true})
      (is (true? (hosted-ok-now))))
    (testing "an agent's restate that leaves hosted_ok on is not held"
      (is (nil? (held-by {:hosted_ok true})))
      (is (true? (hosted-ok-now))))
    (testing "an agent's hosted_ok turned off narrows the exception and is not held"
      (is (nil? (held-by {:hosted_ok false})))
      (is (false? (hosted-ok-now))))))

(deftest a-policy-states-its-merge-strategy-and-never-its-train
  ;; the merge train, slice a (ticket 394d0602): data only
  (let [st (state)
        eng (fresh-engine st)
        row (a-policy! eng {})
        strategy #(get-in (policy-row eng (:id row)) [:data :merge_strategy])
        train-size #(get-in (policy-row eng (:id row)) [:data :train_size])
        restated (fn [extra]
                   (let [current (policy-row eng (:id row))]
                     (inv/invoke! eng :repo_policy (str (:id row)) :restate
                                  (merge (select-keys (:data current)
                                                      [:repository :branch_pattern :base
                                                       :max_lines :opens_pr :auto_merge
                                                       :rounds_per_change :formatter
                                                       :deny :orientation])
                                         extra)
                                  {:principal person
                                   :if-match (inv/etag :repo_policy (:id row)
                                                       (:version current))})))]
    (testing "a row without either reads as line / 4"
      (is (= "line" (bench/merge-strategy-of {:data {}})))
      (is (= 4 (bench/train-size-of {:data {}}))))
    (testing "a restate states line and train"
      (doseq [s ["train" "line"]]
        (restated {:merge_strategy s})
        (is (= s (strategy)))
        (is (= s (bench/merge-strategy-of (policy-row eng (:id row)))))))
    (testing "and refuses another word"
      (is (thrown? clojure.lang.ExceptionInfo
                   (restated {:merge_strategy "convoy"})))
      (is (= "line" (strategy))))
    (testing "a restate states 2 to 10"
      (doseq [n [2 10]]
        (restated {:train_size n})
        (is (= n (train-size)))))
    (testing "and refuses 1 and 11"
      (doseq [n [1 11]]
        (is (thrown? clojure.lang.ExceptionInfo (restated {:train_size n})))
        (is (= 10 (train-size)))))
    (testing "the train is the engine's to write, and no input carries it"
      (is (thrown? clojure.lang.ExceptionInfo
                   (restated {:line_train {:branch "train/1" :changes [] :prs []
                                           :started_at "2026-09-29T12:00:00Z"}})))
      (is (nil? (get-in (policy-row eng (:id row)) [:data :line_train]))))))

(deftest an-org-lane-has-its-own-line-ceiling
  ;; ticket bacb84f2
  (let [lanes [{:name "orgs" :paths ["orgs/**"]}]
        policy {:data {:max_lines 800 :lanes lanes
                       :lane_max_lines {:orgs 3000}}}]
    (testing "a change touching only one org directory takes the lane's ceiling"
      (is (= 3000 (bench/max-lines-for policy ["orgs/x/plan.edn"
                                                "orgs/x/scenarios/a.edn"]))))
    (testing "the same paths with one outside orgs/ keep max_lines"
      (is (= 800 (bench/max-lines-for policy ["orgs/x/plan.edn"
                                               "factory10/src/x.clj"]))))
    (testing "a submit that names no paths keeps max_lines"
      (is (= 800 (bench/max-lines-for policy []))))
    (testing "a policy without lane_max_lines behaves as today"
      (is (= 800 (bench/max-lines-for {:data {:max_lines 800 :lanes lanes}}
                                      ["orgs/x/plan.edn"])))
      (is (= 400 (bench/max-lines-for {:data {}} ["orgs/x/plan.edn"]))))
    (testing "a lane is named by its prefix, and the longest prefix wins"
      (is (= 3000 (bench/lane-max-lines-of policy "orgs/x")))
      (is (= 800 (bench/lane-max-lines-of policy "engine")))
      (is (= 800 (bench/lane-max-lines-of policy "orgsx")))
      (is (= 1200 (bench/lane-max-lines-of
                   (assoc-in policy [:data :lane_max_lines :orgs/x] 1200)
                   "orgs/x"))))))

(deftest a-policy-that-opens-no-pull-request-lands-without-one
  (let [st (state)
        eng (fresh-engine st)
        _ (a-policy! eng {:opens_pr false :base "dev"})
        land (:land (:arguments (first (calls-of st "bench__enroll"))))]
    (is (= {:target "dev" :rebase false :stages []} land)
        "the policy says the push opens no pull request, so the block
         carries none and the rig pushes the branch and stops")))

(deftest a-policy-that-merges-by-a-person-tells-the-rig-so
  (let [st (state)
        eng (fresh-engine st)
        _ (a-policy! eng {:auto_merge false})
        land (:land (:arguments (first (calls-of st "bench__enroll"))))]
    (is (= {:auto_merge false} (:pull_request land))
        "the policy leaves the merge to a person, so the rig opens the
         pull request and turns nothing on")))

;; ── the bench's test (ticket bae401d5) ──────────────────────────────────

(deftest a-policy-with-a-test-block-tells-the-rig-its-workflow
  (let [st (state)
        eng (fresh-engine st)
        row (a-policy! eng {:test {:workflow "tests.yml" :input "only"}})
        sent (fn [n] (:arguments (nth (calls-of st "bench__enroll") n)))]
    (is (= {:workflow "tests.yml" :input "only"} (:test (sent 0)))
        "enroll carries the workflow the bench's test dispatches")
    (let [current (policy-row eng (:id row))]
      (inv/invoke! eng :repo_policy (str (:id row)) :restate
                   (assoc (select-keys (:data current)
                                       [:repository :branch_pattern :base
                                        :max_lines :opens_pr :auto_merge
                                        :rounds_per_change :formatter
                                        :deny :orientation])
                          :test {:workflow "ci.yml" :input "select"})
                   {:principal person
                    :if-match (inv/etag :repo_policy (:id row)
                                        (:version current))}))
    (is (= {:workflow "ci.yml" :input "select"} (:test (sent 1)))
        "a restate that changes the block sends it again, so the rig
         replaces its entry")))

(deftest a-policy-without-a-test-block-sends-no-test-key
  (let [st (state)
        eng (fresh-engine st)
        _ (a-policy! eng {})
        args (:arguments (first (calls-of st "bench__enroll")))]
    (is (not (contains? args :test))
        "no key at all, so a rig that does not know `test` still enrolls
         the repository")))

(deftest a-policy-restated-with-a-select-pattern-enrolls-with-it
  (let [st (state)
        eng (fresh-engine st)
        row (a-policy! eng {:test {:workflow "tests.yml" :input "only"}})
        sent (fn [n] (:arguments (nth (calls-of st "bench__enroll") n)))
        pattern "^[A-Za-z_]\\w*(?:\\.[A-Za-z_]\\w*)+$"]
    (is (not (contains? (:test (sent 0)) :select_pattern))
        "a block without a pattern sends none, so the rig keeps its default")
    (let [current (policy-row eng (:id row))]
      (inv/invoke! eng :repo_policy (str (:id row)) :restate
                   (assoc (select-keys (:data current)
                                       [:repository :branch_pattern :base
                                        :max_lines :opens_pr :auto_merge
                                        :rounds_per_change :formatter
                                        :deny :orientation])
                          :test {:workflow "tests.yml" :input "only"
                                 :select_pattern pattern})
                   {:principal person
                    :if-match (inv/etag :repo_policy (:id row)
                                        (:version current))}))
    (is (= {:workflow "tests.yml" :input "only" :select_pattern pattern}
           (:test (sent 1)))
        "the restate carries the pattern to the rig's enrollment")))

(deftest a-policy-restated-with-a-check-enrolls-with-it
  (let [st (state)
        eng (fresh-engine st)
        row (a-policy! eng {})
        sent (fn [n] (:arguments (nth (calls-of st "bench__enroll") n)))
        check {:command "cd workqueue10 && clojure -M:check" :timeout 600}]
    (is (not (contains? (sent 0) :check))
        "a policy without a check sends none, so the rig keeps its own")
    (let [current (policy-row eng (:id row))]
      (inv/invoke! eng :repo_policy (str (:id row)) :restate
                   (assoc (select-keys (:data current)
                                       [:repository :branch_pattern :base
                                        :max_lines :opens_pr :auto_merge
                                        :rounds_per_change :formatter
                                        :deny :orientation])
                          :check check)
                   {:principal person
                    :if-match (inv/etag :repo_policy (:id row)
                                        (:version current))}))
    (is (= check (:check (sent 1)))
        "the restate carries the check step to the rig's enrollment")))

(deftest a-policy-restated-with-hosted-workflows-enrolls-with-them
  (let [st (state)
        eng (fresh-engine st)
        row (a-policy! eng {})
        sent (fn [n] (:arguments (nth (calls-of st "bench__enroll") n)))
        hosted [".github/workflows/tofu.yml" ".github/workflows/ansible.yml"]]
    (is (not (contains? (sent 0) :hosted_workflows))
        "a policy with no exception sends none")
    (let [current (policy-row eng (:id row))]
      (inv/invoke! eng :repo_policy (str (:id row)) :restate
                   (assoc (select-keys (:data current)
                                       [:repository :branch_pattern :base
                                        :max_lines :opens_pr :auto_merge
                                        :rounds_per_change :formatter
                                        :deny :orientation])
                          :hosted_workflows hosted)
                   {:principal person
                    :if-match (inv/etag :repo_policy (:id row)
                                        (:version current))}))
    (is (= hosted (:hosted_workflows (:data (policy-row eng (:id row)))))
        "the row carries the list the person stated")
    (is (= hosted (:hosted_workflows (sent 1)))
        "the restate carries the list to the rig's enrollment")))

(deftest a-policy-with-hosted-ok-enrolls-with-it
  (let [enrolled (fn [extra]
                   (let [st (state)]
                     (a-policy! (fresh-engine st) extra)
                     (:arguments (first (calls-of st "bench__enroll")))))]
    (is (not (contains? (enrolled {}) :hosted_ok))
        "a policy that states no hosted_ok sends none")
    (is (true? (:hosted_ok (enrolled {:hosted_ok true})))
        "a policy with hosted_ok true carries it to the rig's enrollment")))

(deftest a-patch-restate-leaves-the-groom-floor-as-it-stood
  (let [st (state)
        eng (fresh-engine st)
        row (a-policy! eng {:groom_floor 4 :groom_floor_settle_seconds 7200})
        current (policy-row eng (:id row))]
    (inv/invoke! eng :repo_policy (str (:id row)) :restate
                 {:patch true
                  :check {:command "cd workqueue10 && clojure -M:check"}}
                 {:principal person
                  :if-match (inv/etag :repo_policy (:id row)
                                      (:version current))})
    (let [after (:data (policy-row eng (:id row)))]
      (is (= {:command "cd workqueue10 && clojure -M:check"} (:check after))
          "the patch writes what it names")
      (is (= 4 (:groom_floor after))
          "a patch that does not name the floor leaves it as it stood")
      (is (= 7200 (:groom_floor_settle_seconds after))
          "and its settle the same"))))

;; ── a restate is whole (ticket 606a6209) ────────────────────────────────

(def ^:private a-check {:command "cd workqueue10 && clojure -M:check"})
(def ^:private a-test-block {:workflow "tests.yml" :input "only"})

(defn- restate-whole!
  "A person restates the policy whole: the fields a-policy! states and
  no optional block, with the row's own etag."
  [eng row]
  (let [current (policy-row eng (:id row))]
    (inv/invoke! eng :repo_policy (str (:id row)) :restate
                 (select-keys (:data current)
                              [:repository :branch_pattern :base
                               :max_lines :opens_pr :auto_merge
                               :rounds_per_change :formatter
                               :deny :orientation])
                 {:principal person
                  :if-match (inv/etag :repo_policy (:id row)
                                      (:version current))})))

(deftest a-whole-restate-that-omits-the-check-clears-it
  (let [st (state)
        eng (fresh-engine st)
        row (a-policy! eng {:check a-check :test a-test-block})]
    (is (= a-check (:check (:data (policy-row eng (:id row)))))
        "the policy is born with a check")
    (restate-whole! eng row)
    (let [after (:data (policy-row eng (:id row)))]
      (is (not (contains? after :check))
          "a whole restate that does not name the check leaves none")
      (is (not (contains? after :test))
          "and the test block the same")
      (is (= a-repository (:repository after))
          "what the restate names stands"))))

(deftest a-patch-restate-that-names-the-floor-keeps-the-check-and-the-test
  (let [st (state)
        eng (fresh-engine st)
        row (a-policy! eng {:check a-check :test a-test-block})
        current (policy-row eng (:id row))]
    (inv/invoke! eng :repo_policy (str (:id row)) :restate
                 {:patch true :groom_floor 4}
                 {:principal person
                  :if-match (inv/etag :repo_policy (:id row)
                                      (:version current))})
    (let [after (:data (policy-row eng (:id row)))]
      (is (= 4 (:groom_floor after))
          "the patch writes what it names")
      (is (= a-check (:check after))
          "a patch that does not name the check keeps it")
      (is (= a-test-block (:test after))
          "and the test block the same"))))

(deftest a-whole-restate-still-enrols-with-the-rig
  (let [st (state)
        eng (fresh-engine st)
        row (a-policy! eng {:check a-check})
        sent (fn [n] (:arguments (nth (calls-of st "bench__enroll") n)))]
    (restate-whole! eng row)
    (is (= 2 (count (calls-of st "bench__enroll")))
        "the create told the rig, and the restate tells it again")
    (is (= a-check (:check (sent 0)))
        "the create carried the check")
    (is (= (dissoc (sent 0) :check) (sent 1))
        "the restate carries the same sentence without the check it
         cleared, so the rig drops its entry")
    (let [stored (policy-row eng (:id row))]
      (is (some? (get-in stored [:data :enrolled_at]))
          "the engine's own field outlives a whole restate")
      (is (nil? (get-in stored [:data :note]))
          "with nothing to explain"))))

(deftest a-select-pattern-keeps-to-what-the-python-rig-compiles
  ;; ticket 3052cdf2: the rig compiles select_pattern with Python's re
  (let [st (state)
        eng (fresh-engine st)
        row (a-policy! eng {:test {:workflow "tests.yml" :input "only"}})
        restate (fn [pattern]
                  (let [current (policy-row eng (:id row))]
                    (try (inv/invoke! eng :repo_policy (str (:id row)) :restate
                                      (assoc (select-keys (:data current)
                                                          [:repository :branch_pattern :base
                                                           :max_lines :opens_pr :auto_merge
                                                           :rounds_per_change :formatter
                                                           :deny :orientation])
                                             :test {:workflow "tests.yml" :input "only"
                                                    :select_pattern pattern})
                                      {:principal person
                                       :if-match (inv/etag :repo_policy (:id row)
                                                           (:version current))})
                         nil
                         (catch clojure.lang.ExceptionInfo e (ex-data e)))))]
    (is (nil? (restate "^[A-Za-z_]\\w*(?:\\.[A-Za-z_]\\w*)+$"))
        "the waymark-bench pattern is in the common subset")
    ;; ticket d92a9bf4: the rig runs Python 3.11, which compiles both
    (doseq [pattern ["^a++$" "^(?>ab)$"]]
      (is (nil? (restate pattern))
          (str pattern " is in Python 3.11's re")))
    (doseq [[pattern named] [["^\\p{L}+$" "Unicode property class"]
                             ["^a+\\z" "end-of-input anchor"]]]
      (let [refusal (restate pattern)]
        (is (= :the-test-selection-pattern-compiles
               (some-> (:guard refusal) name keyword))
            (pr-str refusal))
        (is (str/includes? (pr-str refusal) named)
            (str "the refusal names the construct: " (pr-str refusal)))))
    (is (str/includes? (pr-str (:schema (get (inv/resources eng) :repo_policy)))
                       "Python 3.11 re")
        "the help names the rig's dialect")))

;; ── the house's merge (ticket 4dfb00f6) ─────────────────────────────────

(def ^:private house-policy
  {:merge_by "house" :required_checks ["gate"] :merge_method "squash"})

(deftest a-policy-that-merges-by-the-house-tells-the-rig-to-arm-nothing
  (let [st (state)
        eng (fresh-engine st)
        _ (a-policy! eng house-policy)
        land (:land (:arguments (first (calls-of st "bench__enroll"))))]
    (is (= {:auto_merge true :merge_by "house"} (:pull_request land))
        "the rig reads merge_by and arms no GitHub auto-merge: the
         engine merges this repository's green changes itself")))

(deftest the-house-never-merges-what-nothing-tested
  (let [eng (fresh-engine (state))]
    (is (thrown? clojure.lang.ExceptionInfo
                 (a-policy! eng {:merge_by "house" :required_checks []}))
        "a house merge with no required check is refused at the create")
    (is (thrown? clojure.lang.ExceptionInfo
                 (a-policy! eng {:merge_by "house"}))
        "…and so is one that names no list at all")))

(defn- submitted-world
  "A world whose one change the seat has submitted: state submitted,
  number 31, head a-commit."
  [policy-extra]
  (let [w (world policy-extra {})]
    (submit! w {:why "Fix the fixture's table list."})
    (is (= "submitted" (name (:state (change-row w)))))
    w))

(deftest a-green-change-in-a-house-merged-repository-gets-one-merge-call
  (let [w (submitted-world house-policy)
        st (:state w)]
    (answer! st "bench__merge" {:state "merged"})
    (is (= 1 (bench/merge-green! (:eng w))))
    (let [calls (calls-of st "bench__merge")]
      (is (= 1 (count calls)) "one attempt for the change in one pass")
      (is (= {:repo a-repository :number 31 :head_sha a-commit
              :required_checks ["gate"] :merge_method "squash"}
             (:arguments (first calls)))
          "the pull request, the head it may merge, and the policy's
           own checks and method — never a model's"))))

(deftest a-github-merged-repository-gets-no-merge-call
  (let [w (submitted-world {})]
    (is (= 0 (bench/merge-green! (:eng w))))
    (is (empty? (calls-of (:state w) "bench__merge"))
        "GitHub's own auto-merge does this repository's merging")))

(deftest a-refused-head-is-not-asked-again
  (let [w (submitted-world house-policy)
        st (:state w)]
    (answer! st "bench__merge" {:refused "not_mergeable"
                                :reason "GitHub says it cannot merge"})
    (bench/merge-green! (:eng w))
    (bench/merge-green! (:eng w))
    (is (= 1 (count (calls-of st "bench__merge")))
        "the rig refused this head once, and the pass remembers it")))

(def ^:private a-conflict-path "factory10/src/factory10/bench.clj")

(deftest a-not-mergeable-refusal-fails-the-change-with-its-paths
  ;; ticket 3e8a33f2: the conflict walks the change's own `fail`, with
  ;; the paths the rig names, and writes no `mergeable`
  (let [w (submitted-world house-policy)
        st (:state w)]
    (answer! st "bench__merge" {:refused "not_mergeable"
                                :reason "GitHub says it cannot merge"})
    (answer! st "bench__conflicts" {:paths [a-conflict-path]})
    (bench/merge-green! (:eng w))
    (let [row (change-row w)]
      (is (= "failing" (name (:state row))))
      (is (= ["merge-conflict"] (get-in row [:data :failing_checks])))
      (is (= [a-conflict-path] (get-in row [:data :conflicts])))
      (is (= "unknown" (get-in row [:data :mergeable]))
          "no mergeable mark: the move says it"))
    (is (= 1 (count (calls-of st "bench__conflicts"))))))

(deftest a-not-mergeable-refusal-on-the-last-round-sticks-the-change
  (let [w (submitted-world (assoc house-policy :rounds_per_change 1))
        st (:state w)]
    (answer! st "bench__merge" {:refused "not_mergeable"
                                :reason "GitHub says it cannot merge"})
    (answer! st "bench__conflicts" {:paths [a-conflict-path]})
    (bench/merge-green! (:eng w))
    (let [row (change-row w)]
      (is (= "stuck" (name (:state row))))
      (is (= ["merge-conflict"] (get-in row [:data :failing_checks])))
      (is (= [a-conflict-path] (get-in row [:data :conflicts]))))))

(deftest a-moved-head-is-not-parked
  ;; ticket a95c3d63: only a refusal a new pass cannot fix parks a head
  (let [w (submitted-world house-policy)
        st (:state w)]
    (answer! st "bench__merge" {:refused "head_moved"
                                :reason "the head is not the one named"})
    (bench/merge-green! (:eng w))
    (bench/merge-green! (:eng w))
    (is (= 2 (count (calls-of st "bench__merge")))
        "a moved head is asked again next pass")))

;; ── a branch behind its base (ticket a95c3d63) ──────────────────────────────

(defn- pull-request-says!
  "The pull request's own subscription, writing what GitHub says about
  it now onto its change: the head and the merge word through
  `refresh_head`, every other fact through `follow_facts`."
  [eng change-id input]
  (let [hand {:principal (assoc mirror/source-principal :subscription "pull_request")}
        head (select-keys input [:head_sha :mergeable])
        facts (dissoc input :head_sha :mergeable)]
    (when (seq head)
      (inv/invoke! eng :change (str change-id) :refresh_head head hand))
    (when (seq facts)
      (inv/invoke! eng :change (str change-id) :follow_facts facts hand))))

(def ^:private github-event
  "GitHub's own event, as the integration's hand walks it onto a change."
  (assoc mirror/source-principal :via "integration:github"))

(defn- mirror-says!
  "The pull request, writing what GitHub says about the submitted change now."
  [w input]
  (pull-request-says! (:eng w) (:id (change-row w)) input))

(deftest a-behind-green-change-is-brought-up-to-date-once-per-head
  (let [w (submitted-world house-policy)
        st (:state w)]
    (answer! st "bench__merge" {:state "behind"})
    (answer! st "bench__update_branch" {:state "updated"})
    (bench/merge-green! (:eng w))
    (let [calls (calls-of st "bench__update_branch")]
      (is (= 1 (count calls)))
      (is (= {:repo a-repository :number 31 :head_sha a-commit}
             (:arguments (first calls)))
          "the pull request and the head it may bring forward"))
    (bench/merge-green! (:eng w))
    (is (= 1 (count (calls-of st "bench__update_branch")))
        "no second update at the same head, however busy main is")
    (testing "the new head goes green and a later pass merges it"
      (mirror-says! w {:head_sha "b-commit" :mergeable "clean"})
      (answer! st "bench__merge" {:state "merged"})
      (bench/merge-green! (:eng w))
      (is (= "b-commit"
             (:head_sha (:arguments (last (calls-of st "bench__merge"))))))
      (is (= 1 (count (calls-of st "bench__update_branch")))))))

;; ── a parked head is on the row (ticket 1ed59295) ───────────────────────────

(deftest a-parked-head-survives-a-restart
  (let [w (submitted-world house-policy)
        st (:state w)]
    (answer! st "bench__merge" {:refused "no_required_checks"
                                :reason "the policy names no required check"})
    (bench/merge-green! (:eng w))
    (is (= {:merge_asked_head a-commit
            :merge_refused "the policy names no required check"
            :merge_refused_as "no_required_checks"}
           (select-keys (:data (change-row w))
                        [:merge_asked_head :merge_refused :merge_refused_as]))
        "the park is written on the change row")
    (bench/merge-green! (:eng w))
    (is (= 1 (count (calls-of st "bench__merge")))
        "a fresh `seen`, as after a restart, makes no second call at that head")
    (testing "a new head clears the park, and the next pass asks again"
      (mirror-says! w {:head_sha "b-commit" :mergeable "clean"})
      (answer! st "bench__merge" {:state "waiting"})
      (bench/merge-green! (:eng w))
      (let [calls (calls-of st "bench__merge")]
        (is (= 2 (count calls)))
        (is (= "b-commit" (:head_sha (:arguments (last calls))))))
      (is (nil? (get-in (change-row w) [:data :merge_refused]))
          "the answer at the new head cleared the park"))))

;; ── a head parked as not mergeable (ticket 4df76da5) ────────────────────────

(defn- row-says!
  "Another writer, putting `mergeable` on the submitted change's row at
  the head it has."
  [w mergeable]
  (bench/mark-row! (:eng w) :change (str (:id (change-row w)))
                   {:mergeable mergeable} #{}))

(defn- refusing-its-red
  "Run `f` while the change's `fail` and `stick` refuse, as a door that
  turns the conflict's walk away would."
  [f]
  (let [invoke! inv/invoke!]
    (with-redefs [inv/invoke! (fn [eng kind id door & more]
                                (if (#{:fail :stick} door)
                                  (throw (ex-info "refused" {:door door}))
                                  (apply invoke! eng kind id door more)))]
      (f))))

(deftest a-conflict-that-moved-the-change-leaves-the-line
  (let [w (submitted-world house-policy)
        st (:state w)]
    (answer! st "bench__merge" {:refused "not_mergeable"
                                :reason "GitHub says it cannot merge"})
    (bench/merge-green! (:eng w))
    (is (= "failing" (name (:state (change-row w)))))
    (is (nil? (get-in (change-row w) [:data :line_why]))
        "a failing change stands in no line")))

(deftest a-refused-conflict-walk-says-conflicted-and-walks-next-pass
  (let [w (submitted-world house-policy)
        st (:state w)]
    (answer! st "bench__merge" {:refused "not_mergeable"
                                :reason "GitHub says it cannot merge"})
    (answer! st "bench__conflicts" {:paths [a-conflict-path]})
    (refusing-its-red #(bench/merge-green! (:eng w)))
    (let [row (change-row w)]
      (is (= "submitted" (name (:state row))) "the walk refused")
      (is (= "conflicted" (get-in row [:data :line_why]))
          "the line says conflicted, not parked"))
    (bench/merge-green! (:eng w))
    (let [row (change-row w)]
      (is (= "failing" (name (:state row))) "the next pass walks it")
      (is (= ["merge-conflict"] (get-in row [:data :failing_checks])))
      (is (= [a-conflict-path] (get-in row [:data :conflicts]))))
    (is (= 1 (count (calls-of st "bench__merge")))
        "the parked head is not offered again")))

(deftest a-red-head-goes-failing-and-wakes-its-seat-once
  (testing "the rig's red on the change's head walks checks_red (ticket c272e9d1)"
    (let [w (submitted-world house-policy)
          st (:state w)]
      (answer! st "bench__merge" {:state "red"})
      (bench/merge-green! (:eng w))
      (let [row (change-row w)]
        (is (= "failing" (name (:state row))))
        (is (seq (get-in row [:data :failing_checks])) "its red checks are named")
        (is (nil? (get-in row [:data :line_why])) "a failing change stands in no line"))
      (bench/merge-green! (:eng w))
      (is (= "failing" (name (:state (change-row w)))))
      (is (= 1 (count (calls-of st "bench__merge")))
          "a failing change is not offered again, so it walks once"))))

(deftest a-red-head-whose-walk-was-missed-moves-on-the-next-beat
  (let [w (submitted-world house-policy)
        st (:state w)
        invoke! inv/invoke!]
    (answer! st "bench__merge" {:state "red"})
    (with-redefs [inv/invoke! (fn [eng kind id door & more]
                                (if (= :checks_red door)
                                  (throw (ex-info "refused" {:door door}))
                                  (apply invoke! eng kind id door more)))]
      (bench/merge-green! (:eng w)))
    (let [row (change-row w)]
      (is (= "submitted" (name (:state row))) "the walk was missed")
      (is (= "red" (get-in row [:data :line_why]))))
    (bench/merge-green! (:eng w))
    (let [row (change-row w)]
      (is (= "failing" (name (:state row))) "the next beat walks it")
      (is (nil? (get-in row [:data :line_why]))))))

(deftest a-parked-conflict-whose-row-turns-clean-is-offered-again
  (let [w (submitted-world house-policy)
        st (:state w)]
    (answer! st "bench__merge" {:refused "not_mergeable"
                                :reason "GitHub says it cannot merge"})
    (refusing-its-red #(bench/merge-green! (:eng w)))
    (is (= 1 (count (calls-of st "bench__merge"))))
    (row-says! w "clean")
    (answer! st "bench__merge" {:state "merged"})
    (bench/merge-green! (:eng w))
    (let [calls (calls-of st "bench__merge")]
      (is (= 2 (count calls))
          "a clean row at the parked head un-parks it, and the rig is asked")
      (is (= a-commit (:head_sha (:arguments (last calls))))
          "the same head, offered once more"))
    (is (= "clean" (get-in (change-row w) [:data :mergeable]))
        "a clean row is not written back to conflicted")))

(deftest a-parked-conflict-whose-row-loses-the-word-sticks-on-the-last-round
  (let [w (submitted-world (assoc house-policy :rounds_per_change 1))
        st (:state w)]
    (answer! st "bench__merge" {:refused "not_mergeable"
                                :reason "GitHub says it cannot merge"})
    (answer! st "bench__conflicts" {:paths [a-conflict-path]})
    (refusing-its-red #(bench/merge-green! (:eng w)))
    (row-says! w "blocked")
    (bench/merge-green! (:eng w))
    (is (= 1 (count (calls-of st "bench__merge")))
        "the head stays parked: the rig already said it conflicts")
    (let [row (change-row w)]
      (is (= "stuck" (name (:state row))))
      (is (= ["merge-conflict"] (get-in row [:data :failing_checks])))
      (is (= [a-conflict-path] (get-in row [:data :conflicts])))
      (is (= "blocked" (get-in row [:data :mergeable]))
          "no conflicted mark is written back"))))

(defn- the-policy
  "The one policy row of a world, as stored."
  [{:keys [eng]}]
  (first (store/with-tx (:storage eng)
           (fn [tx] (store/query-rows (:storage eng) tx :repo_policy
                                      {:repository a-repository}
                                      {:limit 1})))))

(deftest the-merge-line-is-written-on-the-rows
  ;; ticket b85aded5
  (let [w (submitted-world house-policy)
        st (:state w)
        id (str (:id (change-row w)))]
    (answer! st "bench__merge" {:state "behind"})
    (answer! st "bench__update_branch" {:state "updated"})
    (bench/merge-green! (:eng w))
    (is (= {:line_front id :line_front_pr 31
            :line_front_waiting "update" :line_waiting 0}
           (select-keys (:data (the-policy w))
                        [:line_front :line_front_pr :line_front_waiting
                         :line_waiting]))
        "the policy names the front and how many wait")
    (is (some? (get-in (the-policy w) [:data :line_at])))
    (is (= {:line_place 1 :line_why "front"}
           (select-keys (:data (change-row w)) [:line_place :line_why])))
    (is (= "submitted" (name (:state (change-row w))))
        "a place in the line moves no state")
    (testing "a draft steps out, and the empty line is cleared"
      (mirror-says! w {:draft true})
      (bench/merge-green! (:eng w))
      (is (= "draft" (get-in (change-row w) [:data :line_why])))
      (is (nil? (get-in (change-row w) [:data :line_place])))
      (is (nil? (get-in (the-policy w) [:data :line_front])))
      (is (nil? (get-in (the-policy w) [:data :line_at]))))))

(deftest a-woken-pass-for-one-repository-leaves-the-others-alone
  ;; ticket 26a8d561
  (let [w (submitted-world house-policy)
        st (:state w)
        elsewhere "ckopsa/elsewhere"
        line-of (fn [] [(select-keys (:data (the-policy w))
                                     [:line_front :line_front_pr :line_front_waiting
                                      :line_waiting :line_at])
                        (select-keys (:data (change-row w))
                                     [:line_place :line_why])])]
    (a-policy! (:eng w) (assoc house-policy :repository elsewhere))
    (answer! st "bench__merge" {:state "behind"})
    (answer! st "bench__update_branch" {:state "updated"})
    (bench/merge-green! (:eng w))
    (let [merges (count (calls-of st "bench__merge"))
          before (line-of)]
      (is (= "front" (get-in before [1 :line_why])))
      (is (= 0 (bench/merge-green! (:eng w) #{elsewhere})))
      (is (= merges (count (calls-of st "bench__merge")))
          "a pass woken for another repository makes no merge call here")
      (is (= before (line-of))
          "and this repository's line marks stay as they were")
      (testing "a pass woken for this repository works it"
        (bench/merge-green! (:eng w) #{a-repository})
        (is (= (inc merges) (count (calls-of st "bench__merge"))))))))

(deftest a-merge-refused-as-out-of-date-is-brought-up-to-date
  (let [w (submitted-world house-policy)
        st (:state w)]
    (answer! st "bench__merge"
             {:refused "merge_refused"
              :reason "Required status check \"gate\" is expected."})
    (answer! st "bench__update_branch" {:state "updated"})
    (bench/merge-green! (:eng w))
    (is (= 1 (count (calls-of st "bench__update_branch"))))))

(deftest a-draft-or-conflicted-behind-change-is-not-updated
  (testing "a conflicted branch is left to the failing path"
    (let [w (submitted-world house-policy)
          st (:state w)]
      (mirror-says! w {:mergeable "conflicted"})
      (answer! st "bench__merge" {:state "behind"})
      (bench/merge-green! (:eng w))
      (is (empty? (calls-of st "bench__update_branch")))))
  (testing "a draft is not brought forward"
    (let [w (submitted-world house-policy)
          st (:state w)]
      (mirror-says! w {:draft true})
      (answer! st "bench__merge" {:state "behind"})
      (bench/merge-green! (:eng w))
      (is (empty? (calls-of st "bench__update_branch")))))
  (testing "a draft the rig refuses is parked and never updated"
    (let [w (submitted-world house-policy)
          st (:state w)]
      (answer! st "bench__merge" {:refused "draft"})
      (bench/merge-green! (:eng w))
      (bench/merge-green! (:eng w))
      (is (= 1 (count (calls-of st "bench__merge"))))
      (is (empty? (calls-of st "bench__update_branch"))))))

(deftest an-update-branch-the-rig-lacks-is-asked-again
  (let [w (submitted-world house-policy)
        st (:state w)]
    (answer! st "bench__merge" {:state "behind"})
    ;; no answer scripted: the fake rig says unknown_tool
    (bench/merge-green! (:eng w))
    (bench/merge-green! (:eng w))
    (is (= 2 (count (calls-of st "bench__update_branch")))
        "a missing power is not remembered, so the next pass asks again")))

(deftest a-waiting-change-and-a-missing-power-are-asked-again
  (let [w (submitted-world house-policy)
        st (:state w)]
    (testing "the rig has no merge yet: the pass logs it and retries"
      (bench/merge-green! (:eng w))
      (bench/merge-green! (:eng w))
      (is (= 2 (count (calls-of st "bench__merge")))))
    (testing "the checks are still running: asked again next pass"
      (answer! st "bench__merge" {:state "waiting"})
      (bench/merge-green! (:eng w))
      (is (= 3 (count (calls-of st "bench__merge")))))))

(deftest a-seat-submits-again-from-failing
  ;; ticket d1742908: the forge pass moves a red change to `failing`,
  ;; and the seat's next round is how it leaves
  (let [w (submitted-world {})
        id (str (:id (change-row w)))]
    (inv/invoke! (:eng w) :change id :fail {:failing_checks ["gate"]}
                 {:principal mirror/source-principal})
    (is (= "failing" (name (:state (change-row w)))))
    (is (= ["gate"] (get-in (change-row w) [:data :failing_checks])))
    (let [r (submit! w {:why "Fix what the gate said."})
          row (change-row w)]
      (is (false? (:isError r)) (text-of r))
      (is (= "submitted" (name (:state row)))
          "a submit from failing is the next round, and it lands")
      (is (= 2 (get-in row [:data :rounds])))
      (is (nil? (get-in row [:data :failing_checks]))
          "the names of the last red are not the new head's"))))

(deftest a-seat-submits-again-after-a-failed-landing
  ;; ticket 92871afb: a push the rig could not land moves the change
  ;; to `failing` with the step's output, and the next submit is a
  ;; landing of its own
  (let [w (submitted-world {})
        id (str (:id (change-row w)))]
    (inv/invoke! (:eng w) :change id :fail
                 {:failing_checks ["landing:push"]
                  :landing_error "! [remote rejected] without `workflow` scope"}
                 {:principal mirror/source-principal})
    (is (= "failing" (name (:state (change-row w)))))
    (is (= "! [remote rejected] without `workflow` scope"
           (get-in (change-row w) [:data :landing_error]))
        "the step's output rides on the row for the seat to read")
    (let [r (submit! w {:why "Drop the workflow edit the token cannot push."})
          row (change-row w)]
      (is (false? (:isError r)) (text-of r))
      (is (= "submitted" (name (:state row))))
      (is (nil? (get-in row [:data :failing_checks])))
      (is (nil? (get-in row [:data :landing_error]))
          "the last landing's error is not the new round's"))))

;; ── the change reads its own landing (ticket 21ed7de6) ──────────────

(defn- last-move
  "The change's newest transition, as the log consumer hears it."
  [{:keys [eng change]}]
  (let [st (:storage eng)]
    (first (store/with-tx st
             (fn [tx] (store/transitions st tx {:kind :change :resource-id (:id change)}
                                         {:newest-first true :limit 1}))))))

(defn- landing-reads
  "The scheduled_action rows that read this change's landing."
  [{:keys [eng change]}]
  (let [st (:storage eng)
        rd (get (inv/resources eng) :scheduled_action)]
    (filterv #(and (= "landing_read" (str (get-in % [:data :target :action])))
                   (= (str (:id change)) (str (get-in % [:data :target :id]))))
             (mapv #(inv/decode-row rd %)
                   (store/with-tx st
                     (fn [tx] (store/query-rows st tx :scheduled_action {} {:all true})))))))

(defn- due-read [w]
  (first (filter #(= "scheduled" (name (:state %))) (landing-reads w))))

(defn- run-read!
  "Claim the read and run it, as the clock will: the ending's name."
  [eng row]
  (when (scheduled/start! eng (:id row))
    (some-> (scheduled/run! eng (:id row)) name)))

(deftest a-submit-that-landed-but-timed-out-is-recorded-on-retry
  ;; ticket 55dacf17: the bench committed, pushed and opened the round,
  ;; but the submit call failed, so the row stayed `open`. The retry on
  ;; the clean worktree records that round once and asks the rig nothing.
  (let [w (world)
        eng (:eng w)
        _ (answer! (:state w) "bench__submit"
                   {:refused "timeout" :detail "The bench did not answer"})
        first-try (submit! w {:why "Fix the fixture's table list."})
        _ (answer! (:state w) "bench__status"
                   {:repo a-repository :branch "waymark/one" :head a-commit
                    :base "main" :base_head a-head :dirty 0 :paths []
                    :ahead 1 :behind 0
                    :landing {:state "landed" :head a-commit}})
        r (submit! w {:why "Fix the fixture's table list."})
        row (change-row w)]
    (is (true? (:isError first-try)) "the first submit was refused")
    (is (false? (:isError r)) (text-of r))
    (is (= 1 (count (calls-of (:state w) "bench__submit")))
        "the landed round is not asked of the rig again")
    (is (= "submitted" (name (:state row))))
    (is (= 1 (get-in row [:data :rounds])) "the round counts once")
    (is (= a-commit (get-in row [:data :head_sha]))
        "the head is the landing's")
    (is (= "submit" (some-> (:action (last-move w)) name)))
    (bench/landing-read-wake! eng (last-move w))
    (is (= 1 (count (landing-reads w))) "its landing read is scheduled")))

(def ^:private a-failed-landing
  {:state "failed" :failed_step "push"
   :steps [{:name "push" :state "failed"
            :output "! [remote rejected] without `workflow` scope"}]})

(deftest the-engine-schedules-a-change-door-as-itself
  ;; step 0: the engine's own system hand schedules a change door, and
  ;; the run needs no member row
  (let [w (submitted-world {})
        eng (:eng w)
        row (bench/schedule-landing-read! eng (:id (:change w)) 1 ((:now-fn eng)))]
    (is (= "factory10-landing" (get-in row [:data :scheduler])))
    (is (= "done" (run-read! eng row)))
    (is (= "landing_read" (some-> (:action (last-move w)) name)))
    (is (= "system" (some-> (get-in (last-move w) [:actor :type]) name))
        "the door ran by the engine's own hand")))

(deftest a-failed-landing-walks-the-change-to-failing
  (let [w (submitted-world {})
        eng (:eng w)]
    (answer! (:state w) "bench__feedback" {:landing a-failed-landing})
    (bench/landing-read-wake! eng (last-move w))
    (is (= 1 (count (landing-reads w))) "the submit scheduled one read")
    (is (= "done" (run-read! eng (due-read w))))
    (let [row (change-row w)]
      (is (= "failing" (name (:state row))))
      (is (= ["landing:push"] (get-in row [:data :failing_checks])))
      (is (= "! [remote rejected] without `workflow` scope"
             (get-in row [:data :landing_error]))))))

(deftest a-failed-landing-on-the-last-round-is-stuck
  (let [w (submitted-world {:rounds_per_change 1})
        eng (:eng w)]
    (answer! (:state w) "bench__feedback" {:landing a-failed-landing})
    (bench/landing-read-wake! eng (last-move w))
    (is (= "done" (run-read! eng (due-read w))))
    (let [row (change-row w)]
      (is (= "stuck" (name (:state row))))
      (is (= ["landing:push"] (get-in row [:data :failing_checks]))))))

(deftest a-running-landing-reads-again-six-times-at-most
  (let [w (submitted-world {})
        eng (:eng w)]
    (answer! (:state w) "bench__feedback" {:landing {:state "running"}})
    (bench/landing-read-wake! eng (last-move w))
    (dotimes [_ 6]
      (is (= "done" (some->> (due-read w) (run-read! eng))))
      (is (some? (get-in (change-row w) [:data :landing_read_at])))
      (bench/landing-read-wake! eng (last-move w)))
    (is (= 6 (count (landing-reads w))))
    (is (nil? (due-read w)) "the sixth read schedules no seventh")
    (is (= "submitted" (name (:state (change-row w)))))))

(deftest a-landing-that-landed-recovers-a-change-failing-on-it
  (let [w (submitted-world {})
        eng (:eng w)
        id (str (:id (change-row w)))]
    (inv/invoke! eng :change id :fail
                 {:failing_checks ["landing:push"] :landing_error "rejected"}
                 {:principal mirror/source-principal})
    (answer! (:state w) "bench__feedback" {:landing {:state "succeeded"}})
    (is (= "done" (run-read! eng (bench/schedule-landing-read! eng id 1 ((:now-fn eng))))))
    (let [row (change-row w)]
      (is (= "submitted" (name (:state row))))
      (is (nil? (get-in row [:data :failing_checks])))
      (is (nil? (get-in row [:data :landing_error]))))))

(deftest a-move-into-failing-on-its-landing-schedules-a-read-to-recover-it
  ;; ticket 006c5c4e: the forge pass's red on the landing alone, or a
  ;; read's own, gets a read of its own, without J6's
  (let [w (submitted-world {})
        eng (:eng w)
        id (str (:id (change-row w)))]
    (inv/invoke! eng :change id :fail
                 {:failing_checks ["landing:push"] :landing_error "rejected"}
                 {:principal mirror/source-principal})
    (bench/landing-read-wake! eng (last-move w))
    (is (= 1 (count (landing-reads w))) "the move into failing scheduled one read")
    (answer! (:state w) "bench__feedback" {:landing {:state "succeeded"}})
    (is (= "done" (run-read! eng (due-read w))))
    (is (= "submitted" (name (:state (change-row w)))))))

(deftest a-landing-read-that-finds-red-schedules-a-read-to-recover-it
  (let [w (submitted-world {})
        eng (:eng w)]
    (answer! (:state w) "bench__feedback" {:landing a-failed-landing})
    (bench/landing-read-wake! eng (last-move w))
    (is (= "done" (run-read! eng (due-read w))))
    (is (= "failing" (name (:state (change-row w)))))
    (bench/landing-read-wake! eng (last-move w))
    (is (some? (due-read w)) "the red read scheduled one more")))

(deftest a-move-into-failing-on-other-checks-schedules-no-read
  (let [w (submitted-world {})
        eng (:eng w)
        id (str (:id (change-row w)))]
    (inv/invoke! eng :change id :fail {:failing_checks ["landing:push" "gate"]}
                 {:principal mirror/source-principal})
    (bench/landing-read-wake! eng (last-move w))
    (is (empty? (landing-reads w)))))

(deftest a-change-that-moved-before-its-read-is-skipped
  (let [w (submitted-world {})
        eng (:eng w)
        id (str (:id (change-row w)))]
    (answer! (:state w) "bench__feedback" {:landing a-failed-landing})
    (bench/landing-read-wake! eng (last-move w))
    (inv/invoke! eng :change id :fail {:failing_checks ["gate"]}
                 {:principal mirror/source-principal})
    (is (= "skipped" (run-read! eng (due-read w))))
    (is (= ["gate"] (get-in (change-row w) [:data :failing_checks])))))

;; ── the landing's reading (ticket 92871afb) ─────────────────────────
;;
;; Moved from github_source_test when J6 stopped reading the landing
;; (J6 D1): `landing_read` is its one reader now.

(def ^:private landing-rejected-push
  (str "To github.com:ckopsa/waymark-doors.git\n"
       " ! [remote rejected] waymark/1bae3a0a -> waymark/1bae3a0a "
       "(refusing to allow a Personal Access Token to create or update "
       "workflow `.github/workflows/test.yml` without `workflow` scope)\n"
       "error: failed to push some refs"))

(deftest the-landing-verdict-names-the-failed-step
  (is (= {:verdict :red :names ["landing:push"] :error landing-rejected-push}
         (bench/landing-verdict
          {:state "failed"
           :steps [{:name "commit" :state "done"
                    :output "[waymark/one 1bae3a0] Fix"}
                   {:name "push" :state "failed"
                    :output landing-rejected-push}]})))
  (is (= {:verdict :red :names ["landing:push"]}
         (bench/landing-verdict {:state "failed" :failed_step "push"
                                 :error "rejected"}))
      "a landing that names its failed step and no steps still says which;
       output off the steps is not the rig's shape and is not read")
  (is (= {:verdict :red :names ["landing:unknown"]}
         (bench/landing-verdict {:state "failed"}))
      "a failed landing that names nothing is still red")
  (is (= {:verdict :running} (bench/landing-verdict {:state "running"})))
  (is (nil? (bench/landing-verdict {:state "succeeded"})))
  (is (nil? (bench/landing-verdict nil))))

;; The rig's own `feedback.landing` (ckopsa/waymark-bench
;; bench/landing.py): {state, failed_step, steps: [{name, state,
;; seconds, exit_code, output, commit}]}. A rename on the rig must break
;; these, not read a failed landing as not failed (ticket 92871afb).

(def ^:private rig-commit-step
  {:name "commit" :state "passed" :seconds 0.4 :exit_code 0
   :output "[bench/one 1bae3a0] Fix" :commit "1bae3a0"})

(def ^:private rig-failed-landing
  {:state "failed" :failed_step "push"
   :steps [rig-commit-step
           {:name "push" :state "failed" :seconds 1.2 :exit_code 1
            :output landing-rejected-push :commit nil}]})

(def ^:private rig-running-landing
  {:state "running" :failed_step nil
   :steps [rig-commit-step
           {:name "push" :state "running" :seconds nil :exit_code nil
            :output nil :commit nil}]})

(def ^:private rig-passed-landing
  {:state "passed" :failed_step nil
   :steps [rig-commit-step
           {:name "push" :state "passed" :seconds 1.1 :exit_code 0
            :output "To github.com:ckopsa/waymark.git" :commit "1bae3a0"}]})

(deftest the-landing-verdict-reads-the-rigs-shape
  (is (= {:verdict :red :names ["landing:push"] :error landing-rejected-push}
         (bench/landing-verdict rig-failed-landing))
      "the failed step's name and output ride the red name")
  (is (= {:verdict :red :names ["landing:push"] :error landing-rejected-push}
         (bench/landing-verdict (dissoc rig-failed-landing :failed_step)))
      "without failed_step, the first step whose state failed is the one")
  (is (= {:verdict :running} (bench/landing-verdict rig-running-landing)))
  (is (nil? (bench/landing-verdict rig-passed-landing)))
  (is (nil? (bench/landing-verdict {:status "failed"}))
      "`status` is not the rig's key: only `state` is read")
  (is (= {:verdict :red :names ["landing:unknown"]}
         (bench/landing-verdict
          {:state "failed"
           :steps [{:step "push" :state "failed" :error "rejected"}]}))
      "a step's name and output are read from `name` and `output` only"))

(deftest a-seat-submits-again-after-a-train-red
  ;; ticket 6566d32f: a merge train's red names the head it judged, and
  ;; the next submit is a new head
  (let [w (submitted-world {})
        id (str (:id (change-row w)))
        head (str (get-in (change-row w) [:data :head_sha]))]
    (inv/invoke! (:eng w) :change id :fail
                 {:failing_checks ["merge-train"]
                  :train_red_head head
                  :train_red "the train's test10 went red"}
                 {:principal mirror/source-principal})
    (is (= "failing" (name (:state (change-row w)))))
    (is (= head (get-in (change-row w) [:data :train_red_head])))
    (let [r (submit! w {:why "Fix what the train said."})
          row (change-row w)]
      (is (false? (:isError r)) (text-of r))
      (is (= "submitted" (name (:state row))))
      (is (nil? (get-in row [:data :train_red_head])))
      (is (nil? (get-in row [:data :train_red]))
          "the train judged the old head, not the new round's"))))

(deftest a-recover-at-the-head-a-train-proved-red-is-refused
  ;; ticket 0fac9efc: the pull request's green on the head a merge train
  ;; found red does not clear the train's red, as the forge pass's own
  ;; reading does not
  (let [w (submitted-world {})
        id (str (:id (change-row w)))
        head (str (get-in (change-row w) [:data :head_sha]))]
    (inv/invoke! (:eng w) :change id :fail
                 {:failing_checks ["merge-train"]
                  :train_red_head head
                  :train_red "the train's test10 went red"}
                 {:principal mirror/source-principal})
    (is (thrown? Exception
                 (inv/invoke! (:eng w) :change id :recover {:head_sha head}
                              {:principal mirror/source-principal})))
    (let [row (change-row w)]
      (is (= "failing" (name (:state row))))
      (is (= head (get-in row [:data :train_red_head])))
      (is (= ["merge-train"] (get-in row [:data :failing_checks]))))))

(deftest green-checks-do-not-recover-a-conflict-the-rig-holds-at-its-head
  ;; ticket 449fcdff: the rig's `conflicted` is lifted by a new head or a
  ;; `clean` read, never by a green walk at the same head
  (let [w (submitted-world {})
        eng (:eng w)
        id (str (:id (change-row w)))
        head (str (get-in (change-row w) [:data :head_sha]))
        recover! #(inv/invoke! eng :change id :recover %
                               {:principal mirror/source-principal})
        conflicted! (fn []
                      (inv/invoke! eng :change id :fail
                                   {:failing_checks ["merge-conflict"]}
                                   {:principal mirror/source-principal})
                      (bench/mark-row! eng :change id {:mergeable "conflicted"} #{}))]
    (conflicted!)
    (testing "a green walk at the same head, or naming none, is refused"
      (is (thrown? Exception (recover! {:head_sha head})))
      (is (thrown? Exception (recover! {})))
      (let [row (change-row w)]
        (is (= "failing" (name (:state row))))
        (is (= "conflicted" (get-in row [:data :mergeable])))))
    (testing "a clean read of that head lets the green recover it"
      (bench/mark-row! eng :change id {:mergeable "clean"} #{})
      (recover! {:head_sha head})
      (is (= "submitted" (name (:state (change-row w))))))
    (testing "a new head lets the green recover it"
      (conflicted!)
      (is (thrown? Exception (recover! {:head_sha head})))
      (let [new-head (apply str (repeat 40 "c"))]
        (bench/mark-row! eng :change id {:head_sha new-head :mergeable "unknown"} #{})
        (recover! {:head_sha new-head})
        (is (= "submitted" (name (:state (change-row w)))))))))

;; ── the person's merge (ticket 4d59b22d) ───────────────────────────────

;; a required check is named, because a repository that names none is
;; asked nothing (ticket 60962bcf): the rig would refuse the merge
(def ^:private person-policy {:auto_merge false :required_checks ["gate"]})

(def ^:private approver
  (t/principal {:id "colton" :display "Colton Kopsa" :roles #{"approver"}}))

(def ^:private t0 (Instant/parse "2026-09-27T12:00:00Z"))

(defn- minutes-after [m] (.plusSeconds ^Instant t0 (long (* 60 m))))

(defn- observe!
  "The mirror, writing what GitHub says about the submitted pull
  request now."
  [{:keys [eng change]} input]
  (pull-request-says! eng (:id change) input))

(defn- clean-world
  "A submitted change GitHub calls clean: its checks green, no conflict."
  [policy-extra]
  (let [w (submitted-world policy-extra)]
    (observe! w {:mergeable "clean"})
    w))

(defn- arg [m k] (str (or (get m k) (get m (name k)))))

(defn- ask-pass!
  "One ask pass at `now`, the engine's clock reading `now` (ticket
  5530cfdf): the pass starts and clears the waits and schedules each
  waiting head's ask, and every scheduled ask due by `now` runs, as the
  clock would run it. → how many merge asks that raised."
  [eng ^Instant now]
  (let [e (assoc eng :now-fn (constantly now))
        before (count (bench/merge-asks e))]
    (bench/ask-for-merges! e now)
    (doseq [run (apply concat (vals (bench/merge-ask-runs e)))
            :when (not (.isAfter ^Instant (waymark10.time/instant-of
                                           (get-in run [:data :run_at]))
                                 now))]
      (when (scheduled/start! e (:id run))
        (scheduled/run! e (:id run))))
    (- (count (bench/merge-asks e)) before)))

(deftest a-green-clean-change-waiting-on-a-person-asks-once-after-the-wait
  (let [{:keys [eng state]} (clean-world person-policy)]
    (is (= 0 (ask-pass! eng t0))
        "the first pass that sees it clean starts the clock")
    (is (= 0 (ask-pass! eng (minutes-after 59)))
        "nothing is asked before the wait")
    (is (= 1 (ask-pass! eng (minutes-after 61))))
    (is (= 0 (ask-pass! eng (minutes-after 120)))
        "one ask, not one each pass")
    (is (= 0 (bench/merge-green! eng))
        "the house pass merges nothing in a repository a person merges")
    (let [[ask :as asks] (bench/merge-asks eng)
          why (str (get-in ask [:data :why]))]
      (is (= 1 (count asks)))
      (is (= :held (:state ask)))
      (is (= "bench__merge" (get-in ask [:data :tool])))
      (is (str/includes? why "https://github.com/ckopsa/waymark/pull/31") why)
      (is (str/includes? why "6.3 The bench") why)
      (is (str/includes? why "has waited 1h") why)
      (testing "the person's Allow merges it exactly as the house would"
        (answer! state "bench__merge" {:state "merged"})
        (let [out (inv/invoke! eng :held_call (str (:id ask)) :allow {}
                               {:principal approver})]
          (held/after-allow! eng (get (inv/resources eng) :held_call)
                             :allow out))
        (let [calls (calls-of state "bench__merge")
              args (:arguments (first calls))]
          (is (= 1 (count calls)))
          (is (= a-repository (arg args :repo)))
          (is (= "31" (arg args :number)))
          (is (= a-commit (arg args :head_sha))
              "the head that was green when the house asked, and no other"))
        (is (= :done (:state (first (bench/merge-asks eng)))))
        (is (= 0 (ask-pass! eng (minutes-after 300)))
            "an answered ask is not raised again for its head")))))

;; ticket 4180a699: an Allow the rig answers `waiting` keeps the yes
(defn- allowed-waiting-world
  []
  (let [{:keys [eng state] :as w} (clean-world person-policy)]
    (ask-pass! eng t0)
    (is (= 1 (ask-pass! eng (minutes-after 61))))
    (answer! state "bench__merge" {:state "waiting" :waits_on "checks"})
    (let [out (inv/invoke! eng :held_call (str (:id (first (bench/merge-asks eng))))
                           :allow {} {:principal approver})]
      (held/after-allow! eng (get (inv/resources eng) :held_call) :allow out))
    w))

(deftest an-allowed-merge-answered-waiting-keeps-the-yes
  (let [{:keys [eng state]} (allowed-waiting-world)]
    (is (= :allowed_waiting (:state (first (bench/merge-asks eng))))
        "a merge that only waits is not done")
    (testing "the next green pass on the same head merges it with no new ask"
      (answer! state "bench__merge" {:state "merged"})
      (is (= 0 (ask-pass! eng (minutes-after 120))))
      (let [asks (bench/merge-asks eng)]
        (is (= 1 (count asks)))
        (is (= :done (:state (first asks)))))
      (is (= 2 (count (calls-of state "bench__merge")))))))

(deftest a-head-move-expires-a-waiting-merge-yes
  (let [{:keys [eng state] :as w} (allowed-waiting-world)]
    (answer! state "bench__merge" {:state "merged"})
    (observe! w {:head_sha a-head :mergeable "clean"})
    (is (= 0 (ask-pass! eng (minutes-after 120))))
    (is (= :expired (:state (first (bench/merge-asks eng)))))
    (is (= 1 (count (calls-of state "bench__merge")))
        "the moved head is not merged under the old yes")))

;; ticket abd12627: a yes carries over to a head the house brought up to
;; date from base, when the pull request's own diff is unchanged
(defn- moved-head-world
  "A waiting merge yes whose change's head then moved to `a-head`, with
  the rig's compare_heads scripted to answer `compared`."
  [compared]
  (let [{:keys [state] :as w} (allowed-waiting-world)]
    (answer! state "bench__compare_heads" compared)
    (answer! state "bench__merge" {:state "merged"})
    (observe! w {:head_sha a-head :mergeable "clean"})
    w))

(deftest a-base-update-with-the-same-own-diff-carries-the-yes
  (let [{:keys [eng state]}
        (moved-head-world {:parents [a-commit "b"] :merged_with_base true
                           :same_own_diff true :carries true})]
    (is (= 0 (ask-pass! eng (minutes-after 120))))
    (let [[ask :as asks] (bench/merge-asks eng)]
      (is (= 1 (count asks)))
      (is (= :allowed_waiting (:state ask)) "the yes is kept")
      (is (= a-head (arg (get-in ask [:data :input]) :head_sha)))
      (is (= a-head (arg (get-in ask [:data :forward]) :head_sha))))
    (let [args (:arguments (first (calls-of state "bench__compare_heads")))]
      (is (= a-repository (arg args :repo)))
      (is (= a-commit (arg args :approved)))
      (is (= a-head (arg args :head))))
    (testing "the next pass merges the new head with no new ask"
      (is (= 0 (ask-pass! eng (minutes-after 125))))
      (let [asks (bench/merge-asks eng)]
        (is (= 1 (count asks)))
        (is (= :done (:state (first asks)))))
      (is (= 2 (count (calls-of state "bench__merge"))))
      (is (= a-head (arg (:arguments (last (calls-of state "bench__merge")))
                         :head_sha))))))

;; ticket e99ac1f5: the carry is a logged move on the held call
(defn- carries-of
  "The `carry` entries the transition log holds for one held call."
  [eng id]
  (filterv #(= "carry" (name (:action %)))
           (store/with-tx (:storage eng)
             (fn [tx] (store/transitions (:storage eng) tx
                                         {:kind :held_call :resource-id (str id)}
                                         {:limit 20})))))

(def ^:private a-carry
  {:head_sha a-head :from_head a-commit :compared {:carries true}})

(deftest a-carried-yes-is-one-logged-carry-with-both-heads-and-the-compare
  (let [{:keys [eng]}
        (moved-head-world {:parents [a-commit "b"] :merged_with_base true
                           :same_own_diff true :carries true})]
    (is (= 0 (ask-pass! eng (minutes-after 120))))
    (let [ask (first (bench/merge-asks eng))
          [carry :as carries] (carries-of eng (:id ask))
          inputs (:inputs carry)
          compared (or (:compared inputs) (get inputs "compared"))]
      (is (= :allowed_waiting (:state ask)))
      (is (= 1 (count carries)))
      (is (= "allowed_waiting" (name (:from-state carry))))
      (is (= "allowed_waiting" (name (:to-state carry))))
      (is (= a-head (arg inputs :head_sha)))
      (is (= a-commit (arg inputs :from_head)))
      (is (= "true" (arg compared :carries)))
      (is (= "true" (arg compared :same_own_diff)))
      (is (= "b" (arg compared :base_parent)))
      (is (= (str "carried the yes from " (subs a-commit 0 7)
                  " to " (subs a-head 0 7))
             (:summary carry))))))

(deftest only-the-engine-walks-carry
  (let [{:keys [eng]} (allowed-waiting-world)
        id (str (:id (first (bench/merge-asks eng))))
        seat (t/principal {:id "a-seat" :type :agent :display "A seat"})]
    (doseq [who [approver seat]]
      (is (thrown? Exception
                   (inv/invoke! eng :held_call id :carry a-carry
                                {:principal who}))
          (str (:id who) " is refused")))
    (is (empty? (carries-of eng id)))
    (is (= :allowed_waiting (:state (first (bench/merge-asks eng)))))))

(deftest a-held-call-not-waiting-refuses-carry
  (let [{:keys [eng]} (clean-world person-policy)]
    (ask-pass! eng t0)
    (is (= 1 (ask-pass! eng (minutes-after 61))))
    (let [id (str (:id (first (bench/merge-asks eng))))]
      (is (= :held (:state (first (bench/merge-asks eng)))))
      (is (thrown? Exception
                   (inv/invoke! eng :held_call id :carry a-carry
                                {:principal held/engine-actor})))
      (is (empty? (carries-of eng id))))))

(deftest carry-refuses-a-head-that-is-not-lower-case-hex
  ;; ticket 9c8711ac: a head is a commit sha, judged at the door
  (let [{:keys [eng]} (allowed-waiting-world)
        id (str (:id (first (bench/merge-asks eng))))]
    (doseq [bad [(str/upper-case a-head) (str (subs a-head 0 39) "g") "head-1b"]
            k [:head_sha :from_head]]
      (is (thrown? Exception
                   (inv/invoke! eng :held_call id :carry (assoc a-carry k bad)
                                {:principal held/engine-actor}))
          (str (name k) " " bad)))
    (is (empty? (carries-of eng id)))
    (is (= :allowed_waiting (:state (first (bench/merge-asks eng)))))))

(defn- asks-again
  "A moved head the rig answered `compared` for expires its yes with a
  reason naming `said`, and a fresh ask follows for the new head."
  [compared said]
  (let [{:keys [eng state]} (moved-head-world compared)]
    (is (= 0 (ask-pass! eng (minutes-after 120))))
    (let [[ask] (bench/merge-asks eng)]
      (is (= :expired (:state ask)))
      (is (str/includes? (str (get-in ask [:data :reason])) said)
          (str (get-in ask [:data :reason]))))
    (is (= 1 (count (calls-of state "bench__merge")))
        "the moved head is not merged under the old yes")
    ;; long past the wait, however the new head's clock was started
    (is (= 1 (ask-pass! eng (Instant/parse "2030-01-01T00:00:00Z")))
        "a fresh ask")
    (is (some #(and (= :held (:state %))
                    (= a-head (arg (get-in % [:data :input]) :head_sha)))
              (bench/merge-asks eng)))))

(deftest a-moved-head-whose-own-diff-changed-asks-again
  (asks-again {:merged_with_base true :same_own_diff false :carries false}
              "own diff changed"))

(deftest a-moved-head-the-rig-refuses-to-compare-asks-again
  (asks-again {:refused "unknown_commit"} "unknown_commit"))

(deftest a-required-check-missing-on-the-head-raises-no-merge-ask
  (let [{:keys [eng] :as w} (clean-world (assoc person-policy
                                                :required_checks ["test"]))]
    (observe! w {:missing_checks ["test"] :missing_checks_head a-commit})
    (is (= 0 (ask-pass! eng t0)))
    (is (= 0 (ask-pass! eng (minutes-after 61)))
        "GitHub calls it clean, but `test` never reported on this head")
    (is (empty? (bench/merge-asks eng)))
    (testing "once `test` reports green on that head, the ask is filed"
      (observe! w {:missing_checks [] :missing_checks_head a-commit})
      (bench/mark-row! eng :change (str (:id (change-row w)))
                       {:green_head a-commit} #{})
      (is (= 0 (ask-pass! eng (minutes-after 62))))
      (is (= 1 (ask-pass! eng (minutes-after 123))))
      (let [why (str (get-in (first (bench/merge-asks eng)) [:data :why]))]
        (is (str/includes? why "required checks (test) are green") why)))))

;; ticket 9f19742e: a check queued or running on the head is not missing,
;; and the head is not green until the mirror stamps `green_head`
(deftest a-required-check-running-on-the-head-raises-no-merge-ask
  (let [{:keys [eng] :as w} (clean-world (assoc person-policy
                                                :required_checks ["test"]))]
    (observe! w {:missing_checks [] :missing_checks_head a-commit})
    (is (= 0 (ask-pass! eng t0)))
    (is (= 0 (ask-pass! eng (minutes-after 61)))
        "GitHub calls it clean, but `test` still runs on this head")
    (is (empty? (bench/merge-asks eng)))
    (testing "once `test` is green on that head, the ask is filed"
      (bench/mark-row! eng :change (str (:id (change-row w)))
                       {:green_head a-commit} #{})
      (is (= 0 (ask-pass! eng (minutes-after 62))))
      (is (= 1 (ask-pass! eng (minutes-after 123))))
      (is (= 1 (count (bench/merge-asks eng)))))))

(deftest a-house-merged-repository-raises-no-merge-ask
  (let [{:keys [eng]} (clean-world house-policy)]
    (ask-pass! eng t0)
    (is (= 0 (ask-pass! eng (minutes-after 600))))
    (is (empty? (bench/merge-asks eng))
        "the house pass merges this repository, so nobody is asked")))

(deftest a-change-that-is-not-clean-raises-no-merge-ask
  (let [{:keys [eng] :as w} (submitted-world person-policy)]
    (observe! w {:mergeable "blocked"})
    (ask-pass! eng t0)
    (is (= 0 (ask-pass! eng (minutes-after 600))))
    (is (empty? (bench/merge-asks eng)))))

;; ticket 3806fb22: the wait is on the change row, so a change that loses
;; clean starts it again, and nothing outside the row remembers it
(deftest a-change-that-loses-clean-starts-its-merge-wait-again
  (let [{:keys [eng] :as w} (clean-world person-policy)
        wait-of #(select-keys (:data (change-row w))
                              [:merge_wait_head :merge_wait_since])]
    (is (= 0 (ask-pass! eng t0)))
    (is (= {:merge_wait_head a-commit :merge_wait_since (str t0)} (wait-of))
        "the row keeps the head and when its wait started")
    (observe! w {:mergeable "blocked"})
    (is (= 0 (ask-pass! eng (minutes-after 30))))
    (is (nil? (:merge_wait_since (wait-of))) "a change not clean is not timed")
    (observe! w {:mergeable "clean"})
    (is (= 0 (ask-pass! eng (minutes-after 40))))
    (is (= 0 (ask-pass! eng (minutes-after 61)))
        "the wait counts from the pass that saw it clean again")
    (is (= 1 (ask-pass! eng (minutes-after 101))))
    (is (= 0 (ask-pass! eng (minutes-after 200)))
        "and it asks once")))

(deftest a-refused-merge-ask-is-not-raised-again-for-its-head
  (let [{:keys [eng] :as w} (clean-world person-policy)]
    (ask-pass! eng t0)
    (is (= 1 (ask-pass! eng (minutes-after 61))))
    (testing "a new head that goes green while the ask is held raises no second"
      (observe! w {:head_sha a-head :mergeable "clean"})
      (ask-pass! eng (minutes-after 62))
      (is (= 0 (ask-pass! eng (minutes-after 200))))
      (is (= 1 (count (bench/merge-asks eng)))))
    (inv/invoke! eng :held_call (str (:id (first (bench/merge-asks eng))))
                 :refuse {:reason "Not yet; I want to read it first."}
                 {:principal approver})
    (testing "once refused, that ask's head is never asked again"
      (observe! w {:head_sha a-commit})
      (ask-pass! eng (minutes-after 300))
      (is (= 0 (ask-pass! eng (minutes-after 500))))
      (is (= 1 (count (bench/merge-asks eng)))))
    (testing "a head nobody was asked about is asked once, after its wait"
      (observe! w {:head_sha a-head})
      (is (= 0 (ask-pass! eng (minutes-after 501))))
      (is (= 1 (ask-pass! eng (minutes-after 600))))
      (is (= 2 (count (bench/merge-asks eng)))))))

;; ticket 665fcb50: the engine deploys more often than hourly, so the
;; wait counts from the row's head_seen_at, not from memory
(deftest a-restart-does-not-start-the-merge-wait-again
  (let [{:keys [eng] :as w} (clean-world person-policy)
        id (str (:id (change-row w)))
        head (str (get-in (change-row w) [:data :head_sha]))
        hold! (fn [_h t] (bench/mark-row! eng :change id
                                          {:head_seen_at (str t)}
                                          #{}))]
    (hold! head t0)
    (is (= 0 (ask-pass! eng (minutes-after 61)))
        "the first pass after a restart schedules the ask, the wait already served")
    (is (= {:merge_wait_head head :merge_wait_since (str t0)}
           (select-keys (:data (change-row w))
                        [:merge_wait_head :merge_wait_since]))
        "the row keeps the wait, so no restart starts it again")
    (is (= 1 (ask-pass! eng (minutes-after 63)))
        "it is asked as soon as the scheduler takes it")
    (is (= 0 (ask-pass! eng (minutes-after 64)))
        "a second restart does not ask again")
    (ask-pass! eng (minutes-after 65))
    (is (= 0 (ask-pass! eng (minutes-after 66)))
        "nor does a second pass")
    (is (= 1 (count (bench/merge-asks eng))))
    (inv/invoke! eng :held_call (str (:id (first (bench/merge-asks eng))))
                 :refuse {:reason "Not this head."}
                 {:principal approver})
    (testing "a new head is asked once, after its own wait"
      (observe! w {:head_sha a-head :mergeable "clean"})
      (hold! a-head (minutes-after 100))
      (is (= 0 (ask-pass! eng (minutes-after 159)))
          "its wait counts from its own head_seen_at")
      (is (= 1 (ask-pass! eng (minutes-after 161))))
      (is (= 0 (ask-pass! eng (minutes-after 162))))
      (is (= 2 (count (bench/merge-asks eng)))))))

;; ticket e9a985d4: the ask is the change's own `ask_merge` door
(defn- ask-merges-of
  "How many `ask_merge` entries the transition log holds for one change."
  [eng id]
  (count
   (filterv #(= "ask_merge" (name (:action %)))
            (store/with-tx (:storage eng)
              (fn [tx] (store/transitions (:storage eng) tx
                                          {:kind :change :resource-id (str id)}
                                          {:limit 50}))))))

(deftest a-merge-ask-walks-the-changes-own-ask-merge-door
  (let [{:keys [eng] :as w} (clean-world person-policy)
        id (str (:id (change-row w)))
        head (str (get-in (change-row w) [:data :head_sha]))]
    (ask-pass! eng t0)
    (is (= 1 (ask-pass! eng (minutes-after 61))))
    (is (= 1 (ask-merges-of eng id))
        "the change's history shows that it was asked")
    (is (= head (str (get-in (change-row w) [:data :merge_ask_head])))
        "at its head")
    (is (= 0 (ask-pass! eng (minutes-after 62))))
    (is (= 1 (ask-merges-of eng id)) "a second pass walks nothing")
    (testing "a second ask_merge at the same head raises no second call"
      (inv/invoke! eng :change id :ask_merge
                   {:head_sha head :why "Merge it." :required_checks ["gate"]
                    :merge_method "merge"}
                   {:principal mirror/source-principal})
      (is (= 1 (count (bench/merge-asks eng)))))))

(deftest a-moved-head-walks-ask-merge-again
  (let [{:keys [eng] :as w} (clean-world person-policy)
        id (str (:id (change-row w)))
        head (str (get-in (change-row w) [:data :head_sha]))]
    (ask-pass! eng t0)
    (is (= 1 (ask-pass! eng (minutes-after 61))))
    (inv/invoke! eng :held_call (str (:id (first (bench/merge-asks eng))))
                 :refuse {:reason "Not this head."}
                 {:principal approver})
    (observe! w {:head_sha a-head :mergeable "clean"})
    (ask-pass! eng (minutes-after 62))
    (is (= 1 (ask-pass! eng (minutes-after 123))))
    (is (not= head a-head))
    (is (= 2 (ask-merges-of eng id)))
    (is (= a-head (str (get-in (change-row w) [:data :merge_ask_head]))))
    (is (= 2 (count (bench/merge-asks eng))))))

;; ticket 5530cfdf: the wait schedules its own ask
(deftest a-merge-wait-schedules-its-own-ask
  (let [{:keys [eng] :as w} (clean-world person-policy)
        id (str (:id (change-row w)))
        e (assoc eng :now-fn (constantly t0))
        runs #(get (bench/merge-ask-runs eng) id)]
    (inv/invoke! e :change id :wait_started
                 {:merge_wait_head a-commit :merge_wait_since (str t0)}
                 {:principal mirror/source-principal})
    (bench/merge-ask-wake! e (last-move w))
    (let [[run :as all] (runs)]
      (is (= 1 (count all)) "wait_started schedules one ask")
      (is (= (minutes-after 60)
             (waymark10.time/instant-of (get-in run [:data :run_at])))
          "at the wait's start plus merge_wait_seconds")
      (is (= a-commit (arg (get-in run [:data :input]) :head_sha))))
    (bench/merge-ask-wake! e (last-move w))
    (is (= 1 (count (runs))) "a second wake schedules no second ask")
    (testing "a wait cleared before the run makes it a refused no-op"
      (inv/invoke! e :change id :wait_cleared {}
                   {:principal mirror/source-principal})
      (let [late (assoc eng :now-fn (constantly (minutes-after 61)))
            run-id (:id (first (runs)))]
        (when (scheduled/start! late run-id)
          (scheduled/run! late run-id))
        (is (empty? (bench/merge-asks eng)))
        (is (nil? (get-in (change-row w) [:data :merge_ask_head])))))))

(deftest a-new-head-gets-its-own-scheduled-ask
  (let [{:keys [eng] :as w} (clean-world person-policy)
        id (str (:id (change-row w)))]
    (ask-pass! eng t0)
    (observe! w {:head_sha a-head :mergeable "clean"})
    (ask-pass! eng (minutes-after 30))
    (let [[run :as all] (get (bench/merge-ask-runs eng) id)]
      (is (= 1 (count all)) "the old head's ask is cancelled")
      (is (= a-head (arg (get-in run [:data :input]) :head_sha))))
    (is (= 0 (ask-pass! eng (minutes-after 61)))
        "the old head's time asks nothing")
    (is (= 1 (ask-pass! eng (minutes-after 91))))))

;; ── a repository the rig will not merge (ticket 60962bcf) ──────────────

(deftest a-repository-with-no-required-checks-raises-no-merge-ask
  (let [{:keys [eng] :as w} (clean-world {:auto_merge false})]
    (is (= 0 (ask-pass! eng t0)))
    (is (= 0 (ask-pass! eng (minutes-after 61)))
        "the wait has passed, and the rig would refuse the merge")
    (is (= 0 (ask-pass! eng (minutes-after 600))))
    (is (empty? (bench/merge-asks eng))
        "no held call is filed for a tap that could merge nothing")
    (testing "the change says a person merges it on GitHub"
      (bench/merge-green! eng)
      (is (= "person" (get-in (change-row w) [:data :line_why]))))))

;; ── the person's paths (ticket 15305c4a) ───────────────────────────────

(def ^:private keycloak-policy
  (assoc house-policy :person_paths ["terraform/keycloak_*.tf"]))

(deftest a-change-touching-a-person-path-asks-for-its-merge
  (let [{:keys [eng state] :as w} (submitted-world keycloak-policy)]
    (observe! w {:mergeable "clean"
                 :touched_paths ["terraform/main.tf" "terraform/keycloak_users.tf"]})
    (answer! state "bench__merge" {:state "merged"})
    (is (= 0 (bench/merge-green! eng))
        "the house's line does not merge it")
    (is (empty? (calls-of state "bench__merge")))
    (is (= "person" (get-in (change-row w) [:data :line_why])))
    (is (= "touches terraform/keycloak_users.tf, which this repository's policy keeps for a person"
           (get-in (change-row w) [:data :line_reason])))
    (is (= 0 (ask-pass! eng t0)))
    (is (= 0 (ask-pass! eng (minutes-after 59)))
        "nothing is asked before merge_wait_seconds")
    (is (= 1 (ask-pass! eng (minutes-after 61))))
    (is (= 0 (ask-pass! eng (minutes-after 120))))
    (is (= 1 (count (bench/merge-asks eng))) "one held merge call")))

(deftest a-change-touching-no-person-path-merges-as-before
  (let [{:keys [eng state] :as w} (submitted-world keycloak-policy)]
    (observe! w {:mergeable "clean" :touched_paths ["terraform/main.tf"]})
    (answer! state "bench__merge" {:state "merged"})
    (is (= 1 (bench/merge-green! eng)))
    (is (= 1 (count (calls-of state "bench__merge"))))
    (ask-pass! eng t0)
    (is (= 0 (ask-pass! eng (minutes-after 61))))
    (is (empty? (bench/merge-asks eng)))))

(deftest a-change-green-before-its-paths-are-known-waits-for-a-person
  ;; ckopsa/waymark#2667 (ticket 1709c925): the gate went green before the
  ;; forge read the pull request's files, and the house merged a change
  ;; that touched a person path
  (let [{:keys [eng state] :as w} (submitted-world keycloak-policy)]
    (observe! w {:mergeable "clean"})
    (is (nil? (get-in (change-row w) [:data :touched_paths]))
        "green and clean, its paths not yet known")
    (answer! state "bench__merge" {:state "merged"})
    (is (= 0 (bench/merge-green! eng))
        "the house does not merge a change whose paths it does not know")
    (is (empty? (calls-of state "bench__merge")))
    (is (= "paths_unknown" (get-in (change-row w) [:data :line_why])))
    (is (= "waits until the paths it touches are known: this repository's policy keeps some for a person"
           (get-in (change-row w) [:data :line_reason])))
    (observe! w {:mergeable "clean" :touched_paths ["terraform/keycloak_users.tf"]})
    (is (= 0 (bench/merge-green! eng))
        "nor once they arrive and one is the person's")
    (is (empty? (calls-of state "bench__merge")))
    (is (= 0 (ask-pass! eng t0)))
    (is (= 1 (ask-pass! eng (minutes-after 61))))
    (is (= 1 (count (bench/merge-asks eng))) "one held merge call")))

(deftest a-change-whose-paths-arrive-clear-of-the-person-merges
  (let [{:keys [eng state] :as w} (submitted-world keycloak-policy)]
    (observe! w {:mergeable "clean"})
    (answer! state "bench__merge" {:state "merged"})
    (is (= 0 (bench/merge-green! eng)) "it waits while its paths are unknown")
    (observe! w {:mergeable "clean" :touched_paths ["terraform/main.tf"]})
    (is (= 1 (bench/merge-green! eng)) "and merges once they are known")
    (is (= 1 (count (calls-of state "bench__merge"))))))

;; ── the go_live yes (ticket c8e131fb, M2e) ──────────────────────────────

(def ^:private orgs-policy (assoc house-policy :person_paths ["orgs/**"]))

(def ^:private colton (t/principal {:id "colton" :type :human :display "colton"}))

(defn- going-live-world
  "A clean submitted change touching orgs/, whose pull request a plan
  names that the owner took to going_live at `approved`. → w with :plan."
  [approved]
  (let [{:keys [eng change state] :as w} (submitted-world orgs-policy)
        filed (:row (inv/create! eng :org_plan {:name "greenleaf"} {:principal colton}))]
    (observe! w {:mergeable "clean" :touched_paths ["orgs/greenleaf/org.edn"]})
    (answer! state "bench__merge" {:state "merged"})
    (assoc w :plan (walk/going-live! eng (:id filed) colton
                                     {:change (str (:id change)) :head approved}))))

(defn- plan-row [eng id]
  (store/with-tx (:storage eng)
    (fn [tx] (store/load-row (:storage eng) tx :org_plan (str id) {}))))

(deftest a-going-live-plans-pull-request-merges-on-the-owners-yes
  (let [{:keys [eng state plan]} (going-live-world a-commit)]
    (is (= 1 (bench/merge-green! eng))
        "the owner's go_live is the merge's yes, under person_paths orgs/** too")
    (let [calls (calls-of state "bench__merge")]
      (is (= 1 (count calls)))
      (is (= a-commit (arg (:arguments (first calls)) :head_sha))))
    (ask-pass! eng t0)
    (is (= 0 (ask-pass! eng (minutes-after 61))))
    (is (empty? (bench/merge-asks eng)) "no second ask")
    (is (= "going_live" (name (:state (plan-row eng plan)))))))

(deftest a-head-the-owner-did-not-allow-is-not-merged
  (let [{:keys [eng state plan] :as w} (going-live-world a-commit)]
    (answer! state "bench__compare_heads" {:carries false :same_own_diff false})
    (observe! w {:head_sha a-head :mergeable "clean"})
    (is (= 0 (bench/merge-green! eng)))
    (is (empty? (calls-of state "bench__merge")) "the moved head is not merged")
    (let [row (plan-row eng plan)]
      (is (= "simulated" (name (:state row))) "the plan goes back to simulated")
      (is (nil? (get-in row [:data :approved_head])) "and its yes is retired")
      (is (= ["head_moved"]
             (mapv #(str (or (:key %) (get % "key"))) (get-in row [:data :findings])))))))

;; ── the onboarding sit names the plan's change (ticket 64f5cb42) ───────

(def ^:private onboarding-scope
  "The onboarding seat's scope, as factorykit's seat spells it: the plan
  doors on drafting and simulated plans, submit, and the bench powers
  on one repository."
  (into [{:kind "org_plan" :actions ["ask" "propose" "go_live"]
          :filter {:state "drafting,simulated"}}
         {:kind "change" :actions ["submit"]}]
        (map (fn [token] {:kind token :actions []
                          :filter {:repo a-repository}}))
        ["bench.find" "bench.read" "bench.edit" "bench.pull"]))

(deftest an-onboarding-sit-names-the-plans-change-once
  (let [st (state)
        eng (fresh-engine st)
        _ (a-policy! eng {})
        plan (str (:id (:row (inv/create! eng :org_plan {:name "greenleaf"}
                                          {:principal colton}))))
        _ (open-seat! eng {:scope onboarding-scope :walk "org_plan"})
        h (engine/handler eng)
        sid (get-in (rpc h (bearer) "initialize"
                         {:protocolVersion mcp/protocol-version
                          :capabilities {}
                          :clientInfo {:name "routine" :version "0"}})
                    [:headers "Mcp-Session-Id"])
        answer (doc-of (call! h sid "waymark_sit" {:key a-key}))
        minted (some-> (get-in answer [:change :id]) str)]
    (testing "the sit mints the plan's change and names it on the plan"
      (is (some? minted) "the sit answers a change beside the plan")
      (is (= (str "org_plan:" plan)
             (some-> (get-in answer [:change :data :born_from]) str)))
      (is (= minted (some-> (get-in (plan-row eng plan) [:data :change]) str))))
    (testing "a second sit leaves the plan's change as it was"
      (let [again (doc-of (call! h sid "waymark_sit" {:key a-key}))]
        (is (= minted (some-> (get-in again [:change :id]) str)))
        (is (= minted (some-> (get-in (plan-row eng plan) [:data :change]) str)))
        (is (= "drafting" (name (:state (plan-row eng plan)))))))))

;; ── a plan whose change merged gets a fresh one (ticket 87fc7996) ──────

(deftest an-onboarding-sit-on-a-plan-whose-change-merged-names-a-fresh-change
  (let [st (state)
        eng (fresh-engine st)
        _ (a-policy! eng {})
        plan (str (:id (:row (inv/create! eng :org_plan {:name "greenleaf"}
                                          {:principal colton}))))
        spent (str "waymark/" plan)
        ;; the plan's first change, adopted by the forge: GitHub's id
        ;; over change_id, born_from still the plan's
        merged (str (:id (a-change! eng {:born_from (str "org_plan:" plan)
                                         :head_branch spent})))
        _ (walk/proposed! eng plan colton {:change merged})
        _ (walk/simulated! eng plan a-head)
        _ (inv/invoke! eng :change merged :merge {} walk/the-engine)
        _ (open-seat! eng {:scope onboarding-scope :walk "org_plan"})
        h (engine/handler eng)
        sid (get-in (rpc h (bearer) "initialize"
                         {:protocolVersion mcp/protocol-version
                          :capabilities {}
                          :clientInfo {:name "routine" :version "0"}})
                    [:headers "Mcp-Session-Id"])
        answer (doc-of (call! h sid "waymark_sit" {:key a-key}))
        minted (some-> (get-in answer [:change :id]) str)]
    (testing "the sit mints a fresh change from the base, on a branch of its own"
      (is (some? minted) "the sit answers a change beside the plan")
      (is (not= merged minted) "not the merged change")
      (is (= (str spent "-2")
             (some-> (get-in answer [:change :data :head_branch]) str))
          "the merged change's branch is spent")
      (is (= "main" (some-> (get-in answer [:change :data :base_branch]) str)))
      (is (= (str "org_plan:" plan)
             (some-> (get-in answer [:change :data :born_from]) str))))
    (testing "relink_change names it on the plan, which stays simulated"
      (is (= minted (some-> (get-in (plan-row eng plan) [:data :change]) str)))
      (is (= "simulated" (name (:state (plan-row eng plan))))))
    (testing "a second sit keeps the fresh change"
      (let [again (doc-of (call! h sid "waymark_sit" {:key a-key}))]
        (is (= minted (some-> (get-in again [:change :id]) str)))
        (is (= minted (some-> (get-in (plan-row eng plan) [:data :change]) str)))))
    (testing "the sitting holds the fresh change's branch (ticket e07182a5)"
      (answer! st "bench__edit" {:repo a-repository :branch (str spent "-2")
                                 :path "orgs/greenleaf/org.edn" :replaced 1})
      (let [edit! #(call! h sid "waymark_power"
                          {:tool "bench__edit"
                           :arguments {:repo a-repository :branch %
                                       :path "orgs/greenleaf/org.edn"
                                       :old "a" :new "b" :why "the org"}})
            r (edit! (str spent "-2"))]
        (is (false? (:isError r)) (text-of r))
        (is (= 1 (count (calls-of st "bench__edit")))
            "the edit on the fresh branch reaches the rig")
        (let [other (edit! (str "waymark/" (random-uuid)))]
          (is (true? (:isError other)))
          (is (str/includes? (text-of other) "sitting-does-not-hold")
              (text-of other))
          (is (= 1 (count (calls-of st "bench__edit")))
              "an edit on any other branch is still refused before the wire"))))))

;; ── only go_live merges an org's pull request (ticket 7aff6a5c) ────────

(defn- simulated-world
  "A clean submitted change touching orgs/, whose pull request a plan
  names that the audit flipped to simulated at the change's head. → w
  with :plan."
  []
  (let [{:keys [eng change state] :as w} (submitted-world orgs-policy)
        id (str (:id (:row (inv/create! eng :org_plan {:name "greenleaf"}
                                         {:principal colton}))))]
    (observe! w {:mergeable "clean" :touched_paths ["orgs/greenleaf/org.edn"]})
    (answer! state "bench__merge" {:state "merged"})
    (walk/proposed! eng id colton {:change (str (:id change))})
    (walk/simulated! eng id a-commit)
    (assoc w :plan id)))

(deftest a-simulated-plans-pull-request-waits-on-go-live
  (let [{:keys [eng state plan] :as w} (simulated-world)]
    (is (= "simulated" (name (:state (plan-row eng plan)))))
    (is (= 0 (bench/merge-green! eng)))
    (is (empty? (calls-of state "bench__merge")))
    (is (= "org_plan_waits_go_live" (get-in (change-row w) [:data :line_why])))
    (is (str/includes? (str (get-in (change-row w) [:data :line_reason])) plan))
    (is (= 0 (ask-pass! eng t0)))
    (is (= 0 (ask-pass! eng (minutes-after 61)))
        "past merge_wait_seconds, no ordinary merge ask")
    (is (empty? (bench/merge-asks eng)))
    (inv/invoke! eng :org_plan plan :go_live {} {:principal colton})
    (is (= 1 (bench/merge-green! eng)) "go_live's yes merges it")
    (is (= 1 (count (calls-of state "bench__merge"))))
    (is (= 0 (ask-pass! eng (minutes-after 120))))
    (is (empty? (bench/merge-asks eng)) "with no second ask")))

(deftest a-live-plans-pull-request-gets-the-ordinary-ask
  (let [{:keys [eng plan]} (going-live-world a-commit)]
    (inv/invoke! eng :org_plan plan :mark_live {} walk/the-engine)
    (is (= "live" (name (:state (plan-row eng plan)))))
    (is (= 0 (ask-pass! eng t0)))
    (is (= 1 (ask-pass! eng (minutes-after 61)))
        "a live org's change is ordinary again")
    (is (= 1 (count (bench/merge-asks eng))))))

(defn- plan-state!
  "The plan stores `s` as its state, whatever door would reach it."
  [eng id s]
  (let [st (:storage eng)]
    (store/with-tx st
      (fn [tx]
        (let [row (store/load-row st tx :org_plan id {})]
          (store/save-row! st tx :org_plan
                           (-> (assoc row :state (keyword s))
                               (assoc :version (inc (long (:version row)))))
                           (:version row)))))))

(deftest every-state-but-live-keeps-its-change-unmerged
  ;; ticket b79643fe: the states come from the kind, so any state added
  ;; later is covered. Ticket e0ff6d71: a retired plan's
  ;; change is never merge-eligible, so it is held and says why.
  (let [{:keys [eng state change plan] :as w} (simulated-world)
        states (map name (:states (get (inv/resources eng) :org_plan)))
        ordinary #{"live"}
        waits? (fn [] (contains? (#'bench/go-live-waits eng [{:id (str (:id change))}])
                                 (str (:id change))))]
    (is (not (some #{"filming"} states)))
    (doseq [s (remove ordinary states)]
      (testing (str "a " s " plan keeps its change unmerged")
        (plan-state! eng plan s)
        (is (= s (name (:state (plan-row eng plan)))))
        (is (waits?))
        (is (= 0 (bench/merge-green! eng)))
        (is (empty? (calls-of state "bench__merge")))
        (is (= (if (= "retired" s) "org_plan_retired" "org_plan_waits_go_live")
               (get-in (change-row w) [:data :line_why])))))
    (doseq [s ordinary]
      (testing (str "a " s " plan's change is ordinary")
        (plan-state! eng plan s)
        (is (not (waits?)))))))

(deftest an-agents-removed-person-path-waits-for-the-person
  (let [eng (fresh-engine (state))
        both ["terraform/keycloak_*.tf" "terraform/iam_*.tf"]
        row (a-policy! eng (assoc keycloak-policy :person_paths both))
        delegate (assoc (t/principal {:id "claude-for-colton" :type :agent
                                      :display "Claude for Colton"})
                        :acts-for "colton")
        restated (fn [who paths]
                   (let [current (policy-row eng (:id row))]
                     (inv/invoke! eng :repo_policy (str (:id row)) :restate
                                  (assoc (select-keys (:data current)
                                                      [:repository :branch_pattern :base
                                                       :max_lines :opens_pr :auto_merge
                                                       :merge_by :required_checks
                                                       :merge_method :rounds_per_change
                                                       :formatter :deny :orientation])
                                         :person_paths paths)
                                  {:principal who
                                   :if-match (inv/etag :repo_policy (:id row)
                                                       (:version current))})))
        held-by (fn [paths]
                  (try (restated delegate paths)
                       nil
                       (catch clojure.lang.ExceptionInfo e
                         (some-> (:guard (ex-data e)) name keyword))))
        paths-now #(get-in (policy-row eng (:id row)) [:data :person_paths])]
    (testing "an agent's removed entry is the hold's refusal, and the row stands"
      (is (= :only-a-person-frees-the-person-paths
             (held-by ["terraform/keycloak_*.tf"])))
      (is (= both (paths-now))))
    (testing "an agent's added entry narrows the house and is not held"
      (is (nil? (held-by (conj both "terraform/vault_*.tf"))))
      (is (= (conj both "terraform/vault_*.tf") (paths-now))))
    (testing "the person's own removal runs directly"
      (restated person ["terraform/keycloak_*.tf"])
      (is (= ["terraform/keycloak_*.tf"] (paths-now))))))

(deftest a-merge-the-rig-refuses-after-the-allow-lands-failed
  (let [{:keys [eng state]} (clean-world person-policy)
        reason "the rig never merges a change nothing has tested"]
    (ask-pass! eng t0)
    (is (= 1 (ask-pass! eng (minutes-after 61))))
    (answer! state "bench__merge" {:refused "no_required_checks" :reason reason})
    (let [ask (first (bench/merge-asks eng))
          out (inv/invoke! eng :held_call (str (:id ask)) :allow {}
                           {:principal approver})]
      (held/after-allow! eng (get (inv/resources eng) :held_call)
                         :allow out))
    (let [ask (first (bench/merge-asks eng))]
      (is (= 1 (count (calls-of state "bench__merge"))))
      (is (= :failed (:state ask))
          "an answer that says isError is not a merge, so the row is not done")
      (is (str/includes? (str (get-in ask [:data :reason])) reason)
          "the person reads the rig's own reason"))))

(deftest a-policy-that-names-no-clone-url-is-cloned-from-github
  (let [st (state)
        eng (fresh-engine st)
        _ (a-policy! eng {})
        call (first (calls-of st "bench__enroll"))]
    (is (= (str "https://github.com/" a-repository) (:clone_url (:arguments call)))
        "a repository spelled as owner/repo needs no URL from a
         person: the engine knows where GitHub keeps it")))

(deftest a-rig-that-refuses-the-enrolment-leaves-the-note-and-the-retry-lands-it
  (let [st (state)
        _ (answer! st "bench__enroll"
                   {:refused "clone_failed" :repo a-repository
                    :reason "the remote answered 404"})
        eng (fresh-engine st)
        row (a-policy! eng {})
        id (str (:id row))
        stored (policy-row eng id)]
    (is (= "active" (name (:state stored)))
        "the person's sentence stands whatever the rig says: a policy
         is not refused by a bench")
    (is (nil? (get-in stored [:data :enrolled_at])))
    (is (= (str bench/not-enrolled-prefix "the remote answered 404")
           (get-in stored [:data :note]))
        "and the row says why, in the rig's own words")

    (testing "the retry offers it again, and the rig takes it"
      (answer! st "bench__enroll"
               {:name a-repository :clone_url "https://github.com/ckopsa/waymark"
                :default_branch "main" :deny [] :land "worktree"
                :bare true :cloned true})
      (bench/enroll-unenrolled! eng)
      (let [after (policy-row eng id)]
        (is (some? (get-in after [:data :enrolled_at])))
        (is (nil? (get-in after [:data :note])))
        (is (= 2 (count (calls-of st "bench__enroll")))
            "one call at the birth and one at the retry")
        (is (contains? (actions-of eng :repo_policy id) "mark_enrolled")
            "through the row's own hidden door, so the transition log
             carries the enrolment rather than a silent field write")))

    (testing "and a second pass offers nothing: the stamp is the memory"
      (bench/enroll-unenrolled! eng)
      (is (= 2 (count (calls-of st "bench__enroll")))))))

(deftest a-retire-unenrols-the-repository-and-a-restore-enrols-it-again
  (let [st (state)
        eng (fresh-engine st)
        row (a-policy! eng {})
        id (str (:id row))]
    (inv/invoke! eng :repo_policy id :retire {} {:principal person})
    (is (= {:repo a-repository} (:arguments (first (calls-of st "bench__unenroll"))))
        "the rig is told to stop holding this repository")
    (let [stored (policy-row eng id)]
      (is (= "retired" (name (:state stored))))
      (is (nil? (get-in stored [:data :enrolled_at]))
          "and the row no longer says the bench holds it"))

    (testing "a restore enrols it again, as the create did"
      (inv/invoke! eng :repo_policy id :restore {} {:principal person})
      (is (= 2 (count (calls-of st "bench__enroll"))))
      (is (some? (get-in (policy-row eng id) [:data :enrolled_at]))))))

(deftest a-rig-that-refuses-the-unenrolment-retires-the-row-anyway
  (let [st (state)
        eng (fresh-engine st)
        row (a-policy! eng {})
        id (str (:id row))
        _ (answer! st "bench__unenroll"
                   {:refused "config_repo" :repo a-repository
                    :reason "the repository is named in the rig's own configuration"})
        _ (inv/invoke! eng :repo_policy id :retire {} {:principal person})
        stored (policy-row eng id)]
    (is (= "retired" (name (:state stored)))
        "a person who retires a policy has retired it")
    (is (= (str bench/not-unenrolled-prefix
                "the repository is named in the rig's own configuration")
           (get-in stored [:data :note]))
        "and the refusal is noted, not raised")))

(deftest the-enrolment-tools-are-on-no-power-and-the-engine-reaches-them-anyway
  (let [w (power-world ["bench.read" "bench.find" "bench.edit" "bench.pull"])]
    (doseq [tool ["bench__enroll" "bench__repos" "bench__unenroll"]]
      (let [r (tool! w "waymark_power" {:tool tool :arguments {}})]
        (is (true? (:isError r))
            (str tool " is on no powers entry, so no scope reaches it"))))
    (is (empty? (calls-of (:state w) "bench__enroll"))
        "and the power door asked the rig nothing")

    (testing "…while the engine's own hand reaches the same tool"
      (let [answer (bench/ask {:services {:bench-rpc (gate/rpc-of (:eng w))}}
                              :repos {})]
        (is (= ["ckopsa/waymark"] (:repos answer))
            "mcp-servers/call! resolves bench__repos by the ROW's name
             and rides the row's one client: the powers decide what a
             GRANT may reach, and the engine wears no grant")))))


;; ── the seat that builds an ask (bead waymark-fp62.6.3.10, R-12.32) ─
;;
;; A CODE SEAT MUST BUILD WHAT A PERSON ASKS FOR. The queue is a list
;; of asks, not a list of pull requests, so the first row names no
;; repository and there is no change to submit. This half proves the
;; three things the engine does about that: it reads the repository
;; off the seat's own scope, it mints ONE change row for the ask, and
;; it answers that row beside the walk with the doors the seat holds.

(def ^:private ask-scope
  "The scope of a seat that builds asks: the queue it walks, the
  change doors it submits with, and the bench powers — each one
  filtered to the one repository, which is where the engine reads the
  repository from (R-12.32)."
  (into [{:kind "ask" :actions ["complete"]}
         {:kind "change" :actions ["submit" "stall" "discard"]}]
        (map (fn [token] {:kind token :actions []
                          :filter {:repo a-repository}}))
        ["bench.find" "bench.read" "bench.edit" "bench.pull"]))

(defn- an-ask!
  "One row of the queue a person writes."
  [eng title]
  (:row (inv/create! eng :ask {:title title :status "open"}
                     {:principal person})))

(defn- changes-of
  "Every change row in the store."
  [eng]
  (store/with-tx (:storage eng)
    (fn [tx] (store/query-rows (:storage eng) tx :change {} {:limit 20}))))

(defn- ask-world
  "An engine with the policy, one ask, a seat that WALKS asks, and a
  session sat in it. `scope` is the seat's, so a test can give it two
  repositories or none."
  ([] (ask-world ask-scope))
  ([scope] (ask-world scope (fn [_eng])))
  ([scope prepare!]
   (let [st (state)
         eng (fresh-engine st)
         policy (a-policy! eng {})
         _ (prepare! eng)
         asked (an-ask! eng "Put the size ceiling on the policy form")
         seat (open-seat! eng {:scope scope :walk "ask"})
         h (engine/handler eng)
         sid (get-in (rpc h (bearer) "initialize"
                          {:protocolVersion mcp/protocol-version
                           :capabilities {}
                           :clientInfo {:name "routine" :version "0"}})
                     [:headers "Mcp-Session-Id"])
         sat (call! h sid "waymark_sit" {:key a-key})]
     {:eng eng :state st :h h :sid sid :seat seat :ask asked
      :policy policy :sat sat :answer (doc-of sat)})))

(deftest a-seat-that-walks-asks-is-created-and-mints-one-change-for-the-first-row
  (let [w (ask-world)
        answer (:answer w)
        ask-id (str (:id (:ask w)))
        branch (str "waymark/" ask-id)]
    (is (false? (:isError (:sat w))) (text-of (:sat w)))
    (is (= :active (:state (:seat w)))
        "a seat walking a kind whose default filter names `status` and
         not `state` is created with no refusal at all")

    (testing "the walk is the asks"
      (is (= "ask" (get-in answer [:walk :kind])))
      (is (= [ask-id] (mapv :id (get-in answer [:walk :rows])))))

    (testing "and one change row was minted for the first ask"
      (let [rows (changes-of (:eng w))]
        (is (= 1 (count rows)) "one row, not one for each sitting")
        (let [d (:data (first rows))]
          (is (= (str "ask:" ask-id) (:change_id d))
              "the walk kind, a colon and the walk row's own id — so a
               second sitting on the same ask finds this row")
          (is (= (str "ask:" ask-id) (:born_from d))
              "the same words again, in a field the adoption does not
               touch (bead waymark-fp62.6.3.14): `change_id` becomes
               GitHub's when the push opens the pull request, and the
               merge must still know which row this change was built
               for")
          (is (= a-repository (:repository d))
              "read off the seat's own bench powers, because an ask
               names no repository")
          (is (= "Put the size ceiling on the policy form" (:title d))
              "the ask's own words, so a person reads one story in the
               queue and on the pull request")
          (is (= branch (:head_branch d))
              "the policy's pattern with the ASK's id in place of the
               star: the branch says which ask it builds")
          (is (= "main" (:base_branch d)))
          (is (= "bench-seat" (:author d)))
          (is (nil? (:number d))
              "nothing has opened a pull request yet, and a number
               nobody has been given is not invented here"))))

    (testing "the change rides beside the walk, with the seat's doors on it"
      (is (= "change" (get-in answer [:change :kind])))
      (is (= (str (:id (first (changes-of (:eng w)))))
             (get-in answer [:change :id])))
      (is (= #{"submit" "stall" "discard"}
             (into #{} (map :action) (get-in answer [:change :doors])))
          "read AS THE SITTER, so the doors are the seat's scope and
           not the mirror's")
      (is (some #(= "submit" (:action %)) (get-in answer [:change :doors]))
          "the door a round ends with is in the answer the sit gives"))

    (testing "and the bench is the one that change names"
      (is (= branch (:branch (:arguments (first (calls-of (:state w)
                                                          "bench__prepare")))))
          "the worktree is asked for on the ask's own branch")
      (is (some? (:bench answer)))
      (is (= "docs/orientation.md" (:orientation answer)))
      (is (str/includes? (:submit_means answer) "pull request")))

    (testing "and the bench names the TOOL for each bench power the
              seat holds (bead waymark-fp62.6.3.12)"
      (is (= {:bench.edit "bench__edit"
              :bench.find "bench__find"
              :bench.pull "bench__pull"
              :bench.read "bench__read"}
             (get-in answer [:bench :tools]))
          "the seat's scope gives the tokens and the bench row's
           powers give the tool, so the sit says what to call and no
           instruction has to name a spelling"))

    (testing "and nothing is asked about a submit that has not happened"
      (is (nil? (:feedback answer)))
      (is (empty? (calls-of (:state w) "bench__feedback"))
          "a branch this house minted and never pushed has no pull
           request and no pipeline to read"))))

(deftest the-bench-names-the-tools-of-the-powers-the-scope-holds-and-no-others
  (let [w (ask-world [{:kind "ask" :actions ["complete"]}
                      {:kind "change" :actions ["submit" "stall" "discard"]}
                      {:kind "bench.read" :actions []
                       :filter {:repo a-repository}}])
        answer (:answer w)]
    (is (false? (:isError (:sat w))) (text-of (:sat w)))
    (is (= {:bench.read "bench__read"} (get-in answer [:bench :tools]))
        "a power the scope does not name is ABSENT: the seat is told
         what it may call and nothing else")))

(deftest a-code-seat-without-bench-feedback-gets-no-feedback-tool-and-still-the-feedback
  (let [st (state)
        ;; the deployment's row: it carries bench.feedback for a person
        _ (swap! st assoc :powers
                 (conj bench-powers {:power "bench.feedback" :tools ["feedback"]
                                     :why false :constraints ["repo"]}))
        eng (fresh-engine st)
        _ (a-policy! eng {})
        _ (a-change! eng {})
        _ (open-seat! eng {:scope [{:kind "change"
                                    :actions ["submit" "discard" "stall"]}
                                   {:kind "bench.read" :actions []
                                    :filter {:repo a-repository}}]})
        h (engine/handler eng)
        sid (get-in (rpc h (bearer) "initialize"
                         {:protocolVersion mcp/protocol-version
                          :capabilities {}
                          :clientInfo {:name "routine" :version "0"}})
                    [:headers "Mcp-Session-Id"])
        sat (call! h sid "waymark_sit" {:key a-key})
        answer (doc-of sat)]
    (is (false? (:isError sat)) (text-of sat))
    (is (= {:bench.read "bench__read"} (get-in answer [:bench :tools]))
        "the bench row carries bench.feedback, but the seat's scope does
         not, so the sit hands no feedback tool")
    (is (not-any? #(str/includes? (str (:note answer)) %)
                  ["bench.feedback" "bench__feedback"])
        "and the note names no feedback tool either")
    (is (= 1 (count (calls-of st "bench__feedback")))
        "the sit still asks the rig once, with the engine's own hand")
    (is (= 31 (get-in answer [:feedback :pull_request :number]))
        "so the run gets what the last round caused all the same")))

(deftest a-token-of-several-tools-lists-every-tool-it-admits
  (let [powers (into [{:power "bench.read" :tools ["read" "prepare" "status"]
                       :why false :constraints ["repo" "path"]}
                      {:power "bench.symbols" :tools ["symbols" "read_symbol"]
                       :why false :constraints ["repo" "path"]}]
                     (remove #(= "bench.read" (:power %)))
                     bench-powers)
        tools-of (fn [scope]
                   (let [st (state)
                         _ (swap! st assoc :powers powers)
                         eng (fresh-engine st)
                         _ (a-policy! eng {})
                         _ (a-change! eng {})
                         _ (open-seat! eng {:scope scope})
                         h (engine/handler eng)
                         sid (get-in (rpc h (bearer) "initialize"
                                          {:protocolVersion mcp/protocol-version
                                           :capabilities {}
                                           :clientInfo {:name "routine" :version "0"}})
                                     [:headers "Mcp-Session-Id"])
                         sat (call! h sid "waymark_sit" {:key a-key})]
                     (is (false? (:isError sat)) (text-of sat))
                     (get-in (doc-of sat) [:bench :tools])))
        change {:kind "change" :actions ["submit" "discard" "stall"]}
        reads {:kind "bench.read" :actions [] :filter {:repo a-repository}}
        symbols {:kind "bench.symbols" :actions [] :filter {:repo a-repository}}]
    (is (= {:bench.read "bench__read"
            :bench.prepare "bench__prepare"
            :bench.status "bench__status"
            :bench.symbols "bench__symbols"
            :bench.read_symbol "bench__read_symbol"}
           (tools-of [change reads symbols]))
        "a token that names several tools lists every one of them")
    (is (= {:bench.read "bench__read"
            :bench.prepare "bench__prepare"
            :bench.status "bench__status"}
           (tools-of [change reads]))
        "a seat without bench.symbols is handed neither of its tools")))

(deftest a-code-seat-that-holds-bench-rerun-is-handed-the-rerun-tool
  (let [w (ask-world (conj ask-scope {:kind "bench.rerun" :actions []
                                      :filter {:repo a-repository}}))
        answer (:answer w)]
    (is (false? (:isError (:sat w))) (text-of (:sat w)))
    (is (= "bench__rerun" (get-in answer [:bench :tools :bench.rerun]))
        "the sit lists bench.rerun beside the other bench tools"))
  (testing "and bench.rerun chooses the repository like bench.pull"
    (let [w (ask-world (conj ask-scope {:kind "bench.rerun" :actions []
                                        :filter {:repo "ckopsa/other"}}))
          answer (:answer w)]
      (is (nil? (:bench answer)))
      (is (str/includes? (str (:bench_note answer)) "bench.rerun")
          "a rerun on another repository is not one repository"))))

(deftest a-second-sitting-on-the-same-ask-finds-the-first-sittings-change
  (let [w (ask-world)
        first-id (get-in (:answer w) [:change :id])
        again (doc-of (call! (:h w) (:sid w) "waymark_sit" {:key a-key}))]
    (is (= first-id (get-in again [:change :id]))
        "change_id is :unique and the sit asks for it before it mints,
         so the second firing works the row the first one made")
    (is (= 1 (count (changes-of (:eng w))))
        "one ask is one change, however many times a seat sits down to
         it")))

(deftest a-seat-born-changes-pull-request-is-titled-with-the-asks-own-title
  (let [w (ask-world)
        change-id (get-in (:answer w) [:change :id])
        r (call! (:h w) (:sid w) "waymark_invoke"
                 {:kind "change" :id change-id :action "submit"
                  :input {:why a-long-sentence}})
        args (:arguments (first (calls-of (:state w) "bench__submit")))]
    (is (false? (:isError r)) (text-of r))
    (is (= "Put the size ceiling on the policy form" (:title args))
        "the task's own title, so a person reads one story in the
         queue and on the pull request (bead waymark-fp62.6.3.13)")
    (is (= a-long-sentence (:description args))
        "and the seat's sentence is the body of the pull request")
    (is (= a-long-sentence (:message args))
        "which is the commit message as well")))

(deftest a-scope-that-does-not-name-one-repository-gives-the-rows-and-a-note
  (testing "two repositories are not one"
    (let [w (ask-world [{:kind "ask" :actions ["complete"]}
                        {:kind "change" :actions ["submit" "stall" "discard"]}
                        {:kind "bench.read" :actions []
                         :filter {:repo a-repository}}
                        {:kind "bench.edit" :actions []
                         :filter {:repo "ckopsa/other"}}])
          answer (:answer w)]
      (is (false? (:isError (:sat w))) (text-of (:sat w)))
      (is (nil? (:bench answer)))
      (is (str/includes? (str (:bench_note answer)) "one repository")
          "the sentence is about the SEAT, and it names what a person
           writes in the scope")
      (is (= [(str (:id (:ask w)))] (mapv :id (get-in answer [:walk :rows])))
          "the rows still ride: a sitting that cannot reach the bench
           can read its queue and say so")
      (is (empty? (changes-of (:eng w)))
          "and no change is minted against a repository nobody named")
      (is (empty? (calls-of (:state w) "bench__prepare"))
          "the rig is asked for nothing")))
  (testing "and an unfiltered bench entry names none"
    (let [w (ask-world [{:kind "ask" :actions ["complete"]}
                        {:kind "change" :actions ["submit" "stall" "discard"]}
                        {:kind "bench.read" :actions []}])
          answer (:answer w)]
      (is (nil? (:bench answer)))
      (is (str/includes? (str (:bench_note answer)) "one repository")))))

;; ── the repositories a seat only reads (R-12.32) ────────────────────
;;
;; A CODE SEAT MAY READ WHAT IT DOES NOT EDIT. The entries that write
;; choose the seat's repository; `bench.find` and `bench.read` may name
;; it and others beside it, and the others ride in the sit's answer as
;; references the seat reads and never edits.

(def ^:private a-reference "ckopsa/colton-tools")
(def ^:private a-reference-without-policy "ckopsa/no-policy")

(defn- reference-scope
  "A scope whose writing entries name `edit` and whose reading entries
  name `reads`."
  [edit reads]
  (into [{:kind "ask" :actions ["complete"]}
         {:kind "change" :actions ["submit" "stall" "discard"]}]
        (concat
         (map (fn [token] {:kind token :actions [] :filter {:repo edit}})
              ["bench.edit" "bench.pull"])
         (map (fn [token] {:kind token :actions [] :filter {:repo reads}})
              ["bench.find" "bench.read"]))))

(defn- reference-world []
  (ask-world (reference-scope a-repository
                              (str a-repository "," a-reference ","
                                   a-reference-without-policy))
             (fn [eng]
               (a-policy! eng {:repository a-reference
                               :branch_pattern "colton/*"
                               :base "trunk"}))))

(deftest a-seat-that-reads-a-second-repository-opens-its-bench-on-the-one-it-edits
  (let [w (reference-world)
        answer (:answer w)]
    (is (false? (:isError (:sat w))) (text-of (:sat w)))
    (is (some? (:bench answer)) (str (:bench_note answer)))
    (is (= a-repository (:repository (:data (first (changes-of (:eng w))))))
        "the change is minted on the repository the writing entries name")
    (is (= a-repository (:repo (:arguments (first (calls-of (:state w)
                                                            "bench__prepare"))))))
    (testing "and the sit lists the other one as a reference"
      (is (= [a-reference a-reference-without-policy] (:reference_repos answer))
          "a reference with no active repo_policy is listed too (ticket 09a46ba9)")
      (is (str/includes? (str (:reference_note answer))
                         (str a-reference " on trunk"))
          "the note names the base branch a call must name")
      (is (str/includes? (str (:reference_note answer)) "reading"))
      (is (str/includes? (str (:reference_note answer))
                         (str a-reference-without-policy " on read/bench-seat"))
          "one with no repo_policy is read on the seat's own read branch")
      (is (str/includes? (str (:reference_note answer))
                         "bench__prepare {repo, branch read/bench-seat}")
          "and the note says to prepare it once"))))

(deftest a-reference-with-no-policy-is-prepared-and-read-on-the-seats-read-branch
  ;; ticket 09a46ba9: a seeded house's onboarding seat reads the kit
  ;; from a repository its engine holds no repo_policy for
  (let [w (reference-world)
        power! (fn [tool args]
                 (call! (:h w) (:sid w) "waymark_power"
                        {:tool tool :arguments args}))
        ;; prepare is on no token in this world, so the gate's own
        ;; judgment is asked: a nil visibility holds no bench.edit
        block (fn [repo branch]
                (#'gate/bench-prepare-block (:eng w) nil (gate/bench-tool :prepare)
                                            {:repo repo :branch branch}))]
    (testing "the read branch passes the gate"
      (is (nil? (block a-reference-without-policy "read/bench-seat"))))
    (testing "and a read there through the seat's grant succeeds"
      (let [r (power! "bench__read" {:repo a-reference-without-policy
                                     :branch "read/bench-seat"
                                     :path "docs/orgkit.md"})
            sent (:arguments (last (calls-of (:state w) "bench__read")))]
        (is (false? (:isError r)) (text-of r))
        (is (= a-reference-without-policy (:repo sent)))
        (is (= "read/bench-seat" (:branch sent)))))
    (testing "any other branch there is still reserved"
      (is (some? (block a-reference-without-policy "main")))
      (is (some? (block a-reference-without-policy "waymark/one"))))
    (testing "and a repository with a policy keeps its own convention"
      (is (some? (block a-reference "trunk")) "its base is bench.edit's"))))

(deftest a-read-of-a-reference-passes-the-grant-and-an-edit-of-it-does-not
  (let [w (reference-world)
        power! (fn [tool args]
                 (call! (:h w) (:sid w) "waymark_power"
                        {:tool tool :arguments args}))]
    (testing "a read naming the reference passes, and keeps its own values"
      (let [r (power! "bench__read" {:repo a-reference :branch "trunk"
                                     :path "deploy-mcp/README.md"})
            sent (:arguments (last (calls-of (:state w) "bench__read")))]
        (is (false? (:isError r)) (text-of r))
        (is (= a-reference (:repo sent))
            "the bench fills its own repo only into a call that leaves
             it out")
        (is (= "trunk" (:branch sent))
            "and never puts its own branch on another repository")))
    (testing "a read naming a repository the scope does not is refused"
      (let [before (count (calls-of (:state w) "bench__read"))
            r (power! "bench__read" {:repo "ckopsa/elsewhere" :branch "main"
                                     :path "README.md"})]
        (is (true? (:isError r)))
        (is (= before (count (calls-of (:state w) "bench__read")))
            "refused before any wire")))
    (testing "an edit naming the reference is refused"
      (let [r (power! "bench__edit" {:repo a-reference :branch "trunk"
                                     :path "deploy-mcp/README.md"
                                     :old "a" :new "b"})]
        (is (true? (:isError r)))
        (is (empty? (calls-of (:state w) "bench__edit"))
            "a reference is for reading only")))))

(deftest a-reference-scope-the-engine-cannot-read-one-repository-from-opens-no-bench
  (testing "a bench.edit with a comma still opens no bench for a row that names none"
    (let [w (ask-world (reference-scope (str a-repository "," a-reference)
                                        (str a-repository "," a-reference)))
          answer (:answer w)]
      (is (false? (:isError (:sat w))) (text-of (:sat w)))
      (is (nil? (:bench answer)))
      (is (= @#'mcp-bench/several-repos-note (:bench_note answer))
          "every entry names the same two: a seat of several repositories,
           told that its row named none (R-12.32a)")
      (is (empty? (changes-of (:eng w))))))
  (testing "a bench.read that leaves out the edit repository opens no bench"
    (let [w (ask-world (reference-scope a-repository a-reference))
          answer (:answer w)]
      (is (false? (:isError (:sat w))) (text-of (:sat w)))
      (is (nil? (:bench answer)))
      (is (str/includes? (str (:bench_note answer)) "bench.read")
          "the note says which entries must agree")
      (is (empty? (calls-of (:state w) "bench__prepare"))))))

;; ── the branch, minted again (bead waymark-fp62.6.3.11) ─────────
;;
;; A SEAT-BORN CHANGE WRITES ITS BRANCH AT BIRTH. A person who
;; restates the pattern — because the old one shadowed a branch the
;; repository already has — does not reach a change that is already
;; here, and the next sitting opens the same bad branch. A change that
;; never opened has no branch on the forge, so the sit mints it again.

(defn- restate-pattern!
  "A person restates the policy with another branch pattern: the whole
  statement again, as the door asks, and the row's own etag with it."
  [eng policy pattern]
  (let [current (policy-row eng (:id policy))]
    (inv/invoke! eng :repo_policy (str (:id policy)) :restate
                 (assoc (select-keys (:data current)
                                     [:repository :branch_pattern :base
                                      :max_lines :opens_pr :auto_merge
                                      :rounds_per_change :formatter
                                      :deny :orientation])
                        :branch_pattern pattern)
                 {:principal person
                  :if-match (inv/etag :repo_policy (:id policy)
                                      (:version current))})))

(defn- sit-again!
  "The seat sits down to the same ask a second time."
  [w]
  (doc-of (call! (:h w) (:sid w) "waymark_sit" {:key a-key})))

(deftest a-stuck-seat-born-change-with-no-round-gets-the-restated-pattern
  (let [w (ask-world)
        ask-id (str (:id (:ask w)))
        change-id (get-in (:answer w) [:change :id])
        stalled (call! (:h w) (:sid w) "waymark_invoke"
                       {:kind "change" :id change-id :action "stall"
                        :input {:why (str "The bench refused to open the "
                                          "worktree, so there was nothing "
                                          "to work in.")}})
        _ (restate-pattern! (:eng w) (:policy w) "bench/*")
        answer (sit-again! w)
        row (first (changes-of (:eng w)))]
    (is (false? (:isError stalled)) (text-of stalled))
    (is (= (str "bench/" ask-id) (get-in row [:data :head_branch]))
        "the pattern that stands, with the ask's own id in place of the
         star: a restate reaches the change that never opened")
    (is (= "open" (name (:state row)))
        "and the row is at work again, because `rebranch` lands at
         `open` and the next round has somewhere to go")
    (is (= 1 (count (changes-of (:eng w))))
        "the branch is minted again ON THE ROW THAT IS HERE, and no
         second change is born")
    (is (= (str "bench/" ask-id)
           (:branch (:arguments (last (calls-of (:state w) "bench__prepare")))))
        "the worktree is asked for on the NEW branch, so the sit that
         rebranded is the sit that works it")
    (is (= (str "bench/" ask-id) (get-in answer [:change :data :head_branch]))
        "and the seat reads the new branch on the change beside its
         walk")
    (is (= "open" (get-in answer [:change :state])))))

(deftest a-change-born-on-another-repository-moves-to-the-seats-at-the-next-sit
  ;; ticket 1ebcd19f: the walk row moved to this seat's repository after
  ;; its change was born on another one, and the change never opened
  (let [w (ask-world)
        ask-id (str (:id (:ask w)))
        change-id (get-in (:answer w) [:change :id])
        _ (inv/invoke! (:eng w) :change (str change-id) :rebranch
                       {:head_branch (str "elsewhere/" ask-id)
                        :repository "ckopsa/elsewhere"}
                       {:principal mirror/source-principal})
        answer (sit-again! w)
        row (first (changes-of (:eng w)))]
    (is (= a-repository (get-in row [:data :repository]))
        "the next sit hands a change on the seat's repository")
    (is (not= (str "elsewhere/" ask-id) (get-in row [:data :head_branch]))
        "and its branch is minted again from that repository's policy")
    (is (= 1 (count (changes-of (:eng w))))
        "on the row that is here: no second change is born")
    (is (= "open" (name (:state row))))
    (is (= a-repository (get-in answer [:change :data :repository]))
        "and the seat reads the new repository on the change beside its
         walk")))

(deftest a-change-with-a-pull-request-on-another-repository-stays-and-the-sit-says-so
  ;; ticket c8ed268e: the other path of ticket 1ebcd19f — the change
  ;; already has a pull request there, so the forge holds it and the
  ;; house leaves it where it is
  (let [w (ask-world)
        ask-id (str (:id (:ask w)))
        change-id (get-in (:answer w) [:change :id])
        _ (inv/invoke! (:eng w) :change (str change-id) :rebranch
                       {:head_branch (str "elsewhere/" ask-id)
                        :repository "ckopsa/elsewhere"}
                       {:principal mirror/source-principal})
        _ (inv/invoke! (:eng w) :change (str change-id) :opened
                       {:change_id (str (get-in (:answer w)
                                                [:change :data :change_id]))
                        :number 7
                        :url "https://github.com/ckopsa/elsewhere/pull/7"}
                       {:principal github-event})
        answer (sit-again! w)
        row (first (changes-of (:eng w)))]
    (is (= "ckopsa/elsewhere" (get-in row [:data :repository]))
        "a change with a pull request keeps its repository")
    (is (= (str "elsewhere/" ask-id) (get-in row [:data :head_branch]))
        "and its branch")
    (is (= 7 (get-in row [:data :number])))
    (is (= 1 (count (changes-of (:eng w))))
        "and no second change is born on the seat's repository")
    (is (= @#'mcp-bench/elsewhere-change-note
           (or (:change_note answer) (:bench_note answer)))
        "the sit tells the seat why its bench cannot reach the change")))

(deftest an-open-seat-born-change-on-the-old-pattern-is-rebranched-too
  ;; Prod's own row was at `open`, not at `stuck`: the sit minted it,
  ;; the prepare refused, and the seat stalled nothing.
  (let [w (ask-world)
        ask-id (str (:id (:ask w)))
        _ (restate-pattern! (:eng w) (:policy w) "bench/*")
        answer (sit-again! w)
        row (first (changes-of (:eng w)))]
    (is (= (str "bench/" ask-id) (get-in row [:data :head_branch]))
        "a change that never opened keeps no branch, whichever of the
         two states it waits in")
    (is (= "open" (name (:state row))))
    (is (= (str "bench/" ask-id) (get-in answer [:change :data :head_branch])))
    (is (= (str "bench/" ask-id)
           (:branch (:arguments (last (calls-of (:state w) "bench__prepare"))))))))

(deftest a-change-that-was-submitted-once-keeps-its-branch
  (let [w (ask-world)
        ask-id (str (:id (:ask w)))
        change-id (get-in (:answer w) [:change :id])
        submitted (call! (:h w) (:sid w) "waymark_invoke"
                         {:kind "change" :id change-id :action "submit"
                          :input {:why a-long-sentence}})
        _ (restate-pattern! (:eng w) (:policy w) "bench/*")
        _ (sit-again! w)
        row (first (changes-of (:eng w)))]
    (is (false? (:isError submitted)) (text-of submitted))
    (is (= 1 (long (get-in row [:data :rounds])))
        "one round is behind this change")
    (is (= (str "waymark/" ask-id) (get-in row [:data :head_branch]))
        "the push put this branch on the forge, so the house does not
         mint another one under it")
    (is (= (str "waymark/" ask-id)
           (:branch (:arguments (last (calls-of (:state w) "bench__prepare")))))
        "and the next sitting opens the worktree where the work is")))

;; ── a groom answers a stall ─────────────────────────────────────────
;;
;; A SEAT THAT CANNOT BUILD A TICKET STALLS ITS CHANGE AND UNGROOMS
;; THE TICKET. When a person grooms the ticket again, the next sit finds
;; the same change by its unique `change_id` — and a stuck change offers
;; no submit. So the sit puts it back to work when the ticket's newest
;; groom is later than the change's newest stall, and leaves it stuck
;; when nobody has groomed since.

(def ^:private ticket-scope
  "The scope of a seat that builds tickets: the queue it walks, the
  change doors it submits with, and the bench powers on one repository."
  (into [{:kind "ticket" :actions ["complete" "ungroom"]}
         {:kind "change" :actions ["submit" "stall" "discard"]}]
        (map (fn [token] {:kind token :actions []
                          :filter {:repo a-repository}}))
        ["bench.find" "bench.read" "bench.edit" "bench.pull"]))

(defn- ticket-world
  "An engine with the policy, one groomed ticket, a seat that WALKS
  tickets, and a session sat in it."
  ([] (ticket-world {}))
  ([policy-extra]
  (let [st (state)
        eng (fresh-engine st)
        policy (a-policy! eng policy-extra)
        ticket (:row (inv/create! eng :ticket
                                  {:title "Put the size ceiling on the policy form"
                                   :type "feature"
                                   :repo a-repository}
                                  {:principal person}))
        _ (inv/invoke! eng :ticket (str (:id ticket)) :groom {}
                       {:principal person})
        seat (open-seat! eng {:scope ticket-scope :walk "ticket"})
        h (engine/handler eng)
        sid (get-in (rpc h (bearer) "initialize"
                         {:protocolVersion mcp/protocol-version
                          :capabilities {}
                          :clientInfo {:name "routine" :version "0"}})
                    [:headers "Mcp-Session-Id"])
        sat (call! h sid "waymark_sit" {:key a-key})]
    {:eng eng :state st :h h :sid sid :seat seat :ticket ticket
     :policy policy :sat sat :answer (doc-of sat)})))

(defn- seat-invokes!
  "One door on the change beside the walk, taken by the seat, and the
  change's subscriptions drained after it."
  [w action input]
  (let [answer (call! (:h w) (:sid w) "waymark_invoke"
                      {:kind "change" :id (get-in (:answer w) [:change :id])
                       :action action :input input})]
    (doors/drain! (:eng w))
    answer))

;; AN ONBOARDING SEAT WALKS ONLY ITS OWN PLAN (ticket a2d5ee38). One
;; person owns two drafting plans; beta is the older, so a walk that read
;; only the state would hand it first, and the sit would mint beta's
;; change for alpha's seat. The org_plan entry names its org, as
;; onboarding.edn's does once filled.

(deftest an-onboarding-seat-walks-and-links-only-its-own-orgs-plan
  (let [eng (fresh-engine (state))
        _ (a-policy! eng {})
        filed! (fn [n] (str (:id (:row (inv/create! eng :org_plan {:name n}
                                                    {:principal person})))))
        beta (filed! "beta")
        alpha (filed! "alpha")
        _ (open-seat! eng {:walk "org_plan"
                           :scope (into [{:kind "org_plan"
                                          :actions ["create" "ask" "propose" "go_live" "retire"]
                                          :filter {:state "drafting,simulated" :name "alpha"}}]
                                        (rest ticket-scope))})
        h (engine/handler eng)
        sid (get-in (rpc h (bearer) "initialize"
                         {:protocolVersion mcp/protocol-version
                          :capabilities {}
                          :clientInfo {:name "routine" :version "0"}})
                    [:headers "Mcp-Session-Id"])
        answer (doc-of (call! h sid "waymark_sit" {:key a-key}))
        change (some-> (get-in answer [:change :id]) str)]
    (testing "the walk hands alpha's plan and not beta's"
      (is (= [alpha] (mapv (comp str :id) (get-in answer [:walk :rows]))) (pr-str answer)))
    (testing "the sit mints alpha's change and links it to alpha alone"
      (is (some? change) (pr-str answer))
      (is (= (str "org_plan:" alpha) (get-in answer [:change :data :born_from])))
      (is (= change (some-> (get-in (plan-row eng alpha) [:data :change]) str)))
      (is (nil? (get-in (plan-row eng beta) [:data :change]))))))

;; A PRIORITY TIE IS BROKEN BY ARRIVAL (ticket c944fd8c). An id is
;; random, so five tickets at one priority are filed here: by id they
;; would come in filing order one time in a hundred and twenty.

(deftest the-walk-hands-the-older-of-two-tickets-at-one-priority-first
  (let [st (state)
        eng (fresh-engine st)
        _ (a-policy! eng {})
        filed (mapv (fn [n]
                      (let [row (:row (inv/create!
                                       eng :ticket
                                       {:title (str "Ticket number " n)
                                        :type "feature"
                                        :priority 2
                                        :repo a-repository}
                                       {:principal person}))]
                        (inv/invoke! eng :ticket (str (:id row)) :groom {}
                                     {:principal person})
                        ;; the twin stamps a birth with the clock's own
                        ;; grain; two births are kept apart
                        (Thread/sleep 5)
                        (str (:id row))))
                    (range 5))
        _ (open-seat! eng {:scope ticket-scope :walk "ticket"
                           :rows_per_firing 5})
        h (engine/handler eng)
        sid (get-in (rpc h (bearer) "initialize"
                         {:protocolVersion mcp/protocol-version
                          :capabilities {}
                          :clientInfo {:name "routine" :version "0"}})
                    [:headers "Mcp-Session-Id"])
        sat (call! h sid "waymark_sit" {:key a-key})
        rows (get-in (doc-of sat) [:walk :rows])]
    (is (false? (:isError sat)) (text-of sat))
    (is (= 1 (count (into #{} (map #(get-in % [:fields :priority])) rows)))
        "the five stand at one priority, so only the tie orders them")
    (is (= filed (mapv :id rows))
        "the oldest ticket is handed first, and each after it in the
         order it was filed")))

(def ^:private a-stall-sentence
  "The file the ticket names is not on main yet, so there is nothing to build on.")

(defn- person-moves-ticket!
  [w action]
  (inv/invoke! (:eng w) :ticket (str (:id (:ticket w))) action {}
               {:principal person}))

(deftest a-ticket-groomed-again-after-a-stall-puts-its-change-back-to-work
  (let [w (ticket-world)
        submitted (seat-invokes! w "submit" {:why a-long-sentence})
        stalled (seat-invokes! w "stall" {:why a-stall-sentence})
        ;; the stall sent the ticket to draft itself (ticket 6bdaf6fe)
        _ (person-moves-ticket! w :groom)
        answer (sit-again! w)
        row (first (changes-of (:eng w)))]
    (is (false? (:isError (:sat w))) (text-of (:sat w)))
    (is (= (str "ticket:" (:id (:ticket w))) (get-in row [:data :born_from])))
    (is (false? (:isError submitted)) (text-of submitted))
    (is (false? (:isError stalled)) (text-of stalled))
    (is (= "open" (name (:state row)))
        "the groom is later than the stall, so the sit unsticks the change")
    (is (zero? (long (get-in row [:data :rounds])))
        "the rounds start again, as a person's unstick starts them")
    (is (= 1 (count (changes-of (:eng w))))
        "the same change is put back to work, and no second one is born")
    (is (= "open" (get-in answer [:change :state])))
    (is (contains? (into #{} (map :action) (get-in answer [:change :doors]))
                   "submit")
        "and the seat is offered submit on the change beside its walk")
    (is (nil? (:change_note answer)))))

(deftest the-groom-itself-puts-a-stalled-change-back-to-work
  ;; ticket 9ace68fb: the wakes leave out a ticket beside a stuck
  ;; change, so the change must be open BEFORE any sit, or no seat
  ;; fires to walk it
  (let [w (ticket-world)
        stalled (seat-invokes! w "stall" {:why a-stall-sentence})
        _ (person-moves-ticket! w :groom)
        row (first (changes-of (:eng w)))]
    (is (false? (:isError stalled)) (text-of stalled))
    (is (= "open" (name (:state row))) "the groom moved the change, not a sit")
    (is (zero? (long (get-in row [:data :rounds]))))
    (is (not (contains? (seats/stuck-walk-rows (:eng w) "ticket")
                        (str (:id (:ticket w)))))
        "so the wakes count the ticket again")
    (is (= [(str (:id (:ticket w)))]
           (mapv :id (get-in (sit-again! w) [:walk :rows])))
        "and the next sit hands it")))

(deftest the-unblock-puts-a-stalled-change-back-to-work
  (let [w (ticket-world)
        stalled (seat-invokes! w "stall" {:why a-stall-sentence})
        blocker (:row (inv/create! (:eng w) :ticket
                                   {:title "The blocker" :type "task"
                                    :repo a-repository}
                                   {:principal person}))
        tid (str (:id (:ticket w)))
        drafted (store/with-tx (:storage (:eng w))
                  (fn [tx] (store/load-row (:storage (:eng w)) tx :ticket tid {})))
        ;; `block` is fenced: name the version the stall left
        _ (inv/invoke! (:eng w) :ticket tid :block
                       {:blocked_by [(str (:id blocker))]}
                       {:principal person
                        :if-match (inv/etag :ticket tid (:version drafted))})
        _ (person-moves-ticket! w :unblock)
        row (first (changes-of (:eng w)))]
    (is (false? (:isError stalled)) (text-of stalled))
    (is (= "open" (name (:state row))) "the unblock moved the change")
    (is (= [(str (:id (:ticket w)))]
           (mapv :id (get-in (sit-again! w) [:walk :rows]))))))

(deftest a-stall-with-no-groom-after-it-stays-stuck
  (let [w (ticket-world)
        stalled (seat-invokes! w "stall" {:why a-stall-sentence})
        answer (sit-again! w)
        row (first (changes-of (:eng w)))]
    (is (false? (:isError stalled)) (text-of stalled))
    (is (= "stuck" (name (:state row)))
        "the only groom came before the stall: nobody has read it yet")
    (is (empty? (get-in answer [:walk :rows]))
        "and the seat is handed nothing: the stall sent the ticket to
         draft, so no wake spends a sitting on saying it is stuck (ticket
         6bdaf6fe)")))

(deftest a-change-stuck-at-the-round-ceiling-stays-stuck
  (let [w (ticket-world)
        rounds (mapv (fn [_] (seat-invokes! w "submit" {:why a-long-sentence}))
                     (range 3))
        stalled (seat-invokes! w "stall" {:why a-stall-sentence})
        _ (sit-again! w)
        row (first (changes-of (:eng w)))]
    (doseq [r rounds] (is (false? (:isError r)) (text-of r)))
    (is (false? (:isError stalled)) (text-of stalled))
    (is (= 3 (long (get-in row [:data :rounds])))
        "the policy's three rounds are spent")
    (is (= "stuck" (name (:state row)))
        "the ticket was groomed once, before the rounds: no groom answers
         the stall, so the ceiling holds")))

(deftest the-stuck-note-names-the-doors-that-are-open
  ;; ticket 6bdaf6fe: a change stuck at the round ceiling leaves its
  ;; ticket in review, where `groom` does not serve, so the note names
  ;; unstick and unstick_submitted for it, and grooming for a stall
  (let [note @#'mcp-bench/stuck-change-note]
    (is (str/includes? note "round ceiling leaves its ticket in review, and grooming does not serve it"))
    (is (str/includes? note "unstick puts back a change with no pull request"))
    (is (str/includes? note "unstick_submitted one that has a pull request"))
    (is (str/includes? note "A seat's stall sent the ticket to draft, and grooming it again"))))

;; ── the ticket follows its change's review (ticket 2e869934) ─────────
;;
;; A SUBMIT IS NOT DONE. The seat's submit sends the ticket out for
;; review and out of the walk; the change's red head, or a close with
;; no merge, sends it back to the queue through `return`; the merge ends
;; it through `land` with the pull request as its sentence. Every one
;; of those moves is the change's, walked by its subscriptions once the
;; change's write commits (ticket 35c1e826), and no person taps for any
;; of them. A read of the ticket drains them first, as the engine's
;; dispatcher would.

(defn- ticket-row [w]
  (doors/drain! (:eng w))
  (store/with-tx (:storage (:eng w))
    (fn [tx] (store/load-row (:storage (:eng w)) tx :ticket
                             (str (:id (:ticket w))) {}))))

(defn- ticket-state [w] (name (:state (ticket-row w))))

(defn- last-ticket-move [w]
  (doors/drain! (:eng w))
  (let [st (:storage (:eng w))]
    (last (store/with-tx st
            (fn [tx] (store/transitions st tx {:kind :ticket
                                               :resource-id (str (:id (:ticket w)))}
                                        {}))))))

(defn- mirror-moves-change!
  "The forge pass takes one of its hidden doors on the change beside
  the walk, with the mirror's own hand."
  [w action input]
  (let [moved (inv/invoke! (:eng w) :change (get-in (:answer w) [:change :id])
                           action input {:principal mirror/source-principal})]
    (doors/drain! (:eng w))
    moved))

(defn- github-opens!
  "GitHub's event that the seat's push opened its pull request, written
  onto the change beside the walk."
  [w input]
  (let [moved (inv/invoke! (:eng w) :change (get-in (:answer w) [:change :id])
                           :opened input {:principal github-event})]
    (doors/drain! (:eng w))
    moved))

(deftest a-submit-sends-the-ticket-out-for-review-and-out-of-the-walk
  (let [w (ticket-world)
        submitted (seat-invokes! w "submit" {:why a-long-sentence})]
    (is (false? (:isError submitted)) (text-of submitted))
    (is (= "in_review" (ticket-state w))
        "the submit moved the ticket, in the same transaction")
    (is (= :review (:action (last-ticket-move w))))
    (is (empty? (get-in (sit-again! w) [:walk :rows]))
        "a ticket under review is in no seat's walk")
    (testing "the seat's complete finds no door: the merge ends it"
      (is (thrown? Exception
                   (inv/invoke! (:eng w) :ticket (str (:id (:ticket w))) :complete
                                {:close_reason "Done."} {:principal person}))))
    (testing "and no hand at the wire takes the change's doors"
      (is (thrown? Exception
                   (inv/invoke! (:eng w) :ticket (str (:id (:ticket w))) :return
                                nil {:principal person}))))))

(deftest a-red-change-sends-its-ticket-back-to-the-seat-that-wrote-it
  (let [w (ticket-world)
        _ (seat-invokes! w "submit" {:why a-long-sentence})
        _ (mirror-moves-change! w :fail {:failing_checks ["gate"]})
        m (last-ticket-move w)]
    (is (= "open" (ticket-state w)) "back in the queue with no person's tap")
    (is (= :return (:action m)))
    (is (= "in_review" (name (:from-state m))))
    (is (= (:id mirror/source-principal) (str (get-in m [:actor :id])))
        "the move is the engine's, made inside the change's own door")
    (testing "the seat that wrote the change wakes on it"
      (let [seat-row {:data {:walk "ticket"
                             :scope [{:kind "ticket" :actions ["complete" "ungroom"]
                                      :filter {:repo a-repository}}]}}
            heard (into #{} (mapcat :actions)
                        (seats/wakes-of (inv/resources (:eng w)) seat-row
                                        (get (inv/resources (:eng w)) :ticket) []))]
        (is (contains? heard "return")
            "a code seat's default wake names every ticket action under
             its filter, `return` among them")))
    (testing "and the next sit hands it the same ticket with its red change"
      (let [answer (sit-again! w)]
        (is (= [(str (:id (:ticket w)))] (mapv :id (get-in answer [:walk :rows]))))
        (is (= "failing" (get-in answer [:change :state])))))
    (testing "the seat's next round sends it out for review again"
      (seat-invokes! w "submit" {:why a-long-sentence})
      (is (= "in_review" (ticket-state w))))))

(deftest a-green-head-sends-a-returned-ticket-out-for-review-again
  (let [w (ticket-world)]
    (seat-invokes! w "submit" {:why a-long-sentence})
    (mirror-moves-change! w :fail {:failing_checks ["gate"]})
    (mirror-moves-change! w :recover nil)
    (is (= "in_review" (ticket-state w))
        "a person pushed the fix; the ticket is out for review with it")))

(deftest the-merge-completes-the-ticket-with-the-pull-requests-url
  (let [w (ticket-world)
        url "https://github.com/ckopsa/waymark/pull/77"]
    (seat-invokes! w "submit" {:why a-long-sentence})
    (github-opens! w {:change_id "github:ckopsa/waymark#77"
                      :number 77 :url url})
    (mirror-moves-change! w :merge nil)
    (let [row (ticket-row w)]
      (is (= "done" (name (:state row))))
      (is (= (str "Merged: " url ".") (get-in row [:data :close_reason]))))
    (is (= :land (:action (last-ticket-move w))))))

;; ── the merge ends the ticket wherever it stands (ticket 3ec37f66) ────
;;
;; A ticket is not always in review when its pull request merges: a
;; red head or a stall sent it back to the queue, a groomer ungroomed
;; it, a person blocked it. GitHub merged the work all the same, so
;; `land` ends it from every state that has not ended, and leaves an
;; ending alone.

(defn- submitted-and-adopted!
  "The seat's round, and the pull request its push opened, adopted.
  Answers the pull request's url."
  [w number]
  (let [url (str "https://github.com/ckopsa/waymark/pull/" number)]
    (seat-invokes! w "submit" {:why a-long-sentence})
    (github-opens! w {:change_id (str "github:ckopsa/waymark#" number)
                      :number number :url url})
    url))

(defn- ticket-fence [w]
  {:principal person
   :if-match (inv/etag :ticket (str (:id (:ticket w)))
                       (:version (ticket-row w)))})

(defn- landed-with? [w url]
  (let [row (ticket-row w)]
    (and (= "done" (name (:state row)))
         (= (str "Merged: " url ".") (get-in row [:data :close_reason]))
         (= :land (:action (last-ticket-move w))))))

(deftest the-merge-completes-an-open-ticket
  (let [w (ticket-world)
        url (submitted-and-adopted! w 81)]
    (mirror-moves-change! w :fail {:failing_checks ["gate"]})
    (is (= "open" (ticket-state w)) "the red head sent it back")
    (mirror-moves-change! w :merge nil)
    (is (landed-with? w url))))

(deftest the-merge-completes-a-draft-ticket
  (let [w (ticket-world)
        url (submitted-and-adopted! w 82)]
    (seat-invokes! w "stall" {:why a-stall-sentence})
    (is (= "draft" (ticket-state w)) "the stall sent it back")
    (mirror-moves-change! w :merge nil)
    (is (landed-with? w url)
        "a person merged the stuck change's pull request, and the draft ends")))

(deftest the-merge-completes-a-blocked-ticket
  (let [w (ticket-world)
        other (:row (inv/create! (:eng w) :ticket
                                 {:title "Name the ceiling on the form"
                                  :type "feature"
                                  :repo a-repository}
                                 {:principal person}))
        url (submitted-and-adopted! w 83)]
    (mirror-moves-change! w :fail {:failing_checks ["gate"]})
    (inv/invoke! (:eng w) :ticket (str (:id (:ticket w))) :block
                 {:blocked_by [(str (:id other))]} (ticket-fence w))
    (is (= "blocked" (ticket-state w)))
    (mirror-moves-change! w :merge nil)
    (is (landed-with? w url))))

(deftest the-merge-leaves-a-done-ticket-done
  (let [w (ticket-world)]
    (submitted-and-adopted! w 84)
    (mirror-moves-change! w :fail {:failing_checks ["gate"]})
    (inv/invoke! (:eng w) :ticket (str (:id (:ticket w))) :complete
                 {:close_reason "Done by hand."} (ticket-fence w))
    (mirror-moves-change! w :merge nil)
    (let [row (ticket-row w)]
      (is (= "done" (name (:state row))))
      (is (= "Done by hand." (get-in row [:data :close_reason]))
          "the ending on the record stands")
      (is (= :complete (:action (last-ticket-move w)))
          "and the merge walked no door on it"))))

;; ── a train's lone red, end to end (ticket e84e9317) ─────────────────
;;
;; merge_line_test.clj watches the bisect with a recording `:train-red!`.
;; Here the engine's own hand takes the door: a train of two goes red,
;; its front half rides alone and goes red again, and that change is
;; `failing` with its ticket back in the queue.

(deftest a-trains-lone-red-change-fails-and-returns-its-ticket
  (let [w (ticket-world (assoc house-policy :merge_strategy "train"))
        st (:state w)
        _ (submitted-and-adopted! w 31)
        red-id (get-in (:answer w) [:change :id])
        other (:row (inv/create! (:eng w) :ticket
                                 {:title "Name the ceiling on the form"
                                  :type "feature" :repo a-repository}
                                 {:principal person}))
        _ (inv/invoke! (:eng w) :ticket (str (:id other)) :groom {}
                       {:principal person})
        w2 (assoc w :answer (sit-again! w))
        _ (submitted-and-adopted! w2 32)
        other-id (get-in (:answer w2) [:change :id])
        row-of #(change-row {:eng (:eng w) :change {:id %}})
        train (fn [prs] {:branch "train/ckopsa/waymark/31" :base_head a-head
                         :head a-commit :merged prs :conflicted []})]
    (is (not= red-id other-id) "two changes, one for each ticket")
    (is (= "submitted" (name (:state (row-of other-id)))))
    (answer! st "bench__merge" {:state "behind"})
    (answer! st "bench__train_build" (train [31 32]))
    (bench/merge-green! (:eng w))
    (answer! st "bench__train_status" {:state "failure" :head a-commit})
    (answer! st "bench__train_build" (train [31]))
    (bench/merge-green! (:eng w))
    (is (= [[31 32] [31]]
           (mapv #(get-in % [:arguments :prs]) (calls-of st "bench__train_build")))
        "a train of two, then its front half alone")
    (bench/merge-green! (:eng w))
    (let [red (row-of red-id)]
      (is (= "failing" (name (:state red))))
      (is (= ["merge-train"] (get-in red [:data :failing_checks])))
      (is (= (str (get-in red [:data :head_sha]))
             (get-in red [:data :train_red_head]))
          "the red names the head the train judged")
      (is (str/includes? (str (get-in red [:data :train_red])) "alone")))
    (is (= "open" (ticket-state w)) "its ticket is back in the queue")
    (is (= :return (:action (last-ticket-move w))))
    (is (= "submitted" (name (:state (row-of other-id))))
        "the change that rode with it is not judged by its red")
    (is (nil? (get-in (the-policy w) [:data :line_train]))
        "and no train stands")))

;; ── the policy's line is a door (ticket c1dfd672) ────────────────────

(defn- policy-lines
  "How many times the policy's `line` door moved it, from its log."
  [w]
  (count (filter #(= "line" (name (:action %)))
                 (store/with-tx (:storage (:eng w))
                   (fn [tx] (store/transitions (:storage (:eng w)) tx
                                               {:kind :repo_policy
                                                :resource-id (str (:id (the-policy w)))}
                                               {:limit 200}))))))

(deftest a-built-train-is-one-line-in-the-policy-history
  (let [w (ticket-world (assoc house-policy :merge_strategy "train"))
        st (:state w)
        _ (submitted-and-adopted! w 31)
        other (:row (inv/create! (:eng w) :ticket
                                 {:title "Name the ceiling on the form"
                                  :type "feature" :repo a-repository}
                                 {:principal person}))
        _ (inv/invoke! (:eng w) :ticket (str (:id other)) :groom {}
                       {:principal person})
        w2 (assoc w :answer (sit-again! w))
        _ (submitted-and-adopted! w2 32)
        before (policy-lines w)]
    (answer! st "bench__merge" {:state "behind"})
    (answer! st "bench__train_build" {:branch "train/ckopsa/waymark/31" :base_head a-head
                                      :head a-commit :merged [31 32] :conflicted []})
    (bench/merge-green! (:eng w))
    (is (= [31 32] (get-in (the-policy w) [:data :line_train :prs]))
        "the train stands on the policy")
    (is (= (inc before) (policy-lines w))
        "the built train and its line are one walk of the policy's door")
    (bench/merge-green! (:eng w))
    (is (= [31 32] (get-in (the-policy w) [:data :line_train :prs])))
    (is (= (inc before) (policy-lines w))
        "a quiet pass writes no history")))

;; ── a merge that waits on other tickets (ticket d069bc3b) ────────────

(defn- a-groomed-ticket!
  "One more groomed ticket in the world's engine. → its id."
  [w title]
  (let [row (:row (inv/create! (:eng w) :ticket
                               {:title title :type "feature"
                                :repo a-repository}
                               {:principal person}))]
    (inv/invoke! (:eng w) :ticket (str (:id row)) :groom {}
                 {:principal person})
    (str (:id row))))

(defn- ticket-by-id [w id]
  (doors/drain! (:eng w))
  (store/with-tx (:storage (:eng w))
    (fn [tx] (store/load-row (:storage (:eng w)) tx :ticket id {}))))

(defn- end-ticket!
  "A person's `complete` or `drop` on one ticket."
  [w id action]
  (inv/invoke! (:eng w) :ticket id action {:close_reason "Ended for the test."}
               {:principal person
                :if-match (inv/etag :ticket id (:version (ticket-by-id w id)))}))

;; ── a merge before the children end (ticket 499bcd72) ────────────────

(defn- a-child!
  "One groomed ticket under the world's own ticket. → its id."
  [w title]
  (let [row (:row (inv/create! (:eng w) :ticket
                               {:title title :type "feature"
                                :repo a-repository
                                :parent (str (:id (:ticket w)))}
                               {:principal person}))]
    (inv/invoke! (:eng w) :ticket (str (:id row)) :groom {}
                 {:principal person})
    (str (:id row))))

(deftest a-parent-merged-before-its-child-ends-when-the-child-does
  (let [w (ticket-world)
        child (a-child! w "The quiet hours")
        url (submitted-and-adopted! w 85)]
    (mirror-moves-change! w :merge nil)
    (let [row (ticket-row w)]
      (is (= "in_review" (name (:state row))) "a parent ends after its children")
      (is (= url (get-in row [:data :merged_change])) "the merge is written on it"))
    (end-ticket! w child :complete)
    (let [row (ticket-row w)]
      (is (= "done" (name (:state row))) "the last child's ending ends it")
      (is (= (str "Merged: " url "; children done.")
             (get-in row [:data :close_reason])))
      (is (= :finish (:action (last-ticket-move w))))
      (is (clojure.string/includes? (pr-str (last-ticket-move w)) child)
          "its history names the child's ending that finished it"))))

(deftest a-parent-with-no-merged-change-is-untouched-by-its-child
  (let [w (ticket-world)
        child (a-child! w "The quiet hours")]
    (submitted-and-adopted! w 86)
    (end-ticket! w child :complete)
    (is (= "in_review" (ticket-state w)) "nothing merged, so nothing ends it")
    (is (nil? (get-in (ticket-row w) [:data :merged_change])))
    (is (not-any? #(str/includes? (str (get-in % [:data :last_refusal]))
                                  "ticket.finish")
                  (store/with-tx (:storage (:eng w))
                    (fn [tx] (store/query-rows (:storage (:eng w)) tx
                                               :subscription {} {:limit 200}))))
        "an unmerged parent is a skip, and no refusal is kept")))

(deftest a-mended-last-child-finishes-its-merged-parent
  (let [w (ticket-world)
        child (a-child! w "The quiet hours")
        url (submitted-and-adopted! w 87)]
    (mirror-moves-change! w :merge nil)
    (is (= "in_review" (ticket-state w)))
    (inv/invoke! (:eng w) :ticket child :mend {:close_reason "Green again."}
                 {:principal mirror/source-principal
                  :within {:kind :repo_policy :action :note_base}})
    (let [row (ticket-row w)]
      (is (= "done" (name (:state row))) "a mend ends the last child too")
      (is (= (str "Merged: " url "; children done.")
             (get-in row [:data :close_reason]))))))

(defn- held-world
  "A house-merged world (or one under `policy`) whose change is
  submitted and adopted as #91, and whose ticket was then told to merge
  after one open ticket — a dependency named after the pull request
  exists."
  ([] (held-world house-policy))
  ([policy]
  (let [w (ticket-world policy)
        dep (a-groomed-ticket! w "Land the per-repository line first")]
    (submitted-and-adopted! w 91)
    (is (= "in_review" (ticket-state w)))
    (inv/invoke! (:eng w) :ticket (str (:id (:ticket w))) :merge_after_in_review
                 {:merge_after [dep]} (ticket-fence w))
    (assoc w :dep dep))))

(deftest a-change-that-merges-after-an-open-ticket-is-held-until-it-is-done
  (let [w (held-world)
        st (:state w)]
    (answer! st "bench__merge" {:state "merged"})
    (answer! st "bench__update_branch" {:state "updated"})
    (is (= 0 (bench/merge-green! (:eng w))))
    (is (empty? (calls-of st "bench__merge")) "a held change is not merged")
    (is (empty? (calls-of st "bench__update_branch")) "nor brought up to date")
    (let [change (first (changes-of (:eng w)))]
      (is (= "held" (get-in change [:data :line_why])))
      (is (nil? (get-in change [:data :line_place]))
          "and it has no place in the line")
      (is (str/includes? (str (get-in change [:data :line_reason])) (:dep w))))
    (is (nil? (get-in (the-policy w) [:data :line_front]))
        "a held change is never the front")
    (is (str/includes? (str (get-in (ticket-row w) [:data :merge_waits]))
                       (str (:dep w) " (open)"))
        "the ticket says what it waits on to merge")
    (testing "the pass after its dependency is done merges it"
      (end-ticket! w (:dep w) :complete)
      (is (= 1 (bench/merge-green! (:eng w))))
      (is (= 1 (count (calls-of st "bench__merge"))))
      (is (nil? (get-in (ticket-row w) [:data :merge_waits]))
          "and the ticket no longer says it waits"))))

(defn- doors-walked
  "How many times each door moved one change, from its transition log."
  [eng id]
  (frequencies (map #(name (:action %))
                    (store/with-tx (:storage eng)
                      (fn [tx] (store/transitions (:storage eng) tx
                                                  {:kind :change :resource-id (str id)}
                                                  {:limit 200}))))))

(deftest a-hold-a-release-and-a-place-are-doors-the-beat-walks
  ;; ticket e6729daa
  (let [w (held-world)
        st (:state w)
        eng (:eng w)
        id (str (:id (first (changes-of eng))))]
    (answer! st "bench__merge" {:state "behind"})
    (answer! st "bench__update_branch" {:state "updated"})
    (bench/merge-green! eng)
    (let [change (first (changes-of eng))]
      (is (= "merge_holds" (get-in change [:data :held_as])))
      (is (str/includes? (str (get-in change [:data :held_why])) (:dep w))))
    (is (= 1 (get (doors-walked eng id) "hold")) "the hold is a transition")
    (is (= 1 (get (doors-walked eng id) "line")) "and so is its place")
    (testing "a pass that moves nothing walks no door"
      (let [before (doors-walked eng id)]
        (bench/merge-green! eng)
        (is (= before (doors-walked eng id)))))
    (testing "its done dependency releases it, and it takes its place"
      (end-ticket! w (:dep w) :complete)
      (bench/merge-green! eng)
      (let [change (first (changes-of eng))
            walked (doors-walked eng id)]
        (is (nil? (get-in change [:data :held_as])))
        (is (= 1 (get walked "release")))
        (is (= 2 (get walked "line")))
        (is (= {:line_place 1 :line_why "front"}
               (select-keys (:data change) [:line_place :line_why])))))))

(deftest a-held-change-that-leaves-submitted-is-released
  ;; ticket 0c2940ca
  (let [w (held-world)
        st (:state w)
        eng (:eng w)
        id (str (:id (first (changes-of eng))))]
    (answer! st "bench__merge" {:state "behind"})
    (answer! st "bench__update_branch" {:state "updated"})
    (bench/merge-green! eng)
    (is (= "merge_holds" (get-in (first (changes-of eng)) [:data :held_as])))
    (inv/invoke! eng :change id :stick
                 {:why "red on the last round" :failing_checks ["test"]}
                 {:principal mirror/source-principal})
    (bench/merge-green! eng)
    (let [change (first (changes-of eng))]
      (is (= :stuck (keyword (name (:state change)))))
      (is (nil? (get-in change [:data :held_as])) "the stuck change is released")
      (is (nil? (get-in change [:data :held_why])))
      (is (= 1 (get (doors-walked eng id) "release"))))
    (testing "a pass after walks no second release"
      (bench/merge-green! eng)
      (is (= 1 (get (doors-walked eng id) "release"))))))

(deftest a-change-that-leaves-submitted-has-its-place-cleared-by-a-line-move
  ;; ticket b1dcc4ca
  (let [w (held-world)
        st (:state w)
        eng (:eng w)
        id (str (:id (first (changes-of eng))))]
    (answer! st "bench__merge" {:state "behind"})
    (answer! st "bench__update_branch" {:state "updated"})
    (bench/merge-green! eng)
    (is (= "held" (get-in (first (changes-of eng)) [:data :line_why])))
    (let [lines (get (doors-walked eng id) "line" 0)]
      (inv/invoke! eng :change id :stick
                   {:why "red on the last round" :failing_checks ["test"]}
                   {:principal mirror/source-principal})
      (bench/merge-green! eng)
      (let [change (first (changes-of eng))]
        (is (= :stuck (keyword (name (:state change)))))
        (is (nil? (get-in change [:data :line_why])) "its place is cleared"))
      (is (= (inc lines) (get (doors-walked eng id) "line"))
          "by a `line` move on the stuck change, not a raw write"))))

(deftest a-held-conflict-is-a-logged-move-on-the-change
  ;; ticket b1dcc4ca
  (let [w (held-world)
        st (:state w)
        eng (:eng w)
        id (str (:id (first (changes-of eng))))
        head (str (get-in (first (changes-of eng)) [:data :head_sha]))]
    (bench/mark-row! eng :change id {:green_head head :base_compared_head head
                                     :behind_base true} #{})
    (answer! st "bench__update_branch" {:refused "merge_conflict"
                                        :reason "merge conflict between base and head"
                                        :conflicts [a-conflict-path]})
    (bench/merge-green! eng)
    (is (= 1 (count (calls-of st "bench__update_branch"))))
    (let [change (first (changes-of eng))]
      (is (= "submitted" (name (:state change))) "it stays held")
      (is (= [a-conflict-path] (get-in change [:data :conflicts]))))
    (is (= 1 (get (doors-walked eng id) "note_conflicts"))
        "the conflict is a transition with a log entry")))

(deftest a-person-merged-change-that-merges-after-an-open-ticket-raises-no-ask
  (let [w (held-world person-policy)
        eng (:eng w)]
    (pull-request-says! eng (get-in (:answer w) [:change :id]) {:mergeable "clean"})
    (doors/drain! eng)
    (ask-pass! eng t0)
    (is (= 0 (ask-pass! eng (minutes-after 600)))
        "a clean change whose ticket waits on an open one is not asked")
    (is (empty? (bench/merge-asks eng)))
    (testing "once its dependency is done, it is asked after its own wait"
      (end-ticket! w (:dep w) :complete)
      (is (= 0 (ask-pass! eng (minutes-after 601)))
          "the wait starts when nothing holds it")
      (is (= 1 (ask-pass! eng (minutes-after 700))))
      (is (= 1 (count (bench/merge-asks eng)))))))

;; ticket 97697177: a dropped dependency releases the hold, as a done
;; one does.
(deftest a-dropped-dependency-releases-the-hold
  (let [w (held-world)
        st (:state w)]
    (answer! st "bench__merge" {:state "merged"})
    (answer! st "bench__update_branch" {:state "updated"})
    (is (= 0 (bench/merge-green! (:eng w))))
    (is (empty? (calls-of st "bench__merge")) "held while it is open")
    (end-ticket! w (:dep w) :drop)
    (is (= 1 (bench/merge-green! (:eng w))))
    (is (= 1 (count (calls-of st "bench__merge")))
        "the work it waited on will never land, so nothing holds the merge")
    (is (nil? (get-in (ticket-row w) [:data :merge_waits]))
        "and the ticket no longer says it waits")))

;; ticket 5391f738: a ticket's merge waits are a door the beat walks, and
;; the ones to clear are read from the rows, not from the beat's memory.
(deftest a-restarted-beat-still-clears-a-tickets-merge-waits
  (let [w (held-world)
        st (:state w)
        eng (:eng w)
        id (str (:id (first (changes-of eng))))
        walked (fn []
                 (doors/drain! eng)
                 (count (filter #(= "note_merge_waits" (name (:action %)))
                                (store/with-tx (:storage eng)
                                  (fn [tx]
                                    (store/transitions
                                     (:storage eng) tx
                                     {:kind :ticket
                                      :resource-id (str (:id (:ticket w)))}
                                     {}))))))]
    (answer! st "bench__merge" {:state "behind"})
    (answer! st "bench__update_branch" {:state "updated"})
    (bench/merge-green! eng)
    (is (str/includes? (str (get-in (ticket-row w) [:data :merge_waits]))
                       (str (:dep w) " (open)")))
    (is (= 1 (walked)) "the wait is a transition")
    (testing "a pass that moves nothing walks no door"
      (bench/merge-green! eng)
      (is (= 1 (walked))))
    (inv/invoke! eng :change id :stick
                 {:why "red on the last round" :failing_checks ["test"]}
                 {:principal mirror/source-principal})
    (testing "a beat with no memory of the last still clears it"
      (bench/merge-green! eng)
      (is (nil? (get-in (ticket-row w) [:data :merge_waits])))
      (is (= 2 (walked)) "and the clearing is a transition too"))))

;; ── one deploy at a time (ticket 47217098) ─────────────────────────────

(def ^:private deploy-policy (assoc house-policy :deploy_check "deploy"))

(defn- deploy-read [sha conclusion]
  {:head_sha sha :checks [{:check_name "deploy" :conclusion conclusion}]})

(def ^:private long-ago (Instant/parse "2000-01-01T00:00:00Z"))

(deftest a-merge-holds-its-repository-until-a-deploy-holds-the-merge
  (let [w (submitted-world deploy-policy)
        st (:state w)
        eng (:eng w)]
    (answer! st "bench__merge" {:state "merged"})
    (is (= 1 (bench/merge-green! eng)))
    (is (= [31] (mapv :number (bench/deploy-waits (the-policy w))))
        "the house's merge is written on the policy")
    (testing "the next pass merges nothing while the deploy has not reported"
      (is (= 0 (bench/merge-green! eng)))
      (is (= 1 (count (calls-of st "bench__merge"))))
      (is (str/includes? (str (get-in (the-policy w) [:data :deploy_note]))
                         "the deploy of #31")))
    (testing "a green deploy on a commit without the merge releases nothing"
      (bench/note-deploy! eng (the-policy w) (deploy-read "d1" "success")
                          (fn [_ _] false))
      (is (= "d1" (get-in (the-policy w) [:data :deployed_head])))
      (is (= 0 (bench/merge-green! eng))))
    (testing "a green deploy on a descendant of the merge releases the line"
      (bench/note-deploy! eng (the-policy w) (deploy-read "d2" "success")
                          (fn [n sha] (and (= 31 n) (= "d2" sha))))
      (is (empty? (bench/deploy-waits (the-policy w))))
      (is (some? (get-in (the-policy w) [:data :deployed_at])))
      (is (= 1 (bench/merge-green! eng)))
      (is (= 2 (count (calls-of st "bench__merge")))))))

(deftest a-house-merge-already-deployed-moves-the-change-and-starts-no-wait
  (let [w (submitted-world deploy-policy)
        st (:state w)
        eng (:eng w)]
    (bench/note-deploy! eng (the-policy w) (deploy-read "s1" "success")
                        (fn [_ _] false))
    (is (= "s1" (get-in (the-policy w) [:data :deployed_head])))
    (answer! st "bench__merge" {:state "merged" :sha "s1"})
    (is (= 1 (bench/merge-green! eng)))
    (is (= "merged" (name (:state (change-row w))))
        "the rig's merged answer moves the change")
    (is (empty? (bench/deploy-waits (the-policy w)))
        "a merge already in the deployed head starts no wait")))

(deftest a-fresh-house-merge-waits-for-its-deploy
  (let [w (submitted-world deploy-policy)
        st (:state w)
        eng (:eng w)]
    (bench/note-deploy! eng (the-policy w) (deploy-read "s1" "success")
                        (fn [_ _] false))
    (answer! st "bench__merge" {:state "merged" :sha "s2"})
    (is (= 1 (bench/merge-green! eng)))
    (is (= [31] (mapv :number (bench/deploy-waits (the-policy w))))
        "a merge the deployed head does not hold waits on its deploy")))

(deftest a-deploy-held-repository-still-reads-its-standing-train
  ;; ticket 1652d0a3: merge-green! drops a deploy-held repository's line,
  ;; and its standing train must still be read and leave the policy
  (let [w (submitted-world deploy-policy)
        st (:state w)
        eng (:eng w)]
    (answer! st "bench__merge" {:state "merged"})
    (bench/merge-green! eng)
    (bench/mark-row! eng :repo_policy (str (:id (the-policy w)))
                     {:line_train {:branch "train/ckopsa/waymark/31" :changes []
                                   :prs [31] :run_id "7"
                                   :started_at "2026-09-29T12:00:00Z"}}
                     #{})
    (answer! st "bench__train_status" {:state "failure" :head a-commit})
    (is (= 0 (bench/merge-green! eng)) "the repository is deploy-held")
    (is (= [{:repo a-repository :run_id "7"}]
           (mapv :arguments (calls-of st "bench__train_status")))
        "the standing train is read all the same")
    (is (= 1 (count (calls-of st "bench__train_delete"))))
    (is (nil? (get-in (the-policy w) [:data :line_train]))
        "the finished train leaves the policy")))

(deftest a-red-deploy-holds-the-line-past-the-wait-and-says-so
  (let [w (submitted-world deploy-policy)
        st (:state w)
        eng (:eng w)]
    (answer! st "bench__merge" {:state "merged"})
    (bench/merge-green! eng)
    (bench/note-deploy! eng (the-policy w) (deploy-read "d1" "failure")
                        (fn [_ _] true))
    (bench/mark-row! eng :repo_policy (str (:id (the-policy w)))
                     {:deploy_waiting_since long-ago} #{})
    (is (= 0 (bench/merge-green! eng)) "a red deploy is not waited out")
    (let [p (the-policy w)]
      (is (= "red" (str (get-in p [:data :deploy_state]))))
      (is (str/includes? (str (get-in p [:data :deploy_note])) "red")))))

;; ── a red deploy and the change that fixes it (ticket 7adcfde7) ──────

(defn- red-deploy-world
  "A submitted world whose policy waits on the red deploy of another
  merge, #30, born from a ticket, since long ago; the world's change is
  born from a fresh ticket of `ticket-input`. -> [w red-ticket-id]."
  [ticket-input]
  (let [w (submitted-world deploy-policy)
        eng (:eng w)
        ticket! (fn [input]
                  (str (:id (:row (inv/create! eng :ticket
                                               (merge {:title "The deploy that went red"
                                                       :type "feature"
                                                       :repo a-repository}
                                                      input)
                                               {:principal person})))))
        red (ticket! {})
        fix (ticket! (merge {:title "Fix the red deploy"}
                            (if (= ::names-it ticket-input) {:found_in red} ticket-input)))]
    (bench/mark-row! eng :change (str (:id (change-row w)))
                     {:born_from (str "ticket:" fix)} #{})
    (bench/mark-row! eng :repo_policy (str (:id (the-policy w)))
                     {:deploy_waits_on [(str "red-change " red " 30")]
                      :deploy_waiting_since long-ago
                      :deploy_state "red"}
                     #{})
    (answer! (:state w) "bench__merge" {:state "merged"})
    [w red]))

(deftest a-red-deploy-holds-an-unrelated-front-change
  (let [[w] (red-deploy-world {:type "feature"})]
    (is (= 0 (bench/merge-green! (:eng w))))
    (is (empty? (calls-of (:state w) "bench__merge")))))

(deftest a-red-deploy-lets-through-the-change-whose-ticket-names-it
  (let [[w] (red-deploy-world ::names-it)]
    (is (= 1 (bench/merge-green! (:eng w))))
    (is (= 1 (count (calls-of (:state w) "bench__merge"))))
    (is (str/includes? (str (get-in (the-policy w) [:data :deploy_note]))
                       "#31 goes past it")
        "the policy's note says why the line moved")))

(deftest a-red-deploy-lets-through-a-front-bug-at-priority-1
  (let [[w] (red-deploy-world {:type "bug" :priority 1})]
    (is (= 1 (bench/merge-green! (:eng w))))))

(deftest a-red-deploy-nothing-names-tells-the-mayor-once
  (let [[w] (red-deploy-world {:type "feature"})
        told (atom [])]
    (with-redefs [dl/tell-mayor! (fn [_ _ text] (swap! told conj text) true)]
      (bench/merge-green! (:eng w))
      (bench/merge-green! (:eng w)))
    (is (= 1 (count @told)) "two passes, one notice")
    (is (str/includes? (first @told) "deploy_let_go"))
    (is (str/includes? (str (get-in (the-policy w) [:data :deploy_note]))
                       "deploy_let_go"))))

(deftest a-deploy-that-never-reports-lets-the-line-go-after-the-wait
  (let [w (submitted-world deploy-policy)
        st (:state w)
        eng (:eng w)]
    (answer! st "bench__merge" {:state "merged"})
    (bench/merge-green! eng)
    (bench/mark-row! eng :repo_policy (str (:id (the-policy w)))
                     {:deploy_waiting_since long-ago} #{})
    (is (= 1 (bench/merge-green! eng)) "the wait's cap lets the line go on")
    (is (str/includes? (str (get-in (the-policy w) [:data :deploy_note]))
                       "did not report"))))

(deftest the-policy-history-names-the-wait-the-let-go-and-the-verdict
  ;; ticket 9a6534b7
  (let [w (submitted-world deploy-policy)
        st (:state w)
        eng (:eng w)
        id (str (:id (the-policy w)))
        walked #(->> (store/with-tx (:storage eng)
                       (fn [tx] (store/transitions (:storage eng) tx
                                                   {:kind :repo_policy :resource-id id}
                                                   {:limit 200})))
                     (map (comp name :action))
                     (filter #{"deploy_wait" "deploy_let_go" "deployed"})
                     dedupe
                     vec)]
    (answer! st "bench__merge" {:state "merged"})
    (bench/merge-green! eng)
    (bench/mark-row! eng :repo_policy id {:deploy_waiting_since long-ago} #{})
    (bench/merge-green! eng)
    (bench/note-deploy! eng (the-policy w) (deploy-read "d1" "success")
                        (fn [_ _] true))
    (let [doors (walked)]
      (is (= "deploy_wait" (first doors)) "the merge's wait is the first line")
      (is (= "deployed" (peek doors)) "the verdict is the last")
      (is (< (.indexOf doors "deploy_wait") (.indexOf doors "deploy_let_go")
             (.indexOf doors "deployed"))
          "the wait, the let-go and the verdict, in order"))))

(deftest a-merge-after-a-merged-ticket-waits-for-its-repository-to-deploy
  (let [w (held-world)
        st (:state w)
        eng (:eng w)
        other (:row (inv/create! eng :repo_policy
                                 {:repository "ckopsa/waymark-bench"
                                  :required_checks ["gate"]
                                  :deploy_check "deploy"}
                                 {:principal person}))
        other-policy #(first (filter (fn [p] (= (str (:id other)) (str (:id p))))
                                     (bench/policies eng :active)))]
    (answer! st "bench__merge" {:state "merged"})
    (bench/mark-row! eng :repo_policy (str (:id other))
                     {:deploy_waits_on [(str "c-7 " (:dep w) " 7")]} #{})
    (end-ticket! w (:dep w) :complete)
    (is (= 0 (bench/merge-green! eng))
        "done, but not deployed in its own repository")
    (is (str/includes? (str (get-in (ticket-row w) [:data :merge_waits]))
                       "not deployed in ckopsa/waymark-bench"))
    (testing "the pass after that repository's deploy covers it merges"
      (bench/note-deploy! eng (other-policy) (deploy-read "b1" "success")
                          (fn [n _] (= 7 n)))
      (is (= 1 (bench/merge-green! eng))))))

(deftest the-merge-closes-a-stuck-duplicate-on-the-same-branch
  (let [w (ticket-world)
        url (submitted-and-adopted! w 85)
        merged (first (changes-of (:eng w)))
        dup (:row (inv/create! (:eng w) :change
                               {:change_id "github:ckopsa/waymark#86"
                                :repository a-repository
                                :head_branch (get-in merged [:data :head_branch])
                                :born_from (get-in merged [:data :born_from])}
                               {:principal mirror/source-principal}))
        dup-row #(change-row {:eng (:eng w) :change dup})]
    (inv/invoke! (:eng w) :change (str (:id dup)) :stall
                 {:why a-stall-sentence}
                 {:principal person
                  :if-match (inv/etag :change (str (:id dup))
                                      (:version (dup-row)))})
    (is (= "stuck" (name (:state (dup-row)))))
    (mirror-moves-change! w :merge nil)
    (is (landed-with? w url))
    (is (= "closed" (name (:state (dup-row))))
        "the duplicate no longer holds the seat's queue")
    (is (= url (get-in (dup-row) [:data :superseded_by]))
        "and it names the change that merged")
    (is (= "merged" (name (:state (change-row {:eng (:eng w) :change merged})))))))

(deftest a-change-closed-unmerged-reopens-its-ticket
  (let [w (ticket-world)]
    (seat-invokes! w "submit" {:why a-long-sentence})
    (mirror-moves-change! w :close nil)
    (is (= "open" (ticket-state w)))
    (is (= :return (:action (last-ticket-move w))))))

;; ── a change stuck on red sends its ticket to draft (ticket fa5e8b1a) ──
;;
;; The ticket sat in review beside a stuck change, where no seat holds a
;; door out, until a person walked the change by hand.

(deftest the-round-ceiling-s-stick-sends-the-ticket-back-to-draft
  (let [w (ticket-world)]
    (seat-invokes! w "submit" {:why a-long-sentence})
    (mirror-moves-change! w :stick {:why "gate went red on the last round"
                                    :failing_checks ["gate"]})
    (is (= "draft" (ticket-state w)) "a person grooms it again")
    (is (= :shelve (:action (last-ticket-move w))))
    (is (= "gate went red on the last round"
           (get-in (ticket-row w) [:data :shelved_because])))
    (person-moves-ticket! w :groom)
    (is (= "open" (ticket-state w)))
    (is (= "open" (name (:state (first (changes-of (:eng w))))))
        "the groom puts the change back to work")))

(defn- checks-red!
  "The pull request's red on the change's head, with `why` or none."
  [w why]
  (let [head (get-in (first (changes-of (:eng w))) [:data :head_sha])]
    (mirror-moves-change! w :checks_red
                          (cond-> {:failing_checks ["gate" "lint"]
                                   :head_sha (or head "a1b2c3d")}
                            why (assoc :why why)))))

(deftest a-red-at-the-round-ceiling-sends-the-ticket-back-to-draft
  (doseq [[why said] [["gate went red on the last round"
                       "gate went red on the last round"]
                      [nil (str "The checks went red on the last round the "
                                "policy gives: gate, lint.")]]]
    (testing (str "why " (pr-str why))
      (let [w (ticket-world {:rounds_per_change 1})]
        (seat-invokes! w "submit" {:why a-long-sentence})
        (checks-red! w why)
        (is (= "stuck" (name (:state (first (changes-of (:eng w)))))))
        (is (= "draft" (ticket-state w)))
        (is (= :shelve (:action (last-ticket-move w))))
        (is (= said (get-in (ticket-row w) [:data :shelved_because])))))))

(deftest a-red-under-the-round-ceiling-returns-the-ticket-to-the-queue
  (let [w (ticket-world {:rounds_per_change 6})]
    (seat-invokes! w "submit" {:why a-long-sentence})
    (checks-red! w nil)
    (is (= "failing" (name (:state (first (changes-of (:eng w)))))))
    (is (= "open" (ticket-state w)))
    (is (= :return (:action (last-ticket-move w))))
    (is (nil? (get-in (first (changes-of (:eng w))) [:data :stall_reason])))))

;; ── a stuck change does not loop its seat (ticket 6bdaf6fe) ────────────
;;
;; A TICKET LEFT OPEN BESIDE A STUCK CHANGE WAS HANDED TO THE SEAT EVERY
;; WAKE, and every wake could only say it was stuck. So the stall sends
;; the ticket to draft, the walk leaves out a ticket whose change is
;; stuck, and a person's unstick puts a pull request back under review
;; where the passes read it.

(defn- force-ticket-state!
  "The ticket stands in `state`, as prod's did before the stall moved it."
  [w state]
  (let [st (:storage (:eng w))
        id (str (:id (:ticket w)))]
    (store/with-tx st
      (fn [tx]
        (let [row (store/load-row st tx :ticket id {})]
          (store/save-row! st tx :ticket
                           (assoc row :state state
                                  :version (inc (long (:version row))))
                           (:version row)))))))

(deftest a-stall-sends-the-ticket-back-to-draft
  (let [w (ticket-world)
        _ (seat-invokes! w "submit" {:why a-long-sentence})
        stalled (seat-invokes! w "stall" {:why a-stall-sentence})
        m (last-ticket-move w)]
    (is (false? (:isError stalled)) (text-of stalled))
    (is (= "draft" (ticket-state w))
        "the seat could not build it as written: a person grooms it again")
    (is (= :shelve (:action m)))
    (is (= "in_review" (name (:from-state m))))
    (is (empty? (get-in (sit-again! w) [:walk :rows]))
        "a draft is in no seat's walk")))

(deftest a-stall-s-reason-is-readable-on-the-change-and-the-ticket
  ;; ticket b6c8ea04: the stall's sentence was kept only in the log
  (let [w (ticket-world)
        stalled (seat-invokes! w "stall" {:why a-stall-sentence})
        change #(first (changes-of (:eng w)))
        row (change)]
    (is (false? (:isError stalled)) (text-of stalled))
    (is (= a-stall-sentence (get-in row [:data :stall_reason])))
    (is (some? (get-in row [:data :stalled_at])))
    (is (not (str/blank? (str (get-in row [:data :stalled_by])))))
    (is (= a-stall-sentence (get-in (ticket-row w) [:data :shelved_because]))
        "the shelved ticket carries the same sentence")
    (testing "the groom's answer names it"
      (let [res (person-moves-ticket! w :groom)]
        (is (= a-stall-sentence
               (get-in (:row res) [:data :shelved_because])))))
    (testing "the groom's rework clears it from the change"
      (is (= "open" (name (:state (change)))))
      (is (nil? (get-in (change) [:data :stall_reason]))))))

(deftest an-unstick-clears-the-stall-s-reason
  (let [w (ticket-world)
        id (get-in (:answer w) [:change :id])
        _ (seat-invokes! w "stall" {:why a-stall-sentence})]
    (is (= a-stall-sentence
           (get-in (first (changes-of (:eng w))) [:data :stall_reason])))
    (inv/invoke! (:eng w) :change id :unstick {} {:principal person})
    (let [row (first (changes-of (:eng w)))]
      (is (= "open" (name (:state row))))
      (is (nil? (get-in row [:data :stall_reason])))
      (is (nil? (get-in row [:data :stalled_at])))
      (is (nil? (get-in row [:data :stalled_by]))))))

(deftest a-walk-with-only-a-stuck-change-ticket-answers-no-row
  (let [w (ticket-world)
        stalled (seat-invokes! w "stall" {:why a-stall-sentence})
        _ (force-ticket-state! w :open)
        answer (sit-again! w)]
    (is (false? (:isError stalled)) (text-of stalled))
    (is (= "open" (ticket-state w)))
    (is (= "stuck" (name (:state (first (changes-of (:eng w)))))))
    (is (empty? (get-in answer [:walk :rows]))
        "the ticket beside a stuck change is left out like a claimed row")
    (let [withheld (get-in answer [:walk :withheld])]
      (is (= [(str (:id (:ticket w)))] (mapv :id withheld))
          "the sit answers the withheld row rather than an empty list")
      (is (re-find #"stuck" (str (:reason (first withheld))))
          "and says why it was held back"))))

;; ── a ticket's ending closes its unmerged changes (ticket 458d65c5) ──

(defn- change-by-id [w id]
  (store/with-tx (:storage (:eng w))
    (fn [tx] (store/load-row (:storage (:eng w)) tx :change (str id) {}))))

(deftest dropping-a-ticket-closes-its-stuck-change
  (let [w (ticket-world)
        change-id (get-in (:answer w) [:change :id])
        stalled (seat-invokes! w "stall" {:why a-stall-sentence})]
    (is (false? (:isError stalled)) (text-of stalled))
    (is (= "stuck" (name (:state (change-by-id w change-id)))))
    (end-ticket! w (str (:id (:ticket w))) :drop)
    (is (= "dropped" (ticket-state w)))
    (is (= "closed" (name (:state (change-by-id w change-id))))
        "the drop closes the change it left stuck")
    (is (= "ticket dropped: Ended for the test."
           (get-in (change-by-id w change-id) [:data :superseded_by])))))

(deftest completing-a-ticket-closes-its-other-unmerged-changes
  (testing "a person's complete closes the change it left open"
    (let [w (ticket-world)
          change-id (get-in (:answer w) [:change :id])]
      (end-ticket! w (str (:id (:ticket w))) :complete)
      (is (= "closed" (name (:state (change-by-id w change-id)))))
      (is (= "ticket done: Ended for the test."
             (get-in (change-by-id w change-id) [:data :superseded_by])))))
  (testing "a merge closes the other change born from its ticket, not itself"
    (let [w (ticket-world)
          url (submitted-and-adopted! w 85)
          merged-id (get-in (:answer w) [:change :id])
          other (:row (inv/create! (:eng w) :change
                                   {:change_id "github:ckopsa/waymark#86"
                                    :repository a-repository
                                    :head_branch "bench/another-try"
                                    :born_from (str "ticket:" (:id (:ticket w)))}
                                   {:principal mirror/source-principal}))]
      (mirror-moves-change! w :merge nil)
      (is (landed-with? w url))
      (is (= "merged" (name (:state (change-by-id w merged-id)))))
      (is (= "closed" (name (:state (change-by-id w (:id other))))))
      (is (= url (get-in (change-by-id w (:id other)) [:data :superseded_by]))
          "and it names the pull request that merged"))))

;; ── a landing whose `opened` event never came (ticket 53319e32) ─────

(defn- unopened-read!
  "The bench's feedback scripted for the change's own branch, merged
  over `feedback`, and the round's landing read `n` run. Answers the
  change."
  [w n feedback]
  (let [eng (:eng w)
        id (str (get-in (:answer w) [:change :id]))
        branch (str (get-in (change-by-id w id) [:data :head_branch]))]
    (answer! (:state w) "bench__feedback"
             (merge {:repo a-repository :branch branch
                     :landing {:state "succeeded"} :pull_request nil}
                    feedback))
    (is (= "done" (run-read! eng (bench/schedule-landing-read!
                                  eng id n ((:now-fn eng))))))
    (doors/drain! eng)
    (change-by-id w id)))

(deftest a-landing-read-gives-an-unopened-change-its-number
  (let [w (ticket-world)
        url "https://github.com/ckopsa/waymark/pull/88"]
    (seat-invokes! w "submit" {:why a-long-sentence})
    (is (nil? (get-in (change-by-id w (get-in (:answer w) [:change :id]))
                      [:data :number])))
    (let [row (unopened-read! w 1 {:pull_request {:number 88 :state "open"
                                                  :head a-head :url url}})]
      (is (= "submitted" (name (:state row))))
      (is (= 88 (get-in row [:data :number])))
      (is (= (str "github:" a-repository "#88") (get-in row [:data :change_id])))
      (is (= url (get-in row [:data :url])))
      (is (some #{(pr-kind/external-id a-repository 88)}
                (pr-kind/open-pull-requests (:eng w)))
          "the pull_request discovery now finds it, for its `opened` advance"))))

(deftest a-forge-beat-gives-an-unopened-change-its-number
  (testing "its `opened` event and its landing read both lost across a
            restart, the next beat numbers it (ticket dae9c496)"
    (let [w (ticket-world)
          eng (:eng w)
          url "https://github.com/ckopsa/waymark/pull/89"
          _ (seat-invokes! w "submit" {:why a-long-sentence})
          id (str (get-in (:answer w) [:change :id]))
          branch (str (get-in (change-by-id w id) [:data :head_branch]))
          feedback {:repo a-repository :branch branch
                    :landing {:state "succeeded"} :pull_request nil}]
      (answer! (:state w) "bench__feedback" feedback)
      (forge/adopt-pass! eng {} (fn [& _]))
      (doors/drain! eng)
      (let [row (change-by-id w id)]
        (is (= "submitted" (name (:state row))))
        (is (nil? (get-in row [:data :number])))
        (is (nil? (get-in row [:data :unadopted_since]))
            "a bench that names no pull request is not read by the beat"))
      (answer! (:state w) "bench__feedback"
               (assoc feedback :pull_request {:number 89 :state "open"
                                              :head a-head :url url}))
      (forge/adopt-pass! eng {} (fn [& _]))
      (doors/drain! eng)
      (let [row (change-by-id w id)]
        (is (= "submitted" (name (:state row))))
        (is (= 89 (get-in row [:data :number])))
        (is (= (str "github:" a-repository "#89") (get-in row [:data :change_id])))
        (is (some #{(pr-kind/external-id a-repository 89)}
                  (pr-kind/open-pull-requests eng))
            "the discovery mirrors it, so its mergeability and checks are read")))))

(deftest a-landing-read-stops-a-round-that-opened-no-pull-request
  (testing "the first read stamps it, and the second sticks it"
    (let [w (ticket-world)]
      (seat-invokes! w "submit" {:why a-long-sentence})
      (let [row (unopened-read! w 1 {})]
        (is (= "submitted" (name (:state row))))
        (is (some? (get-in row [:data :unadopted_since])))
        (is (some? (get-in row [:data :landing_read_at]))
            "so the round is read once more"))
      (let [row (unopened-read! w 2 {})]
        (is (= "stuck" (name (:state row))))
        (is (= ["no pull request"] (get-in row [:data :failing_checks]))))))
  (testing "its ticket ended, it closes without a pull request"
    (let [w (ticket-world)]
      (seat-invokes! w "submit" {:why a-long-sentence})
      (force-ticket-state! w :dropped)
      (let [row (unopened-read! w 1 {})]
        (is (= "closed" (name (:state row))))
        (is (str/includes? (str (get-in row [:data :superseded_by]))
                           "never opened a pull request"))))))

(deftest a-sit-never-hands-back-a-change-of-an-ended-ticket
  (let [w (ticket-world)
        change-id (str (get-in (:answer w) [:change :id]))
        ticket-id (str (:id (:ticket w)))
        _ (seat-invokes! w "stall" {:why a-stall-sentence})
        ;; a leftover: the ticket ended before an ending closed its changes
        _ (force-ticket-state! w :dropped)
        seat-row (assoc-in (:seat w) [:data :instructions] "Build it.")
        k (seats/hold-fire-key! (:eng w) seat-row ((:now-fn (:eng w)))
                                (str "Resolve change " change-id " and stop."))
        answer (doc-of (call! (:h w) (:sid w) "waymark_sit"
                              {:key k :seat "bench-seat"}))]
    (is (= "stuck" (name (:state (change-by-id w change-id)))))
    (is (false? (seats/named-beside-a-live-change? (:eng w) "ticket" ticket-id)))
    (is (empty? (get-in answer [:walk :rows]))
        "the fire names the leftover, and the sit hands nothing")))

(deftest a-sit-woken-by-its-own-failing-change-is-handed-that-ticket-to-fix
  (let [w (ticket-world)
        change-id (str (get-in (:answer w) [:change :id]))
        ticket-id (str (:id (:ticket w)))
        _ (submitted-and-adopted! w 91)
        _ (mirror-moves-change! w :fail {:failing_checks ["gate"]})
        ;; the ticket under review while its change is red, as prod's
        ;; was when a new failing head woke the seat (ticket c91b3af9)
        _ (force-ticket-state! w :in_review)
        seat-row (assoc-in (:seat w) [:data :instructions] "Build it.")
        k (seats/hold-fire-key! (:eng w) seat-row ((:now-fn (:eng w)))
                                (wire/write-json {:kind "change" :id change-id
                                                  :action "observe_failing"}))
        answer (doc-of (call! (:h w) (:sid w) "waymark_sit"
                              {:key k :seat "bench-seat"}))
        row (first (get-in answer [:walk :rows]))]
    (is (= "failing" (name (:state (change-by-id w change-id)))))
    (is (= ticket-id (:id row)) "the failing change's ticket comes first")
    (is (= "failing_change" (:why row)))
    (is (= change-id (:change row)))
    (is (= 91 (:pr row)))
    (testing "a failing change whose ticket the seat cannot fix marks nothing"
      (is (nil? (seats/failing-change-mark
                 (:eng w)
                 {:data {:walk "ticket" :name "another-seat"
                         :scope [{:kind "ticket" :actions ["ungroom"]}]}}
                 change-id))))))

(deftest the-sweep-closes-leftovers-and-leaves-live-ones
  (let [w (ticket-world)
        eng (:eng w)
        leftover-id (get-in (:answer w) [:change :id])
        _ (seat-invokes! w "stall" {:why a-stall-sentence})
        _ (force-ticket-state! w :dropped)
        live-ticket (:row (inv/create! eng :ticket
                                       {:title "Keep the live one"
                                        :type "feature"
                                        :repo a-repository}
                                       {:principal person}))
        live (:row (inv/create! eng :change
                                {:change_id (str "ticket:" (:id live-ticket))
                                 :repository a-repository
                                 :head_branch "bench/live-one"
                                 :born_from (str "ticket:" (:id live-ticket))}
                                {:principal mirror/source-principal}))]
    (is (= 1 (forge/sweep-ended-tickets! eng (fn [& _]))))
    (is (= "closed" (name (:state (change-by-id w leftover-id)))))
    (is (str/starts-with? (str (get-in (change-by-id w leftover-id)
                                       [:data :superseded_by]))
                          "ticket dropped"))
    (is (= "open" (name (:state (change-by-id w (:id live)))))
        "a live ticket's change is left")
    (is (= 0 (forge/sweep-ended-tickets! eng (fn [& _])))
        "a second sweep finds nothing")))

(deftest the-sweep-closes-a-readers-change-and-leaves-its-draft-ticket
  (testing "a seat that only reads the change kind"
    (let [st (state)
          eng (fresh-engine st)
          w {:eng eng}
          _ (a-policy! eng {})
          ticket (:row (inv/create! eng :ticket
                                    {:title "Judge this draft"
                                     :type "feature"
                                     :repo a-repository}
                                    {:principal person}))
          _ (open-seat! eng {:name "draft-judge"
                             :scope [{:kind "ticket" :actions ["groom"]}
                                     {:kind "change" :actions []}]
                             :walk "ticket"})
          minted (fn [author branch]
                   (:row (inv/create! eng :change
                                      (cond-> {:change_id (str "ticket:" branch)
                                               :repository a-repository
                                               :head_branch (str "bench/" branch)
                                               :born_from (str "ticket:" (:id ticket))}
                                        author (assoc :author author))
                                      {:principal mirror/source-principal})))
          readers (minted "draft-judge" (str (:id ticket)))
          unknown (minted "ckopsa" "a-login")
          unsigned (minted nil "no-author")]
      (is (= 1 (forge/sweep-reader-changes! eng (fn [& _]))))
      (is (= "closed" (name (:state (change-by-id w (:id readers))))))
      (is (str/includes? (str (get-in (change-by-id w (:id readers))
                                      [:data :superseded_by]))
                         "draft-judge")
          "the reason names the seat and the rule")
      (is (= "draft" (name (:state (ticket-by-id w (str (:id ticket))))))
          "its ticket is a live draft and is not moved")
      (is (= "open" (name (:state (change-by-id w (:id unknown)))))
          "an author that names no seat is left")
      (is (= "open" (name (:state (change-by-id w (:id unsigned))))))
      (is (= 0 (forge/sweep-reader-changes! eng (fn [& _])))
          "a second sweep finds nothing")))
  (testing "a code seat's change is left"
    (let [w (ticket-world)
          change-id (get-in (:answer w) [:change :id])]
      (is (= 0 (forge/sweep-reader-changes! (:eng w) (fn [& _]))))
      (is (= "open" (name (:state (change-by-id w change-id))))))))

(deftest the-sweep-closes-an-abandoned-change-and-keeps-a-live-one
  (let [later (.plusSeconds (java.time.Instant/now) (* 2 24 60 60))]
    (testing "a draft ticket's change, a task's and one born from no row"
      (let [st (state)
            eng (fresh-engine st)
            w {:eng eng}
            _ (a-policy! eng {})
            ticket (:row (inv/create! eng :ticket
                                      {:title "Restate this one"
                                       :type "feature"
                                       :repo a-repository}
                                      {:principal person}))
            born (str "ticket:" (:id ticket))
            minted (fn [change-id branch born-from]
                     (:row (inv/create! eng :change
                                        (cond-> {:change_id change-id
                                                 :repository a-repository
                                                 :head_branch (str "bench/" branch)}
                                          born-from (assoc :born_from born-from))
                                        {:principal mirror/source-principal})))
            abandoned (minted born "abandoned" born)
            dirty (minted "ticket:dirty" "dirty" born)
            _ (bench/mark-row! eng :change (str (:id dirty))
                               {:worktree_dirty 2} #{})
            tasked (minted "task:01HZQ7NOSUCHR0W4V5X6Y7Z8" "tasked"
                           "task:01HZQ7NOSUCHR0W4V5X6Y7Z8")
            orphan (minted "task:01HZQ7NOSUCHR0W4V5X6Y7Z9" "orphan" nil)]
        (is (= 2 (forge/sweep-reader-changes! eng (fn [& _]))))
        (is (= "closed" (name (:state (change-by-id w (:id tasked))))))
        (is (= "closed" (name (:state (change-by-id w (:id orphan))))))
        (is (= "open" (name (:state (change-by-id w (:id abandoned)))))
            "a ticket in draft for less than a day keeps its change")
        (is (= 1 (forge/sweep-reader-changes! eng (fn [& _]) later)))
        (is (= "closed" (name (:state (change-by-id w (:id abandoned))))))
        (is (str/includes? (str (get-in (change-by-id w (:id abandoned))
                                        [:data :superseded_by]))
                           "for more than a day")
            "the reason names the rule")
        (is (= "open" (name (:state (change-by-id w (:id dirty)))))
            "a change with edits in its worktree is kept")
        (is (= "draft" (name (:state (ticket-by-id w (str (:id ticket))))))
            "the ticket is not moved")
        (is (= 0 (forge/sweep-reader-changes! eng (fn [& _]) later))
            "a second sweep finds nothing")))
    (testing "an open ticket's change is kept however old"
      (let [w (ticket-world)
            change-id (get-in (:answer w) [:change :id])]
        (is (= 0 (forge/sweep-reader-changes! (:eng w) (fn [& _]) later)))
        (is (= "open" (name (:state (change-by-id w change-id)))))))))

(deftest deferring-a-ticket-folds-its-empty-change
  ;; ticket 54262331: a deferred ticket's change sat open, built nothing
  (let [defer! (fn [w]
                 (let [id (str (:id (:ticket w)))]
                   (inv/invoke! (:eng w) :ticket id :defer
                                {:defer_until "2027-01-15"}
                                {:principal person
                                 :if-match (inv/etag :ticket id
                                                     (:version (ticket-row w)))})))]
    (testing "an empty open change folds in the defer's own move"
      (let [w (ticket-world)
            change-id (str (get-in (:answer w) [:change :id]))
            _ (bench/mark-row! (:eng w) :change change-id {:worktree_dirty 0} #{})]
        (defer! w)
        (is (= "deferred" (ticket-state w)))
        (is (= "closed" (name (:state (change-by-id w change-id)))))
        (is (str/includes? (str (get-in (change-by-id w change-id)
                                        [:data :superseded_by]))
                           "deferred"))))
    (testing "a change with edits is left alone"
      (let [w (ticket-world)
            change-id (str (get-in (:answer w) [:change :id]))
            _ (bench/mark-row! (:eng w) :change change-id {:worktree_dirty 2} #{})]
        (defer! w)
        (is (= "deferred" (ticket-state w)))
        (is (= "open" (name (:state (change-by-id w change-id)))))))
    (testing "a change with a pull request is left alone"
      (let [w (ticket-world)
            change-id (str (get-in (:answer w) [:change :id]))
            _ (bench/mark-row! (:eng w) :change change-id
                               {:worktree_dirty 0 :number 77} #{})]
        (defer! w)
        (is (= "deferred" (ticket-state w)))
        (is (= "open" (name (:state (change-by-id w change-id)))))))
    (testing "the sweep folds one left beside a ticket deferred before"
      (let [w (ticket-world)
            change-id (str (get-in (:answer w) [:change :id]))
            _ (bench/mark-row! (:eng w) :change change-id {:worktree_dirty 0} #{})]
        (force-ticket-state! w :deferred)
        (is (= 1 (forge/sweep-reader-changes! (:eng w) (fn [& _]))))
        (is (= "closed" (name (:state (change-by-id w change-id)))))
        (is (= "deferred" (ticket-state w)) "the ticket is not moved")))))

(deftest a-stall-that-built-nothing-folds-its-change
  ;; ticket 35cc04ea: a no-PR, no-edit stall waited on a person's close
  (testing "a clean stall with no pull request folds and shelves"
    (let [w (ticket-world)
          change-id (get-in (:answer w) [:change :id])
          _ (seat-invokes! w "stall" {:why a-stall-sentence})
          _ (swap! (:state w) update-in [:answers "bench__status"]
                   assoc :dirty 0 :paths [])]
      (is (= "stuck" (name (:state (change-by-id w change-id)))))
      (is (= 1 (forge/sweep-reader-changes! (:eng w) (fn [& _]))))
      (is (= "closed" (name (:state (change-by-id w change-id)))))
      (is (str/includes? (str (get-in (change-by-id w change-id)
                                      [:data :superseded_by]))
                         a-stall-sentence)
          "the close names the stall's sentence")
      (is (= "draft" (name (:state (ticket-row w)))))
      (is (= a-stall-sentence (get-in (ticket-row w) [:data :shelved_because])))
      (is (= 0 (forge/sweep-reader-changes! (:eng w) (fn [& _])))
          "a second sweep finds nothing")))
  (testing "a stall with a pull request stays stuck"
    (let [w (ticket-world)
          change-id (get-in (:answer w) [:change :id])
          _ (seat-invokes! w "stall" {:why a-stall-sentence})
          _ (bench/mark-row! (:eng w) :change (str change-id) {:number 41} #{})]
      (is (= 0 (forge/sweep-reader-changes! (:eng w) (fn [& _]))))
      (is (= "stuck" (name (:state (change-by-id w change-id)))))))
  (testing "a stall with edits stays stuck"
    (let [w (ticket-world)
          change-id (get-in (:answer w) [:change :id])
          _ (seat-invokes! w "stall" {:why a-stall-sentence})
          _ (bench/mark-row! (:eng w) :change (str change-id)
                             {:worktree_dirty 2} #{})]
      (is (= 0 (forge/sweep-reader-changes! (:eng w) (fn [& _]))))
      (is (= "stuck" (name (:state (change-by-id w change-id)))))))
  (testing "a stall whose branch the bench refuses stays stuck"
    (let [w (ticket-world)
          change-id (get-in (:answer w) [:change :id])
          _ (seat-invokes! w "stall" {:why a-stall-sentence})
          _ (swap! (:state w) assoc-in [:answers "bench__status"]
                   {:refused "no_worktree"})]
      (is (= 0 (forge/sweep-reader-changes! (:eng w) (fn [& _]))))
      (is (= "stuck" (name (:state (change-by-id w change-id))))))))

(deftest a-wake-counts-no-walk-for-a-ticket-whose-change-is-stuck
  (let [w (ticket-world)
        stalled (seat-invokes! w "stall" {:why a-stall-sentence})
        _ (force-ticket-state! w :open)
        eng (:eng w)
        seat (:seat w)]
    (is (false? (:isError stalled)) (text-of stalled))
    (is (contains? (seats/stuck-walk-rows eng "ticket")
                   (str (:id (:ticket w)))))
    (is (contains? (seats/unwalkable-rows eng seat nil)
                   (str (:id (:ticket w))))
        "the wakes leave the ticket out as the sit does")
    (is (= 0 (#'wakes/walk-count eng seat))
        "so a groom or a count wake reads the walk as empty")
    (is (true? (#'wakes/empty-walk? eng seat)))
    (is (= 0 (#'wakes/entry-count eng seat {:kind "ticket" :at_least 1
                                             :filter {:state "open"}}))
        "a count entry under a filter of its own leaves the ticket out too")))

;; ── a submitted round is not walked twice (ticket 60c2ec22) ────────────

(deftest a-ticket-stuck-from-submitted-is-never-walked
  (let [w (ticket-world)
        _ (seat-invokes! w "submit" {:why a-long-sentence})
        stalled (seat-invokes! w "stall" {:why a-stall-sentence})
        _ (force-ticket-state! w :open)
        answer (sit-again! w)]
    (is (false? (:isError stalled)) (text-of stalled))
    (is (= "stuck" (name (:state (first (changes-of (:eng w)))))))
    (is (empty? (get-in answer [:walk :rows]))
        "a change stuck from submitted leaves its ticket out as well")))

(deftest a-ticket-whose-change-is-submitted-is-not-walked-again
  (let [w (ticket-world)
        submitted (seat-invokes! w "submit" {:why a-long-sentence})
        _ (force-ticket-state! w :open)
        answer (sit-again! w)]
    (is (false? (:isError submitted)) (text-of submitted))
    (is (= "submitted" (name (:state (first (changes-of (:eng w)))))))
    (is (empty? (get-in answer [:walk :rows]))
        "a round in review is not handed to a second run of the seat")))

;; ── a wake naming it fires nothing (ticket f595c27e) ─────────────────

(defn- close-sittings!
  "Every open sitting of the seat stands closed, so no damper holds the
  wake and the branch under test is the one that answers."
  [eng seat-id]
  (let [st (:storage eng)]
    (store/with-tx st
      (fn [tx]
        (doseq [row (store/query-rows st tx :sitting
                                      {:seat (str seat-id) :state :open}
                                      {:limit 20})]
          (store/save-row! st tx :sitting
                           (assoc row :state :closed
                                  :version (inc (long (:version row))))
                           (:version row)))))))

(defn- force-ticket-repo!
  "The ticket names `repo`, as a groomer's restatement would."
  [w repo]
  (let [st (:storage (:eng w))
        id (str (:id (:ticket w)))]
    (store/with-tx st
      (fn [tx]
        (let [row (store/load-row st tx :ticket id {})]
          (store/save-row! st tx :ticket
                           (-> row
                               (assoc-in [:data :repo] repo)
                               (assoc :version (inc (long (:version row)))))
                           (:version row)))))))

(defn- seat-fire-moves [eng seat-id]
  (filterv #(= :fire (:action %))
           (store/with-tx (:storage eng)
             (fn [tx]
               (store/transitions (:storage eng) tx
                                  {:kind :seat :resource-id (str seat-id)}
                                  {})))))

(deftest a-transition-wake-naming-a-ticket-open-beside-a-submitted-change-fires-nothing
  (let [w (ticket-world)
        eng (:eng w)
        seat-id (str (:id (:seat w)))
        ticket-id (str (:id (:ticket w)))
        submitted (seat-invokes! w "submit" {:why a-long-sentence})
        _ (force-ticket-state! w :open)
        _ (close-sittings! eng seat-id)
        _ (inv/create! eng :runner_link
                       {:provider "claude_routine"
                        :fire_url (str "https://api.anthropic.com/v1/claude_code"
                                       "/routines/trig_benchseat/fire")
                        :fire_token "rk-test-benchseat-0123456789abcdef"
                        :pools [{:kind "schedule"
                                 :id (str (:id (schedules/schedule-for-seat eng seat-id)))}]}
                       {:principal person})
        fire (schedules/fake-fire)
        woke (#'wakes/wake-seat! (assoc eng :fire-adapter fire)
              {:id seat-id :interval 3600 :max-open 1}
              {:id "groom-beside-a-submitted-change" :kind :ticket
               :resource-id ticket-id :action :groom}
              ((:now-fn eng))
              {:text (str "{\"kind\":\"ticket\",\"id\":\"" ticket-id "\"}")})]
    (is (false? (:isError submitted)) (text-of submitted))
    (is (= "open" (ticket-state w)))
    (is (= "submitted" (name (:state (first (changes-of eng))))))
    (is (true? (seats/named-open-beside-a-submitted-change?
                eng "ticket" ticket-id))
        "the ticket stands open beside its submitted change")
    (is (not woke) "the wake answers that no fire went out")
    (is (empty? (seat-fire-moves eng seat-id))
        "the seat's fire door was never taken")
    (is (empty? (schedules/fires fire)))
    (is (not (get-in (schedules/schedule-for-seat eng seat-id)
                     [:data :wake_pending]))
        "withheld, not damped: nothing is left pending for a release")
    (is (= ticket-id (get-in (schedules/schedule-for-seat eng seat-id)
                             [:data :last_withheld_wake]))
        "the withhold-by-name branch stamps the row it withheld, which the empty-walk branch does not")
    (testing "a submitted change in another repository does not withhold"
      (force-ticket-repo! w "ckopsa/elsewhere")
      (is (false? (seats/named-open-beside-a-submitted-change?
                   eng "ticket" ticket-id))
          "only a change in the ticket's own repository counts"))))

(deftest a-submit-on-a-submitted-clean-worktree-says-it-is-already-submitted
  (let [w (ticket-world)
        _ (seat-invokes! w "submit" {:why a-long-sentence})
        _ (answer! (:state w) "bench__status"
                   {:repo a-repository :branch "waymark/one" :head a-head
                    :base "main" :base_head a-head :dirty 0 :paths []
                    :ahead 1 :behind 0
                    :landing {:state "running" :head a-head}})
        r (seat-invokes! w "submit" {:why a-long-sentence})]
    (is (true? (:isError r)))
    (is (str/includes? (text-of r) "already submitted"))
    (is (not (str/includes? (text-of r) "stall door"))
        "a round in review is not stalled")
    (is (= "submitted" (name (:state (first (changes-of (:eng w)))))))))

(deftest an-unstick-puts-a-pull-request-back-under-review
  (let [w (ticket-world)
        _ (submitted-and-adopted! w 87)
        id (get-in (:answer w) [:change :id])
        _ (mirror-moves-change! w :stick {:why "gate went red on the last round"
                                          :failing_checks ["gate"]})]
    (is (thrown? Exception
                 (inv/invoke! (:eng w) :change id :unstick {}
                              {:principal person}))
        "`open` is read by neither the failing pass nor the merge pass")
    (inv/invoke! (:eng w) :change id :unstick_submitted {}
                 {:principal person})
    (let [row (first (changes-of (:eng w)))]
      (is (= "submitted" (name (:state row)))
          "the change is back where its pull request is")
      (is (zero? (long (get-in row [:data :rounds])))
          "and the rounds start again")
      (is (nil? (get-in row [:data :failing_checks]))))
    (is (= "draft" (ticket-state w))
        "the stick shelved the ticket, and a draft stays a draft for a person to groom")))

(deftest an-unstick-with-no-pull-request-lands-in-open
  (let [w (ticket-world)
        id (get-in (:answer w) [:change :id])
        _ (seat-invokes! w "stall" {:why a-stall-sentence})]
    (is (thrown? Exception
                 (inv/invoke! (:eng w) :change id :unstick_submitted {}
                              {:principal person}))
        "there is no pull request to go back to")
    (inv/invoke! (:eng w) :change id :unstick {} {:principal person})
    (is (= "open" (name (:state (first (changes-of (:eng w)))))))))

(deftest an-unstick-after-the-pull-request-merged-reads-its-landing-to-merged
  ;; ticket bb8ac973: the pull request merged while its change stood
  ;; stuck, and the mirror's row read it with no `merged` advance. The
  ;; unstick's landing read finds it merged, with no GitHub event.
  (let [w (ticket-world)
        eng (:eng w)
        url (submitted-and-adopted! w 89)
        id (str (get-in (:answer w) [:change :id]))
        pr-id (str (:id (:row (inv/create! eng :pull_request
                                           {:external_id "ckopsa/waymark#89"}
                                           {:principal wm-mirror/system-observer
                                            :mint? true}))))
        _ (mirror-moves-change! w :link {:pull_request pr-id})
        _ (mirror-moves-change! w :stick {:why "gate went red on the last round"
                                          :failing_checks ["gate"]})
        st (:storage eng)]
    (store/with-tx st
      (fn [tx]
        (let [row (store/load-row st tx :pull_request pr-id {})]
          (store/save-row! st tx :pull_request
                           (-> row
                               (assoc-in [:data :gh_state] "merged")
                               (assoc :version (inc (long (:version row)))))
                           (:version row)))))
    (inv/invoke! eng :change id :unstick_submitted {} {:principal person})
    (doors/drain! eng)
    (let [w (assoc w :change {:id id})]
      (bench/landing-read-wake! eng (last-move w))
      (is (= "unstick_submitted" (some-> (:action (last-move w)) name)))
      (is (= "done" (run-read! eng (due-read w))) "its landing read is scheduled and runs")
      (doors/drain! eng)
      (is (= "landing_read" (some-> (:action (last-move w)) name)))
      (is (= "merged" (name (:state (first (changes-of eng))))))
      (is (= "done" (ticket-state w)) "the ticket lands with its change")
      (is (str/includes? (str (get-in (ticket-row w) [:data :close_reason])) url)))))

(deftest a-lost-merge-event-still-merges-its-change-in-one-forge-pass
  ;; ticket 66aa557d: the pull request merged and its row reads merged,
  ;; but the change never heard the `merged` advance and stood
  ;; submitted. The next forge pass's merged pass merges it.
  (let [w (ticket-world)
        eng (:eng w)
        url (submitted-and-adopted! w 90)
        pr-id (str (:id (:row (inv/create! eng :pull_request
                                           {:external_id "ckopsa/waymark#90"}
                                           {:principal wm-mirror/system-observer
                                            :mint? true}))))
        _ (mirror-moves-change! w :link {:pull_request pr-id})
        st (:storage eng)]
    (store/with-tx st
      (fn [tx]
        (let [row (store/load-row st tx :pull_request pr-id {})]
          (store/save-row! st tx :pull_request
                           (-> row
                               (assoc-in [:data :gh_state] "merged")
                               (assoc :version (inc (long (:version row)))))
                           (:version row)))))
    (is (= "submitted" (name (:state (first (changes-of eng))))))
    (forge/merged-pass! eng {} (fn [& _]))
    (doors/drain! eng)
    (is (= "merged" (name (:state (first (changes-of eng))))))
    (is (= "done" (ticket-state w)) "the ticket lands with its change")
    (is (str/includes? (str (get-in (ticket-row w) [:data :close_reason])) url))
    (forge/merged-pass! eng {} (fn [& _]))
    (is (= "merged" (name (:state (first (changes-of eng)))))
        "a merged change is no longer live, so a second pass moves nothing")))

;; ── the ticket puts a stuck pull request back under review (ticket 4363c63b)
;;
;; A seat stalls a change whose pull request went red or conflicted, and
;; the stall shelves its ticket. The groom, unblock or resume that puts
;; the ticket back in the queue puts that pull request back under
;; review in the same transaction, where the next forge pass reads it.

(defn- stalled-with-a-pull-request!
  [w number]
  (submitted-and-adopted! w number)
  (let [stalled (seat-invokes! w "stall" {:why a-stall-sentence})]
    (is (false? (:isError stalled)) (text-of stalled))
    (is (= "stuck" (name (:state (first (changes-of (:eng w)))))))))

(defn- change-state [w] (name (:state (first (changes-of (:eng w))))))

(def ^:private a-conflict
  {:failing_checks ["merge-conflict"]
   :conflicts ["factory10/src/factory10/resources/ticket.clj"]})

(defn- back-under-review-and-red? [w]
  (let [row (first (changes-of (:eng w)))]
    (is (= "submitted" (name (:state row)))
        "the ticket's move put the pull request back under review")
    (is (zero? (long (get-in row [:data :rounds]))))
    (is (nil? (get-in row [:data :failing_checks])))
    (is (= "in_review" (ticket-state w))
        "and its follow-up sent the ticket out for review with it")
    (mirror-moves-change! w :fail a-conflict)
    (let [row (first (changes-of (:eng w)))]
      (is (= "failing" (name (:state row)))
          "the next forge pass reads the conflict and sends it to the seat")
      (is (= (:conflicts a-conflict) (get-in row [:data :conflicts]))))))

(deftest a-groom-puts-a-stuck-pull-request-back-under-review
  (let [w (ticket-world)]
    (stalled-with-a-pull-request! w 91)
    (person-moves-ticket! w :groom)
    (back-under-review-and-red? w)))

(deftest a-groom-on-a-red-head-sends-the-change-back-to-the-seat
  ;; ticket b7466585: the pull request's checks are already red at the
  ;; change's head, so no new `checks_red` comes; the groom's rework
  ;; lands the change `failing` and the seat walks it with no push
  (let [w (ticket-world)
        eng (:eng w)
        _ (submitted-and-adopted! w 87)
        pr-id (str (:id (:row (inv/create! eng :pull_request
                                           {:external_id "ckopsa/waymark#87"}
                                           {:principal wm-mirror/system-observer
                                            :mint? true}))))
        _ (mirror-moves-change! w :link {:pull_request pr-id})
        head (get-in (first (changes-of eng)) [:data :head_sha])
        st (:storage eng)]
    (store/with-tx st
      (fn [tx]
        (let [row (store/load-row st tx :pull_request pr-id {})]
          (store/save-row! st tx :pull_request
                           (-> row
                               (update :data assoc :checks_verdict "red"
                                       :checks_head head :failing_checks ["gate"])
                               (assoc :version (inc (long (:version row)))))
                           (:version row)))))
    (let [stalled (seat-invokes! w "stall" {:why a-stall-sentence})]
      (is (false? (:isError stalled)) (text-of stalled)))
    (is (= "stuck" (change-state w)))
    (person-moves-ticket! w :groom)
    (let [row (first (changes-of eng))]
      (is (= "failing" (name (:state row)))
          "the red head sends the change back to the seat with no new push")
      (is (zero? (long (get-in row [:data :rounds]))))
      (is (= ["gate"] (get-in row [:data :failing_checks]))))
    (is (= "open" (ticket-state w)) "the ticket stays in the queue beside it")
    (is (= "failing" (get-in (sit-again! w) [:change :state]))
        "and the next sit hands the seat its red change")))

(deftest an-unblock-puts-a-stuck-pull-request-back-under-review
  (let [w (ticket-world)
        _ (stalled-with-a-pull-request! w 92)
        blocker (:row (inv/create! (:eng w) :ticket
                                   {:title "The blocker" :type "task"
                                    :repo a-repository}
                                   {:principal person}))]
    (force-ticket-state! w :open)
    (inv/invoke! (:eng w) :ticket (str (:id (:ticket w))) :block
                 {:blocked_by [(str (:id blocker))]}
                 (ticket-fence w))
    (is (= "stuck" (change-state w)))
    (person-moves-ticket! w :unblock)
    (back-under-review-and-red? w)))

(deftest a-resume-puts-a-stuck-pull-request-back-under-review
  (let [w (ticket-world)]
    (stalled-with-a-pull-request! w 93)
    (force-ticket-state! w :deferred)
    (person-moves-ticket! w :resume)
    (back-under-review-and-red? w)))

(deftest a-groomed-ticket-whose-pull-request-is-back-under-review-is-not-walked
  ;; ticket 6ca380da, and 7e01dbe5 after it: the groom's follow-up sends
  ;; the ticket out for review behind its submitted change, so the plain
  ;; walk leaves it out. A ticket left OPEN beside that change is still
  ;; handed by neither the plain walk nor the fire naming it
  (let [w (ticket-world)
        ticket-id (str (:id (:ticket w)))
        url (do (stalled-with-a-pull-request! w 95)
                (person-moves-ticket! w :groom)
                (str "https://github.com/ckopsa/waymark/pull/" 95))
        seat-row (assoc-in (:seat w) [:data :instructions] "Build it.")
        sit-fired! (fn []
                     (let [k (seats/hold-fire-key!
                              (:eng w) seat-row ((:now-fn (:eng w)))
                              (str "{\"kind\":\"ticket\",\"id\":\"" ticket-id
                                   "\",\"action\":\"groom\"}"))]
                       (doc-of (call! (:h w) (:sid w) "waymark_sit"
                                      {:key k :seat "bench-seat"}))))]
    (is (= "submitted" (change-state w)))
    (is (= "in_review" (ticket-state w)))
    (testing "the plain walk leaves it out"
      (is (empty? (get-in (sit-again! w) [:walk :rows]))))
    (testing "left open beside its submitted change, the sit's skip holds"
      (force-ticket-state! w :open)
      (is (empty? (get-in (sit-again! w) [:walk :rows])))
      (is (empty? (get-in (sit-fired!) [:walk :rows]))
          "the fire naming it leaves it out too")
      (force-ticket-state! w :in_review))
    (testing "a red head hands it back with its feedback"
      (mirror-moves-change! w :fail a-conflict)
      (let [answer (sit-again! w)]
        (is (= [ticket-id] (mapv :id (get-in answer [:walk :rows]))))
        (is (= "failing" (get-in answer [:change :state])))
        (is (seq (calls-of (:state w) "bench__feedback")))))
    (testing "the merge completes the ticket"
      (mirror-moves-change! w :merge nil)
      (is (= "done" (ticket-state w)))
      (is (= (str "Merged: " url ".")
             (get-in (ticket-row w) [:data :close_reason]))))))

;; ── the ticket follows its pull request back under review (ticket 7e01dbe5)
;;
;; The groom's own landing is `open`. Its handler queues `rejoin_review`
;; through ctx :follow-up, and the engine walks that door after the
;; groom commits, so the ticket reads in_review when the call returns.

(deftest a-groom-that-reworks-a-pull-request-lands-its-ticket-in-review
  (let [w (ticket-world)
        _ (stalled-with-a-pull-request! w 96)
        res (person-moves-ticket! w :groom)]
    (is (= [{:kind :ticket :id (str (:id (:ticket w))) :action :rejoin_review}]
           (mapv #(select-keys % [:kind :id :action]) (:followed res)))
        "the groom queued one follow-up, the ticket's own move")
    (is (every? :res (:followed res)) "and its door let it through")
    (is (= "submitted" (change-state w)))
    (is (= "in_review" (ticket-state w))
        "the ticket is out for review once the groom returns")
    (is (= :rejoin_review (:action (last-ticket-move w))))))

(deftest a-groom-with-no-pull-request-behind-it-lands-open
  (let [w (ticket-world)
        stalled (seat-invokes! w "stall" {:why a-stall-sentence})
        res (person-moves-ticket! w :groom)]
    (is (false? (:isError stalled)) (text-of stalled))
    (is (empty? (:followed res)) "no pull request, so nothing is queued")
    (is (= "open" (change-state w)))
    (is (= "open" (ticket-state w)) "the seat builds it again, as before")))

(deftest a-refused-follow-up-leaves-the-groom-standing
  (let [w (ticket-world)
        _ (stalled-with-a-pull-request! w 97)
        conds-of @#'inv/law-conds
        res (with-redefs-fn
              ;; the follow-up's guard finds no submitted change, so its
              ;; door refuses; the groom's own read of the stuck one
              ;; stands. The guard is an `exists` over :change by
              ;; `born_from`, whose conds the engine spells here; the
              ;; groom reads rows through :find, which never comes here.
              {#'inv/law-conds
               (fn [trdef conds]
                 (conds-of trdef
                           (cond-> conds
                             (some #(= :born_from (:field %)) conds)
                             (conj {:field :id :op :=
                                    :value "00000000-0000-0000-0000-000000000000"}))))}
              #(person-moves-ticket! w :groom))]
    (is (string? (:refused (first (:followed res))))
        "the follow-up was refused, and said so")
    (is (= "submitted" (change-state w))
        "the groom committed first: its change is back under review")
    (is (= "open" (ticket-state w)) "and the ticket stands where the groom landed it")
    (is (true? (seats/named-open-beside-a-submitted-change?
                (:eng w) "ticket" (str (:id (:ticket w)))))
        "where the sit's skip keeps a seat off it (ticket 6ca380da)")))

(deftest a-groom-wake-naming-the-ticket-it-sent-to-review-fires-nothing
  (let [w (ticket-world)
        eng (:eng w)
        seat-id (str (:id (:seat w)))
        ticket-id (str (:id (:ticket w)))
        _ (stalled-with-a-pull-request! w 98)
        _ (person-moves-ticket! w :groom)
        _ (close-sittings! eng seat-id)
        _ (inv/create! eng :runner_link
                       {:provider "claude_routine"
                        :fire_url (str "https://api.anthropic.com/v1/claude_code"
                                       "/routines/trig_benchseat/fire")
                        :fire_token "rk-test-benchseat-0123456789abcdef"
                        :pools [{:kind "schedule"
                                 :id (str (:id (schedules/schedule-for-seat eng seat-id)))}]}
                       {:principal person})
        fire (schedules/fake-fire)
        woke (#'wakes/wake-seat! (assoc eng :fire-adapter fire)
              {:id seat-id :interval 3600 :max-open 1}
              {:id "groom-that-sent-its-ticket-to-review" :kind :ticket
               :resource-id ticket-id :action :groom}
              ((:now-fn eng))
              {:text (str "{\"kind\":\"ticket\",\"id\":\"" ticket-id "\"}")})]
    (is (= "in_review" (ticket-state w)))
    (is (= "submitted" (change-state w)))
    (is (false? (seats/named-open-beside-a-submitted-change?
                 eng "ticket" ticket-id))
        "a ticket in review is still handed by name (ticket 7af7d506)")
    (is (not woke) "but the groom's own wake answers that no fire went out")
    (is (empty? (schedules/fires fire)))
    (is (= ticket-id (get-in (schedules/schedule-for-seat eng seat-id)
                             [:data :last_withheld_wake]))
        "withheld by name, as a ticket open beside its submitted change is")))

(deftest a-groom-leaves-a-closed-pull-request-alone
  (let [w (ticket-world)]
    (stalled-with-a-pull-request! w 94)
    (mirror-moves-change! w :close nil)
    (force-ticket-state! w :draft)
    (person-moves-ticket! w :groom)
    (is (= "closed" (change-state w))
        "GitHub closed it, and the groom does not put it back")))

;; A CHANGE CLOSED WITH NO PULL REQUEST HOLDS ITS TICKET'S `change_id`
;; (ticket ab6af67f): the sit found the closed row, which offers no
;; submit, and could mint no second one under the same id.

(deftest a-ticket-groomed-after-its-change-closed-with-no-pull-request-is-buildable
  (let [w (ticket-world)
        change-id (get-in (:answer w) [:change :id])
        _ (mirror-moves-change! w :supersede
                                {:superseded_by "Closed: a seat that only reads was minted it."})
        closed (change-state w)
        _ (force-ticket-state! w :draft)
        _ (person-moves-ticket! w :groom)
        answer (sit-again! w)
        rows (changes-of (:eng w))
        row (first rows)]
    (is (= "closed" closed))
    (is (= 1 (count rows))
        "the same change is opened again, and no second one is born")
    (is (= (str change-id) (str (get-in answer [:change :id]))))
    (is (= "open" (name (:state row))))
    (is (zero? (long (get-in row [:data :rounds]))))
    (is (nil? (get-in row [:data :superseded_by]))
        "the row no longer says what closed it")
    (is (= "open" (get-in answer [:change :state])))
    (is (contains? (into #{} (map :action) (get-in answer [:change :doors]))
                   "submit")
        "and the seat is offered submit on the change beside its walk")
    (is (nil? (:change_note answer)))))

;; A PERSON'S CLOSE STANDS UNTIL THE ASK COMES AGAIN (ticket 7e12f1e8):
;; `close_without_pr` leaves the ticket open, and the sit does not undo
;; the close until a groom comes after it.

(deftest a-close-with-no-groom-after-it-stays-closed
  (let [w (ticket-world)
        change-id (get-in (:answer w) [:change :id])
        state #(name (:state (change-row {:eng (:eng w) :change {:id change-id}})))
        version (:version (change-row {:eng (:eng w) :change {:id change-id}}))
        _ (inv/invoke! (:eng w) :change change-id :close_without_pr
                       {:why "No longer wanted: the person stops the work."}
                       {:principal person
                        :if-match (inv/etag :change (str change-id) version)})
        _ (sit-again! w)]
    (is (= "open" (ticket-state w))
        "close_without_pr leaves the ticket where it stands")
    (is (= "closed" (state))
        "the sit does not undo a close no groom came after")
    (force-ticket-state! w :draft)
    (person-moves-ticket! w :groom)
    (sit-again! w)
    (is (= "open" (state))
        "a groom after the close is the ask again")))

(deftest a-sit-leaves-a-closed-pull-request-alone
  (let [w (ticket-world)
        _ (stalled-with-a-pull-request! w 96)
        change-id (get-in (:answer w) [:change :id])]
    (mirror-moves-change! w :close nil)
    (force-ticket-state! w :draft)
    (person-moves-ticket! w :groom)
    (sit-again! w)
    (is (= "closed" (name (:state (change-row {:eng (:eng w)
                                               :change {:id change-id}}))))
        "GitHub closed it, and the sit does not open it again")))

(deftest the-ticket-door-is-refused-to-every-hand
  (let [w (ticket-world)
        _ (stalled-with-a-pull-request! w 95)
        id (get-in (:answer w) [:change :id])]
    (doseq [p [person mirror/source-principal]]
      (is (thrown? Exception
                   (inv/invoke! (:eng w) :change id :rework_submitted {}
                                {:principal p}))))
    (is (true? (:isError (seat-invokes! w "rework_submitted" {})))
        "the seat is refused at the wire")
    (is (= "stuck" (change-state w)))))

;; ── a reopen finds the submitted change ────────────────────────────────────
;;
;; GITHUB'S EVENT OPENS A SUBMITTED CHANGE, which writes GitHub's id over
;; `change_id`. When the pull request goes red the ticket comes back;
;; a person may end it and then reopen and groom it again. The next sit
;; must hand the seat THAT change, with what its submit caused — not a
;; new open change on the same branch (ticket b35ab5b5).

(deftest a-reopened-ticket-sits-with-its-submitted-change-and-its-feedback
  (let [w (ticket-world)
        change-id (get-in (:answer w) [:change :id])
        submitted (seat-invokes! w "submit" {:why a-long-sentence})
        _ (github-opens! w {:change_id (str "github:" a-repository "#224")
                            :number 224})
        _ (mirror-moves-change! w :fail {:failing_checks ["gate"]})
        _ (inv/invoke! (:eng w) :ticket (str (:id (:ticket w))) :complete
                       {:close_reason "Let go while #224 is red."}
                       {:principal person
                        :if-match (inv/etag :ticket (str (:id (:ticket w)))
                                            (:version (ticket-row w)))})
        _ (person-moves-ticket! w :reopen)
        _ (person-moves-ticket! w :groom)
        answer (sit-again! w)
        rows (changes-of (:eng w))]
    (is (false? (:isError submitted)) (text-of submitted))
    (is (= 1 (count rows))
        "the sit finds the change by `born_from`, and no second one is born")
    (is (= (str change-id) (str (get-in answer [:change :id])))
        "the change beside the walk is the one that was submitted")
    (is (= "failing" (get-in answer [:change :state])))
    (is (= (str "github:" a-repository "#224")
           (get-in (first rows) [:data :change_id]))
        "the adoption's id stands")
    (is (seq (calls-of (:state w) "bench__feedback"))
        "a change with a round behind it is asked what that round caused")
    (is (= 31 (get-in answer [:feedback :pull_request :number]))
        "and the seat reads it in the sit's answer")
    (is (contains? (into #{} (map :action) (get-in answer [:change :doors]))
                   "submit")
        "and submit on it is the next round")))

(deftest a-fire-naming-a-ticket-in-review-hands-it-and-its-change
  ;; ticket 7af7d506: the walk hands open tickets, and a fire that names
  ;; one in review, or the change beside it, hands both
  (let [w (ticket-world)
        change-id (str (get-in (:answer w) [:change :id]))
        ticket-id (str (:id (:ticket w)))
        submitted (seat-invokes! w "submit" {:why a-long-sentence})
        seat-row (assoc-in (:seat w) [:data :instructions] "Build it.")
        sit-fired! (fn [text]
                     (let [k (seats/hold-fire-key! (:eng w) seat-row
                                                   ((:now-fn (:eng w))) text)]
                       (doc-of (call! (:h w) (:sid w) "waymark_sit"
                                      {:key k :seat "bench-seat"}))))]
    (is (false? (:isError submitted)) (text-of submitted))
    (is (= "in_review" (ticket-state w)))
    (testing "a wake naming the ticket hands it and its submitted change"
      (let [answer (sit-fired! (str "{\"kind\":\"ticket\",\"id\":\""
                                    ticket-id "\"}"))]
        (is (= [ticket-id] (mapv :id (get-in answer [:walk :rows]))))
        (is (= change-id (str (get-in answer [:change :id]))))
        (is (= "submitted" (get-in answer [:change :state])))))
    (testing "a person's prose naming the change hands the same"
      (let [answer (sit-fired! (str "Resolve the conflict on change "
                                    change-id " and stop."))]
        (is (= [ticket-id] (mapv :id (get-in answer [:walk :rows]))))
        (is (= change-id (str (get-in answer [:change :id]))))))))

;; A JUDGMENT SEAT, FIRED ON A TICKET IN REVIEW. Its walk is the
;; judgment's queue (state open), so the rule above was off for it: the
;; named ticket was never handed, the queue's next row stood in, and the
;; verdict the seat owed that ticket could not be written (colton-tools'
;; navigate-engineer, pull request #81).

(defn- judged-ticket-world
  "`ticket-world`, but the seat walks tickets through a promoted
  judgment whose queue is the open tickets."
  []
  (let [st (state)
        eng (fresh-engine st)
        policy (a-policy! eng {})
        ticket (:row (inv/create! eng :ticket
                                  {:title "Put the size ceiling on the policy form"
                                   :type "feature" :repo a-repository}
                                  {:principal person}))
        _ (inv/invoke! eng :ticket (str (:id ticket)) :groom {} {:principal person})
        judgment (:row (inv/create! eng :judgment
                                    {:name "engineering" :subject_kind "ticket"
                                     :queue {:state "open"}
                                     :verdicts [{:name "pr_opened" :sentence "A pull request is open for the ticket, and the remedy carries its address."}
                                                {:name "needs_info" :sentence "The ticket cannot be built as written, and the remedy says what is missing."}]
                                     :remedy_max 400}
                                    {:principal person}))
        _ (inv/invoke! eng :judgment (str (:id judgment)) :promote {} {:principal person})
        seat (open-seat! eng {:scope (conj ticket-scope {:kind "verdict" :actions ["judge"]})
                              :walk "ticket" :judgment (str (:id judgment))})
        h (engine/handler eng)
        sid (get-in (rpc h (bearer) "initialize"
                         {:protocolVersion mcp/protocol-version :capabilities {}
                          :clientInfo {:name "routine" :version "0"}})
                    [:headers "Mcp-Session-Id"])
        sat (call! h sid "waymark_sit" {:key a-key})]
    {:eng eng :state st :h h :sid sid :seat seat :ticket ticket :judgment judgment
     :policy policy :sat sat :answer (doc-of sat)}))

(deftest a-judgment-seat-fired-on-its-ticket-in-review-is-handed-it
  (let [w (judged-ticket-world)
        ticket-id (str (:id (:ticket w)))
        submitted (seat-invokes! w "submit" {:why a-long-sentence})
        seat-row (assoc-in (:seat w) [:data :instructions] "Build it.")
        sit-fired! (fn [text]
                     (let [k (seats/hold-fire-key! (:eng w) seat-row
                                                   ((:now-fn (:eng w))) text)]
                       (doc-of (call! (:h w) (:sid w) "waymark_sit"
                                      {:key k :seat "bench-seat"}))))]
    (is (false? (:isError (:sat w))) (text-of (:sat w)))
    (is (false? (:isError submitted)) (text-of submitted))
    (is (= "in_review" (ticket-state w)) "out of the judgment's queue")
    (testing "unjudged, the named ticket is handed in its own state"
      (let [answer (sit-fired! (str "{\"kind\":\"ticket\",\"id\":\"" ticket-id "\"}"))]
        (is (= [ticket-id] (mapv :id (get-in answer [:walk :rows]))))
        (is (not (str/includes? (str (:note answer)) "is not in your walk")))))
    (testing "judged, it is not handed again, and the sit says so"
      (inv/create! (:eng w) :verdict
                   {:judgment (str (:id (:judgment w))) :subject_kind "ticket" :subject_id ticket-id
                    :verdict "pr_opened" :remedy "https://example.test/pull/31"}
                   {:principal person})
      (let [answer (sit-fired! (str "{\"kind\":\"ticket\",\"id\":\"" ticket-id "\"}"))]
        (is (not= [ticket-id] (mapv :id (get-in answer [:walk :rows]))))
        (is (str/includes? (str (:note answer)) "is not in your walk")
            "a firing that missed its row is seen to have missed it")))))

;; ── the bench helper's own arithmetic ───────────────────────────────

(deftest the-branch-pattern-is-a-glob-with-one-star
  (is (bench/matches-pattern? "waymark/one" "waymark/*"))
  (is (bench/matches-pattern? "waymark/fp62.6.3" "waymark/*"))
  (is (not (bench/matches-pattern? "main" "waymark/*")))
  (is (not (bench/matches-pattern? "mainline" "main")))
  (is (bench/matches-pattern? "anything" "*")
      "a policy that wants every branch says so with one star"))

(deftest the-trailers-name-the-office-and-nobody-else
  (testing "a seat's hand names both"
    (is (= ["Waymark-Seat: 01HZ" "Waymark-Sitting: 02AB"]
           (bench/trailers
            {:principal {:id "seat:01HZ" :type :agent}
             :grant {:id "grant-1"}
             :find (fn [kind where _]
                     (when (and (= :sitting kind) (= "grant-1" (:grant where)))
                       [{:id "02AB"}]))}))))
  (testing "a person's hand names neither: a commit is an office's or it is theirs"
    (is (= [] (bench/trailers {:principal {:id "colton" :type :human}})))))

;; ── the seat that walks red runs (bead waymark-fp62.6.7) ────────────
;;
;; THE FIRST SEAT AT WORK READS AND LABELS, AND DOES NOTHING ELSE. The
;; CI failure classifier walks `ci_run` rows and writes one of three
;; verdicts with the remedy. It holds no bench power, no GitHub power
;; and no correction: the mirror pushes the label from the verdict
;; (`stamp_label`), and the person's `reclassify` is how the seat's
;; judgment is measured. This half proves the walk is really that
;; narrow — the queue it opens, the doors on each row, and the doors
;; that are ABSENT from it.
;;
;; The seat itself is DATA on a deployment: a seat row, a scope and a
;; Routine (docs/routines/ci-classifier.md). What is law is here.

(def ^:private classifier-scope
  "What the classifier seat holds, whole: the three classify doors on
  the queue it walks, and the change a run ran on, read-only. No
  reclassify, no stamp_label, no supersede and no bench power."
  [{:kind "ci_run" :actions ["classify_infra" "classify_base_red"
                             "classify_this_change"]}
   {:kind "change" :actions []}])

(def ^:private classifier-charter
  "Read the end of the log first. Say which of three things went wrong,
  and write one sentence that says what somebody must do. Classify each
  red run one time. If the log does not say, leave the run red.")

(def ^:private a-log-tail
  "What the source left on the row: the end of the failed job, which is
  where a failure says what it was."
  (str "Running shard 3…\n"
       "FAIL waymark10.conformance-test/every-kind-answers-its-own-schema\n"
       "expected: (= 200 (:status resp))\n"
       "  actual: 500"))

(defn- a-red-run!
  "One red `ci_run` row, minted under the source's own hand as the
  GitHub pass mints one."
  [eng change run-id started extra]
  (:row (inv/create! eng :ci_run
                     (merge {:run_id run-id
                             :change (str (:id change))
                             :head_sha a-head
                             :check_name "test10 (shard 3)"
                             :conclusion "failure"
                             :started_at started
                             :log_excerpt a-log-tail}
                            extra)
                     {:principal mirror/source-principal})))

(defn- classifier-world
  "An engine with one change, two red runs on it, one run the head
  moved under, and a seat that WALKS ci_runs under the three classify
  doors — with a session sat in it."
  []
  (let [st (state)
        eng (fresh-engine st)
        change (a-change! eng {})
        first-run (a-red-run! eng change
                              "github:ckopsa/waymark/check-run/41752098311"
                              "2026-09-18T13:41:00Z" {})
        second-run (a-red-run! eng change
                               "github:ckopsa/waymark/check-run/41752098312"
                               "2026-09-18T13:44:00Z"
                               {:check_name "test-queue (shard 1)"
                                :log_excerpt nil
                                :log_note "the job log did not arrive as plain text"})
        gone (a-red-run! eng change
                         "github:ckopsa/waymark/check-run/41752098300"
                         "2026-09-18T12:00:00Z"
                         {:head_sha "0000111122223333444455556666777788889999"})
        _ (inv/invoke! eng :ci_run (str (:id gone)) :supersede {}
                       {:principal mirror/source-principal})
        seat (open-seat! eng {:name "ci-classifier"
                              :charter classifier-charter
                              :scope classifier-scope
                              :walk "ci_run"
                              :rows_per_firing 5})
        h (engine/handler eng)
        sid (get-in (rpc h (bearer) "initialize"
                         {:protocolVersion mcp/protocol-version
                          :capabilities {}
                          :clientInfo {:name "routine" :version "0"}})
                    [:headers "Mcp-Session-Id"])
        sat (call! h sid "waymark_sit" {:key a-key})]
    {:eng eng :state st :h h :sid sid :seat seat :change change
     :first-run first-run :second-run second-run :gone gone
     :sat sat :answer (doc-of sat)}))

(defn- doors-of
  "The action names one walk row advertises, as the sitter reads them."
  [row]
  (into #{} (map :action) (:doors row)))

(deftest the-classifier-walks-the-red-runs-and-nothing-else
  (let [w (classifier-world)
        answer (:answer w)
        rows (get-in answer [:walk :rows])]
    (is (false? (:isError (:sat w))) (text-of (:sat w)))
    (is (= :active (:state (:seat w)))
        "a seat walking ci_run is created with no refusal: the kind
         declares a default filter, so the collection a firing opens is
         the work that waits")

    (testing "the walk is the red runs, oldest first"
      (is (= "ci_run" (get-in answer [:walk :kind])))
      (is (= classifier-charter (get-in answer [:walk :charter])))
      (is (= [(str (:id (:first-run w))) (str (:id (:second-run w)))]
             (mapv :id rows))
          "the queue's own default sort is started_at, and the house
           answers its red builds in the order they broke"))

    (testing "and the run the head moved under is NOT in it"
      (is (= 2 (count rows)))
      (is (not (contains? (into #{} (map :id) rows) (str (:id (:gone w)))))
          "a superseded run rests outside the kind's default filter, so
           no seat walks a build of a commit that is gone (bead
           waymark-fp62.6.9)"))

    (testing "each row offers the three verdicts and nothing else"
      (doseq [row rows]
        (is (= #{"classify_infra" "classify_base_red" "classify_this_change"}
               (doors-of row))
            "the scope names three doors, so the grant's projection
             drops every other one: reclassify, stamp_label and
             supersede are ABSENT from the row as the seat reads it —
             not discouraged, absent")))

    (testing "and each door carries the sentence it demands"
      (let [door (first (filter #(= "classify_infra" (:action %))
                                (:doors (first rows))))]
        (is (some? door))
        (is (contains? (set (get-in door [:input :required])) "remedy")
            "the seat reads what the door wants from the sit, and never
             from the kind's schema")))

    (testing "what the row says on the page, and what costs a read"
      (is (= "test10 (shard 3)" (get-in (first rows) [:fields :check_name])))
      (is (= "the job log did not arrive as plain text"
             (get-in (second rows) [:fields :log_note]))
          "a run with no readable log says so on the page itself, so the
           seat does not spend a read to find an empty field (bead
           waymark-fp62.6.9)"))

    (testing "the seat opens no worktree at all"
      (is (nil? (:bench answer)))
      (is (nil? (:bench_note answer))
          "a seat that holds no bench power is told nothing about a
           bench — there is none to be dark about")
      (is (nil? (:change answer))
          "the change a run ran on is read with waymark_get when the
           seat wants it; it is not the row this firing works")
      (is (empty? (calls-of (:state w) "bench__prepare"))
          "and the rig is asked for nothing: a read-only classifier
           costs one sit and no checkout"))))

(deftest the-classifier-reads-the-end-of-the-log-through-its-own-grant
  (let [w (classifier-world)
        got (call! (:h w) (:sid w) "waymark_get"
                   {:kind "ci_run" :id (str (:id (:first-run w)))})
        doc (doc-of got)]
    (is (false? (:isError got)) (text-of got))
    (is (= a-log-tail (get-in doc [:data :log_excerpt]))
        "the tail is the whole of what a verdict is written from, so
         the read answers it whole")
    (is (= #{:classify_infra :classify_base_red :classify_this_change}
           (set (keys (:actions doc))))
        "the envelope the seat reads holds its three doors and no
         others")))

(deftest a-classified-run-leaves-the-queue-and-offers-the-seat-nothing
  (let [w (classifier-world)
        id (str (:id (:first-run w)))
        remedy (str "Re-run the shard: the dependency cache died and the "
                    "job never reached a test.")
        done (call! (:h w) (:sid w) "waymark_invoke"
                    {:kind "ci_run" :id id :action "classify_infra"
                     :input {:remedy remedy}})
        moved (doc-of done)]
    (is (false? (:isError done)) (text-of done))
    (is (= "classified" (:state moved)))
    (is (= "infra" (get-in moved [:data :verdict])))
    (is (= remedy (get-in moved [:data :remedy]))
        "the door demands the sentence, so a verdict is never three
         words on its own")
    (is (nil? (get-in moved [:data :pushed_label]))
        "the seat holds no GitHub power: the mirror pushes the label
         from the verdict, and the seat never sees it")

    (testing "the next firing does not walk it again"
      (let [again (doc-of (call! (:h w) (:sid w) "waymark_sit" {:key a-key}))]
        (is (= [(str (:id (:second-run w)))]
               (mapv :id (get-in again [:walk :rows])))
            "the queue IS the collection under its default filter, so a
             run with a verdict on it has left it")))

    (testing "and the classified row offers the seat no door at all"
      (let [doc (doc-of (call! (:h w) (:sid w) "waymark_get"
                               {:kind "ci_run" :id id}))]
        (is (empty? (:actions doc))
            "the seat's own verdict opens nothing further for it. The
             scope is the first wall; the kind is the second, and it
             holds with no scope at all — reclassify refuses every
             agent hand, and stamp_label is hidden behind the mirror's
             guard")
        (is (not (contains? (set (keys (:unavailable doc))) :stamp_label))
            "a hidden door is ABSENT from the envelope, not listed as
             unavailable — nobody spends a call to learn it is shut")))))

;; ── the holder wall judges the calling sitting (ticket 51dfd10b) ─────

(deftest the-holder-wall-judges-the-calling-sitting-not-the-newest-under-the-grant
  (let [rows (atom {"A" {:id "A" :state :open
                         :data {:grant "G" :seat "S" :walked_rows ["T"]}}
                    "B" {:id "B" :state :open
                         :data {:grant "G" :seat "S" :walked_rows ["U"]}}})
        ;; B is the newer sitting; both share the seat's grant G
        newest-first ["B" "A"]
        ctx (fn [sid]
              {:principal {:id "seat:S"}
               :grant (cond-> {:id "G"} sid (assoc :sitting sid))
               :read (fn [_ id] (get @rows (str id)))
               :find (fn [_ where _]
                       (->> newest-first
                            (map @rows)
                            (filter #(or (nil? (:state where))
                                         (= (:state where) (:state %))))
                            (filter #(or (nil? (:seat where))
                                         (= (:seat where) (get-in % [:data :seat]))))
                            (filter #(or (nil? (:grant where))
                                         (= (:grant where) (get-in % [:data :grant]))))
                            vec))})
        change {:data {:born_from "ticket:T"}}]
    (testing "the older sitting A, which holds T, may submit T's change"
      (is (nil? (bench/unheld-detail change (ctx "A"))))
      (is (= "A" (bench/sitting-id (ctx "A")))
          "the trailer names the calling sitting, not the newest"))
    (testing "the newer sitting B, which holds U, is refused naming A"
      (is (str/includes? (str (bench/unheld-detail change (ctx "B")))
                         "held by sitting A")))
    (testing "a request that names no sitting is not judged"
      (is (nil? (bench/unheld-detail change (ctx nil)))))
    (testing "a closed A is refused on its own write"
      (swap! rows assoc-in ["A" :state] :closed)
      (is (str/includes? (str (bench/unheld-detail change (ctx "A")))
                         "sitting A is closed")))))

;; ── the row names its own home (R-12.32a) ───────────────────────────
;;
;; A SEAT MAY WORK SEVERAL REPOSITORIES. Its scope names them all, so no
;; one repository can be read off it; the row it walks says which one
;; the work is in, and may say the branch. The engine prepares there,
;; and only in a repository every bench entry of the seat already names.

(def ^:private another-repository "ckopsa/other")

(def ^:private two-repo-scope
  "A seat that works two repositories: every bench entry names both."
  (into [{:kind "ask" :actions ["complete"]}
         {:kind "change" :actions ["submit" "stall" "discard"]}]
        (map (fn [token] {:kind token :actions []
                          :filter {:repo (str a-repository "," another-repository)}}))
        ["bench.find" "bench.read" "bench.edit" "bench.pull"]))

(defn- home-world
  "An engine with two policies, ONE ask that names `home` (its repo and
  branch), and a session of a seat with `scope` sat in it."
  [scope home]
  (let [st (state)
        eng (fresh-engine st)
        _ (a-policy! eng {})
        _ (a-policy! eng {:repository another-repository
                          :branch_pattern "other/*"
                          :base "dev"})
        asked (:row (inv/create! eng :ask (merge {:title "Fix the report timestamps"
                                                  :status "open"}
                                                 home)
                                 {:principal person}))
        seat (open-seat! eng {:scope scope :walk "ask"})
        h (engine/handler eng)
        sid (get-in (rpc h (bearer) "initialize"
                         {:protocolVersion mcp/protocol-version
                          :capabilities {}
                          :clientInfo {:name "routine" :version "0"}})
                    [:headers "Mcp-Session-Id"])
        sat (call! h sid "waymark_sit" {:key a-key})]
    {:eng eng :state st :h h :sid sid :seat seat :ask asked
     :sat sat :answer (doc-of sat)}))

(deftest a-seat-of-several-repositories-walking-a-row-that-names-none-is-told-so
  (let [w (home-world two-repo-scope {})
        answer (:answer w)]
    (is (false? (:isError (:sat w))) (text-of (:sat w)))
    (is (nil? (:bench answer)))
    (is (= @#'mcp-bench/several-repos-note (:bench_note answer))
        "a seat built to work several repositories is not a scope written
         wrong: the sentence says the ROW named none, and what the seat
         does instead")
    (is (empty? (changes-of (:eng w))))))

(deftest a-row-that-names-its-repository-and-branch-opens-the-bench-there
  (let [branch "navigate/NAVIGATE-5428-reports-run-errors"
        w (home-world two-repo-scope {:repo another-repository :branch branch})
        answer (:answer w)
        mine (first (filter #(= (str "ask:" (:id (:ask w)))
                                (get-in % [:data :change_id]))
                            (changes-of (:eng w))))]
    (is (some? mine) "one change was minted for the row")
    (is (= another-repository (get-in mine [:data :repository]))
        "on the repository the ROW names, which the seat's scope reaches")
    (is (= branch (get-in mine [:data :head_branch]))
        "on the row's own branch, not the pattern with the row's id")
    (is (= "dev" (get-in mine [:data :base_branch]))
        "against that repository's policy's base")
    (is (nil? (:bench_note answer)) (str (:bench_note answer)))
    (is (= branch (:branch (:arguments (last (calls-of (:state w) "bench__prepare")))))
        "the worktree is asked for on the row's branch")
    (testing "and the next sit does not mint the branch again from the pattern"
      (sit-again! w)
      (let [row (first (filter #(= (:id mine) (:id %)) (changes-of (:eng w))))]
        (is (= branch (get-in row [:data :head_branch])))))))

(deftest a-row-that-names-a-repository-the-seat-does-not-reach-opens-nothing
  (let [w (home-world two-repo-scope {:repo "ckopsa/secret"})
        answer (:answer w)]
    (is (nil? (:bench answer)))
    (is (str/includes? (str (:bench_note answer)) "ckopsa/secret")
        "the sentence names the repository the row asked for")
    (is (not-any? #(= (str "ask:" (:id (:ask w))) (get-in % [:data :change_id]))
                  (changes-of (:eng w)))
        "a row never widens what the seat may touch: nothing is minted")
    (is (not-any? #(= "ckopsa/secret" (:repo (:arguments %)))
                  (calls-of (:state w) "bench__prepare"))
        "and the rig is asked for nothing there")))

(deftest a-row-branch-that-is-the-base-falls-back-to-the-pattern
  (let [w (home-world two-repo-scope {:repo another-repository :branch "dev"})
        mine (first (filter #(= (str "ask:" (:id (:ask w)))
                                (get-in % [:data :change_id]))
                            (changes-of (:eng w))))]
    (is (= (str "other/" (:id (:ask w))) (get-in mine [:data :head_branch]))
        "a change is never worked on its repository's base")))

(deftest a-seat-whose-powers-name-no-writing-token-is-several-by-its-entries
  ;; a rig that groups edit and pull under bench.write names none of
  ;; bench-write-tokens, so every bench entry chooses, as it does for
  ;; the one repository (colton-tools' bench powers)
  (let [scope (into [{:kind "ask" :actions ["complete"]}
                     {:kind "change" :actions ["submit" "stall" "discard"]}]
                    (map (fn [token] {:kind token :actions []
                                      :filter {:repo (str a-repository "," another-repository)}}))
                    ;; only reading tokens: none of bench-write-tokens,
                    ;; which is what a rig of other token names looks like
                    ["bench.find" "bench.read"])
        w (home-world scope {})]
    (is (false? (:isError (:sat w))) (text-of (:sat w)))
    (is (= @#'mcp-bench/several-repos-note (:bench_note (:answer w))))
    (testing "and a row that names one of them opens the bench there"
      (let [w (home-world scope {:repo another-repository :branch "nav/NAV-1-thing"})]
        (is (nil? (:bench_note (:answer w))) (str (:bench_note (:answer w))))
        (is (some #(= "nav/NAV-1-thing" (get-in % [:data :head_branch]))
                  (changes-of (:eng w))))))))

(deftest a-seat-that-only-reads-the-bench-is-minted-nothing-and-told-nothing
  ;; triage and prep: they read code in every repository with their own
  ;; bench calls, name no `change` and hold no writing power
  (let [w (ask-world [{:kind "ask" :actions ["complete"]}
                      {:kind "bench.read" :actions []}])
        answer (:answer w)]
    (is (false? (:isError (:sat w))) (text-of (:sat w)))
    (is (nil? (:bench answer)))
    (is (nil? (:bench_note answer))
        "no sentence says the bench did not open to a seat that never builds")
    (is (empty? (changes-of (:eng w))))
    (is (empty? (calls-of (:state w) "bench__prepare")))))

(deftest a-seat-that-only-reads-change-is-minted-nothing-and-told-nothing
  ;; the draft judge (ticket 7a4a6f9e): it reads code in several
  ;; repositories and reads the change row, and no door of `change` is its
  (let [repos (str a-repository "," another-repository)
        w (ask-world [{:kind "ask" :actions ["complete"]}
                      {:kind "bench.find" :actions [] :filter {:repo repos}}
                      {:kind "bench.read" :actions [] :filter {:repo repos}}
                      {:kind "change" :actions []}])
        answer (:answer w)]
    (is (false? (:isError (:sat w))) (text-of (:sat w)))
    (is (nil? (:bench answer)))
    (is (nil? (:bench_note answer))
        "the same answer a seat without the change entry gets")
    (is (nil? (:change answer)))
    (is (empty? (changes-of (:eng w))) "a change entry with no actions reads")
    (is (empty? (calls-of (:state w) "bench__prepare")))))
