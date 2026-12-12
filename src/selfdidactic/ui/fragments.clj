(ns selfdidactic.ui.fragments
  "Comment-preserving edits of EDN fragment text, so UI saves are minimal rewrites."
  (:require [clojure.edn :as edn]
            [rewrite-clj.node :as n]
            [rewrite-clj.parser :as p]
            [rewrite-clj.zip :as z]))

(defn- container? [zloc] (contains? #{:map :vector} (z/tag zloc)))

(defn- child-at
  "Zipper at the value for key (map) or index (vector) k, else nil."
  [zloc k]
  (case (z/tag zloc)
    :map (z/get zloc k)
    :vector (when (int? k)
              (loop [c (z/down zloc) i k]
                (cond (nil? c) nil
                      (zero? i) c
                      :else (recur (z/right c) (dec i)))))))

(defn- walk
  "Descend containers along path; at the last key (or first missing one) call
  (leaf zloc k remaining-keys child). Returns the edited container, or nil
  when the path crosses anything but maps/vectors."
  [zloc [k & ks] leaf]
  (when (container? zloc)
    (let [child (child-at zloc k)]
      (if (and child (seq ks))
        (some-> (walk child ks leaf) z/up)
        (leaf zloc k ks child)))))

(defn- parse [v] (p/parse-string (pr-str v)))

(defn- assoc-leaf [value]
  (fn [zloc k ks child]
    (cond child (z/up (z/replace child (parse value)))
          (= :map (z/tag zloc)) (z/assoc zloc k (parse (if (seq ks) (assoc-in {} ks value) value))))))

(defn- dissoc-leaf [zloc k ks child]
  (cond (not child) zloc
        (seq ks) zloc
        (= :map (z/tag zloc)) (-> child z/remove z/remove z/up)))

(defn- element? [x] (not (or (n/whitespace? x) (n/comment? x))))

(defn- units
  "Index ranges [start end] (inclusive) of each element of the child nodes,
  including its own-line comments above and a same-line trailing comment."
  [nodes]
  (loop [es (filter #(element? (nodes %)) (range (count nodes)))
         from 0, line-start? false, acc []]
    (if-let [e (first es)]
      (let [own (loop [j from, ls? line-start?]
                  (when (< j e)
                    (let [x (nodes j)]
                      (cond (and (n/comment? x) ls?) j
                            (n/comment? x) (recur (inc j) true)
                            (n/linebreak? x) (recur (inc j) true)
                            :else (recur (inc j) ls?)))))
            tail (loop [j (inc e)]
                   (cond (and (< j (count nodes)) (n/whitespace? (nodes j)) (not (n/linebreak? (nodes j)))) (recur (inc j))
                         (and (< j (count nodes)) (n/comment? (nodes j))) j
                         :else e))]
        (recur (rest es) (inc tail) (> tail e) (conj acc [(or own e) tail])))
      acc)))

(defn- move-nodes
  "Reorder elements; each carries its own comments, gaps between stay put."
  [nodes from to]
  (let [us (units nodes) n (count us)]
    (when (and (< -1 from n) (< -1 to n))
      (let [without (into (subvec (vec us) 0 from) (subvec (vec us) (inc from)))
            order (vec (concat (take to without) [(us from)] (drop to without)))
            gaps (map (fn [a b] (subvec nodes a b))
                      (cons 0 (map (comp inc second) us))
                      (concat (map first us) [(count nodes)]))]
        (vec (concat (mapcat (fn [gap [s e]] (concat gap (subvec nodes s (inc e)))) gaps order)
                     (last gaps)))))))

(defn- move-leaf [from to]
  (fn [zloc _ _ child]
    (when (and child (= :vector (z/tag child)))
      (when-let [nodes (move-nodes (vec (n/children (z/node child))) from to)]
        (z/up (z/replace child (n/replace-children (z/node child) nodes)))))))

(defn- round-trips? [v]
  (try (= v (edn/read-string (pr-str v))) (catch Exception _ false)))

(defn apply-op
  "Apply op to EDN source text. Returns {:text s} or {:unsupported reason}."
  [src {:keys [op path value from to]}]
  (let [leaf (case op
               :assoc-in (assoc-leaf value)
               :dissoc-in dissoc-leaf
               :move (move-leaf from to))
        result (when (and (seq path) (or (not= op :assoc-in) (round-trips? value)))
                 (walk (z/of-string src) path leaf))]
    (if result
      {:text (z/root-string result)}
      {:unsupported (str "cannot apply " op " at " (pr-str path))})))
