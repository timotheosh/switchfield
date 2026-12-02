(ns switchfield.ui.api
  (:require [cljs.reader :as reader]))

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
  (.then (js/fetch path #js {:method  "POST"
                             :headers #js {"Content-Type" "application/edn"}
                             :body    (pr-str body)})
         read-edn))
