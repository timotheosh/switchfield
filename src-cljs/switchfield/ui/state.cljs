(ns switchfield.ui.state
  (:require [reagent.core :as r]
            [switchfield.ui.api :as api]))

(defonce app (r/atom {:view nil :pipeline nil :error nil :tab :pipelines}))

(defn- message [e]
  (let [{:keys [body]} (ex-data e)
        body (if (map? body) (or (:error body) body) body)]
    (str (or body (ex-message e) e))))

(defn- show! [view]
  (if-let [err (:error view)]
    (swap! app assoc :error (if (= :detached-head err)
                              "HEAD is detached: check out a branch to use the switchfield UI."
                              (pr-str err)))
    (swap! app (fn [s] (-> s (update :view merge view) (assoc :error nil)
                           (update :pipeline #(or (when (contains? (get-in view [:merged :pipelines]) %) %)
                                                  (first (keys (get-in view [:merged :pipelines])))))))))
  view)

(defn fail! [e] (swap! app assoc :error (message e)))

(defn load! []
  (-> (api/get! "/api/timetable") (.then show!) (.catch fail!)))

(defn apply! [ops]
  (-> (api/post! "/api/apply" {:ops ops}) (.then show!) (.catch fail!)))

(defn post-view! [path body]
  (-> (api/post! path body) (.then show!) (.catch fail!)))

(defn set-run!
  "Store the polled run record and refresh the lock (it drives editing disabled)."
  [{:keys [lock] :as run}]
  (swap! app (fn [s] (cond-> (assoc s :run run :run-error nil)
                       (and lock (:view s)) (assoc-in [:view :lock] lock)))))

(defn poll! []
  (-> (api/get! "/api/run") (.then set-run!)
      (.catch #(swap! app assoc :run-error (message %)))))

(defn show-log! [path]
  (swap! app assoc :log {:path path :text nil})
  (-> (api/get! (str "/api/log?path=" (js/encodeURIComponent path)))
      (.then #(swap! app assoc :log {:path path :text (:text %)}))
      (.catch #(swap! app assoc :log {:path path :error (message %)}))))
