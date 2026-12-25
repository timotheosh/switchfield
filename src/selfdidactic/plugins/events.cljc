(ns selfdidactic.plugins.events
  "Common agent events: maps with a :kind, shared by plugins and the UI."
  (:require [clojure.string :as str]
            #?(:clj [clojure.data.json :as json])))

(defn coalesce
  "Joins adjacent :thought or adjacent :message texts."
  [events]
  (into []
        (comp (partition-by :kind)
              (mapcat (fn [[e :as run]]
                        (if (#{:thought :message} (:kind e))
                          [(assoc e :text (apply str (map :text run)))]
                          run))))
        events))

(defn- non-blank [s]
  (when (and (string? s) (not (str/blank? s))) s))

(defn reply
  "The last non-blank :reply text, else the message texts, else nil. Thoughts and
  raw lines are dropped before joining, so they cannot split a message."
  [events]
  (let [events (remove (comp #{:thought :raw} :kind) events)]
    (or (last (keep #(when (= :reply (:kind %)) (non-blank (:text %))) events))
        (->> (coalesce events)
             (filter #(= :message (:kind %)))
             (map :text)
             (interpose "\n")
             (apply str)
             non-blank))))

#?(:clj
   (defn- line-events [translate line]
     (or (when translate
           (try
             (let [parsed (json/read-str line :key-fn keyword :extra-data-fn json/on-extra-throw)]
               (when (map? parsed)
                 (some-> (translate parsed) vec)))
             (catch Exception _ nil)))
         [{:kind :raw :text line}])))

#?(:clj
   (defn events
     "Translates a harness's line-delimited JSON output. Lines that translate
      can't handle become :raw."
     [translate text]
     (into [] (comp (remove str/blank?)
                    (mapcat #(line-events translate %)))
           (some-> text str/split-lines))))
