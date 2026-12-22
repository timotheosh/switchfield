(ns selfdidactic.switchfield
  (:gen-class)
  (:require [selfdidactic.cli :as cli]))

(defn -main
  "Open the desktop UI with no arguments, otherwise run the requested CLI command."
  [& args]
  (let [exit-code (cli/run-cli! args)]
    (when-not (zero? exit-code)
      (System/exit exit-code))))
