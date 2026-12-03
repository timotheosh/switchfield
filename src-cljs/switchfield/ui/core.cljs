(ns switchfield.ui.core
  (:require [reagent.core :as r]
            [reagent.dom.client :as rdc]
            [switchfield.ui.panels :as panels]
            [switchfield.ui.pipelines :as pipelines]
            [switchfield.ui.raw :as raw]
            [switchfield.ui.run :as run]
            [switchfield.ui.state :as state]
            [switchfield.ui.wizard :as wizard]))

(def tabs [[:pipelines "Pipelines"] [:agents "Agents"] [:harnesses "Harnesses"]
           [:prompts "Prompts"] [:skills "Skills"] [:raw "Raw EDN"]])

(defn app []
  (let [{:keys [view error tab]} @state/app
        lock (:state (:lock view))]
    [:main
     [:h1 "switchfield" (when (:branch view) [:span.muted (str " " (:branch view))])]
     (when-let [{:keys [msg yes]} (:confirm @state/app)]
       [:div.node {:role "alertdialog"}
        [:p msg]
        [:button {:class "primary" :on-click #(do (swap! state/app dissoc :confirm) (yes))} "Confirm"]
        [:button {:on-click #(swap! state/app dissoc :confirm)} "Cancel"]])
     (when error [:div.error {:role "alert"} error])
     (when (= :running lock) [:div.banner "Run in progress — editing disabled"])
     (when view
       [:div
        [run/poller]
        [:div.row
         (for [[k label] tabs]
           ^{:key k} [:button {:disabled (= k tab) :on-click #(do (wizard/flush!) (swap! state/app assoc :tab k))} label])]
        (case tab
          :pipelines
          [pipelines/tab view]
          :raw [raw/raw view]
          [panels/panel view tab])])]))

(defn init []
  (.catch (state/load!) state/fail!)
  (.render (rdc/create-root (js/document.getElementById "app")) (r/as-element [app])))
