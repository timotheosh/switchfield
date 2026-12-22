(ns selfdidactic.startup
  "Opt-in startup timing actions. No output during ordinary launches.")

(defn mark! [event]
  (when (= "1" (System/getenv "SWITCHFIELD_STARTUP_TIMING"))
    (binding [*out* *err*]
      (println (str "[startup] " event " "
                    (.getUptime (java.lang.management.ManagementFactory/getRuntimeMXBean)) "ms"))
      (flush))))
