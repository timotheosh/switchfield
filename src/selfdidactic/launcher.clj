(ns selfdidactic.launcher
  "Build the tiny Java launcher on source runs; packaged runs already contain it."
  (:require [clojure.java.io :as io]
            [selfdidactic.startup :as startup])
  (:import [clojure.lang DynamicClassLoader RT]
           [javax.tools ToolProvider]))

(defn compile-needed?
  "Calculate whether Java sources are newer than the compiled entry points."
  [source-times class-times]
  (or (some nil? class-times)
      (> (apply max source-times) (apply min class-times))))

(defn launcher-class!
  "Source launches compile only when necessary. No Clojure application namespaces load here."
  []
  (let [loader (DynamicClassLoader. (RT/baseLoader))
        ;; Without JavaFX (base deps), build only Launcher: it then treats no arguments as --headless.
        names (if (.getResource loader "javafx/application/Platform.class")
                ["Launcher" "DesktopStartup"] ["Launcher"])
        sources (mapv #(io/file (str "src-java/selfdidactic/" % ".java")) names)
        output (io/file "target/java-classes")
        classes (mapv #(io/file output (str "selfdidactic/" % ".class")) names)
        existing (.getResource loader "selfdidactic/Launcher.class")
        local-class? (and existing (= "file" (.getProtocol existing))
                          (= (.getCanonicalFile (first classes))
                             (.getCanonicalFile (io/file (.toURI existing)))))]
    ;; Reuse a JAR or another classpath directory rather than writing build
    ;; outputs into the caller's project.
    (when (and (every? #(.isFile %) sources) (or (nil? existing) local-class?))
      (when (compile-needed? (mapv #(.lastModified %) sources)
                             (mapv #(when (.isFile %) (.lastModified %)) classes))
        (let [compiler (ToolProvider/getSystemJavaCompiler)]
          (when-not compiler
            (throw (ex-info "Running from source needs a JDK to compile the desktop launcher. The packaged JAR needs only Java." {})))
          (.mkdirs output)
          (let [args (into ["--release" "17" "-proc:none" "-classpath" (System/getProperty "java.class.path")
                           "-d" (.getPath output)]
                          (mapv #(.getPath %) sources))]
            (when-not (zero? (.run compiler nil System/out System/err (into-array String args)))
              (throw (ex-info "Unable to compile the desktop launcher." {}))))))
      ;; The path may not have existed when this JVM constructed its classpath.
      (.addURL ^DynamicClassLoader loader (.toURL (.toURI output))))
    (startup/mark! "java-classes-ready")
    (Class/forName "selfdidactic.Launcher" true loader)))

(defn start! [args]
  (let [entry (launcher-class!)
        argv (into-array String args)
        thread (Thread/currentThread)
        previous (.getContextClassLoader thread)]
    (try
      (.setContextClassLoader thread (.getClassLoader entry))
      (.invoke (.getMethod entry "main" (into-array Class [(class argv)]))
               nil (object-array [argv]))
      (finally (.setContextClassLoader thread previous)))))
