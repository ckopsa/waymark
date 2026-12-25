(ns factory10.submit-base
  "What a change's submit reads of its base before the push: whether the
  round only merges the base (ticket 50f09817), and the base merged in
  when it moved (ticket c69b96b5). Split from factory10.resources.change,
  which is past the namespace ceiling.

  A BASE THAT MOVED BEFORE THE SUBMIT (ticket c69b96b5). Before, a
  submit on a moved base pushed the branch as it stood. With no
  conflict the pull request's checks ran on the old base, and the merge
  pass brought the branch forward only once it was the front or green
  and held (`bring-held-forward!`). With a conflict GitHub ran no
  pull-request test at all, and nothing said so until the merge pass
  asked for its merge and failed it (`merge_asked`, then `fail`): the 7
  and 12 minutes of ckopsa/contact-sheet's pull requests 3 and 5 were
  that wait for the next merge pass, by when the seat had let go of the
  work. So the door merges the base in first, with the engine's hand: a
  clean merge rides this round's push and the checks run on the new
  head, and a conflict is answered now, in the sitting that wrote the
  change, with its files named."
  (:require [clojure.string :as str]
            [factory10.bench :as bench]))

(set! *warn-on-reflection* true)

(defn base-only?
  "True when the bench says all that is new since the last push is
  merges of the base (ticket 50f09817): one merge or more, no other
  commit and no dirty path. That round is upkeep, not a fix cycle, so
  the round ceiling does not stop it and it does not count. A status
  with no `since_push`, or no status at all, is a round like any other."
  [status]
  (let [since (:since_push status)
        n (fn [v] (cond (sequential? v) (count v)
                        (number? v) (long v)
                        :else -1))]
    (boolean
     (and (map? since)
          (pos? (n (:merges_of_base since)))
          (zero? (n (:other_commits since)))
          (zero? (n (:dirty_paths since)))))))

(def ^:private conflict-reason #"(?i)conflict|not.mergeable")

(defn base-moved?
  "True when the bench says the branch is behind its base and no merge
  of it is already in progress: a merge the seat is resolving goes out
  with the submit as it stands."
  [status]
  (and (pos? (long (or (:behind status) 0)))
       (not (true? (:merge_in_progress status)))))

(defn conflict-paths
  "The files a pull of the base answered in conflict, or nil."
  [answer]
  (some->> [(:conflicts answer) (:conflicted answer)
            (get-in answer [:result :conflicts])]
           (filter sequential?)
           first
           (keep (fn [c] (some-> (if (map? c) (:path c) c) str not-empty)))
           distinct
           seq
           vec))

(defn conflict?
  "Does the rig's answer to a pull of the base say it conflicts?"
  [answer]
  (boolean
   (or (conflict-paths answer)
       (= "conflicted" (some-> (:state answer) name))
       (when-some [why (bench/refused answer)]
         (re-find conflict-reason (str why " " (:reason answer)))))))

(defn- conflict!
  "The submit's refusal of a base that conflicts, naming the files."
  [answer]
  (let [paths (conflict-paths answer)]
    (bench/refuse!
     (str "The base branch moved since this branch left it, and merging "
          "it in conflicts"
          (when paths (str " in " (str/join ", " paths)))
          ". Nothing was committed or pushed.")
     [(str "Resolve the conflict in those files with the power bench__edit "
           "and submit again; if bench__status shows no merge in progress, "
           "call bench__pull with from: base first.")])))

(defn merge-base-in!
  "Merge the base into the worktree with the rig's `pull` when `status`
  says it moved, before the submit commits and pushes. A conflict
  refuses the submit, naming its files; no answer, or a pull refused
  for any other reason, leaves the submit as it was. → the rig's
  answer, or nil when the base had not moved."
  [ctx repo branch status]
  (when (base-moved? status)
    (let [answer (bench/ask ctx :pull {:repo repo :branch branch
                                       :from "base"})]
      (when (conflict? answer) (conflict! answer))
      answer)))
