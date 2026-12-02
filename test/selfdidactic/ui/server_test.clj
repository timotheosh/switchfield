(ns selfdidactic.ui.server-test
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [selfdidactic.runner :as runner]
            [selfdidactic.ui.server :as server])
  (:import [java.net URI]
           [java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers]))

(System/setProperty "jdk.httpclient.allowRestrictedHeaders" "host")

(defn- project []
  (let [root (str (java.nio.file.Files/createTempDirectory
                   "ui" (make-array java.nio.file.attribute.FileAttribute 0)))]
    (.mkdirs (io/file root ".switchfield"))
    (doseq [f (.listFiles (io/file "resources/timetable")) :when (.isFile f)]
      (spit (io/file root ".switchfield" (.getName f)) (slurp f)))
    root))

(defn- call
  "[status edn-body] of a request against a running server."
  [{:keys [port]} method path & {:keys [body host type]}]
  (let [b (cond-> (-> (HttpRequest/newBuilder (URI. (str "http://127.0.0.1:" port path)))
                      (.method method (if body
                                        (HttpRequest$BodyPublishers/ofString (pr-str body))
                                        (HttpRequest$BodyPublishers/noBody))))
            host (.header "Host" host)
            (= "POST" method) (.header "Content-Type" (or type "application/edn")))
        r (.send (HttpClient/newHttpClient) (.build b) (HttpResponse$BodyHandlers/ofString))]
    [(.statusCode r) (try (edn/read-string (.body r)) (catch Exception _ (.body r)))]))

(defmacro ^:private with-server [[s root] & body]
  `(let [~root (project)
         ~s (server/start! {:root ~root :branch "main" :cli-args [] :port 0})]
     (try ~@body (finally ((:stop ~s))))))

(deftest timetable-and-apply
  (with-server [s root]
    (let [[st v] (call s "GET" "/api/timetable")]
      (is (= 200 st))
      (is (= "main" (:branch v)))
      (is (= (str root) (str (:root v))))
      (is (= :none (get-in v [:lock :state])))
      (is (= :test-writer (get-in v [:merged :pipelines :development :steps 0 :agent]))))
    (let [[st v] (call s "POST" "/api/apply"
                       :body {:ops [{:op :move :path [:pipelines :development :steps] :from 0 :to 1}]})]
      (is (= 200 st))
      (is (= :implementer (get-in v [:merged :pipelines :development :steps 0 :agent])))
      (is (re-find #"(?s)implementer.*test-writer"
                   (slurp (io/file root ".switchfield/example-pipeline.edn")))))))

(deftest guards
  (with-server [s _]
    (is (= 403 (first (call s "GET" "/api/timetable" :host "evil.example:80"))))
    (is (= 200 (first (call s "GET" "/api/timetable" :host (str "localhost:" (:port s))))))
    (is (= 415 (first (call s "POST" "/api/apply" :body {:ops []} :type "text/plain"))))
    (is (= 403 (first (call s "GET" "/api/log?path=../../x"))))
    (is (= 404 (first (call s "GET" "/api/log?path=nope.log"))))
    (is (= 404 (first (call s "GET" "/nothing"))))))

(deftest run-state
  (with-server [s root]
    (is (= {:entries [] :lock {:state :none} :unfinished? false}
           (dissoc (second (call s "GET" "/api/run")) :file)))
    (let [dir (io/file root ".switchfield/main")]
      (.mkdirs dir)
      (spit (io/file dir "lock") (pr-str {:pid (.pid (java.lang.ProcessHandle/current))
                                          :host (runner/hostname) :since "x"})))
    (is (= [409 {:error :run-in-progress}]
           (call s "POST" "/api/run" :body {:pipeline :development})))))
