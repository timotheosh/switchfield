(ns selfdidactic.ui.server
  "Local HTTP server for the web UI: EDN API plus static files, 127.0.0.1 only."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [selfdidactic.git :as git]
            [selfdidactic.pipeline :as pipeline]
            [selfdidactic.plugins :as plugins]
            [selfdidactic.redact :as redact]
            [selfdidactic.plugins.events :as events]
            [selfdidactic.ui.drafts :as drafts]
            [selfdidactic.ui.model :as model]
            [selfdidactic.ui.item-files :as item-files]
            [selfdidactic.ui.runs :as runs]
            [selfdidactic.ui.timetable-service :as svc])
  (:import [com.sun.net.httpserver HttpExchange HttpHandler HttpServer]
           [java.net InetSocketAddress]))

(defn- reply [status body] {:status status :body body})

(defn- run-state [dir]
  (let [lock   (runs/lock-state dir)
        record (runs/latest-record dir)]
    [lock record (model/unfinished? record (:state lock))]))

(defn- saved-worktree
  "The mode of the unfinished saved run: its latest header has :worktree iff worktree mode."
  [record]
  (boolean (:worktree (last (filter #(= :header (:entry %)) (:entries record))))))

(defn- saved-spec
  "The spec file the unfinished saved run started with, when it still exists."
  [record]
  (when-let [path (:spec-path (last (filter #(= :header (:entry %)) (:entries record))))]
    (let [f (io/file path)] (when (.isFile f) f))))

(def ^:private op-kinds #{:assoc-in :dissoc-in :move})

(defn- bad-request
  "An {:error} for a malformed request, or nil."
  [method path query body]
  (cond
    (and (= "POST" method) (not (map? body))) :body-not-a-map
    (and (#{"GET /api/log" "GET /api/events" "GET /api/file" "GET /api/spec"} (str method " " path)) (nil? query)) :missing-path
    (not= "POST" method) nil
    (and (#{"/api/apply" "/api/preview"} path)
         (not (and (sequential? (:ops body)) (every? #(and (map? %) (op-kinds (:op %))) (:ops body)))))
    :bad-ops
    (and (#{"/api/draft" "/api/draft/discard"} path) (not (keyword? (:name body)))) :bad-name
    (and (= "/api/file" path) (not (and (#{:prompts :skills} (:kind body)) (keyword? (:name body)) (string? (:text body))))) :bad-file
    (and (= "/api/override" path) (not (#{:create :remove} (:op body)))) :bad-op
    (and (= "/api/run" path) (not (keyword? (:pipeline body)))) :missing-pipeline))

(defn- child-status
  "{:exit n :log path} when the last child started here, for this branch dir,
  has failed, else nil. A stopped run (130,
  or 143 after kill) is not a failure."
  [{:keys [^Process process log] child-dir :dir} dir]
  (when (and process (= child-dir dir) (not (.isAlive process)) (not (#{0 130 143} (.exitValue process))))
    {:exit (.exitValue process) :log log}))

(def ^:private event-text-limit 20000)

(defn- cut
  "v as a string of at most the limit. Parsed keys may not print as readable
  EDN, so anything else travels printed, inside a string."
  [v]
  (let [s (if (string? v) v (pr-str v))]
    (subs s 0 (min event-text-limit (count s)))))

(defn- cut-event [event]
  (reduce #(cond-> %1 (some? (%1 %2)) (update %2 cut)) event [:text :output :input]))

(defn- live-events
  "The new events of the step log at path. The plugin comes from the record entry
  naming the path, never from the client."
  [dir offset path]
  (if-let [[entry & later] (seq (drop-while #(not (and (= :step-log (:entry %))
                                                      (#{(:out %) (:err %)} path)))
                                            (:entries (runs/latest-record dir))))]
    (let [done?     (or (some #(and (= :attempt (:entry %)) (= (:step entry) (:step %))) later)
                        (not= :running (:state (runs/lock-state dir))))
          chunk     (runs/read-chunk dir path offset done?)
          translate (when (and (= path (:out entry)) (:plugin entry))
                      ;; a plugin that no longer loads still leaves the raw lines
                      (try (plugins/translator entry) (catch Exception _ nil)))]
      (reply 200 {:events (mapv cut-event (events/events translate (:text chunk)))
                  :offset (:offset chunk)}))
    (reply 404 {:error :not-found})))

(defn- route
  "{:status :body} for a request. The branch is read from git on every request.
  ctx: :root :cli-args :child (atom) :java."
  [{:keys [root cli-args child java]} method path query body]
  (let [branch (git/branch root)
        dir    (when branch (pipeline/timetable-dir root branch))
        bad    (bad-request method path query body)]
    (cond
      (not branch) (reply 409 {:error :detached-head})
      bad (reply 400 {:error bad})
      (and (= "POST" method) (not= branch (:branch body)))
      (reply 409 {:error :branch-changed :branch branch})
      :else
      (case [method path]
        ["GET" "/api/timetable"]
        (reply 200 (assoc (svc/view root branch) :branch branch :root root :lock (runs/lock-state dir)
                                              :drafts (drafts/read-all root branch)))

        ["POST" "/api/apply"] (reply 200 (svc/apply-ops! root branch (:ops body)))
        ["POST" "/api/preview"] (reply 200 (svc/preview-ops root branch (:ops body)))
        ["POST" "/api/draft"] (reply 200 (drafts/write! root branch (:name body) (:value body)
                                                      (:original body) (:original-name body)))
        ["POST" "/api/draft/discard"] (reply 200 (drafts/discard! root branch (:name body)))
        ["GET" "/api/file"] ; query: <kind>/<name>, e.g. prompts/ACD
        (let [[kind nm] (str/split query #"/" 2)]
          (if (and (#{"prompts" "skills"} kind) (not (str/blank? nm)))
            (reply 200 (item-files/read-file root branch (keyword kind) (keyword nm)))
            (reply 400 {:error :bad-file})))
        ["POST" "/api/file"] (reply 200 (item-files/write-file! root branch (:kind body) (:name body) (:text body)))
        ["POST" "/api/save"] (reply 200 (svc/save-text! root branch (:file body) (:text body)))
        ["POST" "/api/override"]
        (reply 200 ((case (:op body) :create svc/create-override! :remove svc/remove-override!)
                    root branch (:item body)))

        ["GET" "/api/run"]
        (let [[lock record unfinished?] (run-state dir)]
          (reply 200 (cond-> {:entries (or (:entries record) []) :lock lock :unfinished? unfinished?
                              :file (:file record)}
                       (child-status @child dir) (assoc :child (child-status @child dir)))))

        ["POST" "/api/run"]
        (let [[lock record unfinished?] (run-state dir)
              supplied? (runs/spec-supplied? cli-args)
              ;; a rerun keeps the spec it started with unless the user chose another
              rerun     (when (and unfinished? (nil? (:spec-id body)) (nil? (:spec-text body)))
                          (saved-spec record))
              chosen    (some->> (:spec-id body) (runs/spec-file root))
              text      (:spec-text body)
              problem   (cond (and (:spec-id body) (not chosen)) "That specification no longer exists."
                              (and text (str/blank? text)) "The specification is empty.")]
          (cond
            (= :running (:state lock)) (reply 409 {:error :run-in-progress})
            problem (reply 400 {:error :bad-spec :message problem})
            (not (or supplied? chosen text rerun)) (reply 400 {:error :spec-required})
            :else
            (let [spec (when-not supplied? (str (or chosen (when text (runs/save-spec! root text)) rerun)))
                  r    (runs/start-run!
                        {:root root :dir dir :pipeline (:pipeline body) :java java
                         :args (cond-> (vec cli-args) spec (conj "--spec" spec))
                         :restart? (:restart? body)
                         :worktree? (when unfinished? (saved-worktree record))})]
              (reset! child (assoc r :dir dir))
              (reply 200 (dissoc r :process)))))

        ["POST" "/api/run/stop"]
        (if (runs/request-stop! dir)
          (reply 200 {:stopping true})
          (reply 409 {:error :not-running}))

        ["GET" "/api/specs"]
        (reply 200 {:supplied? (runs/spec-supplied? cli-args) :specs (runs/list-specs root)})

        ["GET" "/api/spec"] ; query: a saved spec's id
        (if-let [f (runs/spec-file root query)]
          (reply 200 {:text (slurp f)})
          (reply 404 {:error :not-found}))

        ["GET" "/api/log"]
        (try (reply 200 {:text (runs/read-log dir query)})
             (catch clojure.lang.ExceptionInfo e
               (if (= :forbidden (:kind (ex-data e))) (reply 403 {:error :forbidden}) (throw e)))
             (catch java.io.FileNotFoundException _ (reply 404 {:error :not-found})))

        ["GET" "/api/events"] ; query: <offset>:<path>
        (let [[offset path] (str/split query #":" 2)
              offset        (parse-long offset)]
          (if (and offset (not (neg? offset)) path)
            (try (live-events dir offset path)
                 (catch clojure.lang.ExceptionInfo e
                   (if (= :forbidden (:kind (ex-data e))) (reply 403 {:error :forbidden}) (throw e)))
                 (catch java.io.FileNotFoundException _ (reply 404 {:error :not-found})))
            (reply 400 {:error :bad-offset})))

        (reply 404 {:error :not-found})))))

(defn- static
  "Classpath resource for the page, stylesheet, brand image and /js/*, else nil."
  [path]
  (when-let [rel (cond (= "/" path) "index.html"
                       (= "/style.css" path) "style.css"
                       (= "/brand-circuit.png" path) "brand-circuit.png"
                       (and (str/starts-with? path "/js/") (not (str/includes? path ".."))) (subs path 1))]
    (io/resource (str "public/" rel))))

(defn- content-type [path]
  (cond (str/ends-with? path ".js") "text/javascript"
        (str/ends-with? path ".css") "text/css"
        (str/ends-with? path ".png") "image/png"
        :else "text/html"))

(defn- send! [^HttpExchange ex status ^bytes bs type]
  (.add (.getResponseHeaders ex) "Content-Type" type)
  (.sendResponseHeaders ex status (if (zero? (alength bs)) -1 (alength bs)))
  (when (pos? (alength bs)) (with-open [o (.getResponseBody ex)] (.write o bs))))

(defn- send-edn! [ex {:keys [status body]}]
  (send! ex status (.getBytes ^String (redact/text (pr-str body)) "UTF-8") "application/edn"))

(defn- query-param [q k]
  (some->> (when q (str/split q #"&"))
           (some #(let [[a b] (str/split % #"=" 2)] (when (= a k) b)))
           (#(java.net.URLDecoder/decode ^String % "UTF-8"))))

(defn- handle [ctx port ^HttpExchange ex]
  (let [method (.getRequestMethod ex)
        uri    (.getRequestURI ex)
        path   (.getPath uri)
        host   (.getFirst (.getRequestHeaders ex) "Host")
        ctype  (.getFirst (.getRequestHeaders ex) "Content-Type")]
    (cond
      (not (#{(str "127.0.0.1:" port) (str "localhost:" port)} host))
      (send-edn! ex (reply 403 {:error :forbidden-host}))

      (and (= "POST" method) (not= "application/edn" ctype))
      (send-edn! ex (reply 415 {:error :unsupported-media-type}))

      (str/starts-with? path "/api/")
      (let [body (when (= "POST" method)
                   (try (edn/read-string (slurp (.getRequestBody ex) :encoding "UTF-8"))
                        (catch Exception _ ::bad)))]
        (send-edn! ex (if (= ::bad body)
                        (reply 400 {:error :bad-edn})
                        (route ctx method path (query-param (.getRawQuery uri) "path") body))))

      :else
      (if-let [r (and (= "GET" method) (static path))]
        (send! ex 200 (with-open [i (.openStream r)] (.readAllBytes i)) (content-type path))
        (send-edn! ex (reply 404 {:error :not-found}))))))

(defn start!
  "Serve on 127.0.0.1:port (0 = any free port); {:stop fn :port n}.
  :java replaces the java binary of child runs (tests)."
  [{:keys [root cli-args port java]}]
  (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" (int port)) 0)
        actual (.getPort (.getAddress server))
        ctx    {:root root :cli-args cli-args :child (atom nil) :java java}]
    (.createContext server "/"
                    (reify HttpHandler
                      (handle [_ ex]
                        (try (handle ctx actual ex)
                             (catch Throwable t
                               (try (send-edn! ex (reply 500 {:error :internal :message (redact/message t)}))
                                    (catch Throwable _ nil)))
                             (finally (.close ex))))))
    (.start server)
    {:port actual :stop #(.stop server 0)}))
