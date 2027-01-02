(ns selfdidactic.launcher-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [selfdidactic.harness :as harness]
            [selfdidactic.launcher :as launcher]
            [selfdidactic.version :as version]))

(defn- process-classpath [excluded]
  (str/join java.io.File/pathSeparator
            (remove excluded
                    (map #(.getCanonicalPath (io/file %))
                         (str/split (System/getProperty "java.class.path")
                                    (re-pattern java.io.File/pathSeparator))))))

(deftest source-compilation-only-when-needed
  (is (launcher/compile-needed? [10 20] [nil 30]))
  (is (launcher/compile-needed? [10 20] [30 19]))
  (is (not (launcher/compile-needed? [10 20] [20 30]))))

(deftest missing-git-is-reported-before-loading-clojure-or-javafx
  (launcher/launcher-class!)
  (let [root (str (java.nio.file.Files/createTempDirectory
                   "switchfield-no-git-" (make-array java.nio.file.attribute.FileAttribute 0)))
        classes (str (io/file root "classes.log"))
        classpath (process-classpath #{})
        java (-> (java.lang.ProcessHandle/current) .info .command (.orElse "java"))
        result (harness/start
                [java (str "-Xlog:class+load=info:file=" classes)
                 "-cp" classpath "selfdidactic.Launcher" "--version"]
                root {:env {"PATH" root "DISPLAY" "" "WAYLAND_DISPLAY" ""} :timeout-ms 10000})]
    (is (= 1 (:exit-code result)))
    (is (str/includes? (:err result) "PATH"))
    (let [loaded (slurp classes)]
      (is (not (str/includes? loaded "clojure.")))
      (is (not (str/includes? loaded "javafx."))))))

(deftest headless-source-entry-needs-no-compiled-desktop-launcher
  (let [root (str (java.nio.file.Files/createTempDirectory
                   "switchfield-source-cli-" (make-array java.nio.file.attribute.FileAttribute 0)))
        classes (str (io/file root "classes.log"))
        java (-> (java.lang.ProcessHandle/current) .info .command (.orElse "java"))
        classpath (process-classpath #{(.getCanonicalPath (io/file "target/java-classes"))})]
    ;; If the headless entry tries compiling Java, these files make it fail.
    (doseq [name ["Launcher" "DesktopStartup"]]
      (let [file (io/file root "src-java/selfdidactic" (str name ".java"))]
        (io/make-parents file)
        (spit file "not valid Java")))
    (let [result (harness/start
                  [java
                   (str "-Xlog:class+load=info:file=" classes)
                   "-cp" classpath "clojure.main" "-m" "selfdidactic.switchfield" "--version"]
                  root {:env {"DISPLAY" "" "WAYLAND_DISPLAY" ""} :timeout-ms 60000})]
      (is (= :ok (:process result)) (pr-str result))
      (is (= (str "switchfield " version/program-version) (str/trim (:out result))))
      (is (not (.exists (io/file root "target/java-classes"))))
      (is (not (str/includes? (slurp classes) "javafx."))))))

(defn- launcher-call [method & args]
  (let [cls (launcher/launcher-class!)
        m (first (filter #(= method (.getName %)) (.getDeclaredMethods cls)))]
    (.setAccessible m true)
    (.invoke m nil (object-array args))))

(deftest no-arguments-choose-headless-only-without-the-desktop-launcher
  (is (= ["--headless"] (vec (launcher-call "effectiveArgs" (make-array String 0) false))))
  (is (= [] (vec (launcher-call "effectiveArgs" (make-array String 0) true))))
  (is (= ["--version"] (vec (launcher-call "effectiveArgs" (into-array String ["--version"]) false))))
  (is (= ["--version"] (vec (launcher-call "effectiveArgs" (into-array String ["--version"]) true)))))

(deftest desktop-launcher-class-is-detected-only-when-present
  ;; Desktop builds keep opening the desktop UI; base (portable) classpaths lack DesktopStartup.
  (is (= (some? (io/resource "selfdidactic/DesktopStartup.class"))
         (launcher-call "desktopAvailable"))))
