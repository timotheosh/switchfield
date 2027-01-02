;; Run against the packaged JAR alone, with no development dependencies.
;; Usage: release_smoke.clj <webkit-native-resource>   desktop JAR: front end + WebKit native
;;        release_smoke.clj --portable                 portable JVM JAR: front end only, no WebKit
(require '[clojure.java.io :as io]
         '[selfdidactic.state :as state])

(def portable? (= ["--portable"] (vec *command-line-args*)))
(let [[webkit] *command-line-args*
      required (if portable? ["public/js/main.js" "logback.xml"] ["public/js/main.js" webkit])]
  (doseq [resource required]
    (when-not (io/resource resource)
      (throw (ex-info "Missing packaged resource" {:resource resource})))))

(let [dir (str (java.nio.file.Files/createTempDirectory
                "switchfield-release-" (make-array java.nio.file.attribute.FileAttribute 0)))
      store (state/local-store "datahike-h2" dir)]
  (try
    (state/begin-run! store {:run-id "release-smoke" :generation 0
                             :worktree? false :baseline-tree "smoke"})
    (when-not (= "release-smoke" (:run-id (state/unfinished-run store)))
      (throw (ex-info "Packaged database failed to persist a run" {})))
    (finally
      (doseq [file (reverse (file-seq (io/file dir)))]
        (io/delete-file file true)))))

(println (if portable?
           "Portable front end and embedded H2 state verified."
           "Packaged front end, JavaFX WebKit resource and embedded H2 state verified."))
(shutdown-agents)
