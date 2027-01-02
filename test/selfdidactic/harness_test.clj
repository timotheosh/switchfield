(ns selfdidactic.harness-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [selfdidactic.credential :as credential]
            [selfdidactic.harness :as sut])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(deftest classify-test
  (doseq [[label result expected-process]
          [["success"                    {:exit 0 :out "" :err ""} :ok]
           ["opencode error exit"        {:exit 1 :out "" :err ""} :crashed]
           ["SIGTERM (opencode: 130)"    {:exit 130 :out "" :err ""} :crashed]
           ["SIGKILL"                    {:exit 137 :out "" :err ""} :crashed]
           ["timed out wins over exit"   {:exit 143 :out "" :err "" :timed-out? true} :timeout]]]
    (testing label
      (is (= expected-process (:process (sut/classify result)))))))

(defn- temp-dir []
  (str (Files/createTempDirectory "switchfield-harness-" (make-array FileAttribute 0))))

(defn- sh [script & [options]]
  (sut/start ["sh" "-c" script] (temp-dir) (or options {})))

(deftest start-test
  (testing "captures output and exit code in dir"
    (let [dir (temp-dir)]
      (is (= {:process :ok :exit-code 0 :out (str dir "\n") :err ""}
             (sut/start ["sh" "-c" "pwd"] dir)))))

  (testing "a non-zero exit is :crashed with its exit code"
    (is (= {:process :crashed :exit-code 2 :out "" :err "bad\n" :reason :unknown}
           (sh "echo bad >&2; exit 2"))))

  (testing "stdin and env reach the child"
    (is (= "hello VAL\n"
           (:out (sh "printf '%s ' \"$(cat)\"; echo \"$V\"" {:stdin "hello" :env {"V" "VAL"}})))))

  (testing "the password_env variable is withheld from harness commands, others pass"
    (try
      (sut/withhold-env! "SWITCHFIELD_TEST_DUMMY_PW")
      (is (= "[][keep]\n"
             (:out (sh "echo \"[$SWITCHFIELD_TEST_DUMMY_PW][$K]\""
                       {:env {"SWITCHFIELD_TEST_DUMMY_PW" "dummy-secret" "K" "keep"}}))))
      (sut/withhold-env! nil)
      (is (= "[dummy-secret]\n"
             (:out (sh "echo \"[$SWITCHFIELD_TEST_DUMMY_PW]\""
                       {:env {"SWITCHFIELD_TEST_DUMMY_PW" "dummy-secret"}}))))
      (finally (sut/withhold-env! nil))))

  (testing "a trusted Switchfield process still resolves the withheld variable itself"
    (try
      (sut/withhold-env! "HOME")
      (is (= "" (str/trim (:out (sh "echo \"$HOME\"")))))
      (is (= (System/getenv "HOME")
             (credential/resolve-password! {:password_env "HOME"})))
      (finally (sut/withhold-env! nil))))

  (testing "a missing binary is a :harness-error"
    (is (= :harness-error (:process (sut/start ["/definitely/not/here"] (temp-dir))))))

  (testing "a nil dir throws"
    (is (thrown? clojure.lang.ExceptionInfo (sut/start ["true"] nil))))

  (testing "a chatty child filling a pipe is not a false timeout"
    (let [r (sh "head -c 1000000 /dev/zero | tr '\\0' x" {:timeout-ms 20000})]
      (is (= :ok (:process r)))
      (is (= 1000000 (count (:out r))))))

  (testing "timeout kills the process and its descendants"
    (let [dir (temp-dir)
          marker (str dir "/marker")
          r (sut/start ["sh" "-c" (str "(while true; do echo x >> " marker "; sleep 0.05; done) & wait")]
                       dir {:timeout-ms 700})
          size #(.length (java.io.File. marker))
          before (size)]
      (is (= :timeout (:process r)))
      (Thread/sleep 400)
      (is (= before (size)) "the child stopped writing once start returned"))))

(deftest classify-reasons-test
  (let [reasons {1 :error 130 :interrupted}]
    (testing "a crash is named by the harness's reasons"
      (is (= :error (:reason (sut/classify {:exit 1 :out "" :err ""} reasons))))
      (is (= :interrupted (:reason (sut/classify {:exit 130 :out "" :err ""} reasons)))))
    (testing "an unlisted exit code is :unknown"
      (is (= :unknown (:reason (sut/classify {:exit 9 :out "" :err ""} reasons))))
      (is (= :unknown (:reason (sut/classify {:exit 1 :out "" :err ""})))))
    (testing "only crashes have a reason"
      (is (not (contains? (sut/classify {:exit 0 :out "" :err ""} reasons) :reason)))
      (is (not (contains? (sut/classify {:exit 1 :out "" :err "" :timed-out? true} reasons)
                          :reason))))))

(deftest start-reasons-test
  (testing "start names a crash with the supplied reasons"
    (is (= :failed (:reason (sh "exit 2" {:exit-reasons {2 :failed}})))))
  (testing "a signal death surfaces as 128 + the signal number"
    (is (= 143 (:exit-code (sh "kill -TERM $$"))))
    (is (= 137 (:exit-code (sh "kill -KILL $$"))))
    (is (= 130 (:exit-code (sh "kill -INT $$"))))))

(deftest start-sets-pwd-to-the-directory
  ;; `env` prints the environment exactly as received; a shell would repair a
  ;; wrong PWD itself and hide the problem.
  (testing "the child's PWD names the directory it runs in, not the JVM's"
    (let [dir (temp-dir)]
      (is (some #{(str "PWD=" dir)}
                (str/split-lines (:out (sut/start ["env"] dir)))))))
  (testing "an explicit :env still wins"
    (is (some #{"PWD=/x"}
              (str/split-lines (:out (sut/start ["env"] (temp-dir) {:env {"PWD" "/x"}})))))))

(deftest keeps-output-files
  (let [d (temp-dir)
        r (sut/start ["sh" "-c" "echo hi; echo no >&2"] d {:out-file (str d "/l/o") :err-file (str d "/l/e")})]
    (is (= ["hi\n" "no\n"] [(:out r) (:err r)]))
    (is (= "hi\n" (slurp (str d "/l/o"))))
    (is (= "no\n" (slurp (str d "/l/e"))))
    (is (not (contains? r :log-failed)))))

(deftest unwritable-log-still-runs
  (let [r (sut/start ["sh" "-c" "echo hi"] "." {:out-file "/dev/null/x/o" :err-file "/dev/null/x/e"})]
    (is (= :ok (:process r)))
    (is (= "hi\n" (:out r)))
    (is (:log-failed r))))

(deftest deleted-log-dir-does-not-fail-the-run
  (let [d (temp-dir)
        r (sut/start ["sh" "-c" "echo hi; rm -rf l"] d {:out-file (str d "/l/o") :err-file (str d "/l/e")})]
    (is (= :ok (:process r)))
    (is (= "hi\n" (:out r)))))

(deftest stop-kills-the-process-tree
  (let [dir  (temp-dir)
        stop (sut/new-stop)
        run  (future (sut/start ["sh" "-c" "(sleep 2; touch late) & wait"] dir {:stop stop}))]
    (Thread/sleep 500)
    (sut/stop! stop)
    (sut/stop! stop)
    (is (= :crashed (:process (deref run 5000 {}))))
    (Thread/sleep 2500)
    (is (not (.exists (io/file dir "late"))))))

(deftest a-process-started-after-stop-is-killed-at-once
  (let [stop (doto (sut/new-stop) sut/stop!)
        run  (future (sut/start ["sleep" "30"] "." {:stop stop}))]
    (is (= :crashed (:process (deref run 5000 {}))))))

(deftest command-found
  (let [dir (.toFile (java.nio.file.Files/createTempDirectory "cmd" (make-array java.nio.file.attribute.FileAttribute 0)))
        exe (io/file dir "tool")
        txt (io/file dir "notes")]
    (spit exe "#!/bin/sh\n")
    (.setExecutable exe true)
    (spit txt "x")
    (is (sut/command-found? "." "sh") "on the PATH")
    (is (sut/command-found? "." (str exe)))
    (is (sut/command-found? (str dir) "./tool") "relative to the project")
    (is (not (sut/command-found? "." (str txt))) "not executable")
    (is (not (sut/command-found? "." (str dir))) "a directory")
    (is (not (sut/command-found? "." "no-such-program-here")))
    (is (not (sut/command-found? "." "")))))

(deftest windows-command-discovery
  (let [dir (temp-dir)
        exe (io/file dir "opencode.exe")
        root (temp-dir)]
    (spit exe "test executable")
    (.setExecutable exe true)
    (with-redefs-fn {#'sut/windows? (constantly true)
                     #'sut/path-directories (constantly [dir])}
      (fn []
        (is (sut/command-found? root "opencode") "Windows PATH resolves .exe")
        (is (sut/command-found? root "opencode.exe"))
        (is (sut/command-found? root (str exe)) "explicit path")
        (is (sut/command-found? root (str (io/file dir "opencode"))) "path without .exe")
        (is (sut/command-found? dir "./opencode") "project-relative path")
        (is (not (sut/command-found? root "missing")))
        (is (not (sut/command-found? root "")))))
    (is (#'sut/path-command? true "C:\\Users\\Tim\\opencode.exe"))
    (is (#'sut/path-command? true ".\\opencode.exe"))
    (is (not (#'sut/path-command? false "a\\b")) "backslash is not a Unix separator")))

(deftest windows-launch-uses-resolved-executable
  (let [dir (temp-dir)
        bin (io/file dir "directory with spaces")
        exe (io/file bin "opencode.exe")]
    (.mkdirs bin)
    (spit exe "#!/bin/sh\nprintf '%s' \"$1\"\n")
    (.setExecutable exe true)
    (with-redefs-fn {#'sut/windows? (constantly true)
                     #'sut/path-directories (constantly [(str bin)])}
      (fn []
        (doseq [command ["opencode" (str (io/file bin "opencode"))]]
          (let [result (sut/start [command "argument with spaces"] dir)]
            (is (= :ok (:process result)))
            (is (= "argument with spaces" (:out result)))))))))
(deftest stop-kills-the-whole-tree-including-grandchildren
  (let [dir (temp-dir)
        marker (str dir "/marker")
        stop (sut/new-stop)
        run (future (sut/start ["sh" "-c" (str "sh -c '(while true; do echo x >> " marker "; sleep 0.05; done) & wait' & wait")]
                               dir {:stop stop}))]
    (while (not (.exists (java.io.File. marker))) (Thread/sleep 20))
    (sut/stop! stop)
    (deref run 10000 :hung)
    (let [size #(.length (java.io.File. marker)) before (size)]
      (Thread/sleep 400)
      (is (= before (size)) "the grandchild stopped writing"))))
