(ns shadow.arborist.dom-scheduler-test
  (:require
    [cljs.test :as t :refer (deftest is)]
    [shadow.arborist.dom-scheduler :as ds]))

(deftest read-write-after-fifo-and-cascading-test
  (t/async done
    (let [log (atom [])]
      (ds/after! (swap! log conj :after-1))
      (ds/write!
        (swap! log conj :write-1)
        (ds/read!
          (swap! log conj :cycle2-read)
          (ds/write! (swap! log conj :cycle2-write))))
      (ds/read!
        (swap! log conj :read-1)
        (ds/write! (swap! log conj :write-from-read-1)))
      (ds/read!
        (swap! log conj :read-2)
        (ds/write! (swap! log conj :write-from-read-2)))
      (ds/after! (swap! log conj :after-2))
      (js/setTimeout
        (fn []
          (is (= [:read-1 :read-2
                  :write-1 :write-from-read-1 :write-from-read-2
                  :after-1 :after-2
                  :cycle2-read :cycle2-write]
                 @log)
              "drains reads -> writes -> afters in FIFO order, and schedules write->read on next cycle")
          (done))
        20))))

(deftest exception-does-not-wedge-scheduler-test
  (t/async done
    (let [log (atom [])]
      ;; Trigger a synchronous throw inside run-all! directly to verify try/finally recovery
      (ds/read!! (fn [] (swap! log conj :before-boom) (throw (js/Error. "boom"))))
      (ds/write!! (fn [] (swap! log conj :survived-write)))
      (try
        (ds/run-all!)
        (catch :default _))
      (is (false? ds/flushing?) "flushing? reset after exception")
      (ds/read! (swap! log conj :next-cycle-read))
      (js/setTimeout
        (fn []
          (is (= [:before-boom :next-cycle-read :survived-write] @log)
              "scheduler recovers and drains subsequent cycles cleanly")
          (done))
        20))))
