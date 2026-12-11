(ns shadow.arborist.dom-scheduler
  (:require-macros [shadow.arborist.dom-scheduler]))

;; microtask based queue, maybe rAf?
(def task-queue (js/Promise.resolve))

(def ^boolean scheduled? false)
(def ^boolean flushing? false)

(def read-tasks #js [])
(def write-tasks #js [])
(def update-tasks #js [])

(declare maybe-schedule!)

(defn- drain-fifo! [take-fn]
  (loop []
    (let [^js batch (take-fn)]
      (when (pos? (alength batch))
        (let [n (alength batch)]
          (loop [i 0]
            (when (< i n)
              (let [task (aget batch i)]
                (when task (task)))
              (recur (inc i)))))
        (recur)))))

(defn- has-pending? []
  (or (pos? (alength read-tasks))
      (pos? (alength write-tasks))
      (pos? (alength update-tasks))))

(defn run-all! []
  (when-not flushing?
    (set! scheduled? false)
    (set! flushing? true)
    (try
      (drain-fifo!
        (fn []
          (let [b read-tasks]
            (set! read-tasks #js [])
            b)))
      (drain-fifo!
        (fn []
          (let [b write-tasks]
            (set! write-tasks #js [])
            b)))
      (drain-fifo!
        (fn []
          (let [b update-tasks]
            (set! update-tasks #js [])
            b)))
      (finally
        (set! flushing? false)
        (when (has-pending?)
          (maybe-schedule!))))))

(defn maybe-schedule! []
  (when (and (not scheduled?) (not flushing?))
    (set! scheduled? true)
    (.then task-queue run-all!))

  ;; return task-queue so callers can .then additional stuff after their task?
  ;; not sure this will see too much use?
  task-queue)

(defn read!! [cb]
  (.push read-tasks cb)
  (maybe-schedule!))

(defn write!! [cb]
  (.push write-tasks cb)
  (maybe-schedule!))

(defn after!! [cb]
  (.push update-tasks cb)
  (maybe-schedule!))


