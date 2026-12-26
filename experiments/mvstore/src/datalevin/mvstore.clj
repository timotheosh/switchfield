(ns datalevin.mvstore
  "Experimental IStore implementation: JVM datom scans and one atomic MVStore snapshot.
  This deliberately tests semantics, not an LMDB-compatible file format or performance."
  (:require [clojure.java.io :as io]
            [datalevin.constants :as c]
            [datalevin.datom :as d]
            [datalevin.interface :as i]
            [datalevin.storage.schema :as schemas]
            [taoensso.nippy :as nippy])
  (:import [org.h2.mvstore MVStore MVStore$Builder MVMap]
           [java.util ArrayList]))

(declare dispatch)

(def observed-operations (atom #{}))

(defmacro define-store []
  `(deftype ~'MVBackend [~'engine ~'data ~'state ~'closed ~'path]
     datalevin.interface/IStore
     ~@(for [[name sig] (:sigs i/IStore) args (:arglists sig)]
         `(~(symbol (clojure.core/name name)) ~args
            (dispatch ~(first args) ~(keyword name) [~@(rest args)])))))

(define-store)

(defn store? [x] (instance? MVBackend x))
(defn snapshot [^MVBackend s] @(.-state s))
(defn- facts [s] (mapv #(apply d/datom %) (:datoms (snapshot s))))
(defn- equivalent? [a b] (d/value-equal? a b))
(defn- matches [s e a v]
  (filterv #(and (or (nil? e) (= e (:e %)))
                (or (nil? a) (= a (:a %)))
                (or (nil? v) (equivalent? v (:v %)))) (facts s)))
(defn- value-cmp [a b]
  (cond (= a b) 0
        (= a c/v0) -1 (= b c/v0) 1
        (= a c/vmax) 1 (= b c/vmax) -1
        :else (d/nil-cmp a b)))
(defn- ordered [s index xs]
  (let [schema (:schema (snapshot s))
        cmp (fn [x y]
              (let [e #(compare (:e x) (:e y))
                    a #(compare (get-in schema [(:a x) :db/aid])
                                (get-in schema [(:a y) :db/aid]))
                    v #(value-cmp (:v x) (:v y))]
                (or (some #(let [n (%)] (when-not (zero? n) n))
                          (if (= :eav index) [e a v] [a v e])) 0)))]
    (vec (sort cmp xs))))
(defn- within? [s low high datom]
  (let [schema (:schema (snapshot s))
        aid #(get-in schema [% :db/aid])
        a (aid (:a datom)) la (if (:a low) (aid (:a low)) c/a0)
        ha (if (:a high) (aid (:a high)) c/amax)]
    (and a la ha (<= (:e low) (:e datom) (:e high)) (<= la a ha)
         (or (< la a) (nil? (:v low)) (not (neg? (value-cmp (:v datom) (:v low)))))
         (or (< a ha) (nil? (:v high)) (not (pos? (value-cmp (:v datom) (:v high))))))))
(defn- range-facts [s index low high]
  (ordered s index (filter #(within? s low high %) (facts s))))
(defn- add-schema [state patch]
  (reduce-kv
    (fn [state attr props]
      (let [old (get-in state [:schema attr])
            aid (or (:db/aid old) (:max-aid state))]
        (-> state
            (assoc-in [:schema attr] (assoc (merge old props) :db/aid aid))
            (update :max-aid max (inc aid))
            (update :revision inc))))
    state (schemas/prepare-schema-update (:schema state) patch)))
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
(defn- load! [^MVBackend s datoms]
  (swap! (.-state s)
    (fn [state]
      (let [next (reduce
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
        (-> next (update :max-tx inc) (update :modified inc)))))
  nil)
(defn- v-in-ranges? [value ranges]
  (or (nil? ranges)
      (some (fn [[[lo-kind lo] [hi-kind hi]]]
              (let [lc (value-cmp value lo) hc (value-cmp value hi)]
                (and (if (= :closed lo-kind) (not (neg? lc)) (pos? lc))
                     (if (= :closed hi-kind) (not (pos? hc)) (neg? hc))))) ranges)))
(defn- tuples [s attr ranges pred get-v?]
  (ArrayList.
    ^java.util.Collection
    (mapv #(object-array (if get-v? [(:e %) (:v %)] [(:e %)]))
          (filter #(and (v-in-ranges? (:v %) ranges) (or (nil? pred) (pred (:v %))))
                  (ordered s :ave (matches s nil attr nil))))))
(defn- scan-tuples [s in eid-index attrs-v]
  (let [attrs-v (sort-by #(get-in (snapshot s) [:schema (first %) :db/aid]) attrs-v)]
    (ArrayList.
      ^java.util.Collection
      (vec (mapcat
             (fn [row]
               (reduce
                 (fn [rows [attr {:keys [pred skip? fidx]}]]
                   (mapcat (fn [out]
                             (for [datom (matches s (aget ^objects row eid-index) attr nil)
                                   :let [v (:v datom)]
                                   :when (and (or (nil? pred) (pred v))
                                              (or (nil? fidx) (equivalent? v (aget ^objects row (int fidx)))))]
                               (if skip? out (object-array (conj (vec out) v))))) rows))
                 [row] attrs-v)) in)))))

(defn dispatch [^MVBackend s op args]
  (swap! observed-operations conj op)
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
        :close (when (compare-and-set! (.-closed s) false true) (.close ^MVStore (.-engine s)))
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
                      (throw (ex-info "Schema deletion/rename/revision checks are outside the experiment" {}))
                      (atomic! s #(do (swap! (.-state s) add-schema a) (:schema (snapshot s)))))
        :swap-attr (let [old (get-in state [:schema a] {:db/aid (:max-aid state)})
                         props (apply b old (remove nil? (drop 2 args)))]
                     (swap! (.-state s) add-schema {a props})
                     (get-in (snapshot s) [:schema a]))
        :init-max-eid (:max-eid state)
        :datom-count (count (:datoms state))
        :load-datoms (load! s a)
        :fetch (matches s (:e a) (:a a) (:v a))
        :populated? (boolean (seq (range-facts s a b c)))
        :size (count (range-facts s a b c))
        :e-size (count (matches s a nil nil))
        :a-size (count (matches s nil a nil))
        :v-size (count (filter #(contains? ((i/rschema s) :db.type/ref) (:a %)) (matches s nil nil a)))
        :av-size (count (matches s nil a b))
        :av-range-size (count (filter #(and (not (neg? (value-cmp (:v %) b)))
                                            (not (pos? (value-cmp (:v %) c)))) (matches s nil a nil)))
        :cardinality (count (distinct (map :v (matches s nil a nil))))
        :default-ratio (let [n (i/cardinality s a)] (if (zero? n) 0.0 (/ (double (i/a-size s a)) n)))
        :e-sample (tuples s a nil nil false)
        (:start-sampling :stop-sampling) nil
        :head (first (range-facts s a b c))
        :tail (last (range-facts s a c b))
        :slice (vec (take (or d Long/MAX_VALUE) (range-facts s a b c)))
        :rslice (vec (take (or d Long/MAX_VALUE) (reverse (range-facts s a c b))))
        :e-datoms (ordered s :eav (matches s a nil nil))
        :e-first-datom (first (i/e-datoms s a))
        :av-datoms (ordered s :ave (matches s nil a b))
        :av-first-datom (first (i/av-datoms s a b))
        :ea-first-datom (first (ordered s :eav (matches s a b nil)))
        :ea-first-v (:v (i/ea-first-datom s a b))
        :av-first-e (:e (i/av-first-datom s a b))
        :v-datoms (filterv #(contains? ((i/rschema s) :db.type/ref) (:a %)) (matches s nil nil a))
        :size-filter (count (filter b (range-facts s a c d)))
        :head-filter (first (filter b (range-facts s a c d)))
        :tail-filter (last (filter b (range-facts s a d c)))
        :slice-filter (filterv b (range-facts s a c d))
        :rslice-filter (vec (reverse (filter b (range-facts s a d c))))
        :ave-tuples-list (tuples s a b c d)
        :sample-ave-tuples-list (tuples s a c d (nth args 4))
        :eav-scan-v-list (scan-tuples s a b c)
        :val-eq-scan-e-list (ArrayList. ^java.util.Collection
                            (vec (mapcat (fn [row]
                                           (for [datom (matches s nil c (aget ^objects row b))]
                                             (object-array (conj (vec row) (:e datom))))) a)))
        :val-eq-filter-e-list (ArrayList. ^java.util.Collection
                              (vec (filter (fn [row] (seq (matches s (aget ^objects row d) c (aget ^objects row b)))) a)))
        (throw (ex-info "Unsupported experimental MVStore operation" {:operation op :arguments args}))))))

(defn open [dir schema opts]
  (let [path (.getCanonicalPath (io/file dir))
        _ (when (.exists (io/file path "data.mdb"))
            (throw (ex-info "Experiment refuses existing LMDB data" {:path path})))
        _ (.mkdirs (io/file path))
        engine (-> (MVStore$Builder.) (.fileName (str (io/file path "state.mv.db")))
                   (.autoCommitDisabled) (.open))
        data (.openMap engine "state")
        initial (if-let [bytes (.get data "snapshot")]
                  (nippy/fast-thaw bytes)
                  {:schema c/implicit-schema :max-aid (count c/implicit-schema)
                   :datoms [] :max-eid c/e0 :max-tx c/tx0 :max-gt c/g0
                   :revision 0 :modified 0 :opts {:backend :mvstore-experiment :cache-limit 0}})
        store (MVBackend. engine data (atom (update initial :opts merge opts)) (atom false) path)]
    (i/set-schema store (or schema {}))
    store))
