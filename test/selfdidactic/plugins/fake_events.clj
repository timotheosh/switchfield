(ns selfdidactic.plugins.fake-events
  "The fake plugin, for a harness that emits JSON lines."
  (:require [selfdidactic.plugins.fake :as fake]))

(def build-command fake/build-command)

(def exit-reasons fake/exit-reasons)

(defn translate [{:keys [type text]}]
  (case type "text" [{:kind :message :text text}] "error" [{:kind :error :text text}] nil))
