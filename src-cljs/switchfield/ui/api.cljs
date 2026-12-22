(ns switchfield.ui.api
  (:require [cljs.reader :as reader]))

(defonce ^:private pending-writes (atom {}))

(defn await-writes!
  "Wait for writes started by a field blur or draft flush before native close."
  []
  (if (seq @pending-writes)
    (-> (js/Promise.all (to-array (vals @pending-writes)))
        (.then (fn [_] (await-writes!))))
    (js/Promise.resolve nil)))

(defn- read-edn [resp]
  (.then (.text resp)
         (fn [text]
           (if (.-ok resp)
             (reader/read-string text)
             (throw (ex-info "HTTP error"
                             {:status (.-status resp)
                              :body   (try (reader/read-string text)
                                           (catch :default _ text))}))))))

(defn get! [path]
  (.then (js/fetch path) read-edn))

(defn post! [path body]
  (let [id (gensym "write")
        opts #js {:method  "POST"
                  :headers #js {"Content-Type" "application/edn"}
                  :body    (pr-str body)}]
    (when (= path "/api/draft") (set! (.-keepalive opts) true)) ; lets the page-hide flush outlive unload
    (let [request (-> (.then (js/fetch path opts) read-edn)
                      (.finally #(swap! pending-writes dissoc id)))]
      (swap! pending-writes assoc id request)
      request)))
