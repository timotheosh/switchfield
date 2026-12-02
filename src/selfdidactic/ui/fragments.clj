(ns selfdidactic.ui.fragments
  "Comment-preserving edits of EDN fragment text, so UI saves are minimal rewrites."
  (:require [rewrite-clj.parser :as p]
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

(defn- move-leaf [from to]
  (fn [zloc _ _ child]
    (when (and child (= :vector (z/tag child)))
      (let [nodes (mapv z/node (take-while some? (iterate z/right (z/down child))))
            n (count nodes)]
        (when (and (< -1 from n) (< -1 to n))
          (let [moved (vec (let [without (into (subvec nodes 0 from) (subvec nodes (inc from)))]
                             (concat (take to without) [(nodes from)] (drop to without))))]
            ;; replace in place so whitespace/comments between elements stay put
            (loop [c (z/down child) [x & more] moved]
              (let [c' (z/replace c x)]
                (if (seq more) (recur (z/right c') more) (z/up (z/up c')))))))))))

(defn apply-op
  "Apply op to EDN source text. Returns {:text s} or {:unsupported reason}."
  [src {:keys [op path value from to]}]
  (let [leaf (case op
               :assoc-in (assoc-leaf value)
               :dissoc-in dissoc-leaf
               :move (move-leaf from to))
        result (when (seq path) (walk (z/of-string src) path leaf))]
    (if result
      {:text (z/root-string result)}
      {:unsupported (str "cannot apply " op " at " (pr-str path))})))
