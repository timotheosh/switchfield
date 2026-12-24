(ns selfdidactic.timetable.agents
  (:require [clojure.spec.alpha :as s]
            [clojure.string :as str]))

(s/def ::harness keyword?)
(s/def ::model string?)
(s/def ::description string?)
(s/def ::path (s/and string? (complement str/blank?)))
(s/def ::prompt keyword?)
(s/def ::skills (s/coll-of keyword? :kind vector?))

;; Runner keys. A missing :writes is a pipeline problem only with :must-change;
;; otherwise omission grants no writes, just like an empty vector.
(s/def ::writes (s/coll-of string? :kind vector?))
(s/def ::must-change boolean?)
(s/def ::expects #{:findings})
(s/def ::timeout-ms pos-int?)
(s/def ::max-violation-retries nat-int?)

(s/def ::agent (s/keys :req-un [::harness ::model ::prompt]
                       :opt-un [::description ::path ::skills ::writes ::must-change ::expects
                                ::timeout-ms ::max-violation-retries]))

(s/def ::agents (s/map-of keyword? ::agent :min-count 1))
