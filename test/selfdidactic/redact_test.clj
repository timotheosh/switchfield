(ns selfdidactic.redact-test
  "Task 3.7: exceptions (causes included), CLI output, displayed config and UI
  replies are scanned for the password and URI user info. Dummy secrets only."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [selfdidactic.cli :as cli]
            [selfdidactic.config :as config]
            [selfdidactic.redact :as sut])
  (:import [java.io PrintWriter StringWriter]))

(def ^:private pw "dummy-pw-7f3a")
(def ^:private uri (str "postgresql://dbuser:" pw "@db.example.com:5432/sf"))
(def ^:private jdbc (str "jdbc:postgresql://db.example.com/sf?user=dbuser&password=" pw "&ssl=true"))

(defn- leaks? [s]
  (boolean (and s (or (str/includes? s pw)
                      (re-find #"dbuser:[^\s@]*@" s)))))

(deftest text-removes-user-info-kv-values-and-literal-secrets
  (doseq [s [uri jdbc (str "failed for " uri " twice") (str "bare " pw " here")]]
    (is (not (leaks? (sut/text s [pw]))) s))
  (is (not (leaks? (sut/text uri))) "URI user info needs no known secret")
  (is (not (leaks? (sut/text jdbc))) "password= values need no known secret")
  (is (= "no secrets here: db.example.com" (sut/text "no secrets here: db.example.com" [pw nil ""]))))

(deftest throwable-redacts-message-data-and-every-cause
  (let [root (ex-info (str "connect " jdbc) {:url uri :password pw})
        mid (RuntimeException. (str "wrapped: " uri) root)
        top (ex-info "top" {:cfg {:password_command ["pass" pw]}} mid)
        safe (sut/throwable top [pw])
        sw (StringWriter.)]
    (.printStackTrace ^Throwable safe (PrintWriter. sw))
    (is (not (leaks? (str sw))) "printed stack trace with causes")
    (is (not (leaks? (pr-str (ex-data safe) (ex-data (ex-cause (ex-cause safe)))))))
    (is (= "top" (ex-message safe)))
    (is (= 3 (count (take-while some? (iterate ex-cause safe)))) "chain shape is kept")))

(deftest displayed-config-hides-credentials
  (let [shown (config/show-str {:spec "a.md"
                                :storage {:backend "datahike-postgresql"}
                                :postgresql {:host "db.example.com" :user "dbuser"
                                             :password pw
                                             :password_command ["pass" "show" pw]
                                             :password_env "SF_DB_PASSWORD"
                                             :url uri}})]
    (is (not (leaks? shown)))
    (is (str/includes? shown "db.example.com") "non-secret values remain")
    (is (str/includes? shown "SF_DB_PASSWORD") "the variable name is not a secret")
    (is (= "a.md" (:spec (read-string shown))))))

(deftest cli-output-hides-credentials
  (testing "`show` prints the redacted config"
    (let [r (cli/execute-command!
             {:kind :show :config {:postgresql {:host "h" :user "u" :password pw :url uri}}})]
      (is (not (leaks? (:stdout r))))))
  (testing "error responses redact message text"
    (doseq [kind [:config-error :missing-keys]]
      (let [r (cli/execute-command! {:kind kind :message (str "cannot reach " uri " / " jdbc)})]
        (is (pos? (:exit-code r)))
        (is (not (leaks? (:stderr r))))))))

(deftest config-loading-errors-name-keys-not-values
  (let [f (java.io.File/createTempFile "sf-redact-" ".toml")]
    (try
      (spit f (str "[storage]\nbackend = \"datahike-postgresql\"\n[postgresql]\n"
                   "host = \"h\"\ndatabase = \"d\"\nuser = \"u\"\npassword = \"" pw "\"\n"))
      (let [e (try (config/load-config! (str f)) nil (catch clojure.lang.ExceptionInfo e e))]
        (is (some? e))
        (is (not (leaks? (str (ex-message e) (pr-str (ex-data e)))))))
      (finally (.delete f)))))
