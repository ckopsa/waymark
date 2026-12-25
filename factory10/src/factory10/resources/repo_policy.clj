(ns factory10.resources.repo-policy
  "The repository policy: what submit MEANS in one repository, as a
  row a person restates (bead waymark-fp62.6.3.2, R-3; bead
  waymark-fp62.6.3, R-8).

  WHY THIS IS A ROW. Submit is an abstraction over whatever the seat
  and the repository need — a push, a pull request, the gate — and the
  owner's ruling is that the shape is decided per repository by a
  person and never by the model. So every number a submit obeys lives
  here: which branches the work goes on, which branch it merges into,
  how large one change may be, whether a push opens a pull request,
  whether a green gate merges it, how many rounds one change gets
  before the house stops, which paths are never served, which
  formatter rule holds, and which document the seat reads first.

  ONE ROW FOR EACH REPOSITORY. `repository` is `:unique`, so a second
  policy for the same repository is refused by an index and not by a
  sentence in a charter. The bench's sit reads this row to answer what
  submit means (server/mcp, R-12.29); the change row's `submit` and
  `discard` doors read it to judge a branch, a size and a round.

  A PERSON WRITES IT, AND ONLY A PERSON. The one guard walls every
  agent hand out of the create door and out of `restate`. This is NOT
  `unless-granted`: a grant that opened this door would be a grant
  that let a model raise its own ceiling, which is the one thing the
  ruling says the model must not do. The guard carries `:open`,
  because no door of this engine changes that verdict — an agent that
  needs a different policy says so in a finding, and a person taps.

  THE MACHINE IS TWO STATES. `active` is the policy the bench obeys.
  `retire` puts it away without deleting the record, and `restore`
  brings it back: a retired policy is the house saying it does not
  work this repository now. Neither state is a tomb.

  THE ROW IS THE ONE SENTENCE, AND THE ENGINE TELLS THE RIG (bead
  waymark-fp62.6.3.8). A person writes this row and nothing else: the
  create and the restate call the bench rig's `enroll` with the
  repository, the clone URL, the base branch and the deny list, the
  retire calls `unenroll`, and the restore enrols again. The rig's
  answer never refuses a person's sentence — the row lands either way,
  and `enrolled_at` beside `note` says whether the bench holds this
  repository yet. A row the rig did not take is offered again by the
  retry pass (factory10.bench/enroll-unenrolled!), which stamps it
  through the hidden `mark_enrolled` door so the transition log
  carries the enrolment. The GitHub source reads the active rows at
  every pass, so a repository is polled because a person stated a
  policy for it and for no other reason.

  :nav :secondary, for change's reason: a repository is the day job's,
  not the family's. A `:primary` kind's open rows are claimed by the
  feed's next-actions population, and the household's feed must not
  card the day job's configuration."
  (:require [clojure.string :as str]
            [waymark10.time :refer [instant-of]]
            [factory10.bench :as bench]
            [factorykit.repo-policy :as kit
             :refer [a-person-or-their-delegate-states-the-policy]]
            [waymark10.dsl :refer [defguardfn defhandler defresource
                                   defscenario]]
            [waymark10.holds :as holds]
            [waymark10.server.roles :as roles]
            [waymark10.summary :as summary]
            [waymark10.types :as t])
  (:import (java.time Duration Instant ZoneOffset)
           (java.time.format DateTimeFormatter)))

(set! *warn-on-reflection* true)

;; ── the one wall ────────────────────────────────────────────────────

;; `a-person-or-their-delegate-states-the-policy` is the kit's
;; (`factorykit.repo-policy`): every factory's policy is a person's
;; statement. The doors below name it as they did.

(defguardfn the-house-merges-only-what-a-check-tested
  {:reads []
   :open "No other door changes this verdict. Restate the policy with at least one required check, or let GitHub merge (merge_by github), or leave the merge to a person (auto_merge false)."
   :explain "A policy that says the house merges a green change must name the checks that make it green. With no required check, the house would merge what nothing tested."}
  ;; THE ONE THING merge_by: house MUST NOT MEAN (ticket 4dfb00f6).
  ;; GitHub's auto-merge waits for the branch rules' own required
  ;; checks; the house's merge waits for the list this row names, and
  ;; an empty list is a merge on nothing. The fields are read off the
  ;; input with the schema's own defaults, because the create door may
  ;; omit what the form offered.
  [_row inp _ctx]
  (let [house? (= "house" (str (get inp :merge_by "github")))
        auto? (not (false? (get inp :auto_merge true)))
        checks (remove str/blank? (map str (get inp :required_checks [])))]
    (if (and house? auto? (empty? checks))
      (t/deny)
      (t/allow))))

(defn- java-only-construct
  "The first construct in `p` that java.util.regex compiles and the
   rig's Python 3.11 `re` refuses, named for the refusal — or nil.
   Escapes are read as one token, so `\\\\z` stands. Possessive
   quantifiers and atomic groups are not here: 3.11 compiles both."
  [p]
  (some (fn [tok]
          (cond
            (#{"\\p" "\\P"} tok) "a Unicode property class (\\p{…} or \\P{…})"
            (= "\\z" tok) "the end-of-input anchor \\z"))
        (re-seq #"(?s)\\.|." p)))

(defguardfn the-test-selection-pattern-compiles
  {:reads []
   :vars [:which]
   :open "No other door changes this verdict. Restate the policy with a select_pattern in the common subset of Java's and Python's regular expressions, or leave it empty for the Clojure shape."
   :explain "The bench's rig compiles select_pattern with Python's re and checks a seat's test selection against it before it dispatches the workflow. This pattern {which}, so the rig would refuse every selection."}
  ;; ticket efa54182: the rig judges `select` against the pattern, so
  ;; a pattern it cannot compile is refused here, where a person reads
  ;; why, and not at every seat's test afterwards. Ticket 3052cdf2:
  ;; the rig (ckopsa/waymark-bench) is Python, so what only Java
  ;; compiles is refused too, by name. Ticket d92a9bf4: the rig runs
  ;; Python 3.11, whose re compiles possessive quantifiers and atomic
  ;; groups, so only \p{…} and \z are refused.
  [_row inp _ctx]
  (let [p (get-in inp [:test :select_pattern])
        which (when (some? p)
                (if (try (re-pattern (str p)) false
                         (catch Exception _ true))
                  "does not compile as a regular expression"
                  (some->> (java-only-construct (str p))
                           (format "uses %s, which Java accepts and Python's re refuses"))))]
    (if which
      (t/deny {:vars {:which which}})
      (t/allow))))

(def ^:private hosted-workflow-path
  "What one entry of `hosted_workflows` looks like: a workflow file,
  as a path from the repository root."
  #"\.github/workflows/[\w.-]+\.ya?ml")

(defguardfn the-hosted-workflows-are-workflow-paths
  {:reads []
   :vars [:which]
   :open "No other door changes this verdict. Restate the policy with each hosted workflow as a path from the repository root, such as .github/workflows/tofu.yml, or leave the list empty for no exception."
   :explain "The bench's rig lets a workflow run on a GitHub-hosted runner only when this list names its file. The entry {which} is not a workflow file under .github/workflows, so the rig would match nothing by it."}
  ;; ticket 0de73a7a: the list is an exception to the house's rule that
  ;; CI runs on its own runners, so an entry that names no workflow file
  ;; is refused here, where a person reads why, and is not carried to a
  ;; rig that would match nothing by it.
  [_row inp _ctx]
  (let [which (first (remove #(re-matches hosted-workflow-path (str %))
                             (get inp :hosted_workflows)))]
    (if (some? which)
      (t/deny {:vars {:which (str which)}})
      (t/allow))))

(defguardfn only-a-person-widens-the-hosted-workflows
  {:reads [:principal :within]
   :hold true
   :vars [:added]
   :explain "Adding {added} to the hosted workflows is held for the person's tap: the call is recorded as a held_call, and the person's Allow runs it exactly as written. The list is an exception to the house's rule that CI runs on its own runners, and a longer list is a wider exception."
   :open "No door clears this one. The call waits as a held_call for the person's tap. A restate that removes entries, or leaves the list as it stands, is not held."}
  ;; ticket 407323ef: a delegate is the person's hand for the policy's
  ;; numbers, but an entry ADDED here lets one more workflow run on a
  ;; GitHub-hosted runner, and that is the person's own yes. The input
  ;; is judged against the stored list, so a removal and an unchanged
  ;; list pass. ci_run's `only-a-person-reclassifies` one kind over:
  ;; every hand but an agent's passes, and the one agent call this
  ;; admits is the engine's replay of the held call its person allowed.
  [row inp ctx]
  (let [stored (set (map str (get-in row [:data :hosted_workflows])))
        added (remove stored (map str (get inp :hosted_workflows)))]
    (cond
      (not= :agent (:type (:principal ctx))) (t/allow)
      (empty? added) (t/allow)
      (holds/approved-hold? ctx :repo_policy :restate (:id row)) (t/allow)
      :else (t/deny {:vars {:added (str/join ", " added)}}))))

(defguardfn only-a-person-loosens-the-merge-gate
  {:reads [:principal :within]
   :hold true
   :vars [:what]
   :explain "A restate that {what} is held for the person's tap: the call is recorded as a held_call, and the person's Allow runs it exactly as written. Auto-merge and the required checks are what stands between a green change and the base branch, and a policy with fewer of them merges more."
   :open "No door clears this one. The call waits as a held_call for the person's tap. A restate that turns auto_merge off, adds a required check, or leaves both as they stand, is not held."}
  ;; ticket 68643356: the hosted-workflows hold's two siblings. A
  ;; delegate's restate widens the policy when it moves auto_merge from
  ;; a stored false to true, or when it leaves out a required check the
  ;; stored row names; both are judged against the stored row, so the
  ;; narrowing direction passes. The replay of the call the person
  ;; allowed is the one agent call this admits, and one Allow answers
  ;; this hold and the one above, because both ask about the same call.
  ;;
  ;; THE CREATE DOOR IS NOT HELD, here or for hosted_workflows: a create
  ;; widens nothing, because `repository` is unique and so there is no
  ;; stored policy to compare with, and the delegate's grant for the
  ;; create door is the person's yes to the first statement.
  [row inp ctx]
  (let [turned-on? (and (false? (get-in row [:data :auto_merge]))
                        (not (false? (get inp :auto_merge true))))
        kept (set (map str (get inp :required_checks [])))
        dropped (->> (get-in row [:data :required_checks])
                     (map str)
                     (remove str/blank?)
                     (remove kept))
        what (cond-> []
               turned-on? (conj "turns auto_merge on")
               (seq dropped) (conj (str "drops " (str/join ", " dropped)
                                        " from the required checks")))]
    (cond
      (not= :agent (:type (:principal ctx))) (t/allow)
      (empty? what) (t/allow)
      (holds/approved-hold? ctx :repo_policy :restate (:id row)) (t/allow)
      :else (t/deny {:vars {:what (str/join " and " what)}}))))

(defguardfn only-a-person-turns-hosted-ok-on
  {:reads [:principal :within]
   :hold true
   :explain "A restate that turns hosted_ok on is held for the person's tap: the call is recorded as a held_call, and the person's Allow runs it exactly as written. hosted_ok widens the house's exception to its rule that CI runs on its own runners, as an added hosted workflow does."
   :open "No door clears this one. The call waits as a held_call for the person's tap. A restate that turns hosted_ok off, or leaves it as it stands, is not held."}
  ;; ticket d39b224b: the hosted-workflows hold's sibling for the flag
  ;; ticket 83dd6dc3 added. It is judged against the stored row, so only
  ;; a move from a stored non-true to true is held; the replay of the
  ;; call the person allowed is the one agent call this admits.
  [row inp ctx]
  (cond
    (not= :agent (:type (:principal ctx))) (t/allow)
    (true? (get-in row [:data :hosted_ok])) (t/allow)
    (not (true? (get inp :hosted_ok))) (t/allow)
    (holds/approved-hold? ctx :repo_policy :restate (:id row)) (t/allow)
    :else (t/deny)))

(defguardfn only-a-person-frees-the-person-paths
  {:reads [:principal :within]
   :hold true
   :vars [:removed]
   :explain "Removing {removed} from the person's paths is held for the person's tap: the call is recorded as a held_call, and the person's Allow runs it exactly as written. A change that touches one of those paths is merged only by a person, and a shorter list lets the house merge more."
   :open "No door clears this one. The call waits as a held_call for the person's tap. A restate that adds entries, or leaves the list as it stands, is not held."}
  ;; ticket 15305c4a: `only-a-person-widens-the-hosted-workflows` turned
  ;; over. This list is what the house may NOT merge, so an added entry
  ;; narrows the house and passes, and a removed one is the person's own
  ;; yes. Judged against the stored list.
  [row inp ctx]
  (let [kept (set (map str (get inp :person_paths)))
        removed (remove kept (map str (get-in row [:data :person_paths])))]
    (cond
      (not= :agent (:type (:principal ctx))) (t/allow)
      (empty? removed) (t/allow)
      (holds/approved-hold? ctx :repo_policy :restate (:id row)) (t/allow)
      :else (t/deny {:vars {:removed (str/join ", " removed)}}))))

(defguardfn the-engine-marks-the-enrolment
  {:reads [:principal]
   :hide true
   :explain "The engine stamps the enrolment. A person and a model read it."}
  ;; The hidden shape of ci_run's `stamp_label`, one kind over: the
  ;; retry pass is the only hand that walks this door, and a hidden
  ;; door owes no remedy because it answers 404 and says nothing.
  [_row _inp ctx]
  (if (= :system (:type (:principal ctx)))
    (t/allow)
    (t/deny)))

(defguardfn the-engine-notes-the-source
  {:reads [:principal]
   :hide true
   :explain "The GitHub source writes what it could not read. A person and a model read it."}
  ;; The shape of `the-engine-marks-the-enrolment`, for the source's
  ;; own note (ticket 116dfb0d): the forge pass is the only hand that
  ;; walks this door, and a hidden door answers 404 and says nothing.
  [_row _inp ctx]
  (if (= :system (:type (:principal ctx)))
    (t/allow)
    (t/deny)))

(defguardfn the-engine-notes-the-base
  {:reads [:principal]
   :hide true
   :explain "The GitHub source writes what the base branch's checks say. A person and a model read it."}
  ;; `the-engine-notes-the-source`'s shape, for the base pass (ticket
  ;; ade81ae9): the forge pass is the only hand that walks this door.
  [_row _inp ctx]
  (if (= :system (:type (:principal ctx)))
    (t/allow)
    (t/deny)))

(defguardfn the-engine-notes-the-floor
  {:reads [:principal]
   :hide true
   :explain "The forge pass writes the groom floor's ticket. A person and a model read it."}
  ;; `the-engine-notes-the-source`'s shape, for the groom floor (ticket
  ;; 567915d7): the floor pass is the only hand that walks this door.
  [_row _inp ctx]
  (if (= :system (:type (:principal ctx)))
    (t/allow)
    (t/deny)))

(defguardfn the-engine-places-the-line
  {:reads [:principal]
   :hide true
   :explain "The merge pass writes the merge line and its trains. A person and a model read them."}
  ;; `the-engine-notes-the-source`'s shape, for the merge line (ticket
  ;; c1dfd672): the merge pass is the only hand that walks this door.
  [_row _inp ctx]
  (if (= :system (:type (:principal ctx)))
    (t/allow)
    (t/deny)))

(defguardfn the-engine-walks-the-deploy-line
  {:reads [:principal]
   :hide true
   :explain "The house's merge and forge passes write what the deploy line waits on. A person and a model read it."}
  ;; `the-engine-notes-the-source`'s shape, for the deploy line (ticket
  ;; 9a6534b7): the merge pass and the forge pass are the only hands.
  [_row _inp ctx]
  (if (= :system (:type (:principal ctx)))
    (t/allow)
    (t/deny)))

;; ── the restatement, and the rig it tells ───────────────────────────

(declare policy-fields)

(defhandler restate-the-policy [row inp ctx]
  ;; THE WHOLE POLICY, AGAIN. A restate is the authority saying what it
  ;; holds now, so every field the door collects lands; the machine
  ;; keeps the row where it stands. Then the engine tells the rig, and
  ;; the row says whether the rig took it (R-2).
  ;;
  ;; WHOLE MEANS AN OMITTED FIELD IS GONE (ticket 606a6209): every
  ;; policy field leaves the row before the input lands, so a restate
  ;; without `test` or `check` clears the block, and the engine's own
  ;; fields stay. A `patch: true` restate needs no second branch here:
  ;; the invoke path (waymark10.server.patch/resolve-input) fills each
  ;; omitted prefill field from the row BEFORE this handler runs, and
  ;; the prefill is these same fields, so `inp` is already whole.
  (bench/enrolled
   (update row :data
           #(merge (apply dissoc % (map first policy-fields)) inp))
   ctx))

(defn- enrol-at-birth
  "The create's enrolment (R-2). A create cannot walk a door on a row
  that does not exist yet, so the call rides the create's own hook —
  mcp_server's `born`, one module over. A rig that does not answer
  costs the enrolment and never the row."
  [row ctx]
  (bench/enrolled row ctx))

(defhandler unenrol-the-repository [row _inp ctx]
  ;; R-3: the bench is told to stop holding this repository. A refusal
  ;; is noted on the row and never raised — a person who retires a
  ;; policy has retired it, whatever the rig says.
  (bench/unenrolled row ctx))

(defhandler enrol-the-repository-again [row _inp ctx]
  ;; R-3: a restore is a create again, as far as the rig is concerned.
  (bench/enrolled row ctx))

(defhandler mark-the-enrolment [row _inp ctx]
  ;; THE RETRY'S OWN RECORD (R-4). The pass called `enroll` and the rig
  ;; took it; this door writes the stamp, so a reader of the log can
  ;; tell an enrolment the retry landed from one the create did.
  (-> row
      (assoc-in [:data :enrolled_at] (:now ctx))
      (assoc-in [:data :note] nil)))

(defn source-note-head
  "The words a source note opens with: the status and the route, and
  not the time. The forge pass compares a stored note by this head, so
  a repository that keeps refusing is noted once and not once a beat."
  [answered route]
  (str "GitHub answered " answered " for " route))

(def ^:private base-note-prefix "The base ")

(defn- cut-note [s n]
  (let [s (str s)] (subs s 0 (min (count s) (long n)))))

(defn base-note?
  "Is this source note the base pass's, and not the source's own?"
  [note]
  (str/starts-with? (str note) base-note-prefix))

(defn base-note-head
  "The words a base note opens with: the base and the reason, and not
  the time. The base pass compares a stored note by this head."
  [base why]
  (cut-note (str base-note-prefix "`" base "` was not read (" why ")") 300))

(defhandler note-the-source [row inp ctx]
  ;; THE SOURCE'S OWN RECORD (ticket 116dfb0d). A pass that could not
  ;; read this repository says so with the status, the route and the
  ;; time; a base the pass could not read says so with the base and the
  ;; reason (ticket 567915d7); an input with none clears the note. The
  ;; input names no field of the row, so the door is not edit-shaped.
  (assoc-in row [:data :source_note]
            (cond
              (and (some? (:answered inp))
                   (not (str/blank? (str (:route inp)))))
              (str (source-note-head (:answered inp) (:route inp))
                   " at " (:now ctx)
                   ": the token cannot read this repository, so the house"
                   " sees none of its pull requests and merges none.")

              (not (str/blank? (str (:unread inp))))
              (cut-note (str (base-note-head (:unread inp) (:because inp))
                             " at " (:now ctx)
                             ": the house cannot judge this repository's"
                             " base, so a red base opens no ticket.")
                        480))))

(defhandler note-the-floor [row inp _ctx]
  ;; THE GROOM FLOOR'S OWN RECORD (ticket 567915d7). Only what the input
  ;; names is written, so a pass that only finds the floor ticket keeps
  ;; the stamp and the count. The input names no field of the row, so
  ;; the door is not edit-shaped.
  (update row :data merge
          (cond-> {}
            (contains? inp :filed) (assoc :floor_ticket (:filed inp))
            (contains? inp :noted_at) (assoc :floor_noted_at (:noted_at inp))
            (contains? inp :open_count) (assoc :floor_count (:open_count inp)))))

;; THE DEPLOY LINE'S OWN RECORD (ticket 9a6534b7). What each door writes
;; is bench's `deploy-marks`, the same reading the pass walks it on.

(defhandler note-the-deploy-wait [row inp ctx]
  (update row :data bench/with-marks
          (bench/deploy-marks :deploy_wait (:data row) inp (:now ctx))))

(defhandler let-the-deploy-wait-go [row inp ctx]
  (update row :data bench/with-marks
          (bench/deploy-marks :deploy_let_go (:data row) inp (:now ctx))))

(defhandler note-the-deploy [row inp ctx]
  (update row :data bench/with-marks
          (bench/deploy-marks :deployed (:data row) inp (:now ctx))))

(defhandler note-the-base [row inp ctx]
  ;; THE BASE PASS'S OWN RECORD (ticket ade81ae9). The input names no
  ;; field of the row, so the door is not edit-shaped; the pass walks it
  ;; only when one of the four moved.
  (update row :data assoc
          :base_state (:verdict inp)
          :base_head (:head inp)
          :base_red_from (:red_from inp)
          :base_ticket (:ticket inp)
          :required_on_forge (:forge_requires inp)
          :base_checked_at (:now ctx)))

(def ^:private line-fields
  [:line_front :line_front_pr :line_front_waiting :line_waiting :line_at
   :line_train :lane_trains])

(defhandler write-the-line [row inp _ctx]
  ;; THE MERGE LINE'S OWN RECORD (ticket c1dfd672): the front, who waits
  ;; and the standing trains, as the merge pass computed them. Only what
  ;; the input names is written, and a nil clears the field, so a pass
  ;; that touched no train keeps the trains.
  (update row :data
          (fn [d]
            (reduce-kv (fn [d k v] (if (nil? v) (dissoc d k) (assoc d k v)))
                       d
                       (select-keys inp line-fields)))))

;; ── the law, written down as scenarios ──────────────────────────────
;;
;; Check-tier: no :given rows, and both guards read :principal and
;; nothing else. `make check-factory` judges them with no database.

(def ^:private a-policy
  {:repository "ckopsa/waymark"
   :clone_url "https://github.com/ckopsa/waymark"
   :branch_pattern "waymark/*"
   :base "main"
   :max_lines 400
   :opens_pr true
   :auto_merge true
   :rounds_per_change 3
   :formatter "runner"
   :deny ["*.env" "**/secrets/*"]
   :orientation "docs/orientation.md"})

(defscenario a-model-does-not-restate-the-policy
  "The ceiling a model works under is not a number the model may
   move. The door is walled for every agent hand, and the refusal says
   where to say so instead."
  {:kind    :repo_policy
   :attempt :restate
   :row     {:state :active :data a-policy}
   :input   (assoc a-policy :max_lines 4000)
   :as      {:id "bench-seat" :type :agent}
   :expect  {:refused :a-person-or-their-delegate-states-the-policy}})

(defscenario the-person-states-what-submit-means
  "And the door is really there for the person whose repository it is
   — one tap, no grant and no ceremony."
  {:kind    :repo_policy
   :attempt :restate
   :row     {:state :active :data a-policy}
   :input   (assoc a-policy :max_lines 600)
   :as      {:id "colton" :type :person}
   :expect  {:allowed true}})

(defscenario a-test-selection-pattern-must-compile
  "A select_pattern the rig could not compile would refuse every
   seat's test, so the restate refuses it first."
  {:kind    :repo_policy
   :attempt :restate
   :row     {:state :active :data a-policy}
   :input   (assoc a-policy :test {:workflow "tests.yml" :input "only"
                                   :select_pattern "^[A-Za-z_"})
   :as      {:id "colton" :type :person}
   :expect  {:refused :the-test-selection-pattern-compiles}})

(defscenario a-test-selection-pattern-keeps-to-what-python-compiles
  "The rig compiles the pattern with Python's re, so a Unicode
   property class that only Java reads is refused by name…"
  {:kind    :repo_policy
   :attempt :restate
   :row     {:state :active :data a-policy}
   :input   (assoc a-policy :test {:workflow "tests.yml" :input "only"
                                   :select_pattern "^\\p{L}+$"})
   :as      {:id "colton" :type :person}
   :expect  {:refused :the-test-selection-pattern-compiles}})

(defscenario the-end-of-input-anchor-is-java-only
  "…and so is the end-of-input anchor \\z, which Python 3.11 lacks…"
  {:kind    :repo_policy
   :attempt :restate
   :row     {:state :active :data a-policy}
   :input   (assoc a-policy :test {:workflow "tests.yml" :input "only"
                                   :select_pattern "^a+\\z"})
   :as      {:id "colton" :type :person}
   :expect  {:refused :the-test-selection-pattern-compiles}})

(defscenario a-possessive-quantifier-stands
  "…but Python 3.11's re compiles a possessive quantifier…"
  {:kind    :repo_policy
   :attempt :restate
   :row     {:state :active :data a-policy}
   :input   (assoc a-policy :test {:workflow "tests.yml" :input "only"
                                   :select_pattern "^a++$"})
   :as      {:id "colton" :type :person}
   :expect  {:allowed true}})

(defscenario an-atomic-group-stands
  "…and an atomic group."
  {:kind    :repo_policy
   :attempt :restate
   :row     {:state :active :data a-policy}
   :input   (assoc a-policy :test {:workflow "tests.yml" :input "only"
                                   :select_pattern "^(?>ab)$"})
   :as      {:id "colton" :type :person}
   :expect  {:allowed true}})

(defscenario a-test-selection-pattern-that-compiles-stands
  "…and a pattern that compiles is the person's to state."
  {:kind    :repo_policy
   :attempt :restate
   :row     {:state :active :data a-policy}
   :input   (assoc a-policy :test {:workflow "tests.yml" :input "only"
                                   :select_pattern "^[A-Za-z_]\\w*(?:\\.[A-Za-z_]\\w*)+$"})
   :as      {:id "colton" :type :person}
   :expect  {:allowed true}})

(defscenario the-house-never-merges-what-nothing-tested
  "A policy that says the house merges a green change names the checks
   that make it green. An empty list is refused, even from the person."
  {:kind    :repo_policy
   :attempt :restate
   :row     {:state :active :data a-policy}
   :input   (assoc a-policy :merge_by "house" :required_checks [])
   :as      {:id "colton" :type :person}
   :expect  {:refused :the-house-merges-only-what-a-check-tested}})

(defscenario the-house-merges-behind-a-named-check
  "…and with one check named, the house may merge."
  {:kind    :repo_policy
   :attempt :restate
   :row     {:state :active :data a-policy}
   :input   (assoc a-policy :merge_by "house" :required_checks ["gate"]
                   :merge_method "squash")
   :as      {:id "colton" :type :person}
   :expect  {:allowed true}})

(defscenario a-hosted-workflow-is-a-workflow-path
  "The exception names workflow files. An entry that is no path under
   .github/workflows is refused, even from the person."
  {:kind    :repo_policy
   :attempt :restate
   :row     {:state :active :data a-policy}
   :input   (assoc a-policy :hosted_workflows ["tofu.yml"])
   :as      {:id "colton" :type :person}
   :expect  {:refused :the-hosted-workflows-are-workflow-paths}})

(defscenario the-person-names-the-hosted-workflows
  "…and a list of workflow paths is the person's to state."
  {:kind    :repo_policy
   :attempt :restate
   :row     {:state :active :data a-policy}
   :input   (assoc a-policy :hosted_workflows [".github/workflows/tofu.yml"
                                               ".github/workflows/ansible.yml"])
   :as      {:id "colton" :type :person}
   :expect  {:allowed true}})

;; ── the fields, spelled once and read by two doors ──────────────────

(def ^:private formatter-choices
  {"runner" "The runner pushes a fixup commit when the format is wrong"
   "none" "Nothing formats: the push stands as the seat wrote it"})

(def ^:private merge-by-choices
  {"github" "GitHub's own auto-merge merges it"
   "house" "The engine asks the bench rig to merge it"})

(def ^:private merge-method-choices
  {"merge" "A merge commit"
   "squash" "One squashed commit"
   "rebase" "The commits, rebased onto the base"})

;; the merge train (ticket 394d0602, slice a of 3deb06ed). A later
;; strategy is one more member here, and the enum follows the keys.
(def ^:private merge-strategy-choices
  {"line" "The line: one change at a time, each brought up to date and re-checked before it merges"
   "train" "The merge train: the front and up to train_size-1 green changes behind it are tested together and land together"})

(def ^:private own-policy-fields
  "factory10's own part of the policy, as schema entries. The base —
  repository, branch_pattern, base, required_checks and
  rounds_per_change — is the kit's (`factorykit.repo-policy/core`)."
  [[:clone_url {:optional true
                :examples ["https://github.com/ckopsa/waymark"]
                :x-display
                {:raw true
                 :label "Where the bench clones it from"
                 :help "The URL the rig clones this repository from. Leave it empty for https://github.com/<the repository>, which is what a GitHub repository needs."}}
    [:maybe [:string {:max 300}]]]
   [:max_lines {:default 400
                :examples [400]
                :x-display
                {:label "The size ceiling, in lines"
                 :help "The most changed lines one submit may carry, added plus removed. The bench refuses a larger change before it commits it."}}
    [:int {:min 1 :max 100000}]]
   ;; a lane's own ceiling (ticket bacb84f2). OPTIONAL: a policy
   ;; without it keeps max_lines for every change (bench's
   ;; `lane-max-lines-of`)
   [:lane_max_lines {:optional true
                     :examples [{:orgs 3000}]
                     :x-display
                     {:raw true
                      :label "A lane's own size ceiling"
                      :spelled-by-hand "A lane prefix is any path the policy's lanes name, and no form can list them, so each pair is typed: the prefix, then its ceiling."
                      :help "A lane prefix and its ceiling in lines, as {\"orgs\": 3000}. A change whose touched paths all stand in a lane under that prefix takes that ceiling; any other change keeps the size ceiling above."}}
    [:maybe [:map-of :keyword [:int {:min 1 :max 100000}]]]]
   [:opens_pr {:default true
               :x-display
               {:label "A push opens a pull request"
                :help "True when a workflow opens the pull request as soon as the branch is pushed. The seat then holds no GitHub power at all."}}
    :boolean]
   [:auto_merge {:default true
                 :x-display
                 {:label "A green gate merges it"
                  :help "True when auto-merge merges the pull request as soon as the checks are green. False when a person merges it."}}
    :boolean]
   ;; the house's merge (ticket 4dfb00f6). OPTIONAL, because a policy
   ;; stated before these two and the kit's required_checks existed is
   ;; restated whole without them, and every reader spells the default
   ;; itself.
   [:merge_by {:optional true
               :default "github"
               :x-display
               {:label "Who merges a green change"
                :choices merge-by-choices
                :help "github turns on GitHub's own auto-merge. house is for a repository where GitHub cannot: its auto-merge needs a public repository or a paid plan. With house, the engine asks the bench rig to merge each green change every five minutes. Read only when auto-merge is true."}}
    (into [:enum] (sort (keys merge-by-choices)))]
   [:merge_method {:optional true
                   :default "merge"
                   :x-display
                   {:label "How the house merges"
                    :choices merge-method-choices
                    :help "The merge the rig asks GitHub for when the house merges a green change."}}
    (into [:enum] (sort (keys merge-method-choices)))]
   ;; the person's merge (ticket 4d59b22d). OPTIONAL for the reason the
   ;; three above are: a policy stated before it existed is restated
   ;; whole without it, and the reader spells the default itself.
   [:merge_wait_seconds {:optional true
                         :default 3600
                         :examples [3600]
                         :x-display
                         {:label "How long a green change waits on you"
                          :help "When the house does not merge this repository, a change whose checks are green and that merges clean waits this many seconds for a person. Then the house asks for the merge once, as a held call: your Allow merges it."}}
    [:int {:min 60 :max 604800}]]
   ;; one deploy at a time (ticket 47217098). OPTIONAL for the reason
   ;; merge_wait_seconds is.
   [:deploy_check {:optional true
                   :examples ["deploy"]
                   :x-display
                   {:raw true
                    :label "The job that deploys the base"
                    :help "The name of the check on the base branch whose success means that commit is deployed. After each house merge the house merges nothing more here until this check is green on a commit that holds the merge. Empty means a merge counts as deployed."}}
    [:maybe [:string {:max 200}]]]
   [:deploy_wait_seconds {:optional true
                          :default 1800
                          :examples [1800]
                          :x-display
                          {:label "How long the line waits on a deploy"
                           :help "The longest the house waits for the deploy check to report on a merge before it notes that and merges the next change. A red deploy holds the line past it."}}
    [:int {:min 60 :max 86400}]]
   ;; a required check nobody runs (ticket bc3ff12c). OPTIONAL for the
   ;; reason merge_wait_seconds is: a row that predates it reads as 30
   ;; (bench's `queued-check-minutes-of`)
   [:queued_check_minutes {:optional true
                           :default 30
                           :examples [30]
                           :x-display
                           {:label "Minutes a check may sit queued"
                            :help "The longest a required check may stay queued on a submitted change. Past it the change goes back to its seat as failing, because no runner took the check."}}
    [:int {:min 1 :max 1440}]]
   ;; the merge train (ticket 394d0602, slice a of 3deb06ed). Both
   ;; OPTIONAL for the reason merge_wait_seconds is: a row that
   ;; predates them reads as line / 4 (bench's `merge-strategy-of` and
   ;; `train-size-of`). Nothing reads them yet
   [:merge_strategy {:optional true
                     :default "line"
                     :examples ["line"]
                     :x-display
                     {:label "How the house merges"
                      :choices merge-strategy-choices
                      :help "line merges one change at a time, each brought up to date and re-checked first. train tests the front and the green changes behind it together, and lands them together. Switching is safe at any time: a train that is running finishes, or is discarded, before the line changes shape."}}
    (into [:enum] (sort (keys merge-strategy-choices)))]
   [:train_size {:optional true
                 :default 4
                 :examples [4]
                 :x-display
                 {:label "How many changes ride one train"
                  :help "How many green changes the house tests and merges together as one train, from 2 to 10. It applies only to the train strategy; the line reads none of it."}}
    [:int {:min 2 :max 10}]]
   ;; the groom floor (ticket eb515931). Both OPTIONAL for the reason
   ;; merge_wait_seconds is: a row that predates them reads as 0, which
   ;; is off, and 3600 (forge's `floor-move!`)
   [:groom_floor {:optional true
                  :default 0
                  :examples [4]
                  :x-display
                  {:label "The open queue's floor"
                   :help "When fewer tickets than this are open for this repository, the engine files one draft ticket that asks for the next batch to be groomed. 0 turns it off."}}
    [:int {:min 0 :max 1000}]]
   [:groom_floor_settle_seconds {:optional true
                                 :default 3600
                                 :examples [3600]
                                 :x-display
                                 {:label "How often the floor may ask"
                                  :help "The engine files at most one floor ticket in this many seconds, and none while the last one is still draft or open."}}
    [:int {:min 60 :max 604800}]]
   ;; ticket 08efd286: OPTIONAL, and 4 (every priority) when absent
   [:groom_floor_max_priority {:optional true
                               :default 4
                               :examples [3]
                               :x-display
                               {:label "The floor's priority line"
                                :help "The floor counts and offers only tickets at this priority or more urgent (0 is most urgent)."}}
    [:int {:min 0 :max 4}]]
   [:formatter {:default "runner"
                :x-display
                {:label "What formats the code"
                 :choices formatter-choices
                 :help "A repository that formats on CI refuses an unformatted push. The runner's fixup commit is the default, because it keeps the bench free of a toolchain."}}
    (into [:enum] (sort (keys formatter-choices)))]
   [:deny {:default []
           :examples [["*.env" "**/secrets/*"]]
           :x-display
           {:raw true
            :label "Paths the bench never serves"
            :help "Globs, one for each row. A file that matches one is never read and never written, whatever the grant says. The rig holds the same list in its own configuration; this row is what a person reads."}}
    [:vector [:string {:min 1 :max 200}]]]
   ;; the bench's test (ticket bae401d5). OPTIONAL: a repository with
   ;; no test workflow states none, and enroll then sends no `test`.
   [:test {:optional true
           :examples [{:workflow "tests.yml" :input "only"}]
           :x-display
           {:raw true
            :label "The test workflow"
            :help "The workflow the bench's test dispatches, and the name of its input that narrows the run to what a seat touched."}}
    [:map
     [:workflow {:x-display {:label "Workflow"
                             :help "The workflow file the bench's test dispatches, such as tests.yml."}}
      [:string {:min 1 :max 200}]]
     [:input {:x-display {:label "Narrowing input"
                          :help "The name of the workflow's input that narrows the run to what a seat touched."}}
      [:string {:min 1 :max 120}]]
     ;; ticket efa54182: OPTIONAL, and the rig's default when absent
     [:select_pattern {:optional true
                       :examples ["^[A-Za-z_]\\w*(?:\\.[A-Za-z_]\\w*)+$"]
                       :x-display {:raw true
                                   :label "What a test selection looks like"
                                   :help "A regular expression the bench checks a seat's test selection against before it dispatches the workflow. Leave it empty for the Clojure shape: a dotted namespace ending in -test. A Python repository states its own, such as dotted module names. The bench's rig compiles it with Python 3.11 re: keep to what Java and Python 3.11 share (character classes, groups, alternation, greedy, lazy and possessive quantifiers, atomic groups, ^ and $), and not \\p{…} or \\z."}}
      [:maybe [:string {:min 1 :max 200}]]]]]
   ;; the bench's check step (ticket 856e825c). OPTIONAL: a repository
   ;; with no check step states none, and enroll then sends no `check`.
   [:check {:optional true
            :examples [{:command "cd workqueue10 && clojure -M:check"}]
            :x-display
            {:raw true
             :label "The check step"
             :help "The command the bench's check runs after its lint, in the worktree."}}
    [:map
     [:command {:x-display {:label "Command"
                            :help "The shell command the bench's check runs after its lint, in the worktree."}}
      [:string {:min 1 :max 400}]]
     [:timeout {:optional true
                :x-display {:label "Timeout in seconds"
                            :help "How long the command may run, from 10 to 1800 seconds. Leave it empty for the rig's default."}}
      [:int {:min 10 :max 1800}]]]]
   ;; the house-runners exception (ticket 0de73a7a). OPTIONAL: a row
   ;; without it, or with an empty list, grants none, and enroll then
   ;; sends no `hosted_workflows`.
   [:hosted_workflows {:optional true
                       :examples [[".github/workflows/tofu.yml"]]
                       :x-display
                       {:raw true
                        :label "Workflows allowed on GitHub-hosted runners"
                        :help "Workflow files that may run on GitHub-hosted runners, as paths from the repository root, one for each row. The house runs CI on its own runners. Name a workflow here only when it must not go down with them, such as one that deploys or repairs those runners. Empty means no exception."}}
    [:maybe [:vector {:max 20} [:string {:min 1 :max 200}]]]]
   ;; the rig's per-repo hosted leave (ticket 83dd6dc3). OPTIONAL: a row
   ;; without it sends no `hosted_ok`, and the rig keeps its own default.
   [:hosted_ok {:optional true
                :examples [true]
                :x-display
                {:label "CI may run on GitHub-hosted runners"
                 :help "Turn this on when this repository's CI runs on GitHub-hosted runners, as a self-hosted factory's own repository does. Leave it empty for the rig's default."}}
    [:maybe :boolean]]
   ;; the person's paths (ticket 15305c4a). OPTIONAL: a row without it,
   ;; or with an empty list, keeps no path for a person.
   [:person_paths {:optional true
                   :examples [["terraform/keycloak_*.tf"]]
                   :x-display
                   {:raw true
                    :label "Paths only a person merges"
                    :help "Globs, one for each row, in the grammar of the paths the bench never serves. A change that touches a path one matches is never merged by the house: once green and clean it waits merge_wait_seconds, then asks a person for the merge. Empty means the house merges every green change as the policy says."}}
    [:maybe [:vector {:max 50} [:string {:min 1 :max 200}]]]]
   ;; the path lanes (ticket 9b27142e, part 1 of 96d24571). OPTIONAL: a
   ;; row without it, or with an empty list, puts every change in the
   ;; catch-all lane `engine`, which is implied and never declared. Each
   ;; change reads its lane from its touched paths (`bench/lane-of`);
   ;; nothing acts on the lane yet.
   [:lanes {:optional true
            :examples [[{:name "docs" :paths ["docs/**"]}
                        {:name "orgs" :paths ["orgs/**"]}]]
            :x-display
            {:label "Path lanes"
             :help "An ordered list of lanes, each a name and its globs, in the grammar of the paths only a person merges. A change is in the first lane whose globs cover every path it touches; a lane of orgs/** is one lane for each org directory (orgs/<name>). A change no lane covers, or one that spans lanes, is in the lane engine. Empty means every change is engine."}}
    [:maybe [:vector {:max 20}
             [:map
              [:name [:string {:min 1 :max 60}]]
              [:paths [:vector {:min 1 :max 50} [:string {:min 1 :max 200}]]]]]]]
   ;; the lanes' checks (ticket 929ada09). OPTIONAL: each entry maps a
   ;; lane, as `lanes` names it, to the jobs of the test workflow its
   ;; train's run needs. A train's dispatch names its lane, and the
   ;; workflow runs those jobs; a lane none names, and engine, runs all.
   [:checks {:optional true
             :examples [[{:lane "docs" :jobs ["actionlint"]}
                         {:lane "orgs" :jobs ["test-factory" "org-law" "org-findings"]}]]
             :x-display
             {:label "The jobs each lane's train runs"
              :help "One entry for each lane, as Path lanes names it, with the job names of the test workflow a train of that lane needs green. A lane of orgs/** is named orgs here. A lane no entry names, and engine, needs every job. Empty means every lane needs every job."}}
    [:maybe [:vector {:max 20}
             [:map
              [:lane [:string {:min 1 :max 60}]]
              [:jobs [:vector {:min 1 :max 50} [:string {:min 1 :max 120}]]]]]]]
   [:orientation {:default "docs/orientation.md"
                  :examples ["docs/orientation.md"]
                  :x-display
                  {:raw true
                   :label "The orientation document"
                   :help "The path a seat reads first in this repository: what the house expects of a change here. The sit answers this path with the bench."}}
    [:string {:min 1 :max 200}]]])

(def ^:private policy-order
  "Where the kit's base fields stand among factory10's own on the
  form. A field this does not name follows, in its own place."
  [:repository :clone_url :branch_pattern :base :max_lines :lane_max_lines
   :opens_pr :auto_merge :merge_by :required_checks :merge_method
   :merge_wait_seconds :deploy_check :deploy_wait_seconds
   :rounds_per_change])

(def ^:private policy-fields
  "The whole policy, as schema entries: the kit's base and factory10's
  own, in the form's order. The create door and the restate door
  collect the same fields, because a restatement is the whole
  statement again — two spellings of one policy would be two
  policies."
  (kit/statement kit/core {:policy own-policy-fields
                           :policy-order policy-order}))

(def ^:private train-schema
  "One standing train, as the merge pass writes it on `line_train` and
  on each of `lane_trains`."
  [:map
   [:branch [:string {:max 200}]]
   [:changes [:vector [:string {:max 64}]]]
   [:prs [:vector [:int {:min 1}]]]
   ;; the head each change had when the train was built, in the
   ;; order of `changes`, so a restart still knows what the train
   ;; judged (ffd36c98)
   [:heads {:optional true} [:maybe [:vector [:string {:max 64}]]]]
   [:head {:optional true} [:maybe [:string {:max 64}]]]
   [:base_head {:optional true} [:maybe [:string {:max 64}]]]
   [:run_id {:optional true} [:maybe [:string {:max 64}]]]
   ;; the policy's test workflow the checks ran (90ce5c73), so a
   ;; train with no run yet is read by the same workflow
   [:workflow {:optional true} [:maybe [:string {:max 200}]]]
   ;; a red train's halves count their trains against the train
   ;; they look in, and a cancelled run is run once more (6033c287)
   [:tries {:optional true} [:maybe [:int {:min 1}]]]
   [:size {:optional true} [:maybe [:int {:min 1}]]]
   [:retried {:optional true} [:maybe :boolean]]
   ;; the pull request a waiting landing answered (c3f0f094)
   [:pr {:optional true} [:maybe [:int {:min 1}]]]
   ;; the pull request's own run is the train's check, and none was
   ;; dispatched (e2d485c2)
   [:pr_run {:optional true} [:maybe :boolean]]
   ;; the lane a train of `lane_trains` rides in (55d584f2)
   [:lane {:optional true} [:maybe [:string {:max 200}]]]
   [:started_at :waymark/instant]])

(def ^:private engine-fields
  "What the ENGINE writes about this row, and a person never does: when
  the bench took this repository, and why it did not. They are on the
  schema and on no door's input, so no form offers them and the
  restate prefills neither (mcp_server's `engine-fields`, one module
  over)."
  [;; the groom floor (ticket eb515931): written by the forge pass when
   ;; it files a floor ticket
   [:floor_noted_at {:optional true
                     :examples ["2026-09-29T14:00:00Z"]
                     :x-display
                     {:label "Floor last noted at"
                      :help "When the engine last filed a ticket because the open queue fell below the floor."}}
    [:maybe :waymark/instant]]
   [:floor_count {:optional true
                  :examples [3]
                  :x-display
                  {:label "Open at the floor"
                   :help "How many tickets were open when the engine last filed a floor ticket."}}
    [:maybe [:int {:min 0}]]]
   [:floor_ticket {:optional true
                   :examples ["01HZQ7Y7F2R3W4V5X6Y7Z8A9B1"]
                   :x-display
                   {:raw true
                    :label "The floor ticket"
                    :help "The ticket the engine filed the last time the open queue fell below the floor. While it is draft or open, no second floor ticket is filed, whatever its title says now."}}
    [:maybe [:string {:max 64}]]]
   [:enrolled_at {:optional true
                  :examples ["2026-09-19T14:00:00Z"]
                  :x-display
                  {:label "Enrolled at"
                   :help "When the bench rig took this repository. Empty means the bench does not hold it yet, and the retry pass offers it again."}}
    [:maybe :waymark/instant]]
   [:note {:optional true
           :examples ["The bench has not enrolled this repository: the clone failed."]
           :x-display
           {:widget "prose"
            :label "Note"
            :help "What the engine has to say about this row — the reason the bench did not enrol the repository, and nothing when it did."}}
    [:maybe [:string {:max 500}]]]
   ;; the GitHub source's own note (ticket 116dfb0d): a repository the
   ;; token cannot read otherwise costs only a log line, and a green
   ;; pull request there never merges while nobody is told
   [:source_note {:optional true
                  :examples ["GitHub answered 403 for GET /repos/ckopsa/waymark-doors/pulls at 2026-09-27T14:00:00Z: the token cannot read this repository, so the house sees none of its pull requests and merges none."]
                  :x-display
                  {:widget "prose"
                   :label "What the GitHub source could not read"
                   :help "The status and the route of the last pass that could not read this repository's pull requests, and when. Empty when the last pass read them."}}
    [:maybe [:string {:max 500}]]]
   ;; the GitHub source's cursor for this repository (ticket c07b581f):
   ;; stored, so a boot starts where the last pass stopped and does not
   ;; read every pull request again. It is GitHub's stamp and never the
   ;; engine's clock (`github/high-water`), so it stands still while no
   ;; pull request moves: an old cursor is a quiet repository, and the
   ;; pass's own clock is `forge_pass_at` (tickets 028b292e, e674e558)
   [:forge_cursor {:optional true
                   :examples ["2026-10-01T20:32:00Z"]
                   :x-display
                   {:raw true
                    :label "Pull requests read up to"
                    :help "The newest change GitHub showed the source in this repository, by GitHub's own stamp. The next pass asks for what moved after it. It stands still while no pull request moves, so an old time here means a quiet repository and not a pass that stopped: Forge pass ran at says when the pass last ran, and What the GitHub source could not read says when it failed."}}
    [:maybe [:string {:max 64}]]]
   ;; the pass's own clock (ticket e674e558): `base_checked_at` stands
   ;; still on a held pass and on a base that was not read, so the pass
   ;; stamps this at its end, whatever it read
   [:forge_pass_at {:optional true
                    :examples ["2026-10-10T02:46:00Z"]
                    :x-display
                    {:label "Forge pass ran at"
                     :help "When the forge pass last ran over this repository, by the engine's clock. Every pass writes this at its end, also a pass whose calls were held by GitHub's rate limit and a pass GitHub did not answer, so a time that stands still here means the pass stopped. What the GitHub source could not read and Base read at say what the pass read."}}
    [:maybe :waymark/instant]]
   ;; whether GitHub's events arrive (ticket 004d9509): the forge pass
   ;; reads the `github` integration's newest receipts and writes these
   ;; with its stamp, so a repository whose webhook was never made is
   ;; named and not left to the timer without a word
   [:github_event_at {:optional true
                      :examples ["2026-12-24T18:02:00Z"]
                      :x-display
                      {:label "Last GitHub event at"
                       :help "When the newest event GitHub sent the github integration for this repository arrived, by the receipt's own time. Empty with GitHub events read at set means none ever arrived: the repository has no webhook, and its pull requests move only on the forge pass's timer."}}
    [:maybe :waymark/instant]]
   [:github_events_read_at {:optional true
                            :examples ["2026-12-25T09:00:00Z"]
                            :x-display
                            {:label "GitHub events read at"
                             :help "When the forge pass last read the github integration's receipts for this repository. Empty while the house has no github integration."}}
    [:maybe :waymark/instant]]
   ;; the base branch's own state (ticket ade81ae9), so a person reads
   ;; whether main is red without opening GitHub
   [:base_state {:optional true
                 :x-display
                 {:label "The base branch is"
                  :help "What the checks on the head of the base branch said at the last pass that saw them move: green, red, or unknown while one is still running. Empty until the first read."}}
    [:maybe [:enum "green" "red" "unknown"]]]
   [:base_head {:optional true
                :examples ["1f0c2d3e4a5b60718293a4b5c6d7e8f901234567"]
                :x-display
                {:raw true
                 :label "The base branch's head"
                 :help "The commit those checks ran on."}}
    [:maybe [:string {:max 64}]]]
   [:base_red_from {:optional true
                    :examples ["1f0c2d3e4a5b60718293a4b5c6d7e8f901234567"]
                    :x-display
                    {:raw true
                     :label "Red since"
                     :help "The first red head after a green one, while the base is not green again. Empty when the pass cannot tell."}}
    [:maybe [:string {:max 64}]]]
   [:base_ticket {:optional true
                  :examples ["01HZQ7Y7F2R3W4V5X6Y7Z8A9B1"]
                  :x-display
                  {:raw true
                   :label "The red-base ticket"
                   :help "The ticket the engine opened the last time the base stayed red. While it has not ended, a later red head is written on it and no second ticket is opened."}}
    [:maybe [:string {:max 64}]]]
   [:base_checked_at {:optional true
                      :examples ["2026-09-27T19:30:00Z"]
                      :x-display
                      {:label "Base read at"
                       :help "When the pass last read the base branch's head, by the engine's clock. Every pass that reads it writes this, whether or not the state moved, so a time that stands still here means the pass stopped or could not read the base."}}
    [:maybe :waymark/instant]]
   ;; the base branch's protection (ticket 3166eb5a), so a guard reads
   ;; whether each of required_checks is enforced by the forge
   [:required_on_forge {:optional true
                        :examples [["gate"]]
                        :x-display
                        {:raw true
                         :label "Checks the forge requires"
                         :help "The status checks GitHub's branch protection requires on the base branch, as the last base pass read them. Empty when the pass could not read the protection, or the policy names no required checks."}}
    [:maybe [:vector [:string {:max 200}]]]]
   ;; one deploy at a time (ticket 47217098): the merge pass writes the
   ;; house's merges here, and the forge pass takes each off once the
   ;; deploy check is green on a base commit that holds it
   [:deploy_waits_on {:optional true
                      :examples [["2847912e-7783-4651-bead-61eab0492776 47217098-4c6a-484d-88c0-f6eb69ab820c 250"]]
                      :x-display
                      {:raw true
                       :label "Merges not deployed yet"
                       :help "Each house merge whose deploy the line waits on: the change, its ticket and its pull request. The house merges nothing more in this repository while one is here."}}
    [:maybe [:vector [:string {:max 200}]]]]
   [:deploy_waiting_since {:optional true
                           :examples ["2026-09-28T12:00:00Z"]
                           :x-display
                           {:label "Waiting on a deploy since"
                            :help "When the oldest merge above was made."}}
    [:maybe :waymark/instant]]
   [:deployed_head {:optional true
                    :examples ["1f0c2d3e4a5b60718293a4b5c6d7e8f901234567"]
                    :x-display
                    {:raw true
                     :label "The last deployed commit"
                     :help "The newest base commit the forge pass saw the deploy check green on."}}
    [:maybe [:string {:max 64}]]]
   [:deployed_at {:optional true
                  :examples ["2026-09-28T12:00:00Z"]
                  :x-display
                  {:label "Deployed at"
                   :help "When the forge pass first saw that commit deployed."}}
    [:maybe :waymark/instant]]
   [:deploy_state {:optional true
                   :x-display
                   {:label "The last deploy was"
                    :help "What the deploy check said at its last finish: green, or red, which holds the line until it is green again."}}
    [:maybe [:enum "green" "red"]]]
   [:deploy_note {:optional true
                  :examples ["The line waits on the deploy of #250, since 2026-09-28T12:00:00Z."]
                  :x-display
                  {:widget "prose"
                   :label "What the line waits for"
                   :help "The deploy the house's merge line waits on and since when, a red deploy, or a wait the house gave up on."}}
    [:maybe [:string {:max 500}]]]
   ;; the house's merge line (ticket b85aded5): the merge pass writes
   ;; these each time the line moves, as a maintenance write, and
   ;; clears them when no change stands in the line
   [:line_front {:optional true :filter #{:eq}
                 :examples ["2847912e-7783-4651-bead-61eab0492776"]
                 :x-display
                 {:raw true
                  :label "The front of the merge line"
                  :help "The change the house brings up to date next. Only the front is brought up to date; the others wait their turn. Empty when no change stands in the line."}}
    [:maybe [:string {:max 64}]]]
   [:line_front_pr {:optional true
                    :examples [250]
                    :x-display
                    {:label "The front's pull request"
                     :help "The number of the front's pull request."}}
    [:maybe [:int {:min 1}]]]
   [:line_front_waiting {:optional true :filter #{:eq :in}
                         :x-display
                         {:label "The front waits on"
                          :choices {"update" "It was just brought up to date, and its checks run on the new head"
                                    "checks" "Its checks are still running"
                                    "github" "Its checks are green, and GitHub has not judged it mergeable yet"
                                    "merge" "It was offered the merge, and GitHub has not merged it yet"
                                    "train" "It rides a train, and the train's checks run"}}}
    [:maybe [:enum "update" "checks" "github" "merge" "train"]]]
   [:line_waiting {:optional true
                   :examples [2]
                   :x-display
                   {:label "Changes waiting behind it"
                    :help "How many other changes stand in the line behind the front."}}
    [:maybe [:int {:min 0}]]]
   [:line_at {:optional true
              :examples ["2026-09-28T12:00:00Z"]
              :x-display
              {:label "Line read at"
               :help "When the merge pass last wrote the line, which it does when the line moves."}}
    [:maybe :waymark/instant]]
   ;; the merge train (ticket 394d0602): the train that stands now, as
   ;; the merge pass writes it. Nothing writes it yet
   [:line_train {:optional true
                 :examples [{:branch "train/ckopsa/waymark/1"
                             :changes ["2847912e-7783-4651-bead-61eab0492776"]
                             :prs [250]
                             :heads ["9a8b7c6d5e4f30211203f4e5d6c7b8a998765432"]
                             :head "1f0c2d3e4a5b60718293a4b5c6d7e8f901234567"
                             :base_head "0e1d2c3b4a5968778695a4b3c2d1e0f912345678"
                             :run_id "123456789"
                             :workflow "tests.yml"
                             :started_at "2026-09-29T12:00:00Z"}]
                 :x-display
                 {:raw true
                  :label "The train"
                  :help "The changes that ride one train together: its branch, their changes and pull requests, the head each change had when the train was built, the train's head and the base head it was built on, the check run that tests it, and when it started. Empty when no train stands."}}
    [:maybe train-schema]]
   ;; a train per lane (ticket 55d584f2): `line_train` is the engine
   ;; lane's, and each other lane's train stands here with its `lane`
   [:lane_trains {:optional true
                  :examples [[{:branch "train/ckopsa/waymark/7"
                               :changes ["2847912e-7783-4651-bead-61eab0492776"]
                               :prs [251]
                               :lane "docs"
                               :started_at "2026-09-29T12:00:00Z"}]]
                  :x-display
                  {:raw true
                   :label "The trains of the other lanes"
                   :help "The trains that stand now in lanes other than engine, each with its lane, shaped as The train. A train never mixes lanes, and the trains of different lanes ride and land at once. Empty when none stands."}}
    [:maybe [:vector train-schema]]]])

;; ── the summary line: where the merge line stands ───────────────────
;; A list panel shows a row's summary line and nothing else (ticket
;; b5a9b790), so the line says what the row already holds: what needs a
;; person first (a red base, a held deploy), then the front of the
;; merge line, then the count behind it.

(def ^:private summary-budget
  "The longest summary line, in characters. A part that does not fit is
  left out whole, and so is every part after it."
  100)

(def ^:private ^DateTimeFormatter since-format
  (.withZone (DateTimeFormatter/ofPattern "MM-dd HH:mm'Z'") ZoneOffset/UTC))

(def github-silent-hours
  "How long after the newest GitHub event a repository's pull requests
  may move before its events are said to have stopped (ticket
  004d9509)."
  24)

(defn github-silence
  "What the policy's data says of GitHub's events, or nil: `:none` when
  the pass read the receipts and none ever named this repository,
  `:stopped` when its pull requests moved (`forge_cursor`) more than
  `github-silent-hours` after the newest event. Pure."
  [data]
  (let [read-at (instant-of (:github_events_read_at data))
        heard (instant-of (:github_event_at data))
        moved (instant-of (:forge_cursor data))]
    (cond
      (nil? read-at) nil
      (nil? heard) :none
      (and moved (.isAfter moved (.plus heard (Duration/ofHours github-silent-hours))))
      :stopped)))

(defn- waited
  "How long since `since`, in the one unit a panel row has room for."
  [^Instant since ^Instant now]
  (let [m (max 0 (.toMinutes (Duration/between since now)))]
    (cond
      (< m 60) (str m "m")
      (< m (* 48 60)) (str (quot m 60) "h")
      :else (str (quot m (* 24 60)) "d"))))

(defn summary-line
  "The policy's summary line, composed from the row's data: the
  repository, then a red base, a held or red deploy and GitHub's
  events when they never came or stopped, then the front
  pull request and what it waits on, then how many stand behind it,
  then the deploy or base state when nothing above said it, then
  `manual merge` when the house does not merge here. Pure: `now` is
  the caller's clock."
  [data state now]
  (let [{:keys [repository base_state base_checked_at deploy_state
                deploy_waits_on deploy_waiting_since line_front_pr
                line_front_waiting line_waiting auto_merge]} data
        red-base? (= "red" base_state)
        since (instant-of deploy_waiting_since)
        deploy (cond
                 since (str "deploy waiting " (waited since now))
                 (seq deploy_waits_on) "deploy waiting"
                 (= "red" deploy_state) "deploy red")
        parts [(when (= "retired" (some-> state name)) "retired")
               (when red-base?
                 (if-some [at (instant-of base_checked_at)]
                   (str "base red since " (.format since-format at))
                   "base red"))
               deploy
               (case (github-silence data)
                 :none "no GitHub events"
                 :stopped (str "GitHub events stopped "
                               (.format since-format
                                        (instant-of (:github_event_at data))))
                 nil)
               (if line_front_pr
                 (str "#" line_front_pr " front"
                      (when line_front_waiting
                        (str ", waiting on " line_front_waiting)))
                 "line empty")
               (when line_front_pr (str (or line_waiting 0) " behind"))
               (cond
                 deploy nil
                 (= "green" deploy_state) "deploy green"
                 (and base_state (not red-base?)) (str "base " base_state))
               (when (false? auto_merge) "manual merge")]]
    (reduce (fn [line part]
              (let [longer (str line " · " part)]
                (if (<= (count longer) summary-budget)
                  longer
                  (reduced line))))
            (str repository)
            (remove nil? parts))))

(defn- summary-of-row [row]
  (summary-line (:data row) (:state row) (summary/now)))

(def unenrolled-card
  "What an active policy the bench does not hold yet says to the owner
  (docs/spec-first-run.md R-6.1, ticket d4c94030). ticket's
  `the-bench-holds-the-repository` refuses `groom` with it, word for
  word."
  "The bench does not hold this repository yet. It takes it once the GitHub token is entered, and a seat builds here from then on.")

(defn owner-card
  "A policy's setup card. While the policy is active and not enrolled,
  the enrolment sentence (R-6.1): the card clears when `mark_enrolled`
  stamps `enrolled_at`. Then (R-8.2), while one of its required_checks
  is not among the checks the base pass read as required on the forge,
  the sentence that tells the owner to make it one. nil once every one
  is enforced, and nil while required_on_forge is absent — protection
  that cannot be read is no alarm. Then, while GitHub's events never
  came or stopped (`github-silence`, ticket 004d9509), the sentence
  that tells the owner to look at the webhook. It reads the policy row
  alone."
  [row _]
  (let [d (:data row)
        on-forge (:required_on_forge d)]
    (when (= "active" (some-> (:state row) name))
      (or
       (cond
         (nil? (:enrolled_at d))
         unenrolled-card

         (some? on-forge)
         (when-some [missing (seq (remove (set on-forge) (:required_checks d)))]
           (str "After you merge the repo-kit pull request, make "
                (clojure.string/join ", " (map #(str "`" % "`") missing))
                (if (next missing) " required checks" " a required check")
                " on your default branch: it is what the merge waits on.")))
       (case (github-silence d)
         :none (str "GitHub has sent no event for this repository: add a "
                    "webhook to the github integration, with its secret, "
                    "so pull requests move as they happen and not only on "
                    "the forge pass's timer.")
         :stopped (str "GitHub's events for this repository stopped at "
                       (instant-of (:github_event_at d))
                       " while its pull requests still moved: read the "
                       "webhook's recent deliveries in the repository's "
                       "settings.")
         nil)))))

;; ── :repo_policy — what submit means, as a row ──────────────────────

(def ^:private factory10s-own
  "Everything of factory10's repo_policy that is not the kit's base.
  The machine, the index, the base fields, the schemas and the machine
  of restate, retire, restore and note_source are
  `factorykit.repo-policy/core`'s and its `build`'s."
  {:kind :repo_policy
   :plural "repo_policies"
   ;; forge_retry is retired (ticket 7b29981f): nothing reads or writes
   ;; it since the change pass stopped minting rows, so `plan` strips
   ;; the stored values in one reviewed UPDATE
   :renames {:fields {:forge_retry nil}}
   ;; the day job's configuration, not the family's — see the ns
   ;; docstring
   :nav :secondary
   ;; the template is the fallback, and what a redacted read answers;
   ;; the line a reader sees is the composed one (waymark10.summary/line)
   :summary "{data.repository} · {state}"
   :summary-fn summary-of-row
   :label-template "{data.repository}"
   :display {:title "{data.repository}"}
   :filterable {:state #{:eq :in} :repository #{:eq}}
   ;; the collection a reader opens IS the policies the bench obeys
   :default-filters {:state "active"}
   :sortable {:fields [:repository] :default "repository"}
   ;; THE CREATE FORM IS THE WHOLE POLICY AND NOTHING ELSE. A person
   ;; states every number the first time, and the defaults above are
   ;; what the form offers; the engine's fields are on the schema so
   ;; a reader sees them and on no form so a person never writes them.
   ;; The kit writes both schemas from these three.
   :policy own-policy-fields
   :policy-order policy-order
   :engine engine-fields
   ;; which repositories the house works and which checks it wants are
   ;; a manager's to say (R-3.2): create, restate, retire and restore
   :create-guards [a-person-or-their-delegate-states-the-policy
                   roles/a-manager
                   the-house-merges-only-what-a-check-tested
                   the-test-selection-pattern-compiles
                   the-hosted-workflows-are-workflow-paths]
   ;; …and the rig is told at the birth (R-2): a create cannot walk a
   ;; door on a row that does not exist yet
   :on-create enrol-at-birth
   ;; an enrolled policy whose required checks the forge does not
   ;; enforce yet waits on the solo owner (R-8.2)
   :owner-card owner-card
   :actions
   {:restate
    {:guards [a-person-or-their-delegate-states-the-policy
              roles/a-manager
              the-house-merges-only-what-a-check-tested
              the-test-selection-pattern-compiles
              the-hosted-workflows-are-workflow-paths
              ;; last, so a call that is held is one the walls above
              ;; would let the person's Allow run
              only-a-person-widens-the-hosted-workflows
              only-a-person-turns-hosted-ok-on
              only-a-person-loosens-the-merge-gate
              only-a-person-frees-the-person-paths]
     :handler restate-the-policy
     :record true
     ;; the form opens on the policy that stands, so a person changes
     ;; one number and restates the rest as it was. The engine's own
     ;; two fields are absent here for the reason they are absent from
     ;; the create form: a person does not state them. The prefill IS
     ;; the input's fields, read from them, so a field added to the
     ;; policy is never left out of it (ticket e3423674: a patch that
     ;; named `check` reset groom_floor to its default). The kit writes
     ;; the input and the prefill, both from the stated fields
     :safety {:idempotent true :reversible true :confirm false}
     :display {:label "Restate" :style :primary :order 1
               :description "State what submit means in this repository again, whole"}}

    :retire
    {:guards [a-person-or-their-delegate-states-the-policy roles/a-manager]
     :handler unenrol-the-repository
     :safety {:idempotent true :reversible true :confirm true
              :consequence "The bench stops working this repository: a submit reads no policy and refuses. Nothing is deleted, and one tap brings it back."}
     :display {:label "Retire" :style :danger :order 9
               :description "Put this policy away — the house does not work this repository now"}}

    :restore
    {:guards [a-person-or-their-delegate-states-the-policy roles/a-manager]
     :handler enrol-the-repository-again
     :safety {:idempotent true :reversible true :confirm false}
     :display {:label "Restore" :order 2
               :description "Work this repository again, under the policy as it stands"}}

    ;; THE RETRY'S OWN DOOR (R-4). Hidden, and the engine's hand alone:
    ;; a person never meets it, and the model cannot see it. A
    ;; self-loop, because taking a repository does not move the policy.
    ;; The rig's bare path rides as the input: it is the rig's own
    ;; answer and no field of the row, so the log says where the clone
    ;; landed and a second pass is a second call rather than a replay
    ;; of the first. (A field the row already holds would make this
    ;; door edit-shaped in the usability battery's eyes.)
    :mark_enrolled
    {:from #{:active} :to :active
     :guards [the-engine-marks-the-enrolment]
     :handler mark-the-enrolment
     :input [:map
             [:bare {:optional true
                     :examples ["/var/lib/bench/ckopsa/waymark/bare.git"]
                     :x-display {:hidden true :raw true
                                 :label "The bare clone"}}
              [:maybe [:string {:max 300}]]]]
     :safety {:idempotent true :reversible false :confirm false}
     :display {:label "Enrolled" :order 4
               :description "The bench took this repository and the engine says when"}}

    ;; THE SOURCE'S OWN DOOR (ticket 116dfb0d). Hidden, and the engine's
    ;; hand alone, for mark_enrolled's reasons. A status and a route
    ;; write the note; an input with neither clears it.
    :note_source
    {:guards [the-engine-notes-the-source]
     :handler note-the-source
     :input [:map
             [:answered {:optional true
                         :examples [403]
                         :x-display {:hidden true
                                     :label "The status GitHub answered"}}
              [:maybe [:int {:min 100 :max 599}]]]
             [:route {:optional true
                      :examples ["GET /repos/ckopsa/waymark-doors/pulls"]
                      :x-display {:hidden true :raw true
                                  :label "The route that refused"}}
              [:maybe [:string {:max 200}]]]
             [:unread {:optional true
                       :examples ["main"]
                       :x-display {:hidden true :raw true
                                   :label "The base the pass could not read"}}
              [:maybe [:string {:max 200}]]]
             [:because {:optional true
                        :examples ["no head"]
                        :x-display {:hidden true
                                    :label "Why the base was not read"}}
              [:maybe [:string {:max 300}]]]]
     :safety {:idempotent true :reversible false :confirm false}
     :display {:label "Source noted" :order 5
               :description "The GitHub source says whether it could read this repository"}}

    ;; THE BASE PASS'S OWN DOOR (ticket ade81ae9). Hidden, and the
    ;; engine's hand alone, for note_source's reasons.
    :note_base
    {:from #{:active} :to :active
     :guards [the-engine-notes-the-base]
     ;; :ref-unjudged — the engine's own hand names the red-base ticket
     ;; it filed, and no person reaches this door
     :waives #{:ref-unjudged}
     :handler note-the-base
     :input [:map
             [:verdict {:optional true
                        :x-display {:hidden true
                                    :label "What the base's checks said"}}
              [:maybe [:enum "green" "red" "unknown"]]]
             [:head {:optional true
                     :x-display {:hidden true :raw true
                                 :label "The base's head"}}
              [:maybe [:string {:max 64}]]]
             [:red_from {:optional true
                         :x-display {:hidden true :raw true
                                     :label "The first red head"}}
              [:maybe [:string {:max 64}]]]
             [:ticket {:optional true :kind :ticket
                       :x-display {:hidden true :raw true
                                   :label "The red-base ticket"}}
              [:maybe :waymark/ref]]
             [:forge_requires {:optional true
                               :x-display {:hidden true :raw true
                                           :label "Checks the forge requires"}}
              [:maybe [:vector [:string {:max 200}]]]]]
     :safety {:idempotent true :reversible false :confirm false}
     :display {:label "Base noted" :order 6
               :description "The GitHub source says what the base branch's checks say"}}

    ;; THE GROOM FLOOR'S OWN DOOR (ticket 567915d7). Hidden, and the
    ;; engine's hand alone, for note_source's reasons: the floor ticket's
    ;; filing is a line in this policy's history.
    :note_floor
    {:from #{:active} :to :active
     :guards [the-engine-notes-the-floor]
     :handler note-the-floor
     :input [:map
             [:filed {:optional true
                      :examples ["01HZQ7Y7F2R3W4V5X6Y7Z8A9B1"]
                      :x-display {:hidden true :raw true
                                  :label "The floor ticket"}}
              [:maybe [:string {:max 64}]]]
             [:noted_at {:optional true
                         :examples ["2026-09-29T14:00:00Z"]
                         :x-display {:hidden true
                                     :label "When the floor ticket was filed"}}
              [:maybe :waymark/instant]]
             [:open_count {:optional true
                           :examples [3]
                           :x-display {:hidden true
                                       :label "How many were open"}}
              [:maybe [:int {:min 0}]]]]
     :safety {:idempotent true :reversible false :confirm false}
     :display {:label "Floor noted" :order 7
               :description "The forge pass says which ticket the groom floor filed"}}

    ;; THE DEPLOY LINE'S OWN DOORS (ticket 9a6534b7). Hidden, and the
    ;; engine's hand alone, for note_source's reasons: the merge pass
    ;; and the forge pass walk them, so this policy's history says when
    ;; the line stopped for a deploy, and why it went on.
    :deploy_wait
    {:from #{:active} :to :active
     :guards [the-engine-walks-the-deploy-line]
     :handler note-the-deploy-wait
     :input [:map
             [:merged {:optional true
                       :examples ["2847912e-7783-4651-bead-61eab0492776"]
                       :x-display {:hidden true :raw true
                                   :label "The merged change"}}
              [:maybe [:string {:max 64}]]]
             [:merged_for {:optional true
                           :examples ["47217098-4c6a-484d-88c0-f6eb69ab820c"]
                           :x-display {:hidden true :raw true
                                       :label "Its ticket"}}
              [:maybe [:string {:max 64}]]]
             [:number {:optional true
                       :examples [250]
                       :x-display {:hidden true
                                   :label "Its pull request"}}
              [:maybe :int]]
             [:held_because {:optional true
                     :examples ["The line waits on the deploy of #250, since 2026-09-28T12:00:00Z."]
                     :x-display {:hidden true
                                 :label "What the line waits for"}}
              [:maybe [:string {:max 500}]]]]
     :safety {:idempotent false :reversible false :confirm false}
     :display {:label "The line waits for a deploy" :order 9
               :description "The line waits for a house merge's deploy before it merges here again"}}

    :deploy_let_go
    {:from #{:active} :to :active
     :guards [the-engine-walks-the-deploy-line]
     :handler let-the-deploy-wait-go
     :input [:map
             [:why {:optional true
                    :examples ["The deploy of #250 did not report on deploy within 1800 seconds; the line went on at 2026-09-28T12:30:00Z."]
                    :x-display {:hidden true
                                :label "Why the line went on"}}
              [:maybe [:string {:max 500}]]]]
     :safety {:idempotent true :reversible false :confirm false}
     :display {:label "The line let the deploy go" :order 10
               :description "The line stopped waiting for a deploy that did not report, and went on"}}

    :deployed
    {:from #{:active} :to :active
     :guards [the-engine-walks-the-deploy-line]
     :handler note-the-deploy
     :input [:map
             [:verdict {:x-display {:hidden true
                                    :label "What the deploy check said"}}
              [:enum "green" "red"]]
             [:head {:optional true
                     :examples ["1f0c2d3e4a5b60718293a4b5c6d7e8f901234567"]
                     :x-display {:hidden true :raw true
                                 :label "The base commit it ran on"}}
              [:maybe [:string {:max 64}]]]
             [:left {:optional true
                     :examples [["2847912e-7783-4651-bead-61eab0492776 47217098-4c6a-484d-88c0-f6eb69ab820c 250"]]
                     :x-display {:hidden true :raw true
                                 :label "The merges it does not hold"}}
              [:maybe [:vector [:string {:max 200}]]]]
             [:red_because {:optional true
                     :examples ["deploy finished failure at 1f0c2d3; the house merges nothing more here until it is green."]
                     :x-display {:hidden true
                                 :label "What the red deploy holds"}}
              [:maybe [:string {:max 500}]]]]
     :safety {:idempotent true :reversible false :confirm false}
     :display {:label "Deploy noted" :order 11
               :description "The forge pass says whether the deploy check was green or red, and which merges it holds"}}

    ;; THE MERGE LINE'S OWN DOOR (ticket c1dfd672). Hidden, and the
    ;; engine's hand alone, for note_source's reasons: a front that moves
    ;; and a train built or gone is a line in this policy's history. The
    ;; merge pass walks it only when a mark moved, so a quiet pass writes
    ;; no history.
    :line
    {:from #{:active} :to :active
     :guards [the-engine-places-the-line]
     :handler write-the-line
     :input [:map
             [:line_front {:optional true
                           :x-display {:hidden true :raw true
                                       :label "The front of the merge line"}}
              [:maybe [:string {:max 64}]]]
             [:line_front_pr {:optional true
                              :x-display {:hidden true
                                          :label "The front's pull request"}}
              [:maybe [:int {:min 1}]]]
             [:line_front_waiting {:optional true
                                   :x-display {:hidden true
                                               :label "The front waits on"}}
              [:maybe [:enum "update" "checks" "github" "merge" "train"]]]
             [:line_waiting {:optional true
                             :x-display {:hidden true
                                         :label "Changes waiting behind it"}}
              [:maybe [:int {:min 0}]]]
             [:line_at {:optional true
                        :x-display {:hidden true :label "Line read at"}}
              [:maybe :waymark/instant]]
             [:line_train {:optional true
                           :x-display {:hidden true :raw true
                                       :label "The train"}}
              [:maybe train-schema]]
             [:lane_trains {:optional true
                            :x-display {:hidden true :raw true
                                        :label "The trains of the other lanes"}}
              [:maybe [:vector train-schema]]]]
     ;; :edit-shape — the input names the row's own line fields, and the
     ;; merge pass computes them; no person edits them here
     :waives #{:edit-shape}
     :safety {:idempotent true :reversible false :confirm false}
     :display {:label "Line placed" :order 8
               :description "The merge pass says which change fronts the line, how many wait, and which trains stand"}}}
   ;; The delegate's allow — an agent whose principal names whom it
   ;; acts for — is the suite's to prove (bench_test): a check-tier
   ;; scenario's actor carries id, roles and type, and no acts-for.
   :scenarios [a-model-does-not-restate-the-policy
               the-person-states-what-submit-means
               the-house-never-merges-what-nothing-tested
               the-house-merges-behind-a-named-check]})

(defresource repo-policy (kit/build kit/core factory10s-own))
