(ns selfdidactic.native-free-classpath
  "Test support: retain Java bindings but remove native binaries from dependency JARs."
  (:require [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.util.jar JarEntry JarFile JarOutputStream]))

(defn- native? [name]
  (boolean (re-find #"\.(?:so(?:\.[\d.]+)?|dylib|dll|jnilib)$" name)))

(defn without-natives!
  "An absolute classpath using disposable copies of JARs that contain native libraries."
  [dir classpath]
  (->> (str/split classpath (re-pattern (java.util.regex.Pattern/quote java.io.File/pathSeparator)))
       (map-indexed
         (fn [index path]
           (let [file (.getCanonicalFile (io/file path))]
             (if-not (str/ends-with? path ".jar")
               (str file)
               (with-open [jar (JarFile. file)]
                 (let [entries (vec (enumeration-seq (.entries jar)))]
                   (if-not (some #(native? (.getName ^JarEntry %)) entries)
                     (str file)
                     (let [out (io/file dir (str index "-" (.getName file)))]
                       (with-open [stream (JarOutputStream. (io/output-stream out))]
                         (doseq [^JarEntry entry entries
                                 :when (not (native? (.getName entry)))]
                           (.putNextEntry stream (JarEntry. (.getName entry)))
                           (when-not (.isDirectory entry)
                             (with-open [in (.getInputStream jar entry)] (io/copy in stream)))
                           (.closeEntry stream)))
                       (str out)))))))))
       (str/join java.io.File/pathSeparator)))
