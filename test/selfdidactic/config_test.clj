(ns selfdidactic.config-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [selfdidactic.config :as sut])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- temp-toml [contents]
  (let [path (Files/createTempFile "switchfield-test-" ".toml"
                                   (make-array FileAttribute 0))]
    (spit (.toFile path) contents)
    (str path)))

(deftest toml->edn-returns-a-keyword-map
  (is (= {:spec "a.md" :section {:n 1}}
         (sut/toml->edn "spec = \"a.md\"\n[section]\nn = 1")))
  (is (= {} (sut/toml->edn ""))))

(deftest merge-overrides-cli-wins
  (is (= {:spec "cli.md" :other 1}
         (sut/merge-overrides {:spec "file.md" :other 1} {:spec "cli.md"}))))

(deftest show-str-is-edn
  (is (= {:spec "a.md"} (read-string (sut/show-str {:spec "a.md"})))))

(def two-keys {:spec {:flag "--spec" :toml "spec"}
               :out {:flag "--out" :toml "out"}})

(deftest missing-keys-and-messages
  (is (= [] (sut/missing-keys two-keys {:spec 1 :out 2})))
  (is (= [:out] (sut/missing-keys two-keys {:spec 1})))
  (let [missing (sut/missing-keys two-keys {})
        message (sut/describe-missing two-keys missing)]
    (is (= 2 (count missing)))
    (is (str/includes? message "spec: --spec or `spec` in the config file"))
    (is (str/includes? message "out: --out or `out` in the config file"))))

(deftest key-sources-name-the-origin
  (is (= {:spec "--spec" :out "cfg.toml"}
         (sut/key-sources {:spec "cli.md"} {:spec "f.md" :out "o"} "cfg.toml"))))

(defn- kind-of [text]
  (try (sut/load-config! (temp-toml text)) nil
       (catch clojure.lang.ExceptionInfo e (:kind (ex-data e)))))
(def ^:private pg-table
  (str "[postgresql]\nhost = \"db.example.com\"\nport = 5432\n"
       "database = \"switchfield\"\nuser = \"sf\"\nsslmode = \"verify-full\"\n"))
(def ^:private pg-config (str "[storage]\nbackend = \"datahike-postgresql\"\n" pg-table))
(defn- pg-with [replace-from replace-to]
  (str/replace pg-config replace-from replace-to))
(deftest datahike-backends-are-accepted
  (is (= "datahike-h2" (get-in (sut/load-config!
                                (temp-toml "[storage]\nbackend = \"datahike-h2\""))
                               [:storage :backend])))
  (is (= "db.example.com" (get-in (sut/load-config! (temp-toml pg-config))
                                  [:postgresql :host])))
  (is (= "E" (get-in (sut/load-config! (temp-toml (str pg-config "password_env = \"E\"\n")))
                     [:postgresql :password_env]))))
(deftest sslrootcert-is-allowed-in-the-repo-config-and-rejects-injection
  (is (= "/etc/ca.crt" (get-in (sut/load-config! (temp-toml (str pg-config "sslrootcert = \"/etc/ca.crt\"\n")))
                               [:postgresql :sslrootcert])))
  (doseq [bad ["\"\"" "\"/a.crt&sslmode=disable\"" "\"/a.crt?x=1\"" "\"/a#b\"" "\"/a%26b\"" "5"]]
    (is (= :invalid-config (kind-of (str pg-config "sslrootcert = " bad "\n"))) bad)))
(deftest repo-level-config-rejects-command-and-plaintext-password
  (doseq [[k line] [["password_command" "password_command = [\"pass\", \"x\"]\n"]
                    ["password" "password = \"dummy-secret\"\n"]]
          :let [e (try (sut/load-config! (temp-toml (str pg-config line)))
                       (catch clojure.lang.ExceptionInfo e e))]]
    (is (= :invalid-config (:kind (ex-data e))))
    (is (str/includes? (ex-message e) (str "postgresql." k)))
    (is (not (str/includes? (str (ex-message e) (ex-data e)) "dummy-secret")))))
(deftest user-level-config
  (is (= "/x/switchfield/switchfield.toml" (sut/user-config-path {"XDG_CONFIG_HOME" "/x"} "/h")))
  (is (= "/h/.config/switchfield/switchfield.toml" (sut/user-config-path {} "/h")))
  (is (= "/h/.config/switchfield/switchfield.toml" (sut/user-config-path {"XDG_CONFIG_HOME" ""} "/h")))
  (is (= {} (sut/load-user-credentials! "/definitely/missing.toml")))
  (is (= {:password_command ["pass" "x"] :password "p"}
         (sut/load-user-credentials!
          (temp-toml "[postgresql]\npassword_command = [\"pass\", \"x\"]\npassword = \"p\"\n"))))
  (doseq [text ["spec = \"x\"\n" "[postgresql]\nhost = \"h\"\n" "[postgresql]\npassword = 1\n"]]
    (is (thrown? clojure.lang.ExceptionInfo (sut/load-user-credentials! (temp-toml text))) text))
  (is (= {:password_env "R" :password "p"}
         (sut/effective-credentials {:host "h" :password_env "R"} {:password "p"})))
  (is (= {:password_env "U"}
         (sut/effective-credentials {:password_env "R"} {:password_env "U"}))))
(deftest legacy-storage-is-refused
  (doseq [text ["[datalevin]\nuri = \"dtlv://runner:secret@localhost/db\""
                "[storage]\nbackend = \"datalevin\""
                "[storage]\nbackend = \"mvstore\""]]
    (is (= :legacy-state-detected (kind-of text)))))
(deftest invalid-storage-config-is-rejected
  (doseq [text ["storage = false" "[storage]" "[storage]\nbackend = 1"
                "[storage]\nbackend = \"typo\""
                "[storage]\nbackend = \"datahike-file\""
                "[storage]\nbackend = \"datahike-h2\"\nextra = 1"
                (str "[storage]\nbackend = \"datahike-h2\"\n" pg-table)
                pg-table
                "[storage]\nbackend = \"datahike-postgresql\""
                (pg-with "[postgresql]" "[postgresql]\nunknown = 1")
                (pg-with "port = 5432" "port = 0")
                (pg-with "port = 5432" "port = 70000")
                (pg-with "port = 5432" "port = \"5432\"")
                (pg-with "verify-full" "bogus")
                (pg-with "host = \"db.example.com\"\n" "")
                (str pg-config "password_command = []\n")
                (str pg-config "password_command = \"pass\"\n")]]
    (is (= :invalid-config (kind-of text)) text)))
(deftest config-errors-do-not-leak-the-password
  (let [e (try (sut/load-config! (temp-toml (str (pg-with "5432" "0") "password = \"hunter2\"\n")))
               (catch clojure.lang.ExceptionInfo e e))]
    (is (not (str/includes? (str (ex-message e) (ex-data e)) "hunter2")))))
(deftest load-config-reads-only-the-files-keys
  (let [path (temp-toml "spec = \"x.md\"\n")]
    (is (= {:spec "x.md"} (sut/load-config! path)))))

(defn- switchfield-tmp-files []
  (set (filter #(str/starts-with? % "switchfield")
               (.list (java.io.File. (System/getProperty "java.io.tmpdir"))))))

(deftest load-config-with-password-writes-no-file
  (let [path (temp-toml "password = \"hunter2\"\n")
        before (switchfield-tmp-files)
        config (sut/load-config! path)]
    (is (= "hunter2" (:password config)))
    (is (= before (switchfield-tmp-files)))))

(deftest load-config-ignores-system-properties
  (System/setProperty "spec" "from-sysprop")
  (try
    (is (= {:spec "x.md"} (sut/load-config! (temp-toml "spec = \"x.md\"\n"))))
    (is (= {} (sut/load-config! (temp-toml ""))))
    (finally (System/clearProperty "spec"))))

(deftest load-config-sources
  (testing "default resource is the bundled file"
    (is (contains? (sut/load-config! nil) :spec)))
  (testing "missing default resource is an empty config"
    (is (= {} (sut/load-config! nil "no-such-resource.toml"))))
  (testing "missing explicit file is an error"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not found"
                          (sut/load-config! "/definitely/missing.toml"))))
  (testing "invalid TOML is an error"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"invalid TOML"
                          (sut/load-config! (temp-toml "spec = = =\n"))))))
