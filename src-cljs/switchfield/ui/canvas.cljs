(ns switchfield.ui.canvas
  (:require [clojure.string :as str]
            [reagent.core :as r]
            [selfdidactic.ui.model :as model]
            [switchfield.ui.dropdown :as dropdown]
            [switchfield.ui.run :as run]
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
     [:div.field-label "Redirect to "
      [dropdown/select {:aria-label "Redirect to" :value (or (some-> (:agent cur) name) "")
                        :on-change #(redirect i %)
                        :options (into [{:value "" :label "none"}]
                                       (map (fn [a] {:value (name a) :label (name a)})) agents)}]]
     (when cur
       [:label " max "
        ^{:key (str i "-" max-n)}
        [:input {:type "number" :min 1 :default-value max-n :style {:width "4em"}
                 :on-blur #(let [v (.. % -target -value)
                                 n (when-not (str/blank? v) (js/parseInt v 10))]
                             (when (not= n max-n) (set-max i n)))}]])]))

(def ^:private status-icon
  {:pending "○" :ok "✓" :violations "⚠" :failed "✗" :redirected "↩"})

(defonce ^:private open-why (r/atom #{})) ; indexes of the steps whose violations are explained

(defn- run-badge [i {:keys [status attempts redirects violations log]}]
  (let [n (count violations) open? (contains? @open-why i)]
    [:<>
     [:div.run {:class (name status)}
      (if (= :running status) [run/lights] [:span {:aria-hidden true} (status-icon status)])
      " " (name status)
      [:span.muted (str " · attempts " attempts " · redirects " redirects " · ")]
      (if (pos? n)
        [:button.linkish {:aria-expanded open? :title "Why were these flagged?"
                          :on-click #(swap! open-why (if open? disj conj) i)}
         (str "violations " n)]
        [:span.muted "violations 0"])
      (when log [:span " " [:button {:on-click #(state/show-log! log)} "log"]])]
     (when (and open? (pos? n))
       [:ul.why
        (for [[k v] (map-indexed vector violations)] ^{:key k} [:li (model/violation-text v)])])]))

(defn- node [{:keys [editable? ops]} steps i problems back rs]
  (let [step (nth steps i)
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
      [:b (str "#" i " ")] (step-label step)
      (when back [:span.back (str " ↩ back to #" back)])]
     (when rs [run-badge i rs])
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

(defn arrowed
  "A container of the children that draws the redirect arrows of steps between
  the elements it holds with data-i = step index."
  [_steps _attrs & _]
  (let [el (atom nil) paths (r/atom []) resize (atom nil)
        update! (fn [this]
                  (when-let [e @el]
                    (let [edges (model/redirect-edges (second (r/argv this)))]
                      (when (every? #(.querySelector e (str "[data-i='" % "']")) (mapcat (juxt :from :to) edges))
                        (let [m (measure e edges)] (when (not= m @paths) (reset! paths m)))))))]
    (r/create-class
     {:component-did-mount
      (fn [this] (reset! resize #(update! this))
        (.addEventListener js/window "resize" @resize) (update! this))
      :component-did-update update!
      :component-will-unmount #(.removeEventListener js/window "resize" @resize)
      :reagent-render
      (fn [_steps attrs & children]
        (into [:div.canvas (assoc attrs :ref #(reset! el %)) [arrows @paths]] children))})))

(defn canvas
  "One map: :steps :problems :pipeline-problems :pipeline :run-steps :editable? :ops
  (:ops = {:move (fn [from to]) :concurrent (fn [i on?]) :redirect (fn [i agent]) :max (fn [i n])}).
  Without :editable? the step controls are not rendered."
  [{:keys [steps problems pipeline-problems pipeline run-steps] :as props}]
  (let [by-node (model/problems->nodes problems pipeline-problems pipeline)
        back    (into {} (map (juxt :from :to)) (model/redirect-edges steps))]
    [arrowed steps {}
           (when-let [hp (seq (:header by-node))]
             [:div.header-problems
              (for [[k pr] (map-indexed vector hp)] ^{:key k} [:div.problem (pr-str pr)])])
           (for [{:keys [group members concurrent?]} (model/steps->layout steps)]
             ^{:key group}
             [:div.group {:class (when concurrent? "concurrent")}
              (when concurrent? [:div.muted "concurrent"])
              [:div.members
               (for [{:keys [index]} members]
                 ^{:key index} [node props steps index (get by-node index) (back index) (get run-steps index)])]])]))
