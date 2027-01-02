(require '[datahike.api :as d] '[konserve-jdbc.core])
(let [cfg {:store {:backend :jdbc :dbtype "h2" :dbname (str (System/getProperty "java.io.tmpdir") "/audit-" (System/nanoTime)) :id (random-uuid) :table "t"}
           :schema-flexibility :write :keep-history? true}]
  (d/create-database cfg)
  (let [c (d/connect cfg)]
    (d/transact c [{:db/ident :a :db/valueType :db.type/string :db/cardinality :db.cardinality/one}])
    (d/transact c [{:a "x"}])
    (println "q" (d/q '[:find ?v :where [_ :a ?v]] @c))
    (d/release c) (d/delete-database cfg)))
(println "lz4 impl" (net.jpountz.lz4.LZ4Factory/fastestInstance))
(println "native?" (.. (net.jpountz.lz4.LZ4Factory/fastestInstance) toString))
(println "ffm loaded?" (some #(re-find #"boring.ffm" (.getName %)) (.getDefinedPackages (ClassLoader/getSystemClassLoader))))
(shutdown-agents)
