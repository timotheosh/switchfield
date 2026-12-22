(ns build
  (:refer-clojure :exclude [test])
  (:require [clojure.tools.build.api :as b]
            [selfdidactic.version :as app-version]))

(def lib 'net.clojars.selfdidactic/switchfield)
(def version app-version/program-version)
(def main 'selfdidactic.switchfield)
(def launcher-main 'selfdidactic.Launcher)
(def class-dir "target/classes")

(defn test "Run all the tests." [opts]
  (let [basis    (b/create-basis {:aliases [:test]})
        cmds     (b/java-command
                  {:basis     basis
                   :main      'clojure.main
                   :main-args ["-m" "cognitect.test-runner"]})
        {:keys [exit]} (b/process cmds)]
    (when-not (zero? exit) (throw (ex-info "Tests failed" {}))))
  opts)

(defn- uber-opts [opts]
  (assoc opts
         :lib lib :main launcher-main
         :uber-file (format "target/%s.jar" lib)
         ;; Datalevin needs these opened; `java -jar` has no jvm-opts of its own.
         :manifest {"Add-Opens" "java.base/java.nio java.base/sun.nio.ch"}
         :basis (b/create-basis {})
         :class-dir class-dir
         :src-dirs ["src"]
         :ns-compile [main 'selfdidactic.cli]))

(defn compile-java
  "Compile the early launcher without starting JavaFX or loading the application."
  [opts]
  (b/javac {:src-dirs ["src-java"] :class-dir (or (:class-dir opts) class-dir)
            :basis (or (:basis opts) (b/create-basis {}))
            :javac-opts ["--release" "17" "-proc:none"]})
  opts)

(defn uber "Build the platform's uberjar using an already compiled front end." [opts]
  (when-not (.isFile (java.io.File. "resources/public/js/main.js"))
    (throw (ex-info "Compile the front end before building the uberjar" {})))
  (b/delete {:path class-dir})
  (let [opts (uber-opts opts)]
    (println "\nCopying source...")
    (b/copy-dir {:src-dirs ["resources" "src"] :target-dir class-dir})
    (compile-java opts)
    (println (str "\nCompiling " main "..."))
    (b/compile-clj opts)
    (println "\nBuilding JAR..." (:uber-file opts))
    (b/uber opts))
  opts)

(defn ci "Run the CI pipeline of tests (and build the uberjar)." [opts]
  (test opts)
  (b/delete {:path "target"})
  (println "\nBuilding front end...")
  (doseq [cmd [["npm" "ci"] ["npx" "shadow-cljs" "release" "app"]]]
    (when-not (zero? (:exit (b/process {:command-args cmd})))
      (throw (ex-info "Front-end build failed" {:cmd cmd}))))
  (uber opts))
