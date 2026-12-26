(ns switchfield.ui.panels
  (:require [clojure.string :as str]
            [reagent.core :as r]
            [selfdidactic.ui.model :as model]
            [switchfield.ui.api :as api]
            [switchfield.ui.dropdown :as dropdown]
            [switchfield.ui.state :as state]))

;; One row per form field: :path inside the item, :kind, :req (blank is ignored).
(def fields
  {:agents    [{:path [:harness] :kind :harness :req true}
               {:path [:model] :kind :text :req true}
               {:path [:description] :kind :text}
               {:path [:prompt] :kind :prompt :req true}
               {:path [:skills] :kind :skills}
               {:path [:writes] :kind :lines}
               {:path [:must-change] :kind :bool}
               {:path [:timeout-ms] :kind :num :min 1}
               {:path [:expects] :kind :enum :opts ["" "findings"]}
               {:path [:max-violation-retries] :kind :num :min 0}]
   :harnesses [{:path [:command] :kind :command :req true}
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

(defn- saved-commit
  "A commit! that writes one leaf of root/nm to the timetable (nil value removes it)."
  [root nm]
  (fn [path v]
    (state/apply! [(if (nil? v)
                     {:op :dissoc-in :path (into [root nm] path)}
                     {:op :assoc-in :path (into [root nm] path) :value v})])))

(defn- edit!
  "commit! a leaf only when the parsed value differs from the stored one; otherwise
  (no-op, invalid, ignored blank, or rejected commit) reset the input."
  [commit! item {:keys [path kind req min]} raw]
  (let [cur  (get-in item path)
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
          (nil? v) (-> (commit! path nil)
                       (.then #(when (or (nil? %) (:error %)) (reset!))))
          :else (-> (commit! path v)
                    (.then #(when (or (nil? %) (:error %)) (reset!)))))))

(declare new-item)

(defonce ^:private creating-skill (r/atom nil))

(defn- skills-field
  "The agent's skills: attached ones with x, a select to attach another defined
  skill, and a dialog to create a new skill and attach it."
  [commit! root nm v merged off?]
  (let [put! (fn [nv] (commit! [:skills] (when (seq nv) (vec nv))))
        have (set v)]
    [:span.list
     (for [sk v]
       ^{:key sk} [:span.row [:span.badge (name sk)
                              (when-not (contains? (:skills merged) sk) " (undefined)")]
                   [:button {:type "button" :disabled off? :aria-label (str "Remove skill " (name sk))
                             :on-click #(put! (remove #{sk} v))} "×"]])
     (when (empty? v) [:span.muted "No skills."])
     [dropdown/select
      {:disabled off? :value "" :aria-label "Add skill"
       :on-change (fn [x]
                    (cond (= "+new" x) (reset! creating-skill {:root root :nm nm :v v})
                          (seq x) (put! (conj (vec v) (keyword x)))))
       :options (concat [{:value "" :label "Add a skill…"}]
                        (for [o (sort (keys (:skills merged)))]
                          {:value (name o) :disabled (contains? have o)
                           :label (str (name o) (when (contains? have o) " (added)"))})
                        [{:value "+new" :label "＋ Create new skill…"}])}]
     (when-let [{r :root n :nm cur :v} @creating-skill]
       (when (and (= r root) (= n nm))
         [:div.modal-backdrop {:on-click #(reset! creating-skill nil)}
          [:div.modal {:role "dialog" :aria-modal true :aria-label "New skill" :on-click #(.stopPropagation %)}
           [:h3 "New skill"]
           [:div.muted (str "Saved as a reusable skill and added to " (name nm) ".")]
           [new-item :skills merged off? #(do (reset! creating-skill nil) (put! (conj (vec cur) %)))]
           [:div.row [:button {:on-click #(reset! creating-skill nil)} "Cancel"]]]]))]))

(defonce ^:private creating-prompt (r/atom nil))

(defn- prompt-field
  "The agent's prompt: a select over the defined prompts, or a dialog to create one."
  [commit! root nm v merged off?]
  (let [put! (fn [p] (commit! [:prompt] p))]
    [:span
     [dropdown/select
      {:disabled off? :value (or (some-> v name) "") :aria-label "Prompt"
       :on-change (fn [x]
                    (cond (= "+new" x) (reset! creating-prompt {:root root :nm nm})
                          (seq x) (put! (keyword x))))
       :options (concat (when (nil? v) [{:value "" :label "Select a prompt…"}])
                        (for [o (distinct (concat (sort (keys (:prompts merged))) (some-> v vector)))]
                          {:value (name o) :label (name o)})
                        [{:value "+new" :label "＋ Create new prompt…"}])}]
     (when-let [{r :root n :nm} @creating-prompt]
       (when (and (= r root) (= n nm))
         [:div.modal-backdrop {:on-click #(reset! creating-prompt nil)}
          [:div.modal {:role "dialog" :aria-modal true :aria-label "New prompt" :on-click #(.stopPropagation %)}
           [:h3 "New prompt"]
           [:div.muted "Saved as a reusable prompt and used by this agent."]
           [new-item :prompts merged off? #(do (reset! creating-prompt nil) (put! %))]
           [:div.row [:button {:on-click #(reset! creating-prompt nil)} "Cancel"]]]]))]))

(defn- list-field
  "One input per entry, with + to add another and x to delete one; the last
  entry can't be deleted. A new blank row is kept locally until it has text."
  [_commit! _root _nm _path _v _off?]
  (let [pending? (r/atom false)]
    (fn [commit! root nm path v off?]
      (let [vs   (vec v)
            rows (cond-> vs (or @pending? (empty? vs)) (conj ""))
            put! (fn [nv] (-> (commit! path nv)
                              (.then #(do (reset! pending? false) (swap! tick inc)))))]
        [:span.list
         (doall (for [[i e] (map-indexed vector rows)]
           ^{:key (str i e @tick)}
           [:span.row
            [:input {:type "text" :disabled off? :default-value e
                     :on-blur #(let [t (str/trim (.. % -target -value))]
                                 (cond (= t e) nil
                                       (str/blank? t) (swap! tick inc)
                                       :else (put! (assoc vs i t))))}]
            [:button {:type "button" :disabled (or off? (= 1 (count rows))) :title "Delete this entry"
                      :aria-label (str "Delete entry " (inc i))
                      :on-click #(if (< i (count vs))
                                   (put! (into (subvec vs 0 i) (subvec vs (inc i))))
                                   (do (reset! pending? false) (swap! tick inc)))}
             "×"]]))
         [:button {:type "button" :disabled (or off? @pending? (empty? vs)) :on-click #(reset! pending? true)}
          "+ Add"]]))))

(defn- found-note
  "Whether the harness's saved command can be started on this machine."
  [found nm]
  (case (get found nm)
    true  [:span.muted {:role "status"} "✓ found"]
    false [:span.problem {:role "status"} "✗ not found: give a full path or a program on the PATH"]
    nil))

(defn- field [commit! root nm item off? merged {:keys [path kind opts] :as f}]
  (let [v   (get-in item path)
        k   (str root nm path (pr-str v) @tick)
        txt (fn [type]
              ^{:key k} [:input {:type type :disabled off? :default-value (if (nil? v) "" (str v))
                                 :min (:min f)
                                 :on-blur #(edit! commit! item f (.. % -target -value))}])]
    [:div.row [(if (#{:harness :enum :prompt :skills} kind) :div.field-label :label)
               (str/join " " (map name path)) " "
               (case kind
                 :text (txt "text")
                 :command [:<> (txt "text")
                           (when (:desktop? @state/app)
                             [:button {:type "button" :disabled off?
                                       :on-click #(state/choose-command! (fn [p] (edit! commit! item f p)))}
                              "Browse…"])
                           [found-note (get-in @state/app [:view :found]) nm]]
                 :num  (txt "number")
                 :bool ^{:key k} [:input {:type "checkbox" :disabled off? :default-checked (boolean v)
                                          :on-change #(commit! path (when (.. % -target -checked) true))}]
                 :prompt [prompt-field commit! root nm v merged off?]
                 :skills [skills-field commit! root nm v merged off?]
                 :lines ^{:key (str root nm path)} [list-field commit! root nm path v off?]
                 (let [os (if (= :harness kind)
                            (distinct (concat (when (nil? v) [""]) (map name (keys (:harnesses merged))) (some-> v name vector)))
                            opts)]
                   ^{:key k} [dropdown/select
                             {:disabled off? :value (or (some-> v name) "")
                              :aria-label (str/join " " (map name path))
                              :on-change #(edit! commit! item f %)
                              :options (for [o os
                                             :let [missing? (and (= :harness kind)
                                                                 (false? (get (:found (:view @state/app)) (keyword o))))]]
                                         {:value o :disabled missing? :label (cond (and (= "" o) (= :harness kind)) "—"
                                                               (= "" o) "none" missing? (str o " (not found)") :else o)})}]))]]))

(defn- confirm-post! [msg path body]
  (state/confirm! msg #(state/post-view! path body)))

(defn buttons
  "Remove branch override, or Delete and (repo-wide only) Create branch override.
  Delete is disabled while refs (what uses the item) is not empty."
  [root nm layers off? & [refs]]
  (let [item [root nm]]
    [:div.row
     (case layers
       :both [:span [:button {:disabled off?
                              :on-click #(confirm-post! (str "Remove branch override of " nm "?")
                                                        "/api/override" {:op :remove :item item})}
                     "Remove branch override"]
              [:span.muted " the repo-wide definition will show again"]]
       [:span
        (when (= :repo-only layers)
          [:button {:disabled off? :on-click #(state/post-view! "/api/override" {:op :create :item item})}
           "Create branch override"])
        [:button {:class "danger"
                  :disabled (or off? (seq refs))
                  :title (when (seq refs) (str "In use by " (str/join ", " (map name refs))))
                  :on-click #(state/confirm! (str "Delete " nm "?")
                                                (fn [] (swap! selected dissoc root)
                                                  (state/apply! [{:op :dissoc-in :path [root nm]}])))}
         "Delete"]])]))

(declare new-prompt)

(defn- new-resource
  "The full entry form of a new agent or harness. Nothing is saved until Create,
  which writes the name and every field in one go."
  [root merged off? done]
  (let [st (r/atom {:nm "" :item (if (= :agents root)
                                   {:harness (let [found (:found (:view @state/app))]
                                                 (or (some #(when (get found %) %)
                                                           (cons :opencode (keys (:harnesses merged))))
                                                     :opencode))}
                                   {})})]
    (fn [root merged off? done]
      (let [{:keys [nm item error saving?]} @st
            s    (str/trim nm)
            k    (keyword s)
            ok?  (model/valid-item-name? s)
            dup? (contains? (get merged root) k)
            req? (every? #(or (not (:req %)) (not (str/blank? (str (get-in item (:path %)))))) (fields root))
            commit! (fn [path v]
                      (swap! st update :item #(if (nil? v)
                                                (if (= 1 (count path)) (dissoc % (first path)) (update-in % (pop path) dissoc (peek path)))
                                                (assoc-in % path v)))
                      (js/Promise.resolve {}))]
        [:div
         [:div.row
          [:label "name "
           [:input {:placeholder "name" :disabled off? :value nm :auto-focus true
                    :on-change #(swap! st assoc :nm (.. % -target -value))}]]
          (when (and (not (str/blank? s)) (not ok?)) [:span.problem " letters, digits, _ and - only"])
          (when (and ok? dup?) [:span.problem " already exists"])]
         (for [f (fields root)]
           ^{:key (:path f)} [field commit! root :new item off? merged f])
         [:div.row
          [:button.primary
           {:disabled (boolean (or off? saving? (not ok?) dup? (not req?)))
            :on-click (fn []
                        (swap! st assoc :saving? true :error nil)
                        (-> (state/apply! [{:op :assoc-in :path [root k] :value item}])
                            (.then #(if (or (nil? %) (:error %))
                                      (swap! st assoc :saving? false :error "could not create it")
                                      (do (swap! selected assoc root k)
                                          (when done (done k)))))))}
           "Create"]
          (when-not req? [:span.muted " fill in the required fields"])
          (when error [:span.problem (str " " error)])]]))))

(defn new-item
  "Create form: a prompt or skill needs its text up front (never blank); others just a name."
  [root merged off? & [done]]
  (if (#{:prompts :skills} root) [new-prompt root merged off? done] [new-resource root merged off? done]))

(defn item-text
  "Textarea over the item's Markdown file (a prompt's path, a skill's SKILL.md):
  loaded on mount (the parent keys it by name and path), written by Save."
  [root nm off?]
  (let [st (r/atom {:loading? true})
        err #(swap! st assoc :loading? false :saving? false :error (str (or (:error (:body (ex-data %))) (ex-message %) %)))]
    (-> (api/get! (str "/api/file?path=" (name root) "/" (js/encodeURIComponent (name nm))))
        (.then #(swap! st merge {:loading? false :error (:error %)} (select-keys % [:path :text :exists?])
                       (if (= :skills root)
                         (let [{:keys [description extra body]} (model/split-skill (:text %))]
                           {:desc description :extra extra :draft body})
                         {:draft (:text %)})))
        (.catch err))
    (fn [root nm off?]
      (let [{:keys [loading? saving? text draft desc extra path exists? error]} @st
            skill?  (= :skills root)
            folder  (when path (model/skill-folder path))
            full    (if skill?
                      (model/join-skill {:name folder :description desc :extra extra :body draft})
                      draft)
            dirty?  (not= text full)]
        [:div
         (when (and skill? (not loading?) path)
           [:div
            [:div.row [:label "name " [:input {:read-only true :disabled true :value folder}]]
             (when-let [p (model/skill-name-problem folder)] [:span.problem (str " " p)])]
            [:div.row [:label "description "
                       [:input {:disabled off? :style {:width "100%"} :value (or desc "")
                                :placeholder "what the skill does and when to use it (required)"
                                :on-change #(swap! st assoc :desc (.. % -target -value))}]]]])
         [:div.row [:label (str (if skill? "SKILL.md body" "prompt text") " ") [:span.muted (when path (str path (when-not exists? " (new file)")))]]]
         (if loading?
           [:div.muted "loading…"]
           [:div
            [:textarea {:disabled (or off? (nil? path)) :rows 14 :style {:width "100%"} :value (or draft "")
                        :on-change #(swap! st assoc :draft (.. % -target -value))}]
            [:div.row
             [:button {:disabled (or off? saving? (not dirty?) (str/blank? draft) (and skill? (str/blank? desc)))
                       :on-click (fn []
                                   (swap! st assoc :saving? true :error nil)
                                   (-> (state/post! "/api/file" {:kind root :name nm :text full})
                                       (.then #(if (:error %)
                                                 (swap! st assoc :saving? false :error (str (:error %)))
                                                 (swap! st merge {:saving? false :text full :exists? true})))
                                       (.catch err)))}
              "Save text"]
             (when dirty? [:span.muted " unsaved changes"])
             (when error [:span.problem (str " " error)])]])]))))

(defonce ^:private adding (r/atom nil)) ; the root whose "New" form is open in the workspace

(def ^:private singular {:agents "agent" :harnesses "harness" :prompts "prompt" :skills "skill"})

(defn item-editor
  "The edit form of one item (the Agents tab form, also used by a pipeline step's
  Edit dialog). `compact?` leaves out Delete and branch-override buttons."
  [view root nm off? & [compact?]]
  (let [{:keys [merged owners fragments problems]} view
        dir-of (into {} (map (juxt :file :dir)) fragments)
        item   (get-in merged [root nm])
        builtin? (and (= :harnesses root) (contains? (set (:builtin view)) nm))
        ro?    (or off? builtin?)
        owner  (get owners [root nm])
        refs   (model/used-by merged root nm)]
    [:div.node
     [:h3 (name nm) " " [:span.badge (if builtin? "built-in" (some-> (dir-of (:winner owner)) name))]]
     (when-not (or builtin? compact?) [buttons root nm (model/item-layers owner fragments) off? refs])
     (for [f (fields root)]
       ^{:key (:path f)}
       [field (saved-commit root nm) root nm item
        (or off? (and builtin? (not= [:command] (:path f)))) merged
        ;; blanking a built-in's command restores its default
        (cond-> f builtin? (assoc :req false))])
     (when (#{:prompts :skills} root)
       ^{:key (str root nm (:path item))} [item-text root nm ro?])
     (when builtin? [:div.muted "Built-in default: only its command can be changed. Define another harness for different options."])
     (when (and (some? refs) (not compact?))
       [:div.muted (if (empty? refs) "Not used yet."
                       (str "Used by " (if (= :agents root) "pipelines" "agents") ": " (str/join ", " (map name refs))))])
     (for [[i p] (map-indexed vector (filter #(and (= root (:root %)) (= nm (first (:path %)))) problems))]
       ^{:key i} [:div.problem (pr-str p)])]))

(defn panel [view root]
  (let [{:keys [merged owners fragments lock]} view
        off?   (= :running (:state lock))
        dir-of (into {} (map (juxt :file :dir)) fragments)
        names  (sort (keys (get merged root)))
        nm     (let [s (get @selected root)] (if (contains? (get merged root) s) s (first names)))]
    [:div.split
     [:aside.sidebar {:aria-label (str (name root) " list")}
      [:button.primary {:disabled (boolean off?) :on-click #(reset! adding root)} (str "New " (singular root))]
      [:ul
       (for [n names]
         ^{:key n} [:li [:button {:class (when (= n nm) "sel") :aria-current (when (= n nm) "true")
                                  :on-click #(do (reset! adding nil) (swap! selected assoc root n))}
                         (name n) " " [:span.badge (if (and (= :harnesses root) (contains? (set (:builtin view)) n)) "built-in" (name (or (dir-of (:winner (get owners [root n]))) :repo)))]]])]
      (when (empty? names) [:div.muted "None yet."])]
     [:section.workspace
      (when (= root @adding)
        [:div.node
         [:h3 (str "New " (singular root))]
         [new-item root merged off? #(reset! adding nil)]
         [:div.row [:button {:on-click #(reset! adding nil)} "Cancel"]]])
      (when (and nm (not= root @adding))
        [item-editor view root nm off?])]]))

(defn- new-prompt [root merged off? done]
  (let [st (r/atom {:nm "" :text "" :desc ""})]
    (fn [root merged off? done]
      (let [{:keys [nm text desc saving? error]} @st
            skill? (= :skills root)
            s (str/trim nm) k (keyword s)
            ok? (model/valid-item-name? s)
            dup? (contains? (get merged root) k)
            fail #(swap! st assoc :saving? false :error (str %))
            create (fn []
                     (swap! st assoc :saving? true :error nil)
                     (-> (state/apply! [{:op :assoc-in :path [root k] :value (default root k merged)}])
                         (.then (fn [r]
                                  (if (or (nil? r) (:error r))
                                    (fail "could not create it")
                                    (-> (state/post! "/api/file" {:kind root :name k
                                                                  :text (if skill?
                                                                          (model/join-skill {:name s :description desc :body text})
                                                                          text)})
                                        (.then #(if (:error %)
                                                  (fail (:error %))
                                                  (do (swap! selected assoc root k)
                                                      (reset! st {:nm "" :text "" :desc ""})
                                                      (when done (done k)))))
                                        (.catch #(fail (or (ex-message %) %)))))))))]
        [:div
         [:div.row
          [:input {:placeholder "name" :disabled off? :value nm :on-change #(swap! st assoc :nm (.. % -target -value))}]
          (when (and (not (str/blank? s)) (not ok?)) [:span.problem " letters, digits, _ and - only"])
          (when (and ok? dup?) [:span.problem " already exists"])
          (when (and skill? ok?) (when-let [p (model/skill-name-problem s)] [:span.problem (str " " p)]))]
         (when skill?
           [:div.row
            [:input {:placeholder "description: what the skill does and when to use it (required)" :disabled off?
                     :style {:width "100%"} :value desc :on-change #(swap! st assoc :desc (.. % -target -value))}]])
         [:div.row
          [:textarea {:rows 6 :style {:width "100%"} :placeholder (str (if skill? "SKILL.md body" "prompt text") " (required)") :disabled off? :value text
                      :on-change #(swap! st assoc :text (.. % -target -value))}]]
         [:div.row
          [:button {:disabled (boolean (or off? saving? (not ok?) dup? (str/blank? text) (and skill? (str/blank? desc)))) :on-click create}
           "Create"]
          (when error [:span.problem (str " " error)])]]))))
