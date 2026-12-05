(ns factory10.person-paths
  "Which changes a repository's policy keeps for a person's merge
  (tickets 15305c4a and 1709c925): the policy's `person_paths` globs,
  read against a change's `touched_paths` in the deny list's grammar
  (`gate/path-glob-matches?`). Pure: it reads the two rows it is given."
  (:require [waymark10.server.gate-proxy :as gate]))

(defn- globs-of [policy]
  (keep #(some-> % str not-empty) (get-in policy [:data :person_paths])))

(defn- go-live-yes?
  "The owner's go_live yes for this head is a person's
  (`factory10.bench/go-live-yeses!`)."
  [change]
  (some? (:factory10.bench/go-live-yes change)))

(defn person-path
  "The first path this change touches that its policy keeps for a
  person: a `touched_paths` entry one of the policy's `person_paths`
  globs matches, or nil."
  [change policy]
  (let [globs (globs-of policy)]
    (when (and (seq globs) (not (go-live-yes? change)))
      (some (fn [path]
              (when (some #(gate/path-glob-matches? % path) globs)
                (str path)))
            (get-in change [:data :touched_paths])))))

(defn paths-unknown?
  "Does this change wait to learn what it touches (ticket 1709c925)? Its
  policy keeps paths for a person, and its row has no `touched_paths`
  yet: the forge has not read the pull request's files. `person-path`
  finds nothing in a list it has not got, so until the list arrives the
  change is not the house's to merge. An empty list is known: it
  touches nothing."
  [change policy]
  (boolean (and (seq (globs-of policy))
                (not (go-live-yes? change))
                (nil? (get-in change [:data :touched_paths])))))

(defn person-path-reason
  "What a change kept for a person says on its row."
  [path]
  (str "touches " path ", which this repository's policy keeps for a person"))

(def paths-unknown-reason
  "What a change that waits to learn its paths says on its row."
  "waits until the paths it touches are known: this repository's policy keeps some for a person")

(defn review-reason
  "What a change a person merges on GitHub says while its pull request
  waits on a review there (`review_state` pending, ticket 63fe84d7), or
  nil."
  [change]
  (when (= "pending" (some-> (get-in change [:data :review_state]) name))
    (if-some [n (get-in change [:data :number])]
      (str "waits on a review of #" n " on GitHub")
      "waits on a review on GitHub")))
