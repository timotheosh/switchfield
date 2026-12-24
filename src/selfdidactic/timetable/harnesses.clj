(ns selfdidactic.timetable.harnesses
  (:require [clojure.spec.alpha :as s]
            [clojure.string :as str]))

(s/def ::command string?)

;; The program to run instead of :command; set on a built-in harness (in your
;; own timetable file) to point it at an installed tool without redefining it.
(s/def ::path (s/and string? (complement str/blank?)))

(s/def ::extra-params (s/coll-of string? :kind vector?))

;; :exit-codes names this harness's exit codes ({137 :oom-killed}); it extends
;; and overrides the plugin's defaults.
;; s/keys is open: harness/plugin-specific keys pass through.
(s/def ::exit-codes (s/map-of nat-int? keyword?))

(s/def ::harness (s/keys :req-un [::command] :opt-un [::path ::extra-params ::exit-codes]))

(s/def ::harnesses (s/map-of keyword? ::harness :min-count 1))
