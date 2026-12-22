(import '[java.lang.management ManagementFactory])
(println :runtime-ready-ms (.getUptime (ManagementFactory/getRuntimeMXBean)))
(let [started (System/nanoTime)]
  (doseq [n '[clojure.tools.cli selfdidactic.config selfdidactic.git selfdidactic.pipeline
              selfdidactic.progress datalevin.core selfdidactic.state selfdidactic.runner selfdidactic.timetable
              selfdidactic.ui.server selfdidactic.cli selfdidactic.ui.desktop]]
    (let [t (System/nanoTime)]
      (require n)
      (println :require n :ms (long (/ (- (System/nanoTime) t) 1e6)))))
  (println :all-requires-ms (long (/ (- (System/nanoTime) started) 1e6))))
(shutdown-agents)
