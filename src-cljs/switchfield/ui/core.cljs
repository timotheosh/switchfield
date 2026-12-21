(ns switchfield.ui.core
  (:require [clojure.string :as str]
            [reagent.core :as r]
            [reagent.dom.client :as rdc]
            [switchfield.ui.panels :as panels]
            [switchfield.ui.pipelines :as pipelines]
            [switchfield.ui.raw :as raw]
            [switchfield.ui.run :as run]
            [switchfield.ui.state :as state]
            [switchfield.ui.wizard :as wizard]))

(def tabs [[:pipelines "Pipelines"] [:agents "Agents"]
           [:prompts "Prompts"] [:skills "Skills"] [:harnesses "Harnesses"] [:raw "Raw EDN"]])

(def ^:private theme-key "switchfield-theme")

(defn- set-theme! [t]
  (if (#{"light" "dark"} t)
    (do (set! (.. js/document -documentElement -dataset -theme) t)
        (.setItem js/localStorage theme-key t))
    (do (js-delete (.. js/document -documentElement -dataset) "theme")
        (.removeItem js/localStorage theme-key))))

(defn- theme-select []
  (let [cur (r/atom (or (.getItem js/localStorage theme-key) "system"))]
    (fn []
      [:label.theme "Theme "
       [:select {:value @cur :on-change #(let [t (.. % -target -value)] (reset! cur t) (set-theme! t))}
        [:option {:value "system"} "System"]
        [:option {:value "light"} "Light"]
        [:option {:value "dark"} "Dark"]]])))

(defn- context-bar
  "Says which working context the user occupies; the editor one is styled apart."
  [{:keys [merged]} {:keys [tab mode pipeline draft]}]
  (let [res (some-> (some #(when (= tab (first %)) (second %)) tabs) str/lower-case)
        [cls text]
        (cond
          (and (= :pipelines tab) (= :wizard mode))
          ["editing" (str "Editing pipeline " (let [n (:name draft)] (if (str/blank? (some-> n name)) "(new)" (name n)))
                          " — step changes go to a draft; agent, prompt and skill changes are saved right away")]
          (and (= :pipelines tab) pipeline (= :view mode)) ["view" (str "Viewing pipeline " (name pipeline) " (read-only)")]
          (= :pipelines tab) ["view" "Pipelines"]
          (= :raw tab) ["resource" "Raw EDN"]
          :else ["resource" (str "Resource management: " res " — reusable definitions, independent of any pipeline")])]
    [:div.context {:class cls :role "status"} text]))

(defn app []
  (let [{:keys [view error tab mode pipeline notice]} @state/app
        lock (:state (:lock view))]
    [:main
     [:div.top
      [:h1 "switchfield" (when (:branch view) [:span.muted (str " " (:branch view))])]
      [theme-select]]
     (when-let [{:keys [msg yes]} (:confirm @state/app)]
       [:div.node {:role "alertdialog"}
        [:p msg]
        [:button {:class "primary" :on-click #(do (swap! state/app dissoc :confirm) (yes))} "Confirm"]
        [:button {:on-click #(swap! state/app dissoc :confirm)} "Cancel"]])
     (when error [:div.error {:role "alert"} error])
     (when (and (not error) (= :pipelines tab) (= :view mode)
                (= pipeline (:pipeline notice)) (= (:branch view) (:branch notice)) notice)
       [:div.notice.success {:role "status" :aria-live "polite"} (:message notice)])
     (when (= :running lock) [:div.banner "Run in progress — editing disabled"])
     (when view
       [:div
        [run/poller]
        [:nav.tabs
         (for [[k label] tabs]
           ^{:key k} [:button {:disabled (= k tab) :on-click #(do (wizard/flush!) (swap! state/app assoc :tab k))} label])]
        [context-bar view @state/app]
        (case tab
          :pipelines
          [pipelines/tab view]
          :raw [raw/raw view]
          [panels/panel view tab])])]))

(defn init []
  (.catch (state/load!) state/fail!)
  (.render (rdc/create-root (js/document.getElementById "app")) (r/as-element [app])))
