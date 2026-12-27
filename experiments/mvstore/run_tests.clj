(require '[switchfield.mvstore-bootstrap :as boot])
(boot/install!)
(require '[clojure.test :as t]
         '[datalevin.mvstore :as mv]
         'selfdidactic.state-test
         'selfdidactic.runner-test)

(let [result (t/run-tests 'selfdidactic.state-test 'selfdidactic.runner-test)]
  (spit (System/getProperty "mvstore.result") (pr-str (assoc result :store-operations (sort @mv/observed-operations))))
  (shutdown-agents)
  (System/exit (if (zero? (+ (:fail result) (:error result))) 0 1)))
