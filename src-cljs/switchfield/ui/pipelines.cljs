(ns switchfield.ui.pipelines
  (:require [selfdidactic.ui.model :as model]
            [switchfield.ui.canvas :as canvas]
            [switchfield.ui.panels :as panels]
            [switchfield.ui.run :as run]
            [switchfield.ui.state :as state]
            [switchfield.ui.wizard :as wizard]))

(defn- back-to-list! []
  (swap! state/app assoc :pipeline nil :mode nil :draft nil))

(defn- discard! [nm]
  (state/confirm! (str "Discard the draft of " (name nm) "?")
                  #(-> (state/post! "/api/draft/discard" {:name nm})
                       (.then (fn [_] (state/load!)))
                       (.catch state/fail!))))

(defn- resume! [{:keys [drafts]} nm]
  (let [{:keys [value original original-name]} (get drafts nm)]
    (wizard/open! {:name nm :saved-name nm :new? (and (nil? original) (nil? original-name))
                   :original-name (or original-name (when (some? original) nm))
                   :value value :original original :saved-at (get-in drafts [nm :saved-at])})))

(defn- new! []
  (wizard/open! {:name nil :new? true :value {:steps []} :original nil}))

(defn- draft-buttons [view nm off?]
  (let [d (get-in view [:drafts nm])]
    [:span
     [:button {:disabled (boolean (or off? (:error d))) :on-click #(resume! view nm)} "Resume draft"]
     [:button {:disabled (boolean off?) :on-click #(discard! nm)} "Discard draft"]
     (when-let [e (:error d)] [:div.problem (str "Draft unreadable: " e)])]))

(defn- layer-badge [{:keys [owners fragments]} nm]
  (let [dir-of (into {} (map (juxt :file :dir)) fragments)]
    (some-> (dir-of (:winner (get owners [:pipelines nm]))) name)))

(defn- listing [{:keys [merged drafts] :as view} off?]
  (let [names  (sort (keys (:pipelines merged)))
        drafts-only (sort (remove (set names) (keys drafts)))]
    [:div
     (if (and (empty? names) (empty? drafts-only))
       [:div.muted "No pipelines yet."]
       [:ul
        (for [nm names]
          ^{:key nm}
          [:li
           [:button {:on-click #(do (wizard/flush!) (swap! state/app assoc :pipeline nm :mode :view))} (name nm)]
           " " [:span.badge (layer-badge view nm)]
           (when (model/pipeline-draft-name drafts nm) [:span.badge "draft"])])
        (for [nm drafts-only]
          ^{:key nm}
          [:li (str (name nm) (if (get-in drafts [nm :original-name]) " (renamed, draft) " " (new, draft) "))
           [draft-buttons view nm off?]])])
     [:button {:disabled off? :on-click new!} "New pipeline"]]))

(defn- pipeline-view [{:keys [merged owners fragments problems pipeline-problems drafts] :as view} run-rec p off? busy? live!]
  [:div
   [:div.row.pipebar
    [:button {:on-click back-to-list!} "Back to list"] " "
    [:b (name p)] " " [:span.badge (layer-badge view p)] " "
    (if-let [draft-name (model/pipeline-draft-name drafts p)]
      [draft-buttons view draft-name busy?]
      [:button {:disabled busy?
                :on-click #(let [v (get-in merged [:pipelines p])]
                             (wizard/open! {:name p :new? false :value v :original (:steps v)}))}
       "Edit pipeline"])
    [panels/buttons :pipelines p (model/item-layers (get owners [:pipelines p]) fragments) off?]]
   [run/run-box view run-rec p [:button {:on-click live!} "Live view"]]
   [canvas/canvas {:steps (get-in merged [:pipelines p :steps]) :problems problems
                   :pipeline-problems pipeline-problems :pipeline p
                   :run-steps (run/overlay view run-rec p)}]
   [run/log-pane]])

(defn tab
  "The Pipelines tab: list, read-only view of the selected pipeline, or the wizard."
  [view live!]
  (let [{:keys [pipeline mode] run-rec :run} @state/app
        off? (= :running (:state (:lock view)))
        ;; while the list reloads after leaving the wizard its :drafts may be stale
        busy? (boolean (or off? (:loading? @state/app)))]
    (cond
      (= :wizard mode)
      [wizard/wizard view]

      (and pipeline (= :view mode) (contains? (get-in view [:merged :pipelines]) pipeline))
      [pipeline-view view run-rec pipeline off? busy? live!]

      :else [:<>
             (when (:pipeline (run/run-data view run-rec))
               [:button {:on-click live!} "Live view"])
             [listing view busy?]])))
