(ns switchfield.ui.panels
  (:require [clojure.string :as str]
            [reagent.core :as r]
            [selfdidactic.ui.model :as model]
            [switchfield.ui.api :as api]
            [switchfield.ui.state :as state]))

;; One row per form field: :path inside the item, :kind, :req (blank is ignored).
(def fields
  {:agents    [{:path [:harness] :kind :harness :req true}
               {:path [:model] :kind :text :req true}
               {:path [:writes] :kind :lines}
               {:path [:must-change] :kind :bool}
               {:path [:timeout-ms] :kind :num :min 1}
               {:path [:expects] :kind :enum :opts ["" "findings"]}
               {:path [:max-violation-retries] :kind :num :min 0}]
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

(defonce tick (r/atom 0)) ; bumped to remount uncontrolled inputs from the stored value

(defn- edit!
  "Leaf op only when the parsed value differs from the stored one; otherwise
  (no-op, invalid, ignored blank, or rejected apply) reset the input."
  [root nm item {:keys [path kind req min]} raw]
  (let [full (into [root nm] path)
        cur  (get-in item path)
        n    (when (and (= :num kind) (not (str/blank? raw))) (js/Number raw))
        bad? (and n (not (and (integer? n) (>= n (or min 0)))))
        v    (case kind
               :lines (vec (remove str/blank? (map str/trim (str/split-lines raw))))
               :num   n
               (:harness :enum) (when-not (str/blank? raw) (keyword raw))
               (when-not (str/blank? raw) raw))
        same? (if (= :lines kind) (= v (vec cur)) (= v cur))
        reset! #(swap! tick inc)]
    (cond (or bad? same? (and (nil? v) req)) (reset!)
          (nil? v) (-> (state/apply! [{:op :dissoc-in :path full}])
                       (.then #(when (or (nil? %) (:error %)) (reset!))))
          :else (-> (state/apply! [{:op :assoc-in :path full :value v}])
                    (.then #(when (or (nil? %) (:error %)) (reset!)))))))

(defn- field [root nm item off? merged {:keys [path kind opts] :as f}]
  (let [v   (get-in item path)
        k   (str root nm path (pr-str v) @tick)
        txt (fn [type]
              ^{:key k} [:input {:type type :disabled off? :default-value (if (nil? v) "" (str v))
                                 :min (:min f)
                                 :on-blur #(edit! root nm item f (.. % -target -value))}])]
    [:div.row [:label (str/join " " (map name path)) " "
               (case kind
                 :text (txt "text")
                 :num  (txt "number")
                 :bool ^{:key k} [:input {:type "checkbox" :disabled off? :default-checked (boolean v)
                                          :on-change #(state/apply!
                                                       [(if (.. % -target -checked)
                                                          {:op :assoc-in :path (into [root nm] path) :value true}
                                                          {:op :dissoc-in :path (into [root nm] path)})])}]
                 :lines [:span
                         ^{:key k} [:textarea {:disabled off? :rows 3 :default-value (str/join "\n" v)
                                               :on-blur #(edit! root nm item f (.. % -target -value))}]
                         (when (nil? v)
                           [:button {:disabled off?
                                     :on-click #(state/apply! [{:op :assoc-in :path (into [root nm] path) :value []}])}
                            "set to empty []"])]
                 (let [os (if (= :harness kind)
                            (distinct (concat (when (nil? v) [""]) (map name (keys (:harnesses merged))) (some-> v name vector)))
                            opts)]
                   ^{:key k} [:select {:disabled off? :value (some-> v name (or ""))
                                       :on-change #(edit! root nm item f (.. % -target -value))}
                              (for [o os] ^{:key o} [:option {:value o} (cond (and (= "" o) (= :harness kind)) "—" (= "" o) "none" :else o)])]))]]))

(defn- confirm-post! [msg path body]
  (state/confirm! msg #(state/post-view! path body)))

(defn buttons
  "Remove branch override, or Delete and (repo-wide only) Create branch override."
  [root nm layers off?]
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
                  :on-click #(state/confirm! (str "Delete " nm "?")
                                                (fn [] (swap! selected dissoc root)
                                                  (state/apply! [{:op :dissoc-in :path [root nm]}])))}
         "Delete"]
        (when (= :repo-only layers)
          [:button {:disabled off? :on-click #(state/post-view! "/api/override" {:op :create :item item})}
           "Create branch override"])])]))

(defn new-item
  "Name input and New button: adds root/name with a default value and selects it."
  [root merged off?]
  (let [name* (r/atom "")]
    (fn [root merged off?]
      (let [s  (str/trim @name*)
            nm (keyword s)
            ok? (model/valid-item-name? s)
            bad (or (not ok?) (contains? (get merged root) nm))]
        [:div.row
         [:input {:placeholder "name" :disabled off? :value @name* :on-change #(reset! name* (.. % -target -value))}]
         [:button {:disabled (or off? bad)
                   :on-click #(do (state/apply! [{:op :assoc-in :path [root nm] :value (default root nm merged)}])
                                  (swap! selected assoc root nm)
                                  (reset! name* ""))}
          "New"]
         (when (and (not (str/blank? s)) (not ok?)) [:span.problem " letters, digits, _ and - only"])
         (when (and ok? bad) [:span.problem " already exists"])]))))

(defn- item-text
  "Textarea over the item's Markdown file (a prompt's path, a skill's SKILL.md):
  loaded on mount (the parent keys it by name and path), written by Save."
  [root nm off?]
  (let [st (r/atom {:loading? true})
        err #(swap! st assoc :loading? false :saving? false :error (str (or (:error (:body (ex-data %))) (ex-message %) %)))]
    (-> (api/get! (str "/api/file?path=" (name root) "/" (js/encodeURIComponent (name nm))))
        (.then #(swap! st merge {:loading? false :error (:error %)} (select-keys % [:path :text :exists?])
                       {:draft (:text %)}))
        (.catch err))
    (fn [root nm off?]
      (let [{:keys [loading? saving? text draft path exists? error]} @st
            dirty? (not= text draft)]
        [:div
         [:div.row [:label (str (if (= :skills root) "SKILL.md" "prompt text") " ") [:span.muted (when path (str path (when-not exists? " (new file)")))]]]
         (if loading?
           [:div.muted "loading…"]
           [:div
            [:textarea {:disabled (or off? (nil? path)) :rows 14 :style {:width "100%"} :value (or draft "")
                        :on-change #(swap! st assoc :draft (.. % -target -value))}]
            [:div.row
             [:button {:disabled (or off? saving? (not dirty?))
                       :on-click (fn []
                                   (swap! st assoc :saving? true :error nil)
                                   (-> (state/post! "/api/file" {:kind root :name nm :text draft})
                                       (.then #(if (:error %)
                                                 (swap! st assoc :saving? false :error (str (:error %)))
                                                 (swap! st merge {:saving? false :text draft :exists? true})))
                                       (.catch err)))}
              "Save text"]
             (when dirty? [:span.muted " unsaved changes"])
             (when error [:span.problem (str " " error)])]])]))))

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
        (when (#{:prompts :skills} root)
          ^{:key (str root nm (:path item))} [item-text root nm off?])
        [buttons root nm (model/item-layers owner fragments) off?]
        (for [[i p] (map-indexed vector (filter #(and (= root (:root %)) (= nm (first (:path %)))) problems))]
          ^{:key i} [:div.problem (pr-str p)])])]))
