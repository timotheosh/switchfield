(ns switchfield.ui.canvas
  (:require [clojure.string :as str]
            [reagent.core :as r]
            [selfdidactic.ui.model :as model]
            [switchfield.ui.state :as state]))

(defonce dragging (r/atom nil))

(defn- steps-path [p] [:pipelines p :steps])

(defn- move! [p from to]
  (when (and from (not= from to))
    (state/apply! [{:op :move :path (steps-path p) :from from :to to}])))

(defn- toggle-concurrent! [p i on?]
  (state/apply! [(if on?
                   {:op :assoc-in :path (conj (steps-path p) i :concurrent) :value true}
                   {:op :dissoc-in :path (conj (steps-path p) i :concurrent)})]))

(defn- set-redirect!
  "Leaf ops only, so other :redirect keys (e.g. :verdict) are never rewritten."
  [p i cur agent max]
  (let [path (conj (steps-path p) i :redirect)]
    (state/apply!
     [(cond (str/blank? agent) {:op :dissoc-in :path path}
            (nil? cur)         {:op :assoc-in :path path :value {:agent (keyword agent)}}
            :else              {:op :assoc-in :path (conj path :agent) :value (keyword agent)})])))

(defn- set-max! [p i max]
  (let [path (conj (steps-path p) i :redirect :max)]
    (state/apply! [(if max
                     {:op :assoc-in :path path :value max}
                     {:op :dissoc-in :path path})])))

(defn- step-label [{:keys [agent command]}]
  (if agent
    (pr-str agent)
    (str "command " (first (or (:argv command) (:args command))))))

(defn- redirect-controls [p steps i off?]
  (let [cur    (get-in steps [i :redirect])
        agents (distinct (keep :agent (take i steps)))
        max-n  (:max cur)]
    [:div.row
     [:label "Redirect to "
      [:select {:disabled off? :value (some-> (:agent cur) name)
                :on-change #(set-redirect! p i cur (.. % -target -value) max-n)}
       [:option {:value ""} "none"]
       (for [a agents] ^{:key a} [:option {:value (name a)} (name a)])]]
     (when cur
       [:label " max "
        ^{:key (str i "-" max-n)}
        [:input {:type "number" :min 1 :disabled off? :default-value max-n :style {:width "4em"}
                 :on-blur #(let [v (.. % -target -value)
                                 n (when-not (str/blank? v) (js/parseInt v 10))]
                             (when (not= n max-n) (set-max! p i n)))}]])]))

(def ^:private status-icon
  {:pending "○" :ok "✓" :violations "⚠" :failed "✗" :redirected "↩"})

(defn- run-badge [{:keys [status attempts redirects violations log]}]
  [:div.run {:class (name status)}
   [:span {:aria-hidden true} (status-icon status)] " " (name status)
   [:span.muted (str " · attempts " attempts " · redirects " redirects " · violations " (count violations))]
   (when log [:span " " [:button {:on-click #(state/show-log! log)} "log"]])])

(defn- node [p steps i problems back off? rs]
  (let [{:keys [prompt concurrent] :as step} (nth steps i)]
    ;; Only the handle is draggable: a draggable node breaks its inputs in Firefox.
    [:div.node {:data-i i
                :class (when (seq problems) "bad")
                :on-drag-over #(.preventDefault %)
                :on-drop #(do (.preventDefault %) (when-not off? (move! p @dragging i)) (reset! dragging nil))}
     [:div.title
      [:span.handle {:draggable (not off?) :title "Drag to reorder" :aria-hidden true
                     :on-drag-start #(do (.setData (.-dataTransfer %) "text/plain" (str i)) (reset! dragging i))
                     :on-drag-end #(reset! dragging nil)} "⠿ "]
      [:b (str "#" i " ")] (step-label step) " " (when prompt [:span.muted (pr-str prompt)])
      (when back [:span.back (str " ↩ back to #" back)])]
     (when rs [run-badge rs])
     (for [[k pr] (map-indexed vector problems)]
       ^{:key k} [:div.problem (pr-str (dissoc pr :root))])
     [:div.row
      [:button {:disabled (or off? (zero? i)) :aria-label (str "Move step " i " up")
                :on-click #(move! p i (dec i))} "↑"]
      [:button {:disabled (or off? (= i (dec (count steps)))) :aria-label (str "Move step " i " down")
                :on-click #(move! p i (inc i))} "↓"]
      [:label [:input {:type "checkbox" :disabled off? :checked (boolean concurrent)
                       :on-change #(toggle-concurrent! p i (.. % -target -checked))}]
       " concurrent"]]
     [redirect-controls p steps i off?]]))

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

(defn canvas [view p run-steps]
  (let [el (atom nil) paths (r/atom []) resize (atom nil)
        update! (fn [this]
                  (when-let [e @el]
                    (let [[_ view p] (r/argv this)
          edges (model/redirect-edges (get-in view [:merged :pipelines p :steps]))]
                      (when (every? #(.querySelector e (str "[data-i='" % "']")) (mapcat (juxt :from :to) edges))
                        (let [m (measure e edges)] (when (not= m @paths) (reset! paths m)))))))]
    (r/create-class
     {:component-did-mount
      (fn [this] (reset! resize #(update! this))
        (.addEventListener js/window "resize" @resize) (update! this))
      :component-did-update update!
      :component-will-unmount #(.removeEventListener js/window "resize" @resize)
      :reagent-render
      (fn [view p run-steps]
        (let [steps   (get-in view [:merged :pipelines p :steps])
              by-node (model/problems->nodes (:problems view) (:pipeline-problems view) p)
              back    (into {} (map (juxt :from :to)) (model/redirect-edges steps))
              off?    (= :running (:state (:lock view)))]
          [:div.canvas {:ref #(reset! el %)}
           [arrows @paths]
           (when-let [hp (seq (:header by-node))]
             [:div.header-problems
              (for [[k pr] (map-indexed vector hp)] ^{:key k} [:div.problem (pr-str pr)])])
           (for [{:keys [group members concurrent?]} (model/steps->layout steps)]
             ^{:key group}
             [:div.group {:class (when concurrent? "concurrent")}
              (when concurrent? [:div.muted "concurrent"])
              [:div.members
               (for [{:keys [index]} members]
                 ^{:key index} [node p steps index (get by-node index) (back index) off? (get run-steps index)])]])]))})))
