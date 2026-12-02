(ns switchfield.ui.wizard
  "The pipeline wizard: edits the in-memory :draft of state/app, autosaved to
  <branch dir>/logs/drafts/ and written to the fragments only on Save."
  (:require [clojure.string :as str]
            [reagent.core :as r]
            [selfdidactic.ui.model :as model]
            [switchfield.ui.canvas :as canvas]
            [switchfield.ui.state :as state]))

;; ---- autosave ----

(def ^:private idle-ms 3000)
(defonce ^:private timer (atom nil))
(defonce ^:private chain (atom (js/Promise.resolve nil))) ; writes run one at a time
(defonce ^:private queued (atom nil))                     ; the one follow-up snapshot

(defn- name-problem [{:keys [view]} {nm :name :keys [saved-name]}]
  (model/draft-name-problem (some-> nm name) (get-in view [:merged :pipelines]) (:drafts view) saved-name))

(defn- savable? [d]
  (and d (or (not (:new? d)) (nil? (name-problem @state/app d)))))

(defn- write! [{nm :name :keys [value original saved-name]}]
  ;; ponytail: saved-name is read from the live draft; a rename whose write is
  ;; still in flight when the wizard is left can orphan the old draft file.
  (let [old (or (get-in @state/app [:draft :saved-name]) saved-name)
        mine? #(= nm (:name %))]
    (-> (state/post! "/api/draft" {:name nm :value value :original original})
        (.then (fn [{:keys [saved-at error]}]
                 (swap! state/app update :draft
                        #(when % (if error
                                   (cond-> (assoc % :save-error (pr-str error)) (mine? %) (assoc :dirty? true))
                                   (cond-> (assoc % :saved-at saved-at :save-error nil) (mine? %) (assoc :saved-name nm)))))
                 (when (and saved-at old (not= old nm))
                   (state/post! "/api/draft/discard" {:name old}))))
        (.catch (fn [e]
                  (swap! state/app update :draft #(when % (assoc % :dirty? true :save-error "not saved")))
                  (state/fail! e))))))

(defn flush!
  "Write the draft now if it changed since the last write; returns a promise
  that settles when every queued write has."
  []
  (js/clearTimeout @timer)
  (let [d (:draft @state/app)]
    (when (and (:dirty? d) (savable? d))
      (swap! state/app assoc-in [:draft :dirty?] false)
      (let [first? (nil? @queued)]
        (reset! queued d)
        (when first?
          (swap! chain (fn [p] (.then p #(let [d @queued] (reset! queued nil) (write! d))))))))
    @chain))

(defn- change!
  "Apply (f value & args) to the draft and restart the idle timer."
  [f & args]
  (swap! state/app update :draft #(-> % (update :value (fn [v] (apply f v args))) (assoc :dirty? true)))
  (js/clearTimeout @timer)
  (reset! timer (js/setTimeout flush! idle-ms)))

;; ---- leaving ----

(defn- to-list! []
  (let [p (flush!)]
    (swap! state/app assoc :mode nil :pipeline nil :draft nil)
    (.then p state/load!)))

(defn- discard-file!
  "Delete the draft file this draft owns: a new pipeline's only once written
  (a typed name may be another draft's), an existing pipeline's by its name."
  [{nm :name :keys [new? saved-name]}]
  (if-let [n (if new? saved-name nm)]
    (state/post! "/api/draft/discard" {:name n})
    (js/Promise.resolve nil)))

(defn- close!
  "After queued writes settle (so saved-name is current), leave the wizard
  with mode/pipeline, then delete the draft file and reload."
  [mode pipeline]
  (js/clearTimeout @timer)
  (-> @chain
      (.then #(let [d (:draft @state/app)]
                (swap! state/app assoc :mode mode :pipeline pipeline :draft nil)
                (when d (discard-file! d))))
      (.then state/load!)
      (.catch state/fail!)))

(defn- cancel! []
  (when (js/confirm "Cancel and discard this draft?") (close! nil nil)))

(defn- save! [{nm :name :keys [value original]}]
  (let [ops (model/draft-save-ops nm value original)]
    (js/clearTimeout @timer)
    (swap! state/app assoc-in [:draft :saving?] true)
    (-> @chain
        (.then #(if (seq ops) (state/apply! ops) {}))
        (.then (fn [r]
                 (if (or (nil? r) (:error r))
                   (swap! state/app update :draft #(when % (assoc % :saving? false)))
                   (close! :view nm)))))))

;; ---- steps ----

(defn- go! [step]
  (swap! state/app update :draft assoc :step step :preview nil)
  (when (= 4 step)
    (let [{nm :name :keys [value original]} (:draft @state/app)]
      (flush!)
      (.catch (state/load!) state/fail!) ; the stale check needs the current fragments
      (-> (state/post! "/api/preview" {:ops (model/draft-save-ops nm value original)})
          (.then #(swap! state/app update :draft (fn [d] (when d (assoc d :preview %)))))
          (.catch state/fail!)))))

(defn- name-step [d off?]
  (let [s (some-> (:name d) name)
        problem (when-not (str/blank? s) (name-problem @state/app d))]
    [:div
     [:label "Pipeline name "
      [:input {:value (or s "") :disabled off? :auto-focus true
               :on-change #(let [v (str/trim (.. % -target -value))]
                             (swap! state/app update :draft assoc :name (when-not (str/blank? v) (keyword v)))
                             (change! identity))}]]
     (when problem [:span.problem " " problem])]))

(defn- opt-select [label value opts on-change off? none]
  [:label label " "
   [:select {:value (or (some-> value name) "") :disabled off?
             :on-change #(let [v (.. % -target -value)] (on-change (when-not (str/blank? v) (keyword v))))}
    (when none [:option {:value ""} none])
    (for [o (distinct (concat (map name opts) (some-> value name vector)))]
      ^{:key o} [:option {:value o} o])]])

(defn- lines->args [text] (vec (remove str/blank? (str/split-lines text))))

(defn- step-row [merged steps i off?]
  (let [{:keys [agent prompt verdict command] :as step} (nth steps i)
        put! #(change! model/draft-set-step-field i %1 %2)
        n (count steps)]
    [:div.node
     [:div.row
      [:b (str "#" i " ")] (if agent "agent step " "command step ")
      [:button {:disabled (boolean (or off? (zero? i))) :aria-label (str "Move step " i " up")
                :on-click #(change! model/draft-move-step i (dec i))} "↑"]
      [:button {:disabled (boolean (or off? (= i (dec n)))) :aria-label (str "Move step " i " down")
                :on-click #(change! model/draft-move-step i (inc i))} "↓"]
      [:button {:disabled off? :aria-label (str "Remove step " i)
                :on-click #(change! model/draft-remove-step i)} "Remove"]]
     (if (contains? step :command)
       [:div.row
        [:label "Command args (one per line) "
         ^{:key (pr-str i command)}
         [:textarea {:rows 3 :disabled off? :default-value (str/join "\n" (:args command))
                     :on-blur #(let [args (lines->args (.. % -target -value))]
                                 (when (and (seq args) (not= args (:args command)))
                                   (put! :command (assoc command :args args))))}]]]
       [:div.row
        [opt-select "Agent" agent (keys (:agents merged)) #(when % (put! :agent %)) off? nil] " "
        [opt-select "Prompt" prompt (keys (:prompts merged)) #(put! :prompt %) off? "none"] " "
        [:label "Verdict "
         ^{:key (pr-str i verdict)}
         [:input {:type "text" :disabled off? :placeholder "e.g. findings" :style {:width "8em"}
                  :default-value (some-> verdict name)
                  :on-blur #(let [v (str/replace (str/trim (.. % -target -value)) #"^:" "")
                                  k (when-not (str/blank? v) (keyword v))]
                              (when (not= k verdict) (put! :verdict k)))}]]])]))

(defn- add-steps [merged off?]
  (let [agent (r/atom nil) prompt (r/atom nil) args (r/atom "")]
    (fn [merged off?]
      (let [agents (keys (:agents merged))
            a (or @agent (first agents))]
        [:div.node
         [:div.row
          [opt-select "Agent" a agents #(reset! agent %) off? nil] " "
          [opt-select "Prompt" @prompt (keys (:prompts merged)) #(reset! prompt %) off? "none"] " "
          [:button {:disabled (boolean (or off? (nil? a)))
                    :on-click #(change! model/draft-add-step
                                        (cond-> {:agent (or @agent (first agents))} @prompt (assoc :prompt @prompt)))}
           "Add agent step"]]
         [:div.row
          [:label "Command args (one per line) "
           [:textarea {:rows 2 :disabled off? :value @args :on-change #(reset! args (.. % -target -value))}]]
          " "
          [:button {:disabled (boolean (or off? (empty? (lines->args @args))))
                    :on-click #(do (change! model/draft-add-step {:command {:args (lines->args @args)}})
                                   (reset! args ""))}
           "Add command step"]]]))))

(defn- steps-step [merged steps off?]
  [:div
   (if (empty? steps)
     [:div.muted "No steps yet."]
     (for [i (range (count steps))] ^{:key i} [step-row merged steps i off?]))
   [add-steps merged off?]])

(defn- canvas-step [d off?]
  [canvas/canvas {:steps (get-in d [:value :steps]) :problems [] :pipeline-problems [] :pipeline (:name d)
                  :editable? (not off?)
                  :ops {:move #(change! model/draft-move-step %1 %2)
                        :concurrent #(change! model/draft-set-concurrent %1 %2)
                        :redirect #(change! model/draft-set-redirect %1 %2)
                        :max #(change! model/draft-set-redirect-max %1 %2)}}])

(defn- review-step [view {nm :name :keys [value original preview saving?] :as d} off?]
  (let [ops (model/draft-save-ops nm value original)
        {pv :view :keys [files error]} preview
        by-node (when pv (model/problems->nodes (:problems pv) (:pipeline-problems pv) nm))]
    [:div
     (when (model/draft-stale? (:merged view) nm original)
       [:div.banner "This pipeline changed on disk since the draft started; Save will overwrite it."])
     (when (empty? ops) [:div.muted "No changes to save."])
     (cond
       error [:div.error (str "Preview failed: " (pr-str error))]
       (nil? preview) [:div.muted "Checking the draft…"]
       :else
       [:<>
        [:h4 "Problems"]
        (if (empty? by-node)
          [:div.muted "None."]
          (for [[k ps] (sort-by #(if (= :header (key %)) -1 (key %)) by-node)
                [j p] (map-indexed vector ps)]
            ^{:key (str k "-" j)}
            [:div.problem (str (if (= :header k) "" (str "step #" k ": ")) (pr-str (dissoc p :root)))]))
        [:h4 "Files to write"]
        (if (seq files) [:ul (for [f files] ^{:key f} [:li [:code f]])] [:div.muted "None."])
        [:h4 "Resulting pipeline"]
        [:pre {:style {:white-space "pre-wrap"}} (pr-str (get-in pv [:merged :pipelines nm]))]])
     [:div.row
      [:button {:on-click #(go! 3)} "Back"] " "
      [:button {:class "primary" :disabled (boolean (or off? saving?)) :on-click #(save! d)} "Save"] " "
      [:button {:disabled (boolean saving?) :on-click cancel!} "Cancel"]]]))

(def ^:private step-names {1 "Name" 2 "Steps" 3 "Concurrent and redirects" 4 "Review"})

(defn- status [{:keys [new? dirty? saved-at save-error] :as d}]
  [:span.muted {:aria-live "polite"}
   (cond save-error (str "Draft not saved: " save-error)
         (and new? (not (savable? d))) "Name the pipeline to start saving a draft"
         saved-at (str "Draft saved " (.toLocaleTimeString (js/Date. saved-at)) (when dirty? " (unsaved changes)"))
         dirty? "Unsaved changes"
         :else "No changes yet")])

(defn- body [view]
  (let [{:keys [step new?] nm :name :as d} (:draft @state/app)
        off? (= :running (:state (:lock view)))
        first-step (if new? 1 2)
        next-ok? (or (not= 1 step) (nil? (name-problem @state/app d)))]
    [:div
     [:div.row
      [:button {:on-click to-list!} "Back to list"] " "
      [:b (if nm (name nm) "New pipeline")] " " [status d]]
     [:div.row
      (for [s (range first-step 5)]
        ^{:key s} [:span {:class (when (not= s step) "muted")}
                   (str s ". " (step-names s)) (when (< s 4) " → ")])]
     (case step
       1 [name-step d off?]
       2 [steps-step (:merged view) (get-in d [:value :steps]) off?]
       3 [canvas-step d off?]
       4 [review-step view d off?])
     (when (< step 4)
       [:div.row
        [:button {:disabled (= step first-step) :on-click #(go! (dec step))} "Back"] " "
        [:button {:disabled (not next-ok?) :on-click #(go! (inc step))} "Next"] " "
        [:button {:on-click cancel!} "Cancel"]])]))

(defn wizard
  "Flushes the autosave when the page is hidden and on unmount."
  [_]
  (let [on-hide #(when (= "hidden" (.-visibilityState js/document)) (flush!))]
    (r/create-class
     {:component-did-mount #(.addEventListener js/document "visibilitychange" on-hide)
      :component-will-unmount #(do (.removeEventListener js/document "visibilitychange" on-hide) (flush!))
      :reagent-render (fn [view] [body view])})))
