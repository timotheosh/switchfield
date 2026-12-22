(ns selfdidactic.ui.project-probe
  "Native project-picker checks in a separate JVM with disposable preferences."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [selfdidactic.cli :as cli]
            [selfdidactic.git :as git]
            [selfdidactic.harness :as harness]
            [selfdidactic.ui.desktop :as desktop]
            [selfdidactic.ui.projects :as projects]
            [selfdidactic.ui.server :as server])
  (:import [javafx.application Platform]
           [javafx.scene.web WebView]
           [javafx.scene.control ButtonType]
           [javafx.stage Window WindowEvent]))

(defn- check! [value message]
  (when-not value (throw (ex-info message {}))))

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
  (and stage (= true (js stage "!!window.switchfieldDesktopHost && !!document.querySelector('nav.tabs')"))))

(defn- close-project! [stage]
  (.fireEvent stage (WindowEvent. stage WindowEvent/WINDOW_CLOSE_REQUEST)))

(defn- ready-picker! []
  (await! #(fx! (fn [] (when-let [p (picker)]
                         (not (.isDisabled (.lookup (.getRoot (.getScene p)) "#open-folder")))))))
  (fx! picker))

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
           (check! (str/includes? (.getContentText pane) "git init") "initialization command is not explained")
           (.fire (.lookupButton pane button))))))

(defn -main [root phase]
  (let [other (temp-dir)
        plain (temp-dir)
        missing (str plain "/missing")
        preferences (projects/preferences)
        original-selection projects/startup-selection
        original-start server/start!
        original-preflight git/startup-problem
        missing-git? (atom false)
        fail-other? (atom false)
        opened (atom [])
        stopped (atom #{})
        error (atom nil)
        done (promise)]
    (git/initialize! other)
    (check! (= :ok (:process (harness/start
                              ["git" "-c" "user.name=Test" "-c" "user.email=test@example.invalid"
                               "commit" "--allow-empty" "-qm" "init"] other))) "fixture init failed")
    (.clear (.node preferences "recent-projects"))
    (doseq [path (reverse (case phase
                           "projects" [root other plain]
                           "last" [other]
                           "unavailable" [missing other]
                           []))]
      (projects/remember-project! preferences path))
    (let [driver
          (Thread.
           (fn []
             (try
               (await! #(try (fx! (fn [] true)) (catch IllegalStateException _ false)))
               (if (#{"empty" "unavailable"} phase)
                 (let [p (ready-picker!)]
                   (check! (empty? @opened) "picker startup created a server")
                   (when (= "unavailable" phase)
                     (check! (str/includes? (message) missing) "missing last project was not explained"))
                   (fx! #(.fire (.lookup (.getRoot (.getScene p)) "#cancel-picker"))))
                 (do
                   (await! #(fx! (fn [] (some loaded? (project-windows)))))
                   (let [original (fx! #(first (project-windows)))
                         expected (if (= "last" phase) other root)]
                     (check! (str/ends-with? (fx! #(.getTitle original)) expected) "wrong startup project")
                     (if (= "last" phase)
                       (fx! #(close-project! original))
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
                         (ready-picker!)
                         (check! (str/includes? (message) "test server failure") "server error was not shown")
                         (check! (not= other (first (projects/read-recents preferences))) "failed open changed last project")
                         (reset! fail-other? false)
                         (select-recent! other)
                         (await! #(fx! (fn [] (and (= 2 (count (project-windows)))
                                                 (every? loaded? (project-windows))))))
                         ;; Selecting the same project again opens another independent window.
                         (open-picker! original)
                         (select-recent! root)
                         (await! #(fx! (fn [] (and (= 3 (count (project-windows)))
                                                 (every? loaded? (project-windows))))))
                         (doseq [stage (fx! project-windows)]
                           (fx! #(close-project! stage))))))))
               (catch Throwable failure
                 (reset! error failure)
                 (try (fx! #(doseq [window (vec (Window/getWindows))] (.hide window)))
                      (catch Throwable _ nil)))
               (finally (deliver done true))))
           "project-picker-test")]
      (.setDaemon driver true)
      (.start driver)
      (let [code (with-redefs [projects/startup-selection (fn [_ paths]
                                                          (original-selection (if (= phase "projects") root plain) paths))
                              git/startup-problem (fn [] (if @missing-git? "Git is not on PATH." (original-preflight)))
                              desktop/system-theme (constantly "dark")
                              server/start! (fn [opts]
                                              (when (and @fail-other? (= other (:root opts)))
                                                (throw (ex-info "test server failure" {})))
                                              (let [{:keys [port stop] :as s} (original-start opts)]
                                                (swap! opened conj opts)
                                                (assoc s :stop #(do (stop) (swap! stopped conj port)))))]
                   (cli/run-cli! []))]
        (try
          (check! (deref done 5000 false) "project driver did not finish")
          (when @error (throw @error))
          (check! (zero? code) (str "desktop exit " code))
          (check! (= (count @opened) (count @stopped)) "server leaked after windows closed")
          (println "DESKTOP_PROBE_OK" phase)
          (shutdown-agents)
          (System/exit 0)
          (catch Throwable failure
            (.printStackTrace failure)
            (System/exit 1)))))))
