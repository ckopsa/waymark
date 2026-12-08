(ns waymark10.server.relay-calls
  "What waits for a relay (relay epic 3636bb58, piece 2;
  docs/spec-relay.md §4): the door calls each relay's long poll takes,
  the callers waiting on their answers, and the tool lists each relay
  last published.

  IN MEMORY, AND ON PURPOSE. A door call does not outlive the caller
  that waits on it, so its queue need not outlive the process: a
  restart fails the callers it would have answered, and they fail as
  a server that did not answer fails. A pull runner link keeps its
  fires in Postgres because a fire outlives its caller
  (pull_fires.clj); a door call does not, and that part is not copied.

  One queue per relay. `offer!` puts a call on it and answers the
  promise its caller waits on; `take!` hands the relay every call
  still waited on; `answer!` delivers the first answer and refuses
  every later one; `forget!` is the caller giving up; `give-back!` is a
  poll that took calls it could not hand on."
  (:import (java.util ArrayList UUID)
           (java.util.concurrent LinkedBlockingDeque TimeUnit)))

(set! *warn-on-reflection* true)

(defonce ^:private queues
  ;; relay id → the LinkedBlockingDeque of its calls, oldest first
  (atom {}))

(defonce ^:private waiting
  ;; call id → {:relay id :answer promise :handed bool}, for the calls
  ;; whose caller still waits; the first answer takes the entry out
  (atom {}))

(defonce ^:private published-tools
  ;; [relay id, server name] → the mirrored tool list the relay last
  ;; published for that server
  (atom {}))

(defn- queue-of ^LinkedBlockingDeque [relay-id]
  (let [k (str relay-id)]
    (or (get @queues k)
        (get (swap! queues (fn [m] (if (contains? m k) m (assoc m k (LinkedBlockingDeque.)))))
             k))))

(defn offer!
  "Put `call` ({:server :method :params :caller}) on relay `relay-id`'s
  queue with a fresh id. → {:id :answer}: `answer` is the promise
  `answer!` delivers, {:result r} or {:error sentence}."
  [relay-id call]
  (let [id (str (UUID/randomUUID))
        p (promise)]
    (swap! waiting assoc id {:relay (str relay-id) :answer p})
    (.put (queue-of relay-id) (assoc call :id id))
    {:id id :answer p}))

(defn forget!
  "The caller of `call-id` stopped waiting: a later answer to it lands
  nowhere, and the relay is not handed it."
  [call-id]
  (swap! waiting dissoc (str call-id))
  nil)

(defn- waited-on? [call]
  (contains? @waiting (:id call)))

(defn handed?
  "Was `call-id`, still waited on, handed to a poll?"
  [call-id]
  (boolean (get-in @waiting [(str call-id) :handed])))

(defn- mark! [calls handed]
  (swap! waiting (fn [m]
                   (reduce (fn [m c] (if (contains? m (:id c)) (assoc-in m [(:id c) :handed] handed) m))
                           m calls)))
  calls)

(def poll-slice-ms
  "How long a take! waits before it asks again whether its poll's
  client is still there."
  1000)

(defn take!
  "The calls relay `relay-id` is to carry: as soon as one waits, it and
  every other call queued behind it; an empty vector when none came
  within `wait-ms`, or as soon as `alive?` answers false. A call whose
  caller gave up is dropped here."
  ([relay-id wait-ms] (take! relay-id wait-ms (constantly true)))
  ([relay-id wait-ms alive?]
   (let [q (queue-of relay-id)
         deadline (+ (System/currentTimeMillis) (long wait-ms))]
     (loop []
       (let [left (- deadline (System/currentTimeMillis))
             c (if (pos? left)
                 (.poll q (min left (long poll-slice-ms)) TimeUnit/MILLISECONDS)
                 (.poll q))]
         (cond
           (some? c) (if (waited-on? c)
                       (let [more (ArrayList.)]
                         (.drainTo q more)
                         (mark! (into [c] (filter waited-on?) more) true))
                       (recur))
           (or (<= deadline (System/currentTimeMillis)) (not (alive?))) []
           :else (recur)))))))

(defn give-back!
  "The poll that took `calls` could not hand them on: those still waited
  on go back to the head of relay `relay-id`'s queue, in their order,
  for the next poll. → how many went back."
  [relay-id calls]
  (let [q (queue-of relay-id)
        back (filterv waited-on? calls)]
    (mark! back false)
    (doseq [c (rseq back)]
      (.putFirst q c))
    (count back)))

(defn answer!
  "Hand `answer` to the caller waiting on `call-id` through relay
  `relay-id`. The first answer wins: → true when it landed, false for
  a second answer, an id nobody waits on, or another relay's call."
  [relay-id call-id answer]
  (let [rid (str relay-id)
        cid (str call-id)
        [before _] (swap-vals! waiting
                               (fn [m]
                                 (if (= rid (get-in m [cid :relay]))
                                   (dissoc m cid)
                                   m)))
        e (get before cid)]
    (if (and e (= rid (:relay e)))
      (do (deliver (:answer e) answer) true)
      false)))

(defn publish!
  "Keep `tools`, the mirrored list relay `relay-id` published for the
  server `server-name`; nil forgets it."
  [relay-id server-name tools]
  (swap! published-tools assoc [(str relay-id) (str server-name)] tools)
  nil)

(defn published
  "The tool list relay `relay-id` last published for `server-name`, or
  nil when it published none since this process started."
  [relay-id server-name]
  (get @published-tools [(str relay-id) (str server-name)]))
