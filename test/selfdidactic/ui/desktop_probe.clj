(ns selfdidactic.ui.desktop-probe
  "Native integration helper. Runs against a disposable project and preferences."
  (:require [clojure.string :as str]
            [selfdidactic.cli :as cli]
            [selfdidactic.git :as git]
            [selfdidactic.ui.desktop :as desktop]
            [selfdidactic.ui.drafts :as drafts]
            [selfdidactic.ui.timetable-service :as service])
  (:import [javafx.application Platform]
           [javafx.scene.input KeyCode MouseButton]
           [javafx.scene.robot Robot]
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
                  (js (str "document.querySelector('.theme-dropdown').open=true;"
                           "document.querySelector('.theme-dropdown [data-value=\"" theme "\"]').click()")))
        click! (fn [selector]
                 (await! #(= true (js (str "!!document.querySelector('" selector "')"))))
                 (js (str "document.querySelector('" selector "').scrollIntoView({block:'center'})"))
                 ;; Let WebView paint a scroll before sending screen coordinates.
                 (Thread/sleep 100)
                 (fx! (fn []
                        (.toFront @stage)
                        (.requestFocus @stage)
                        (let [web (.getRoot (.getScene @stage))
                              origin (.localToScreen web 0.0 0.0)
                              rect (str "document.querySelector('" selector "').getBoundingClientRect()")
                              x (.executeScript @engine (str rect ".x+" rect ".width/2"))
                              y (.executeScript @engine (str rect ".y+" rect ".height/2"))
                              robot (Robot.)]
                          (.mouseMove robot (+ (.getX origin) x) (+ (.getY origin) y))
                          (.mousePress robot (into-array MouseButton [MouseButton/PRIMARY])))))
                 (Thread/sleep 100)
                 (fx! #(.mouseRelease (Robot.) (into-array MouseButton [MouseButton/PRIMARY])))
                 (Thread/sleep 100))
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
                                              "!!document.querySelector('nav.navigation-items button[aria-current=page]:not(:disabled)') && !!window.switchfieldDesktopHost")))))
                  (catch IllegalStateException _ false))))
             (cond
               (= "shared-dropdowns" phase)
               (let [pick! (fn [label value]
                             (let [selector (str "details[data-label=\"" label "\"]")]
                               (await! #(= true (js (str "!!document.querySelector('" selector "')"))))
                               (click! (str selector " summary"))
                               (click! (str selector " [data-value=\"" value "\"]"))))
                     button! (fn [text]
                               (await! #(= true (js (str "Array.from(document.querySelectorAll('button')).some(b=>b.textContent==='" text "'&&!b.disabled)"))))
                               (js (str "var b=Array.from(document.querySelectorAll('button')).find(b=>b.textContent==='" text "');"
                                        "var menu=b.closest('details');if(menu)menu.open=true;b.click()")))
                     selected? (fn [label value]
                                 (= value (js (str "document.querySelector('details[data-label=\"" label "\"] [aria-pressed=true]').dataset.value"))))]
                 (button! "Agents")
                 (await! #(= true (js "!!document.querySelector('details[data-label=harness]')")))
                 (check! (= 0 (js "document.querySelectorAll('select').length")) "resource editor still uses native selects")
                 (pick! "harness" "test-shell")
                 (await! #(selected? "harness" "test-shell"))
                 (pick! "expects" "findings")
                 (await! #(selected? "expects" "findings"))
                 (pick! "expects" "")
                 (await! #(selected? "expects" ""))
                 (pick! "Prompt" "q")
                 (await! #(selected? "Prompt" "q"))
                 (pick! "Add skill" "extra")
                 (await! #(= true (js "document.querySelector('details[data-label=\"Add skill\"] [data-value=extra]').disabled")))
                 (check! (= "Add a skill…" (js "document.querySelector('details[data-label=\"Add skill\"] .dropdown-value').textContent")) "skill picker did not reset to placeholder")
                 (js "document.querySelector('details[data-label=\"Add skill\"] summary').dispatchEvent(new KeyboardEvent('keydown',{key:'ArrowDown',bubbles:true}));document.activeElement.dispatchEvent(new KeyboardEvent('keydown',{key:'ArrowDown',bubbles:true}))")
                 (check! (= "+new" (js "document.activeElement.dataset.value")) "keyboard did not skip attached skills")
                 (js "document.activeElement.dispatchEvent(new KeyboardEvent('keydown',{key:'Escape',bubbles:true}))")
                 (pick! "Add skill" "+new")
                 (check! (= false (js "document.querySelector('details[data-label=\"Add skill\"]').open"))
                         "skill option click did not close")
                 (await! #(= true (js "!!document.querySelector('.modal[aria-label=\"New skill\"]')")))
                 (button! "Cancel")
                 (await! #(= false (js "!!document.querySelector('.modal')")))
                 (pick! "Prompt" "+new")
                 (check! (= false (js "document.querySelector('details[data-label=Prompt]').open"))
                         "prompt option click did not close")
                 (await! #(= true (js "!!document.querySelector('.modal[aria-label=\"New prompt\"]')")))
                 (button! "Cancel")
                 (await! #(= false (js "!!document.querySelector('.modal')")))
                 (check! (= :test-shell (get-in (service/view root "main") [:merged :agents :review-agent :harness])) "harness selection was not saved")
                 (check! (= :q (get-in (service/view root "main") [:merged :agents :review-agent :prompt])) "prompt selection was not saved")
                 (check! (= [:attached :extra] (get-in (service/view root "main") [:merged :agents :review-agent :skills])) "skill selection was not saved")
                 (button! "Pipelines")
                 (button! "New pipeline")
                 (await! #(= true (js "!!document.querySelector('#pipeline-name')")))
                 (js "var i=document.querySelector('#pipeline-name');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(i,'dropdown-check');i.dispatchEvent(new Event('input',{bubbles:true}))")
                 (button! "＋ Add step")
                 (pick! "Agent" "+new")
                 (await! #(= true (js "!!document.querySelector('.modal[aria-label=\"New agent\"]')")))
                 (pick! "harness" "test-shell")
                 (click! "details[data-label=harness] summary")
                 (js "document.querySelector('details[data-label=harness] summary').dispatchEvent(new KeyboardEvent('keydown',{key:'Escape',bubbles:true}))")
                 (check! (= true (js "!!document.querySelector('.modal[aria-label=\"New agent\"]')")) "dropdown Escape closed its dialog")
                 (check! (= false (js "document.querySelector('details[data-label=harness]').open")) "dropdown Escape did not close inside dialog")
                 (button! "Cancel")
                 (await! #(= false (js "!!document.querySelector('.modal')")))
                 (pick! "Agent" "review-agent")
                 (button! "Add step")
                 (button! "＋ Add step")
                 (pick! "Agent" "review-agent")
                 (pick! "Redirect to" "review-agent")
                 (button! "Add step")
                 (pick! "Redirect to" "")
                 (await! #(selected? "Redirect to" ""))
                 (pick! "Redirect to" "review-agent")
                 (button! "Pipeline flow")
                 (let [selector ".canvas .node[data-i=\"1\"] details"]
                   (click! (str selector " summary"))
                   (click! (str selector " [data-value=\"\"]"))
                   (await! #(= "" (js "document.querySelector('.canvas .node[data-i=\"1\"] [aria-pressed=true]').dataset.value"))))
                 (check! (= 0 (js "document.querySelectorAll('select').length")) "flow editor still uses native selects")
                 (close!))

               (= "theme-dropdown" phase)
               (do
                 (choose! "dark")
                 (await! (fn [] (= "dark" (js "document.documentElement.dataset.theme"))))
                 (click! ".theme-dropdown summary")
                 (await! (fn [] (= true (js "document.querySelector('.theme-dropdown').open"))))
                 (click! ".theme-dropdown [data-value=light]")
                 (check! (= "light" (js "document.documentElement.dataset.theme")) "real mouse click did not select Light")
                 (doseq [choice ["dark" "system"]]
                   (click! ".theme-dropdown summary")
                   (click! (str ".theme-dropdown [data-value=" choice "]"))
                   (check! (= choice (js "document.querySelector('.theme-dropdown .dropdown-options [aria-pressed=true]').dataset.value")) "real mouse click did not select theme"))
                 (doseq [[choice background foreground] [["dark" "rgb(36, 36, 43)" "rgb(232, 232, 236)"]
                                                        ["light" "rgb(244, 244, 246)" "rgb(26, 26, 26)"]]]
                   (choose! choice)
                   (await! (fn [] (= choice (js "document.querySelector('.theme-dropdown .dropdown-options [aria-pressed=true]').dataset.value"))))
                   (js "document.querySelector('.theme-dropdown').open=true")
                   (check! (= background (js "getComputedStyle(document.querySelector('.theme-dropdown .dropdown-options')).backgroundColor")) "popup background does not follow theme")
                   (check! (= foreground (js "getComputedStyle(document.querySelector('.theme-dropdown .dropdown-options')).color")) "popup text does not follow theme")
                   (check! (= background (js "getComputedStyle(document.querySelector('.theme-dropdown .dropdown-options button[aria-pressed=false]')).backgroundColor")) "option background does not follow theme"))
                 (js "document.querySelector('.theme-dropdown summary').dispatchEvent(new KeyboardEvent('keydown',{key:'ArrowDown',bubbles:true}))")
                 (check! (= "system" (js "document.activeElement.dataset.value")) "ArrowDown did not focus first theme")
                 (js "document.activeElement.dispatchEvent(new KeyboardEvent('keydown',{key:'End',bubbles:true}))")
                 (check! (= "dark" (js "document.activeElement.dataset.value")) "End did not focus last theme")
                 (js "document.activeElement.dispatchEvent(new KeyboardEvent('keydown',{key:'Escape',bubbles:true}))")
                 (check! (= false (js "document.querySelector('.theme-dropdown').open")) "Escape did not close popup")
                 (check! (= true (js "document.activeElement===document.querySelector('.theme-dropdown summary')")) "Escape lost focus")
                 (choose! "system")
                 (await! (fn [] (= "dark" (js "document.documentElement.dataset.theme"))))
                 (check! (= false (js "document.querySelector('.theme-dropdown').open")) "selection did not close popup")
                 (js "document.querySelector('.theme-dropdown').open=true;document.querySelector('h1').click()")
                 (check! (= false (js "document.querySelector('.theme-dropdown').open")) "outside click did not close popup")
                 (js "document.querySelector('.theme-dropdown').open=true;document.querySelector('.theme-dropdown [data-value=dark]').focus()")
                 (fx! (fn []
                        (let [robot (Robot.)]
                          (.keyPress robot KeyCode/TAB)
                          (.keyRelease robot KeyCode/TAB))))
                 (await! (fn [] (= false (js "document.querySelector('.theme-dropdown').open"))))
                 (close!))

               (= "reopen" phase)
               (do
                 (check! (= "dark" (js "document.documentElement.dataset.theme")) "theme was lost across launches/ports")
                 (check! (= "dark" (js "document.querySelector('.theme-dropdown .dropdown-options [aria-pressed=true]').dataset.value")) "saved theme selection was lost")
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
                   (check! (= "system" (js "document.querySelector('.theme-dropdown .dropdown-options [aria-pressed=true]').dataset.value")) "System was converted to a manual theme")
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
               (try (binding [*out* *err*] (println "Probe page:" (js "document.body.innerText")))
                    (catch Throwable _ nil))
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
