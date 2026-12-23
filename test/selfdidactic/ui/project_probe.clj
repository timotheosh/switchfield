(ns selfdidactic.ui.project-probe
  "Native project-picker checks in a separate JVM with disposable preferences."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [selfdidactic.cli :as cli]
            [selfdidactic.git :as git]
            [selfdidactic.harness :as harness]
            [selfdidactic.ui.desktop :as desktop]
            [selfdidactic.ui.drafts :as drafts]
            [selfdidactic.ui.projects :as projects]
            [selfdidactic.ui.server :as server]
            [selfdidactic.ui.timetable-service :as service])
  (:import [javafx.application Platform]
           [javafx.scene.web WebView]
           [javafx.scene.control ButtonType]
           [javafx.stage Window WindowEvent]))

(defn- check! [value message]
  (when-not value (throw (ex-info message {}))))

(defn- check-icons! [stage]
  (check! (= [16.0 32.0 48.0 64.0 128.0 256.0]
             (mapv #(.getWidth %) (.getIcons stage))) "window icons are missing or duplicated"))

(defn- fx! [f]
  (let [result (promise)]
    (Platform/runLater #(try (deliver result {:value (f)})
                            (catch Throwable error (deliver result {:error error}))))
    (let [r (deref result 10000 {:error (ex-info "FX callback timed out" {})})]
      (if-let [error (:error r)] (throw error) (:value r)))))

(defn- await! [predicate]
  (let [deadline (+ (System/currentTimeMillis) 20000)]
    (loop []
      (when-not (predicate)
        (check! (< (System/currentTimeMillis) deadline) "project-picker condition timed out")
        (Thread/sleep 50)
        (recur)))))

(defn- temp-dir []
  (str (java.nio.file.Files/createTempDirectory "switchfield-picker-" (make-array java.nio.file.attribute.FileAttribute 0))))

;; The following helpers are called only on the FX thread.
(defn- project-windows []
  (filterv #(instance? WebView (.getRoot (.getScene %))) (Window/getWindows)))

(defn- picker []
  (first (filter #(.lookup (.getRoot (.getScene %)) "#project-picker") (Window/getWindows))))

(defn- js [stage script]
  (.executeScript (.getEngine (.getRoot (.getScene stage))) script))

(defn- loaded? [stage]
  (and stage (= true (js stage "!!window.switchfieldDesktopHost && !!document.querySelector('nav.navigation-items button[aria-current=page]:not(:disabled)') && Array.from(document.querySelectorAll('button')).some(b=>b.textContent==='Open project…')"))))

(defn- close-project! [stage]
  (.fireEvent stage (WindowEvent. stage WindowEvent/WINDOW_CLOSE_REQUEST)))

(defn- ready-picker! []
  (await! #(fx! (fn [] (when-let [p (picker)]
                         (not (.isDisabled (.lookup (.getRoot (.getScene p)) "#open-folder")))))))
  (fx! #(let [stage (picker)] (check-icons! stage) stage)))

(defn- select-recent! [path]
  (let [p (ready-picker!)]
    (fx! (fn []
           (let [root (.getRoot (.getScene p))
                 list (.lookup root "#recent-projects")
                 index (first (keep-indexed #(when (str/ends-with? %2 (str "\n" path)) %1)
                                           (.getItems list)))]
             (check! (some? index) (str "recent project not found: " path))
             (let [^javafx.scene.control.MultipleSelectionModel selection (.getSelectionModel list)]
               (.select selection (int index))
               (check! (= index (.getSelectedIndex selection)) "recent row was not selected"))
             (.fire (.lookup root "#open-recent")))))))

(defn- open-picker! [stage]
  (fx! #(js stage "Array.from(document.querySelectorAll('button')).find(b=>b.textContent==='Open project…').click()"))
  (ready-picker!))

(defn- message []
  (fx! #(some-> (picker) .getScene .getRoot (.lookup "#project-message") .getText)))

(defn- respond-to-init! [button]
  (try
    (await! #(fx! (fn [] (some (fn [w] (= "Initialize Git repository?" (.getTitle w))) (Window/getWindows)))))
    (catch Exception error
      (throw (ex-info "Initialization confirmation did not appear"
                      {:picker-message (message)
                       :windows (fx! #(mapv (fn [w] (.getTitle w)) (Window/getWindows)))} error))))
  (fx! (fn []
         (let [dialog (first (filter #(= "Initialize Git repository?" (.getTitle %)) (Window/getWindows)))
               pane (.getRoot (.getScene dialog))]
           (check-icons! dialog)
           (check! (str/includes? (.getContentText pane) "git init") "initialization command is not explained")
           (.fire (.lookupButton pane button))))))

(defn- respond-to-window! [text]
  (await! #(fx! (fn [] (some (fn [w] (= "Open project" (.getTitle w))) (Window/getWindows)))))
  (fx! (fn []
         (let [window (first (filter #(= "Open project" (.getTitle %)) (Window/getWindows)))
               pane (.getRoot (.getScene window))
               button (first (filter #(= text (.getText %)) (.getButtonTypes pane)))]
           (check-icons! window)
           (check! button (str "missing window choice: " text))
           (.fire (.lookupButton pane button))))))

(defn- choose-theme! [stage choice]
  (fx! #(js stage (str "document.querySelector('.theme-dropdown').open=true;"
                      "document.querySelector('.theme-dropdown [data-value=\"" choice "\"]').click()"))))

(defn- check-native-theme! [stage expected]
  (fx! (fn []
         (let [root (.getRoot (.getScene stage))]
           (.applyCss root)
           (check! (.contains (.getStyleClass root) expected) "native theme class differs from active choice")
           (check! (= (if (= expected "dark") "0x16161aff" "0xffffffff")
                      (str (.getFill (first (.getFills (.getBackground root))))))
                   "native background does not match active theme")))))

(defn- broken-server! []
  (let [s (com.sun.net.httpserver.HttpServer/create (java.net.InetSocketAddress. "127.0.0.1" 0) 0)]
    (.createContext s "/"
                    (reify com.sun.net.httpserver.HttpHandler
                      (handle [_ exchange]
                        (let [body (.getBytes "<html><body>Broken UI</body></html>" "UTF-8")]
                          (.sendResponseHeaders exchange 200 (alength body))
                          (with-open [out (.getResponseBody exchange)] (.write out body))))))
    (.start s)
    {:port (.getPort (.getAddress s)) :stop #(.stop s 0)}))

(defn- window-choice-checks! [original root other preferences system fail-write? fail-other? fail-load? fail-data? opened stopped]
  ;; Both explicit overrides and both System appearances reach native controls.
  (doseq [[choice os expected] [["system" "dark" "dark"] ["light" "dark" "light"]
                               ["dark" "light" "dark"] ["system" "light" "light"]]]
    (reset! system os)
    (choose-theme! original choice)
    (await! #(fx! (fn [] (= expected (js original "document.documentElement.dataset.theme")))))
    (let [p (open-picker! original)]
      (check-native-theme! p expected)
      (fx! #(.fire (.lookup (.getRoot (.getScene p)) "#cancel-picker")))))
  ;; Cancel starts no server and leaves the original editor alone.
  (open-picker! original)
  (select-recent! other)
  (respond-to-window! "Cancel")
  (let [p (ready-picker!)]
    (check! (= 1 (count @opened)) "Cancel started another server")
    (fx! #(.fire (.lookup (.getRoot (.getScene p)) "#cancel-picker"))))
  (fx! #(js original "Array.from(document.querySelectorAll('button')).find(b=>b.textContent==='New pipeline').click()"))
  (await! #(fx! (fn [] (= true (js original "!!document.querySelector('#pipeline-name')")))))
  (fx! #(js original "var i=document.querySelector('#pipeline-name');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(i,'switch-save');i.dispatchEvent(new Event('input',{bubbles:true}))"))
  (reset! fail-write? true)
  (open-picker! original)
  (select-recent! other)
  (respond-to-window! "This window")
  (ready-picker!)
  (check! (str/includes? (message) "could not be saved") "save failure was not shown")
  (check! (str/ends-with? (fx! #(.getTitle original)) root) "save failure replaced the project")
  (check! (= 1 (count @opened)) "save failure started another server")
  (check! (empty? @stopped) "save failure stopped original server")
  (reset! fail-write? false)
  (reset! fail-other? true)
  (select-recent! other)
  (respond-to-window! "This window")
  (ready-picker!)
  (check! (str/includes? (message) "test server failure") "server failure was not shown")
  (check! (empty? @stopped) "server failure stopped original server")
  (check! (contains? (drafts/read-all root "main") :switch-save) "switch lost the original draft")
  (reset! fail-other? false)
  (reset! fail-load? true)
  (select-recent! other)
  (respond-to-window! "This window")
  (ready-picker!)
  (await! #(= 1 (count @stopped)))
  (check! (str/ends-with? (fx! #(.getTitle original)) root) "failed page load replaced original project")
  (check! (= root (first (projects/read-recents preferences))) "failed page load changed last project")
  (check! (fx! #(not (.isDisabled (.getRoot (.getScene original))))) "failed switch left original editor disabled")
  (reset! fail-load? false)
  (reset! fail-data? true)
  (select-recent! other)
  (respond-to-window! "This window")
  (ready-picker!)
  (await! #(= 2 (count @stopped)))
  (check! (str/includes? (message) "test-project-data-failure") "project data failure was not shown")
  (check! (str/ends-with? (fx! #(.getTitle original)) root) "data failure replaced the original project")
  (check! (= root (first (projects/read-recents preferences))) "data failure changed last project")
  (reset! fail-data? false)
  (let [width (fx! #(.getWidth original)) height (fx! #(.getHeight original))]
    (select-recent! other)
    (respond-to-window! "This window")
    (await! #(fx! (fn [] (and (loaded? original) (str/ends-with? (.getTitle original) other)))))
    (await! #(= 3 (count @stopped)))
    (check! (= [width height] (fx! #(vector (.getWidth original) (.getHeight original)))) "replacement changed window dimensions"))
  (check! (= [original] (fx! project-windows)) "This window created another project window")
  ;; The replacement has its own close handler and can itself open a new window.
  (open-picker! original)
  (select-recent! root)
  (respond-to-window! "New window")
  (await! #(fx! (fn [] (and (= 2 (count (project-windows))) (every? loaded? (project-windows))))))
  (check! (str/ends-with? (fx! #(.getTitle original)) other) "New window changed original project")
  (doseq [stage (fx! project-windows)] (fx! #(close-project! stage))))

(defn- loading-window []
  (first (filter #(.lookup (.getRoot (.getScene %)) "#startup-loading") (Window/getWindows))))

(defn- loading-checks! [phase startup-entered startup-gate data-entered data-gate opened]
  (await! #(realized? startup-entered))
  (let [loading (fx! loading-window)]
    (check! loading "startup work ran before the loading image was shown")
    (fx! (fn []
           (let [view (.lookup (.getRoot (.getScene loading)) "#startup-image")
                 image (.getImage view)]
             (check! (.isPreserveRatio view) "loading image aspect ratio was changed")
             (check! (and (not (.isError image)) (pos? (.getWidth image)) (pos? (.getHeight image)))
                     "bundled loading image did not load"))))
    (check! (empty? @opened) "project server started before project selection completed")
    (when (= phase "loading-cancel") (fx! #(.close loading)))
    (deliver startup-gate true)
    (case phase
      "loading-project"
      (do
        (await! #(realized? data-entered))
        (check! (fx! #(.isShowing loading)) "loading screen vanished before project data was ready")
        (deliver data-gate true)
        (await! #(fx! (fn [] (some loaded? (project-windows)))))
        (await! #(fx! (fn [] (nil? (loading-window)))))
        (fx! #(close-project! (first (project-windows)))))
      "loading-picker"
      (let [p (ready-picker!)]
        (check! (fx! #(nil? (loading-window))) "loading screen remained over the ready picker")
        (fx! #(.fire (.lookup (.getRoot (.getScene p)) "#cancel-picker"))))
      ;; Cancelling must not open a project; errors must terminate startup.
      (check! (empty? @opened) "cancelled/failed startup opened a project"))))

(defn -main [root phase]
  (let [other (temp-dir)
        plain (temp-dir)
        missing (str plain "/missing")
        preferences (projects/preferences)
        loading-phase? (str/starts-with? phase "loading-")
        startup-entered (promise)
        startup-gate (promise)
        data-entered (promise)
        data-gate (promise)
        original-selection projects/startup-selection
        original-start server/start!
        original-preflight git/startup-problem
        original-write drafts/write!
        original-view service/view
        fail-data? (atom false)
        fail-write? (atom false)
        fail-load? (atom false)
        system (atom "dark")
        missing-git? (atom false)
        fail-other? (atom false)
        opened (atom [])
        stopped (atom [])
        error (atom nil)
        done (promise)]
    (git/initialize! other)
    (check! (= :ok (:process (harness/start
                              ["git" "-c" "user.name=Test" "-c" "user.email=test@example.invalid"
                               "-c" "commit.gpgsign=false" "commit" "--allow-empty" "-qm" "init"] other))) "fixture init failed")
    (.clear (.node preferences "recent-projects"))
    (doseq [path (reverse (case phase
                           "projects" [root other plain]
                           "window-choice" [root other]
                           "last" [other]
                           "unavailable" [missing other]
                           []))]
      (projects/remember-project! preferences path))
    (let [driver
          (Thread.
           (fn []
             (try
               (await! #(try (fx! (fn [] true)) (catch IllegalStateException _ false)))
               (cond
                 loading-phase?
                 (loading-checks! phase startup-entered startup-gate data-entered data-gate opened)
                 (#{"empty" "unavailable"} phase)
                 (let [p (ready-picker!)]
                   (check! (empty? @opened) "picker startup created a server")
                   (when (= "unavailable" phase)
                     (check! (str/includes? (message) missing) "missing last project was not explained"))
                   (fx! #(.fire (.lookup (.getRoot (.getScene p)) "#cancel-picker"))))
                 :else
                 (do
                   (await! #(fx! (fn [] (some loaded? (project-windows)))))
                   (let [original (fx! #(first (project-windows)))
                         expected (if (= "last" phase) other root)]
                     (check! (str/ends-with? (fx! #(.getTitle original)) expected) "wrong startup project")
                     (cond
                       (= "last" phase) (fx! #(close-project! original))
                       (= "window-choice" phase)
                       (window-choice-checks! original root other preferences system fail-write? fail-other? fail-load? fail-data? opened stopped)
                       :else
                       (do
                         ;; Cancelling a picker must not touch the original draft.
                         (fx! #(js original "Array.from(document.querySelectorAll('button')).find(b=>b.textContent==='New pipeline').click()"))
                         (await! #(fx! (fn [] (= true (js original "!!document.querySelector('#pipeline-name')")))))
                         (let [p (open-picker! original)]
                           (fx! #(.fire (.lookup (.getRoot (.getScene p)) "#cancel-picker"))))
                         (check! (fx! #(.isShowing original)) "cancelling closed original")
                         (check! (fx! #(= true (js original "!!document.querySelector('#pipeline-name')"))) "picker replaced original editor")
                         ;; A non-Git selection requires confirmation, and Cancel changes nothing.
                         (open-picker! original)
                         (select-recent! plain)
                         (respond-to-init! ButtonType/CANCEL)
                         (ready-picker!)
                         (check! (str/includes? (message) "cancelled") "cancellation has no explanation")
                         (check! (not (.exists (io/file plain ".git"))) "Cancel initialized a repository")
                         ;; Git disappearing after startup is also a clear picker error.
                         (reset! missing-git? true)
                         (select-recent! plain)
                         (ready-picker!)
                         (check! (str/includes? (message) "PATH") "missing Git was not explained")
                         (reset! missing-git? false)
                         (select-recent! plain)
                         (respond-to-init! ButtonType/OK)
                         (respond-to-window! "New window")
                         (await! #(fx! (fn [] (and (= 2 (count (project-windows)))
                                                 (every? loaded? (project-windows))))))
                         (check! (.isDirectory (io/file plain ".git")) "confirmed init did not create Git metadata")
                         (let [new-window (fx! #(first (remove #{original} (project-windows))))]
                           (fx! #(close-project! new-window)))
                         (await! #(= 1 (count @stopped)))
                         (check! (fx! #(.isShowing original)) "closing one window closed another")
                         ;; Server startup failure keeps the picker and original usable.
                         (open-picker! original)
                         (reset! fail-other? true)
                         (select-recent! other)
                         (respond-to-window! "New window")
                         (ready-picker!)
                         (check! (str/includes? (message) "test server failure") "server error was not shown")
                         (check! (not= other (first (projects/read-recents preferences))) "failed open changed last project")
                         (reset! fail-other? false)
                         (select-recent! other)
                         (respond-to-window! "New window")
                         (await! #(fx! (fn [] (and (= 2 (count (project-windows)))
                                                 (every? loaded? (project-windows))))))
                         ;; Selecting the same project again opens another independent window.
                         (open-picker! original)
                         (select-recent! root)
                         (respond-to-window! "New window")
                         (await! #(fx! (fn [] (and (= 3 (count (project-windows)))
                                                 (every? loaded? (project-windows))))))
                         (doseq [stage (fx! project-windows)]
                           (fx! #(close-project! stage))))))))
               (catch Throwable failure
                 (reset! error failure)
                 (try (fx! #(doseq [window (vec (Window/getWindows))] (.hide window)))
                      (catch Throwable _ nil)))
               (finally
                 (deliver startup-gate true)
                 (deliver data-gate true)
                 (deliver done true))))
           "project-picker-test")]
      (.setDaemon driver true)
      (.start driver)
      (let [code (with-redefs [projects/startup-selection
                              (fn [_ paths]
                                (when loading-phase?
                                  (check! (not (Platform/isFxApplicationThread)) "startup lookup blocked the FX thread")
                                  (deliver startup-entered true)
                                  @startup-gate
                                  (when (= phase "loading-error") (throw (ex-info "test startup failure" {}))))
                                (original-selection (if (#{"projects" "window-choice" "loading-project"} phase) root plain) paths))
                              git/startup-problem (fn [] (if @missing-git? "Git is not on PATH." (original-preflight)))
                              service/view (fn [path branch]
                                             (when (and (= phase "loading-project") (= path root))
                                               (deliver data-entered true)
                                               @data-gate)
                                             (if (and @fail-data? (= path other))
                                               {:error :test-project-data-failure}
                                               (original-view path branch)))
                              desktop/system-theme (fn [] @system)
                              drafts/write! (fn [& args]
                                              (if @fail-write?
                                                {:error :test-save-failure}
                                                (apply original-write args)))
                              server/start! (fn [opts]
                                              (when (and @fail-other? (= other (:root opts)))
                                                (throw (ex-info "test server failure" {})))
                                              (let [{:keys [port stop] :as s} (if (and @fail-load? (= other (:root opts)))
                                                                                  (broken-server!) (original-start opts))]
                                                (swap! opened conj opts)
                                                (assoc s :stop #(do (stop) (swap! stopped conj port)))))]
                   (cli/run-cli! []))]
        (try
          (check! (deref done 5000 false) "project driver did not finish")
          (when @error (throw @error))
          (check! (= (if (= phase "loading-error") 1 0) code) (str "desktop exit " code))
          (check! (= (count @opened) (count @stopped)) "server leaked after windows closed")
          (println "DESKTOP_PROBE_OK" phase)
          (shutdown-agents)
          (System/exit 0)
          (catch Throwable failure
            (.printStackTrace failure)
            (System/exit 1)))))))
