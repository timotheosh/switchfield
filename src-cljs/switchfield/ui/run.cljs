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
  "Renders nothing; polls GET /api/run (2 s while running or just started, else 10 s),
  then calls after-poll. One request at a time; the timer is cleared on unmount."
  [after-poll]
  (let [alive (atom true) timer (atom nil)
        tick  (fn tick []
                (-> (state/poll!)
                    (.then after-poll)
                    (.finally #(when @alive (reset! timer (js/setTimeout tick (delay-ms @state/app)))))))]
    (r/create-class
     {:component-did-mount tick
      :component-will-unmount #(do (reset! alive false) (js/clearTimeout @timer))
      :reagent-render (fn [] nil)})))

(defn lights
  "Three green lights that chase each other while a step is running."
  []
  [:span.lights {:role "img" :aria-label "running"} [:i] [:i] [:i]])

(defn- starting-status []
  [:div {:role "status"} [lights] " Starting…"])

(declare open-spec-dialog!)

(defn- start!
  "POST /api/run. spec is {:spec-id id} (reuse a saved spec) or {:spec-text text} (a new one);
  nil for a rerun, which keeps its own spec. :spec-required opens the spec dialog."
  [pipeline restart? spec]
  (when (state/begin-start!)
    (-> (state/post! "/api/run" (merge {:pipeline pipeline :restart? restart?} spec))
        (.then #(do (swap! state/app assoc :spec-prompt nil :fast-until (+ (js/Date.now) 60000))
                    (state/start-posted!)
                    (state/poll!)))
        (.catch (fn [e]
                  (state/end-start!)
                  (let [{:keys [error message]} (:body (ex-data e))]
                    (if (#{:spec-required :bad-spec} error)
                      (open-spec-dialog! pipeline restart? message)
                      (state/fail! e))))))))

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
       (when (:starting @state/app) [starting-status])
       [:div.row
        [:button {:type "submit" :class "primary" :disabled (or (str/blank? @v) (some? (:starting @state/app)))} "Start run"] " "
        [:button {:type "button" :on-click #(swap! state/app assoc :spec-prompt nil)} "Cancel"]]
       (when error [:div.error {:role "alert"} error])])))

(defn- open-spec-dialog!
  "Show the dialog; the headless server given --spec/--config starts the run without it."
  ([pipeline restart?] (open-spec-dialog! pipeline restart? nil))
  ([pipeline restart? error]
   (when (state/begin-start!)
     (-> (api/get! "/api/specs")
         (.then (fn [{:keys [supplied? specs]}]
                  (state/end-start!)
                  (if (and supplied? (nil? error))
                    (start! pipeline restart? nil)
                    (swap! state/app assoc :spec-prompt {:pipeline pipeline :restart? restart? :error error :specs specs}))))
         (.catch (fn [e] (state/end-start!) (state/fail! e)))))))

(defn- finding-view [f]
  (if (and (map? f) (:problem f))
    [:div.finding
     [:b (:problem f)]
     (for [k [:evidence :justification :required-outcome] :when (get f k)]
       ^{:key k} [:div [:span.muted (str (name k) ": ")] (get f k)])]
    [:pre.finding (pr-str f)]))

(defn- redirects-panel
  "Every redirect of the run, and the findings behind the last one."
  [trail]
  (when (seq trail)
    (let [{:keys [from-name to-name findings]} (last trail)]
      [:div.redirects
       [:div.muted (str "Redirects: " (count trail))]
       [:ul
        (for [[k {:keys [from-name to-name] n :count}] (map-indexed vector trail)]
          ^{:key k} [:li (str from-name " ↩ " to-name " (redirect " n ")")])]
       [:details
        [:summary (str "Findings from the last redirect (" from-name " → " to-name ")")]
        (if (seq findings)
          (for [[k f] (map-indexed vector findings)] ^{:key k} [finding-view f])
          [:div.muted "No findings were recorded for it."])]])))

(def ^:private stop-overdue-ms 30000)

(defn- stop! []
  (let [asked (js/Date.now)]
    (swap! state/app assoc :stopping {:asked asked})
    (js/setTimeout #(swap! state/app (fn [s] (if (= asked (:asked (:stopping s)))
                                              (assoc-in s [:stopping :overdue?] true)
                                              s)))
                   stop-overdue-ms)
    (-> (state/post! "/api/run/stop" {})
        (.then (fn [_] (state/poll!)))
        (.catch (fn [e]
                  (swap! state/app dissoc :stopping)
                  ;; 409: the run ended by itself first
                  (if (= 409 (:status (ex-data e)))
                    (state/poll!)
                    (state/fail! e)))))))

(defn stop-control
  "Stop run, asking in place, then how the stop is going."
  []
  (let [asking? (r/atom false)]
    (fn []
      (if-let [{:keys [overdue?]} (:stopping @state/app)]
        (if overdue?
          [:span.error {:role "alert"} "The run has not stopped. A run started by an older Switchfield cannot be stopped from here."]
          [:span {:role "status"} [lights] " Stopping…"])
        (if @asking?
          [:span.ask {:role "alertdialog" :aria-label "Stop this run?"}
           "Discard this stage's work and stop?"
           [:button {:class "danger" :on-click #(do (reset! asking? false) (stop!))} "Stop"]
           [:button {:auto-focus true :on-click #(reset! asking? false)} "Keep running"]]
          [:button {:on-click #(reset! asking? true)} "Stop run"])))))

(defn- squash-panel
  "The command that combines the run's stage commits into one signed commit."
  [command]
  (when command
    [:div.squash
     [:div.muted "The run committed each stage, unsigned. To combine them into one signed commit, run:"]
     [:pre.squash-cmd command]
     [:button {:on-click #(.writeText js/navigator.clipboard command)} "Copy"]]))

(defn run-box
  "The latest run: how it went, and the buttons that act on it. extra is the
  caller's own button for looking at the run (Live view, or Close)."
  [view run pipeline extra]
  (let [lock        (:state (:lock run))
        {hp :pipeline rv :rv} (run-data view run)
        unfinished? (and (:unfinished? run) (not= :running lock))
        starting?   (some? (:starting @state/app))
        target      (or hp pipeline)
        steps       (get-in view [:merged :pipelines hp :steps] [])
        running     (for [[i s] (map-indexed vector (:steps rv)) :when (= :running (:status s))]
                      (model/step-name steps i))
        buttons
        (for [action (model/run-actions (some? rv) lock unfinished?)]
          ^{:key action}
          [:<>
           (case action
             :live    extra
             :stop    [stop-control]
             :run     [:button {:class "primary" :disabled (or starting? (= :stale lock))
                                :on-click #(open-spec-dialog! pipeline false)} "Run"]
             :resume  [:button {:class "primary" :disabled (or starting? (= :stale lock))
                                :on-click #(start! target false nil)} "Resume"]
             :restart [:button {:disabled starting?
                                :on-click #(state/confirm! (model/restart-confirm-text rv (:root view))
                                                           (fn [] (start! target true nil)))} "Restart"])])]
    [:div.runbar
     [:div.runsum {:class (some-> rv :state name)}
      [:div.runhead
       [:span.runtext
        (when (seq running) [lights])
        (if rv
          (str (when (seq running) " ") "Run of " (name hp) ": " (name (:state rv))
               (when (seq running) (str " " (str/join ", " running)))
               (when (:exit-status rv) (str ", " (get exit-text (:exit-status rv) (name (:exit-status rv)))))
               (when (:resumed? rv) " (resumed)"))
          "No run to show.")]
       (into [:div.row] buttons)]
      (when (:worktree? rv) [:div.where (str "worktree " (:worktree-path rv))])
      (when-let [{:keys [exit log]} (:child run)]
        [:div.error {:role "alert"} (str "Run exited with code " exit " ")
         [:button {:on-click #(state/show-log! log)} "show log"]])
      (when-let [e (:run-error @state/app)] [:div.error {:role "alert"} (str "Run status: " e)])]
     (when (= :stale lock)
       [:div.banner "A previous run's lock is stale (its process is gone). Clear it with `switchfield --force-unlock` (or run again with --force-unlock)."])
     (when (and starting? (not (:spec-prompt @state/app))) [starting-status])
     (when-let [prompt (:spec-prompt @state/app)] ^{:key (str prompt)} [spec-dialog prompt])
     (when (:overlay-stale? rv)
       [:div.muted "The pipeline changed since this run; step statuses are hidden."])
     [squash-panel (:squash-command rv)]
     [redirects-panel (:redirect-trail rv)]]))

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
