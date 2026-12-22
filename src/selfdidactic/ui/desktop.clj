(ns selfdidactic.ui.desktop
  "A WebView window around the existing local web UI. Loaded only on desktop startup."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [selfdidactic.harness :as harness]
            [selfdidactic.git :as git]
            [selfdidactic.ui.desktop-model :as model]
            [selfdidactic.ui.projects :as projects]
            [selfdidactic.ui.server :as server])
  (:import [java.util.prefs Preferences]
           [java.util.concurrent Executors ThreadFactory]
           [javafx.collections FXCollections]
           [javafx.application Platform]
           [javafx.beans.value ChangeListener]
           [javafx.concurrent Worker$State]
           [javafx.event EventHandler]
           [javafx.scene Scene]
           [javafx.scene.control Alert Alert$AlertType Button ButtonType Label ListView]
           [javafx.scene.layout VBox HBox]
           [javafx.geometry Insets]
           [javafx.scene.web WebView]
           [javafx.stage Stage DirectoryChooser]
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
  (^void closeComplete [^String error])
  (^void openProject []))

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

(declare show-picker! open-project!)

(defn- finish-session! [session]
  (when (and (empty? (:windows @(:state session)))
             (zero? (:pending @(:state session))))
    (deliver (:closed session) nil)))

(defn- background! [session work done]
  ;; Called on the FX thread. Serialize project and preference I/O; callbacks
  ;; and the window collection belong solely to the FX thread.
  (swap! (:state session) update :pending inc)
  (.execute (:worker session)
            (fn []
              (let [result (try {:value (work)} (catch Throwable error {:error error}))]
                (Platform/runLater
                 (fn []
                   (try (done result)
                        (finally
                          (swap! (:state session) update :pending dec)
                          (finish-session! session)))))))))

(defn- register-window! [session stage stop]
  (swap! (:state session) update :windows conj stage)
  (.setOnHidden stage
                (reify EventHandler
                  (handle [_ _]
                    (swap! (:state session) update :windows disj stage)
                    (if stop
                      (background! session stop (fn [_] nil))
                      (finish-session! session))))))

(defn- show-error! [stage text]
  (doto (Alert. Alert$AlertType/ERROR)
    (.initOwner stage)
    (.setContentText text)
    (.show)))

(defn- show-window! [session root url stop ready! failed!]
  (let [view (WebView.)
        engine (.getEngine view)
        stage (Stage.)
        preferences (:preferences session)
        appearance (atom {:theme (read-theme preferences) :system (:system session)})
        closing? (atom false)
        loading? (atom true)
        load-failed! (fn [error]
                       (when (compare-and-set! loading? true false)
                         (failed! error)
                         (.hide stage)))
        host (reify DesktopHost
               (openProject [_] (show-picker! session nil))
               (saveTheme [_ choice]
                 (save-theme! preferences choice)
                 (swap! appearance assoc :theme (model/theme-choice choice))
                 (when (= "system" choice) (refresh-system! stage engine appearance)))
               (closeComplete [_ error]
                 (when @closing?
                   (reset! closing? false)
                   (when (nil? error) (.hide stage)))))]
    (.setTitle stage (str "switchfield — " root))
    (.setScene stage (Scene. view 1200 900))
    ;; WebEngine's JS members are weak references; the window owns this callback.
    (.setUserData stage host)
    (.addListener (.stateProperty (.getLoadWorker engine))
                  (reify ChangeListener
                    (changed [_ _ _ state]
                      (cond
                        (and (= Worker$State/SUCCEEDED state) (= url (.getLocation engine)))
                        (try
                          (.setMember ^JSObject (.executeScript engine "window") "switchfieldDesktopHost" host)
                          (apply-appearance! engine appearance)
                          (.executeScript engine "window.switchfieldDesktop.enableProjectPicker()")
                          (when (compare-and-set! loading? true false) (ready! stage))
                          (catch Throwable error (load-failed! error)))
                        (#{Worker$State/FAILED Worker$State/CANCELLED} state)
                        (load-failed! (or (.getException (.getLoadWorker engine))
                                          (ex-info "The project UI could not be loaded." {})))))))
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
    (.load engine url)
    (.show stage)
    (register-window! session stage stop)
    stage))

(defn- show-picker! [session explanation]
  (let [stage (Stage.)
        paths (atom [])
        list-view (ListView.)
        message (doto (Label. (or explanation "")) (.setWrapText true))
        open-button (Button. "Open")
        folder-button (Button. "Open folder…")
        cancel-button (Button. "Cancel")
        busy? (atom false)
        busy! (fn [value]
                (reset! busy? value)
                (doseq [control [list-view open-button folder-button cancel-button]]
                  (.setDisable control value)))
        picker {:stage stage :message message :busy! busy!}
        select! (fn [path] (when path (open-project! session path picker)))
        box (VBox. 12.0)]
    (.setId box "project-picker")
    (.setId list-view "recent-projects")
    (.setId folder-button "open-folder")
    (.setId open-button "open-recent")
    (.setId cancel-button "cancel-picker")
    (.setId message "project-message")
    (.setPadding box (Insets. 20.0))
    (.addAll (.getChildren box)
             (into-array javafx.scene.Node
                         [(Label. "Open project") message list-view
                          (HBox. 10.0 (into-array javafx.scene.Node [open-button folder-button cancel-button]))]))
    (.setTitle stage "switchfield — Open project")
    (.setScene stage (Scene. box 640 430))
    (.setOnAction open-button
                  (reify EventHandler
                    (handle [_ _]
                      (let [index (.getSelectedIndex (.getSelectionModel list-view))]
                        (when (<= 0 index) (select! (nth @paths index)))))))
    (.setOnAction folder-button
                  (reify EventHandler
                    (handle [_ _]
                      (when-let [folder (.showDialog (doto (DirectoryChooser.) (.setTitle "Open project")) stage)]
                        (select! (.getPath folder))))))
    (.setOnAction cancel-button (reify EventHandler (handle [_ _] (.close stage))))
    (.setOnCloseRequest stage (reify EventHandler
                               (handle [_ event] (when @busy? (.consume event)))))
    (register-window! session stage nil)
    (.show stage)
    (busy! true)
    (background! session #(projects/read-recents (:preferences session))
                 (fn [{:keys [value error]}]
                   (if error
                     (.setText message (str "Unable to read recent projects: " (ex-message error)))
                     (do
                       (reset! paths value)
                       (.setItems list-view
                                  (FXCollections/observableArrayList
                                   ^java.util.Collection
                                   (mapv #(str (.getName (java.io.File. %)) "\n" %) value)))))
                   (busy! false)))
    stage))

(defn- confirm-initialize! [stage path]
  (let [alert (doto (Alert. Alert$AlertType/CONFIRMATION)
                (.initOwner stage)
                (.setTitle "Initialize Git repository?")
                (.setHeaderText "This folder is not managed by Git.")
                (.setContentText (str "Switchfield will run git init in:\n" path
                                      "\n\nThis creates Git metadata in this folder. Continue?")))]
    (= ButtonType/OK (.orElse (.showAndWait alert) ButtonType/CANCEL))))

(defn- open-project! [session path picker]
  (when picker ((:busy! picker) true))
  (background!
   session
   (fn []
     (when-let [problem (git/startup-problem)] (throw (ex-info problem {})))
     (let [{:keys [root error not-git?]} (projects/inspect-project path)]
       (cond
         (and not-git? picker) {:needs-init? true}
         error (throw (ex-info error {:path path}))
         :else (assoc (server/start! {:root root :cli-args [] :port 0}) :root root))))
   (fn [{:keys [value error]}]
     (let [failed! (fn [error]
                     (let [text (str "Unable to open project: " path "\n" (ex-message error))]
                       (if picker
                         (do (.setText (:message picker) text) ((:busy! picker) false))
                         (show-picker! session text))))]
       (cond
         error (failed! error)
         (:needs-init? value)
         (if (confirm-initialize! (:stage picker) path)
           (background! session #(do
                                   (when-let [problem (git/startup-problem)]
                                     (throw (ex-info problem {})))
                                   (git/initialize! path))
                        (fn [{:keys [error]}]
                          (if error (failed! error) (open-project! session path picker))))
           (do
             (.setText (:message picker) (str "Project not loaded: Git initialization was cancelled for " path))
             ((:busy! picker) false)))
         :else
         (let [{:keys [root port stop]} value]
           (try
             (show-window!
              session root (str "http://127.0.0.1:" port "/") stop
              (fn [stage]
                ;; The loaded project replaces the picker only after it is
                ;; registered, shown, and its native bridge is ready.
                (when picker (.hide (:stage picker)))
                (background! session #(projects/remember-project! (:preferences session) root)
                             (fn [{:keys [error]}]
                               (when error
                                 (show-error! stage (str "Project opened, but recent projects could not be saved: "
                                                         (ex-message error)))))))
              failed!)
             (catch Throwable failure
               (background! session stop (fn [_] nil))
               (failed! failure)))))))))

(defn open!
  "Run desktop project selection and windows in one JavaFX session.
  Detached runs and explicit --ui servers keep their existing lifetimes."
  []
  (let [preferences (projects/preferences)
        selection (projects/startup-selection "." (projects/read-recents preferences))
        session {:preferences preferences :system (system-theme)
                 :state (atom {:windows #{} :pending 0}) :closed (promise)
                 :worker (Executors/newSingleThreadExecutor
                          (reify ThreadFactory
                            (newThread [_ task]
                              (doto (Thread. task "switchfield-projects") (.setDaemon true)))))}]
    (try
      (Platform/startup
       (fn []
         (Platform/setImplicitExit false)
         (try
           (if-let [root (:root selection)]
             (open-project! session root nil)
             (show-picker! session (:explanation selection)))
           (catch Throwable error (deliver (:closed session) error)))))
      (when-let [error @(:closed session)] (throw error))
      (finally
        (.shutdownNow (:worker session))
        (Platform/exit)))))
