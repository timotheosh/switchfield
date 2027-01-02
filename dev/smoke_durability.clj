;; Kill-durability check for embedded H2, run from the portable JAR alone:
;;   java -cp switchfield-jvm.jar clojure.main dev/smoke_durability.clj write <dir>
;;   java -cp switchfield-jvm.jar clojure.main dev/smoke_durability.clj read  <dir>
;; `write` records a run, then halts the JVM with no shutdown hooks (a hard kill that
;; works the same on every OS). `read` must find that run in a fresh JVM.
(require '[selfdidactic.state :as state])
(let [[phase dir] *command-line-args*
      store (state/local-store "datahike-h2" dir)]
  (case phase
    "write" (do (state/begin-run! store {:run-id "durability-smoke" :generation 0
                                         :worktree? false :baseline-tree "smoke"})
                (.halt (Runtime/getRuntime) 0))
    "read" (do (when-not (= "durability-smoke" (:run-id (state/unfinished-run store)))
                 (throw (ex-info "Run written before the kill was not found" {:dir dir})))
               (println "Run survived a hard JVM halt.")
               (shutdown-agents))))
