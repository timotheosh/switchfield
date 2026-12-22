(ns selfdidactic.ui.desktop-probe
  "Native integration helper. Runs against a disposable project and preferences."
  (:require [clojure.string :as str]
            [selfdidactic.cli :as cli]
            [selfdidactic.git :as git]
            [selfdidactic.ui.desktop :as desktop]
            [selfdidactic.ui.drafts :as drafts]
            [selfdidactic.ui.timetable-service :as service])
  (:import [javafx.application Platform]
           [javafx.stage Window WindowEvent]
           [javafx.scene.web WebView]))

(defn- check! [value message]
  (when-not value (throw (ex-info message {}))))

(defn- fx! [f]
  (let [result (promise)]
    (Platform/runLater (fn []
                        (try (deliver result {:value (f)})
                             (catch Throwable error (deliver result {:error error})))))
    (let [r (deref result 10000 {:error (ex-info "FX callback timed out" {})})]
      (if-let [error (:error r)] (throw error) (:value r)))))

(defn- await! [predicate]
  (let [deadline (+ (System/currentTimeMillis) 20000)]
    (loop []
      (when-not (predicate)
        (check! (< (System/currentTimeMillis) deadline) "desktop condition timed out")
        (Thread/sleep 50)
        (recur)))))

(defn -main [root phase]
  (let [stage (atom nil)
        engine (atom nil)
        error (atom nil)
        driver-done (promise)
        system (atom (if (= "reopen" phase) "light" "dark"))
        fail-write? (atom (= "failed-close" phase))
        original-write drafts/write!
        original-apply service/apply-ops!
        draft-name (if @fail-write? "retry-close" "close-review")
        js (fn [script] (fx! (fn [] (.executeScript @engine script))))
        choose! (fn [theme]
                  (js (str "var s=document.querySelector('.theme select');s.value='" theme
                           "';s.dispatchEvent(new Event('change',{bubbles:true}))")))
        close! (fn [] (fx! (fn [] (.fireEvent @stage (WindowEvent. @stage WindowEvent/WINDOW_CLOSE_REQUEST)))))
        driver
        (Thread.
         (fn []
           (try
             (await!
              (fn []
                (try
                  (fx! (fn []
                         (when-let [window (first (filter #(instance? WebView (.getRoot (.getScene %))) (Window/getWindows)))]
                           (reset! stage window)
                           (reset! engine (.getEngine (.getRoot (.getScene window)))))
                         (and @engine (= true (.executeScript @engine
                                              "!!document.querySelector('nav.tabs') && !!window.switchfieldDesktopHost")))))
                  (catch IllegalStateException _ false))))
             (cond
               (= "reopen" phase)
               (do
                 (check! (= "dark" (js "document.documentElement.dataset.theme")) "theme was lost across launches/ports")
                 (check! (= "dark" (js "document.querySelector('.theme select').value")) "saved theme selection was lost")
                 (choose! "system")
                 (await! (fn [] (= "light" (js "document.documentElement.dataset.theme"))))
                 (reset! system "dark")
                 (js "window.switchfieldDesktopHost.saveTheme('system')")
                 (await! (fn [] (= "dark" (js "document.documentElement.dataset.theme"))))
                 (choose! "light")
                 (check! (= "light" (js "document.documentElement.dataset.theme")) "system appearance overrode explicit Light")
                 (close!))
               (= "blur-close" phase)
               (do
                 (js "Array.from(document.querySelectorAll('nav button')).find(b=>b.textContent==='Agents').click()")
                 (await! (fn [] (= true (js "Array.from(document.querySelectorAll('label')).some(l=>l.textContent.trim().startsWith('description'))"))))
                 (js "var d=Array.from(document.querySelectorAll('label')).find(l=>l.textContent.trim().startsWith('description')).querySelector('input');d.focus();d.value='saved on native close'")
                 (close!)
                 (Thread/sleep 100)
                 (check! (fx! (fn [] (.isShowing @stage))) "closed before the blurred field write completed"))
               :else
               (do
                 (when (= "save-close" phase)
                   (check! (= "dark" (js "document.documentElement.dataset.theme")) "System did not apply native dark preference")
                   (check! (= "system" (js "document.querySelector('.theme select').value")) "System was converted to a manual theme")
                   (choose! "dark"))
                 (js "Array.from(document.querySelectorAll('button')).find(b=>b.textContent==='New pipeline').click()")
                 (await! (fn [] (= true (js "!!document.querySelector('#pipeline-name')"))))
                 (js (str "var i=document.querySelector('#pipeline-name');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(i,'"
                          draft-name "');i.dispatchEvent(new Event('input',{bubbles:true}))"))
                 (Thread/sleep 100)
                 (close!)
                 (Thread/sleep 100)
                 (check! (fx! (fn [] (.isShowing @stage))) "closed before the draft write completed")
                 (when @fail-write?
                   (await! (fn [] (str/includes? (str (js "document.body.innerText")) "could not be saved")))
                   (check! (fx! (fn [] (.isShowing @stage))) "failed autosave closed the window")
                   (reset! fail-write? false)
                   (close!))))
             (catch Throwable failure
               (reset! error failure)
               (try (fx! (fn [] (when @stage (.hide @stage)))) (catch Throwable _ nil)))
             (finally (deliver driver-done true))))
         "desktop-test-driver")]
    (.setDaemon driver true)
    (.start driver)
    (let [code (with-redefs [git/toplevel (constantly root)
                            desktop/system-theme (fn [] @system)
                            service/apply-ops! (fn [& args]
                                                 (Thread/sleep 250)
                                                 (apply original-apply args))
                            drafts/write! (fn [& args]
                                            (Thread/sleep 250)
                                            (if @fail-write?
                                              {:error :test-save-failure}
                                              (apply original-write args)))]
                 (cli/run-cli! []))]
      (try
        (check! (deref driver-done 5000 false) "desktop driver did not finish")
        (check! (zero? code) (str "desktop exit " code))
        (when @error (throw @error))
        (when (#{"save-close" "failed-close"} phase)
          (check! (contains? (drafts/read-all root "main") (keyword draft-name))
                  "native close lost the pending draft"))
        (when (= "blur-close" phase)
          (check! (= "saved on native close"
                     (get-in (service/view root "main") [:merged :agents :review-agent :description]))
                  "native close lost the blurred field write"))
        (println "DESKTOP_PROBE_OK" phase)
        (shutdown-agents)
        (System/exit 0)
        (catch Throwable failure
          (.printStackTrace failure)
          (System/exit 1))))))
