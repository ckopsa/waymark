(ns waymark10.server.held-calls.failure
  "How a replayed held door call that threw ends (ticket fb82ba2c). The
  mayor's held peer approve went allowed -> failed with no answer and
  no log line, while the door's guard had refused it. `fail-input` is
  the fail door's input: the sentence in `reason`, never empty (ticket
  5b68e142), and, when the door's guard refused, that refusal - the
  guard's name, its sentence and what would open it - as JSON in
  `answer`. Every such failure is logged. Split out of held_calls.clj
  for size."
  (:require [clojure.string :as str]
            [waymark10.wire :as wire]))

(set! *warn-on-reflection* true)

(defn door-refusal
  "What a replayed door's guard refusal said, from the ex-data `d` of
  what it threw and its `sentence`, or nil for any other failure."
  [d sentence]
  (when (= :guard-refused (:waymark10/problem d))
    (cond-> {:refused true :explain sentence}
      (:guard d) (assoc :guard (name (:guard d)))
      (some? (:open d)) (assoc :open (:open d)))))

(defn fail-input
  "The fail door's input for held call `row`, whose replay at `kind`
  `action` threw `e`. `capped` is held-calls' byte cut, `answer-cap`
  its answer ceiling."
  [e row kind action capped answer-cap]
  (let [d (ex-data e)
        sentence (or (some-> (or (:detail d) (ex-message e)) str str/trim not-empty)
                     (str "The replay failed: " (.getName (class e)) "."))
        refusal (door-refusal d sentence)]
    (binding [*out* *err*]
      (println (str "waymark10 held-calls: held call " (:id row) " failed at "
                    (name kind) " " (name action)
                    (when-some [g (:guard refusal)] (str ", refused by " g))
                    ": " sentence)))
    (cond-> {:reason (:text (capped sentence 240))}
      refusal (assoc :answer (:text (capped (wire/write-json refusal) answer-cap))))))
