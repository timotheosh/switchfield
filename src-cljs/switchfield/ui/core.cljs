(ns switchfield.ui.core
  (:require [reagent.core :as r]
            [reagent.dom.client :as rdc]
            [switchfield.ui.canvas :as canvas]
            [switchfield.ui.state :as state]))

(defn app []
  (let [{:keys [view pipeline error]} @state/app
        lock (:state (:lock view))]
    [:main
     [:h1 "switchfield" (when (:branch view) [:span.muted (str " " (:branch view))])]
     (when error [:div.error {:role "alert"} error])
     (when (= :running lock) [:div.banner "Run in progress — editing disabled"])
     (when (= :stale lock) [:div.muted "Stale lock: a previous run left its lock behind."])
     (when view
       [:div
        [:label "Pipeline "
         [:select {:value (some-> pipeline name)
                   :on-change #(swap! state/app assoc :pipeline (keyword (.. % -target -value)))}
          (for [p (keys (get-in view [:merged :pipelines]))]
            ^{:key p} [:option {:value (name p)} (name p)])]]
        (when pipeline [canvas/canvas view pipeline])])]))

(defn init []
  (state/load!)
  (.render (rdc/create-root (js/document.getElementById "app")) (r/as-element [app])))
