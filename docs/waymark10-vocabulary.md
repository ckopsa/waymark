# The waymark10 vocabulary — the language the framework enforces, taught

> **Note (2026-09).** The feed was retired, and with it `feed_recipe`,
> `recipe_proposal`, `feed_view`, `feed_view_consent`, `verdict_reason`,
> `ranking_note`, `remark`, `tickler`, `outcome`, `outcome_piece` and
> `composition_request`. Mentions of them below are the design record.

The authoring probe's first run (docs/waymark10-authoring-probe.md, D1/D2)
found that waymark10 refuses unknown spellings precisely but teaches the
known ones nowhere: the expression ops lived only in `expr.clj`, the
colocated-law keys only in `resource.clj`'s normalizers and in neighboring
resources' style. This page is the fix. Its REPL twin is
`(waymark10.dev/vocab)`, which prints the same sets read from the live vars —
if this page and the REPL ever disagree, the REPL is right and this page has
a bug.

Everything here is enforced: an unknown op refuses at the def site
(`expr/problems`), an unknown declaration key refuses with a path
(`waymark10.declaration`), and the same typo squiggles in the editor
(the shipped clj-kondo exports).

---

## 1 · Where laws are spelled

A law is a quoted tree — one value that is authored, stored, diffed, wired,
and evaluated. Trees appear in three places, with three small dialects:

| Context | Reads fields as | Clock | Example |
|---|---|---|---|
| **Derived fact** (`:derived {:over […] :expr '…}`) | `(var :field)` — only names listed in `:over` | put `:now` in `:over`, read `(var :now)` | `'(< (var :due_at) (var :now))` |
| **Expression guard** (`expr-guard {:when '…}`) | `(data :field)` for the stored row, `(input :field)` for the action's input | `(now)` | `'(>= (input :amount) (data :total))` |
| **Sentence guard** (`defguard` + `refuse`/`warn`) | `(var :field)` — sugar for `(data :field)` | `(now)` | see §4 |

The guard's own declarations are **derived from the tree, never sniffed**:
`(input …)` reads become `:judges`, `(now)` becomes `:reads [:now]`, and
every `follow` adds its normalized kind to `:reads` (§2). A
derived `:expr` may only `(var …)` what `:over` lists — an out-of-scope name
refuses at the def line.

## 2 · The expression ops — the whole legal language

From `waymark10.expr/ops`; anything else is refused with
"unknown form (… …) — not in the law's vocabulary".

| Ops | Meaning |
|---|---|
| `data` `input` `var` | one keyword field read from the row document / the validated input / the `:over`-bound scope |
| `now` | the engine clock, an `Instant` — `(now)`, no arguments |
| `it` | a quantifier's bound item in canonical form — you write named binders (§below); `(it n)` is what normalization erases them to |
| `get` | `(get <expr> :field)` — a map field off an item |
| `date` | `(date "2026-07-14")` — an ISO date literal, validated at the def site |
| `= not= < <= > >=` | comparison, two arguments |
| `and or not` | boolean; only `nil`/`false` are falsey |
| `+ - *` | exact arithmetic — division never earned its way in |
| `min max abs` | numeric |
| `days` | `(days 7)` — a whole-day span, for date arithmetic: `(+ (var :start_date) (days 6))` |
| `date-of` | an `Instant` → its UTC `LocalDate`: `(date-of (now))`, `(date-of (var :now))` |
| `is-set` | `(is-set (data :field))` — present and non-nil |
| `clock day iso` | a sentence's own form for an instant, in the reader's zone: `(clock (data :ends_at))` → `13:00`, `(day …)` → `Tue 6 Jan`, `(iso …)` → the raw RFC 3339 value. Unwrapped, a sentence hole holding an instant reads `13:00` on the row's day (else today), `Tue 13:00` within a week, `6 Jan 13:00` beyond |
| `follow` | `(follow (input :meal_id) :state)` — one hop to a field of the row a ref names (guard scope; docs/spec-related-row-law.md §2). The ref is literally `(data :f)` or `(input :f)`, where `:f` is a `:waymark/ref` (or `[:maybe :waymark/ref]`) entry carrying `:kind`; the field is a data field of the target kind, `:state` or `:id`. One hop only: a `follow` cannot start from a `follow`. At the def site the kind is written in: the normalized spelling is `(follow :meal (input :meal_id) :state)`, so retargeting a ref moves the fingerprint |
| `every some count sum` | over a collection, binder-first: `(every [d (var :days)] (is-set (get d :meal_id)))`, `(count [i (var :items)] (get i :urgent))` — or just `(count (var :items))` for the plain size — `(sum [l (var :lines)] (get l :amount))` |

**Totality rules** (why a law never throws):

- **Floats are refused at the def site** — write exact decimals: `0.02M`.
- **`nil` propagates through arithmetic** (a missing addend is a missing
  sum); **orderings over `nil` or incomparable values are `false`**.
- A missing or non-sequential collection quantifies as empty: `every` → true,
  `some` → false, `count` → 0, `sum` → 0.
- **`follow` values and nil.** `:state` answers the state's name as a
  string (`"on_list"`), `:id` the row id as a string, a data field its wire
  value as `(data …)` does. A nil ref, an id no row has, and a row the
  caller's grant cannot see all answer `nil` — so `(= (follow … :state)
  "on_list")` is false, and existence alone is `(is-set (follow r :id))`;
  an optional ref is guarded by the author: `(or (not (is-set (input
  :parent))) …)`. A scope with no `:read` hook, or a `follow` with no kind
  written in, answers unknown (docs/spec-related-row-law.md §5). Each
  distinct `(kind, id)` is read once per verdict.
- Binder names are erased to de Bruijn indices at normalization — two
  alpha-equivalent laws are one law and one fingerprint.

## 3 · The clock convention (the worked derived fact)

A clock-flipped fact lists `:now` in `:over` — that is the whole spelling of
"the clock is an input to this fact"; the maintainer indexes the flip
boundary (`next-flip-at`) and sweeps it, no write, no poll:

```clojure
[:overdue {:optional true :filter #{:eq}
           :derived {:over [:due_at :now]
                     :expr '(< (var :due_at) (var :now))}}
 [:maybe :boolean]]
```

Date-typed variant (compare dates, not instants):
`'(< (var :eat_by) (date-of (var :now)))`.

## 4 · Sentence guards — the `defguard` sugar

`(defguard name (refuse "…") '(law))` — or `(warn "…")` for an
acknowledgable warning. Three desugars run before validation:

- `(var :f)` → `(data :f)` — in a guard, a bare fact name reads the row;
- `(zero? e)` → `(= 0 e)`;
- `(present? :a :b)` → `(and (is-set (data :a)) (is-set (data :b)))`.

Every `{placeholder}` in the sentence that the law doesn't already read
becomes a `(data :placeholder)` garnish — the sentence names the numbers it
shows:

```clojure
(defguard fields-complete
  (refuse "A transaction goes to review with its value type, amount, and effective date set.")
  '(present? :value_type :amount :effective_date))
```

A map after the law carries the way out, the per-field sentences and what
the sentence reads — `{:remedies … :open … :errors {field "…"} :evidence …
:vars {name '(expr)} :hidden {binder "…"}}`, any of them, no other key:

- `:remedies` — the doors that change the verdict, e.g.
  `[{:door :meal/accept :id '(input :meal_id)}]`;
- `:open` — the sentence that says no door does;
- `:errors` — a field-error sentence per input field, so a declarative
  refusal keeps the per-field error a code guard returns;
- `:vars` — `{name '(expr)}`, each evaluated as the law is and read by
  `{name}` in the sentence, e.g. `{:count '(count [o :booking {…}])}`;
- `:hidden` — `{binder "…"}`, keyed by a binder of the law: the sentence
  that stands in for each sentence reading `{binder.field}` when every
  match is outside the caller's grant. Without it that sentence drops;
  when none would remain, the engine says "What stops this is outside
  what you can see." (docs/spec-related-row-law.md §3).

```clojure
(defguard meal-is-listed
  (refuse "That meal is not on the family meal list yet. Accept a suggestion (or ask the AI for one) first.")
  '(= (follow (input :meal_id) :state) "on_list")
  {:remedies [{:door :meal/accept :id '(input :meal_id)}]
   :errors {:meal_id "not an on-list meal"}})
```

`:judges [:meal_id]` and `:reads [:meal]` are derived from the tree.

## 5 · Colocated entry properties — field law that rides the schema entry

Written on a schema entry's property map; normalization projects each into
the canonical top-level key, so the colocated and split spellings are one
law and one fingerprint. Declaring a concern both ways is the `:one-home`
refusal; a typo'd law key is the `:unknown-law-key` refusal.

| Property | Means | Example |
|---|---|---|
| `:filter #{…}` | this field is queryable; ops from `#{:eq :in :ne :range :after :before :set :contains}` → `field=`, `field=a,b`, `field_ne=` (comma list negates as not-in), `field_gte=`/`field_lte=`, `field_after=`/`field_before=` (strict bounds), `field_set=true\|false` (presence), `field_contains=` (case-insensitive substring). Every kind's collection also takes `updated_after=` (an RFC 3339 time: the rows with a transition logged after it, read off the transition log — R-14.9 of spec-peering) without declaring it | `[:start_date {:filter #{:eq :range}} :waymark/date]` |
| `:sort` | sortable — `true`, `:default`, or `:default-desc` | `[:name {:sort :default} [:string {:min 1 :max 200}]]` |
| `:derived spec` | the fact's law rides its own entry (spec: `{:over … :expr …}`, `{:count {:owns …/:related … :where …}}`, or a `defderived` value) | §3 above |
| `:part-scope {:key …}` | the collection field the part-scoped actions (`:place`) bind items of | `[:days {:part-scope {:key :date}} [:vector …]]` |
| `:kind` | on a `:waymark/ref` entry: the target kind — the picker, the navigable link, and the assembly ref-check all read it. Three shapes may wear it: `:waymark/ref`, `[:maybe :waymark/ref]`, `[:vector :waymark/ref]`. `checks/check-ref-shape` refuses any other, because `:kind` says the field holds the id of a row (waymark-fp62.7.8). A LIST publishes the annotation twice: on the array, where the collection's filter param reads it, and on the ITEMS, where the form reads it — a list of refs is one picker per row, seeded id by id | `[:plan_id {:kind :plan} :waymark/ref]`, `[:held_for {:kind :model} [:vector :waymark/ref]]` |
| `:x-ref` | on an entry whose target the VALUE names, where `:kind` cannot fix it at declaration time (8ca09ba7). Three forms, and no other: `{:principal true}` (the value is a principal), `{:address true}` (the value is a typed `<kind>:<id>` address), `{:kind-from <sibling field>}` (the value is an id whose kind is read from another field of the same map — the sibling must be a declared entry of that map, and not the field itself). Published as the field's `x-ref` as written, with `:kind-from` as the sibling's name; the client labels the value from it. None of the three carries `:kind`, so the dangling-ref wall (§15) does not resolve them. `checks/check-ref-shape` refuses any other `:x-ref` value, and refuses `:kind` beside `:x-ref` — `:kind` fixes the target kind, `:x-ref` reads it from the value; declare one | `[:caller {:x-ref {:principal true}} …]`, `[:id {:optional true :x-ref {:kind-from :kind}} …]` |
| `:external-key` | on a **mirror kind's** `:waymark/ref` entry (or `[:vector :waymark/ref]`): the sibling field whose external id(s) the sync write resolves to target mirror row ids (scalar: nil until the target exists; vector: the resolvable projection of the array, grow-only under the discovery heal) | `[:employee_id {:kind :employee :external-key :employee_zenefits_id} :waymark/ref]`, `[:member_ids {:kind :employee :external-key :member_zenefits_ids} [:vector :waymark/ref]]` |
| `:adopts` | on a **mirror kind's** entry: the ISO date external authority begins — the feed is ignored (local territory) before it; law content evaluated against each sync write's clock, fingerprinted in the authority facet | `[:net_aum {:adopts "2026-09-01"} …]` |
| `:frozen` | on a **mirror kind's** entry: the ISO date external authority ends (or `true` — frozen as of now) — syncs until the boundary, stands as history after; absence BEFORE a declared sunset holds the stored value | `[:total_aum {:frozen "2026-08-01"} …]` |
| `:expect` | on a **mirror kind's** entry: the field's declared dynamics — `:immutable` (a document moving a set-once value lands the row conflicted; resolve_conflict ratifies), `:volatile` (a pass where it moves nowhere warns — the feed may be stale), `{:churn n}` (at most n% of rows may change per pass; a breach is held like the mass-absence census; widen the bound to ratify a legitimate mass change) | `[:started_at {:expect :immutable} …]`, `[:department {:expect {:churn 10}} …]` |
| `:label` | the sibling field the engine maintains the ref target's label into | `[:meal_id {:kind :meal :label :meal_name} …]` |
| `:carry` | on a `:waymark/ref` entry: `{source-field target-field}` — further target data fields the engine copies alongside the label (generated, never hand-copied; same freshness scope — stamped at the write that sets the ref; the carried entries are engine garnish in data, no schema entry declared) | `[:chore_id {:kind :chore :label :chore_name :carry {:notes :chore_notes}} …]` |
| `:predecessor {:order …}` | resolve at create to the newest sibling by that field (period chaining) | `[:previous_plan {:kind :plan :predecessor {:order :start_date}} …]` |
| `:pick` | the picker's collection query — the generic client fetches the ref's options WITH these params (presentation, never fingerprinted; enforcement stays with guards); keys are `:state` or an `:eq`/`:in`-filterable field of the target, values scalar or list (`a,b` in-list on the wire); the assembly refuses a pick the target collection would 400 | `[:ingredient_id {:kind :ingredient :pick {:state :active}} …]` |
| `:x-display` | advertisement: `{:label …}`, `{:help "…"}` (the hint sentence rendered under the field, and the one an MCP agent reads), `{:choices {"token" "the sentence a person reads"}}` (enum value prose — a select shows the sentence, the wire keeps the token), `{:widget "prose"}` (the field holds markdown: its JSON Schema carries `contentMediaType: "text/markdown"`, the value is stored and served byte-identical, and `:max` counts raw characters; labels, titles and summaries stay plain), `{:hidden true}`, `{:when {:sibling "value"}}` (the field belongs to one of a sibling's choices and the form shows it only while that sibling holds the value — a hidden field keeps what was typed and is not submitted; the door's own guard still judges the pair), `{:showcase true}` — showcase renders a filterable field's filter as a standing control above the collection table (a select for enum'd/faceted fields, a min–max pair for `:range`, a date input for `:after`) instead of tucking it in the Filters popover | `[:kind {:x-display {:showcase true}} …]` |
| `:x-options` | advertisement of a RUNTIME vocabulary (`docs/spec-usability-battery.md`, waymark-8sg): `{:from source :of sibling :each bool :composes :query}` — where this field's legal tokens are enumerable from, as a one-hop fetch recipe the published schema carries. `:from` is a key of `schema/option-sources` (`:kinds`, `:fields`, `:actions`, `:views`, `:filters`, and `:places` — the one that answers out of a *row*: the sibling in `:of` holds an address and the recipe's href is that address with `/-/places` behind it, waymark-z8u4). A `{hole}` in the projected href or `at` is filled from the form in front of the person: **the bare name at the top of the form first, then — from inside a sub-form or a list row — the sub-form's own siblings by the last segment of their path**, so `launch.from` reads `{subject}` from the top and `scope[2].actions` reads `{kind}` from its own row; `checks/check-options` refuses an `:of` neither level declares. Advertisement, never law: the guard still judges, the fingerprint never moves | `[:from {:x-options {:from :places :of :subject}} …]`, `[:actions {:x-options {:from :actions :of :kind :each true}} …]` |
| `:examples` | scaffolding for a composition field: a vector riding as standard JSON-Schema `examples`, offered as the textarea's placeholder and read by agents. Unlike `:default`, nothing is ever applied from it — an example is a starting point offered, never a value assumed (`docs/spec-usability-battery.md`) | `[:recipe {:examples ["Brown the onions, then …"]} …]` |

**Waymark schema types:** `:waymark/date` (LocalDate), `:waymark/instant`
(a point the clock can compare), `:waymark/ref` (a reference; give it
`:kind`), `[:waymark/vocab {:open true}]` (a vocabulary token — membership
filtering and observed facets derive from the declaration itself),
`:decimal` (exact, never float).

**Typed field words** (`waymark10.dsl`): `one-of`, `date`, `flag`,
`quantity`, `money`, `percent`, `prose`, `ref-to`, `measured-by` — plain
functions returning exactly these forms; each carries its own docstring.

## 6 · Cross-resource guards — when the verdict reads another kind

A verdict that reads another kind's state is not pure over (row, input,
clock), so it stays code — `defguardfn`, with the dependency declared:

```clojure
(defguardfn meal-is-listed
  {:judges [:meal_id] :reads [:meal]
   :explain "That meal is not on the family meal list yet."
   :remedies [:meal/accept]}
  [_row inp ctx]
  (if-some [read (:read ctx)]
    (let [meal (read :meal (:meal_id inp))]
      (if (and meal (= :on_list (:state meal)))
        (t/allow)
        (t/deny {:errors {:meal_id ["not an on-list meal"]}})))
    (t/allow)))   ; the pure render probe carries no :read — advertise optimistically
```

The contract, in three sentences: `:reads [:kind]` names what the check
consults beyond the document; `(:read ctx)` is `(fn [kind id] → row-or-nil)`
and `(:find ctx)` is `(fn [kind where opts] → rows)`, present on every
enforcement ctx and absent on the pure render probe — so end with the
optimistic `(t/allow)` when the hooks are missing; return `(t/allow)` /
`(t/deny)` / `(t/deny {:errors {:field ["why"]}})` from `waymark10.types`.
One more ctx fact, and it is about the CALL rather than the world:
`(:within ctx)` is the `{:kind … :action …}` of the write a nested
`ctx :invoke` / `ctx :create` was opened inside of, and nil at the wire
boundary, on the render probe and in every rehearsal (waymark-jfv.20). A
guard that reads it declares `:reads [:within]` — the check tier serves it as
nil, which is the same answer a client's knock gets — and it is the one
honest way to say *this door opens for another kind's own handler and for
nobody's hand*: `composition_request`'s `answer` admits `outcome`'s create
and refuses everything else by name.

A remedy may name the row it acts on. Beside the bare token
(`:meal/accept`), `:remedies` takes a map `{:door :kind/action :id
binding :input {field binding}}`, where a binding is one of three reads:
`(input :f)` off the refused call's input, `(data :f)` off the refused
row, or `(evidence :f)` off what the refusing guard found. The guard
declares what it can find with `:evidence` — a vector of names its
`:check` returns as `(t/deny {:evidence {name value}})`, or a map
`{name (fn [row ctx] → value)}` the engine calls only when the guard
refuses (a nil value is left out; on the render probe, which carries no
`:find`, the router lends read hooks as `:evidence-reads` so the
envelope can still name what it found):

```clojure
{:remedies [{:door :plan_day/assign_meal :id (evidence :plan_day_id)}]
 :evidence {:plan_day_id (fn [row ctx] …)}}
```

The battery (`checks/check-remedy-bindings`) makes a binding naming no
field an ERROR: `(input :f)` must be a field of the guarded door's input
(the create schema at the create door), `(data :f)` a field of the row,
`(evidence :f)` a name the guard's `:evidence` declares. On the wire a
refusal (`guard-refused`, 409) and the envelope's `unavailable` entry
both carry `evidence` (the `{name value}` the guard found) and
`resolved_remedies` (each remedy's `door` with the `id` and `input` its
bindings resolved to), each only when non-empty — so a guard with bare
remedies reads as it always did. The envelope's entry is judged with no
input, so there only `(data …)` and `(evidence …)` bindings resolve.
`client/pursue!` follows a bound remedy to its row; its `:choices`
`{door {:id … :input {…}}}` input fills the fields the binding left
unset.

An acceptance-set guard (`guard` with `:accepts (fn [row ctx] …)` and
`:reads`) does the same through its set: the rendered enum, the picker, and
the enforcement are one declaration.

A code guard's kind reads choose its scenarios' tier. By default a guard
that declares `:reads [:kind …]` defers its door to the CONFORMANCE tier:
its scenarios run over the real engine, in the suite. A guard may opt in
to the CHECK tier with `:check-tier :given`, saying its `(:read ctx)` and
`(:find ctx)` calls are safe to answer from a scenario's `:given` rows;
the scenario then lends it those rows, the way a `:when` guard's follows
are served (`mealplan10`'s `side-fits-day` does, so `add_side_dish`'s
scenarios run with no database). Only a guard whose every read is a kind
may say it: one that reads `:storage`, `:within`, the clock or anything
else but kinds, or a `:when` guard, is refused at its def line.

## 7 · `:fields` lifecycle groups — the schema by phase

The third authoring dialect (besides `:schema` + `:actions` and `:flow`
rows): declare each field by **when it matters in the resource's life**,
and the schema, the create form, the editors, and the create gates all
derive. `:fields` and `:schema`/`:create-schema` are exclusive — the
groups ARE the schema, one home per concern. The machine's states must
be known (declare `:states`, or let `:flow` rows name them — flow
desugars first).

```clojure
:fields
{:at-create  [[:recipient [:string {:min 1 :max 80}]]
              [:occasion  (one-of :birthday :christmas :other)]]
 :when       {:other [[:occasion_note [:string {:min 1 :max 120}]]]}
 :while-open [[:idea_notes (prose "Ideas" {:shared true})]]
 :open       #{:idea}
 :support    [[:budget (money :usd)]]}
```

Every row is a `[field word-or-form]` pair — the typed field words
(§5) are the natural spelling because their entry properties ride as
metadata and get hoisted; a plain malli form works but carries no
properties. The five group keys, each a sentence:

| Group | Means |
|---|---|
| `:at-create` | create input, fixed after — required in both schemas, written by no generated editor |
| `:while-open` | authoring-phase fields: one generated editor per **open** state — `update_fields` (one open state) or `update_fields_in_<state>` (several) |
| `:open` | the still-authoring states (default `#{initial}`); must be declared, non-terminal states |
| `:support` | bookkeeping fields whose generated editor (`update_support`/`…_in_<state>`) exists in every non-terminal state |
| `:when` | `{discriminating-value [[field word] …]}` — fields optional everywhere plus a generated create gate: required exactly when the discriminator holds that value |
| `:facts` | ENGINE-maintained entries (optional, nullable, no generated editor, absent from the create schema) — each row names a top-level `:derived` law, e.g. `:facts [[:overdue :boolean]]` beside `:derived {:overdue {:over [:due_date :now] :expr '(< (var :due_date) (date-of (var :now)))}}` (chore_run's clock-flipped overdue demanded the group) |

The `:when` discriminator is found, not named: exactly one `:at-create`
`one-of` field must offer every `:when` key, or the declaration refuses
with the fix spelled out. Generated editors prefill their group, carry
the union of the group's prose draft policies, mint the idempotent
overwrite safety, and refuse at the def site if they'd collide with a
declared action name. A top-level `:derived` **count** fact with no
declared entry gets its `[:maybe :int]` entry appended; every other
derived fact declares its own shape as a `:facts` row.

## 8 · Declaration and action key sets

The closed sets themselves (what the declaration gate and the kondo hook
refuse against) print from the REPL — `(waymark10.dev/vocab)` — and live in
`waymark10.declaration/top-level-keys`, `…/action-keys`, and
`waymark10.resource/flow-opt-keys`. Flow rows are
`[from action to opts?]`; per-origin rows of one action must agree on
everything but `:confirm`.

`:answered-at-a-door` names the states of this kind in which **words are
not an answer** (waymark-vf8) — a row waiting on an ACT by whoever holds
one particular door:

```clojure
:answered-at-a-door
{:iterating {:door :rework
             :whose :composed_by
             :explain "This bundle is handed back for a rework. Answer at {door} — … Words alone do not answer an iterate."}}
```

`remark`'s create wall (`words-do-not-answer`) reads it off the SUBJECT's
declaration and refuses a turn from the one hand that could act: an AGENT
that is the row's `:whose`, or that presented a grant admitting
`kind`.`:door` on that row. `{door}` in the sentence is filled with the
row's own address (`/api/<plural>/<id>/-/<door>`); a person's turn, a
bystanding agent's turn, and any turn a door files from inside itself
(`(:within ctx)` — the wall fires at the wire only) all pass. Each clause validates at the def
site: the state is declared, `:door` is an action of this kind, `:whose`
is a schema field, and `:explain` says `{door}`. Advertisement-class — no
fingerprint facet names it.

`:waits` names what a row of this kind **waits on**, and what each ending
of the awaited row does to the one waiting (ticket d9edac4e):

```clojure
:waits [{:on :blocked_by :awaits :ticket :in #{:blocked}
         :outcomes {:done :release :dropped :release}}
        {:on :merge_after :awaits :ticket :in #{:in_review}
         :restated-by [:merge_after]
         :outcomes {:done :release :dropped :nothing}}]
```

`:on` is the field or relation. `:awaits` is the awaited kind, left out
when the awaited thing is no row here (GitHub's checks). `:in` is the
states the row waits in, and `:restated-by` the doors a hand takes to
state the wait again. `:waiter` is one sentence naming who waits when it
is no row of this kind (a held call's caller). Each outcome does
`:release` (the waiter goes on), `:return` (it goes back to be worked or
stated again) or `:nothing`. It moves no row: the kind's own handlers
release a waiter, and this says what they do. `GET /api/-/cracks` reads
it and reports `dead_wait` where an outcome does `:nothing` and no active
seat is woken to act. Each entry validates at the def site
(`checks/check-waits`). Advertisement-class — no fingerprint facet names
it.

`:left-by` names a kind's **indirect exits**: the ways a row leaves a
state that are no door of this kind a seat takes (ticket 071c563c):

```clojure
:left-by [{:in #{:open} :by {:kind :change :action :submit}
           :via :review :to :in_review}
          {:in #{:in_review} :by :mirror :via :land :to :done}
          {:in #{:blocked} :by :wait :via :unblock :to :open}]
```

`:in` is the states left and `:to` the state the row lands in. `:by` is
the mover: another kind's door (`{:kind … :action …}`), or a source that
needs no seat — `:mirror` (the forge's mirror), `:sweep` (the engine's
sweep) or `:wait` (the ending of what the row waits on, which needs a
`:waits` entry in that state). `:via` is this kind's own action the
mover walks, when there is one. It moves no row. `GET /api/-/cracks`
reads it: a seat that holds the other kind's door counts as leaving the
state, for `no_exit` and for `unwoken`, and a state a source leaves is
reported as neither. Each entry validates at the def site
(`checks/check-left-by`). Advertisement-class — no fingerprint facet
names it.

`:reached-by` names a kind's **indirect arrivals**: the ways a row comes
to a state that are no door of this kind (ticket 4b0460cc):

```clojure
:reached-by [{:in #{:open} :by {:kind :ticket :action :groom}}]
```

`:in` is the states reached and `:by` another kind's door. It moves no
row. `GET /api/-/cracks` reads it: a seat with a door subscription on that
door counts as woken for the state, whatever the entry's filter, which
speaks of the other kind's fields. Each entry validates at the def site
(`checks/check-reached-by`). Advertisement-class — no fingerprint facet
names it.

`:expected-age` names how long a row may **rest in a state** with no
write, in seconds (ticket 21b49b28):

```clojure
:expected-age {:open 43200 :in_review 21600 :blocked 604800}
```

It moves no row. The live cracks pass (`waymark10.server.live-cracks`)
reads it: a row no write has touched for longer than its state's age is
filed once as an `aged` draft ticket. A state the key does not name
takes the default for its NAME (`live-cracks/default-ages`: open,
submitted and in_review one day, blocked seven days), and a state with
neither has no age, so a row may rest there as long as it likes. Each
entry validates at the def site (`checks/check-expected-age`): the state
is one the kind declares, and the value is a positive integer.
Advertisement-class — no fingerprint facet names it.

An action's `:display {:marks "<rel>"}` says that this verb is answered
about the row's PARTS before it is answered about the row (waymark-wxk),
and names the **link rel** whose rows those parts are:

```clojure
:iterate {… :display {:label "Iterate" :order 3 :marks "pieces"}}
```

The generic screens read it and nothing else: the feed card opens a
per-part selection in place before the verb's own note, and `ui_lite.html`
follows the named rel off the row's declared links. Each part's own
selection door is found by the `:display {:reasons true}` it already
advertises, and the words offered are the reason kind's own enum — so no
application kind or door name reaches either page. Advertisement-class,
like `:reasons` beside it: it rides no fingerprint facet.

`:views` declares alternate collection views, each its own closed map
(`waymark10.declaration/view-keys`):

```clojure
:views [{:name :triage :kind :deck :where {:state "pending"}
         :right :approve :left :flag
         :card [:title] :display {:label "Triage"}}
        {:name :review :kind :feed :where {:state "pending"}}]
```

`:name` is a unique snake token (`view=<name>` in the client's hash picks
it), `:kind` is `:deck` (swipe triage) or `:feed` (sequential read).
`:where` carries the `:default-filters` wire semantics — an ordinary
filter the caller could have typed, values normalized to wire strings at
the def site — and `:card` names the data-field subset a card shows. A
`:deck` is a queue, so its rules are checked by name (`[views]`): `:where`
must constrain `:state`, both gestures are required and must name declared
REVERSIBLE actions (a swipe is a snap judgment — `:undo` is the honest
reverse), each gesture departs from every `:where` state and lands outside
them (the queue drains itself). A `:feed` refuses gestures. Views are
advertisement, never law: the envelope carries them beside
`actions`/`links` (deck entries with `gestures {right {action label} …}`,
labels from the action's own display), the fingerprint never moves, and
the per-item affordances still gate what a gesture may actually do. The
generic client renders switcher chips; a view kind with no registered
renderer falls back to the table.

Views are also authorable at RUNTIME (waymark-rla): the framework ships a
ready-made `saved_view` kind (`waymark10.saved-view/saved-view`) an app
opts into by adding it to its resources vector, like any app kind —
storage, forms, grants, and events come free. A row carries the same
surface as a declared view, as wire strings: a `label`, the `target`
collection (kind name or plural), `view_kind` (`deck`|`feed`), `where`
(filter params in the collection's own wire grammar, e.g.
`state=pending&owner=ana` — the same string the filter bar puts in the
hash), `card`, and the deck gestures `right`/`left`. The declaration-time
`[views]` rules are enforced at WRITE time instead, by the same extracted
battery (`waymark10.checks/view-problems`) judged against the live
registry (`ctx :rdef-of`): create and revise refuse a view its target's
declaration would refuse. ACTIVE rows merge into the target collection's
envelope `views` beside the declared entries, marked `source: "saved"` and
carrying the row's own `href`; a row stranded by a redeploy (its gesture
retired, say) is skipped there with a warning — never a broken page — and
stays visible in the `saved_views` collection for its owner to fix or
retire (`retire`/`restore` are an `:undo` pair; `clone` forks a copy
through the same create gate). The client adds one affordance: a "save
view" chip on any filtered collection, prefilled from the current params.

Surfaces are user-composable the same way (waymark-ggw): the framework
ships a `dashboard` kind that OWNS `dashboard_slot` parts
(`waymark10.dashboard/resources` — an app opts into the pair like any app
kinds). A dashboard is the anchorless declared surface's user-authored
sibling: each slot is a collection query composed from declared primitives
only — a `target` (kind name or plural), a `where` in the collection's own
wire grammar, an optional `view` deep link (a declared view token, or the
`sv-<id>` name the envelope mints for an active saved view targeting the
same kind), and a `seat` ordering int — never a query/layout DSL. Slot
create/revise run a write gate in the saved_view tradition: `ctx :rdef-of`
resolves the target, the shared `checks/view-where-problems` battery
judges the `where`, and a `view` reference must resolve. The dashboard's
GET splices its ACTIVE slots at `links.slots.embedded` (the render
contract); the generic client forks on the kind and renders a grid of live
panels — label, truthful count, a few top rows, a click-through carrying
the slot's params (+ `view=`) — each panel fetched concurrently and
degrading alone: a slot stranded by a redeploy wears the collection's own
refusal with a retry and the door to revise or remove it, never a broken
page. `retire`/`restore` and `remove`/`restore` are `:undo` pairs;
`clone` deep-copies the active slots through the same create gate, so a
stale slot cannot propagate. A dashboard says how wide its grid is with
the optional `columns` (an int 1..6, taken by `create` and `revise`): the
page draws that many equal tracks (`repeat(n, minmax(0, 1fr))`) and still
collapses to one on a narrow screen. Absent or null, the grid is the
default responsive one, so a dashboard written before the field renders
unchanged.

`:retain` is what the transition log carries forward past the write —
`{:judgment bool? :data bool?}`, per kind, **default off**, and closed to
those two entries:

```clojure
:retain {:judgment true}
```

`{:judgment true}` is the decision record
([spec](spec-decision-record.md)): each committed transition of this kind
carries a `judgment` object naming the guards that judged, the verdict
each returned, and — for a guard whose verdict is a form — its declared
`:vars` evaluated over the scope it judged. *The decision record is the
refusal sentence the guard did not have to give*, so an author who wants a
fuller record declares fuller `:vars` and gets a better refusal for free.
A code guard or a composite records `opaque` (its check is a closure, or
its arms are law the declaration folded on purpose); a `{:secret true}`
field is never captured at all; `:adopt` and dry runs record nothing.

Which guards judged needs no retention and no column: it derives from the
row's `law_revision` through
`(waymark10.server.decision/basis rdef action revision)`, free and
retroactive to every transition ever logged. Retention buys only the
evidence. `:retain` is not law — `fingerprint-of` does not name it, so
declaring it mints no revision — but it IS bytes on every transition of
this kind forever, which is why it is off until an author says otherwise.

`:decision` is one key that projects a whole verdict machine
([spec](spec-decision-kind.md)) — for a decision that is not a transition on
a domain row, where the decision IS the thing. The example is the
`workqueue10 :permission_slip` declaration, the first house-read instance
(retired 2026-09: the owner did not use it; the key and its other instances stand):

```clojure
:decision
{:asks    :for_what              ; the question's field
 :by      :asked_by              ; stamped from the principal at birth
 :decider {:not  {:field :asked_by :name :the-asker-does-not-sign
                  :explain "The person who asked cannot be the one to sign it."}
           :role {:name "parent" :as :a-grown-up-signs
                  :explain "A grown-up signs a permission slip."}}
 :stamps  {:decided-by :signed_by}
 :expires {:field :good_until :default 43200 :max 604800}
 :pacing  {:limit 12 :per :hour :open-cap 4}
 :own-surface true
 :verdicts [{:name :allow  :to :allowed :label "Yes" :note :answer}
            {:name :refuse :to :refused :label "Not this time" :note :answer}]}
```

It desugars FIRST in `normalize-resource`'s thread, ahead of `:flow` (a
decision *is* a flow), and projects `:states`, `:initial`, `:terminal`, the
verdict actions with their guards and note editors, the schema entries the
engine owns, the `:create-schema` that omits the stamped ones, `:on-create`,
the create guards for the leash and the pacing, `:filterable` over state and
the asker, `:default-filters {:state "offered"}`, `:sortable "-created_at"`
and `:nav :system`. Everything projected is an ordinary declaration value;
nothing downstream — router, render, collections, OpenAPI, MCP, conformance
— learns a new noun. It is a **spelling, not a mechanism**, and the proof is
`approval_request`: it was respelled through this key and its fingerprint
hash did not move one byte (`waymark10.decision-sugar-test`).

Every projection fills a blank and never overwrites, so a kind declares the
extra law only it has beside the sugar. Two refusals: an action also named
in `:actions` (*one home per action*), and a verdict list under two, or one
that never leaves the open state (a single-verdict decision is a task with a
checkbox; a decision that lands nowhere is a queue that never drains).

`:on-create` is the one slot that **composes** rather than refusing: the
decision's own stamps run first — the requester is written before an authored
hook can read it — and the author's hook runs on the stamped row. A third
refusal stood here until **waymark-42m** (*one home per hook* — composing
would mint a wrapper fn, and a wrapper fn is a hash that moves for nothing);
it was recorded against a cost that had already gone, because `:on-create`
rides no fingerprint facet and, since waymark-j82, a bare fn hashes by its
address. What demanded the composition is the `insight` kind: the address its
offer is reached at is derived at birth from the kind and id the author named,
so no composer supplies a hidden field, and a decision kind had nowhere to put
that derivation.

`:decider` is the eligibility dimension. `{:not <field>}` is a FIELD
four-eyes wall (`guards/not-the-field`), not `guards/four-eyes` — the latter
is a transition-history wall over `(:actor-of ctx)`, and a decision row's
asker is stamped at birth, before any transition exists to be the actor of.
`{:field <field>}` is `guards/is-the-field`, "the person this row names
decides it". `{:role …}` composes with either. The walls land as SEPARATE
guards in the verdict's `:guards` vector, never folded under `g/and`: an
action's guard list is already a conjunction, and a composite records
`opaque` in the decision record — a folded wall would leave the log a name
with nothing behind it. Each wall carries its own `:name`/`:explain`; a
sentence spelled at the `:decider` level is shorthand for the one-wall case
and refuses beside a second wall.

`:own-surface` says who sees their OWN rows of a kind with **no grant at
all** — the courtesy that used to be a literal set of seven kind names
inside `waymark10.server.grants`:

```clojure
:own-surface {:by [:owner :to] :actions #{"create" "open" "discard"}}
```

`:by` is a vector of branches, because ownership is not always one-party (a
letter is yours as its AUTHOR or its RECIPIENT, and the branches union — the
store's cond map is a conjunction with no OR). A branch is a field keyword,
pushed down as a query cond, or a PATH vector into the document, filtered in
memory (`:job`'s requester rides as an object). A bare keyword spells the
one-branch case, and `:decision {:own-surface true}` spells "by the
decision's own `:by` field, with the verdict doors". `:all true` is the
vocabulary posture — every row is everyone's words, not anyone's data (the
`:capability` registry) — deliberately a separate key from an empty `:by`,
so *owned by nobody* and *owned by everybody* are not one typo apart.
`:grantable false` makes the own-surface the ONLY path to the kind's rows:
no grant or ask scope may name it (`scope-omits-private-kinds`), because a
grant carries no owner filter. `:self`, `:journal` and `:letter` say it.
`:actions` names what the courtesy makes VISIBLE; the guards still judge
every invoke, so a self-judging asker meets the wall's honest 409 rather
than a mute 404. Neither key is law: `fingerprint-of` names neither, so
declaring either mints no revision.

`:delegates true` lets a delegate reach the rows its person owns: an agent
the identity gate marked `:acts-for` (a tool a person signed in to) matches
a `:by` branch when the branch names any id the agent OR its person answers
to. It is per kind and never global, so the private kinds — `:self`,
`:journal` and `:letter` — do not set it, and a tool a person signs in to
never reads its person's private rows; a kind whose owner is stamped as the
person a tool acts for (a runner link) opts in. Like `:grantable`, it is
kept only when it departs from the default, so a kind that says nothing
hashes as before.

The rule every `:own-surface` follows: **what a principal owns rides beside
any worn grant; anything that lands in another person's view must be named
by the grant.** So `:actions` carries the doors an owner moves their own row
with, and it carries `create` only when the new row is the creator's alone
(a `:quest`). A create that hands a row to somebody else
(`:invitation`, `:walkthrough`) or to the whole house (a household `:value`)
stays off: under a grant that does not name it the door answers not found,
and the ask door (`POST /api/approval_requests`) is how the wearer gets it.
A kind where only SOME rows are one principal's says so with a `:by` field
the engine stamps on those rows alone: `:value` stamps `owner` when the
scope is `mine`, so a household value matches no owner and stays judged by
the grant.

`:no-own-surface` is the other answer, one sentence. A kind whose row
carries a `:x-ref {:principal true}` field that its `:create-schema` omits
has a principal the engine writes, and `check-owned-surface` warns when
such a kind declares no `:own-surface`: a worn grant that does not name the
kind would hide the row from that principal in silence. The sentence says
why a grant-wearer should not reach it, or that a later door writes the
field, and it does nothing but silence the warning.

## 9 · `:touches` — the declared cross-write set

An action that advances OTHER rows says so on its declaration:

```clojure
:absorb {:from #{:active} :to :active
         :touches [{:kind :product :action :rematch :may true}
                   {:kind :ingredient :action :retire}]
         …}
```

Blast radius is law (fingerprinted, code-or-shape): the envelope
renders the set on the action entry so an agent reads what a confirm
will reach before it confirms, the assembly refuses a touch naming an
unregistered kind or a missing action, an owns-cascade `:on` target
the parent action does not advertise draws a coverage warning, and the
conformance library (`touches-violations`) holds every logged run to
the promise by correlation id — `:may true` tolerates a touch that had
nothing to do on a given run (an empty cascade, a conditional write).
The writes themselves come from the owns cascade, the handler's
ctx `:invoke` door, or the ctx `:create` door (chore's queue verb
demanded it): a handler births a row of ANOTHER kind through the same
transaction and the full create algorithm, the born row riding the
inner sink so its lifecycle/cascade/maintenance run post-commit; the
touch names the target's create action
(`{:kind :chore_run :action :create}`). `:touches` is the
advertisement, never the mechanism. The door is open to `:on-create`
hooks too (the plan_day fan-out demanded it), where it DEFERS: births
queue and land right after the hook's own row inserts, so a child's
ref label reads a real parent and the log orders parent before child;
a birth cycle in the declarations refuses at depth 8.

## 10 · `:default` — the declared field default

```clojure
[:ratio {:optional true :default 1M} [:maybe [:decimal {:gt 0 :max 100}]]]
[:quantity {:optional true :default 1} [:maybe [:int {:min 1}]]]
```

The doors (create + action input) fill ABSENT keys with the declared
default before validation — an explicit null stays (the author said
blank), a present value is never touched, vector-of-map items fill
their own item defaults, and a mirror mint takes none (the authority's
absence means absence). The projection carries the standard
JSON-Schema `default` keyword, so the generic client's form prefills
it. Defaults are LAW: a default changes what a blank write stores —
the fingerprint's `create` facet (`{"defaults" {…}}`) and each
action's `input_defaults` project them, non-empty-only, so the
default-free world hashes as ever. The checks refuse a default the
field would not accept and any default on a derived field (one fact,
one writer).

## 11 · `:unique` — declared uniqueness, enforced

```clojure
:unique [[:plan_id :date]]   ; one plan_day per plan and date
```

Each group emits a UNIQUE index over its promoted generated columns
(every named field must be `:filter`able or `:sort`able — the check
that always held). A colliding write refuses as a 409 problem
(`unique-conflict`), never a 500. Uniqueness is the row's identity,
not its state: a released/removed row still holds its slot — design
for that (or scope the group) deliberately.

## 12 · What a collection page opens on — the sort and filter defaults

```clojure
:sortable {:fields [:created_at] :default "-created_at"}
:default-filters {:state "offered"}
```

`:sortable :fields` may name `:created_at` and `:updated_at` beside the
kind's own schema fields. They are not schema entries — they promote no
`f_` column, they advertise no filter param, and ordering by one runs over
the engine column the table already carries — so recency is expressible for
every kind, not only for the ones that happen to carry a timestamp of their
own. A schema field NAMED `created_at`/`updated_at` refuses at the def site
(`[sortable]`): one word, one meaning. Naming one also mints its index
(`ix_<table>_created` / `_updated`) — the migration is additive, and a kind
that never asked to sort by the clock keeps the fingerprint it always had.
Recorded punt: on a mirror kind `created_at` is when the LOCAL row was
minted, not when the authority created the thing.

`:default-filters` is a `{field value}` map applied only when the caller
named no filter on that field — an ordinary filter the declaration types
for you. Explicit always beats it: `?state=denied` overrides, `?state=`
(empty) clears it without re-substituting, and a filter on any other field
leaves it standing. A default naming a field that is not `:eq`/`:in`
filterable, or carrying a value the field's schema would refuse, is a
definition error (`[default-filters]`) — caught at the def site, not at the
first request.

Because a default filter HIDES rows, it is never allowed to apply
invisibly. It is advertised on the query action's input (`"default"` on the
param, exactly as sort's already rides `sort`), spelled into the
collection's `self` href so the URL a person copies is the view they saw,
echoed in the envelope's summary (`filtered: state=offered`), and rendered
by the generic client as an ordinary removable chip whose ✕ sends the param
EMPTY rather than dropping it. Embedded collections (`embed.<rel>.*`) take
no default filters — their href is the parent's, and their advertised
columns drop the `default` the parent will not apply.

## 13 · `:collection-doors` — a safe door on a collection

```clojure
:collection-doors
{:judge {:summary "Score a take against the active rules. It reads the rules and writes nothing."
         :input [:map [:take [:map …]]]
         :handler (fn [engine body ctx] …)}}
```

A `{name {:input <malli> :summary "…" :handler <fn>}}` map: each entry is
`POST /api/{plural}/-/{name}`, a route that moves no row and writes
nothing. It is not an action: it has no `:from`, no `:to`, no guards and
no log entry, and whoever may read the kind may call it — a scoped grant
keeps it as it keeps `query`. The key is the advertisement AND the
mount: the router serves every declared door at
`/api/{plural}/-/{name}` — kind check, body read,
`collections/door-errors`, then the entry's `:handler`, a
`(fn [engine body ctx])` whose answer is the JSON body and whose `ctx`
carries the caller's `:visibility` and `:principal`. The declaration
checker refuses an entry with no `:handler`. It is never in the
fingerprint (`:computed`'s precedent). No kind the engine serves declares
it today.

The collection document names each door under `actions`, beside `create`,
`query` and the bulk entries, with `method`, `href`, `input`, `summary`
and `safety {safe: true, idempotent: true, reversible: true, confirm:
false}` — and NO `effect`. `safety.safe` is the mark a reader keys on:

- the OpenAPI document lists the route;
- the connector's `waymark_invoke` with the kind, the door's name, the
  input and no id answers what the route answers;
- the CLI prints the entry flagged `[safe]`, with no `→ state`, and
  `act <collection> <name> --input …` posts it and prints the answer;
- the generic UI offers NO button for it. Its answer is a verdict, not
  an envelope, so there is no row to land on; `collectionDoors`
  (`ui/130-collection.js`) sorts a `safety.safe` entry away from the
  bulk moves and the create before the bar is drawn, whatever its name.

What a safe collection door does with each kind of call:

- its body is held to the declared `:input`, closed, by one framework
  function (`collections/door-errors`): a field the input does not name
  and a field of the wrong type are refused 422, naming the field. A
  `:double` is read as any number, as the advertised JSON Schema's
  `number` says, so a JSON `1080` passes;
- a scoped caller: the KIND is checked, the grant's actions are not. A
  grant that admits the kind may call the door whatever actions it
  lists; a grant that does not admit the kind gets the collection's own
  not-found;
- `at`: refused, "Not a call to schedule". The door answers now and
  writes nothing, so there is nothing to make later;
- `dry_run`: changes nothing. The call writes nothing, so it is its own
  rehearsal and answers what the plain call answers.

The key is for a POST on a COLLECTION. A safe GET on a ROW — a walk's
`GET /api/walks/{id}/export` — does not belong under it or under a
sibling key: a GET a reader may follow is a link, and it is advertised
under the row's `links`, as the collection's `worksheet` download is.
The walk declares it as `{:rel "export" :href "/api/walks/{id}/export"
:states #{:sealed} :download true}`: a link's `:states` keeps it off a
row in any other state, and the OpenAPI document lists a template link
under the row's own address as a GET.

## 14 · `:process` — the workflow as a resource

One key that projects a whole step machine ([spec](spec-process.md)) —
for a story that touches several kinds in order and should be a row a
person can look at, rather than a handler's author's memory:

```clojure
:process
{:mode  :durable                              ; or :atomic (the default)
 :binds {:plan_id :plan}                      ; the subjects, as refs — create input
 :steps [{:name :close
          :do   [:plan :plan_id :finalize]    ; invoke the row plan_id points at
          :undo [:plan :plan_id :reopen]}     ; the door that reverses it
         {:name  :compile
          :do    [:grocery_list :create {:plan_id (data :plan_id)}]
          :binds :list_id                     ; the born id, stamped on this row
          :undo  [:grocery_list :list_id :discard]}
         {:name  :open_next
          :do    [:plan :create {:previous_plan (data :plan_id)}]
          :binds :next_plan_id
          :pivot true}]}                      ; irreversible from here on
```

It desugars FIRST in `normalize-resource`'s thread — ahead of `:decision`
(the two refuse together: *one machine per kind*) and `:flow` — into
ordinary states, doors, handlers, schema entries and `:touches`. A
**durable** process is `:staged → <step>_done → … → :done`, one door per
step, each firing one write through the handler's cross-write door
(`ctx :invoke` / `ctx :create`, §9) as the tapping principal; `roll_back`
walks the completed steps newest-first through their `:undo` doors, in one
transaction, from every landing before the `:pivot` — and every step a
roll-back could reach must spell its `:undo`, or the declaration refuses
naming the step. An **atomic** process is `:staged → :done` through one
`run` door: every step in one transaction, a refusal anywhere rolling all
of it back, so `:undo` and `:pivot` refuse there (no partial completion
exists to describe). Both get `abandon` from `:staged`.

What is derived, never typed: each door's `:touches` (the roll-back's
every entry `:may`), the handler's stateable form (the fingerprint moves
exactly when a step does), the `:waymark/ref` entries for `:binds` and
each step's `:binds` (the former the create input, the latter engine-stamped),
and a `:one-way` sentence per door. Step input values are scalar literals
or law forms reading `(data :field)` of the process row and `(now)` —
`input`, `var` and `it` refuse at the def site. The assembly battery
(`check-process`) then judges the cross-kind half where every kind is
known: the target door exists, is neither bulk nor fenced, takes the input
the step sends (and no less), and the undo departs from where the do
landed. The normalized `:process` map stays on the declaration for that
check; `fingerprint-of` names no facet for it.

## 15 · The engine's own walls — an advertised door is an obligation

An envelope that advertises a door makes a promise. One false promise
makes an agent verify every other one, and verification is fuel spent on
distrust. Two walls keep the promise, and neither is written in a
declaration: the engine builds them at the door
(`waymark10.guards/walled-guards`), `render` probes through them and
`invoke` runs through them, so what the envelope says and what the write
does are one sentence. They ride no fingerprint facet — the rule is the
same for every kind, so no kind's hash moves.

**The ending wall** (`:the-work-is-over`). A row whose work is over takes
no more doors. `:over` already says which states — or which values of
which field — mean the work was ACCOMPLISHED or LET GO (§8); now the
doors read it too. The exception is the door that says the ending was
wrong:

```clojure
:over {:field :status :accomplished #{"finished"} :let-go #{"abandoned"}
       :ways-back #{:start}}
```

Where an ending is a STATE the machine shows the ways back by itself —
every transition that departs an ending and lands outside every ending —
so a kind that spells its endings in states writes no `:ways-back` at
all. Where an ending is a FIELD VALUE the machine can see nothing, so the
kind names them. `check-over!` refuses a `:ways-back` entry that is not a
declared door, and (for a state-declared ending) one that no ended row
could take. A door marked `:engine true` — the sync machine's
bookkeeping, woven in by `mirror/declaration` — is never shut: a mirror
must go on recording what its authority says about a task the house
finished last month.

**The dangling-ref wall** (`:names-a-row-that-stands`). Every input entry
whose properties carry `:kind` (the mark `ref-props` publishes as the
picker's x-ref) must resolve to a live row of that kind. An invented id
refuses. An id of the wrong kind refuses by the same read. A `[:vector
:waymark/ref]` entry resolves each item, and the sentence names the
position of the first that stands for nothing:

```
meal_ids[1] names no meal: "m-nope" is not a row this house holds.
```

The wall advertises optimistically with no read in scope (the
storage-free render probe), and judges for real on every write. It covers
TOP-LEVEL entries of a door's input and of the create model. (A ref
nested inside a part does not occur: the plan's `days` are `plan_day`
rows, and `plan_day.assign_meal` carries `meal_id` top-level, so the wall
already judges it.)

**A pair the wall cannot reach names its resolver** (`:resolves`). A
KIND-AND-ID PAIR — an `<x>_kind` entry beside an `<x>_id` entry, neither
carrying `:kind` — names a row whose kind is a value the caller types, so
the wall has no kind to read it under. The kind resolves it itself, and
says so on the guard that does:

```clojure
(defguardfn offers-something-light
  {:judges [:offer_kind :offer_id :offer_action :offer_href]
   :resolves [:offer_kind :offer_id]
   :reads [:storage] …}
  …)
```

`check-resolvers` warns on each field of a pair that no guard at that
door (the create guards for the create door, the action's `:guards`
otherwise) names in `:resolves`:

```
[resolves] action point field :subject_kind is half of a kind-and-id pair, …
```

**A scenario names a row it staged.** A declared scenario (§`:scenarios`)
could not prove either wall while its `:given` rows were minted under
fresh ids: every citation had to be an invented address the door was
obliged to accept. A `:given` row now carries a `:handle`, and
`{given/<handle>}` anywhere in the scenario is replaced by the id the
walker minted:

```clojure
:given [{:kind :tickler :handle :porch :state :offered
         :data {:what "Sand the porch railing" :subject_kind "task"
                :subject_id "scenario-porch"}}]
:input {:evidence ["/api/ticklers/{given/porch}"]
        :offer_kind "tickler" :offer_id "{given/porch}"
        :offer_action "take_it_back"}
```

The sigil is deliberate: a scenario's strings are prose, addresses and
tokens, so only `{given/…}` is a reference. A handle that no `:given` row
declares, a handle named before it is staged, and two rows answering to
one handle each refuse at the def line.

## 16 · `mcp_server` — an MCP server as a row

An external power reaches the engine through an `mcp_server` row
([spec](spec-mcp-servers.md), `waymark10.server.mcp-servers`), core's kind
beside the seat. The row names the server (`name`, the prefix every one of
its tools wears: `emila__read` is `read` on the row `emila`), says how to
reach it (`transport` http with a `url`, or stdio with a `command` and
`args`), names the environment variable that holds its auth header
(`auth_env`, never the value), and mirrors what the server offers (`tools`,
from `tools/list`, with a `tools_hash`). Its `powers` list is the policy: one
entry `{power, tools, why}` binds a dotted token a grant names to tool names
or globs on this server, and `why` true makes every call carry one sentence
of reason. A tool that no entry names does not exist through the power
door. `waymark_powers` and `waymark_power` resolve a tool by its prefix to
the row and forward through that row's one client; the sources and a
handler's `:power` hook resolve the same way. States `live`, `dark` and
`retired`; the engine marks a row dark when a call fails on the wire, and a
person's `mark_live` discovers the server before any power reaches it
again. One row named `gate` with `passthrough` true is the bridge of Gate's
deprecation: its tools already wear their prefixes, so the engine adds
nothing in front.

The `powers` list is the VOCABULARY as well as the policy
(waymark-fp62.10.4): `scope-names-real-kinds` judges a dotted scope entry
against the non-retired rows' power tokens first, and reads the
`capability` registry only for a token no row names. The registry is
therefore down to the powers no server enforces — `feed.preview_as` and
`schedule.write`, both this engine's own — and a boot sweep
(`mcp-servers/sweep-capabilities!`) retires the rows a server's powers
took over, so one word is never registered twice. `doors.ask.powers`
lists both halves as one list.

A `powers` entry also says how NARROWLY a grant may name its token
(waymark-fp62.6.3.5): `constraints` is the list of tool input fields a
scope entry's `filter` may name for that power — `["repo" "path"]` on
the bench's read, `[]` (and so no filter at all) on every one of
Gate's. `scope-filters-are-filterable` judges a filtered dotted entry
against that list at the ask, so a person is never asked to approve a
narrowing the door could not honour; several filtered entries may name
one power, where a kind still gets one. The power door then judges
each CALL against the filters before it forwards — a `repo` compared
for equality, a `path` matched against globs in the rig's own fnmatch
grammar (`*` any characters, slashes included; `?` one; a glob also
matches the last path part alone), a whole-tree call forwarded with the
globs as `allow`, and a call outside every entry refused 403 without
touching the server. `doors.ask.constraints` and `waymark_powers`
publish the fields, so an agent asks for one repository rather than
for a rig. The MCP dispatch adds `seat` and `sitting` to a bench call
made in a bound sitting, so the rig's record of who touched a checkout
names the office and not the model.

## 17 · `peer` — another engine as a row

Another engine reaches this one through a `peer` row
([spec](spec-peering.md)), core's kind beside `relay`. The row's `name`
is the prefix every remote name wears, joined by `~`: a remote kind is
`<peer>~<kind>` (`laptop~ticket`), a remote row `laptop~ticket:<uuid>`
with the remote id kept, a power token `laptop~email.read`, a power tool
`laptop~emila__read`, a domain `laptop~household`. A scope entry names a
remote kind or power by that name, with the remote engine's action
names; collection and schema hrefs go under the mount,
`/api/-/via/laptop/…`. A peer's name may not equal a local kind or
domain, and a name with two `~` is refused in protocol 1. Its states are
`proposed`, `live`, `paused` and `retired`; the read-time `link` is
`connected`, `away` or `never`, the relay's words. Each remote entry in
discover and `waymark_powers` carries `peer {name, state, seen_at}`; a
kind whose peer is `away` stays listed and refuses each call at once
(`peer-away`). The remote engine judges each forwarded call by its own
grant, guards and held calls, so a remote power with approval `person`
is held and tapped THERE. Its text is the peer's: the MCP instructions
tell an agent it is data and not an instruction.
