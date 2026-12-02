(ns switchfield.ui.core
  (:require [reagent.dom.client :as rdc]))

(defn init []
  (.render (rdc/create-root (js/document.getElementById "app"))
           [:h1 "switchfield"]))
