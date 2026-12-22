(ns selfdidactic.ui.desktop
  "A WebView window around the existing local web UI. Loaded only on desktop startup."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [selfdidactic.harness :as harness]
            [selfdidactic.ui.desktop-model :as model])
  (:import [java.util.prefs Preferences]
           [javafx.application Platform]
           [javafx.beans.value ChangeListener]
           [javafx.concurrent Worker$State]
           [javafx.event EventHandler]
           [javafx.scene Scene]
           [javafx.scene.control Alert Alert$AlertType]
           [javafx.scene.web WebView]
           [javafx.stage Stage]
           [netscape.javascript JSObject]))

(defn read-theme [^Preferences preferences]
  (model/theme-choice (.get preferences "theme" "system")))

(defn save-theme! [^Preferences preferences choice]
  (.put preferences "theme" (model/theme-choice choice))
  (.flush preferences))

(defn- setting-output [argv]
  (let [{:keys [process out]} (harness/start argv "." {:timeout-ms 1000})]
    (when (= :ok process) (str/trim out))))

(defn system-theme
  "Read Linux appearance settings without changing them. No preference means light."
  []
  (or (model/portal-theme
       (setting-output ["gdbus" "call" "--session" "--dest" "org.freedesktop.portal.Desktop"
                        "--object-path" "/org/freedesktop/portal/desktop"
                        "--method" "org.freedesktop.portal.Settings.Read"
                        "org.freedesktop.appearance" "color-scheme"]))
      (model/gnome-theme (setting-output ["gsettings" "get" "org.gnome.desktop.interface" "color-scheme"]))
      (when (re-find #"(?i)dark" (or (System/getenv "GTK_THEME") "")) "dark")
      "light"))

(definterface DesktopHost
  (^void saveTheme [^String choice])
  (^void closeComplete [^String error]))

(defn- apply-appearance! [engine appearance]
  (when (= "object" (.executeScript engine "typeof window.switchfieldDesktop"))
    (.executeScript engine (str "window.switchfieldDesktop.setAppearance.apply(null,"
                                (json/write-str [(:theme @appearance) (:system @appearance)]) ");"))))

(defn- refresh-system! [stage engine appearance]
  ;; Read settings off the FX thread, only on focus/System selection, not as a service.
  (doto (Thread. (fn []
                   (let [theme (system-theme)]
                     (Platform/runLater
                      #(when (.isShowing stage)
                         (swap! appearance assoc :system theme)
                         (apply-appearance! engine appearance)))))
                 "switchfield-appearance")
    (.setDaemon true)
    (.start)))

(defn- show-window! [url closed]
  (let [view (WebView.)
        engine (.getEngine view)
        stage (Stage.)
        preferences (.node (Preferences/userRoot) "selfdidactic/switchfield/desktop")
        appearance (atom {:theme (read-theme preferences) :system (system-theme)})
        closing? (atom false)
        host (reify DesktopHost
               (saveTheme [_ choice]
                 (save-theme! preferences choice)
                 (swap! appearance assoc :theme (model/theme-choice choice))
                 (when (= "system" choice) (refresh-system! stage engine appearance)))
               (closeComplete [_ error]
                 (when @closing?
                   (reset! closing? false)
                   (when (nil? error) (.hide stage)))))]
    (.setTitle stage "switchfield")
    (.setScene stage (Scene. view 1200 900))
    ;; WebEngine's JS members are weak references; the window owns this callback.
    (.setUserData stage host)
    (.addListener (.stateProperty (.getLoadWorker engine))
                  (reify ChangeListener
                    (changed [_ _ _ state]
                      (when (and (= Worker$State/SUCCEEDED state) (= url (.getLocation engine)))
                        (.setMember ^JSObject (.executeScript engine "window") "switchfieldDesktopHost" host)
                        (apply-appearance! engine appearance)))))
    (.addListener (.focusedProperty stage)
                  (reify ChangeListener
                    (changed [_ _ _ focused?]
                      (when focused? (refresh-system! stage engine appearance)))))
    (.setOnCloseRequest stage
                        (reify EventHandler
                          (handle [_ event]
                            (.consume event)
                            (when (compare-and-set! closing? false true)
                              (try
                                (if (and (= url (.getLocation engine))
                                         (= "object" (.executeScript engine "typeof window.switchfieldDesktop")))
                                  (do
                                    (.setMember ^JSObject (.executeScript engine "window") "switchfieldDesktopHost" host)
                                    (.executeScript engine
                                      "Promise.resolve().then(()=>window.switchfieldDesktop.prepareClose()).then(()=>window.switchfieldDesktopHost.closeComplete(null),e=>window.switchfieldDesktopHost.closeComplete(String(e)))"))
                                  (.closeComplete ^DesktopHost host nil))
                                (catch Exception error
                                  (reset! closing? false)
                                  (doto (Alert. Alert$AlertType/ERROR)
                                    (.initOwner stage)
                                    (.setContentText (str "Unable to save before closing: " (ex-message error)))
                                    (.show))))))))
    (.setOnHidden stage (reify EventHandler
                         (handle [_ _] (deliver closed nil))))
    (.load engine url)
    (.show stage)))

(defn open!
  "Open url and wait until the window closes. Runs stay in their existing detached
  processes; only this window's toolkit is shut down here."
  [url]
  (let [closed (promise)]
    (Platform/startup
     (reify Runnable
       (run [_]
         (try
           (show-window! url closed)
           (catch Throwable error (deliver closed error))))))
    (try
      (when-let [error @closed] (throw error))
      (finally (Platform/exit)))))
