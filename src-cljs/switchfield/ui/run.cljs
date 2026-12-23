(ns switchfield.ui.run
  (:require [clojure.string :as str]
            [reagent.core :as r]
            [selfdidactic.ui.model :as model]
            [switchfield.ui.api :as api]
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

(declare open-spec-dialog!)

(defn- start!
  "POST /api/run. spec is {:spec-id id} (reuse a saved spec) or {:spec-text text} (a new one);
  nil for a rerun, which keeps its own spec. :spec-required opens the spec dialog."
  [pipeline restart? spec]
  (-> (state/post! "/api/run" (merge {:pipeline pipeline :restart? restart?} spec))
      (.then #(do (swap! state/app assoc :spec-prompt nil :fast-until (+ (js/Date.now) 15000)) (state/poll!)))
      (.catch (fn [e]
                (let [{:keys [error message]} (:body (ex-data e))]
                  (if (#{:spec-required :bad-spec} error)
                    (open-spec-dialog! pipeline restart? message)
                    (state/fail! e)))))))

(defn- spec-dialog
  "Run asks for a fresh specification (Markdown or Org). A saved one can be chosen
  on purpose; it runs as is, or as a new spec once edited."
  [{:keys [pipeline restart? error specs]}]
  (let [v (r/atom "") src (r/atom nil)]
    (fn []
      [:form {:on-submit #(do (.preventDefault %)
                              (start! pipeline restart?
                                      (if (and @src (= @v (:text @src)))
                                        {:spec-id (:id @src)}
                                        {:spec-text @v})))}
       [:div "Specification for this run (Markdown or Org):"]
       [:textarea {:rows 12 :style {:width "100%"} :auto-focus true :value @v
                   :on-change #(reset! v (.. % -target -value))}]
       (when (seq specs)
         [:details
          [:summary "Reuse a previous specification"]
          [:ul
           (for [{:keys [id title modified]} specs]
             ^{:key id}
             [:li [:button {:type "button"
                            :on-click (fn [] (-> (api/get! (str "/api/spec?path=" (js/encodeURIComponent id)))
                                                 (.then (fn [{:keys [text]}] (reset! src {:id id :text text}) (reset! v text)))
                                                 (.catch state/fail!)))}
                   title]
              " " [:span.muted (.toLocaleString (js/Date. modified))]])]])
       [:div.row
        [:button {:type "submit" :class "primary" :disabled (str/blank? @v)} "Start run"] " "
        [:button {:type "button" :on-click #(swap! state/app assoc :spec-prompt nil)} "Cancel"]]
       (when error [:div.error {:role "alert"} error])])))

(defn- open-spec-dialog!
  "Show the dialog; the headless server given --spec/--config starts the run without it."
  ([pipeline restart?] (open-spec-dialog! pipeline restart? nil))
  ([pipeline restart? error]
   (-> (api/get! "/api/specs")
       (.then (fn [{:keys [supplied? specs]}]
                (if (and supplied? (nil? error))
                  (start! pipeline restart? nil)
                  (swap! state/app assoc :spec-prompt {:pipeline pipeline :restart? restart? :error error :specs specs}))))
       (.catch state/fail!))))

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
        [:button {:disabled (or running? (= :stale lock)) :on-click #(open-spec-dialog! pipeline false)} "Run"])
      (when unfinished?
        [:<>
         [:button {:class "primary" :disabled (= :stale lock) :on-click #(start! (or hp pipeline) false nil)} "Resume"]
         [:button {:on-click #(state/confirm! (model/restart-confirm-text rv (:root view))
                                                (fn [] (start! (or hp pipeline) true nil)))} "Restart"]])
      (when (= :stale lock)
        [:div.banner "A previous run's lock is stale (its process is gone). Clear it with `switchfield --force-unlock` (or run again with --force-unlock)."])]
     (when-let [prompt (:spec-prompt @state/app)] ^{:key (str prompt)} [spec-dialog prompt])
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
