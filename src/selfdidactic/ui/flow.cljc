(ns selfdidactic.ui.flow
  "Pure layout of the pipeline flow diagram shown beside the editor: node
  boxes, branch/converge paths for concurrent steps, and redirect paths.
  Portable clj/cljs; the view only draws what this returns."
  (:require [selfdidactic.ui.model :as model]))

(def ^:private width 264)
(def ^:private node-h 26)
(def ^:private gap 28)   ; vertical room for arrows between groups
(def ^:private pad 8)
(def ^:private lane 10)  ; horizontal room per redirect path
(def ^:private char-w 6.0)

(defn- base-name [{:keys [agent command]}]
  (if agent
    (name agent)
    (or (some-> (or (:argv command) (:args command)) first str) "command")))

(defn step-names
  "A display name per step: the agent (or the command) it runs. Steps that
  share a name are told apart as \"name (1)\", \"name (2)\"."
  [steps]
  (let [bases (mapv base-name steps)
        freq  (frequencies bases)]
    (loop [[b & more] bases seen {} out []]
      (if (nil? b)
        out
        (let [n (inc (get seen b 0))]
          (recur more (assoc seen b n) (conj out (if (> (freq b) 1) (str b " (" n ")") b))))))))

(defn- r1 [x] (/ (Math/round (* 10.0 x)) 10.0))

(defn- clip [s w]
  (let [n (max 3 (int (/ (- w 8) char-w)))]
    (if (> (count s) n) (str (subs s 0 (dec n)) "…") s)))

(defn layout
  "{:w :h :nodes [{:i :label :text :x :y :w :h}] :edges [path-d] :redirects [path-d]}.
  Edges branch from the previous group's steps to the next group's and
  converge again, so concurrent steps read as parallel paths."
  [steps]
  (let [names  (step-names steps)
        groups (model/steps->layout steps)
        redirs (model/redirect-edges steps)
        right  (if (seq redirs) (+ pad 6 (* lane (count redirs))) pad)
        cw     (- width pad right)
        nodes  (vec (mapcat
                     (fn [g {:keys [members]}]
                       (let [n (count members)
                             w (if (= 1 n) (min cw 170) (/ (- cw (* 8 (dec n))) n))
                             x0 (if (= 1 n) (+ pad (/ (- cw w) 2)) pad)
                             y (+ pad (* g (+ node-h gap)))]
                         (map-indexed (fn [k {:keys [index]}]
                                        {:i index :label (names index) :text (clip (names index) w)
                                         :x (r1 (+ x0 (* k (+ w 8)))) :y y :w (r1 w) :h node-h})
                                      members)))
                     (range) groups))
        by-i   (into {} (map (juxt :i identity)) nodes)
        cx     #(+ (:x %) (/ (:w %) 2))
        edges  (vec (for [[a b] (partition 2 1 groups)
                          p (:members a) m (:members b)
                          :let [p (by-i (:index p)) m (by-i (:index m))
                                mid (+ (:y p) node-h (/ gap 2))]]
                      (str "M" (r1 (cx p)) "," (+ (:y p) node-h) " V" mid " H" (r1 (cx m)) " V" (:y m))))
        redirects (vec (map-indexed
                        (fn [k {:keys [from to]}]
                          (let [f (by-i from) t (by-i to)
                                lx (+ pad cw 6 (* lane k))
                                cy #(+ (:y %) (/ node-h 2))]
                            (str "M" (r1 (+ (:x f) (:w f))) "," (cy f) " H" lx " V" (cy t)
                                 " H" (r1 (+ (:x t) (:w t) 2)))))
                        redirs))]
    {:w width
     :h (+ (* 2 pad) (* (count groups) node-h) (* (max 0 (dec (count groups))) gap))
     :nodes nodes :edges edges :redirects redirects}))
