(ns selfdidactic.ui.desktop-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [selfdidactic.harness :as harness]
            [selfdidactic.launcher :as launcher]
            [selfdidactic.ui.desktop :as desktop]
            [selfdidactic.ui.desktop-model :as model]))

(deftest bundled-application-icons
  (doseq [size [16 32 48 64 128 256 512]]
    (let [resource (io/resource (if (= size 512) "icons/switchfield.png"
                                  (str "icons/switchfield-" size ".png")))]
      (is (some? resource))
      (when resource
        (with-open [stream (io/input-stream resource)]
          (let [image (javax.imageio.ImageIO/read stream)]
            (is (= [size size] [(.getWidth image) (.getHeight image)]))
            (is (.hasAlpha (.getColorModel image)))
            ;; At 16px the rounded edge's antialiasing reaches the corner pixel.
            (is (< (unsigned-bit-shift-right (.getRGB image 0 0) 24) 64))
            (let [tile (java.awt.Color. (.getRGB image (quot size 2) (quot size 8)) true)]
              (is (>= (.getAlpha tile) 250) "white tile is opaque")
              (is (every? #(>= % 245) [(.getRed tile) (.getGreen tile) (.getBlue tile)])
                  "white tile stays visible on dark themes"))
            (is (some #(pos? (unsigned-bit-shift-right % 24))
                      (.getRGB image 0 0 size size nil 0 size)))))))))

(deftest bundled-startup-artwork
  (let [resource (io/resource "switchfield.png")]
    (is (some? resource))
    (when resource
      (with-open [stream (io/input-stream resource)]
        (let [image (javax.imageio.ImageIO/read stream)]
          (is (some? image))
          (when image
            (is (pos? (.getWidth image)))
            (is (pos? (.getHeight image)))))))))

(deftest desktop-close-decisions
  (is (nil? (model/close-problem nil)))
  (is (nil? (model/close-problem {:dirty? false})))
  (is (some? (model/close-problem {:dirty? true})))
  (is (some? (model/close-problem {:save-error "disk full"})))
  (is (some? (model/close-problem {:saving? true :dirty? false}))))

(deftest explicit-themes-override-system-appearance
  (is (= "dark" (model/effective-theme "system" "dark")))
  (is (= "light" (model/effective-theme "system" "light")))
  (is (= "light" (model/effective-theme "light" "dark")))
  (is (= "dark" (model/effective-theme "dark" "light")))
  (is (= "system" (model/theme-choice "corrupt preference"))))

(deftest linux-appearance-settings
  (is (= "dark" (model/portal-theme "(<uint32 1>,)")))
  (is (= "light" (model/portal-theme "(<uint32 2>,)")))
  (is (nil? (model/portal-theme "(<uint32 0>,)")))
  (is (nil? (model/portal-theme "unavailable")))
  (with-redefs [harness/start (fn [argv _ _]
                               (if (= "gdbus" (first argv))
                                 {:process :ok :out "(<uint32 1>,)"}
                                 (throw (AssertionError. "portal preference takes precedence"))))]
    (is (= "dark" (desktop/system-theme))))
  (with-redefs [harness/start (fn [argv _ _]
                               (if (= "gdbus" (first argv))
                                 {:process :harness-error}
                                 {:process :ok :out "'prefer-dark'\n"}))]
    (is (= "dark" (desktop/system-theme)))))

(deftest ^:integration native-close-and-appearance-regressions
  ;; Each launch needs its own JVM because a stopped JavaFX toolkit cannot restart.
  ;; Opt in after compiling the frontend: SWITCHFIELD_TEST_DESKTOP=1 DISPLAY=:0 ...
  (when (= "1" (System/getenv "SWITCHFIELD_TEST_DESKTOP"))
    (let [root (str (java.nio.file.Files/createTempDirectory
                     "switchfield-desktop-test-" (make-array java.nio.file.attribute.FileAttribute 0)))
          cwd (System/getProperty "user.dir")
          java (-> (java.lang.ProcessHandle/current) .info .command (.orElse "java"))]
      (doseq [argv [["git" "init" "-q" "-b" "main"]
                    ["git" "-c" "user.name=Test" "-c" "user.email=test@example.invalid"
                     "-c" "commit.gpgsign=false" "commit" "--allow-empty" "-qm" "init"]]]
        (is (= :ok (:process (harness/start argv root)))))
      (io/make-parents (io/file root ".switchfield/pipelines.edn"))
      (spit (io/file root ".switchfield/pipelines.edn")
            "{:pipelines {:sample {:steps [{:command {:args [\"true\"]}}]}} :agents {:review-agent {:harness :hermes :model \"test\" :prompt :p :skills [:attached]}} :prompts {:p {:path \"p.md\"} :q {:path \"q.md\"}} :skills {:attached {:path \"attached\"} :extra {:path \"extra\"}} :harnesses {:test-shell {:command \"true\"}}}")
      (doseq [[phase probe] (concat
                             (map #(vector % "selfdidactic.ui.desktop-probe")
                                  ["theme-dropdown" "save-close" "reopen" "failed-close" "blur-close" "shared-dropdowns"])
                             (map #(vector % "selfdidactic.ui.project-probe")
                                  ["projects" "last" "unavailable" "empty" "window-choice"
                                   "loading-project" "loading-picker" "loading-cancel" "loading-error"]))]
        (testing phase
          (let [result (harness/start
                        [java (str "-Duser.home=" root "/home")
                         (str "-Djava.util.prefs.userRoot=" root "/preferences")
                         "--add-opens=java.base/java.nio=ALL-UNNAMED"
                         "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED"
                         "-cp" (System/getProperty "java.class.path")
                         "clojure.main" "-m" probe root phase]
                        cwd {:timeout-ms 90000})]
            (is (= :ok (:process result)) (pr-str result))
            (is (str/includes? (:out result) "DESKTOP_PROBE_OK") (pr-str result))))))))

(deftest ^:integration early-java-entry-native-regressions
  (when (= "1" (System/getenv "SWITCHFIELD_TEST_DESKTOP"))
    (launcher/launcher-class!)
    (let [root (str (java.nio.file.Files/createTempDirectory
                     "switchfield-java-entry-" (make-array java.nio.file.attribute.FileAttribute 0)))
          output (str (io/file root "probe-classes"))
          classpath (str/join java.io.File/pathSeparator
                              (map #(.getCanonicalPath (io/file %))
                                   (str/split (System/getProperty "java.class.path")
                                              (re-pattern java.io.File/pathSeparator))))
          compiler (javax.tools.ToolProvider/getSystemJavaCompiler)
          java (-> (java.lang.ProcessHandle/current) .info .command (.orElse "java"))]
      (is (some? compiler) "Native launcher regression tests need a JDK")
      (when compiler
        (.mkdirs (io/file output))
        (is (zero? (.run compiler nil System/out System/err
                         (into-array String ["--release" "17" "-proc:none" "-cp" classpath "-d" output
                                             "test-java/selfdidactic/DesktopLauncherProbe.java"]))))
        (is (= :ok (:process (harness/start ["git" "init" "-q" "-b" "main"] root))))
        (io/make-parents (io/file root ".switchfield/pipelines.edn"))
        (spit (io/file root ".switchfield/pipelines.edn")
              "{:pipelines {:sample {:steps [{:command {:args [\"true\"]}}]}}}")
        (doseq [mode ["normal" "cancel"]]
          (testing mode
            (let [result (harness/start
                          (cond-> [java (str "-Duser.home=" root "/home")
                                   (str "-Djava.util.prefs.userRoot=" root "/preferences")
                                   "--add-opens=java.base/java.nio=ALL-UNNAMED"
                                   "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED"
                                   "-cp" (str classpath java.io.File/pathSeparator output)
                                   "selfdidactic.DesktopLauncherProbe"]
                            (= mode "cancel") (conj "cancel"))
                          root {:env {"SWITCHFIELD_STARTUP_TIMING" "1"} :timeout-ms 90000})
                  times (into {} (for [[_ event value] (re-seq #"(?m)^\[startup\] (\S+) (\d+)ms" (:err result))]
                                   [event (parse-long value)]))]
              (is (= :ok (:process result)) (pr-str result))
              (is (str/includes? (:out result) (if (= mode "cancel") "LAUNCHER_CANCEL_OK" "LAUNCHER_PROBE_OK"))
                  (pr-str result))
              (when (= mode "normal")
                (is (every? times ["splash-visible" "clojure-start" "cli-ready" "ui-ready"]) (pr-str result))
                (when (every? times ["splash-visible" "clojure-start"])
                  (is (<= (times "splash-visible") (times "clojure-start"))))))))))))
