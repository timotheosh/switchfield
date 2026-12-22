(ns selfdidactic.switchfield
  (:gen-class)
  (:require [selfdidactic.startup :as startup]))

(defn -main
  "Use the early desktop launcher; CLI invocations need neither JavaFX nor a Java compiler."
  [& args]
  (startup/mark! "source-entry")
  (if (seq args)
    (if-let [problem ((requiring-resolve 'selfdidactic.git/startup-problem))]
      (do (binding [*out* *err*] (println (str "Error: " problem)) (flush)) (System/exit 1))
      (let [code ((requiring-resolve 'selfdidactic.cli/run-cli!) args)]
        (when-not (zero? code) (System/exit code))))
    ((requiring-resolve 'selfdidactic.launcher/start!) args)))
