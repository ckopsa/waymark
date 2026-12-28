(ns waymark10.ui-secret-copy-test
  "A secret's Copy value control (ui/196-secret-copy.js) posts to the
  row's own address (ticket 5007e5d2). The page read `doc.id`, which the
  envelope does not carry, and posted to /api/secrets/undefined/copy.

  The envelope here is not written by hand: it is what the engine
  answers to the GET the hash route makes for /#/api/secrets/<id>, and
  secretCopy runs on it under node, as renderResource hands it over.
  The first test reads the shipped source and runs everywhere; the
  second SKIPS when `node` is not on PATH."
  (:require [clojure.java.io :as io]
            [clojure.java.shell :refer [sh]]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [waymark10.fixtures :as fx]
            [waymark10.server.engine :as engine]
            [waymark10.server.invoke :as inv]
            [waymark10.server.store.memory :as memory]
            [waymark10.types :as t])
  (:import (java.time Instant)))

(def ^:private fragment "waymark10/ui/196-secret-copy.js")

(defn- source [] (slurp (io/resource fragment)))

;; ── the source invariant ────────────────────────────────────────────

(deftest the-copy-posts-to-the-rows-own-self
  (let [src (source)]
    (testing "the envelope's self names the row, not an id it does not carry"
      (is (str/includes? src "const self = String(doc.self || \"\").split(\"?\")[0];"))
      (is (str/includes? src "fetch(`${self}/${verb}`"))
      (is (str/includes? src "secretFetch(doc, \"copy\")"))
      (is (str/includes? src "secretFetch(doc, \"show\")"))
      (is (not (str/includes? src "doc.id"))))))

;; ── the behavioural half ────────────────────────────────────────────

(def ^:private colton (t/principal {:id "colton" :display "Colton"}))

(defn- world []
  (let [eng (engine/engine
             {:storage (memory/storage)
              :resources [fx/meal]
              :now-fn (fn [] (Instant/parse "2026-12-28T01:30:00Z"))
              :oidc {:issuer "https://idp.test/realms/home"
                     :audience "copy-ui-test"
                     :jwks-uri "https://idp.test/certs"
                     :app-url "https://app.test"
                     :rp {:client-id "ui" :client-secret "shh"
                          :app-url "https://app.test"
                          :cookie-name "waymark_session"
                          :session-ttl-s 28800
                          :session-secret "a-32-byte-session-secret-copyui!"}}})]
    {:eng eng :h (engine/handler eng)}))

(defn- body-text [b] (if (string? b) b (slurp b)))

(defn- page-envelope
  "What the page holds on /#/api/secrets/<id>: the hash route's path,
  read by GET as the router reads it."
  [h hash-route]
  (let [resp (h {:request-method :get
                 :uri (subs hash-route (count "#"))
                 :headers {"x-waymark-principal" "colton"
                           "accept" "application/json"}})]
    (assert (= 200 (:status resp)) (str "the page's GET answered " (:status resp)))
    (body-text (:body resp))))

(def ^:private cases-js "
let failures = 0;
function ok(cond, what) {
  if (cond) console.log('  ok   ' + what);
  else { failures += 1; console.log('  FAIL ' + what); }
}
function find(n, s) {
  if (!n || typeof n !== 'object') return null;
  if (n.attrs && n.attrs['data-surface'] === s) return n;
  for (const k of n.kids || []) { const f = find(k, s); if (f) return f; }
  return null;
}
const posted = [];
let answer = null;
globalThis.fetch = async (url, opts) => {
  posted.push({url, method: opts && opts.method});
  return answer(url);
};
const reply = (status, body) => async () =>
  ({ok: status >= 200 && status < 300, status, json: async () => body});
const clip = [];
let clipFails = false;
Object.defineProperty(globalThis, 'navigator', {configurable: true, writable: true,
  value: {clipboard: {writeText: async v => {
    if (clipFails) throw new Error('Write permission denied.');
    clip.push(v);
  }}}});
async function press() {
  const box = secretCopy(DOC);
  const b = find(box, 'secret-copy.copy');
  if (!b) return 'NO BUTTON: ' + JSON.stringify(box.kids.map(k => k.textContent));
  await b.attrs.onclick();
  return find(box, 'secret-copy.said').textContent;
}

(async () => {
  answer = reply(200, {value: 'placeholder'});
  let said = await press();
  ok(posted.length === 1 && posted[0].url === `/api/secrets/${ID}/copy`,
     'the copy posts to /api/secrets/<that id>/copy: ' + JSON.stringify(posted));
  ok(posted[0] && posted[0].method === 'POST', 'it is a POST');
  ok(!String(posted[0] && posted[0].url).includes('undefined'), 'no undefined in the path');
  ok(said === 'Copied' && clip[0] === 'placeholder', 'a copy that works says Copied: ' + said);

  answer = reply(404, {title: 'Not found', detail: 'No such route.'});
  said = await press();
  ok(said.startsWith('Not found:'), 'a bare 404 says not found: ' + said);

  answer = reply(404, {detail: 'You did not enter it.', copy_refused: 'You did not enter it.'});
  said = await press();
  ok(said === 'Refused: You did not enter it.', 'a refusal says refused and why: ' + said);

  answer = reply(200, {value: 'placeholder'});
  clipFails = true;
  said = await press();
  ok(said.includes('the browser would not write to the clipboard'),
     'a clipboard that will not take it says so: ' + said);
  clipFails = false;

  answer = async () => { throw new TypeError('Failed to fetch'); };
  said = await press();
  ok(said.includes('did not reach Waymark'), 'a call that never landed says so: ' + said);

  console.log(failures ? ('FAILURES: ' + failures) : 'ALL OK');
  process.exit(failures ? 1 : 0);
})();
")

(def ^:private el-js "
globalThis.window = {addEventListener() {}};
function el(tag, attrs = {}, ...kids) {
  const n = {tag, attrs, kids: [], textContent: '',
             append(...ks) { for (const k of ks) this.kids.push(k); },
             replaceChildren(...ks) { this.kids = [...ks]; }};
  for (const k of kids) {
    n.kids.push(k);
    if (typeof k === 'string') n.textContent += k;
  }
  return n;
}
")

(defn- node? []
  (try (zero? (:exit (sh "node" "--version"))) (catch Exception _ false)))

(deftest the-secrets-own-page-copies-its-own-id
  (if-not (node?)
    (println "waymark10.ui-secret-copy-test: no `node` on PATH —"
             "the behavioural half is SKIPPED (the source invariant above"
             "still ran).")
    (let [{:keys [eng h]} (world)
          id (str (:id (:row (inv/create! eng :secret
                                          {:name "COPY_BUTTON_TEST" :value "placeholder"}
                                          {:principal colton}))))
          doc (page-envelope h (str "#/api/secrets/" id))
          f (java.io.File/createTempFile "wm10-secret-copy-" ".mjs")]
      (testing "the envelope the page holds carries no id: only its self"
        (is (str/includes? doc (str "/api/secrets/" id))))
      (try
        (spit f (str el-js "\n" (source) "\n"
                     "const ID = " (pr-str id) ";\n"
                     "const DOC = " doc ";\n"
                     cases-js))
        (let [{:keys [exit out err]} (sh "node" (.getPath f))]
          (is (zero? exit) (str "node harness failed\n" out err)))
        (finally (.delete f))))))
