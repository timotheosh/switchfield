(ns selfdidactic.config
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [selfdidactic.redact :as redact]
            [toml-clj.core :as toml])
  (:import [java.io File]))

(def default-resource "switchfield.toml")

(def required-keys
  "Each required config key, and how it can be supplied."
  {:spec {:flag "--spec" :toml "spec"}})

(defn toml->edn
  "Calculate an EDN map, with keyword keys, from TOML text."
  [toml-str]
  (or (toml/read-string toml-str {:key-fn keyword}) {}))

(defn show-str
  "Calculate displayable EDN, hiding `[postgresql]` credentials and any URI
  user info."
  [config]
  (pr-str (redact/data config)))

(def ^:private legacy-backends #{"datalevin" "mvstore"})
(def ^:private storage-backends #{"datahike-h2" "datahike-postgresql"})
(def ^:private sslmodes #{"disable" "allow" "prefer" "require" "verify-ca" "verify-full"})
(def ^:private postgresql-keys
  #{:host :port :database :user :sslmode :sslrootcert :password_command :password_env :password})

(defn- unknown-keys [m allowed] (remove allowed (keys m)))

(defn- nonblank? [v] (and (string? v) (not (str/blank? v))))

(def credential-keys
  "The `[postgresql]` credential options, in priority order."
  [:password_command :password_env :password])

(def ^:private user-only-keys
  "Credential options honored only from the user-level config: a repository's
  config could otherwise run a command or carry a shared secret."
  [:password_command :password])

(defn- credential-problem
  "Calculate the first type problem among the credential keys. Names keys only."
  [{:keys [password_command password_env password] :as pg}]
  (cond
    (and (contains? pg :password_command)
         (not (and (vector? password_command) (seq password_command)
                   (every? nonblank? password_command))))
    "`postgresql.password_command` must be a non-empty array of non-empty strings"
    (and (contains? pg :password_env) (not (nonblank? password_env)))
    "`postgresql.password_env` must be a non-empty string"
    (and (contains? pg :password) (not (string? password)))
    "`postgresql.password` must be a string"))

(defn sslrootcert-ok?
  "Calculate whether `v` is a usable `sslrootcert` value: a non-blank string
  with no URL metacharacters that could add JDBC parameters. Whether the file
  exists is checked when the store opens."
  [v]
  (and (nonblank? v) (not (re-find #"[&?#=%\p{Cntrl}]" v))))

(defn- postgresql-problem
  "Calculate the first problem in a repository-level `[postgresql]` table.
  Messages name keys only, never values, so a password cannot leak."
  [{:keys [host port database user sslmode sslrootcert] :as pg}]
  (let [unknown (unknown-keys pg postgresql-keys)
        user-only (filter #(contains? pg %) user-only-keys)]
    (cond
      (seq unknown)
      (str "unknown `postgresql` keys: " (str/join ", " (map name unknown)))
      (seq user-only)
      (str "`postgresql." (name (first user-only))
           "` is honored only from the user-level config ("
           "~/.config/switchfield/switchfield.toml); a repository config may use only"
           " `postgresql.password_env`")
      (not (nonblank? host)) "`postgresql.host` must be a non-empty string"
      (not (nonblank? database)) "`postgresql.database` must be a non-empty string"
      (not (nonblank? user)) "`postgresql.user` must be a non-empty string"
      (and (contains? pg :port) (not (and (integer? port) (<= 1 port 65535))))
      "`postgresql.port` must be an integer from 1 to 65535"
      (and (contains? pg :sslmode) (not (contains? sslmodes sslmode)))
      (str "`postgresql.sslmode` must be one of: " (str/join ", " (sort sslmodes)))
      (and (contains? pg :sslrootcert) (not (sslrootcert-ok? sslrootcert)))
      "`postgresql.sslrootcert` must be a non-empty file path without `& ? # = %` or control characters"
      :else (credential-problem pg))))

(defn user-config-path
  "Calculate the user-level config path from an environment map and a home
  directory: $XDG_CONFIG_HOME/switchfield/switchfield.toml, else
  ~/.config/switchfield/switchfield.toml."
  [env home]
  (let [xdg (get env "XDG_CONFIG_HOME")
        base (if (nonblank? xdg) xdg (str home "/.config"))]
    (str base "/switchfield/switchfield.toml")))

(defn user-config-problem
  "Calculate a problem in a user-level config as {:kind :message}, or nil.
  Only `[postgresql]` credential options are honored there."
  [config]
  (let [pg (:postgresql config)
        invalid (fn [msg] {:kind :invalid-config :message msg})]
    (cond
      (seq (unknown-keys config #{:postgresql}))
      (invalid "the user-level config may contain only a `[postgresql]` table")
      (and (contains? config :postgresql) (not (map? pg)))
      (invalid "`postgresql` must be a table")
      (seq (unknown-keys pg (set credential-keys)))
      (invalid (str "the user-level `postgresql` table may contain only: "
                    (str/join ", " (map name credential-keys))))
      :else (some-> (credential-problem pg) invalid))))

(defn config-problem
  "Calculate a storage configuration problem as {:kind :message}, or nil.
  Legacy backends are :legacy-state-detected errors. Messages carry no credentials."
  [config]
  (let [storage (:storage config)
        backend (when (map? storage) (:backend storage))
        invalid (fn [msg] {:kind :invalid-config :message msg})]
    (cond
      (contains? config :datalevin)
      {:kind :legacy-state-detected
       :message "legacy `[datalevin]` configuration is no longer supported; remove it from the config, and remove or archive any legacy db/ directory"}
      (and (contains? config :storage) (not (map? storage)))
      (invalid "`storage` must be a table")
      (contains? legacy-backends backend)
      {:kind :legacy-state-detected
       :message "legacy storage backend is no longer supported; use datahike-h2 or datahike-postgresql, and remove or archive any legacy db/ directory"}
      (and (contains? config :storage) (not (contains? storage-backends backend)))
      (invalid "`storage.backend` must be \"datahike-h2\" or \"datahike-postgresql\"")
      (seq (unknown-keys storage #{:backend}))
      (invalid (str "unknown `storage` keys: "
                    (str/join ", " (map name (unknown-keys storage #{:backend})))))
      (and (contains? config :postgresql) (not (map? (:postgresql config))))
      (invalid "`postgresql` must be a table")
      (and (contains? config :postgresql) (not= "datahike-postgresql" backend))
      (invalid "a `[postgresql]` table requires `storage.backend = \"datahike-postgresql\"`")
      (and (= "datahike-postgresql" backend) (not (contains? config :postgresql)))
      (invalid "`storage.backend = \"datahike-postgresql\"` requires a `[postgresql]` table")
      (contains? config :postgresql)
      (some-> (postgresql-problem (:postgresql config)) invalid))))

(defn merge-overrides
  "Calculate a config where CLI overrides win over the file config."
  [file-config overrides]
  (merge file-config overrides))

(defn missing-keys
  "Calculate the required keys absent from a config."
  [required config]
  (remove #(contains? config %) (keys required)))

(defn describe-missing
  "Calculate a message naming each missing key and how it can be supplied."
  [required missing]
  (str "Missing required configuration:\n"
       (str/join "\n"
                 (for [k missing
                       :let [{:keys [flag toml]} (get required k)]]
                   (str "  " (name k) ": " flag " or `" toml
                        "` in the config file")))))

(defn source-label
  "Calculate a display name for where the file config comes from."
  [path resource-name]
  (or path (str "resource " resource-name)))

(defn key-sources
  "Calculate, for each key in the effective config, where it came from."
  [overrides file-config label]
  (into {}
        (concat (for [k (keys file-config)] [k label])
                (for [k (keys overrides)] [k (str "--" (name k))]))))

(defn resolve-source
  "Find the file config location: an explicit file is required; the default
  resource may be absent (nil location)."
  [path resource-name]
  (if path
    {:location (io/file path) :required? true}
    {:location (io/resource resource-name) :required? false}))

(defn- exists? [location]
  (if (instance? File location) (.isFile ^File location) (some? location)))

(defn load-config!
  "Read the TOML config file (or the default resource when path is nil) as a
  plain map of the file's own keys."
  ([path] (load-config! path default-resource))
  ([path resource-name]
   (let [{:keys [location required?]} (resolve-source path resource-name)]
     (cond
       (exists? location)
       (let [parsed (try (toml->edn (slurp location))
                         (catch Exception e
                           (throw (ex-info (str "invalid TOML: " (.getMessage e))
                                           {:kind :invalid-config :path path}
                                           e))))]
         (when-let [{:keys [kind message]} (config-problem parsed)]
           (throw (ex-info message {:kind kind :path path})))
         parsed)

       required?
       (throw (ex-info "config file not found or not a regular file"
                       {:kind :missing-config :path path}))

       :else {}))))

(defn load-user-credentials!
  "Read the credential options of the user-level config at `path` (default:
  the XDG location). A missing file yields {}. Returns only the three
  `[postgresql]` credential keys that are present."
  ([] (load-user-credentials!
       (user-config-path (System/getenv) (System/getProperty "user.home"))))
  ([path]
   (let [file (io/file path)]
     (if-not (.isFile file)
       {}
       (let [parsed (try (toml->edn (slurp file))
                         (catch Exception _
                           (throw (ex-info "invalid TOML in user-level config"
                                           {:kind :invalid-config}))))]
         (when-let [{:keys [kind message]} (user-config-problem parsed)]
           (throw (ex-info message {:kind kind})))
         (select-keys (:postgresql parsed) credential-keys))))))

(defn effective-credentials
  "Calculate the credential options in force: the user-level options, plus the
  repository's `password_env` when the user-level config does not set one."
  [repo-postgresql user-credentials]
  (merge (select-keys repo-postgresql [:password_env]) user-credentials))
