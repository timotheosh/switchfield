(ns switchfield.ui.dropdown
  (:require [reagent.core :as r]))

(defn- close! [menu focus?]
  (set! (.-open menu) false)
  (when focus? (.focus (.querySelector menu "summary"))))

(defn- key! [event disabled?]
  (let [menu (.closest (.-target event) "details")
        buttons (vec (array-seq (.querySelectorAll menu "button:not(:disabled)")))
        index (.indexOf buttons (.-target event))
        key (.-key event)]
    (cond
      (and disabled? (not= "Tab" key)) (.preventDefault event)

      (= "Tab" key)
      ;; Mouse blur in WebView can have no relatedTarget. Close only after
      ;; keyboard focus leaves, so a mouse-down never swallows selection.
      (js/setTimeout #(when-not (.contains menu (.-activeElement js/document))
                        (close! menu false)) 0)

      (= "Escape" key)
      (do (.preventDefault event) (.stopPropagation event) (close! menu true))

      (and (seq buttons) (#{"ArrowDown" "ArrowUp" "Home" "End"} key))
      (let [n (count buttons)
            next-index (case key
                         "Home" 0
                         "End" (dec n)
                         "ArrowDown" (mod (inc index) n)
                         "ArrowUp" (if (neg? index) (dec n) (mod (dec index) n)))]
        (.preventDefault event)
        (set! (.-open menu) true)
        (.focus (nth buttons next-index))))))

(defn select
  "Controlled, themed dropdown. Options are {:value string :label string
  :disabled boolean}; on-change receives the chosen string. The caller owns
  selection, including placeholders and create-new actions."
  [{:keys [value options on-change disabled aria-label class]}]
  (r/with-let [node (atom nil)
               outside! (fn [event]
                          (when-let [menu @node]
                            (when-not (.contains menu (.-target event))
                              (close! menu false))))
               _ (.addEventListener js/document "click" outside! true)]
    (let [label (or (some #(when (= value (:value %)) (:label %)) options) value "—")]
      [:details.dropdown
       {:class class :data-label aria-label :ref #(reset! node %)
        :on-key-down #(key! % disabled)
        :on-toggle #(when disabled (set! (.. % -currentTarget -open) false))}
       [:summary {:aria-label (str aria-label ": " label)
                  :aria-disabled (boolean disabled) :tab-index (if disabled -1 0)
                  :on-click #(when disabled (.preventDefault %))}
        [:span.dropdown-value label]
        [:span.dropdown-arrow {:aria-hidden true} "▾"]]
       [:div.dropdown-options {:role "group" :aria-label aria-label}
        (for [{option-value :value :keys [label] option-disabled? :disabled} options]
          ^{:key option-value}
          [:button {:type "button" :data-value option-value
                    :disabled (boolean (or disabled option-disabled?))
                    :aria-pressed (= value option-value)
                    :on-click #(when-not (or disabled option-disabled?)
                                 ;; Close before the callback: it may open a dialog
                                 ;; or unmount this field after saving a resource.
                                 (close! (.closest (.-target %) "details") true)
                                 (when (not= value option-value)
                                   (on-change option-value)))}
           label])]])
    (finally (.removeEventListener js/document "click" outside! true))))
