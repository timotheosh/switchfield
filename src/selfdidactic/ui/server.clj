(ns selfdidactic.ui.server
  "Local HTTP server for the web UI: EDN API plus static files, 127.0.0.1 only."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [selfdidactic.pipeline :as pipeline]
            [selfdidactic.ui.model :as model]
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

(defn- route
  "{:status :body} for a request. ctx: :root :branch :dir :cli-args."
  [{:keys [root branch dir cli-args]} method path query body]
  (case [method path]
    ["GET" "/api/timetable"]
    (if-not branch
      (reply 200 {:error :detached-head})
      (reply 200 (assoc (svc/view root branch) :branch branch :root root :lock (runs/lock-state dir))))

    ["POST" "/api/apply"] (reply 200 (svc/apply-ops! root branch (:ops body)))
    ["POST" "/api/save"] (reply 200 (svc/save-text! root branch (:file body) (:text body)))
    ["POST" "/api/override"]
    (reply 200 ((case (:op body) :create svc/create-override! :remove svc/remove-override!)
                root branch (:item body)))

    ["GET" "/api/run"]
    (let [[lock record unfinished?] (run-state dir)]
      (reply 200 {:entries (or (:entries record) []) :lock lock :unfinished? unfinished?
                  :file (:file record)}))

    ["POST" "/api/run"]
    (let [[lock record unfinished?] (run-state dir)]
      (if (= :running (:state lock))
        (reply 409 {:error :run-in-progress})
        (reply 200 (runs/start-run!
                    {:root root :dir dir :args cli-args :pipeline (:pipeline body)
                     :restart? (:restart? body)
                     :worktree? (when unfinished? (saved-worktree record))}))))

    ["GET" "/api/log"]
    (try (reply 200 {:text (runs/read-log dir query)})
         (catch clojure.lang.ExceptionInfo e
           (if (= :forbidden (:kind (ex-data e))) (reply 403 {:error :forbidden}) (throw e)))
         (catch java.io.FileNotFoundException _ (reply 404 {:error :not-found})))

    (reply 404 {:error :not-found})))

(defn- static
  "Classpath resource for GET / and /js/*, else nil."
  [path]
  (when-let [rel (cond (= "/" path) "index.html"
                       (and (str/starts-with? path "/js/") (not (str/includes? path ".."))) (subs path 1))]
    (io/resource (str "public/" rel))))

(defn- content-type [path]
  (cond (str/ends-with? path ".js") "text/javascript" :else "text/html"))

(defn- send! [^HttpExchange ex status ^bytes bs type]
  (.add (.getResponseHeaders ex) "Content-Type" type)
  (.sendResponseHeaders ex status (if (zero? (alength bs)) -1 (alength bs)))
  (when (pos? (alength bs)) (with-open [o (.getResponseBody ex)] (.write o bs))))

(defn- send-edn! [ex {:keys [status body]}]
  (send! ex status (.getBytes ^String (pr-str body) "UTF-8") "application/edn"))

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
  "Serve on 127.0.0.1:port (0 = any free port); {:stop fn :port n}."
  [{:keys [root branch cli-args port]}]
  (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" (int port)) 0)
        actual (.getPort (.getAddress server))
        ctx    {:root root :branch branch :cli-args cli-args
                :dir (when branch (pipeline/timetable-dir root branch))}]
    (.createContext server "/"
                    (reify HttpHandler
                      (handle [_ ex]
                        (try (handle ctx actual ex)
                             (catch Throwable t
                               (try (send-edn! ex (reply 500 {:error :internal :message (ex-message t)}))
                                    (catch Throwable _ nil)))
                             (finally (.close ex))))))
    (.start server)
    {:port actual :stop #(.stop server 0)}))
