(ns shadow.grove.ui.test-helpers
  "Shared browser DOM test harness helpers for `shadow.grove.ui.*-browser-test` namespaces."
  (:require
    [cljs.test :refer (is)]
    [shadow.grove :as sg]))

(defonce rt-seq (volatile! 0))

(defn wait-ms [ms]
  (js/Promise. (fn [resolve] (js/setTimeout resolve ms))))

(defn mount-test!
  ([component-init] (mount-test! nil nil component-init))
  ([init-kv component-init] (mount-test! init-kv nil component-init))
  ([init-kv init-rt! component-init]
   (let [rt-id (keyword "shadow.grove.ui.test-helpers" (str "rt-" (vswap! rt-seq inc)))
         rt-ref (sg/get-runtime rt-id)
         _ (doseq [[table-k init-map] init-kv]
             (sg/add-kv-table rt-ref table-k {} init-map))
         _ (when init-rt!
             (init-rt! rt-ref))
         host (js/document.createElement "div")]
     (js/document.body.appendChild host)
     (sg/render rt-ref host component-init)
     {:rt-ref rt-ref
      :host host
      :q (fn [sel] (.querySelector host sel))
      :qa (fn [sel] (array-seq (.querySelectorAll host sel)))
      :unmount! (fn []
                  (sg/unmount-root host)
                  (.remove host))})))

(defn run-steps!
  "Runs async step fns sequentially with settle delay between steps, ensuring `cleanup!` runs."
  [done cleanup! steps]
  (-> (reduce
        (fn [p step]
          (.then p
            (fn []
              (let [res (step)]
                (if (and res (fn? (.-then res)))
                  res
                  (wait-ms 25))))))
        (js/Promise.resolve nil)
        steps)
      (.catch (fn [e]
                (js/console.error e)
                (is (nil? e) (str "Async test step threw: " e))))
      (.finally (fn []
                  (try
                    (when cleanup! (cleanup!))
                    (finally
                      (done)))))))

(defn dispatch-key!
  ([target key-str] (dispatch-key! target key-str {}))
  ([^js target key-str {:keys [shift?]}]
   (.dispatchEvent target
     (js/KeyboardEvent. "keydown"
       #js {:key key-str
            :shiftKey (boolean shift?)
            :bubbles true
            :cancelable true}))))

(defn dispatch-keyup!
  ([target key-str] (dispatch-keyup! target key-str {}))
  ([^js target key-str {:keys [shift?]}]
   (.dispatchEvent target
     (js/KeyboardEvent. "keyup"
       #js {:key key-str
            :shiftKey (boolean shift?)
            :bubbles true
            :cancelable true}))))

(defn dispatch-focus-event!
  [^js target ev-type ^js related-target]
  (.dispatchEvent target
    (js/FocusEvent. ev-type
      #js {:bubbles true
           :cancelable false
           :relatedTarget related-target})))

(defn dispatch-pointer!
  [^js target ev-type {:keys [client-x client-y button buttons pointer-id pointer-type]
                      :or {client-x 0 client-y 0 button 0 buttons 0 pointer-id 1 pointer-type "mouse"}}]
  (.dispatchEvent target
    (js/PointerEvent. ev-type
      #js {:bubbles true
           :cancelable true
           :clientX client-x
           :clientY client-y
           :button button
           :buttons buttons
           :pointerId pointer-id
           :pointerType pointer-type})))
