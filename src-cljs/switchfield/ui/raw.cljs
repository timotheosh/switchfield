(ns switchfield.ui.raw
  (:require [cljs.pprint :as pp]
            [cljs.reader :as reader]
            [clojure.string :as str]
            [reagent.core :as r]
            [switchfield.ui.state :as state]))

(defonce selected (r/atom nil))

(defn- pretty
  "Pretty-printed text for display. Text with comments is left as written, since
  printing would drop them; so is anything the reader can't parse."
  [text]
  (if (or (str/includes? text ";") (str/blank? text))
    text
    (try (str/trim (with-out-str (binding [pp/*print-right-margin* 80] (pp/pprint (reader/read-string text)))))
         (catch :default _ text))))

(defn raw [{:keys [fragments problems lock]}]
  (let [off? (= :running (:state lock))
        sel  (or (some #(when (= @selected (:file %)) %) fragments) (first fragments))
        el   (atom nil)]
    [:div
     [:div.row
      (for [{:keys [file dir error]} fragments]
        ^{:key file} [:button {:disabled (= file (:file sel)) :on-click #(reset! selected file)}
                      file " " [:span.badge (name dir)] (when error " (unparseable)")])]
     (when sel
       [:div
        (when (:error sel) [:div.error (:error sel)])
        ;; keyed by text: re-seeds when the saved text changes, keeps typing on a rejected save
        ^{:key (str (:file sel) (hash (:text sel)))}
        [:textarea {:disabled off? :rows 24 :style {:width "100%" :font-family "monospace"}
                    :default-value (pretty (:text sel)) :ref #(reset! el %)}]
        [:div.row [:button {:disabled off?
                            :on-click #(state/post-view! "/api/save" {:file (:file sel) :text (.-value @el)})}
                   "Save"]]])
     (for [[i p] (map-indexed vector problems)] ^{:key i} [:div.problem (pr-str p)])]))
