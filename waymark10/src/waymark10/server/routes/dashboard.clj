(ns waymark10.server.routes.dashboard
  "The dashboard measure's route (dashboard measures 1/3): GET
  /api/dashboard_slots/{id}/-/measure answers the slot's number over
  its time window (waymark10.server.measure). GET
  /api/dashboards/{id}/-/tiles answers one tile for each active slot,
  in seat order: a slot on a peer's kind is a stored query the other
  engine counts live, `away` with its `seen_at` while the peer is away
  (docs/spec-peering.md R-14.23, waymark10.server.peering.stored). An
  engine whose app did
  not opt into the dashboard kinds answers the not-found any unserved
  collection draws; a scoped reader who cannot see the slot, the same
  not-found the row's own GET gives."
  (:require [waymark10.dashboard :as dash]
            [waymark10.server.invoke :as inv]
            [waymark10.server.measure :as measure]
            [waymark10.server.peering.stored :as stored]
            [waymark10.server.problems :as p]
            [waymark10.server.router :as router]
            [waymark10.server.store :as store]))

(set! *warn-on-reflection* true)

(defn- measure-get [eng]
  (fn [{{:keys [id]} :path-params :as req}]
    (let [rdef (or (get (inv/resources eng) dash/slot-kind)
                   (throw (p/not-found "collection" "dashboard_slots")))
          _ (router/check-kind! req rdef)
          _ (router/check-row! req rdef id)
          st (:storage eng)
          row (or (store/with-tx st #(store/load-row st % dash/slot-kind id {}))
                  (throw (p/not-found dash/slot-kind id)))]
      (router/json-response
       200 (measure/report eng row (router/visibility-of req)
                           (router/principal-of req))))))

(defn- tiles-get [eng]
  (fn [{{:keys [id]} :path-params :as req}]
    (let [rdef (or (get (inv/resources eng) dash/kind)
                   (throw (p/not-found "collection" "dashboards")))
          _ (router/check-kind! req rdef)
          _ (router/check-row! req rdef id)
          st (:storage eng)
          [row slots] (store/with-tx st
                        (fn [tx]
                          [(store/load-row st tx dash/kind id {})
                           (store/query-rows st tx dash/slot-kind {:dashboard_id id} {:all true})]))
          _ (when-not row (throw (p/not-found dash/kind id)))
          active (->> slots
                      (filter #(= "active" (some-> (:state %) name)))
                      (sort-by #(or (get-in % [:data :seat]) Long/MAX_VALUE)))]
      (router/json-response
       200 {:dashboard (str id)
            :tiles (stored/tiles eng (router/principal-of req)
                                 (router/visibility-of req) active)}))))

(defn routes [eng]
  {:module :dashboard
   :static [["/api/dashboard_slots/:id/-/measure" {:get (measure-get eng)}]
            ["/api/dashboards/:id/-/tiles" {:get (tiles-get eng)}]]})
