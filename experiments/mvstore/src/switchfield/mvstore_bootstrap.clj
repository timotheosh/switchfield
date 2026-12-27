(ns switchfield.mvstore-bootstrap
  (:require [datalevin.core :as d]
            [datalevin.conn :as conn]
            [datalevin.db :as db]
            [datalevin.interface :as i]
            [datalevin.mvstore :as mv]
            [datalevin.storage :as storage]))

(defn- transact! [connection forms tx-meta]
  (let [store (:store @connection)]
    (mv/atomic! store
      (fn []
        (let [before @connection
              initial (db/->TxReport before (db/transfer before store) [] {} tx-meta)
              prepared (db/prepare-local-tx-data initial forms)
              report (assoc prepared :db-after
                            (db/commit-prepared-tx-data!
                              (:db-after prepared) (:tx-data prepared) prepared))]
          ;; MVStore commit+sync happens before publishing the resulting DB.
          report)))))

(defn- replacement-transact! [original connection forms tx-meta]
  (if (mv/store? (:store @connection))
    (locking connection
      (let [report (transact! connection forms tx-meta)]
        (reset! connection (:db-after report))
        (#'conn/notify-listeners! connection report)
        report))
    (original connection forms tx-meta)))

(defn install! []
  (alter-var-root #'storage/open (constantly mv/open))
  (let [original conn/transact!
        replacement (fn
                      ([connection forms] (replacement-transact! original connection forms nil))
                      ([connection forms tx-meta] (replacement-transact! original connection forms tx-meta)))]
    (alter-var-root #'conn/transact! (constantly replacement))
    (alter-var-root #'d/transact! (constantly replacement))))
