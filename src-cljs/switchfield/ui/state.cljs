(ns switchfield.ui.state
  (:require [reagent.core :as r]
            [switchfield.ui.api :as api]))

(defonce app (r/atom {:view nil :pipeline nil :mode nil :draft nil :error nil :tab :pipelines}))

(def ^:private detached "HEAD is detached: check out a branch to use the switchfield UI.")

(defn confirm!
  "Ask in the page (browsers can suppress js/confirm); run yes only on Confirm."
  [msg yes]
  (swap! app assoc :confirm {:msg msg :yes yes}))

(defn- message [e]
  (let [{:keys [body]} (ex-data e)
        body (if (map? body) (or (:error body) body) body)]
    (if (= :detached-head body) detached (str (or body (ex-message e) e)))))

(defn- show! [view]
  (if-let [err (:error view)]
    (swap! app assoc :error (pr-str err))
    (swap! app (fn [s] (let [s (-> s (update :view merge view) (assoc :error nil))
                             gone? (and (:pipeline s)
                                        (not (contains? (get-in view [:merged :pipelines]) (:pipeline s))))]
                         (cond-> s gone? (assoc :pipeline nil :mode nil))))))
  view)

(defn load! []
  (-> (api/get! "/api/timetable") (.then show!)))

(defn fail!
  "Show a request error; on a branch change reload the timetable first (nil then)."
  [e]
  (swap! app dissoc :notice)
  (let [{:keys [error branch]} (:body (ex-data e))]
    (if (= :branch-changed error)
      (do (swap! app assoc :mode nil :draft nil) ; an in-progress draft stays on disk
          (-> (load!)
              (.then #(swap! app assoc :error (str "The checked-out branch changed to " branch "; reloaded.")))
              (.catch #(swap! app assoc :error (message %))))
          nil)
      (swap! app assoc :error (message e)))))

(defn post!
  "POST with the branch the page loaded, so the server can refuse a stale page."
  [path body]
  (api/post! path (assoc body :branch (get-in @app [:view :branch]))))

(defn apply! [ops]
  (-> (post! "/api/apply" {:ops ops}) (.then show!) (.catch fail!)))

(defn post-view! [path body]
  (-> (post! path body) (.then show!) (.catch fail!)))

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
