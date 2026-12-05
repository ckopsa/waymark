(ns factory10.change-facts
  "What the change follows of its pull request beside its head (ticket
  6a530e5d): the facts `follow_facts` writes, out of
  `factory10.resources.change` for its size (ticket b565ffa6)."
  (:require [waymark10.dsl :refer [defhandler]]))

(def followed-facts
  [:draft :touched_paths :missing_checks :missing_checks_head :behind_base
   ;; ticket a9d8aed2
   :title :files_changed :lines_added :lines_removed :labels :review_state
   ;; ticket ef7d1a4e
   :base_compared_head])

(defhandler follow-the-facts [row inp _ctx]
  ;; The pull request's draft, touched paths, missing checks and
  ;; behind-base, walked by its `facts_moved` (ticket 6a530e5d), and its
  ;; title, counts, labels and review state (ticket a9d8aed2). The
  ;; forge pass's `observe` writes the same facts from the same reads
  ;; while both run, so neither undoes the other: J7 skips a change whose
  ;; facts are already equal, and this one skips the same way. A nil is
  ;; a fact not read, and keeps what the row holds, as J7 keeps
  ;; behind_base while no check is missing.
  (let [facts (into {} (remove (comp nil? val))
                    (select-keys inp (conj followed-facts :base_compared_at)))
        compared (select-keys facts followed-facts)]
    (if (= compared (select-keys (:data row) (keys compared)))
      row
      (update row :data merge facts))))
