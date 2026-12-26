(ns selfdidactic.ui.desktop
  "A WebView window around the existing local web UI. Loaded only on desktop startup."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [selfdidactic.harness :as harness]
            [selfdidactic.git :as git]
            [selfdidactic.startup :as startup]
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
           [javafx.scene.image Image ImageView]
           [javafx.scene.control Alert Alert$AlertType Button ButtonType Label ListView]
           [javafx.scene.layout VBox HBox StackPane]
           [javafx.geometry Insets]
           [javafx.scene.web WebView]
           [javafx.stage Stage StageStyle DirectoryChooser FileChooser]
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
  (^void openProject [])
  (^void chooseCommand [])
  (^void loadComplete [^String error]))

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

(def ^:private window-icons
  ;; Loaded on first window creation, never on the headless CLI path.
  (delay
    (mapv (fn [size]
            (with-open [stream (io/input-stream (io/resource (str "icons/switchfield-" size ".png")))]
              (let [image (Image. stream)]
                (when (.isError image)
                  (throw (ex-info "Unable to load application icon" {:size size} (.getException image))))
                image)))
          [16 32 48 64 128 256])))

(defn- set-window-icons! [^Stage stage]
  (.setAll (.getIcons stage) ^java.util.Collection @window-icons))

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
  (swap! (:state session) assoc-in [:windows stage] stop)
  (.setOnHidden stage
                (reify EventHandler
                  (handle [_ _]
                    (let [stop (get-in @(:state session) [:windows stage])]
                      (swap! (:state session) update :windows dissoc stage)
                      (if stop
                        (background! session stop (fn [_] nil))
                        (finish-session! session)))))))

(defn- finish-startup! [session]
  (when-let [stage @(:loading session)]
    (reset! (:loading session) nil)
    (.hide stage)
    (startup/mark! "splash-dismissed")))

(defn- show-startup! [session]
  (let [image (with-open [stream (io/input-stream (io/resource "switchfield.png"))]
                (Image. stream))
        view (doto (ImageView. image)
               (.setId "startup-image")
               (.setPreserveRatio true)
               (.setFitWidth 480.0)
               (.setFitHeight 480.0))
        box (doto (StackPane.)
              (.setId "startup-loading")
              (.setStyle "-fx-background-color: white;"))
        stage (Stage. StageStyle/UNDECORATED)]
    (set-window-icons! stage)
    (.add (.getChildren box) view)
    (.setTitle stage "Starting Switchfield")
    (.setScene stage (Scene. box 480 480))
    (.setResizable stage false)
    (.setAlwaysOnTop stage true)
    (register-window! session stage nil)
    (reset! (:loading session) stage)
    (.show stage)
    (.centerOnScreen stage)
    stage))

(defn- dialog-appearance [session owner]
  (or (some-> owner .getUserData :appearance deref)
      {:theme (read-theme (:preferences session)) :system (:system session)}))

(defn- apply-native-theme! [root appearance]
  (let [{:keys [theme system]} appearance
        classes (.getStyleClass root)
        stylesheet (str (io/resource "desktop.css"))]
    (when-not (.contains (.getStylesheets root) stylesheet)
      (.add (.getStylesheets root) stylesheet))
    (when-not (.contains classes "project-dialog") (.add classes "project-dialog"))
    (.removeAll classes ^java.util.Collection ["light" "dark"])
    (.add classes (model/effective-theme theme system))))

(defn- themed-alert [owner type title text]
  (let [alert (doto (Alert. type)
                (.initOwner owner)
                (.setTitle title)
                (.setContentText text))]
    (.setOnShowing alert
                   (reify EventHandler
                     (handle [_ _]
                       (set-window-icons! (.getWindow (.getScene (.getDialogPane alert)))))))
    (when-let [appearance (some-> owner .getUserData :appearance deref)]
      (apply-native-theme! (.getDialogPane alert) appearance))
    alert))

(defn- show-error! [stage text]
  (.show (themed-alert stage Alert$AlertType/ERROR "Switchfield" text)))

(defn- prepare-window! [stage engine url completion done]
  (if (compare-and-set! completion nil done)
    (try
      (if (and (= url (.getLocation engine))
               (= "object" (.executeScript engine "typeof window.switchfieldDesktop")))
        (do
          (.setMember ^JSObject (.executeScript engine "window") "switchfieldDesktopHost" (:host (.getUserData stage)))
          (.executeScript engine
            "Promise.resolve().then(()=>window.switchfieldDesktop.prepareClose()).then(()=>window.switchfieldDesktopHost.closeComplete(null),e=>window.switchfieldDesktopHost.closeComplete(String(e)))"))
        (do (reset! completion nil) (done nil)))
      (catch Exception error
        (reset! completion nil)
        (show-error! stage (str "Unable to save before leaving this project: " (ex-message error)))
        (done (ex-message error))))
    (done "The project is already being saved. Please try again.")))

(defn- show-window! [session root url stop ready! failed! replacement]
  (let [view (WebView.)
        engine (.getEngine view)
        stage (or (:stage replacement) (Stage.))
        scene (Scene. view 1200 900)
        preferences (:preferences session)
        appearance (atom (dialog-appearance session stage))
        completion (atom nil)
        load-result (atom nil)
        switching? (atom false)
        loading? (atom true)
        focus-listener (reify ChangeListener
                         (changed [_ _ _ focused?]
                           (when focused? (refresh-system! stage engine appearance))))
        load-failed! (fn [error]
                       (when (compare-and-set! loading? true false)
                         (failed! error)
                         (when-not replacement (.hide stage))))
        prepare! (fn [done] (prepare-window! stage engine url completion done))
        host (reify DesktopHost
               (loadComplete [_ error] (when-let [done @load-result] (done error)))
               (openProject [_] (show-picker! session nil stage))
               ;; later, so the page's script is not held while the dialog is open
               (chooseCommand [_]
                 (Platform/runLater
                  (fn []
                    (when-let [file (.showOpenDialog (doto (FileChooser.) (.setTitle "Choose the program")) stage)]
                      (.executeScript engine (str "window.switchfieldDesktop.commandChosen("
                                                  (json/write-str (.getPath file)) ")"))))))
               (saveTheme [_ choice]
                 (save-theme! preferences choice)
                 (swap! appearance assoc :theme (model/theme-choice choice))
                 (when (= "system" choice) (refresh-system! stage engine appearance)))
               (closeComplete [_ error]
                 (when-let [done @completion]
                   (reset! completion nil)
                   (done error))))
        install! (fn []
                   (set-window-icons! stage)
                   (when-let [old-listener (:focus-listener (.getUserData stage))]
                     (.removeListener (.focusedProperty stage) ^ChangeListener old-listener))
                   (.setTitle stage (str "switchfield — " root))
                   (let [width (.getWidth stage) height (.getHeight stage)]
                     (.setScene stage scene)
                     (when replacement (.setWidth stage width) (.setHeight stage height)))
                   (.setUserData stage {:host host :appearance appearance :prepare! prepare!
                                        :switching? switching? :focus-listener focus-listener})
                   (.addListener (.focusedProperty stage) focus-listener)
                   (.setOnCloseRequest stage
                                       (reify EventHandler
                                         (handle [_ event]
                                           (.consume event)
                                           (when-not @switching?
                                             (prepare! #(when (nil? %) (.hide stage)))))))
                   (register-window! session stage stop))]
    (reset! load-result
            (fn [error]
              (if error
                (load-failed! (ex-info error {}))
                (when @loading?
                  (try
                    (.executeScript engine "window.switchfieldDesktop.enableProjectPicker()")
                    (when replacement
                      (install!)
                      (background! session (:old-stop replacement) (fn [_] nil)))
                    (reset! loading? false)
                    (ready! stage)
                    (catch Throwable failure (load-failed! failure)))))))
    ;; A replacement WebView loads off-screen while the original scene and
    ;; server remain intact. The picker keeps the candidate strongly reachable.
    (when replacement (reset! (:candidate replacement) scene))
    (.addListener (.stateProperty (.getLoadWorker engine))
                  (reify ChangeListener
                    (changed [_ _ _ state]
                      (cond
                        (and (= Worker$State/SUCCEEDED state) (= url (.getLocation engine)))
                        (try
                          (.setMember ^JSObject (.executeScript engine "window") "switchfieldDesktopHost" host)
                          (apply-appearance! engine appearance)
                          (.executeScript engine
                            "Promise.resolve().then(()=>window.switchfieldDesktop.whenReady()).then(()=>window.switchfieldDesktopHost.loadComplete(null),e=>window.switchfieldDesktopHost.loadComplete(String(e)))")
                          (catch Throwable error (load-failed! error)))
                        (#{Worker$State/FAILED Worker$State/CANCELLED} state)
                        (load-failed! (or (.getException (.getLoadWorker engine))
                                          (ex-info "The project UI could not be loaded." {})))))))
    (when-not replacement
      (install!)
      (.show stage))
    (.load engine url)
    stage))

(defn- show-picker!
  ([session explanation] (show-picker! session explanation nil))
  ([session explanation owner]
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
        appearance (atom (dialog-appearance session owner))
        picker {:stage stage :message message :busy! busy! :owner owner
                :candidate (atom nil)}
        select! (fn [path] (when path (open-project! session path picker)))
        box (VBox. 12.0)]
    (set-window-icons! stage)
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
    (.setUserData stage {:appearance appearance})
    (apply-native-theme! box @appearance)
    (.addListener (.focusedProperty stage)
                  (reify ChangeListener
                    (changed [_ _ _ focused?]
                      (when focused?
                        (background! session system-theme
                                     (fn [{:keys [value]}]
                                       (when (and value (.isShowing stage))
                                         (reset! appearance (assoc (dialog-appearance session owner) :system value))
                                         (apply-native-theme! box @appearance))))))))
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
                   (busy! false)
                   (when @(:loading session) (startup/mark! "picker-ready"))
                   (finish-startup! session)))
    stage)))

(defn- confirm-initialize! [stage path]
  (let [alert (themed-alert stage Alert$AlertType/CONFIRMATION "Initialize Git repository?"
                           (str "Switchfield will run git init in:\n" path
                                "\n\nThis creates Git metadata in this folder. Continue?"))]
    (.setHeaderText alert "This folder is not managed by Git.")
    (= ButtonType/OK (.orElse (.showAndWait alert) ButtonType/CANCEL))))

(defn- window-choice! [picker path]
  (if-not (some-> (:owner picker) .isShowing)
    :new
    (let [current (ButtonType. "This window")
          separate (ButtonType. "New window")
          alert (themed-alert (:stage picker) Alert$AlertType/CONFIRMATION
                              "Open project" (str "Where should this project open?\n" path))]
      (.setAll (.getButtonTypes alert) ^java.util.Collection [current separate ButtonType/CANCEL])
      (let [answer (.orElse (.showAndWait alert) ButtonType/CANCEL)]
        (cond (= current answer) :current (= separate answer) :new :else :cancel)))))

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
         :else {:root root})))
   (fn [{:keys [value error]}]
     (let [failed! (fn [error]
                     (when picker (reset! (:candidate picker) nil))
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
         (let [root (:root value)
               choice (window-choice! picker root)
               begin! (fn [replacement]
                        (background!
                         session #(assoc (server/start! {:root root :cli-args [] :port 0}) :root root)
                         (fn [{:keys [value error]}]
                           (let [failed-open! (fn [error]
                                                (when replacement
                                                  (reset! (:switching? replacement) false)
                                                  (.setDisable (:old-view replacement) false))
                                                (failed! error))]
                             (if error
                               (failed-open! error)
                               (let [{:keys [port stop]} value]
                                 (try
                                   (show-window!
                                    session root (str "http://127.0.0.1:" port "/") stop
                                    (fn [stage]
                                      (when @(:loading session) (startup/mark! "ui-ready"))
                                      (finish-startup! session)
                                      (when picker
                                        (reset! (:candidate picker) nil)
                                        (.hide (:stage picker)))
                                      (background! session #(projects/remember-project! (:preferences session) root)
                                                   (fn [{:keys [error]}]
                                                     (when error
                                                       (show-error! stage (str "Project opened, but recent projects could not be saved: "
                                                                               (ex-message error)))))))
                                    (fn [error]
                                      (when replacement (background! session stop (fn [_] nil)))
                                      (failed-open! error))
                                    replacement)
                                   (catch Throwable failure
                                     (background! session stop (fn [_] nil))
                                     (failed-open! failure)))))))))]
           (case choice
             :cancel (do
                       (.setText (:message picker) "Project opening was cancelled.")
                       ((:busy! picker) false))
             :new (begin! nil)
             :current
             (let [stage (:owner picker)
                   {:keys [prepare! switching?]} (.getUserData stage)
                   old-view (.getRoot (.getScene stage))
                   replacement {:stage stage :old-view old-view :switching? switching?
                                :old-stop (get-in @(:state session) [:windows stage])
                                :candidate (:candidate picker)}]
               (if (compare-and-set! switching? false true)
                 (do
                   (.setDisable old-view true)
                   (prepare! (fn [error]
                               (if error
                                 (do
                                   (reset! switching? false)
                                   (.setDisable old-view false)
                                   (failed! (ex-info error {})))
                                 (begin! replacement)))))
                 (failed! (ex-info "This window is already opening another project." {})))))))))))

(defn- begin-session! [session startup-window]
  (Platform/setImplicitExit false)
  (if (and startup-window (not (.isShowing startup-window)))
    (finish-session! session)
    (let [loading (or startup-window (show-startup! session))]
      (when startup-window
        (register-window! session loading nil)
        (reset! (:loading session) loading))
      (startup/mark! "desktop-session")
      (background!
       session
       (fn []
         (let [preferences (projects/preferences)
               result {:preferences preferences :system (system-theme)
                       :selection (projects/startup-selection "." (projects/read-recents preferences))}]
           (startup/mark! "project-selection-ready")
           result))
       (fn [{:keys [value error]}]
         (if error
           (deliver (:closed session) error)
           (when (.isShowing loading)
             (let [session (merge session (dissoc value :selection))
                   selection (:selection value)]
               (if-let [root (:root selection)]
                 (open-project! session root nil)
                 (show-picker! session (:explanation selection)))))))))))

(defn open!
  "Run desktop selection in one toolkit, adopting the launcher's splash when supplied."
  ([] (open! nil))
  ([startup-window]
   (let [session {:state (atom {:windows {} :pending 0})
                  :loading (atom nil) :closed (promise)
                  :worker (Executors/newSingleThreadExecutor
                           (reify ThreadFactory
                             (newThread [_ task]
                               (doto (Thread. task "switchfield-projects") (.setDaemon true)))))}
         begin! (fn []
                  (try (begin-session! session startup-window)
                       (catch Throwable error (deliver (:closed session) error))))]
     (try
       (if startup-window (Platform/runLater begin!) (Platform/startup begin!))
       (when-let [error @(:closed session)] (throw error))
       (finally
         (.shutdownNow (:worker session))
         (Platform/exit))))))
