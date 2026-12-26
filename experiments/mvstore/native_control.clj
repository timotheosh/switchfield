;; The same stripped dependencies must fail with unmodified local Datalevin.
(let [dir (str (java.nio.file.Files/createTempDirectory
                "switchfield-native-control-"
                (make-array java.nio.file.attribute.FileAttribute 0)))
      result (try
               ((requiring-resolve 'datalevin.core/get-conn) dir)
               :unexpected-success
               (catch Throwable error
                 (let [causes (take-while some? (iterate ex-cause error))]
                   (doseq [cause causes]
                     (println (.getName (class cause)) (.getMessage cause)))
                   (if (some #(instance? UnsatisfiedLinkError %) causes)
                     :native-unavailable
                     :unexpected-error))))]
  (println "Native control:" result)
  (shutdown-agents)
  (System/exit (if (= :native-unavailable result) 0 1)))
