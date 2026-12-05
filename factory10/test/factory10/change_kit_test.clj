(ns factory10.change-kit-test
  "factory10's change kind is composed through `factorykit.change/build`
  (ticket ce3dd7b1), and the composition changed nothing: the
  declaration the engine serves is the one it served when the kind was
  one literal map. The pin below is the digest of that literal's
  declaration, taken on the commit before the kit; a change to the kind
  that is meant moves the pin with it. Ticket 48f9605b moved it:
  `close_without_pr` leaves `failing` and `stuck` for the kit's sweep
  behind `the-engine-closes-a-stopped-change`, and writes its sentence
  to `superseded_by`. Ticket 7e12f1e8 moved it: `close_without_pr`'s
  one-way sentence says the house opens the change again only when its
  ticket is queued again after the close. Ticket 7aff6a5c moved it:
  `line_why` may say `org_plan_waits_go_live`. Ticket ccc3ecae moved it:
  `born_from` is filterable by :eq, so a declarative guard finds a
  ticket's change by it. Ticket 14d32fc4 moved it: submit's
  `the-repository-has-a-policy` is an `exists` over `repo_policy`, and
  its three other walls say `:check-tier :given`. Ticket e0ff6d71 moved
  it: `line_why` may say `org_plan_retired`. Ticket 50f09817 moved it:
  the change records `last_round_kind`, and a submit that only merges
  the base passes the round ceiling. Ticket 59cd3e78 moved it:
  `release_lane` lets the mayor release a change held for an open org
  plan's lane, and writes `lane_released`. Ticket bc6a8732 moved it:
  `observe`, `adopt`, `discard` and `take_domain` are each one
  `:to :same` door, and their old per-state copies are `:aliases`.
  Ticket 56c97770 moved it: the change holds its `pull_request` row's
  id, unique and filterable, written by the mirror's hidden `link`.
  Ticket 995570f0 moved it: `checks_red` lands a pull request's red in
  `failing` or `stuck` by the change's rounds, and `recover` takes the
  head its green verdict judged and refuses one failing on its landing.
  Ticket 1ed59295 moved it: the house's hidden `merge_asked` writes the
  head it asked the rig at and a parked refusal on the row.
  Ticket a1a133ca moved it: the mirror's hidden `update_asked` and
  `rerun_asked` write the head the house asked `update_branch` and
  `rerun` at (`updated_head`, `current_head`, `rerun_head`). Ticket
  423164bf moved it: the hidden `refresh_head` writes the head and merge
  word its pull request's subscription walks in. Ticket e6729daa moved
  it: the merge pass walks the hidden `hold`, `release` and `line`, and
  the change records `held_as` and `held_why`. Ticket 1ae1afbc moved
  it: a merge train's hidden `train_done` writes the head it sent its
  lane one at a time at, and why, on each change it carried. Ticket
  0c2940ca moved it: a held change's `held_as` and `held_why` are
  cleared when it leaves `submitted`. Ticket 3806fb22 moved it: the
  hidden `wait_started` and `wait_cleared` keep the person's merge wait
  on the row (`merge_wait_head`, `merge_wait_since`). Ticket fa5e8b1a
  moved it: a change `stick` or `checks_red` leaves stuck sends its
  ticket to draft, and the two doors' one-way sentences say so. Ticket
  e9a985d4 moved it: the hidden `ask_merge` raises a person's merge ask
  from the change's own history and writes `merge_ask_head`. Ticket
  20a962be moved it: the hidden engine-only `opened` writes the number,
  url, change_id and head of the pull request GitHub's event opened.
  Ticket 6a530e5d moved it: the hidden `follow_facts` writes the draft,
  touched paths, missing checks and behind-base its pull request's
  subscription walks in. Ticket 04e40648 moved it: the hidden
  `rerun_interrupted` writes the head its pull request's
  `checks_interrupted` re-ran once (`rerun_head`), and `rerun_note` when
  that head dies again. Ticket 3e8a33f2 moved it: `checks_red` takes an
  optional `conflicts`, the paths its pull request's conflicted head
  carries. Ticket 21ed7de6 moved it: the engine-only hidden
  `landing_read` reads a submitted change's landing from `submitted` and
  `failing`, and writes `landing_read_at` while it still runs. Ticket
  449fcdff moved it: `recover` carries
  `green-checks-do-not-recover-a-held-conflict`, so a green walk at the
  head the rig found conflicting does not recover the change. Ticket
  a9d8aed2 moved it: `follow_facts` also writes the title, files_changed,
  lines_added, lines_removed, labels and review_state its pull request's
  subscription walks in. Ticket 53319e32 moved it: `landing_read` may
  close a change whose landing opened no pull request when its ticket
  is over, and its one-way sentence says so. Ticket a414339b moved it:
  `observe`, `adopt` and `note_adoption` are gone, with their aliases,
  and `adoption_note` is retired through `:renames`. Ticket 5530cfdf
  moved it: `ask_merge` carries `the-ask-is-at-the-waiting-head`, so an
  ask the engine scheduled at `wait_started` is refused once that wait
  is cleared or moved to another head. Ticket ef7d1a4e moved it: a
  submitted change whose checks have no verdict says why in
  `checks_wait_reason`, not the lane hold's `held_reason`, and its
  `green_head`, `head_seen_at` and `base_compared_head` arrive through
  its pull request's `refresh_head` and `follow_facts`. Ticket 6a5c9f8a
  moved it: the change carries its pull request's `pending_checks`, and
  `refresh_head` stamps `held_head` and `held_since` while a head waits
  on its checks, in place of the forge pass. Ticket bb8ac973 moved it:
  `landing_read` merges a change whose own pull request reads merged,
  so a change put back under review after its merge reaches `merged`.
  Ticket b1dcc4ca moved it: the hidden `line` clears a stale place on a
  change that left `submitted`, and the hidden engine-only
  `note_conflicts` writes a held change's conflicted paths. Ticket
  b7466585 moved it: `rework_submitted` lands a reworked stuck change in
  `failing` when its pull request's checks are already red at its head.
  Ticket 4ebf8c16 moved it: the change states its `:purpose`, what it
  is, when to reach for it and what it is not. Ticket 63fe84d7 moved it:
  `line_why` may say `paths_unknown`, for a change that waits until the
  paths it touches are known."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [factory10.resources.change :refer [change]])
  (:import (java.security MessageDigest)))

(set! *warn-on-reflection* true)

(defn- canonical
  "The declaration as plain data with one printed spelling: a map and a
  set in a sorted order, and a function as the name of its class, with
  the compiler's counter cut off."
  [x]
  (cond
    (map? x) (into [:map] (sort-by pr-str (map (fn [[k v]] [(canonical k) (canonical v)]) x)))
    (set? x) (into [:set] (sort-by pr-str (map canonical x)))
    (sequential? x) (into [:seq] (map canonical x))
    (or (nil? x) (string? x) (keyword? x) (symbol? x) (number? x)
        (boolean? x) (char? x)) x
    (instance? java.util.regex.Pattern x) [:re (str x)]
    (var? x) [:var (str x)]
    :else [:object (str/replace (.getName (class x)) #"(__|eval)\d+" "$1")]))

(defn- digest [x]
  (let [bytes (.digest (MessageDigest/getInstance "SHA-256")
                       (.getBytes (pr-str (canonical x)) "UTF-8"))]
    (apply str (map #(format "%02x" %) bytes))))

(def ^:private the-literal-declaration
  "db5e9508cc9f1fa71a03b49d55674644af1fd487c71ea640a8898f6a0b6edf37")

(deftest the-composed-change-is-the-declaration-it-was
  (is (= the-literal-declaration (digest change))))
