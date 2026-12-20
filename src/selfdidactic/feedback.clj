(ns selfdidactic.feedback
  "Calculations for pending findings and a group's single routing decision."
  (:require [selfdidactic.pipeline :as pipeline]))

(defn pending-for [pending step]
  (filterv #(= step (:target %)) pending))

(defn acknowledge
  "Remove only the findings attached to a successful interval."
  [pending attached]
  (let [ids (set (map :id attached))]
    (filterv #(not (contains? ids (:id %))) pending)))

(defn findings
  "Turn a redirecting result into findings identified by source and position.
  Sequential verdicts contain individual findings; other verdicts are one fact."
  [steps {:keys [interval step verdict step-status restored?]}]
  (when (and (= :redirect step-status) (not restored?))
    (let [definition (nth steps step)
          target (pipeline/redirect-target steps step definition)]
      (mapv (fn [position value]
              {:id [interval position] :source interval :position position
               :from (pipeline/step-label definition) :target target :value value})
            (range) (if (sequential? verdict) verdict [verdict])))))

(defn complete
  "A rolled-back or failed execution cannot acknowledge input or publish output."
  [pending attached steps entry]
  (let [success? (and (#{:ok :redirect} (:step-status entry))
                      (not (:restored? entry)))
        remaining (if success? (acknowledge pending attached) pending)
        published (if success? (findings steps entry) [])
        known (set (map :id remaining))]
    (into remaining (remove #(contains? known (:id %)) published))))

(defn routing
  "Calculate one redirect and charge every reporting reviewer, or exhaustion.
  Call only after the group's normal failure/violation checks have passed."
  [steps redirects entries]
  (let [reporters (filterv #(= :redirect (:step-status %)) entries)
        exhausted (first (filter #(>= (get redirects (:step %) 0)
                                      (pipeline/redirect-max (nth steps (:step %))))
                                 reporters))]
    (cond
      exhausted {:exhausted (:step exhausted)}
      (seq reporters)
      {:target (apply min (map #(pipeline/redirect-target steps (:step %) (nth steps (:step %)))
                               reporters))
       :redirects (reduce #(update %1 (:step %2) (fnil inc 0)) redirects reporters)
       :sources (mapv :step reporters)})))
