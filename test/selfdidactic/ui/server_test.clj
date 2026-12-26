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

(deftest header-brand-image
  (with-server [s _]
    (let [request (-> (HttpRequest/newBuilder
                      (URI. (str "http://127.0.0.1:" (:port s) "/brand-circuit.png")))
                     (.GET) (.build))
          response (.send (HttpClient/newHttpClient) request (HttpResponse$BodyHandlers/ofByteArray))
          image (javax.imageio.ImageIO/read (java.io.ByteArrayInputStream. (.body response)))]
      (is (= 200 (.statusCode response)))
      (is (= "image/png" (.orElse (.firstValue (.headers response) "Content-Type") "")))
      (is (some? image) "The browser receives a decodable image"))
    (is (= 404 (first (call s "GET" "/switchfield.png")))
        "Other classpath images remain private")))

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

(deftest live-events
  (with-server [s root]
    (let [dir  (io/file root ".switchfield/main")
          out  (str (io/file dir "logs" "r" "step-0.out"))
          err  (str (io/file dir "logs" "r" "step-0.err"))
          line "{\"type\":\"text\",\"part\":{\"text\":\"hi\"}}\n"
          big  "{\"type\":\"error\",\"error\":\"%s\"}\n"
          get! (fn [offset path] (call s "GET" (str "/api/events?path=" offset ":" path)))]
      (io/make-parents out)
      (.mkdirs (io/file dir "runs"))
      (spit (io/file dir "runs" "1.edn")
            (str (pr-str {:entry :step-log :step 0 :plugin "opencode" :out out :err err}) "\n"))
      (spit out line)
      (spit err line)
      (is (= [200 {:events [{:kind :message :text "hi\n"}] :offset (count line)}] (get! 0 out)))
      (is (= [200 {:events [] :offset (count line)}] (get! (count line) out)))
      (is (= :raw (-> (get! 0 err) second :events first :kind)) "stderr is not translated")
      (spit out (format big (apply str (repeat 30000 "x"))))
      (is (= 20000 (-> (get! 0 out) second :events first :text count)))
      (spit out "{\"type\":\"tool_use\",\"part\":{\"id\":\"1\",\"tool\":\"t\",\"state\":{\"output\":7}}}\n")
      (is (= "7" (-> (get! 0 out) second :events second :output)))
      (spit out "{\"type\":\"tool_use\",\"part\":{\"id\":\"1\",\"tool\":\"t\",\"state\":{\"input\":{\"/a b\":1},\"output\":{\"{c}\":2}}}}\n")
      (let [[call* result] (:events (second (get! 0 out)))]
        (is (= "{:/a b 1}" (:input call*)) "odd keys arrive inside a string")
        (is (= "{:{c} 2}" (:output result))))
      (is (= 404 (first (get! 0 (str (io/file dir "runs" "1.edn"))))) "unlisted path")
      (is (= 400 (first (get! "x" out))))
      (is (= [400 {:error :missing-path}] (call s "GET" "/api/events"))))))

(deftest live-events-of-a-finished-step-and-a-missing-plugin
  (with-server [s root]
    (let [dir  (io/file root ".switchfield/main")
          out  (str (io/file dir "logs" "r" "step-0.out"))
          rec  (io/file dir "runs" "1.edn")
          get! #(second (call s "GET" (str "/api/events?path=0:" out)))]
      (io/make-parents out)
      (.mkdirs (io/file dir "runs"))
      (spit out "tail")
      ;; a live lock, so only the record can say that the step ended
      (spit (io/file dir "lock") "unreadable {")
      (spit rec (str (pr-str {:entry :step-log :step 0 :plugin "gone" :out out}) "\n"))
      (is (= [] (:events (get!))))
      (spit rec (str (pr-str {:entry :attempt :step 0}) "\n") :append true)
      (is (= [{:kind :raw :text "tail"}] (:events (get!)))))))

(defn- hold-lock! [root pid]
  (let [dir (io/file root ".switchfield/main")]
    (.mkdirs dir)
    (spit (io/file dir "lock") (pr-str {:pid pid :host (runner/hostname) :since "x"}))
    (str dir)))

(deftest stop-writes-the-stop-file
  (with-server [s root]
    (let [dir (hold-lock! root (.pid (java.lang.ProcessHandle/current)))]
      (is (= [200 {:stopping true}] (call s "POST" "/api/run/stop" :body {:branch "main"})))
      (is (.exists (runner/stop-file dir))))))

(deftest stop-without-a-running-run
  (with-server [s root]
    (let [stop #(call s "POST" "/api/run/stop" :body {:branch "main"})
          dir  (str root "/.switchfield/main")]
      (is (= [409 {:error :not-running}] (stop)))
      (hold-lock! root 999999999)
      (is (= [409 {:error :not-running}] (stop)))
      (is (not (.exists (runner/stop-file dir)))))))

(deftest a-stopped-child-is-not-a-failure
  (doseq [exit [130 143]] ; the Stop button or Ctrl+C; kill
    (testing exit
      (let [root (project)
            java (io/file root "stopped.sh")
            _    (spit java (str "#!/bin/sh\nexit " exit "\n"))
            _    (.setExecutable java true)
            s    (server/start! {:root root :cli-args ["--spec" "x.md"] :port 0 :java (str java)})]
        (try
          (call s "POST" "/api/run" :body {:branch "main" :pipeline :development})
          (Thread/sleep 1500)
          (is (not (contains? (second (call s "GET" "/api/run")) :child)))
          (finally ((:stop s))))))))
