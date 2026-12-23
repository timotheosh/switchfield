(ns selfdidactic.ui.server-test
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [selfdidactic.git-test :as gt]
            [selfdidactic.runner :as runner]
            [selfdidactic.ui.server :as server])
  (:import [java.net URI]
           [java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers]))

(System/setProperty "jdk.httpclient.allowRestrictedHeaders" "host")

(defn- project
  "A git repo on main whose repo-wide .switchfield/ holds the example fragments."
  []
  (let [root (gt/make-repo)]
    (io/delete-file (io/file root ".switchfield/main/lock"))
    (doseq [f (.listFiles (io/file "resources/timetable")) :when (.isFile f)]
      (spit (io/file root ".switchfield" (.getName f)) (slurp f)))
    root))

(defn- call
  "[status edn-body] of a request against a running server. :raw sends the body text as is."
  [{:keys [port]} method path & {:keys [body raw host type]}]
  (let [text (or raw (when body (pr-str body)))
        b (cond-> (-> (HttpRequest/newBuilder (URI. (str "http://127.0.0.1:" port path)))
                      (.method method (if text
                                        (HttpRequest$BodyPublishers/ofString text)
                                        (HttpRequest$BodyPublishers/noBody))))
            host (.header "Host" host)
            (= "POST" method) (.header "Content-Type" (or type "application/edn")))
        r (.send (HttpClient/newHttpClient) (.build b) (HttpResponse$BodyHandlers/ofString))]
    [(.statusCode r) (try (edn/read-string (.body r)) (catch Exception _ (.body r)))]))

(defmacro ^:private with-server [[s root] & body]
  `(let [~root (project)
         ~s (server/start! {:root ~root :cli-args [] :port 0})]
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
                       :body {:branch "main"
                              :ops [{:op :move :path [:pipelines :development :steps] :from 0 :to 1}]})]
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

(deftest bad-requests-are-400
  (with-server [s _]
    (is (= [400 {:error :missing-path}] (call s "GET" "/api/log")))
    (is (= 400 (first (call s "POST" "/api/apply" :raw "[1 2]"))))
    (is (= 400 (first (call s "POST" "/api/apply" :raw "{:branch \"main\" :ops [{:op :frob :path [:a]}]}"))))
    (is (= 400 (first (call s "POST" "/api/apply" :body {:branch "main" :ops {:op :move}}))))
    (is (= 400 (first (call s "POST" "/api/override" :body {:branch "main" :op :frob :item [:agents :reviewer]}))))
    (is (= 400 (first (call s "POST" "/api/run" :body {:branch "main"}))))))

(deftest branch-is-resolved-per-request
  (with-server [s root]
    (gt/sh! root "git" "checkout" "-q" "-b" "other")
    (is (= "other" (:branch (second (call s "GET" "/api/timetable")))))
    (doseq [[path body] [["/api/apply" {:ops []}] ["/api/save" {:file "x" :text "{}"}]
                         ["/api/override" {:op :create :item [:agents :reviewer]}]
                         ["/api/run" {:pipeline :development}]]]
      (testing path
        (is (= [409 {:error :branch-changed :branch "other"}]
               (call s "POST" path :body (assoc body :branch "main"))))
        (is (= [409 {:error :branch-changed :branch "other"}] (call s "POST" path :body body)))))
    (is (= 200 (first (call s "POST" "/api/apply" :body {:branch "other" :ops []}))))))

(deftest detached-head-on-every-route
  (with-server [s root]
    (gt/sh! root "git" "checkout" "-q" "--detach")
    (doseq [[method path] [["GET" "/api/timetable"] ["GET" "/api/run"] ["GET" "/api/log?path=x"]
                           ["POST" "/api/apply"] ["POST" "/api/save"] ["POST" "/api/override"]
                           ["POST" "/api/run"]]]
      (is (= [409 {:error :detached-head}]
             (call s method path :body (when (= "POST" method) {:branch "main"})))
          path))))

(deftest run-state
  (with-server [s root]
    (is (= {:entries [] :lock {:state :none} :unfinished? false}
           (dissoc (second (call s "GET" "/api/run")) :file)))
    (let [dir (io/file root ".switchfield/main")]
      (.mkdirs dir)
      (spit (io/file dir "lock") (pr-str {:pid (.pid (java.lang.ProcessHandle/current))
                                          :host (runner/hostname) :since "x"})))
    (is (= [409 {:error :run-in-progress}]
           (call s "POST" "/api/run" :body {:branch "main" :pipeline :development})))))

(deftest failed-child-is-reported
  (let [root (project)
        java (io/file root "fail.sh")
        _    (spit java "#!/bin/sh\necho boom\nexit 7\n")
        _    (.setExecutable java true)
        s    (server/start! {:root root :cli-args ["--spec" "x.md"] :port 0 :java (str java)})]
    (try
      (let [[st v] (call s "POST" "/api/run" :body {:branch "main" :pipeline :development})]
        (is (= 200 st))
        (is (pos? (:pid v)))
        (is (not (contains? v :process))))
      (let [log (str root "/.switchfield/main/logs/ui-run.log")
            child (loop [n 0]
                    (let [c (:child (second (call s "GET" "/api/run")))]
                      (if (or c (> n 50)) c (do (Thread/sleep 100) (recur (inc n))))))]
        (is (= {:exit 7 :log log} child))
        (is (re-find #"boom" (:text (second (call s "GET" (str "/api/log?path=" log))))))
      (gt/sh! root "git" "checkout" "-q" "-b" "other")
      (is (not (contains? (second (call s "GET" "/api/run")) :child)) "another branch's child is not shown"))
      (finally ((:stop s))))))

(deftest clean-child-exit-adds-nothing
  (let [root (project)
        java (io/file root "ok.sh")
        _    (spit java "#!/bin/sh\nexit 0\n")
        _    (.setExecutable java true)
        s    (server/start! {:root root :cli-args ["--spec" "x.md"] :port 0 :java (str java)})]
    (try
      (call s "POST" "/api/run" :body {:branch "main" :pipeline :development})
      (Thread/sleep 1500)
      (is (not (contains? (second (call s "GET" "/api/run")) :child)))
      (finally ((:stop s))))))

(deftest drafts-and-preview
  (with-server [s root]
    (let [[st r] (call s "POST" "/api/draft" :body {:branch "main" :name :wip :value {:a 1} :original nil})]
      (is (= 200 st))
      (is (string? (:saved-at r))))
    (is (= {:a 1} (get-in (second (call s "GET" "/api/timetable")) [:drafts :wip :value])))
    (is (= [200 {:ok true}] (call s "POST" "/api/draft/discard" :body {:branch "main" :name :wip})))
    (is (= {} (:drafts (second (call s "GET" "/api/timetable")))))
    (call s "POST" "/api/draft"
          :body {:branch "main" :name :renamed :value {:steps []}
                 :original [{:agent :test-writer}] :original-name :development})
    (is (= :development
           (get-in (second (call s "GET" "/api/timetable")) [:drafts :renamed :original-name])))
    (let [[st r] (call s "POST" "/api/preview"
                       :body {:branch "main"
                              :ops [{:op :move :path [:pipelines :development :steps] :from 0 :to 1}]})]
      (is (= 200 st))
      (is (= :implementer (get-in r [:view :merged :pipelines :development :steps 0 :agent])))
      (is (= [".switchfield/example-pipeline.edn"] (:files r))))
    (is (re-find #"test-writer(?s).*implementer"
                 (slurp (io/file root ".switchfield/example-pipeline.edn"))))
    (is (= 400 (first (call s "POST" "/api/draft" :raw "[1]"))))
    (is (= 400 (first (call s "POST" "/api/draft" :body {:branch "main" :value 1}))))
    (is (= 400 (first (call s "POST" "/api/draft/discard" :body {:branch "main"}))))
    (is (= 400 (first (call s "POST" "/api/preview" :body {:branch "main" :ops [{:op :frob}]}))))
    (is (= 409 (first (call s "POST" "/api/draft" :body {:branch "other" :name :a}))))))

(deftest item-file-read-write
  (with-server [s root]
    (spit (io/file root ".switchfield/prompts.edn") "{:prompts {:ACD {:path \"prompts/ACD.md\"} :bad {:path \"../../x.md\"}}}")
    (let [branch (:branch (second (call s "GET" "/api/timetable")))]
      (is (= [200 {:path "prompts/ACD.md" :text "" :exists? false}] (call s "GET" "/api/file?path=prompts/ACD")))
      (is (= 200 (first (call s "POST" "/api/file" :body {:branch branch :kind :prompts :name :ACD :text "hello"}))))
      (is (= "hello" (slurp (io/file root ".switchfield/prompts/ACD.md"))))
      (is (= "hello" (:text (second (call s "GET" "/api/file?path=prompts/ACD")))))
      (is (:error (second (call s "POST" "/api/file" :body {:branch branch :kind :prompts :name :bad :text "x"}))))
      (is (not (.exists (.getCanonicalFile (io/file root "../x.md")))))
      (is (= 400 (first (call s "POST" "/api/file" :body {:branch branch :kind :prompts :name "ACD" :text "x"}))))
      (spit (io/file root ".switchfield/skills.edn") "{:skills {:S {:path \"skills/S\"}}}")
      (is (= "skills/S/SKILL.md" (:path (second (call s "GET" "/api/file?path=skills/S")))))
      (is (= 200 (first (call s "POST" "/api/file" :body {:branch branch :kind :skills :name :S :text "# s"}))))
      (is (= "# s" (slurp (io/file root ".switchfield/skills/S/SKILL.md")))))))

(deftest run-needs-a-chosen-or-new-spec
  (with-server [s root]
    (let [run #(call s "POST" "/api/run" :body (merge {:branch "main" :pipeline :development} %))]
      (is (= [200 {:supplied? false :specs []}] (call s "GET" "/api/specs")))
      (is (= [400 {:error :spec-required}] (run {})))
      (is (= :bad-spec (:error (second (run {:spec-text "  "})))))
      (is (= :bad-spec (:error (second (run {:spec-id "nope.md"})))))
      (is (= 200 (first (run {:spec-text "# Build it\ndetails"}))))
      (let [[_ {[{:keys [id title]}] :specs}] (call s "GET" "/api/specs")]
        (is (= "Build it" title))
        (is (= [200 {:text "# Build it\ndetails"}] (call s "GET" (str "/api/spec?path=" id))))
        (Thread/sleep 500)
        (is (= 200 (first (run {:spec-id id}))) "reuse is an explicit choice")
        (is (= 1 (count (:specs (second (call s "GET" "/api/specs"))))) "reusing saves no copy"))
      (is (= 404 (first (call s "GET" "/api/spec?path=..%2Fx.md")))))))
