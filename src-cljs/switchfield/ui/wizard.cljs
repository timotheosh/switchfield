(ns switchfield.ui.wizard
  "The pipeline wizard: edits the in-memory :draft of state/app, autosaved to
  <branch dir>/logs/drafts/ and written to the fragments only on Save."
  (:require [clojure.string :as str]
            [reagent.core :as r]
            [selfdidactic.ui.flow :as flow]
            [selfdidactic.ui.model :as model]
            [switchfield.ui.canvas :as canvas]
            [switchfield.ui.panels :as panels]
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

(defonce ^:private adding? (r/atom false)) ; the Add step form is open
(defonce ^:private editing? (r/atom false)) ; the step's Edit dialog is open
(defonce ^:private creating (r/atom nil))  ; {:root :agents|:prompts :on-done fn}: the create dialog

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
  (reset! adding? false)
  (reset! editing? false)
  (reset! creating nil)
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

(defn- opt-select
  "A select over opts; nil value shows placeholder. on-new adds a create option (it never becomes the value)."
  [label value opts on-change off? placeholder & [on-new]]
  [:label.f [:span label]
   [:select {:value (or (some-> value name) "") :disabled off?
             :on-change #(let [t (.-target %) v (.-value t)]
                           (if (= "+new" v)
                             (do (set! (.-value t) (or (some-> value name) "")) (on-new))
                             (on-change (when-not (str/blank? v) (keyword v)))))}
    (when (nil? value) [:option {:value ""} placeholder])
    (for [o (distinct (concat (map name opts) (some-> value name vector)))]
      ^{:key o} [:option {:value o} o])
    (when on-new [:option {:value "+new"} (str "＋ Create new " (str/lower-case label) "…")])]])

(defn- split-args
  "Split a command line into args on whitespace; quotes group words."
  [text]
  (mapv #(if (re-find #"^([\"']).*\1$" %) (subs % 1 (dec (count %))) %)
        (re-seq #"\"[^\"]*\"|'[^']*'|\S+" text)))

(defn- join-args [args]
  (str/join " " (map #(if (re-find #"\s" %) (str "\"" % "\"") %) args)))

(defn- sel-index
  "The selected step, defaulting to the first; nil when there are no steps."
  [d]
  (let [n (count (get-in d [:value :steps]))]
    (when (pos? n) (min (or (:sel d) 0) (dec n)))))

(defn- select-step!
  "Select step i for editing; leaves the Add step form and shows the Steps page."
  [i]
  (swap! state/app assoc-in [:draft :sel] i)
  (reset! adding? false)
  (reset! editing? false)
  (when (not= 2 (get-in @state/app [:draft :step])) (go! 2)))

(defn- create! [root on-done] (reset! creating {:root root :on-done on-done}))

(defn- redirect-row
  "Redirect to an earlier agent step: a select over the steps before this one
  (named as in the flow), and the max number of redirects."
  [steps i off?]
  (let [cur     (get-in steps [i :redirect])
        names   (flow/step-names steps)
        targets (sort (vals (into {} (for [j (range i) :let [a (:agent (nth steps j))] :when a] [a j]))))
        mx      (:max cur)]
    (when (or cur (seq targets))
      [:<>
       [:label.f [:span "Redirect to"]
        [:select {:disabled off? :value (or (some-> (:agent cur) name) "")
                  :on-change #(change! model/draft-set-redirect i (.. % -target -value))}
         [:option {:value ""} "No redirect"]
         (for [j targets :let [a (name (:agent (nth steps j)))]]
           ^{:key j} [:option {:value a} (str (names j) " (step " (inc j) ")")])]]
       (when (and cur (not (contains? (nth steps i) :command)))
         (let [verdict (:verdict (nth steps i))]
           [:label.f [:span "Verdict key"]
            ^{:key (pr-str i verdict)}
            [:input {:type "text" :disabled off? :default-value (some-> verdict name)
                     :placeholder "output key to check, e.g. findings"
                     :on-blur #(let [v (str/replace (str/trim (.. % -target -value)) #"^:" "")
                                     k (when-not (str/blank? v) (keyword v))]
                                 (when (and k (not= k verdict)) (change! model/draft-set-step-field i :verdict k)))}]]))
       (when cur
         [:div.f [:span "Redirect when the verdict"]
          [:span
           (for [[sym label] [['not-empty? "is not empty (e.g. has findings)"] ['some? "exists (is not nil)"]]
                 :let [cur-sym (get cur :verdict 'not-empty?)]]
             ^{:key sym}
             [:label [:input {:type "radio" :name (str "redirect-fn-" i) :disabled off?
                              :checked (= sym cur-sym)
                              :on-change #(change! model/draft-set-redirect-fn i sym)}]
              " " label " "])]])
       (when cur
         [:label.f [:span "Max redirects"]
          ^{:key (pr-str i mx)}
          [:input {:type "number" :min 1 :disabled off? :default-value mx :placeholder "no limit"
                   :on-blur #(let [v (.. % -target -value)
                                   n (when-not (str/blank? v) (js/parseInt v 10))]
                               (when (not= n mx) (change! model/draft-set-redirect-max i n)))}]])])))

(defn- edit-dialog
  "The form for what a step runs: for an agent step the agent's own edit form
  (edits save to the shared agent, prompt included); for a command step the command."
  [view steps i off?]
  (let [merged (:merged view)
        {:keys [agent command] :as step} (nth steps i)
        put! #(change! model/draft-set-step-field i %1 %2)]
    [:div.modal-backdrop {:on-click #(reset! editing? false)}
     [:div.modal {:role "dialog" :aria-modal true :aria-label "Edit step" :style {:width "min(46rem,94vw)"} :on-click #(.stopPropagation %)}
      [:h3 (if (contains? step :command) "Edit command step" "Edit agent step")]
      (if (contains? step :command)
        [:label.f [:span "Command"]
         ^{:key (pr-str i command)}
         [:input {:type "text" :disabled off? :auto-focus true :default-value (join-args (:args command))
                  :on-blur #(let [args (split-args (.. % -target -value))]
                              (when (and (seq args) (not= args (:args command)))
                                (put! :command (assoc command :args args))))}]]
        [:<>
         [opt-select "Agent" agent (keys (:agents merged)) #(when % (put! :agent %)) off? "Select an agent…"
          #(create! :agents (fn [nm] (put! :agent nm)))]
         (when (contains? (:agents merged) agent)
           [:<>
            [:div.muted "Changes to the agent are saved to the shared agent definition right away."]
            ^{:key agent} [panels/item-editor view :agents agent off? true]])])
      [:div.row [:button.primary {:on-click #(reset! editing? false)} "Done"]]]]))

(defn- step-row
  "The editor of one step: its name, Edit and Remove, then its redirect."
  [view steps i title off?]
  (let [step (nth steps i)]
    [:div.node
     [:div.row
      [:b title]
      [:button {:disabled off? :on-click #(reset! editing? true)} "Edit"]
      [:button {:disabled off? :aria-label "Remove step" :on-click #(change! model/draft-remove-step i)} "Remove"]]
     [redirect-row steps i off?]
     (when @editing? [edit-dialog view steps i off?])]))

(defn- add-step-form
  "Shown only after Add step is pressed; mounting it fresh clears every field."
  [merged steps off?]
  (let [agent (r/atom nil) redirect (r/atom nil) cmd (r/atom "") kind (r/atom :agent)]
    (fn [merged steps off?]
      (let [add! (fn [step]
                   (let [n (count (get-in @state/app [:draft :value :steps]))]
                     (change! model/draft-add-step step)
                     (swap! state/app assoc-in [:draft :sel] n)
                     (reset! adding? false)))]
        [:div.node
         [:div.row [:b "New step"]
          (for [[k label] [[:agent "Agent step"] [:command "Command step"]]]
            ^{:key k} [:label [:input {:type "radio" :name "step-kind" :checked (= k @kind) :disabled off?
                                       :on-change #(reset! kind k)}]
                       label])]
         (if (= :agent @kind)
           [:<>
            [opt-select "Agent" @agent (keys (:agents merged)) #(reset! agent %) off? "Select an agent…"
             #(create! :agents (fn [nm] (reset! agent nm)))]
            (let [names   (flow/step-names steps)
                  targets (sort (vals (into {} (for [[j st] (map-indexed vector steps) :when (:agent st)] [(:agent st) j]))))]
              (when (seq targets)
                [:label.f [:span "Redirect to"]
                 [:select {:disabled off? :value (or @redirect "")
                           :on-change #(reset! redirect (not-empty (.. % -target -value)))}
                  [:option {:value ""} "No redirect"]
                  (for [j targets :let [a (name (:agent (nth steps j)))]]
                    ^{:key j} [:option {:value a} (str (names j) " (step " (inc j) ")")])]]))]
           [:label.f [:span "Command"]
            [:input {:type "text" :disabled off? :placeholder "e.g. mvn test -q" :auto-focus true
                     :value @cmd :on-change #(reset! cmd (.. % -target -value))}]])
         [:div.row
          (if (= :agent @kind)
            [:button.primary {:disabled (boolean (or off? (nil? @agent)))
                              :on-click #(add! (cond-> {:agent @agent} @redirect (assoc :redirect {:agent (keyword @redirect)})))}
             "Save"]
            [:button.primary {:disabled (boolean (or off? (empty? (split-args @cmd))))
                              :on-click #(add! {:command {:args (split-args @cmd)}})}
             "Save"])
          [:button {:on-click #(reset! adding? false)} "Cancel"]]]))))

(defn- steps-step [view steps d off?]
  (let [i (sel-index d) merged (:merged view)]
    [:div
     (cond
       @adding? [add-step-form merged steps off?]
       (nil? i) [:div.muted "No steps yet. Use Add step to create the first one."]
       :else ^{:key i} [step-row view steps i (nth (flow/step-names steps) i) off?])]))

(defn- create-modal
  "Dialog for creating a reusable agent or prompt; Cancel/Escape/backdrop leave everything unchanged."
  [merged off?]
  (when-let [{:keys [root on-done]} @creating]
    [:div.modal-backdrop {:on-click #(reset! creating nil)}
     [:div.modal {:role "dialog" :aria-modal true :aria-label (str "New " (if (= :agents root) "agent" "prompt"))
                  :on-click #(.stopPropagation %)}
      [:h3 (str "New " (if (= :agents root) "agent" "prompt"))]
      [:div.muted "Saved as a reusable definition and selected here."]
      [panels/new-item root merged off? #(do (reset! creating nil) (on-done %))]
      [:div.row [:button {:on-click #(reset! creating nil)} "Cancel"]]]]))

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

(defn- flow-bar
  "Compact flow diagram of the draft: names only, arrows for order, branches for
  concurrent steps, dashed back-arrows for redirects. Click a step to edit it."
  [steps sel off?]
  (let [{:keys [w h nodes edges redirects]} (flow/layout steps)]
    [:aside.flowbar {:aria-label "Pipeline flow"}
     [:button.primary {:disabled (boolean (or off? @adding?))
                       :on-click #(do (reset! editing? false) (reset! adding? true)
                                      (when (not= 2 (get-in @state/app [:draft :step])) (go! 2)))}
      "＋ Add step"]
     [:h4 "Pipeline flow"]
     (if (empty? steps)
       [:div.muted "No steps yet."]
       [:svg.flow {:viewBox (str "0 0 " w " " h) :width "100%" :role "group" :aria-label "Pipeline steps"}
        [:defs [:marker {:id "flow-arrow" :markerWidth 7 :markerHeight 7 :refX 6 :refY 3.5 :orient "auto"}
                [:path {:d "M0,0 L7,3.5 L0,7 z" :fill "var(--arrow)"}]]]
        (for [[k d] (map-indexed vector edges)]
          ^{:key (str "e" k)} [:path.edge {:d d :marker-end "url(#flow-arrow)"}])
        (for [[k d] (map-indexed vector redirects)]
          ^{:key (str "r" k)} [:path.edge.redirect {:d d :marker-end "url(#flow-arrow)"}])
        (for [{:keys [i label text x y] nw :w nh :h} nodes
              :let [sel? (= i sel)]]
          ^{:key i}
          [:g.fnode {:class (when sel? "sel") :role "button" :tab-index 0 :aria-label label
                     :aria-current (when sel? "step")
                     :on-click #(select-step! i)
                     :on-key-down #(when (#{"Enter" " "} (.-key %)) (.preventDefault %) (select-step! i))}
           [:title label]
           [:rect {:x x :y y :width nw :height nh :rx 5}]
           [:text {:x (+ x (/ nw 2)) :y (+ y (/ nh 2)) :text-anchor "middle" :dominant-baseline "central"} text]])])]))

(defn- body [view]
  (let [{:keys [step new?] :as d} (:draft @state/app)
        nm (name-str d)
        off? (= :running (:state (:lock view)))
        first-step (if new? 1 2)
        next-ok? (or (not= 1 step) (nil? (name-problem @state/app d)))]
    [:div.split.editing
     [flow-bar (get-in d [:value :steps]) (sel-index d) off?]
     [:section.workspace
     [create-modal (:merged view) off?]
     [:div.row
      [:button {:disabled (boolean (:saving? d)) :on-click to-list!} "Back to list"] " "
      [:b (if (str/blank? nm) "New pipeline" nm)] " " [status d]]
     [:div.row.steps
      (for [s (range first-step 5)]
        ^{:key s} [:span {:class (when (not= s step) "muted")}
                   (str s ". " (step-names s)) (when (< s 4) " → ")])]
     (case step
       1 [name-step d off?]
       2 [steps-step view (get-in d [:value :steps]) d off?]
       3 [canvas-step d off?]
       4 [review-step view d off?])
     (when (< step 4)
       [:div.row
        [:button {:disabled (= step first-step) :on-click #(go! (dec step))} "Back"] " "
        [:button {:disabled (not next-ok?) :on-click #(go! (inc step))} "Next"] " "
        [:button {:disabled (boolean (or off? (:saving? d))) :on-click cancel!} "Cancel"]])]]))

(defn wizard
  "Flushes the autosave when the page is hidden and on unmount."
  [_]
  (let [on-hide #(when (= "hidden" (.-visibilityState js/document)) (flush!))
        on-key #(when (= "Escape" (.-key %)) (if @creating (reset! creating nil) (reset! editing? false)))]
    (r/create-class
     {:component-did-mount #(do (.addEventListener js/document "visibilitychange" on-hide)
                                (.addEventListener js/document "keydown" on-key))
      :component-will-unmount #(do (.removeEventListener js/document "visibilitychange" on-hide)
                                   (.removeEventListener js/document "keydown" on-key)
                                   (reset! creating nil)
                                   (flush!))
      :reagent-render (fn [view] [body view])})))
