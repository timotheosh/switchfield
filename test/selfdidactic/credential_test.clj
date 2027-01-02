(ns selfdidactic.credential-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [selfdidactic.credential :as sut]))

(def ^:private secret "dummy-secret-xyz")

(defn- outcome
  "Resolve and return {:value} or {:error ex} plus warnings seen."
  [pg opts]
  (let [warned (atom [])
        r (try {:value (sut/resolve-password! pg (assoc opts :warn! #(swap! warned conj %)))}
               (catch clojure.lang.ExceptionInfo e {:error e}))]
    (assoc r :warned @warned)))

(defn- no-secret? [{:keys [error warned]}]
  (not (str/includes? (str (some-> error ex-message) (some-> error ex-data)
                           (some-> error ex-cause) (pr-str warned))
                      secret)))

(deftest selection-order
  (is (= :password_command (:source (sut/select-source {:password "p" :password_env "E" :password_command ["x"]}))))
  (is (= :password_env (:source (sut/select-source {:password "p" :password_env "E"}))))
  (is (= :password (:source (sut/select-source {:password "p"}))))
  (is (= :invalid-config (get-in (sut/select-source {}) [:error :kind]))))

(deftest command-source
  (testing "stdout with one trailing newline removed, run without a shell"
    (is (= secret (:value (outcome {:password_command ["printf" "%s\n" secret]} {}))))
    (is (= (str secret "\n") (:value (outcome {:password_command ["printf" "%s\n\n" secret]} {}))))
    (is (= "$HOME;x" (:value (outcome {:password_command ["printf" "%s" "$HOME;x"]} {})))))
  (testing "fail closed: non-zero exit, empty output, timeout, missing binary"
    (doseq [argv [["false"] ["true"] ["sleep" "5"] ["/no/such/binary" secret]]
            :let [r (outcome {:password_command argv} {:timeout-ms 300})]]
      (is (= :credential-unavailable (:kind (ex-data (:error r)))) (str argv))
      (is (= :password_command (:source (ex-data (:error r)))))
      (is (no-secret? r))))
  (testing "stderr and arguments are not surfaced"
    (let [r (outcome {:password_command ["sh" "-c" (str "echo " secret " >&2; exit 3")]} {})]
      (is (:error r))
      (is (no-secret? r))
      (is (nil? (ex-cause (:error r)))))))

(deftest env-source
  (is (= secret (:value (outcome {:password_env "V"} {:env {"V" secret}}))))
  (doseq [env [{} {"V" ""}]]
    (is (= :password_env (:source (ex-data (:error (outcome {:password_env "V"} {:env env}))))))))

(deftest plaintext-source
  (is (= secret (:value (outcome {:password secret} {}))))
  (is (:error (outcome {:password ""} {}))))

(deftest no-fall-through-when-selected-source-fails
  (let [r (outcome {:password_command ["false"] :password_env "V" :password secret}
                   {:env {"V" secret}})]
    (is (= :password_command (:source (ex-data (:error r)))))
    (is (no-secret? r)))
  (let [r (outcome {:password_env "V" :password secret} {:env {}})]
    (is (= :password_env (:source (ex-data (:error r)))))
    (is (no-secret? r))))

(deftest several-sources-warn-with-names-only
  (let [r (outcome {:password_env "V" :password secret} {:env {"V" "from-env"}})]
    (is (= "from-env" (:value r)))
    (is (= [[:password_env :password]] (:warned r)))
    (is (no-secret? r))))

(deftest none-configured-is-a-validation-failure
  (let [r (outcome {} {})]
    (is (= :invalid-config (:kind (ex-data (:error r)))))))
