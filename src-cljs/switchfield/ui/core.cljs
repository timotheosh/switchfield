(ns switchfield.ui.core
  (:require [reagent.core :as r]
            [reagent.dom.client :as rdc]
            [selfdidactic.ui.model :as model]
            [switchfield.ui.canvas :as canvas]
            [switchfield.ui.panels :as panels]
            [switchfield.ui.raw :as raw]
            [switchfield.ui.run :as run]
            [switchfield.ui.state :as state]))

(def tabs [[:pipelines "Pipelines"] [:agents "Agents"] [:harnesses "Harnesses"]
           [:prompts "Prompts"] [:skills "Skills"] [:raw "Raw EDN"]])

(defn- pipeline-header
  "Picker, layer badge and item buttons for the selected pipeline; New pipeline."
  [{:keys [merged owners fragments lock]} pipeline]
  (let [off?   (= :running (:state lock))
        dir-of (into {} (map (juxt :file :dir)) fragments)
        owner  (get owners [:pipelines pipeline])]
    [:div
     (if pipeline
       [:div.row
        [:label "Pipeline "
         [:select {:value (name pipeline)
                   :on-change #(swap! state/app assoc :pipeline (keyword (.. % -target -value)))}
          (for [p (keys (:pipelines merged))]
            ^{:key p} [:option {:value (name p)} (name p)])]]
        " " [:span.badge (some-> (dir-of (:winner owner)) name)]
        [panels/buttons :pipelines pipeline (model/item-layers owner fragments) off?]]
       [:div.muted "No pipelines yet."])
     [panels/new-item :pipelines merged off?]]))

(defn app []
  (let [{:keys [view pipeline error tab] run-rec :run} @state/app
        lock (:state (:lock view))]
    [:main
     [:h1 "switchfield" (when (:branch view) [:span.muted (str " " (:branch view))])]
     (when error [:div.error {:role "alert"} error])
     (when (= :running lock) [:div.banner "Run in progress — editing disabled"])
     (when view
       [:div
        [run/poller]
        [:div.row
         (for [[k label] tabs]
           ^{:key k} [:button {:disabled (= k tab) :on-click #(swap! state/app assoc :tab k)} label])]
        (case tab
          :pipelines
          [:div
           [pipeline-header view pipeline]
           (when pipeline [run/controls view run-rec pipeline])
           (when pipeline [canvas/canvas view pipeline (run/overlay view run-rec pipeline)])
           [run/log-pane]]
          :raw [raw/raw view]
          [panels/panel view tab])])]))

(defn init []
  (.catch (state/load!) state/fail!)
  (.render (rdc/create-root (js/document.getElementById "app")) (r/as-element [app])))
