;; Run against the packaged JAR alone, with no development dependencies.
(require '[clojure.java.io :as io]
         '[selfdidactic.state :as state])

(let [[webkit] *command-line-args*]
  (doseq [resource ["public/js/main.js" webkit]]
    (when-not (io/resource resource)
      (throw (ex-info "Missing packaged resource" {:resource resource})))))

(let [dir (str (java.nio.file.Files/createTempDirectory
                "switchfield-release-" (make-array java.nio.file.attribute.FileAttribute 0)))]
  (try
    (state/begin-run! dir {:run-id "release-smoke" :generation 0
                          :worktree? false :baseline-tree "smoke"})
    (when-not (= "release-smoke" (:run-id (state/unfinished-run dir)))
      (throw (ex-info "Packaged database failed to persist a run" {})))
    (finally
      (doseq [file (reverse (file-seq (io/file dir)))]
        (io/delete-file file true)))))

(println "Packaged front end, JavaFX WebKit resource and Datalevin verified.")
(shutdown-agents)
