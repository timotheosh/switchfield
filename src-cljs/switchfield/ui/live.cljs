(ns switchfield.ui.live
  "The live run view: the pipeline's steps beside the shown step's events."
  (:require [reagent.core :as r]
            [selfdidactic.plugins.events :as events]
            [selfdidactic.ui.model :as model]
            [switchfield.ui.api :as api]
            [switchfield.ui.canvas :as canvas]
            [switchfield.ui.run :as run]
            [switchfield.ui.state :as state]))

(def ^:private event-cap 500)
(def ^:private stderr-cap 20000)

(defn- append
  "The live state with a response's events added, keeping the last event-cap.
  :dropped counts those cut off, so that row keys stay put."
  [{seen :events :keys [dropped] :as live} {new-events :events :keys [offset]}]
  (let [all (events/coalesce (into seen new-events))
        n   (max 0 (- (count all) event-cap))]
    (assoc live :offset offset :events (subvec all n) :dropped (+ dropped n))))

(defn- shown
  "What the view shows: the run view's steps, the shown step's index and its logs."
  [{:keys [live view] run-rec :run}]
  (let [{:keys [pipeline rv]} (run/run-data view run-rec)
        i (model/live-step (:steps rv) (:step live) (model/last-started (:entries run-rec)))]
    {:pipeline pipeline :rv rv :i i
     :logs (get (model/step-logs (:entries run-rec)) i)
     :running? (and (= :running (:state (:lock run-rec)))
                    (= :running (:status (get (:steps rv) i))))}))

(defn- update-live!
  "Change the live state, if it still shows path."
  [path f & args]
  (swap! state/app update :live #(if (= path (:path %)) (apply f % args) %)))

(defn- fail! [path e]
  ;; 404: the file is not there (yet); the next poll asks again
  (if (= 404 (:status (ex-data e)))
    (update-live! path assoc :loaded? true)
    (update-live! path assoc :error (ex-message e))))

(defn poll!
  "Fetch what is new for the shown step. A response for a path or offset that is
  no longer current is dropped."
  []
  (when (get-in @state/app [:live :open?])
    (let [{{:keys [out err]} :logs running? :running?} (shown @state/app)]
      (when (not= out (get-in @state/app [:live :path]))
        (swap! state/app update :live assoc
               :path out :offset 0 :events [] :dropped 0 :stderr nil :error nil :loaded? false))
      (when out
        (let [{:keys [offset stderr]} (:live @state/app)]
          (when (and err (not running?) (nil? stderr))
            (-> (api/get! (str "/api/log?path=" (js/encodeURIComponent err)))
                (.then (fn [{:keys [text]}]
                         (update-live! out assoc :error nil
                                       :stderr (subs text (max 0 (- (count text) stderr-cap))))))
                (.catch #(fail! out %))))
          (-> (api/get! (str "/api/events?path=" (js/encodeURIComponent (str offset ":" out))))
              (.then (fn [response]
                       (let [{:keys [path] :as live} (:live @state/app)]
                         (when (and (= out path) (= offset (:offset live)))
                           (update-live! out assoc :loaded? true :error nil)
                           (when (< offset (:offset response))
                             (swap! state/app update :live append response)
                             ;; a finished step's long log is read at once, not one chunk per poll
                             (when-not running? (poll!)))))))
              (.catch #(fail! out %))))))))

(defn open! []
  (swap! state/app assoc :live {:open? true :follow? true})
  (poll!))

(defn- select! [i auto]
  ;; choosing the step that would be shown anyway goes back to following the run
  (swap! state/app update :live assoc :step (when (not= i auto) i) :follow? true)
  (poll!))

(defn- event-view [{:keys [kind text input output error?] tool :name}]
  (case kind
    :thought [:details [:summary "thought"] [:pre text]]
    :tool-call [:details [:summary "⚙ " (str tool) " " [:span.muted (subs (str input) 0 500)]] [:pre input]]
    :tool-result [:details {:class (when error? "failed")}
                  [:summary (if error? "tool error" "tool result")] [:pre output]]
    :reply [:details [:summary "final reply"] [:pre text]]
    :error [:div.error text]
    [:pre text]))

(defn- at-end? [el]
  (< (- (.-scrollHeight el) (.-scrollTop el) (.-clientHeight el)) 8))

(defn- log-box
  "A scroll box that stays at the end while follow? is on; scrolling up turns it off."
  [_follow? & _]
  (let [el (atom nil) top (atom 0)
        stick! (fn [this]
                 (when (and (second (r/argv this)) @el)
                   (set! (.-scrollTop @el) (.-scrollHeight @el))))]
    (r/create-class
     {:component-did-mount stick!
      :component-did-update stick!
      :reagent-render
      (fn [_follow? & children]
        (into [:div.live-log
               {:tab-index 0 :role "log" :aria-label "Step output" :aria-live "off"
                :ref #(reset! el %)
                :on-scroll (fn [_]
                             (let [y (.-scrollTop @el)]
                               (cond (at-end? @el) (swap! state/app assoc-in [:live :follow?] true)
                                     (< y @top) (swap! state/app assoc-in [:live :follow?] false))
                               (reset! top y)))}]
              children))})))

(defn- sidebar [steps rv i started]
  (let [back (into {} (map (juxt :from :to)) (model/redirect-edges steps))
        auto (model/live-step (:steps rv) nil started)]
    [:nav.sidebar {:aria-label "Pipeline steps"}
     [canvas/arrowed steps {:style {:padding-right (+ 16 (* 9 (count back)))}}
      [:ul
       (for [[n _] (map-indexed vector steps)
            :let [status (when-not (:overlay-stale? rv) (:status (get (:steps rv) n)))]]
        ^{:key n}
        [:li {:data-i n}
         [:button {:class (when (= n i) "sel") :aria-current (when (= n i) "step")
                   :on-click #(select! n auto)}
          (str "#" n " " (model/step-name steps n))
          (when status [:<> " · " (when (= :running status) [run/lights]) " " (name status)])
          (when-let [to (back n)] [:div (str "back to #" to)])]])]]]))

(defn- failure
  "Why the shown step's last attempt was not ok."
  [{:keys [process reason err violations] :as failed}]
  (when failed
    [:div.error {:role "alert"}
     [:div "Step failed: " (name (or process :unknown)) (when reason (str " (" (name reason) ")"))]
     (for [[n v] (map-indexed vector violations)]
       ^{:key n} [:div (model/violation-text v)])
     (when (seq err) [:pre (subs err 0 (min stderr-cap (count err)))])]))

(defn screen [view]
  (let [app @state/app
        {:keys [follow? events dropped path stderr error loaded?]} (:live app)
        {:keys [pipeline rv i logs running?]} (shown app)
        steps (get-in view [:merged :pipelines pipeline :steps] [])]
    [:div
     [:div.row
      [:b (if i (str "#" i " " (model/step-name steps i)) "Waiting for the first step…")]
      (when-let [status (:status (get (:steps rv) i))] [:span.muted (name status)])
      [:label [:input {:type "checkbox" :checked (boolean follow?)
                       :on-change #(swap! state/app assoc-in [:live :follow?] (.. % -target -checked))}]
       " follow"]
      [run/stop-control (:run app)]
      [:button {:on-click #(swap! state/app assoc-in [:live :open?] false)} "Close"]]
     (when error [:div.error {:role "alert"} error])
     [run/summary view (:run app)]
     (when (and i (not= :running (:status (get (:steps rv) i))))
       [failure (model/failed-attempt (:entries (:run app)) i)])
     [:div.split.live
      [sidebar steps rv i (model/last-started (:entries (:run app)))]
      [:div.workspace
       ^{:key (str path)}
       [log-box follow?
        (if (seq events)
          (for [[n e] (map-indexed vector events)]
            ^{:key (+ dropped n)} [event-view e])
          [:div.muted {:role "status"} (model/output-placeholder i logs running? loaded?)])
        (when (seq stderr)
          [:<>
           [:h4 "stderr"]
           [:pre stderr]])]]]
     [run/log-pane]]))
