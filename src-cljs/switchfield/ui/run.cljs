(ns switchfield.ui.run
  (:require [reagent.core :as r]
            [selfdidactic.ui.model :as model]
            [switchfield.ui.state :as state]))

(def ^:private exit-text
  {:success "success (exit 0)" :step-failed "step failed (exit 3)" :violations "violations (exit 4)"
   :review-failed "review failed or redirect limit reached (exit 5)"})

(def ^:private log-cap 20000)

(defn run-data
  "{:pipeline <of the latest header> :rv run-view} from the polled run, or nil."
  [view run]
  (let [entries (:entries run)
        hp      (:pipeline (last (filter #(= :header (:entry %)) entries)))]
    (when hp
      {:pipeline hp
       :rv (try (model/run-view entries (get-in view [:merged :pipelines hp :steps] []) (:state (:lock run)))
                (catch :default _ nil))})))

(defn overlay
  "Per-step run data when the latest run is of the selected pipeline, else nil."
  [view run selected]
  (let [{:keys [pipeline rv]} (run-data view run)]
    (when (and (= pipeline selected) rv (not (:overlay-stale? rv))) (:steps rv))))

(defn- delay-ms [{:keys [view fast-until]}]
  (if (or (= :running (:state (:lock view))) (< (js/Date.now) (or fast-until 0))) 2000 10000))

(defn poller
  "Renders nothing; polls GET /api/run (2 s while running or just started, else 10 s).
  One request at a time; the timer is cleared on unmount."
  []
  (let [alive (atom true) timer (atom nil)
        tick  (fn tick []
                (-> (state/poll!)
                    (.finally #(when @alive (reset! timer (js/setTimeout tick (delay-ms @state/app)))))))]
    (r/create-class
     {:component-did-mount tick
      :component-will-unmount #(do (reset! alive false) (js/clearTimeout @timer))
      :reagent-render (fn [] nil)})))

(defn- start! [pipeline restart?]
  (-> (state/post! "/api/run" {:pipeline pipeline :restart? restart?})
      (.then #(do (swap! state/app assoc :fast-until (+ (js/Date.now) 15000)) (state/poll!)))
      (.catch state/fail!)))

(defn controls
  "Run (hidden while a run is unfinished: the CLI would resume it anyway),
  Resume and Restart; Run and Resume are disabled on a running or stale lock."
  [view run pipeline]
  (let [lock        (:state (:lock view))
        running?    (= :running lock)
        {hp :pipeline rv :rv} (run-data view run)
        unfinished? (and (:unfinished? run) (not running?))]
    [:div.runbar
     [:div.row
      (when-not unfinished?
        [:button {:disabled (or running? (= :stale lock)) :on-click #(start! pipeline false)} "Run"])
      (when unfinished?
        [:<>
         [:button {:class "primary" :disabled (= :stale lock) :on-click #(start! (or hp pipeline) false)} "Resume"]
         [:button {:on-click #(state/confirm! (model/restart-confirm-text rv (:root view))
                                                (fn [] (start! (or hp pipeline) true)))} "Restart"]])
      (when (= :stale lock)
        [:div.banner "A previous run's lock is stale (its process is gone). Clear it with `switchfield --force-unlock` (or run again with --force-unlock)."])]
     (when-let [{:keys [exit log]} (:child run)]
       [:div.error {:role "alert"} (str "Run exited with code " exit " ")
        [:button {:on-click #(state/show-log! log)} "show log"]])
     (when-let [e (:run-error @state/app)] [:div.error {:role "alert"} (str "Run status: " e)])
     (when (:overlay-stale? rv)
       [:div.muted "The pipeline changed since this run; step statuses are hidden."])
     (when rv
       [:div.runsum {:class (name (:state rv))} (str "Run of " (name hp) ": " (name (:state rv))
                        (when (:exit-status rv) (str ", " (get exit-text (:exit-status rv) (name (:exit-status rv)))))
                        (when (:resumed? rv) " (resumed)")
                        (when (:worktree? rv) (str " in worktree " (:worktree-path rv))))])]))

(defn log-pane []
  (when-let [{:keys [path text error]} (:log @state/app)]
    (let [long? (> (count text) log-cap)]
      [:div.logpane
       [:div.muted path " " [:button {:on-click #(swap! state/app dissoc :log)} "close"]]
       (cond error [:div.error error]
             (nil? text) [:div.muted "loading…"]
             :else [:<>
                    (when long? [:div.muted (str "Showing the last " log-cap " of " (count text) " characters.")])
                    [:pre (if long? (subs text (- (count text) log-cap)) text)]])])))
