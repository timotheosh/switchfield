(ns switchfield.ui.core
  (:require [clojure.string :as str]
            [reagent.core :as r]
            [reagent.dom.client :as rdc]
            [selfdidactic.ui.desktop-model :as desktop-model]
            [switchfield.ui.api :as api]
            [switchfield.ui.help :as help]
            [switchfield.ui.panels :as panels]
            [switchfield.ui.pipelines :as pipelines]
            [switchfield.ui.raw :as raw]
            [switchfield.ui.run :as run]
            [switchfield.ui.state :as state]
            [switchfield.ui.wizard :as wizard]))

(def tabs [[:pipelines "Pipelines"] [:agents "Agents"]
           [:prompts "Prompts"] [:skills "Skills"] [:harnesses "Harnesses"] [:raw "Raw EDN"]
           [:help "Help"]])

(def ^:private theme-key "switchfield-theme")

(defonce ^:private selected-theme
  (r/atom (desktop-model/theme-choice
           (try (.getItem js/localStorage theme-key) (catch :default _ nil)))))
(defonce ^:private desktop-system-theme (atom nil))
(defonce ^:private project-picker-available? (r/atom false))
(defonce ^:private initial-load (atom nil))

(defn- apply-theme! []
  (let [t @selected-theme
        effective (if @desktop-system-theme
                    (desktop-model/effective-theme t @desktop-system-theme)
                    (when (#{"light" "dark"} t) t))]
    (if effective
      (set! (.. js/document -documentElement -dataset -theme) effective)
      (js-delete (.. js/document -documentElement -dataset) "theme"))))

(defn- set-theme! [t]
  (reset! selected-theme (desktop-model/theme-choice t))
  (apply-theme!)
  ;; WebView may have no usable local-storage directory. Desktop preferences
  ;; are saved by the host and do not depend on the server's temporary port.
  (try
    (if (= "system" @selected-theme)
      (.removeItem js/localStorage theme-key)
      (.setItem js/localStorage theme-key @selected-theme))
    (catch :default _ nil))
  (when-let [host (aget js/window "switchfieldDesktopHost")]
    (try (js-invoke host "saveTheme" @selected-theme)
         (catch :default error (state/fail! error)))))

(def ^:private theme-options
  [["system" "System"] ["light" "Light"] ["dark" "Dark"]])

(defn- close-theme! [menu focus?]
  (set! (.-open menu) false)
  (when focus? (.focus (.querySelector menu "summary"))))

(defn- theme-key! [event]
  (let [menu (.closest (.-target event) "details")
        buttons (vec (array-seq (.querySelectorAll menu "button")))
        index (.indexOf buttons (.-target event))
        key (.-key event)]
    (cond
      (= "Tab" key)
      ;; Wait for keyboard focus to move. WebView can blur the summary with
      ;; no relatedTarget on mouse-down; closing on blur would swallow clicks.
      (js/setTimeout #(when-not (.contains menu (.-activeElement js/document))
                        (close-theme! menu false)) 0)

      (= "Escape" key)
      (do (.preventDefault event) (close-theme! menu true))

      (#{"ArrowDown" "ArrowUp" "Home" "End"} key)
      (let [n (count buttons)
            next-index (case key
                         "Home" 0
                         "End" (dec n)
                         "ArrowDown" (mod (inc index) n)
                         "ArrowUp" (if (neg? index) (dec n) (mod (dec index) n)))]
        (.preventDefault event)
        (set! (.-open menu) true)
        (.focus (nth buttons next-index))))))

(defn- theme-select []
  (r/with-let [node (atom nil)
               outside! (fn [event]
                          (when-let [menu @node]
                            (when-not (.contains menu (.-target event))
                              (close-theme! menu false))))
               _ (.addEventListener js/document "click" outside!)]
    [:div.theme
     [:span#theme-label "Theme"]
     [:details.theme-dropdown
      {:ref #(reset! node %)
       :on-key-down theme-key!}
      [:summary {:aria-labelledby "theme-label theme-value"}
       [:span#theme-value (some (fn [[value label]] (when (= value @selected-theme) label)) theme-options)]
       [:span.theme-arrow {:aria-hidden true} "▾"]]
      [:div.theme-options {:role "group" :aria-labelledby "theme-label"}
       (for [[value label] theme-options]
         ^{:key value}
         [:button {:type "button" :data-theme-choice value
                   :aria-pressed (= value @selected-theme)
                   :on-click #(let [menu (.closest (.-target %) "details")]
                                (set-theme! value)
                                (close-theme! menu true))}
          label])]]]
    (finally (.removeEventListener js/document "click" outside!))))

(defn- set-desktop-appearance! [choice system-theme]
  (reset! selected-theme (desktop-model/theme-choice choice))
  (reset! desktop-system-theme system-theme)
  (apply-theme!))

(defn- prepare-desktop-close! []
  (when-let [active (.-activeElement js/document)] (.blur active))
  (-> (if (get-in @state/app [:draft :saving?])
        (js/Promise.reject (js/Error. (desktop-model/close-problem (:draft @state/app))))
        (wizard/flush!))
      (.then (fn [_] (api/await-writes!)))
      (.then (fn [_]
               (when-let [problem (desktop-model/close-problem (:draft @state/app))]
                 (throw (js/Error. problem)))))
      (.catch (fn [error]
                (state/fail! error)
                (throw error)))))

;; A narrow bridge used only by the JavaFX window, including release builds.
(defn- when-desktop-ready! []
  (-> @initial-load
      (.then (fn [_]
               (when-not (:view @state/app)
                 (throw (js/Error. (or (:error @state/app) "Project data could not be loaded."))))))))

(goog/exportSymbol "switchfieldDesktop"
                   (js-obj "setAppearance" set-desktop-appearance!
                           "enableProjectPicker" #(reset! project-picker-available? true)
                           "whenReady" when-desktop-ready!
                           "prepareClose" prepare-desktop-close!))

(defn- context-bar
  "Says which working context the user occupies; the editor one is styled apart."
  [{:keys [merged]} {:keys [tab mode pipeline draft]}]
  (let [res (some-> (some #(when (= tab (first %)) (second %)) tabs) str/lower-case)
        [cls text]
        (cond
          (and (= :pipelines tab) (= :wizard mode))
          ["editing" (str "Editing pipeline " (let [n (:name draft)] (if (str/blank? (some-> n name)) "(new)" (name n)))
                          " — step changes go to a draft; agent, prompt and skill changes are saved right away")]
          (and (= :pipelines tab) pipeline (= :view mode)) ["view" (str "Viewing pipeline " (name pipeline) " (read-only)")]
          (= :pipelines tab) ["view" "Pipelines"]
          (= :raw tab) ["resource" "Raw EDN"]
          :else ["resource" (str "Resource management: " res " — reusable definitions, independent of any pipeline")])]
    [:div.context {:class cls :role "status"} text]))

(defn- close-navigation! [event]
  (let [menu (.closest (.-target event) "details")]
    (set! (.-open menu) false)
    (.focus (.querySelector menu "summary"))))

(defn- navigation [tab view]
  [:details.navigation
   {:on-key-down #(when (= "Escape" (.-key %)) (close-navigation! %))}
   [:summary {:aria-label "Navigation"} "☰" [:span " Menu"]]
   [:nav.navigation-items {:aria-label "Main navigation"}
    (when @project-picker-available?
      [:button.open-project
       {:on-click #(do (close-navigation! %)
                       (try (js-invoke (aget js/window "switchfieldDesktopHost") "openProject")
                            (catch :default error (state/fail! error))))}
       "Open project…"])
    (for [[k label] tabs]
      ^{:key k}
      [:button {:disabled (and (not view) (not= :help k))
                :aria-current (when (= k tab) "page")
                :on-click #(do (wizard/flush!)
                               (swap! state/app assoc :tab k)
                               (close-navigation! %))}
       label])]])

(defn app []
  (let [{:keys [view error tab mode pipeline notice]} @state/app
        lock (:state (:lock view))]
    [:main
     [:div.top
      [navigation tab view]
      [:h1 "switchfield" (when (:branch view) [:span.muted (str " " (:branch view))])]
      [theme-select]]
     (when-let [{:keys [msg yes]} (:confirm @state/app)]
       [:div.node {:role "alertdialog"}
        [:p msg]
        [:button {:class "primary" :on-click #(do (swap! state/app dissoc :confirm) (yes))} "Confirm"]
        [:button {:on-click #(swap! state/app dissoc :confirm)} "Cancel"]])
     (when error [:div.error {:role "alert"} error])
     (when (and (not error) (= :pipelines tab) (= :view mode)
                (= pipeline (:pipeline notice)) (= (:branch view) (:branch notice)) notice)
       [:div.notice.success {:role "status" :aria-live "polite"} (:message notice)])
     (when (= :running lock) [:div.banner "Run in progress — editing disabled"])
     (when (= :help tab) [help/screen])
     (when view
       [:div
        [run/poller]
        (when (not= :help tab)
          [:div
           [context-bar view @state/app]
           (case tab
             :pipelines [pipelines/tab view]
             :raw [raw/raw view]
             [panels/panel view tab])])])]))

(defn init []
  (let [loaded (state/load!)]
    (reset! initial-load loaded)
    (.catch loaded state/fail!))
  (.render (rdc/create-root (js/document.getElementById "app")) (r/as-element [app])))
