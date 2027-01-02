(ns selfdidactic.crash-commit-test
  "Task 4.9: kill -9 at a commit leaves only whole commits, and an ambiguous
  commit acknowledgement fails the invocation without a blind retry; the next
  invocation reconciles from committed history before dispatching.

  Children come from selfdidactic.two-jvm-test, one at a time, heap capped.
  The H2 tests always run. The [PG] variants need
  SWITCHFIELD_TEST_PG_{HOST,DATABASE,USER,PASSWORD} and print SKIPPED
  otherwise; they have NOT been run against a live PostgreSQL."
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [datahike.api :as dh]
            [selfdidactic.runner-test :as rt]
            [selfdidactic.state :as state]
            [selfdidactic.two-jvm-test :as tj])
  (:import [java.util.concurrent TimeUnit]))

(defn- v [n] (deref (ns-resolve 'selfdidactic.two-jvm-test n)))
(defn- f [n] (ns-resolve 'selfdidactic.two-jvm-test n))

(defn- kill-at-commit!
  "Run `target`'s commit in a child, kill -9 it at `phase`, return the store."
  [backend pgm target phase]
  (let [dir ((f 'temp-dir)) signals ((f 'temp-dir))
        _ (swap! (v 'used-dirs) conj dir)
        {:keys [^Process proc ^java.io.PrintWriter in] :as child} ((f 'start-child))]
    (try
      (.println in (pr-str {:op :commit-and-hang :backend backend :postgresql pgm :dir dir
                            :target target :phase phase :signals signals}))
      (loop [n 0] (when (and (not (.exists (io/file signals "at-commit"))) (.isAlive proc) (< n 2400))
                    (Thread/sleep 100) (recur (inc n))))
      (is (.exists (io/file signals "at-commit")) "the child reached the commit")
      (.destroyForcibly proc)                       ; SIGKILL on Linux
      (is (.waitFor proc 20 TimeUnit/SECONDS))
      (finally (.destroyForcibly proc)))
    (state/configured-store {:storage {:backend backend} :postgresql pgm} dir)))

(defn check-whole-commit! [backend pgm]
  (doseq [[target phase] [[:record-stage :before] [:record-stage :after]
                          [:complete-interval :before] [:complete-interval :after]]]
    (testing (str target " killed " phase " the commit")
      (let [store (kill-at-commit! backend pgm target phase)
            run (state/unfinished-run store)
            values (set (map :value (state/pending-findings store (:eid run))))
            committed? (= :after phase)]
        (is (= :running (:status run)) "the earlier commits survive")
        (case target
          :record-stage
          (is (= [(if committed? 1 0) (if committed? [0] [])]
                 [(:g (:cursor run)) (mapv :group (:stages run))])
              "stage and cursor publish together")
          :complete-interval
          (is (= [(if committed? :succeeded :open) committed?]
                 [(:interval/status (first (:intervals run))) (contains? values "found")])
              "interval result and acknowledged feedback publish together"))))))

(defn check-ambiguous-ack! [backend pgm]
  (binding [rt/*backend* backend rt/*postgresql* pgm]
    (testing "complete-interval!: a lost acknowledgement fails once, with no re-apply"
      (let [dir ((f 'temp-dir))
            _ (swap! (v 'used-dirs) conj dir)
            store (state/configured-store {:storage {:backend backend} :postgresql pgm} dir)
            eid (state/begin-run! store {:run-id "r1" :generation 0 :worktree? false :baseline-tree "t0"})
            iv (:interval (state/open-interval! store eid 1))
            real dh/transact
            calls (atom 0)]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"ack lost"
             (with-redefs [dh/transact (fn [c a] (swap! calls inc) (real c a) (throw (ex-info "ack lost" {})))]
               (state/complete-interval! store eid (v 'fb-steps)
                                         {:interval iv :step 1 :step-status :redirect :verdict ["found"]}))))
        (is (= 1 @calls) "no blind retry")
        (is (= [:succeeded] (mapv :interval/status (:intervals (state/unfinished-run store)))))
        (is (= ["found"] (mapv :value (state/pending-findings store eid))))))
    (testing "runner: the invocation fails; the next one reconciles from committed history first"
      (let [env (#'rt/setup!)
            real state/record-stage!
            agents (#'rt/three-agents @#'rt/passes-at-c)
            r1 (try (with-redefs [state/record-stage! (fn [s e stage cur]
                                                        (let [r (real s e stage cur)]
                                                          (if (= 1 (:group stage)) (throw (ex-info "ack lost" {:kind :ack-lost})) r)))]
                      (#'rt/resume-run env agents))
                    (catch clojure.lang.ExceptionInfo e (ex-data e)))]
        (swap! (v 'used-dirs) conj (:dir env))
        (is (= {:kind :ack-lost} r1) "the invocation failed")
        (let [r2 (#'rt/resume-run env agents)]
          (is (= :success (:status r2)))
          (is (= [2] (#'rt/dispatched r2)) "committed stages 0 and 1 are not re-dispatched"))))))

(deftest h2-kill-9-at-commit-leaves-only-whole-commits
  (check-whole-commit! "datahike-h2" nil))

(deftest h2-ambiguous-acknowledgement-fails-and-reconciles
  (check-ambiguous-ack! "datahike-h2" nil))

(defmacro ^:private pg-test [name & body]
  `(deftest ~name
     (if ((f ~''pg-enabled?))
       (try ~@body
            (finally (run! (f ~''drop-table!) (distinct (remove nil? @(v ~''used-dirs))))))
       (println "SKIPPED [PG]" '~name "(SWITCHFIELD_TEST_PG_* unset)"))))

(pg-test pg-kill-9-at-commit-leaves-only-whole-commits
  (check-whole-commit! "datahike-postgresql" ((f 'real-pg))))

(pg-test pg-ambiguous-acknowledgement-fails-and-reconciles
  (check-ambiguous-ack! "datahike-postgresql" ((f 'real-pg))))
