(ns selfdidactic.datalevin-compat
  "Datalevin 1.2.11 loads Zstd JNI while validating uncompressed connections.
  Keep that optional codec out of the uncompressed path until the upstream fix
  is released. Compressed connections retain Datalevin's own validator."
  (:require [datalevin.constants :as c]
            [datalevin.protocol :as protocol])
  (:import [datalevin.io WireCompression]))

(defn- uncompressed-options
  "Calculate uncompressed wire options without consulting a native codec."
  [opts]
  (let [threshold (get opts :wire-compression-threshold c/*wire-compression-threshold*)
        level (get opts :wire-compression-level c/*wire-compression-level*)
        maximum (get opts :max-message-size WireCompression/DEFAULT_MAX_MESSAGE_SIZE)]
    (when-not (and (integer? threshold) (<= 0 threshold Integer/MAX_VALUE))
      (throw (ex-info "Invalid wire compression threshold" {:value threshold})))
    (when-not (integer? level)
      (throw (ex-info "Invalid wire compression level" {:value level})))
    (when-not (and (integer? maximum) (<= 1 maximum (- Integer/MAX_VALUE c/message-header-size)))
      (throw (ex-info "Invalid maximum wire message size" {:value maximum})))
    {:compression nil :compression-threshold (long threshold)
     :compression-level (int level) :max-message-size (long maximum)}))

(defonce ^:private install
  (delay
    ;; Install once, rather than rebinding shared protocol vars around a
    ;; connection: concurrent clients and UI requests must see a stable policy.
    (alter-var-root #'protocol/client-wire-opts
                    (fn [original]
                      (fn [opts]
                        (if (= :none (get opts :wire-compression :none))
                          (uncompressed-options opts)
                          (original opts)))))))

(defn enable!
  "Install the pinned runtime's uncompressed-client compatibility fix."
  []
  @install
  nil)
