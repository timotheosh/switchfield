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
      ;; Library load-time warnings (environ reports JAVA_HOME differing from java.home, as
      ;; with sdkman symlinks) go to stderr so stdout stays exactly the command's output.
      (let [run-cli! (binding [*out* *err*] (requiring-resolve 'selfdidactic.cli/run-cli!))
            code (run-cli! args)]
        (when-not (zero? code) (System/exit code))))
    ((requiring-resolve 'selfdidactic.launcher/start!) args)))
