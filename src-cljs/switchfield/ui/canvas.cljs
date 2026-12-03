(ns switchfield.ui.canvas
  (:require [clojure.string :as str]
            [reagent.core :as r]
            [selfdidactic.ui.model :as model]
            [switchfield.ui.state :as state]))

(defonce dragging (r/atom nil))

(defn- step-label [{:keys [agent command]}]
  (if agent
    (pr-str agent)
    (str "command " (first (or (:argv command) (:args command))))))

(defn- redirect-controls [{:keys [redirect] set-max :max} steps i]
  (let [cur    (get-in steps [i :redirect])
        agents (distinct (keep :agent (take i steps)))
        max-n  (:max cur)]
    [:div.row
     [:label "Redirect to "
      [:select {:value (some-> (:agent cur) name)
                :on-change #(redirect i (.. % -target -value))}
       [:option {:value ""} "none"]
       (for [a agents] ^{:key a} [:option {:value (name a)} (name a)])]]
     (when cur
       [:label " max "
        ^{:key (str i "-" max-n)}
        [:input {:type "number" :min 1 :default-value max-n :style {:width "4em"}
                 :on-blur #(let [v (.. % -target -value)
                                 n (when-not (str/blank? v) (js/parseInt v 10))]
                             (when (not= n max-n) (set-max i n)))}]])]))

(def ^:private status-icon
  {:pending "○" :ok "✓" :violations "⚠" :failed "✗" :redirected "↩"})

(defn- run-badge [{:keys [status attempts redirects violations log]}]
  [:div.run {:class (name status)}
   [:span {:aria-hidden true} (status-icon status)] " " (name status)
   [:span.muted (str " · attempts " attempts " · redirects " redirects " · violations " (count violations))]
   (when log [:span " " [:button {:on-click #(state/show-log! log)} "log"]])])

(def ^:private starter-harness
  {:op :assoc-in :path [:harnesses :opencode] :value {:command "opencode" :model {:parameter "-m"}}})

(defn- header-problem
  "A pipeline-header problem; a missing :agents/:harnesses root gets a button that adds a starter one."
  [{:keys [problem root] :as pr}]
  (let [{:keys [merged lock]} (:view @state/app)
        hs  (keys (:harnesses merged))
        ops (when (= :missing-root problem)
              (case root
                :harnesses [starter-harness]
                :agents (cond-> []
                          (empty? hs) (conj starter-harness)
                          true (conj {:op :assoc-in :path [:agents :default]
                                      :value {:harness (or (first hs) :opencode) :model "provider/model"}}))
                nil))]
    (if ops
      [:div.problem (str "The timetable has no " (name root) " yet; every timetable needs at least one. ")
       [:button {:disabled (= :running (:state lock)) :on-click #(state/apply! ops)}
        (str "Add a starter " (if (= :agents root) "agent" "harness"))]
       [:span.muted " (edit it in the " (if (= :agents root) "Agents" "Harnesses") " tab)"]]
      [:div.problem (pr-str pr)])))

(defn- node [{:keys [editable? ops]} steps i problems back rs]
  (let [{:keys [prompt] :as step} (nth steps i)
        {:keys [move concurrent]} ops
        conc? (boolean (:concurrent step))
        move! (fn [from to] (when (and from (not= from to)) (move from to)))]
    ;; Only the handle is draggable: a draggable node breaks its inputs in Firefox.
    [:div.node {:data-i i
                :class (when (seq problems) "bad")
                :on-drag-over #(.preventDefault %)
                :on-drop #(do (.preventDefault %) (when editable? (move! @dragging i)) (reset! dragging nil))}
     [:div.title
      (when editable?
        [:span.handle {:draggable true :title "Drag to reorder" :aria-hidden true
                       :on-drag-start #(do (.setData (.-dataTransfer %) "text/plain" (str i)) (reset! dragging i))
                       :on-drag-end #(reset! dragging nil)} "⠿ "])
      [:b (str "#" i " ")] (step-label step) " " (when prompt [:span.muted (pr-str prompt)])
      (when back [:span.back (str " ↩ back to #" back)])]
     (when rs [run-badge rs])
     (for [[k pr] (map-indexed vector problems)]
       ^{:key k} [:div.problem (pr-str (dissoc pr :root))])
     (when editable?
       [:<>
        [:div.row
         [:button {:disabled (zero? i) :aria-label (str "Move step " i " up")
                   :on-click #(move! i (dec i))} "↑"]
         [:button {:disabled (= i (dec (count steps))) :aria-label (str "Move step " i " down")
                   :on-click #(move! i (inc i))} "↓"]
         [:label [:input {:type "checkbox" :checked conc?
                          :on-change #(concurrent i (.. % -target -checked))}]
          " concurrent"]]
        [redirect-controls ops steps i]])]))

(defn- measure
  "Back-arrow paths from node DOM rects, relative to the container."
  [el edges]
  (let [c  (.getBoundingClientRect el)
        r  (fn [i] (.getBoundingClientRect (.querySelector el (str "[data-i='" i "']"))))
        cy (fn [b] (- (+ (.-top b) (/ (.-height b) 2)) (.-top c)))
        w  (.-width c)]
    (vec (map-indexed
          (fn [k {:keys [from to]}]
            (let [a (r from) b (r to) gx (- w 10 (* 9 k))]
              (str "M" (- (.-right a) (.-left c)) "," (cy a) " H" gx " V" (cy b)
                   " H" (- (.-right b) (.-left c) 2))))
          edges))))

(defn- arrows [paths]
  [:svg.arrows {:aria-hidden true}
   [:defs [:marker {:id "arrowhead" :markerWidth 8 :markerHeight 8 :refX 7 :refY 4 :orient "auto"}
           [:path {:d "M0,0 L8,4 L0,8 z" :fill "var(--arrow)"}]]]
   (for [[k d] (map-indexed vector paths)]
     ^{:key k} [:path {:d d :fill "none" :stroke "var(--arrow)" :stroke-width 1.5
                       :marker-end "url(#arrowhead)"}])])

(defn canvas
  "One map: :steps :problems :pipeline-problems :pipeline :run-steps :editable? :ops
  (:ops = {:move (fn [from to]) :concurrent (fn [i on?]) :redirect (fn [i agent]) :max (fn [i n])}).
  Without :editable? the step controls are not rendered."
  [_]
  (let [el (atom nil) paths (r/atom []) resize (atom nil)
        update! (fn [this]
                  (when-let [e @el]
                    (let [edges (model/redirect-edges (:steps (second (r/argv this))))]
                      (when (every? #(.querySelector e (str "[data-i='" % "']")) (mapcat (juxt :from :to) edges))
                        (let [m (measure e edges)] (when (not= m @paths) (reset! paths m)))))))]
    (r/create-class
     {:component-did-mount
      (fn [this] (reset! resize #(update! this))
        (.addEventListener js/window "resize" @resize) (update! this))
      :component-did-update update!
      :component-will-unmount #(.removeEventListener js/window "resize" @resize)
      :reagent-render
      (fn [{:keys [steps problems pipeline-problems pipeline run-steps] :as props}]
        (let [by-node (model/problems->nodes problems pipeline-problems pipeline)
              back    (into {} (map (juxt :from :to)) (model/redirect-edges steps))]
          [:div.canvas {:ref #(reset! el %)}
           [arrows @paths]
           (when-let [hp (seq (:header by-node))]
             [:div.header-problems
              (for [[k pr] (map-indexed vector hp)] ^{:key k} [header-problem pr])])
           (for [{:keys [group members concurrent?]} (model/steps->layout steps)]
             ^{:key group}
             [:div.group {:class (when concurrent? "concurrent")}
              (when concurrent? [:div.muted "concurrent"])
              [:div.members
               (for [{:keys [index]} members]
                 ^{:key index} [node props steps index (get by-node index) (back index) (get run-steps index)])]])]))})))
