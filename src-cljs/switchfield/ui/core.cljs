(ns switchfield.ui.core
  (:require [reagent.core :as r]
            [reagent.dom.client :as rdc]
            [switchfield.ui.canvas :as canvas]
            [switchfield.ui.panels :as panels]
            [switchfield.ui.raw :as raw]
            [switchfield.ui.run :as run]
            [switchfield.ui.state :as state]))

(def tabs [[:pipelines "Pipelines"] [:agents "Agents"] [:harnesses "Harnesses"]
           [:prompts "Prompts"] [:skills "Skills"] [:raw "Raw EDN"]])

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
           [:label "Pipeline "
            [:select {:value (some-> pipeline name)
                      :on-change #(swap! state/app assoc :pipeline (keyword (.. % -target -value)))}
             (for [p (keys (get-in view [:merged :pipelines]))]
               ^{:key p} [:option {:value (name p)} (name p)])]]
           (when pipeline [run/controls view run-rec pipeline])
           (when pipeline [canvas/canvas view pipeline (run/overlay view run-rec pipeline)])
           [run/log-pane]]
          :raw [raw/raw view]
          [panels/panel view tab])])]))

(defn init []
  (state/load!)
  (.render (rdc/create-root (js/document.getElementById "app")) (r/as-element [app])))
