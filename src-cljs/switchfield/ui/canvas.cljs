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

(defn- set-redirect! [p i agent max]
  (let [path (conj (steps-path p) i :redirect)]
    (state/apply! [(if (str/blank? agent)
                     {:op :dissoc-in :path path}
                     {:op :assoc-in :path path
                      :value (cond-> {:agent (keyword agent)} max (assoc :max max))})])))

(defn- redirect-controls [p steps i off?]
  (let [cur    (get-in steps [i :redirect])
        agents (distinct (map :agent (take i steps)))
        max-n  (:max cur)]
    [:div.row
     [:label "Redirect to "
      [:select {:disabled off? :value (some-> (:agent cur) name)
                :on-change #(set-redirect! p i (.. % -target -value) max-n)}
       [:option {:value ""} "none"]
       (for [a agents] ^{:key a} [:option {:value (name a)} (name a)])]]
     (when cur
       [:label " max "
        ^{:key (str i "-" max-n)}
        [:input {:type "number" :min 1 :disabled off? :default-value max-n :style {:width "4em"}
                 :on-blur #(let [v (.. % -target -value)
                                 n (when-not (str/blank? v) (js/parseInt v 10))]
                             (when (not= n max-n) (set-redirect! p i (name (:agent cur)) n)))}]])]))

(defn- node [p steps i problems back off?]
  (let [{:keys [agent prompt concurrent]} (nth steps i)]
    [:div.node {:draggable (not off?)
                :class (when (seq problems) "bad")
                :on-drag-start #(reset! dragging i)
                :on-drag-over #(.preventDefault %)
                :on-drop #(do (.preventDefault %) (move! p @dragging i) (reset! dragging nil))}
     [:div.title [:b (str "#" i " ")] (pr-str agent) " " [:span.muted (pr-str prompt)]
      (when back [:span.back (str " ↩ back to #" back)])]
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

(defn canvas [view p]
  (let [steps   (get-in view [:merged :pipelines p :steps])
        by-node (model/problems->nodes (:problems view) (:pipeline-problems view) p)
        back    (into {} (map (juxt :from :to)) (model/redirect-edges steps))
        off?    (= :running (:state (:lock view)))]
    [:div.canvas
     (when-let [hp (seq (:header by-node))]
       [:div.header-problems
        (for [[k pr] (map-indexed vector hp)] ^{:key k} [:div.problem (pr-str pr)])])
     (for [{:keys [group members concurrent?]} (model/steps->layout steps)]
       ^{:key group}
       [:div.group {:class (when concurrent? "concurrent")}
        (when concurrent? [:div.muted "concurrent"])
        [:div.members
         (for [{:keys [index]} members]
           ^{:key index} [node p steps index (get by-node index) (back index) off?])]])]))
