(ns switchfield.ui.panels
  (:require [clojure.string :as str]
            [reagent.core :as r]
            [selfdidactic.ui.model :as model]
            [switchfield.ui.state :as state]))

;; One row per form field: :path inside the item, :kind, :req (blank is ignored).
(def fields
  {:agents    [{:path [:harness] :kind :harness :req true}
               {:path [:model] :kind :text :req true}
               {:path [:writes] :kind :lines}
               {:path [:must-change] :kind :bool}
               {:path [:timeout-ms] :kind :num}
               {:path [:expects] :kind :enum :opts ["" "findings"]}
               {:path [:max-violation-retries] :kind :num}]
   :harnesses [{:path [:command] :kind :text :req true}
               {:path [:model :parameter] :kind :text}
               {:path [:extra-params] :kind :lines}]
   :prompts   [{:path [:path] :kind :text :req true}]
   :skills    [{:path [:path] :kind :text :req true}]})

(defn- default [root nm merged]
  (case root
    :agents {:harness (or (first (keys (:harnesses merged))) :opencode) :model "provider/model"}
    :harnesses {:command (name nm)}
    :prompts {:path (str "prompts/" (name nm) ".md")}
    :skills {:path (str "skills/" (name nm))}))

(defonce selected (r/atom {}))

(defn- edit! [root nm {:keys [path kind req]} raw]
  (let [full (into [root nm] path)
        v    (case kind
               :lines (vec (remove str/blank? (map str/trim (str/split-lines raw))))
               :num   (when-not (str/blank? raw) (js/parseInt raw 10))
               (:harness :enum) (when-not (str/blank? raw) (keyword raw))
               raw)
        clear? (if (= :lines kind) false (or (nil? v) (and (string? v) (str/blank? v))))]
    (cond (and clear? req) nil
          clear? (state/apply! [{:op :dissoc-in :path full}])
          :else  (state/apply! [{:op :assoc-in :path full :value v}]))))

(defn- field [root nm item off? merged {:keys [path kind opts] :as f}]
  (let [v   (get-in item path)
        k   (str root nm path (pr-str v))
        txt (fn [type]
              ^{:key k} [:input {:type type :disabled off? :default-value (if (nil? v) "" (str v))
                                 :on-blur #(edit! root nm f (.. % -target -value))}])]
    [:div.row [:label (str/join " " (map name path)) " "
               (case kind
                 :text (txt "text")
                 :num  (txt "number")
                 :bool ^{:key k} [:input {:type "checkbox" :disabled off? :default-checked (boolean v)
                                          :on-change #(state/apply!
                                                       [(if (.. % -target -checked)
                                                          {:op :assoc-in :path (into [root nm] path) :value true}
                                                          {:op :dissoc-in :path (into [root nm] path)})])}]
                 :lines ^{:key k} [:textarea {:disabled off? :rows 3 :default-value (str/join "\n" v)
                                              :on-blur #(edit! root nm f (.. % -target -value))}]
                 (let [os (if (= :harness kind)
                            (distinct (concat (map name (keys (:harnesses merged))) (some-> v name vector)))
                            opts)]
                   ^{:key k} [:select {:disabled off? :value (some-> v name (or ""))
                                       :on-change #(edit! root nm f (.. % -target -value))}
                              (for [o os] ^{:key o} [:option {:value o} (if (= "" o) "none" o)])]))]]))

(defn- confirm-post! [msg path body]
  (when (js/confirm msg) (state/post-view! path body)))

(defn- buttons [root nm layers off?]
  (let [item [root nm]]
    [:div.row
     (case layers
       :both [:span [:button {:disabled off?
                              :on-click #(confirm-post! (str "Remove branch override of " nm "?")
                                                        "/api/override" {:op :remove :item item})}
                     "Remove branch override"]
              [:span.muted " the repo-wide definition will show again"]]
       [:span
        [:button {:disabled off?
                  :on-click #(when (js/confirm (str "Delete " nm "?"))
                               (swap! selected dissoc root)
                               (state/apply! [{:op :dissoc-in :path [root nm]}]))}
         "Delete"]
        (when (= :repo-only layers)
          [:button {:disabled off? :on-click #(state/post-view! "/api/override" {:op :create :item item})}
           "Create branch override"])])]))

(defn- new-item [root merged off?]
  (let [name* (r/atom "")]
    (fn [root merged off?]
      (let [s  (str/trim @name*)
            nm (keyword s)
            bad (or (str/blank? s) (re-find #"\s" s) (contains? (get merged root) nm))]
        [:div.row
         [:input {:placeholder "name" :disabled off? :value @name* :on-change #(reset! name* (.. % -target -value))}]
         [:button {:disabled (or off? bad)
                   :on-click #(do (state/apply! [{:op :assoc-in :path [root nm] :value (default root nm merged)}])
                                  (swap! selected assoc root nm)
                                  (reset! name* ""))}
          "New"]]))))

(defn panel [view root]
  (let [{:keys [merged owners fragments problems lock]} view
        off?   (= :running (:state lock))
        dir-of (into {} (map (juxt :file :dir)) fragments)
        names  (sort (keys (get merged root)))
        nm     (let [s (get @selected root)] (if (contains? (get merged root) s) s (first names)))
        item   (get-in merged [root nm])
        owner  (get owners [root nm])]
    [:div
     [:div.row
      (for [n names]
        ^{:key n} [:button {:disabled (= n nm) :on-click #(swap! selected assoc root n)}
                   (name n) " " [:span.badge (name (or (dir-of (:winner (get owners [root n]))) :repo))]])]
     [new-item root merged off?]
     (when nm
       [:div.node
        [:h3 (name nm) " " [:span.badge (some-> (dir-of (:winner owner)) name)]]
        (for [f (fields root)] ^{:key (:path f)} [field root nm item off? merged f])
        (when (= :prompts root) [:div.muted "Prompt file editing is not supported here."])
        [buttons root nm (model/item-layers owner fragments) off?]
        (for [[i p] (map-indexed vector (filter #(and (= root (:root %)) (= nm (first (:path %)))) problems))]
          ^{:key i} [:div.problem (pr-str p)])])]))
