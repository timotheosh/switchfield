(ns selfdidactic.credential
  "PostgreSQL password resolution. Source selection is a calculation; reading
  the selected source is an action done only when a store is opened. Errors
  and logs name sources, never values, stderr or command arguments."
  (:require [clojure.string :as str]
            [clojure.tools.logging :as log])
  (:import [java.util.concurrent TimeUnit]))

(def source-order [:password_command :password_env :password])

(def default-timeout-ms 10000)

(def ^:private max-output-bytes 65536)

(defn select-source
  "Calculate which credential source applies, from the configured options.
  Returns {:source kw :ignored [kw ...]} where :ignored names the lower
  priority options that were also set, or {:error ...} when none is set."
  [pg]
  (let [present (filterv #(contains? pg %) source-order)]
    (if (empty? present)
      {:error {:kind :invalid-config
               :message (str "no PostgreSQL credential configured: set one of "
                             (str/join ", " (map #(str "`postgresql." (name %) "`")
                                                 source-order)))}}
      {:source (first present) :present present})))

(defn- fail [source reason]
  (throw (ex-info (str "PostgreSQL credential unavailable from "
                       (name source) ": " reason)
                  {:kind :credential-unavailable :source source})))

(defn trim-one-newline
  "Calculate `s` without one trailing newline (LF or CRLF)."
  [s]
  (cond (str/ends-with? s "\r\n") (subs s 0 (- (count s) 2))
        (str/ends-with? s "\n") (subs s 0 (dec (count s)))
        :else s))

(defn- run-command!
  "Action: run an argument vector with no shell, stdin closed and stderr
  discarded. Returns stdout text, or fails closed with a generic error."
  [argv timeout-ms]
  (let [pb (doto (ProcessBuilder. ^java.util.List argv)
             (.redirectError java.lang.ProcessBuilder$Redirect/DISCARD))
        proc (try (.start pb)
                  (catch java.io.IOException _ (fail :password_command "could not start")))]
    (try
      (.close (.getOutputStream proc))
      (let [out (future (with-open [in (.getInputStream proc)]
                          (String. (.readNBytes in (int max-output-bytes))
                                   "UTF-8")))]
        (when-not (.waitFor proc timeout-ms TimeUnit/MILLISECONDS)
          (fail :password_command "timed out"))
        (when-not (zero? (.exitValue proc))
          (fail :password_command "command failed"))
        (some-> (deref out timeout-ms nil) trim-one-newline))
      (finally (.destroyForcibly proc)))))

(defn- read-source!
  [source value {:keys [env timeout-ms]}]
  (case source
    :password_command (run-command! value timeout-ms)
    :password_env (get env value)
    :password value))

(defn resolve-password!
  "Resolve the PostgreSQL password from the credential options in `pg`.
  Options: :env (map, default System/getenv), :timeout-ms, :warn! (called with
  the names of the options present when several are set).
  A selected source that fails is an error; there is no fall-through."
  [pg & [{:keys [env timeout-ms warn!]
          :or {timeout-ms default-timeout-ms
               warn! #(log/warn "several PostgreSQL credential options are set;"
                                "using" (name (first %)) "- present:"
                                (str/join ", " (map name %)))}}]]
  (let [{:keys [source present error]} (select-source pg)]
    (when error (throw (ex-info (:message error) {:kind (:kind error)})))
    (when (next present) (warn! present))
    (let [raw (read-source! source (get pg source)
                            {:env (or env (System/getenv)) :timeout-ms timeout-ms})
          password (when (string? raw) raw)]
      (when (or (nil? password) (empty? password))
        (fail source "empty or unset"))
      password)))
