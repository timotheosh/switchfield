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

(def ^:private desktop-basis
  "The desktop JAR adds JavaFX; the base basis has none."
  (delay (b/create-basis {:aliases [:desktop]})))
(defn- uber-opts [opts]
  (assoc opts
         :lib lib :main launcher-main
         :uber-file (format "target/%s.jar" lib)
         :basis @desktop-basis
         :class-dir class-dir
         :src-dirs ["src"]
         :ns-compile [main 'selfdidactic.cli]))

(defn compile-java
  "Compile the early launcher without starting JavaFX or loading the application."
  [opts]
  (b/javac {:src-dirs ["src-java"] :class-dir (or (:class-dir opts) class-dir)
            :basis (or (:basis opts) @desktop-basis)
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

;; Optional LZ4 JNI libraries; lz4-java falls back to its pure-Java implementation without them.
(def ^:private native-excludes
  ["net/jpountz/util/.*/.*/.*\\.(so|dylib|dll|jnilib)"
   ".*\\.(so|dylib|dll|jnilib)"])
(def ^:private native-magics
  "Leading bytes of ELF, Mach-O (32/64, both endians, fat) and PE (MZ) binaries."
  [[0x7f 0x45 0x4c 0x46] [0xfe 0xed 0xfa 0xce] [0xfe 0xed 0xfa 0xcf]
   [0xce 0xfa 0xed 0xfe] [0xcf 0xfa 0xed 0xfe] [0xca 0xfe 0xba 0xbe] [0x4d 0x5a]])
(defn- native-magic? [^bytes head]
  (some (fn [magic] (and (>= (alength head) (count magic))
                         (every? true? (map-indexed #(= (bit-and (aget head %1) 0xff) %2) magic))))
        native-magics))
(defn- native-entries
  "Names of JAR entries that look like native binaries by extension or magic bytes.
  Class files start with CAFEBABE, which equals the fat Mach-O magic, so skip .class."
  [jar]
  (with-open [zip (java.util.zip.ZipFile. (str jar))]
    (vec (for [e (enumeration-seq (.entries zip)) :when (not (.isDirectory e))
               :let [n (.getName e)]
               :when (or (re-find #"(?i)\.(so|dll|dylib|jnilib)$" n)
                         (and (not (.endsWith n ".class"))
                              (with-open [in (.getInputStream zip e)]
                                (let [head (byte-array 4)]
                                  (.readNBytes in head 0 4)
                                  (native-magic? head)))))]
           n))))
(defn verify-native-free
  "Throw if the JAR holds any native binary."
  [{:keys [jar] :or {jar "target/switchfield-jvm.jar"} :as opts}]
  (when-let [found (seq (native-entries jar))]
    (throw (ex-info "Native binaries remain in the portable JAR" {:jar jar :entries (vec found)})))
  (println "No native binaries in" jar)
  opts)
(defn uber-jvm
  "Build the portable JVM uberjar from the base basis: no JavaFX, no DesktopStartup."
  [opts]
  (when-not (.isFile (java.io.File. "resources/public/js/main.js"))
    (throw (ex-info "Compile the front end before building the uberjar (resources/public/js/main.js is missing)" {})))
  (let [start (System/nanoTime)
        classes "target/classes-jvm"
        jar "target/switchfield-jvm.jar"
        basis (b/create-basis {})
        opts (assoc opts :lib lib :main launcher-main :uber-file jar :basis basis
                    :class-dir classes :src-dirs ["src"] :ns-compile [main 'selfdidactic.cli]
                    :exclude native-excludes)]
    (b/delete {:path classes})
    (b/delete {:path jar})
    (b/copy-dir {:src-dirs ["resources" "src"] :target-dir classes})
    ;; Launcher.java reaches DesktopStartup only by reflection, so compile it alone.
    (b/process {:command-args ["javac" "--release" "17" "-proc:none" "-d" classes
                               "src-java/selfdidactic/Launcher.java"]})
    (when-not (.isFile (java.io.File. classes "selfdidactic/Launcher.class"))
      (throw (ex-info "Launcher compilation failed" {})))
    (b/compile-clj opts)
    (b/uber opts)
    (verify-native-free {:jar jar})
    (println (format "Built %s: %.1f MiB in %.1fs" jar
                     (/ (.length (java.io.File. jar)) 1048576.0)
                     (/ (- (System/nanoTime) start) 1e9))))
  opts)
(defn ci "Run the CI pipeline of tests (and build the uberjar)." [opts]
  (test opts)
  (b/delete {:path "target"})
  (println "\nBuilding front end...")
  (doseq [cmd [["npm" "ci"] ["npx" "shadow-cljs" "release" "app"]]]
    (when-not (zero? (:exit (b/process {:command-args cmd})))
      (throw (ex-info "Front-end build failed" {:cmd cmd}))))
  (uber opts))
