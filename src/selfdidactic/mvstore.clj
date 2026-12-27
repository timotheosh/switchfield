(ns selfdidactic.mvstore
  "Local JVM storage for Switchfield's Datalevin datoms.
  One immutable snapshot is committed and synced per state transaction.
  Queries use Datalevin's collection source; native Store optimizations are unused."
  (:require [clojure.java.io :as io]
            [datalevin.constants :as c]
            [datalevin.db :as db]
            [datalevin.datom :as d]
            [datalevin.interface :as i]
            [datalevin.storage.schema :as schemas]
            [taoensso.nippy :as nippy])
  (:import [org.h2.mvstore MVStore MVStore$Builder MVMap]))

(declare dispatch)

(defonce ^:private access-lock (Object.))

;; Datalevin DB views require IStore. Fail explicitly for native-only APIs.
(defmacro define-store []
  `(deftype ~'MVBackend [~'engine ~'data ~'state ~'closed ~'path]
     datalevin.interface/IStore
     ~@(for [[name sig] (:sigs i/IStore) args (:arglists sig)]
         `(~(symbol (clojure.core/name name)) ~args
            (dispatch ~(first args) ~(keyword name) [~@(rest args)])))))

(define-store)

(defn store? [x] (instance? MVBackend x))

(defn snapshot [^MVBackend s] @(.-state s))

;; Calculations below consume explicit immutable snapshots, never live storage.
(defn- facts [state] (mapv #(apply d/datom %) (:datoms state)))

(defn- equivalent? [a b] (d/value-equal? a b))

(defn- matches [state e a v]
  (filterv #(and (or (nil? e) (= e (:e %)))
                (or (nil? a) (= a (:a %)))
                (or (nil? v) (equivalent? v (:v %)))) (facts state)))

(defn- value-cmp [a b]
  (cond (= a b) 0
        (= a c/v0) -1 (= b c/v0) 1
        (= a c/vmax) 1 (= b c/vmax) -1
        :else (d/nil-cmp a b)))

(defn- ordered [schema index xs]
  (let [cmp (fn [x y]
              (let [e #(compare (:e x) (:e y))
                    a #(compare (get-in schema [(:a x) :db/aid])
                                (get-in schema [(:a y) :db/aid]))
                    v #(value-cmp (:v x) (:v y))]
                (or (some #(let [n (%)] (when-not (zero? n) n))
                          (if (= :eav index) [e a v] [a v e])) 0)))]
    (vec (sort cmp xs))))

(defn- within? [schema low high datom]
  (let [aid #(get-in schema [% :db/aid])
        a (aid (:a datom)) la (if (:a low) (aid (:a low)) c/a0)
        ha (if (:a high) (aid (:a high)) c/amax)]
    (and a la ha (<= (:e low) (:e datom) (:e high)) (<= la a ha)
         (or (< la a) (nil? (:v low)) (not (neg? (value-cmp (:v datom) (:v low)))))
         (or (< a ha) (nil? (:v high)) (not (pos? (value-cmp (:v datom) (:v high))))))))

(defn- range-facts [state index low high]
  (ordered (:schema state) index
           (filter #(within? (:schema state) low high %) (facts state))))

(defn- add-schema [state patch]
  (reduce-kv
    (fn [state attr props]
      (let [old (get-in state [:schema attr])
            aid (or (:db/aid old) (:max-aid state))
            props (assoc props :db/aid aid)]
        (if (= old props)
          state
          (-> state
              (assoc-in [:schema attr] props)
              (update :max-aid max (inc aid))
              (update :revision inc)))))
    state (schemas/prepare-schema-update (:schema state) patch)))

;; Actions keep durable writes at the storage boundary.
(defn- commit! [^MVBackend s]
  (.put ^MVMap (.-data s) "snapshot" (nippy/fast-freeze (snapshot s)))
  (.commit ^MVStore (.-engine s))
  (.sync ^MVStore (.-engine s)))

(defn atomic! [^MVBackend s f]
  (locking (.-engine s)
    (let [before (snapshot s)]
      (try
        (let [result (f)] (commit! s) result)
        (catch Throwable t
          (.rollback ^MVStore (.-engine s))
          (reset! (.-state s) before)
          (throw t))))))

;; Calculate the next snapshot before committing it.
(defn- apply-datoms [state datoms]
  (let [next-state
        (reduce
          (fn [state datom]
            (let [e (:e datom) a (:a datom) v (:v datom)
                  state (if (or (get-in state [:schema a]) (not (d/datom-added datom)))
                          state (add-schema state {a {}}))
                  others (filterv #(not (and (= e (nth % 0)) (= a (nth % 1))
                                             (equivalent? v (nth % 2)))) (:datoms state))]
              (-> state
                  (assoc :datoms (cond-> others (d/datom-added datom)
                                  (conj [e a v (d/datom-tx datom)])))
                  (update :max-eid max e)))) state datoms)]
    (-> next-state (update :max-tx inc) (update :modified inc))))

(defn dispatch [^MVBackend s op args]
  (locking (.-engine s)
    (let [state (snapshot s) [a b c d] args]
      (when (and @(.-closed s) (not (#{:closed? :close :dir :db-name} op)))
        (throw (ex-info "MVStore backend is closed" {:operation op})))
      (case op
        :opts (:opts state)
        :assoc-opt (do (swap! (.-state s) assoc-in [:opts a] b) b)
        :assoc-opts (do (swap! (.-state s) update :opts merge a) (:opts (snapshot s)))
        :dir (.-path s)
        :db-name (.-path s)
        :close (when-not @(.-closed s)
                 (.close ^MVStore (.-engine s))
                 (reset! (.-closed s) true))
        :closed? @(.-closed s)
        :last-modified (:modified state)
        :max-gt (:max-gt state)
        :advance-max-gt (:max-gt (swap! (.-state s) update :max-gt inc))
        :max-tx (:max-tx state)
        :advance-max-tx (:max-tx (swap! (.-state s) update :max-tx inc))
        :max-aid (:max-aid state)
        :schema (:schema state)
        :schema-snapshot {:schema (:schema state) :revision (:revision state)}
        :rschema (schemas/schema->rschema (:schema state))
        :attrs (into {} (map (fn [[k v]] [(:db/aid v) k])) (:schema state))
        :set-schema (if (some some? (rest args))
                      (throw (ex-info "Schema deletion/rename/revision checks are unsupported" {}))
                      (let [updated (add-schema state a)]
                        (when-not (= state updated)
                          (atomic! s #(reset! (.-state s) updated)))
                        (:schema updated)))
        :swap-attr (let [old (get-in state [:schema a] {:db/aid (:max-aid state)})
                         props (apply b old (remove nil? (drop 2 args)))]
                     (swap! (.-state s) add-schema {a props})
                     (get-in (snapshot s) [:schema a]))
        :init-max-eid (:max-eid state)
        :datom-count (count (:datoms state))
        :load-datoms (do (swap! (.-state s) apply-datoms a) nil)
        :fetch (matches state (:e a) (:a a) (:v a))
        :populated? (boolean (seq (range-facts state a b c)))
        :size (count (range-facts state a b c))
        :e-size (count (matches state a nil nil))
        :a-size (count (matches state nil a nil))
        :v-size (count (filter #(contains? ((i/rschema s) :db.type/ref) (:a %)) (matches state nil nil a)))
        :av-size (count (matches state nil a b))
        :av-range-size (count (filter #(and (not (neg? (value-cmp (:v %) b)))
                                            (not (pos? (value-cmp (:v %) c)))) (matches state nil a nil)))
        :cardinality (count (distinct (map :v (matches state nil a nil))))
        (:start-sampling :stop-sampling) nil
        :head (first (range-facts state a b c))
        :tail (last (range-facts state a c b))
        :slice (vec (take (or d Long/MAX_VALUE) (range-facts state a b c)))
        :rslice (vec (take (or d Long/MAX_VALUE) (reverse (range-facts state a c b))))
        :e-datoms (ordered (:schema state) :eav (matches state a nil nil))
        :e-first-datom (first (i/e-datoms s a))
        :av-datoms (ordered (:schema state) :ave (matches state nil a b))
        :av-first-datom (first (i/av-datoms s a b))
        :ea-first-datom (first (ordered (:schema state) :eav (matches state a b nil)))
        :ea-first-v (:v (i/ea-first-datom s a b))
        :av-first-e (:e (i/av-first-datom s a b))
        :v-datoms (filterv #(contains? ((i/rschema s) :db.type/ref) (:a %)) (matches state nil nil a))
        :size-filter (count (filter b (range-facts state a c d)))
        :head-filter (first (filter b (range-facts state a c d)))
        :tail-filter (last (filter b (range-facts state a d c)))
        :slice-filter (filterv b (range-facts state a c d))
        :rslice-filter (vec (reverse (filter b (range-facts state a d c))))
        (throw (ex-info "Unsupported Switchfield MVStore operation" {:operation op :arguments args}))))))

(def ^:private initial-state
  {:format-version 1 :schema c/implicit-schema :max-aid (count c/implicit-schema)
   :datoms [] :max-eid c/e0 :max-tx c/tx0 :max-gt c/g0
   :revision 0 :modified 0 :opts {:backend :mvstore :cache-limit 0}})

(defn- open [dir schema]
  (let [path (.getCanonicalPath (io/file dir))]
    (when (.exists (io/file path "data.mdb"))
      (throw (ex-info "This branch has Datalevin history; migrate or move db/ before selecting MVStore"
                      {:kind :state-backend-mismatch :path path})))
    (.mkdirs (io/file path))
    (let [engine (-> (MVStore$Builder.) (.fileName (str (io/file path "state.mv.db")))
                     (.autoCommitDisabled) (.open))]
      (try
        (let [data (.openMap engine "state")
              initial (if-let [bytes (.get data "snapshot")] (nippy/fast-thaw bytes) initial-state)
              _ (when-not (= 1 (:format-version initial))
                  (throw (ex-info "Unsupported MVStore state format" {:kind :invalid-state-format})))
              store (MVBackend. engine data (atom initial) (atom false) path)]
          (i/set-schema store schema)
          store)
        (catch Throwable error (.closeImmediately engine) (throw error))))))

(defn call-with-conn
  "Serialize complete read/modify/write actions, including open and close.
  MVStore's file lock also prevents another process from opening the same file."
  [dir schema f]
  (locking access-lock
    (let [store (open dir schema)]
      (try
        (let [connection (atom (db/new-db store))]
          (try (f connection) (finally (db/close-db @connection))))
        (finally (when-not (i/closed? store) (i/close store)))))))

(defn query-data
  "Read a collection source for Datalevin Datalog, avoiding its native Store planner."
  [database]
  (:datoms (snapshot (:store database))))

(defn transact!
  "Prepare real Datalevin transactions and publish only after commit and sync."
  [connection forms]
  (let [store (:store @connection)
        report (atomic! store
                 (fn []
                   (let [before @connection
                         initial (db/->TxReport before (db/transfer before store) [] {} nil)
                         prepared (db/prepare-local-tx-data initial forms)]
                     (assoc prepared :db-after
                            (db/commit-prepared-tx-data!
                              (:db-after prepared) (:tx-data prepared) prepared)))))]
    (reset! connection (:db-after report))
    report))
