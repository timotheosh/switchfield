(ns selfdidactic.redact
  "Redaction calculations for anything that leaves the process as text:
  exception messages (causes included), CLI output, displayed config, UI
  replies and logs. Two kinds of secret are removed: URI user info
  (`scheme://user:pass@host`, any scheme, including `jdbc:postgresql://`),
  password-like query or property values, and any literal secret the caller
  knows (for example the resolved database password)."
  (:require [clojure.string :as str]
            [clojure.walk :as walk]))

(def placeholder "<redacted>")

(def ^:private userinfo-re #"(?i)([a-z][a-z0-9+.\-]*://)[^/\s@]*@")
(def ^:private kv-re #"(?i)\b(password|passwd|pwd|passphrase|secret|token)=[^&\s;,)\"']*")

(def ^:private secret-keys
  "Config or data keys whose values are never displayed."
  #{:password :password_command :passwd :secret :token})

(defn text
  "Calculate `s` with URI user info, password-like `k=v` values and each literal
  in `secrets` replaced. Non-strings pass through."
  ([s] (text s nil))
  ([s secrets]
   (if-not (string? s)
     s
     (let [scrubbed (-> s
                        (str/replace userinfo-re (str "$1" placeholder "@"))
                        (str/replace kv-re (str "$1=" placeholder)))]
       (reduce (fn [acc secret] (str/replace acc secret placeholder))
               scrubbed
               (filter #(and (string? %) (not (str/blank? %))) secrets))))))

(defn data
  "Calculate `x` with every string redacted by `text` and the value of every
  secret-named key replaced."
  ([x] (data x nil))
  ([x secrets]
   (walk/postwalk
    (fn [v]
      (cond
        (string? v) (text v secrets)
        (map-entry? v) (if (contains? secret-keys (key v)) [(key v) placeholder] v)
        :else v))
    x)))

(defn message
  "Calculate the redacted message of `t`, or its class name when it has none."
  ([t] (message t nil))
  ([^Throwable t secrets]
   (text (or (ex-message t) (.getName (class t))) secrets)))

(defn throwable
  "Calculate a copy of `t` whose message, data and every cause are redacted.
  Stack traces are kept, so the copy is safe to log or print."
  ([t] (throwable t nil))
  ([^Throwable t secrets]
   (when t
     (let [copy (ex-info (message t secrets)
                         (data (or (ex-data t) {}) secrets)
                         (throwable (ex-cause t) secrets))]
       (.setStackTrace copy (.getStackTrace t))
       copy))))
