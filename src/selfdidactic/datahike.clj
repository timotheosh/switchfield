(ns selfdidactic.datahike
  "Calculations for the Datahike state store: the strict schema, the EDN codec
  for nested values, and store configuration. Nothing here opens a connection,
  reads the environment or resolves a credential; the adapter does that.

  Nested values (cursor, feedback, findings, results) are stored as one
  versioned EDN string. JSON would lose keyword and integer keys, sets and nil.
  The reader has no tag readers, so decoding data never constructs objects."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]))

;; --- Schema -----------------------------------------------------------------

(defn- attr
  ([ident type] (attr ident type {}))
  ([ident type more]
   (merge {:db/ident ident
           :db/valueType (keyword "db.type" (name type))
           :db/cardinality :db.cardinality/one}
          more)))

(def schema
  "Strict schema-on-write. Nested values are `:db.type/string` holding EDN."
  [(attr :store/id :string {:db/unique :db.unique/identity})
   (attr :store/scope :string)
   (attr :store/epoch :long)
   (attr :store/format :long)
   (attr :run/id :string)
   (attr :run/scope :string)
   (attr :run/generation :long)
   (attr :run/status :keyword)
   (attr :run/worktree? :boolean)
   (attr :run/baseline-tree :string)
   (attr :run/baseline-head :string)
   (attr :run/cursor :string)
   (attr :run/feedback :string)
   (attr :stage/run :ref)
   (attr :stage/group :long)
   (attr :stage/fingerprint :string)
   (attr :stage/after-tree :string)
   (attr :stage/entering :string)
   (attr :interval/run :ref)
   (attr :interval/step :long)
   (attr :interval/status :keyword)
   (attr :interval/findings :string)
   (attr :interval/result :string)])

(def format-version "Store-format version recorded as `:store/format`." 1)

(def encoded-attrs
  "Attributes whose values pass through `encode`/`decode`."
  #{:run/cursor :run/feedback :stage/entering :interval/findings :interval/result})

;; --- Codec ------------------------------------------------------------------

(def ^:private codec-version 1)

(defn- unsupported! [field v]
  (throw (ex-info (str "Unsupported value in field " field)
                  {:kind :unsupported-value :field field
                   :type (some-> v class .getName)})))

(defn- supported-leaf? [v]
  (or (nil? v) (boolean? v) (string? v) (keyword? v) (symbol? v)
      (instance? Long v) (instance? Integer v) (instance? Short v) (instance? Byte v)
      (instance? clojure.lang.BigInt v)
      (and (instance? Double v) (not (or (Double/isNaN v) (Double/isInfinite v))))))

(defn- check-value!
  "Throw unless `v` is made only of what the codec round-trips. The error names
  the field and the offending class, never the value."
  [field v]
  (cond
    (supported-leaf? v) nil
    (record? v) (unsupported! field v)
    (map? v) (doseq [[k x] v] (check-value! field k) (check-value! field x))
    (or (sequential? v) (set? v)) (run! #(check-value! field %) v)
    :else (unsupported! field v)))

(defn encode
  "Calculate the stored EDN string for `v`, the value of attribute `field`.
  Throws a field-specific, value-free `ex-info` for unsupported values."
  [field v]
  (check-value! field v)
  (binding [*print-length* nil *print-level* nil *print-namespace-maps* false
            *print-meta* false *print-dup* false]
    (pr-str [codec-version v])))

(def ^:private no-tags
  (let [fail (fn [_] (throw (ex-info "Tagged literals are not allowed" {})))]
    {:readers {'inst fail 'uuid fail}
     :default (fn [_ _] (throw (ex-info "Tagged literals are not allowed" {})))}))

(defn decode
  "Calculate the value stored by `encode` for attribute `field`. Throws a
  field-specific, value-free `ex-info` for anything else."
  [field s]
  (let [bad! #(throw (ex-info (str "Corrupt stored value in field " field)
                              {:kind :corrupt-value :field field}))
        form (try (edn/read-string no-tags s) (catch Exception _ (bad!)))]
    (if (and (vector? form) (= 2 (count form)) (= codec-version (first form)))
      (second form)
      (bad!))))

;; --- Transaction and entity wrappers ----------------------------------------

(defn encode-tx
  "Calculate transaction maps for Datahike: nested attributes become EDN
  strings and absent (nil) scalars are omitted, as the strict schema requires."
  [forms]
  (mapv (fn [m]
          (if (vector? m) m ; transaction function such as [:db/cas ...], values already encoded
          (reduce-kv (fn [acc k v]
                       (cond (encoded-attrs k) (assoc acc k (encode k v))
                             (nil? v) acc
                             :else (assoc acc k v)))
                     {} m)))
        forms))

(defn decode-entity
  "Calculate a pulled entity map with its nested attributes decoded."
  [m]
  (reduce-kv (fn [acc k v] (assoc acc k (if (encoded-attrs k) (decode k v) v)))
             {} m))

;; --- Store configuration -----------------------------------------------------

(def ^:private sslmodes #{"disable" "allow" "prefer" "require" "verify-ca" "verify-full"})

(defn- check-table! [table]
  (when-not (and (string? table) (re-matches #"[a-z][a-z0-9_]{0,62}" table))
    (throw (ex-info "Invalid store table name" {:kind :invalid-config :field :table}))))

(defn- writer [fencing]
  {:backend :self :writer-ownership :shared :require-fencing fencing})

(defn- config [store fencing]
  {:store store
   :schema-flexibility :write
   :keep-history? false
   :max-string-length 0 ; EDN values are unbounded by design; 0 also silences the cap warning
   :writer (writer fencing)})

(defn- check-sslrootcert!
  "Action: reject an `sslrootcert` that is blank, carries URL metacharacters, or
  is not an existing readable regular file. Errors name the key, never the path."
  [v]
  (let [f (when (string? v) (io/file v))]
    (when-not (and f (not (str/blank? v)) (not (re-find #"[&?#=%\p{Cntrl}]" v))
                   (.isFile f) (.canRead f))
      (throw (ex-info "Invalid sslrootcert: must be an existing readable file without & ? # = % characters"
                      {:kind :invalid-config :field :sslrootcert})))))

(defn- root-param [sslrootcert]
  (when (some? sslrootcert)
    (check-sslrootcert! sslrootcert)
    (str "&sslrootcert=" (java.net.URLEncoder/encode ^String sslrootcert "UTF-8"))))

(defmulti store-config
  "Calculate the Datahike config for a store descriptor, dispatching on
  `:backend`. The result carries no password: the adapter adds it when it
  opens the store. Descriptor keys: `:id` (store UUID) and `:table`, plus
  `:path` for H2 or `:host :port :database :user :sslmode` and optional `:sslrootcert` (a file path) for PostgreSQL."
  :backend)

(defmethod store-config :datahike-h2 [{:keys [path id table]}]
  (check-table! table)
  (when (str/blank? path) (throw (ex-info "Invalid store path" {:kind :invalid-config :field :path})))
  ;; :checkoutTimeout bounds the wait when another process holds the H2 file (per-call open).
  ;; WRITE_DELAY=0 syncs the MVStore file at every commit. The default (500 ms) lets an
  ;; acknowledged commit be lost to kill -9 or power loss (measured: 15/15 lost without it).
  (config {:backend :jdbc :dbtype "h2" :dbname (str path ";WRITE_DELAY=0") :table table :id id :user "sa" :password ""
           :checkoutTimeout 3000}
          :machine))

(defmethod store-config :datahike-postgresql
  [{:keys [host port database user sslmode sslrootcert id table] :or {sslmode "verify-full"}}]
  (check-table! table)
  (when-not (contains? sslmodes sslmode)
    (throw (ex-info "Invalid sslmode" {:kind :invalid-config :field :sslmode})))
  (when-not (and (string? host) (re-matches #"[A-Za-z0-9._-]+" host))
    (throw (ex-info "Invalid host" {:kind :invalid-config :field :host})))
  (when-not (and (string? database) (re-matches #"[A-Za-z0-9._-]+" database))
    (throw (ex-info "Invalid database" {:kind :invalid-config :field :database})))
  (when-not (and (int? port) (<= 1 port 65535))
    (throw (ex-info "Invalid port" {:kind :invalid-config :field :port})))
  ;; konserve-jdbc 0.2.101 drops :ssl and :sslmode store keys, so TLS lives in the URL.
  (config {:backend :jdbc :dbtype "postgresql" :host host :port port :dbname database
           :jdbcUrl (str "jdbc:postgresql://" host ":" port "/" database
                         "?ssl=true&sslmode=" sslmode (root-param sslrootcert))
           :user user :table table :id id}
          :global))

(defmethod store-config :default [_]
  (throw (ex-info "Unknown Datahike backend" {:kind :invalid-config :field :backend})))

;; --- Store identity ----------------------------------------------------------
(defn scope-digest
  "Calculate the SHA-256 digest bytes of `scope`, a string."
  [^String scope]
  (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes scope "UTF-8")))
(defn scope-identity
  "Calculate the store identity for `scope` (hostname plus canonical branch-state
  directory, as one string): `:id` is the first 128 bits of the SHA-256 digest as
  a UUID, `:table` is `sf_` plus the same 128 bits in hex (matches the table-name
  check), and `:scope` is the full scope, stored and validated on open."
  [scope]
  (let [bs (scope-digest scope)
        bb (java.nio.ByteBuffer/wrap bs)]
    {:scope scope
     :id    (java.util.UUID. (.getLong bb) (.getLong bb))
     :table (str "sf_" (apply str (map #(format "%02x" (bit-and 0xff %)) (take 16 bs))))}))
;; --- Local binding manifest --------------------------------------------------

(defn binding-manifest
  "Calculate the local binding manifest: backend, store UUID and store-format
  version. It holds no credentials, host or other secret."
  [backend store-id]
  {:backend backend :store-id (str store-id) :format format-version})

(defn check-binding!
  "Throw a value-free `:backend-change-refused` error when `manifest` (nil when
  the branch is unbound) binds a backend other than `backend`. Changing it takes
  an explicit migration or new-history initialization."
  [manifest backend]
  (when (and manifest (not= (:backend manifest) backend))
    (throw (ex-info (str "This branch is bound to backend " (name (:backend manifest))
                         "; changing it requires explicit migration or new-history initialization")
                    {:kind :backend-change-refused
                     :bound (:backend manifest) :requested backend}))))

(defn check-scope!
  "Throw a value-free `:scope-mismatch` error unless `stored` equals `scope`."
  [stored scope]
  (when-not (= stored scope)
    (throw (ex-info "Store belongs to a different scope" {:kind :scope-mismatch}))))
