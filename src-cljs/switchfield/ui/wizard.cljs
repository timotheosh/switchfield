(ns switchfield.ui.wizard
  "The pipeline wizard: edits the in-memory :draft of state/app, autosaved to
  <branch dir>/logs/drafts/ and written to the fragments only on Save."
  (:require [clojure.string :as str]
            [reagent.core :as r]
            [selfdidactic.ui.model :as model]
            [switchfield.ui.canvas :as canvas]
            [switchfield.ui.state :as state]))

;; ---- autosave ----
;; One wizard session per open!: an atom {:written <name of the file this
;; session last wrote> :closing? bool}. Queued writes capture their session,
;; so a write from a wizard that was just left never touches the open draft.

(def ^:private idle-ms 3000)
(defonce ^:private timer (atom nil))
(defonce ^:private chain (atom (js/Promise.resolve nil))) ; writes run one at a time
(defonce ^:private pending (atom nil))                    ; slot of the write not yet started
(defonce ^:private current (atom nil))                    ; the open wizard's session
(defonce ^:private preview-seq (atom 0))

(defn- name-str [{n :name}] (if (keyword? n) (name n) n))

(defn- draft-kw [d] (keyword (name-str d)))

(defn- name-problem [{:keys [view]} d]
  (model/draft-name-problem (name-str d) (get-in view [:merged :pipelines]) (:drafts view)
                            (some-> @current deref :written)))

(defn- savable?
  "A new draft is written only under a name that clashes with nothing, or the
  name it already wrote."
  [d]
  (and d (or (not (:new? d))
             (let [{:keys [view]} @state/app]
               (model/draft-autosave-name? (name-str d) (get-in view [:merged :pipelines]) (:drafts view)
                                           (some-> @current deref :written))))))

(defn- write! [{:keys [sess value original] nm :name}]
  (when-not (:closing? @sess)
    (let [live? #(identical? sess @current)]
      (-> (state/post! "/api/draft" {:name nm :value value :original original})
          (.then (fn [{:keys [saved-at error]}]
                   (let [old (:written @sess)]
                     (when saved-at (swap! sess assoc :written nm))
                     (when (live?)
                       (swap! state/app update :draft
                              #(when % (if error
                                         (assoc % :save-error (pr-str error) :dirty? true)
                                         (assoc % :saved-at saved-at :save-error nil)))))
                     ;; a left session's rename never deletes a file the open session owns
                     (when (and saved-at old (not= old nm)
                                (not (and (not (live?)) (= old (some-> @current deref :written)))))
                       (state/post! "/api/draft/discard" {:name old})))))
          (.catch (fn [e]
                    (when (live?)
                      (swap! state/app update :draft #(when % (assoc % :dirty? true :save-error "not saved"))))
                    (state/fail! e)))))))

(defn flush!
  "Write the draft now if it changed since the last write; returns a promise
  that settles when every queued write has. No writes while closing."
  []
  (js/clearTimeout @timer)
  (let [d (:draft @state/app) s @current]
    (when (and s (not (:closing? @s)) (:dirty? d) (savable? d))
      (swap! state/app assoc-in [:draft :dirty?] false)
      (let [snap {:sess s :name (draft-kw d) :value (:value d) :original (:original d)}
            slot @pending]
        (if (and slot (identical? s (:sess @slot)))
          (reset! slot snap) ; coalesce into the one follow-up of this session
          (let [slot (atom snap)]
            (reset! pending slot)
            (swap! chain (fn [p] (.then p #(do (when (identical? slot @pending) (reset! pending nil))
                                                (write! @slot)))))))))
    @chain))

(defn open!
  "Start a wizard session on draft (:saved-name = the draft file it came from)."
  [{:keys [saved-name new?] :as draft}]
  (js/clearTimeout @timer)
  (reset! current (atom {:written saved-name :closing? false}))
  (swap! state/app assoc :mode :wizard
         :draft (-> draft (dissoc :saved-name) (assoc :step (if new? 1 2) :dirty? false))))

(defn- change!
  "Apply (f value & args) to the draft and restart the idle timer."
  [f & args]
  (swap! state/app update :draft #(-> % (update :value (fn [v] (apply f v args))) (assoc :dirty? true)))
  (js/clearTimeout @timer)
  (reset! timer (js/setTimeout flush! idle-ms)))

;; ---- leaving ----

(defn- to-list! []
  (let [p (flush!)]
    (reset! current nil)
    ;; :loading? holds the list's draft buttons until :drafts is fresh
    (swap! state/app assoc :mode nil :pipeline nil :draft nil :loading? true)
    (-> p (.then state/load!) (.catch state/fail!) (.finally #(swap! state/app dissoc :loading?)))))

(defn- closing! [s on?] (some-> s (swap! assoc :closing? on?)))

(defn- leave!
  "With session s's writes stopped and the queued ones settled, delete the
  file draft d owns (a new pipeline's last written name, an existing one's
  name), leave with mode/pipeline if s is still open, and reload."
  [s d mode pipeline]
  (-> @chain
      (.then #(let [n (if (:new? d) (some-> s deref :written) (:name d))]
                (when (identical? s @current)
                  (reset! current nil)
                  (swap! state/app assoc :mode mode :pipeline pipeline :draft nil :loading? true))
                (when n (state/post! "/api/draft/discard" {:name n}))))
      (.then state/load!)
      (.catch state/fail!)
      (.finally #(swap! state/app dissoc :loading?))))

(defn- start-closing!
  "Stop writes and lock the wizard's buttons; nil when already closing."
  []
  (let [s @current]
    (when (and s (not (:closing? @s)))
      (js/clearTimeout @timer)
      (closing! s true)
      (swap! state/app assoc-in [:draft :saving?] true)
      s)))

(defn- cancel! []
  (state/confirm! "Cancel and discard this draft?"
                  #(when-let [s (start-closing!)] (leave! s (:draft @state/app) nil nil))))

(defn- save! [{:keys [value original] :as d}]
  (when-let [s (start-closing!)]
    (let [nm (draft-kw d) ops (model/draft-save-ops nm value original)]
      (-> @chain
          (.then #(if (seq ops) (state/apply! ops) {}))
          (.then (fn [r]
                   (if (or (nil? r) (:error r))
                     ;; writes skipped while saving: mark dirty so the next flush catches up
                     (do (closing! s false)
                         (swap! state/app update :draft #(when % (assoc % :saving? false :dirty? true)))
                         (reset! timer (js/setTimeout flush! idle-ms)))
                     (leave! s d :view nm))))))))

;; ---- steps ----

(defn- go! [step]
  (swap! state/app update :draft assoc :step step :preview nil)
  (when (= 4 step)
    (let [{:keys [value original] :as d} (:draft @state/app)
          n (swap! preview-seq inc)
          put! (fn [pv] (when (= n @preview-seq)
                          (swap! state/app update :draft #(when % (assoc % :preview pv)))))]
      (flush!)
      (.catch (state/load!) state/fail!) ; the stale check needs the current fragments
      (-> (state/post! "/api/preview" {:ops (model/draft-save-ops (draft-kw d) value original)})
          (.then put!)
          (.catch (fn [e]
                    (put! {:error (or (:error (:body (ex-data e))) (ex-message e))})
                    (state/fail! e)))))))

(defn- name-step [d off?]
  (let [s (name-str d)
        problem (when-not (str/blank? s) (name-problem @state/app d))]
    [:div
     [:label "Pipeline name "
      ;; the raw text is kept and validated; the keyword is made for POSTs only
      [:input {:value (or s "") :disabled off? :auto-focus true
               :on-change #(do (swap! state/app update :draft assoc :name (.. % -target -value))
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
  [canvas/canvas {:steps (get-in d [:value :steps]) :problems [] :pipeline-problems [] :pipeline (draft-kw d)
                  :editable? (not off?)
                  :ops {:move #(change! model/draft-move-step %1 %2)
                        :concurrent #(change! model/draft-set-concurrent %1 %2)
                        :redirect #(change! model/draft-set-redirect %1 %2)
                        :max #(change! model/draft-set-redirect-max %1 %2)}}])

(defn- review-step [view {:keys [value original preview saving? new?] :as d} off?]
  (let [nm (draft-kw d)
        ops (model/draft-save-ops nm value original)
        {pv :view :keys [files error]} preview
        bad-name (when (and new? (not (model/valid-item-name? (name-str d)))) (name-problem @state/app d))
        by-node (when pv (model/problems->nodes (:problems pv) (:pipeline-problems pv) nm))]
    [:div
     (when (model/draft-stale? (:merged view) nm original)
       [:div.banner (if original
                      "This pipeline changed on disk since the draft started; Save will overwrite it."
                      "A pipeline with this name now exists; Save will replace it.")])
     (when bad-name [:div.error (str "Name: " bad-name)])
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
      [:button {:disabled (boolean saving?) :on-click #(go! 3)} "Back"] " "
      [:button {:class "primary" :disabled (boolean (or off? saving? bad-name (nil? pv)))
                :on-click #(save! d)} "Save"] " "
      [:button {:disabled (boolean (or off? saving?)) :on-click cancel!} "Cancel"]]]))

(def ^:private step-names {1 "Name" 2 "Steps" 3 "Concurrent and redirects" 4 "Review"})

(defn- status [{:keys [new? dirty? saved-at save-error] :as d}]
  [:span.muted {:aria-live "polite"}
   (cond save-error (str "Draft not saved: " save-error)
         (and new? (not (savable? d))) "Name the pipeline to start saving a draft"
         saved-at (str "Draft saved " (.toLocaleTimeString (js/Date. saved-at)) (when dirty? " (unsaved changes)"))
         dirty? "Unsaved changes"
         :else "No changes yet")])

(defn- body [view]
  (let [{:keys [step new?] :as d} (:draft @state/app)
        nm (name-str d)
        off? (= :running (:state (:lock view)))
        first-step (if new? 1 2)
        next-ok? (or (not= 1 step) (nil? (name-problem @state/app d)))]
    [:div
     [:div.row
      [:button {:disabled (boolean (:saving? d)) :on-click to-list!} "Back to list"] " "
      [:b (if (str/blank? nm) "New pipeline" nm)] " " [status d]]
     [:div.row.steps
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
        [:button {:disabled (boolean (or off? (:saving? d))) :on-click cancel!} "Cancel"]])]))

(defn wizard
  "Flushes the autosave when the page is hidden and on unmount."
  [_]
  (let [on-hide #(when (= "hidden" (.-visibilityState js/document)) (flush!))]
    (r/create-class
     {:component-did-mount #(.addEventListener js/document "visibilitychange" on-hide)
      :component-will-unmount #(do (.removeEventListener js/document "visibilitychange" on-hide) (flush!))
      :reagent-render (fn [view] [body view])})))
