(ns shadow.grove.ui.browser-test
  "CLJS browser integration test suite for `shadow.grove.ui` (compiled via shadow-cljs `:test` `:browser-test` build).
   Tests the real browser DOM runtime: Shadow-Grove `IRefInit`/`IRefDidUpdate`/`IRefDestroy` + `rt/slot-observed?`,
   multi-channel DOM attributes, roving focus, pointer drag, touch repeat, Top-Layer stacking, WAAPI presence,
   and all 14 headless primitives."
  (:require
    [cljs.test :as t :refer (deftest is)]
    [shadow.grove :as sg :refer (defc deftx <<)]
    [shadow.grove.ui :as ui]
    [shadow.grove.ui.behavior.layers :as layers]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.primitives.collapsible :as collapsible]
    [shadow.grove.ui.primitives.dialog :as dialog]
    [shadow.grove.ui.primitives.number-input :as number-input]
    [shadow.grove.ui.primitives.popover :as popover]
    [shadow.grove.ui.primitives.segmented-control :as segmented]
    [shadow.grove.ui.primitives.select :as select]
    [shadow.grove.ui.primitives.slider :as slider]
    [shadow.grove.ui.primitives.switch :as switch]
    [shadow.grove.ui.primitives.tabs :as tabs]
    [shadow.grove.ui.primitives.toast :as toast]
    [shadow.grove.ui.store :as store]))

;; ============================================================================
;; Test Harness Helpers
;; ============================================================================

(defonce rt-seq (volatile! 0))

(defn wait-ms [ms]
  (js/Promise. (fn [resolve] (js/setTimeout resolve ms))))

(defn mount-test!
  ([component-init] (mount-test! nil component-init))
  ([init-kv component-init]
   (let [rt-id (keyword "shadow.grove.ui.browser-test" (str "rt-" (vswap! rt-seq inc)))
         rt-ref (sg/get-runtime rt-id)
         _ (doseq [[table-k init-map] init-kv]
             (sg/add-kv-table rt-ref table-k {} init-map))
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

;; ============================================================================
;; 1. Shadow-Grove Adapter & Core Primitive Integration Tests
;; ============================================================================

(defc ui-sync-probe [state-ref stats-ref]
  (ref push-ctrl (ui/use slider/primitive {:min 0 :max 100 :step 1}))
  (ref watch-ctrl (ui/use slider/primitive {:min 0 :max 100 :step 1}))

  (bind {:keys [v]} (sg/watch state-ref))

  ;; Push-only: rt/slot-observed? is false -> 0 component subscriptions on push-ctrl's store!
  (hook (ui/sync! push-ctrl {:value v}))

  ;; Combined sync + watch: 1 subscription, NO double-run when `v` updates derived value!
  (bind {:keys [value]} (ui/sync! watch-ctrl {:value v}))

  (bind _
    (swap! stats-ref assoc
      :push-ctrl push-ctrl
      :watch-ctrl watch-ctrl))

  (render
    (swap! stats-ref update :renders (fnil inc 0))
    (<< [:div
         [:span {:data-test "val"} (str value)]
         [:div {:data-test "thumb" :ui/part [watch-ctrl :thumb]}]])))

(deftest grove-sync-push-vs-watch-and-lifecycle-test
  (let [state-ref (atom {:v 20})
        stats-ref (atom {:renders 0})
        {:keys [q unmount!]} (mount-test! (ui-sync-probe state-ref stats-ref))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           (let [{:keys [push-ctrl watch-ctrl renders]} @stats-ref
                 ^js thumb (q "[data-test='thumb']")]
             (is (= 1 renders) "initial mount renders once")
             (is (= "20" (.-textContent (q "[data-test='val']"))))
             (is (= 0 (store/store-listener-count (:store push-ctrl)))
                 "(hook (ui/sync! ...)) must NOT subscribe to store")
             (is (= 2 (store/store-listener-count (:store watch-ctrl)))
                 "watch-ctrl has 1 sync! slot watcher + 1 bound :thumb part subscriber")
             (is (= "20" (.getAttribute thumb "aria-valuenow"))
                 "IRefDidUpdate flushed part binding automatically")))

         ;; Update controlled prop -> combined sync+watch must render ONLY once (no self-invalidation double-run!)
         (fn []
           (swap! state-ref assoc :v 65))
         (fn []
           (is (= 2 (:renders @stats-ref)) "syncing dynamic prop caused exactly 1 render, not 2")
           (is (= "65" (.-textContent (q "[data-test='val']"))))
           (is (= "65" (.getAttribute (q "[data-test='thumb']") "aria-valuenow"))))

         ;; Unmount -> IRefDestroy cleans up all subscriptions
         (fn []
           (let [{:keys [push-ctrl watch-ctrl]} @stats-ref]
             (unmount!)
             (is (= 0 (store/store-listener-count (:store push-ctrl))))
             (is (= 0 (store/store-listener-count (:store watch-ctrl))))))]))))

;; Switch + cancelable Grove deftx + (event ::switch/checked-change ...) + IToggle

(deftx toggle-sw! [{:keys [value]}]
  [tx-env _ ctrl]
  (if (get-in tx-env [:test :locked?])
    (do
      (ui/cancel! ctrl)
      tx-env)
    (assoc-in tx-env [:test :on?] value)))

(deftx set-sw-lock! [locked?]
  [tx-env _ _]
  (assoc-in tx-env [:test :locked?] locked?))

(defc ui-switch-harness [ctrl-ref]
  (ref sw (ui/use switch/primitive))
  (bind {:keys [on?]} (sg/kv-lookup :test))
  (event ::switch/checked-change [env ev ctrl]
    (sg/run-tx env (toggle-sw! ev) ctrl))
  (hook (ui/sync! sw {:checked? on?}))
  (bind _ (reset! ctrl-ref sw))
  (render
    (<< [:button {:data-test "sw" :ui/part [sw :root]}
         [:span {:ui/part [sw :thumb]}]])))

(deftest switch-grove-tx-cancel-and-protocol-test
  (let [ctrl-ref (atom nil)
        {:keys [rt-ref q unmount!]} (mount-test! {:test {:on? false :locked? false}} (ui-switch-harness ctrl-ref))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           (let [^js btn (q "[data-test='sw']")]
             (is (= "switch" (.getAttribute btn "role")))
             (is (= "false" (.getAttribute btn "aria-checked")))
             (.click btn)))
         (fn []
           (let [^js btn (q "[data-test='sw']")]
             (is (= "true" (.getAttribute btn "aria-checked")))
             (is (true? (ui/checked? @ctrl-ref)))
             (sg/run-tx! rt-ref (set-sw-lock! true))))
         (fn []
           (let [^js btn (q "[data-test='sw']")]
             (.click btn)))
         (fn []
           (let [^js btn (q "[data-test='sw']")]
             (is (= "true" (.getAttribute btn "aria-checked")) "cancelable deftx vetoed toggle")
             (sg/run-tx! rt-ref (set-sw-lock! false))))
         (fn []
           (ui/toggle! @ctrl-ref))
         (fn []
           (is (= "false" (.getAttribute (q "[data-test='sw']") "aria-checked"))
               "imperative ui/toggle! toggled IToggle handle"))]))))

;; Segmented Control roving tabindex + loop -----------------------------------

(defc ui-segmented-harness [ctrl-ref]
  (ref seg (ui/use segmented/primitive {:default-value :auto}))
  (bind _ (reset! ctrl-ref seg))
  (render
    (<< [:div {:data-test "seg-root" :ui/part [seg :root]}
         [:button {:data-test "opt-auto" :ui/part [seg :item {:value :auto}]} "Auto"]
         [:button {:data-test "opt-eco" :ui/part [seg :item {:value :eco}]} "Eco"]
         [:button {:data-test "opt-boost" :ui/part [seg :item {:value :boost}]} "Boost"]])))

(deftest segmented-control-roving-tabindex-test
  (let [ctrl-ref (atom nil)
        {:keys [q unmount!]} (mount-test! (ui-segmented-harness ctrl-ref))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           (let [^js b1 (q "[data-test='opt-auto']")
                 ^js b2 (q "[data-test='opt-eco']")]
             (is (= "0" (.getAttribute b1 "tabindex")))
             (is (= "-1" (.getAttribute b2 "tabindex")))
             (.focus b1)
             (dispatch-key! b1 "ArrowRight")))
         (fn []
           (let [^js b2 (q "[data-test='opt-eco']")]
             (is (= :eco (ui/value @ctrl-ref)))
             (is (= "true" (.getAttribute b2 "aria-checked")))
             (is (= "0" (.getAttribute b2 "tabindex")))
             (dispatch-key! b2 "ArrowRight")))
         (fn []
           (let [^js b3 (q "[data-test='opt-boost']")]
             (is (= :boost (ui/value @ctrl-ref)))
             (dispatch-key! b3 "ArrowRight")))
         (fn []
           (is (= :auto (ui/value @ctrl-ref)) "ArrowRight wrapped back to first item"))]))))

;; Slider keyboard commit split + hover no-drift ------------------------------

(defc ui-slider-harness [log-ref ctrl-ref]
  (ref sl (ui/use slider/primitive {:min 0 :max 100 :step 1 :large-step 10 :default-value 50}))
  (event ::slider/value-change [_ {:keys [value reason]} ctrl]
    (is (identical? ctrl sl))
    (swap! log-ref conj [:change value reason]))
  (event ::slider/value-commit [_ {:keys [value reason]} ctrl]
    (is (identical? ctrl sl))
    (swap! log-ref conj [:commit value reason]))
  (bind _ (reset! ctrl-ref sl))
  (render
    (<< [:div {:style {:width "200px" :height "24px"} :ui/part [sl :root]}
         [:div {:data-test "track" :style {:width "200px" :height "24px"} :ui/part [sl :track]}
          [:div {:ui/part [sl :indicator]}]
          [:div {:data-test "thumb" :aria-label "Test slider" :ui/part [sl :thumb]}]]])))

(deftest slider-keyboard-commit-and-no-hover-drift-test
  (let [log-ref (atom [])
        ctrl-ref (atom nil)
        {:keys [q unmount!]} (mount-test! (ui-slider-harness log-ref ctrl-ref))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           (let [^js track (q "[data-test='track']")
                 ^js thumb (q "[data-test='thumb']")
                 ^js rect (.getBoundingClientRect track)]
             ;; Hover BEFORE any drag must do nothing
             (dispatch-pointer! track "pointermove" {:client-x (+ (.-left rect) 180) :buttons 0})
             (is (= 50 (ui/value @ctrl-ref)) "hover before drag must not change value")

             ;; Keyboard stepping + Shift large-step + Home coalesce commit onto keyup/blur
             (dispatch-key! thumb "ArrowRight")
             (is (= 51 (ui/value @ctrl-ref)))
             (dispatch-key! thumb "ArrowRight" {:shift? true})
             (is (= 61 (ui/value @ctrl-ref)))
             (dispatch-key! thumb "Home")
             (is (= 0 (ui/value @ctrl-ref)))
             (is (not (some #(= :commit (first %)) @log-ref))
                 "keyboard stepping defers :commit until keyup/blur")
             (dispatch-keyup! thumb "Home")
             (is (some #(= [:commit 0 :home-key] %) @log-ref)
                 "Home keyup commits coalesced keyboard value")

             ;; Holding/repeating ArrowRight 3 times followed by one keyup emits 3 :change and ONLY 1 :commit
             (reset! log-ref [])
             (dispatch-key! thumb "ArrowRight")
             (dispatch-key! thumb "ArrowRight")
             (dispatch-key! thumb "ArrowRight")
             (is (= 3 (ui/value @ctrl-ref)))
             (is (= [[:change 1 :arrow-key]
                     [:change 2 :arrow-key]
                     [:change 3 :arrow-key]]
                    @log-ref)
                 "3 ArrowRight keydowns emit 3 :change events and 0 :commit before keyup")
             (dispatch-keyup! thumb "ArrowRight")
             (is (= [[:change 1 :arrow-key]
                     [:change 2 :arrow-key]
                     [:change 3 :arrow-key]
                     [:commit 3 :arrow-key]]
                    @log-ref)
                 "1 keyup emits ONLY 1 :commit for repeated ArrowRight keydowns")

             ;; Pointer drag -> release -> hover AFTER drag must not drift
             (reset! log-ref [])
             (dispatch-pointer! track "pointerdown" {:client-x (+ (.-left rect) 100) :button 0 :buttons 1 :pointer-id 7})
             (dispatch-pointer! js/window "pointermove" {:client-x (+ (.-left rect) 150) :buttons 1 :pointer-id 7})
             (dispatch-pointer! js/window "pointerup" {:client-x (+ (.-left rect) 150) :buttons 0 :pointer-id 7})
             (let [settled (ui/value @ctrl-ref)]
               (is (some #(= :drag-end (nth % 2)) @log-ref) "drag-end committed")
               (dispatch-pointer! js/window "pointermove" {:client-x (+ (.-left rect) 10) :buttons 0 :pointer-id 7})
               (dispatch-pointer! track "pointermove" {:client-x (+ (.-left rect) 10) :buttons 0 :pointer-id 8})
               (is (= settled (ui/value @ctrl-ref)) "hover after drag must not drift"))))]))))

;; Number Input 0.5-step spinbutton + clamp + decimal formatting --------------

(defc ui-num-harness [ctrl-ref]
  (ref num (ui/use number-input/primitive {:min 16.0 :max 28.0 :step 0.5 :large-step 2.0 :default-value 21.0}))
  (bind _ (reset! ctrl-ref num))
  (render
    (<< [:div {:ui/part [num :root]}
         [:div {:ui/part [num :group]}
          [:button {:data-test "dec" :ui/part [num :decrement]} "-"]
          [:input {:data-test "inp" :aria-label "Target value" :ui/part [num :input]}]
          [:button {:data-test "inc" :ui/part [num :increment]} "+"]]])))

(deftest number-input-spinbutton-decimal-clamp-test
  (let [ctrl-ref (atom nil)
        {:keys [q unmount!]} (mount-test! (ui-num-harness ctrl-ref))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           (let [^js inp (q "[data-test='inp']")]
             (is (= "spinbutton" (.getAttribute inp "role")))
             (is (= "21.0" (.-value inp)))
             (dispatch-key! inp "ArrowUp")
             (is (= 21.5 (ui/value @ctrl-ref)))
             (is (= "21.5" (.getAttribute inp "aria-valuenow")))
             (dispatch-key! inp "ArrowUp" {:shift? true})
             (is (= 23.5 (ui/value @ctrl-ref)))
             (dispatch-key! inp "End")
             (is (= 28.0 (ui/value @ctrl-ref)))
             ;; Typing + Enter snaps 23.3 -> 23.5
             (set! (.-value inp) "23.3")
             (.dispatchEvent inp (js/Event. "input" #js {:bubbles true}))
             (dispatch-key! inp "Enter")
             (is (= 23.5 (ui/value @ctrl-ref)))
             (is (= "23.5" (.getAttribute inp "aria-valuenow")))))]))))

;; Collapsible + ui/when-present + IOverlay imperative API --------------------

(defc ui-collapsible-harness [ctrl-ref]
  (ref coll (ui/use collapsible/primitive {:default-open? false}))
  (bind {:keys [open?]} (ui/sync! coll))
  (bind _ (reset! ctrl-ref coll))
  (render
    (<< [:div {:ui/part [coll :root]}
         [:button {:data-test "trig" :ui/part [coll :trigger]} (if open? "Hide" "Show")]
         (ui/when-present [coll :panel]
           (<< [:div {:data-test "panel" :ui/part [coll :panel]} "Details"]))])))

(deftest collapsible-and-when-present-test
  (let [ctrl-ref (atom nil)
        {:keys [q unmount!]} (mount-test! (ui-collapsible-harness ctrl-ref))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           (is (= "false" (.getAttribute (q "[data-test='trig']") "aria-expanded")))
           (is (nil? (q "[data-test='panel']")))
           (.click (q "[data-test='trig']")))
         (fn []
           (is (= "true" (.getAttribute (q "[data-test='trig']") "aria-expanded")))
           (is (some? (q "[data-test='panel']")))
           (is (= (.getAttribute (q "[data-test='panel']") "id")
                  (.getAttribute (q "[data-test='trig']") "aria-controls")))
           (ui/close! @ctrl-ref)
           (wait-ms 80))
         (fn []
           (is (= "false" (.getAttribute (q "[data-test='trig']") "aria-expanded")))
           (is (nil? (q "[data-test='panel']")) "panel unmounted cleanly after close"))]))))

;; Tabs ARIA + Author :id aliasing --------------------------------------------

(defc ui-tabs-harness [ctrl-ref]
  (ref tctrl (ui/use tabs/primitive {:default-value :overview}))
  (bind _ (reset! ctrl-ref tctrl))
  (render
    (<< [:div {:ui/part [tctrl :root]}
         [:div {:ui/part [tctrl :list]}
          [:button {:data-test "t-ov" :ui/part [tctrl :tab {:value :overview}]} "Overview"]
          [:button {:data-test "t-ch" :ui/part [tctrl :tab {:value :charts :dom-id "custom-charts-tab"}]} "Charts"]]
         (ui/when-present [tctrl :panel {:value :overview}]
           (<< [:div {:data-test "p-ov" :ui/part [tctrl :panel {:value :overview}]} "OV"]))
         (ui/when-present [tctrl :panel {:value :charts :keep-mounted? true}]
           (<< [:div {:data-test "p-ch" :ui/part [tctrl :panel {:value :charts :keep-mounted? true}]} "CH"]))])))

(deftest tabs-aria-and-author-id-aliasing-test
  (let [ctrl-ref (atom nil)
        {:keys [q unmount!]} (mount-test! (ui-tabs-harness ctrl-ref))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           (let [^js t-ch (q "[data-test='t-ch']")
                 ^js p-ch (q "[data-test='p-ch']")]
             (is (= "custom-charts-tab" (.getAttribute t-ch "id")) ":dom-id applied to tab")
             (is (= "custom-charts-tab" (.getAttribute p-ch "aria-labelledby"))
                 "aria-labelledby aliased to :dom-id")
             (.click t-ch)))
         (fn []
           (is (= :charts (ui/value @ctrl-ref)))
           (is (= "true" (.getAttribute (q "[data-test='t-ch']") "aria-selected")))
           (is (nil? (q "[data-test='p-ov']")))
           (is (not (.hasAttribute (q "[data-test='p-ch']") "hidden"))))]))))

;; Nested Dialog + 100-item 0-rerender Combobox + Alert Dialog + Top-Layer Toast

(def combo-items
  (mapv (fn [i] {:value (keyword (str "item-" i)) :label (str "Option " i)}) (range 100)))

(defc ui-overlay-stack-harness [refs-atom ^:stable toast-mgr]
  (ref dlg (ui/use dialog/primitive))
  (ref tip (ui/use popover/tooltip-primitive {:delay 50 :close-delay 50}))
  (ref combo (ui/use select/primitive {:multiple? true :filter :fuzzy}))
  (ref alert (ui/use dialog/alert-primitive))
  (ref vp (ui/use toast/viewport-primitive {:manager toast-mgr}))
  (bind toasts (sg/watch toast-mgr))
  (bind _ (swap! refs-atom assoc :dlg dlg :combo combo :alert alert :tip tip))
  (render
    (swap! refs-atom update :renders (fnil inc 0))
    (<< [:div
         ;; Single button carrying BOTH Tooltip & Dialog triggers via :ui/parts!
         [:button {:data-test "open-dlg" :ui/parts [[tip :trigger] [dlg :trigger]]} "Open Dialog"]

         (ui/when-present [dlg :backdrop]
           (<< [:div {:ui/part [dlg :backdrop]}]))

         (ui/when-present [dlg :content]
           (<< [:div {:data-test "dlg-content" :ui/part [dlg :content]}
                [:h2 {:ui/part [dlg :title]} "Group Editor"]
                [:button {:data-test "combo-trig" :ui/part [combo :trigger]} "Pick Options"]

                (ui/when-present [combo :content]
                  (<< [:div {:data-test "combo-content" :ui/part [combo :content]}
                       [:input {:data-test "combo-inp" :aria-label "Filter" :ui/part [combo :input]}]
                       [:div {:data-test "combo-list" :ui/part [combo :list]}
                        (sg/each combo-items :value [{:keys [value label]}]
                          (<< [:div {:data-test (str "opt-" (name value))
                                     :ui/part [combo :item {:value value :label label}]}
                               label]))]]))

                [:button {:data-test "open-alert" :ui/part [alert :trigger]} "Reset"]

                (ui/when-present [alert :backdrop]
                  (<< [:div {:ui/part [alert :backdrop]}]))

                (ui/when-present [alert :content]
                  (<< [:div {:data-test "alert-content" :ui/part [alert :content]}
                       [:h3 {:ui/part [alert :title]} "Confirm?"]
                       [:button {:ui/part [alert :close]} "Cancel"]]))]))

         [:div {:data-test "toast-vp" :ui/part [vp :viewport]}
          (sg/each toasts :id [{:keys [id title]}]
            (<< [:div {:ui/part [vp :item {:id id}]} title]))]])))

(deftest nested-dialog-combobox-alert-and-persistent-toast-test
  (let [refs-atom (atom {:renders 0})
        mgr (toast/create-toast-manager {:limit 3 :default-duration 5000})
        {:keys [q unmount!]} (mount-test! (ui-overlay-stack-harness refs-atom mgr))]
    (t/async done
      (run-steps! done
        (fn []
          (toast/clear! mgr)
          (unmount!))
        [(fn []
           ;; Open parent Dialog
           (.click (q "[data-test='open-dlg']"))
           (wait-ms 80))

         (fn []
           (is (some? (q "[data-test='dlg-content']")) "Dialog mounted")
           (is (= "dialog" (.getAttribute (q "[data-test='dlg-content']") "role")))
           ;; Open 100-item Combobox inside Dialog
           (.click (q "[data-test='combo-trig']"))
           (wait-ms 80))

         (fn []
           (let [^js inp (q "[data-test='combo-inp']")
                 renders-before (:renders @refs-atom)
                 store-renders-before (store/store-renders (:store (:combo @refs-atom)))]
             (is (some? inp) "Combobox mounted inside Dialog")
             ;; Arrow down 3 times -> live :highlighted updates with ZERO component or store re-renders!
             (dispatch-key! inp "ArrowDown")
             (dispatch-key! inp "ArrowDown")
             (dispatch-key! inp "ArrowDown")
             (is (= renders-before (:renders @refs-atom))
                 "Arrowing through 100-item Combobox caused 0 Grove component re-renders")
             (is (= store-renders-before (store/store-renders (:store (:combo @refs-atom))))
                 ":highlighted is :live-only (0 store render bumps)")
             ;; Escape closes ONLY Combobox
             (dispatch-key! inp "Escape")
             (wait-ms 80)))

         (fn []
           (is (nil? (q "[data-test='combo-content']")) "Combobox closed on Escape")
           (is (some? (q "[data-test='dlg-content']")) "Parent Dialog stayed open")
           ;; Trigger toast and open nested Alert Dialog
           (toast/add! mgr {:title "Modal-safe Toast" :tone :success})
           (.click (q "[data-test='open-alert']"))
           (wait-ms 80))

         (fn []
           (let [^js alert-el (q "[data-test='alert-content']")
                 ^js toast-vp (q "[data-test='toast-vp']")]
             (is (some? alert-el) "Nested Alert Dialog mounted")
             (is (= "alertdialog" (.getAttribute alert-el "role")))
             (is (= 2 (count (layers/active-layers))) "2 active modal layers")
             (is (or (not (fn? (.-matches toast-vp)))
                     (.matches toast-vp ":popover-open"))
                 "Persistent toast viewport remains in Top Layer above nested alert dialog")
             ;; Escape #1 closes ONLY Alert Dialog
             (dispatch-key! js/document "Escape")
             (wait-ms 80)))

         (fn []
           (is (nil? (q "[data-test='alert-content']")) "Alert Dialog closed")
           (is (some? (q "[data-test='dlg-content']")) "Parent Dialog still open")
           ;; Escape #2 closes Dialog
           (dispatch-key! js/document "Escape")
           (wait-ms 80))

         (fn []
           (is (zero? (count (layers/active-layers))) "0 active layers after closing all dialogs"))]))))

;; Non-bubbling default events, ui/cancel! on ctrl, & explicit bubbling override

(defc ui-unhandled-child-switch []
  (ref child-sw (ui/use switch/primitive))
  (render
    (<< [:button {:data-test "child-unhandled" :ui/part [child-sw :root]} "Child Unhandled"])))

(defc ui-cancelable-child-switch [veto? log-ref]
  (ref child-sw (ui/use switch/primitive))
  (event ::switch/checked-change [_ {:keys [value reason source] :as ev} ctrl]
    (let [same-ctrl? (identical? ctrl child-sw)]
      (when veto?
        (ui/cancel! ctrl))
      (swap! log-ref conj
        {:who :child-cancelable
         :same-ctrl? same-ctrl?
         :pure-ev? (not (contains? ev :ctrl))
         :value value
         :reason reason
         :source? (keyword? source)
         :canceled? (ui/canceled? ctrl)})))
  (render
    (<< [:button {:data-test "child-cancelable" :ui/part [child-sw :root]} "Child Cancelable"])))

(defc ui-bubbling-child-switch []
  (ref child-sw (ui/use switch/primitive {:on-checked-change ::bubbled-toggle!}))
  (render
    (<< [:button {:data-test "child-bubbling" :ui/part [child-sw :root]} "Child Bubbling"])))

(defc ui-nested-events-parent [veto? log-ref]
  (ref parent-sw (ui/use switch/primitive))
  (event ::switch/checked-change [_ {:keys [value]} ctrl]
    (swap! log-ref conj {:who :parent-default :same-ctrl? (identical? ctrl parent-sw) :value value}))
  (event ::bubbled-toggle! [_ {:keys [value reason]} ctrl]
    (swap! log-ref conj {:who :parent-bubbled :has-ctrl? (some? ctrl) :value value :reason reason}))
  (render
    (<< [:div
         [:button {:data-test "parent-sw" :ui/part [parent-sw :root]} "Parent"]
         (ui-unhandled-child-switch)
         (ui-cancelable-child-switch veto? log-ref)
         (ui-bubbling-child-switch)])))

(deftest primitive-events-non-bubbling-cancel-and-override-test
  (let [log-ref (atom [])
        {:keys [q unmount!]} (mount-test! (ui-nested-events-parent true log-ref))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           ;; 1. Unhandled child switch toggles itself locally and MUST NOT bubble to parent!
           (.click (q "[data-test='child-unhandled']"))
           (is (= "true" (.getAttribute (q "[data-test='child-unhandled']") "aria-checked")))
           (is (empty? @log-ref) "unhandled child default event must not bubble into parent's handler")

           ;; 2. Child switch calls (ui/cancel! ctrl) synchronously -> uncontrolled write vetoed!
           (.click (q "[data-test='child-cancelable']"))
           (is (= "false" (.getAttribute (q "[data-test='child-cancelable']") "aria-checked"))
               "(ui/cancel! ctrl) vetoed uncontrolled switch toggle")
           (is (= [{:who :child-cancelable
                    :same-ctrl? true
                    :pure-ev? true
                    :value true
                    :reason :press
                    :source? true
                    :canceled? true}]
                  @log-ref))

           ;; 3. Explicit {:on-checked-change ::bubbled-toggle!} DOES bubble up to parent!
           (reset! log-ref [])
           (.click (q "[data-test='child-bubbling']"))
           (is (= [{:who :parent-bubbled :has-ctrl? true :value true :reason :press}] @log-ref))

           ;; 4. Parent's own switch fires its own ::switch/checked-change with identical ctrl
           (reset! log-ref [])
           (.click (q "[data-test='parent-sw']"))
           (is (= [{:who :parent-default :same-ctrl? true :value true}] @log-ref)))]))))

;; ============================================================================
;; 2. Multi-Channel DOM, Author Attrs, & Visibility/Usability Tests
;; ============================================================================

(defc ui-multi-channel-parts-harness [refs-atom]
  (ref tip (ui/use popover/tooltip-primitive {:delay 10 :close-delay 10}))
  (ref dlg (ui/use dialog/primitive))
  (bind _ (swap! refs-atom assoc :tip tip :dlg dlg))
  (render
    (<< [:div
         [:button {:data-test "multi-btn"
                   :aria-describedby "author-desc"
                   :ui/parts [[tip :trigger] [dlg :trigger]]}
          "Trigger"]
         (ui/when-present [tip :content]
           (<< [:div {:data-test "tip-content" :ui/part [tip :content]} "Helpful tip"]))
         (ui/when-present [dlg :content]
           (<< [:div {:data-test "dlg-content" :ui/part [dlg :content]}
                [:h2 {:ui/part [dlg :title]} "Dialog Title"]]))])))

(deftest multi-channel-parts-and-author-idref-test
  (let [refs-atom (atom {})
        {:keys [q unmount!]} (mount-test! (ui-multi-channel-parts-harness refs-atom))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           (let [^js btn (q "[data-test='multi-btn']")
                 {:keys [tip]} @refs-atom]
             (is (= "author-desc" (.getAttribute btn "aria-describedby")))
             (is (= "tooltip-trigger" (.getAttribute btn "data-slot"))
                 "first registered channel owns stable data-slot")
             (is (not (.hasAttribute btn "data-open")))
             (is (.hasAttribute btn "data-closed"))
             (ui/open! tip)))

         (fn []
           (let [^js btn (q "[data-test='multi-btn']")
                 ^js tip-el (q "[data-test='tip-content']")
                 {:keys [tip]} @refs-atom]
             (is (some? tip-el))
             (is (= (str "author-desc " (.getAttribute tip-el "id"))
                    (.getAttribute btn "aria-describedby"))
                 "opening tooltip merges IDREF without dropping author-desc")
             (is (.hasAttribute btn "data-open"))
             (is (not (.hasAttribute btn "data-closed")))
             (is (= "tooltip-trigger" (.getAttribute btn "data-slot")))
             (ui/close! tip)))

         (fn []
           (let [^js btn (q "[data-test='multi-btn']")
                 {:keys [dlg]} @refs-atom]
             (is (= "author-desc" (.getAttribute btn "aria-describedby"))
                 "closing tooltip restores author-desc")
             (is (not (.hasAttribute btn "data-open")))
             (is (.hasAttribute btn "data-closed"))
             (is (= "tooltip-trigger" (.getAttribute btn "data-slot")))
             ;; Open dialog while tooltip is closed
             (ui/open! dlg)
             (wait-ms 50)))

         (fn []
           (let [^js btn (q "[data-test='multi-btn']")
                 {:keys [tip]} @refs-atom]
             (is (.hasAttribute btn "data-open") "dialog open sets data-open")
             (is (not (.hasAttribute btn "data-closed"))
                 "data-open and data-closed are never contradictory")
             (is (= "author-desc" (.getAttribute btn "aria-describedby")))
             (is (= "tooltip-trigger" (.getAttribute btn "data-slot")))
             ;; Open tooltip while dialog is open
             (ui/open! tip)))

         (fn []
           (let [^js btn (q "[data-test='multi-btn']")
                 ^js tip-el (q "[data-test='tip-content']")
                 {:keys [tip]} @refs-atom]
             (is (some? tip-el))
             (is (= (str "author-desc " (.getAttribute tip-el "id"))
                    (.getAttribute btn "aria-describedby")))
             (is (.hasAttribute btn "data-open"))
             (is (not (.hasAttribute btn "data-closed")))
             ;; Close tooltip while dialog stays open -> must NOT clobber dialog's data-open
             (ui/close! tip)
             (wait-ms 50)))

         (fn []
           (let [^js btn (q "[data-test='multi-btn']")
                 {:keys [dlg]} @refs-atom]
             (is (= "author-desc" (.getAttribute btn "aria-describedby"))
                 "closing tooltip while dialog is open restores author-desc")
             (is (.hasAttribute btn "data-open")
                 "closing tooltip while dialog is open preserves dialog data-open")
             (is (not (.hasAttribute btn "data-closed"))
                 "closing tooltip while dialog is open does not set data-closed")
             (is (= "tooltip-trigger" (.getAttribute btn "data-slot")))
             (ui/close! dlg)
             (wait-ms 50)))

         (fn []
           (let [^js btn (q "[data-test='multi-btn']")]
             (is (not (.hasAttribute btn "data-open")))
             (is (.hasAttribute btn "data-closed"))
             (is (= "tooltip-trigger" (.getAttribute btn "data-slot")))))]))))

(def author-order-prim
  (store/define-primitive
    {:name ::author-order-probe
     :state (fn [_] {:count 1})
     :slots
     {:trigger {:attrs (fn [st {:keys [id]}]
                         {:id (str id "-trig")
                          :aria-label "Default primitive label"
                          :data-count (str (:count st))})}
      :panel {:attrs (fn [st {:keys [id]}]
                       {:id (str id "-panel")
                        :aria-labelledby (str id "-trig")
                        :data-count (str (:count st))})}}}))

(defc ui-author-order-harness [state-ref refs-atom]
  (ref ctrl-a (ui/use author-order-prim))
  (ref ctrl-b (ui/use author-order-prim))
  (bind {:keys [label-a id-a label-b id-b]} (sg/watch state-ref))
  (bind _ (swap! refs-atom assoc :ctrl-a ctrl-a :ctrl-b ctrl-b))
  (render
    (<< [:div
         ;; Part-first attribute map order with explicit :dom-id
         [:button {:ui/part [ctrl-a :trigger {:dom-id id-a}] :aria-label label-a :data-test "btn-a"} "A"]
         [:div {:data-test "panel-a" :ui/part [ctrl-a :panel]} "Panel A"]
         ;; Author-first attribute map order with explicit :dom-id
         [:button {:aria-label label-b :data-test "btn-b" :ui/part [ctrl-b :trigger {:dom-id id-b}]} "B"]
         [:div {:data-test "panel-b" :ui/part [ctrl-b :panel]} "Panel B"]])))

(deftest map-order-independent-author-attrs-and-dynamic-id-test
  (let [state-ref (atom {:label-a "Author label A"
                         :id-a "author-id-a"
                         :label-b "Author label B"
                         :id-b "author-id-b"})
        refs-atom (atom {})
        {:keys [q unmount!]} (mount-test! (ui-author-order-harness state-ref refs-atom))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           (let [^js btn-a (q "[data-test='btn-a']")
                 ^js panel-a (q "[data-test='panel-a']")
                 ^js btn-b (q "[data-test='btn-b']")
                 ^js panel-b (q "[data-test='panel-b']")
                 {:keys [ctrl-a ctrl-b]} @refs-atom]
             ;; Initial mount preserves author :aria-label and :id regardless of map order
             (is (= "Author label A" (.getAttribute btn-a "aria-label")))
             (is (= "author-id-a" (.getAttribute btn-a "id")))
             (is (= "author-id-a" (.getAttribute panel-a "aria-labelledby")))
             (is (= "Author label B" (.getAttribute btn-b "aria-label")))
             (is (= "author-id-b" (.getAttribute btn-b "id")))
             (is (= "author-id-b" (.getAttribute panel-b "aria-labelledby")))
             ;; Trigger subsequent store updates on both primitives
             (store/store-set! (:store ctrl-a) {:count 2})
             (store/store-set! (:store ctrl-b) {:count 2})))

         (fn []
           (let [^js btn-a (q "[data-test='btn-a']")
                 ^js panel-a (q "[data-test='panel-a']")
                 ^js btn-b (q "[data-test='btn-b']")
                 ^js panel-b (q "[data-test='panel-b']")]
             (is (= "2" (.getAttribute btn-a "data-count")))
             (is (= "Author label A" (.getAttribute btn-a "aria-label"))
                 "part-first author :aria-label survives store updates")
             (is (= "author-id-a" (.getAttribute btn-a "id"))
                 "part-first author :id survives store updates")
             (is (= "author-id-a" (.getAttribute panel-a "aria-labelledby")))
             (is (= "2" (.getAttribute btn-b "data-count")))
             (is (= "Author label B" (.getAttribute btn-b "aria-label"))
                 "author-first :aria-label survives store updates")
             (is (= "author-id-b" (.getAttribute btn-b "id"))
                 "author-first :id survives store updates")
             (is (= "author-id-b" (.getAttribute panel-b "aria-labelledby")))
             ;; Dynamically update author :id on both
             (swap! state-ref assoc :id-a "author-id-a-v2" :id-b "author-id-b-v2")))

         (fn []
           (let [^js btn-a (q "[data-test='btn-a']")
                 ^js panel-a (q "[data-test='panel-a']")
                 ^js btn-b (q "[data-test='btn-b']")
                 ^js panel-b (q "[data-test='panel-b']")]
             (is (= "author-id-a-v2" (.getAttribute btn-a "id")))
             (is (= "author-id-a-v2" (.getAttribute panel-a "aria-labelledby"))
                 "dynamic part-first author :id re-synced ID aliasing")
             (is (= "author-id-b-v2" (.getAttribute btn-b "id")))
             (is (= "author-id-b-v2" (.getAttribute panel-b "aria-labelledby"))
                 "dynamic author-first :id re-synced ID aliasing")
             ;; Clearing dynamic author :id (blank string) restores generated id and clears alias
             (swap! state-ref assoc :id-a "")))

         (fn []
           (let [^js btn-a (q "[data-test='btn-a']")
                 ^js panel-a (q "[data-test='panel-a']")
                 expected-id (str (:id (:ctrl-a @refs-atom)) "-trig")]
             (is (= expected-id (.getAttribute btn-a "id")))
             (is (= expected-id (.getAttribute panel-a "aria-labelledby")))))]))))

(deftest dom-visibility-and-usability-test
  (let [^js host (js/document.createElement "div")]
    (js/document.body.appendChild host)
    (try
      (let [^js detached (js/document.createElement "button")
            ^js visible-btn (js/document.createElement "button")
            ^js disabled-btn (js/document.createElement "button")
            ^js aria-dis-btn (js/document.createElement "button")
            ^js none-btn (js/document.createElement "button")
            ^js hidden-btn (js/document.createElement "button")
            ^js inert-wrap (js/document.createElement "div")
            ^js inert-child (js/document.createElement "button")]
        (set! (.-textContent detached) "Detached")
        (set! (.-textContent visible-btn) "Visible")
        (set! (.-textContent disabled-btn) "Disabled")
        (set! (.-disabled disabled-btn) true)
        (set! (.-textContent aria-dis-btn) "AriaDisabled")
        (.setAttribute aria-dis-btn "aria-disabled" "true")
        (set! (.-textContent none-btn) "None")
        (set! (.. none-btn -style -display) "none")
        (set! (.-textContent hidden-btn) "Hidden")
        (.setAttribute hidden-btn "hidden" "")
        (.setAttribute inert-wrap "inert" "")
        (set! (.-textContent inert-child) "InertChild")
        (.appendChild inert-wrap inert-child)
        (doseq [el [visible-btn disabled-btn aria-dis-btn none-btn hidden-btn inert-wrap]]
          (.appendChild host el))

        (is (false? (dom/el-visible? detached)))
        (is (false? (dom/el-usable? detached)))

        (is (true? (dom/el-visible? visible-btn)))
        (is (true? (dom/el-usable? visible-btn)))

        (is (true? (dom/el-visible? disabled-btn)))
        (is (false? (dom/el-usable? disabled-btn)))

        (is (true? (dom/el-visible? aria-dis-btn)))
        (is (false? (dom/el-usable? aria-dis-btn)))

        (is (false? (dom/el-visible? none-btn)))
        (is (false? (dom/el-usable? none-btn)))

        (is (false? (dom/el-visible? hidden-btn)))
        (is (false? (dom/el-usable? hidden-btn)))

        (is (false? (dom/el-visible? inert-child)))
        (is (false? (dom/el-usable? inert-child))))
      (finally
        (.remove host)))))

;; ============================================================================
;; 3. Repeat, Slider, & Number Input Regression Tests
;; ============================================================================

(defc ui-num-events-harness [log-ref ctrl-ref]
  (ref num (ui/use number-input/primitive {:min 16.0 :max 28.0 :step 0.5 :default-value 21.0}))
  (event ::number-input/value-change [_ {:keys [value reason]} _]
    (swap! log-ref conj [:change value reason]))
  (event ::number-input/value-commit [_ {:keys [value reason]} _]
    (swap! log-ref conj [:commit value reason]))
  (bind _ (reset! ctrl-ref num))
  (render
    (<< [:div {:ui/part [num :root]}
         [:div {:ui/part [num :group]}
          [:button {:data-test "dec" :ui/part [num :decrement]} "-"]
          [:input {:data-test "inp" :aria-label "Amount" :ui/part [num :input]}]
          [:button {:data-test "inc" :ui/part [num :increment]} "+"]]])))

(deftest number-input-touch-scroll-vs-tap-test
  (let [log-ref (atom [])
        ctrl-ref (atom nil)
        {:keys [q unmount!]} (mount-test! (ui-num-events-harness log-ref ctrl-ref))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           (let [^js inc-btn (q "[data-test='inc']")]
             ;; 1. Touch scroll (pointermove 20px > 10px touch slop) -> 0 changes, 0 commits
             (dispatch-pointer! inc-btn "pointerdown"
               {:client-x 10 :client-y 10 :button 0 :buttons 1 :pointer-id 11 :pointer-type "touch"})
             (dispatch-pointer! js/window "pointermove"
               {:client-x 10 :client-y 30 :buttons 1 :pointer-id 11 :pointer-type "touch"})
             (dispatch-pointer! js/window "pointerup"
               {:client-x 10 :client-y 30 :buttons 0 :pointer-id 11 :pointer-type "touch"})
             (is (= 21.0 (ui/value @ctrl-ref)) "touch scroll must not change value")
             (is (empty? @log-ref) "touch scroll must emit 0 changes and 0 commits")

             ;; 2. Touch pointercancel -> 0 changes, 0 commits
             (dispatch-pointer! inc-btn "pointerdown"
               {:client-x 10 :client-y 10 :button 0 :buttons 1 :pointer-id 12 :pointer-type "touch"})
             (dispatch-pointer! js/window "pointercancel"
               {:client-x 10 :client-y 10 :buttons 0 :pointer-id 12 :pointer-type "touch"})
             (is (= 21.0 (ui/value @ctrl-ref)) "touch pointercancel must not change value")
             (is (empty? @log-ref) "touch pointercancel must emit 0 changes and 0 commits")

             ;; 3. Short touch tap (0 movement) -> steps once and commits once
             (dispatch-pointer! inc-btn "pointerdown"
               {:client-x 10 :client-y 10 :button 0 :buttons 1 :pointer-id 13 :pointer-type "touch"})
             (dispatch-pointer! js/window "pointerup"
               {:client-x 10 :client-y 10 :buttons 0 :pointer-id 13 :pointer-type "touch"})
             (is (= 21.5 (ui/value @ctrl-ref)) "short touch tap steps once")
             (is (= [[:change 21.5 :increment]
                     [:commit 21.5 :increment-commit]]
                    @log-ref)
                 "short touch tap emits 1 change and 1 commit")))]))))

(defc ui-controlled-slider-harness [state-ref log-ref ctrl-ref]
  (ref sl (ui/use slider/primitive {:min 0 :max 100 :step 5 :large-step 10}))
  (bind {:keys [val]} (sg/watch state-ref))
  (hook (ui/sync! sl {:value val}))
  (event ::slider/value-change [_ {:keys [value reason]} _]
    (swap! state-ref assoc :val value)
    (swap! log-ref conj [:change value reason]))
  (event ::slider/value-commit [_ {:keys [value reason]} _]
    (swap! log-ref conj [:commit value reason]))
  (bind _ (reset! ctrl-ref sl))
  (render
    (<< [:div {:style {:width "200px" :height "24px"} :ui/part [sl :root]}
         [:div {:data-test "track" :style {:width "200px" :height "24px"} :ui/part [sl :track]}
          [:div {:data-test "thumb" :aria-label "Controlled slider" :ui/part [sl :thumb]}]]])))

(deftest slider-controlled-rapid-keys-and-drag-test
  (let [state-ref (atom {:val 40})
        log-ref (atom [])
        ctrl-ref (atom nil)
        {:keys [q unmount!]} (mount-test! (ui-controlled-slider-harness state-ref log-ref ctrl-ref))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           (let [^js thumb (q "[data-test='thumb']")]
             (is (= 40 (ui/value @ctrl-ref)))
             ;; 3 rapid same-tick ArrowRight keydowns + 1 keyup before next render must accumulate 40 -> 45 -> 50 -> 55 and commit 55 once
             (dispatch-key! thumb "ArrowRight")
             (dispatch-key! thumb "ArrowRight")
             (dispatch-key! thumb "ArrowRight")
             (dispatch-keyup! thumb "ArrowRight")
             (is (= [[:change 45 :arrow-key]
                     [:change 50 :arrow-key]
                     [:change 55 :arrow-key]
                     [:commit 55 :arrow-key]]
                    @log-ref))))

         (fn []
           (is (= 55 (ui/value @ctrl-ref)))
           (reset! log-ref [])
           ;; Fast same-tick pointerdown + pointerup in controlled mode commits dragged value (80)
           (let [^js track (q "[data-test='track']")
                 ^js rect (.getBoundingClientRect track)]
             (dispatch-pointer! track "pointerdown" {:client-x (+ (.-left rect) 160) :button 0 :buttons 1 :pointer-id 21})
             (dispatch-pointer! js/window "pointerup" {:client-x (+ (.-left rect) 160) :buttons 0 :pointer-id 21})
             (is (= [[:change 80 :pointer-down]
                     [:commit 80 :drag-end]]
                    @log-ref))))

         (fn []
           (is (= 80 (ui/value @ctrl-ref)))
           ;; External controlled :value update syncs cleanly
           (swap! state-ref assoc :val 30))

         (fn []
           (is (= 30 (ui/value @ctrl-ref))))]))))

(defc ui-noop-commit-harness [veto-ref log-ref refs-atom]
  (ref sl (ui/use slider/primitive {:min 0 :max 100 :step 1 :default-value 50}))
  (ref num (ui/use number-input/primitive {:min 16.0 :max 28.0 :step 0.5 :default-value 21.0}))
  (event ::slider/value-change [_ _ ctrl]
    (when @veto-ref
      (ui/cancel! ctrl)))
  (event ::slider/value-commit [_ {:keys [value reason]} _]
    (swap! log-ref conj [:slider-commit value reason]))
  (event ::number-input/value-commit [_ {:keys [value reason]} _]
    (swap! log-ref conj [:num-commit value reason]))
  (bind _ (swap! refs-atom assoc :sl sl :num num))
  (render
    (<< [:div
         [:div {:style {:width "200px" :height "24px"} :ui/part [sl :root]}
          [:div {:data-test "track" :style {:width "200px" :height "24px"} :ui/part [sl :track]}
           [:div {:data-test "thumb" :aria-label "No-op slider" :ui/part [sl :thumb]}]]]
         [:div {:ui/part [num :root]}
          [:input {:data-test "inp" :aria-label "No-op num" :ui/part [num :input]}]]])))

(deftest noop-commit-suppression-test
  (let [veto-ref (atom false)
        log-ref (atom [])
        refs-atom (atom {})
        {:keys [q unmount!]} (mount-test! (ui-noop-commit-harness veto-ref log-ref refs-atom))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           (let [^js track (q "[data-test='track']")
                 ^js thumb (q "[data-test='thumb']")
                 ^js inp (q "[data-test='inp']")
                 ^js rect (.getBoundingClientRect track)]
             ;; 1. Click/release slider thumb at current value (50% = left + 100) -> 0 commits
             (dispatch-pointer! thumb "pointerdown" {:client-x (+ (.-left rect) 100) :button 0 :buttons 1 :pointer-id 31})
             (dispatch-pointer! js/window "pointerup" {:client-x (+ (.-left rect) 100) :buttons 0 :pointer-id 31})
             (is (= 50 (ui/value (:sl @refs-atom))))
             (is (empty? @log-ref) "clicking/releasing slider without value change emits 0 commits")

             ;; 2. Drag slider while vetoed via ui/cancel! -> 0 commits
             (reset! veto-ref true)
             (dispatch-pointer! thumb "pointerdown" {:client-x (+ (.-left rect) 100) :button 0 :buttons 1 :pointer-id 32})
             (dispatch-pointer! js/window "pointermove" {:client-x (+ (.-left rect) 160) :buttons 1 :pointer-id 32})
             (dispatch-pointer! js/window "pointerup" {:client-x (+ (.-left rect) 160) :buttons 0 :pointer-id 32})
             (is (= 50 (ui/value (:sl @refs-atom))))
             (is (empty? @log-ref) "vetoed slider drag emits 0 commits")

             ;; 3. Focus and blur number-input without typing -> 0 commits
             (.focus inp)
             (.blur inp)
             (is (= 21.0 (ui/value (:num @refs-atom))))
             (is (empty? @log-ref) "focus + blur number-input without typing emits 0 commits")))]))))

(defc ui-num-in-dialog-harness [refs-atom]
  (ref dlg (ui/use dialog/primitive))
  (ref num (ui/use number-input/primitive {:min 16.0 :max 28.0 :step 0.5 :default-value 21.0}))
  (bind _ (swap! refs-atom assoc :dlg dlg :num num))
  (render
    (<< [:div
         [:button {:data-test "open-dlg" :ui/part [dlg :trigger]} "Open"]
         (ui/when-present [dlg :content]
           (<< [:div {:data-test "dlg-content" :ui/part [dlg :content]}
                [:h2 {:ui/part [dlg :title]} "Settings"]
                [:div {:ui/part [num :root]}
                 [:input {:data-test "dlg-inp" :aria-label "Target" :ui/part [num :input]}]]]))])))

(deftest number-input-escape-reverts-draft-inside-dialog-test
  (let [refs-atom (atom {})
        {:keys [q unmount!]} (mount-test! (ui-num-in-dialog-harness refs-atom))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           (.click (q "[data-test='open-dlg']"))
           (wait-ms 50))

         (fn []
           (let [^js dlg-el (q "[data-test='dlg-content']")
                 ^js inp (q "[data-test='dlg-inp']")
                 parent-saw-esc (atom false)
                 off-spy (dom/on dlg-el "keydown"
                           (fn [^js e]
                             (when (= "Escape" (.-key e))
                               (reset! parent-saw-esc true)))
                           nil)]
             (try
               (is (some? dlg-el))
               (is (some? inp))
               (.focus inp)
               (set! (.-value inp) "25.5")
               (.dispatchEvent inp (js/Event. "input" #js {:bubbles true}))
               (is (= "25.5" (:draft @(:num @refs-atom))))

               ;; Escape while editing reverts :draft and calls preventDefault + stopPropagation
               (let [ev (js/KeyboardEvent. "keydown" #js {:key "Escape" :bubbles true :cancelable true})]
                 (.dispatchEvent inp ev)
                 (is (true? (.-defaultPrevented ev)) "Escape while editing calls preventDefault()")
                 (is (false? @parent-saw-esc) "Escape while editing calls stopPropagation()")
                 (is (= "21.0" (:draft @(:num @refs-atom))) "Escape reverts :draft to formatted :value")
                 (is (= "21.0" (.-value inp)) "DOM input value reverted to formatted :value")
                 (is (= 21.0 (ui/value (:num @refs-atom))))
                 (is (true? (ui/open? (:dlg @refs-atom))) "enclosing Dialog stays open"))
               (finally
                 (when off-spy (off-spy))))
             (wait-ms 40)))

         (fn []
           (is (some? (q "[data-test='dlg-content']")) "Dialog remains mounted after Escape reverted draft")
           ;; Second Escape when not editing closes the enclosing Dialog
           (dispatch-key! (q "[data-test='dlg-inp']") "Escape")
           (wait-ms 50))

         (fn []
           (is (false? (ui/open? (:dlg @refs-atom))) "second Escape closes Dialog cleanly"))]))))

(defc ui-slider-valuetext-harness [stats-ref]
  (ref sl-unwatched (ui/use slider/primitive {:min 0 :max 100 :step 1 :default-value 42
                                              :value-text (fn [v] (str v "% volume"))}))
  (ref sl-watched (ui/use slider/primitive {:min 0 :max 100 :step 1 :default-value 42
                                            :value-text (fn [v] (str v "%"))}))
  (bind {:keys [value]} (ui/sync! sl-watched))
  (bind _ (swap! stats-ref assoc :sl-unwatched sl-unwatched :sl-watched sl-watched))
  (render
    (swap! stats-ref update :renders (fnil inc 0))
    (<< [:div
         [:span {:data-test "watched-val"} (str value)]
         [:div {:ui/part [sl-unwatched :root]}
          [:div {:data-test "thumb-u" :aria-label "Volume" :ui/part [sl-unwatched :thumb]}]]
         [:div {:ui/part [sl-watched :root]}
          [:div {:data-test "thumb-w" :aria-label "Watched" :ui/part [sl-watched :thumb]}]]])))

(deftest slider-value-text-live-no-rerender-test
  (let [stats-ref (atom {:renders 0})
        {:keys [q unmount!]} (mount-test! (ui-slider-valuetext-harness stats-ref))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           (let [^js thumb-u (q "[data-test='thumb-u']")
                 ^js thumb-w (q "[data-test='thumb-w']")
                 {:keys [sl-watched]} @stats-ref
                 renders-before (:renders @stats-ref)
                 store-renders-before (store/store-renders (:store sl-watched))]
             (is (= "42% volume" (.getAttribute thumb-u "aria-valuetext")))
             (is (= "42%" (.getAttribute thumb-w "aria-valuetext")))
             ;; Stepping unwatched slider updates :aria-valuetext live with 0 component re-renders
             (dispatch-key! thumb-u "ArrowRight")
             (is (= "43% volume" (.getAttribute thumb-u "aria-valuetext")))
             (is (= renders-before (:renders @stats-ref))
                 "stepping slider with :value-text caused 0 component re-renders")
             ;; Dynamically updating :value-text on watched slider updates :aria-valuetext live with 0 store/component re-renders
             (store/sync-dynamic-options! (ui/unwrap-inst sl-watched)
               {:value-text (fn [v] (str v " deg"))})
             (is (= "42 deg" (.getAttribute thumb-w "aria-valuetext")))
             (is (= store-renders-before (store/store-renders (:store sl-watched)))
                 ":value-text-fn is :live-only (0 store render bumps)")
             (is (= renders-before (:renders @stats-ref))
                 "updating :value-text caused 0 component re-renders")))]))))

;; ============================================================================
;; 4. Layers, Popup, Drawer, Popover, Tooltip, & Toast Regression Tests
;; ============================================================================

(defc ui-virtual-anchor-popover-harness [ctrl-ref]
  (ref pop (ui/use popover/primitive {:anchor {:x 120 :y 80 :width 40 :height 20}}))
  (bind _ (reset! ctrl-ref pop))
  (render
    (<< [:div
         (ui/when-present [pop :content]
           (<< [:div {:data-test "pop-content"
                      :style {:width "160px" :height "80px"}
                      :ui/part [pop :content]}
                [:div {:data-test "pop-arrow" :ui/part [pop :arrow]}]
                "Anchored content"]))])))

(deftest popover-virtual-anchor-and-arrow-test
  (let [ctrl-ref (atom nil)
        {:keys [q unmount!]} (mount-test! (ui-virtual-anchor-popover-harness ctrl-ref))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           (ui/open! @ctrl-ref)
           (wait-ms 50))

         (fn []
           (let [^js content (q "[data-test='pop-content']")
                 ^js arrow (q "[data-test='pop-arrow']")]
             (is (some? content))
             (is (some? arrow))
             (is (= "fixed" (.. content -style -position)))
             (is (= "120px" (.. content -style -left)))
             (is (= "106px" (.. content -style -top)))
             (is (= "bottom" (.getAttribute content "data-side")))
             (is (= "start" (.getAttribute content "data-align")))
             (is (= "20px" (.. content -style (getPropertyValue "--arrow-offset"))))
             ;; Arrow mirrors placement attributes and --arrow-offset
             (is (= "true" (.getAttribute arrow "aria-hidden")))
             (is (= "bottom" (.getAttribute arrow "data-side")))
             (is (= "start" (.getAttribute arrow "data-align")))
             (is (= "20px" (.. arrow -style (getPropertyValue "--arrow-offset"))))))]))))

(defc ui-popover-anchor-focus-harness [log-ref refs-atom]
  (ref pop-hide (ui/use popover/primitive))
  (ref pop-ret (ui/use popover/primitive {:close-on-anchor-hidden? false}))
  (event ::popover/open-change [_ {:keys [value reason]} ctrl]
    (when (identical? ctrl pop-hide)
      (swap! log-ref conj [value reason])))
  (bind _ (swap! refs-atom assoc :pop-hide pop-hide :pop-ret pop-ret))
  (render
    (<< [:div
         [:button {:data-test "hide-trig" :ui/part [pop-hide :trigger]} "Hide Trigger"]
         (ui/when-present [pop-hide :content]
           (<< [:div {:data-test "hide-content" :ui/part [pop-hide :content]}
                [:button {:data-test "hide-inner"} "Inside"]]))

         [:button {:data-test "fallback-btn"} "Fallback"]
         [:button {:data-test "ret-trig" :ui/part [pop-ret :trigger]} "Return Trigger"]
         (ui/when-present [pop-ret :content]
           (<< [:div {:data-test "ret-content" :ui/part [pop-ret :content]}
                [:button {:data-test "ret-inner"} "Inner"]]))])))

(deftest popover-hidden-anchor-auto-dismiss-and-return-focus-test
  (let [log-ref (atom [])
        refs-atom (atom {})
        {:keys [q unmount!]} (mount-test! (ui-popover-anchor-focus-harness log-ref refs-atom))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           ;; 1. Open popover, then hide trigger and trigger resize -> dismisses with :anchor-hidden
           (.click (q "[data-test='hide-trig']"))
           (wait-ms 50))

         (fn []
           (is (true? (ui/open? (:pop-hide @refs-atom))))
           (let [^js trig (q "[data-test='hide-trig']")]
             (set! (.. trig -style -display) "none")
             (.dispatchEvent js/window (js/Event. "resize")))
           (wait-ms 60))

         (fn []
           (is (false? (ui/open? (:pop-hide @refs-atom)))
               "hiding trigger + resize dismisses popover")
           (is (some #(= [false :anchor-hidden] %) @log-ref)
               "dismissal reports :reason :anchor-hidden")

           ;; 2. return-focus! skips disabled trigger and falls back to previous usable element
           (let [^js fb (q "[data-test='fallback-btn']")]
             (.focus fb)
             (is (identical? fb (dom/active-element)))
             (ui/open! (:pop-ret @refs-atom))
             (wait-ms 50)))

         (fn []
           (let [^js inner (q "[data-test='ret-inner']")
                 ^js trig (q "[data-test='ret-trig']")]
             (is (identical? inner (dom/active-element)) "initial focus moved inside popover")
             (set! (.-disabled trig) true)
             (dispatch-key! inner "Escape")
             (wait-ms 50)))

         (fn []
           (let [^js fb (q "[data-test='fallback-btn']")
                 ^js trig (q "[data-test='ret-trig']")]
             (is (identical? fb (dom/active-element))
                 "return-focus! skipped disabled trigger and focused usable fallback")
             (is (not (identical? trig (dom/active-element))))
             ;; 3. return-focus! also skips hidden trigger
             (set! (.-disabled trig) false)
             (.focus fb)
             (ui/open! (:pop-ret @refs-atom))
             (wait-ms 50)))

         (fn []
           (let [^js inner (q "[data-test='ret-inner']")
                 ^js trig (q "[data-test='ret-trig']")]
             (is (identical? inner (dom/active-element)))
             (set! (.. trig -style -display) "none")
             (dispatch-key! inner "Escape")
             (wait-ms 50)))

         (fn []
           (let [^js fb (q "[data-test='fallback-btn']")]
             (is (identical? fb (dom/active-element))
                 "return-focus! skipped hidden trigger and focused usable fallback")))]))))

(defc ui-drawer-regression-harness [log-ref refs-atom]
  (ref rtl-drawer (ui/use dialog/drawer-primitive {:side :start}))
  (ref swipe-drawer (ui/use dialog/drawer-primitive {:side :right}))
  (ref locked-drawer (ui/use dialog/drawer-primitive {:side :right :dismissible? false}))
  (event ::dialog/open-change [_ {:keys [value reason]} ctrl]
    (let [who (cond
                (identical? ctrl rtl-drawer) :rtl
                (identical? ctrl swipe-drawer) :swipe
                (identical? ctrl locked-drawer) :locked
                :else :other)]
      (swap! log-ref conj [:open-change who value reason])))
  (event ::dialog/dismiss-attempt [_ {:keys [reason]} ctrl]
    (let [who (if (identical? ctrl locked-drawer) :locked :other)]
      (swap! log-ref conj [:dismiss-attempt who reason])))
  (bind _ (swap! refs-atom assoc :rtl rtl-drawer :swipe swipe-drawer :locked locked-drawer))
  (render
    (<< [:div
         [:div {:dir "rtl"}
          (ui/when-present [rtl-drawer :content]
            (<< [:div {:data-test "rtl-content"
                       :style {:width "200px" :height "240px"}
                       :ui/part [rtl-drawer :content]}
                 [:h2 {:ui/part [rtl-drawer :title]} "RTL Drawer"]]))]

         (ui/when-present [swipe-drawer :content]
           (<< [:div {:data-test "swipe-content"
                      :style {:width "200px" :height "240px"}
                      :ui/part [swipe-drawer :content]}
                [:h2 {:ui/part [swipe-drawer :title]} "Swipe Drawer"]
                [:div {:data-test "no-drag" :data-drawer-no-drag ""} "Ignore Drag"]]))

         (ui/when-present [locked-drawer :content]
           (<< [:div {:data-test "locked-content"
                      :style {:width "200px" :height "240px"}
                      :ui/part [locked-drawer :content]}
                [:h2 {:ui/part [locked-drawer :title]} "Locked Drawer"]]))])))

(deftest drawer-rtl-side-and-swipe-to-dismiss-test
  (let [log-ref (atom [])
        refs-atom (atom {})
        {:keys [q unmount!]} (mount-test! (ui-drawer-regression-harness log-ref refs-atom))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           ;; 1. RTL logical :side :start resolves to physical "right" inside dir="rtl"
           (ui/open! (:rtl @refs-atom))
           (wait-ms 50))

         (fn []
           (let [^js rtl-el (q "[data-test='rtl-content']")]
             (is (some? rtl-el))
             (is (= "right" (.getAttribute rtl-el "data-side"))
                 "logical :side :start resolves to physical right in dir=rtl")
             (ui/close! (:rtl @refs-atom))
             (wait-ms 50)))

         (fn []
           ;; 2. Open dismissible swipe drawer
           (reset! log-ref [])
           (ui/open! (:swipe @refs-atom))
           (wait-ms 50))

         (fn []
           (let [^js sw-el (q "[data-test='swipe-content']")
                 ^js no-drag (q "[data-test='no-drag']")]
             (is (some? sw-el))
             (is (= "right" (.getAttribute sw-el "data-side")))
             ;; Child with [data-drawer-no-drag] suppresses swipe
             (dispatch-pointer! no-drag "pointerdown"
               {:client-x 100 :client-y 100 :button 0 :buttons 1 :pointer-id 41 :pointer-type "touch"})
             (dispatch-pointer! js/window "pointermove"
               {:client-x 240 :client-y 100 :buttons 1 :pointer-id 41 :pointer-type "touch"})
             (is (not (.hasAttribute sw-el "data-swiping"))
                 "[data-drawer-no-drag] suppresses swipe tracking")
             (dispatch-pointer! js/window "pointerup"
               {:client-x 240 :client-y 100 :buttons 0 :pointer-id 41 :pointer-type "touch"})
             (is (true? (ui/open? (:swipe @refs-atom)))
                 "drawer stays open when swiping on [data-drawer-no-drag]")

             ;; Swipe past threshold on drawer content closes with :reason :swipe
             (reset! log-ref [])
             (dispatch-pointer! sw-el "pointerdown"
               {:client-x 100 :client-y 100 :button 0 :buttons 1 :pointer-id 42 :pointer-type "touch"})
             (dispatch-pointer! js/window "pointermove"
               {:client-x 120 :client-y 100 :buttons 1 :pointer-id 42 :pointer-type "touch"})
             (is (.hasAttribute sw-el "data-swiping") "active swipe sets data-swiping")
             (dispatch-pointer! js/window "pointermove"
               {:client-x 230 :client-y 100 :buttons 1 :pointer-id 42 :pointer-type "touch"})
             (dispatch-pointer! js/window "pointerup"
               {:client-x 230 :client-y 100 :buttons 0 :pointer-id 42 :pointer-type "touch"})
             (is (false? (ui/open? (:swipe @refs-atom))) "swipe past threshold closed drawer")
             (is (= [[:open-change :swipe false :swipe]] @log-ref))
             (wait-ms 50)))

         (fn []
           ;; 3. Non-dismissible drawer (:dismissible? false) emits dismiss-attempt with :reason :swipe and stays open
           (reset! log-ref [])
           (ui/open! (:locked @refs-atom))
           (wait-ms 50))

         (fn []
           (let [^js lk-el (q "[data-test='locked-content']")]
             (is (some? lk-el))
             (reset! log-ref [])
             (dispatch-pointer! lk-el "pointerdown"
               {:client-x 100 :client-y 100 :button 0 :buttons 1 :pointer-id 43 :pointer-type "touch"})
             (dispatch-pointer! js/window "pointermove"
               {:client-x 120 :client-y 100 :buttons 1 :pointer-id 43 :pointer-type "touch"})
             (dispatch-pointer! js/window "pointermove"
               {:client-x 230 :client-y 100 :buttons 1 :pointer-id 43 :pointer-type "touch"})
             (dispatch-pointer! js/window "pointerup"
               {:client-x 230 :client-y 100 :buttons 0 :pointer-id 43 :pointer-type "touch"})
             (is (true? (ui/open? (:locked @refs-atom))) ":dismissible? false keeps drawer open")
             (is (= [[:dismiss-attempt :locked :swipe]] @log-ref)
                 ":dismissible? false emits dismiss-attempt with :reason :swipe")
             (ui/close! (:locked @refs-atom))
             (wait-ms 50)))]))))

(defc ui-tooltip-regression-harness [refs-atom]
  (ref tip1 (ui/use popover/tooltip-primitive {:delay 15 :close-delay 15}))
  (ref tip2 (ui/use popover/tooltip-primitive {:delay 15 :close-delay 15 :close-on-press? false}))
  (bind _ (swap! refs-atom assoc :tip1 tip1 :tip2 tip2))
  (render
    (<< [:div {:style {:padding-top "120px" :padding-left "200px"}}
         [:button {:data-test "tip1-trig" :ui/part [tip1 :trigger]} "Tip 1"]
         (ui/when-present [tip1 :content]
           (<< [:div {:data-test "tip1-content"
                      :style {:width "80px" :height "28px"}
                      :ui/part [tip1 :content]}
                "Tip 1 body"]))

         [:button {:data-test "tip2-trig" :ui/part [tip2 :trigger]} "Tip 2"]
         (ui/when-present [tip2 :content]
           (<< [:div {:data-test "tip2-content"
                      :style {:width "80px" :height "28px"}
                      :ui/part [tip2 :content]}
                "Tip 2 body"]))])))

(deftest tooltip-defaults-touch-ignore-and-press-close-test
  (let [refs-atom (atom {})
        {:keys [q unmount!]} (mount-test! (ui-tooltip-regression-harness refs-atom))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           ;; 1. Touch pointerenter must be ignored
           (dispatch-pointer! (q "[data-test='tip1-trig']") "pointerenter" {:pointer-type "touch"})
           (wait-ms 50))

         (fn []
           (is (false? (ui/open? (:tip1 @refs-atom))) "tooltip ignores pointerenter with pointerType=touch")
           (is (nil? (q "[data-test='tip1-content']")))
           ;; 2. Mouse pointerenter opens tooltip with defaults data-side="top" / data-align="center"
           (dispatch-pointer! (q "[data-test='tip1-trig']") "pointerenter" {:pointer-type "mouse"})
           (wait-ms 50))

         (fn []
           (let [^js content (q "[data-test='tip1-content']")]
             (is (true? (ui/open? (:tip1 @refs-atom))))
             (is (some? content))
             (is (= "tooltip" (.getAttribute content "role")))
             (is (= "top" (.getAttribute content "data-side"))
                 "tooltip defaults to data-side=top")
             (is (= "center" (.getAttribute content "data-align"))
                 "tooltip defaults to data-align=center")
             ;; 3. Clicking trigger closes tooltip by default
             (.click (q "[data-test='tip1-trig']"))
             (wait-ms 40)))

         (fn []
           (is (false? (ui/open? (:tip1 @refs-atom))) "clicking trigger closes tooltip")
           ;; 4. :close-on-press? false keeps tooltip open on trigger click
           (dispatch-pointer! (q "[data-test='tip2-trig']") "pointerenter" {:pointer-type "mouse"})
           (wait-ms 50))

         (fn []
           (is (true? (ui/open? (:tip2 @refs-atom))))
           (.click (q "[data-test='tip2-trig']"))
           (wait-ms 30))

         (fn []
           (is (true? (ui/open? (:tip2 @refs-atom)))
               ":close-on-press? false keeps tooltip open when trigger is clicked"))]))))

(defc ui-toast-regression-harness [^:stable toast-mgr]
  (ref vp (ui/use toast/viewport-primitive {:manager toast-mgr}))
  (bind toasts (sg/watch toast-mgr))
  (render
    (<< [:div
         [:button {:data-test "outside-focus"} "Outside"]
         [:div {:data-test "toast-vp" :ui/part [vp :viewport]}
          (sg/each toasts :id [{:keys [id title tone]}]
            (<< [:div {:data-test (str "toast-" id)
                       :ui/part [vp :item {:id id :tone tone}]}
                 [:span title]
                 [:button {:data-test (str "toast-btn-" id)} "Focus"]]))]])))

(deftest toast-eviction-focus-pause-and-urgent-tone-test
  (let [mgr (toast/create-toast-manager {:limit 2 :default-duration 5000})
        state-box (atom {})
        {:keys [q unmount!]} (mount-test! (ui-toast-regression-harness mgr))]
    (t/async done
      (run-steps! done
        (fn []
          (toast/clear! mgr)
          (unmount!))
        [(fn []
           ;; 1. :limit eviction cancels evicted toast timer
           (toast/add! mgr {:id "t1" :title "Old" :duration 60})
           (toast/add! mgr {:id "t2" :title "Mid" :duration 5000})
           (toast/add! mgr {:id "t3" :title "New" :duration 5000})
           (is (= ["t2" "t3"] (mapv :id @mgr)) ":limit 2 evicted oldest toast t1")
           (is (nil? (toast/remaining-ms mgr "t1")) "evicted toast timer metadata cleared")
           ;; Re-add t1 with long duration; if old 60ms timer had survived, it would dismiss t1
           (toast/add! mgr {:id "t1" :title "Readded" :duration 5000})
           (wait-ms 95))

         (fn []
           (is (some #(= "t1" (:id %)) @mgr)
               "evicted toast's old timer was canceled and did not dismiss re-added toast")

           ;; 2. :tone :danger gets role="alert" + aria-live="assertive", normal gets role="status" + aria-live="polite"
           (toast/clear! mgr)
           (toast/add! mgr {:id "urg" :title "Fault" :tone :danger :duration 5000})
           (toast/add! mgr {:id "norm" :title "Saved" :tone :info :duration 5000})
           (wait-ms 30))

         (fn []
           (let [^js urg (q "[data-test='toast-urg']")
                 ^js norm (q "[data-test='toast-norm']")]
             (is (some? urg))
             (is (some? norm))
             (is (= "alert" (.getAttribute urg "role")))
             (is (= "assertive" (.getAttribute urg "aria-live")))
             (is (= "status" (.getAttribute norm "role")))
             (is (= "polite" (.getAttribute norm "aria-live")))

             ;; 3. Pause on :focusin / resume on :focusout preserves remaining ms (doesn't reset to 2000ms)
             (toast/clear! mgr)
             (toast/add! mgr {:id "p1" :title "Pausable" :duration 700})
             (wait-ms 220)))

         (fn []
           (let [^js vp (q "[data-test='toast-vp']")
                 ^js inner-btn (q "[data-test='toast-btn-p1']")]
             (is (some? inner-btn))
             (dispatch-focus-event! inner-btn "focusin" nil)
             (is (.hasAttribute vp "data-paused") "focusin pauses toast viewport")
             (let [rem-paused (toast/remaining-ms mgr "p1")]
               (is (and (number? rem-paused) (< rem-paused 600) (> rem-paused 120))
                   (str "paused remaining-ms should reflect elapsed time, got: " rem-paused))
               (swap! state-box assoc :rem-paused rem-paused))
             (wait-ms 180)))

         (fn []
           (let [^js vp (q "[data-test='toast-vp']")
                 ^js out-btn (q "[data-test='outside-focus']")
                 rem-paused (:rem-paused @state-box)]
             (is (= ["p1"] (mapv :id @mgr)) "toast stayed alive while paused")
             (is (= rem-paused (toast/remaining-ms mgr "p1"))
                 "remaining-ms stayed frozen during pause")
             (dispatch-focus-event! vp "focusout" out-btn)
             (is (not (.hasAttribute vp "data-paused")) "focusout outside viewport resumes timers")
             (let [rem-resumed (toast/remaining-ms mgr "p1")]
               (is (and (number? rem-resumed)
                        (<= rem-resumed (+ (max 250 rem-paused) 40))
                        (< rem-resumed 600))
                   (str "resumed remaining-ms preserved instead of resetting to 2000ms, got: " rem-resumed))
               (wait-ms (+ (max 250 rem-paused) 140)))))

         (fn []
           (is (empty? @mgr) "toast auto-dismissed after preserved remaining duration elapsed"))]))))

;; ============================================================================
;; 5. Collapsible, Accordion, Segmented, Tabs, & Select Regression Tests
;; ============================================================================

(defc ui-collapsible-regression-harness [refs-atom]
  (ref open-coll (ui/use collapsible/primitive {:default-open? true}))
  (ref closed-coll (ui/use collapsible/primitive {:default-open? false}))
  (bind _ (swap! refs-atom assoc :open open-coll :closed closed-coll))
  (render
    (<< [:div
         [:div {:ui/part [open-coll :root]}
          [:button {:data-test "open-trig" :ui/part [open-coll :trigger]} "Open Coll"]
          (ui/when-present [open-coll :panel]
            (<< [:div {:data-test "open-panel" :ui/part [open-coll :panel]}
                 [:button {:data-test "open-inner"} "Inner Focus"]]))]

         [:div {:ui/part [closed-coll :root]}
          [:button {:data-test "closed-trig" :ui/part [closed-coll :trigger]} "Closed Coll"]
          (ui/when-present [closed-coll :panel]
            (<< [:div {:data-test "closed-panel" :ui/part [closed-coll :panel]} "Opened Details"]))]])))

(deftest collapsible-focus-restore-and-initial-open-animation-test
  (let [refs-atom (atom {})
        {:keys [q unmount!]} (mount-test! (ui-collapsible-regression-harness refs-atom))]
    ;; Check synchronously before any rAF clears data-starting-style
    (ui/flush!)
    (let [^js open-panel (q "[data-test='open-panel']")
          ^js closed-trig (q "[data-test='closed-trig']")]
      (is (some? open-panel))
      (is (not (.hasAttribute open-panel "data-starting-style"))
          "mounting collapsible with :default-open? true must NOT set data-starting-style")
      (is (nil? (q "[data-test='closed-panel']")))
      (.click closed-trig)
      (ui/flush!)
      (let [^js closed-panel (q "[data-test='closed-panel']")]
        (is (some? closed-panel))
        (is (.hasAttribute closed-panel "data-starting-style")
            "opening a closed collapsible DOES set data-starting-style")))
    (t/async done
      (run-steps! done unmount!
        [(fn []
           ;; Closing while focus is inside :panel restores focus to :trigger
           (let [^js trig (q "[data-test='open-trig']")
                 ^js inner (q "[data-test='open-inner']")]
             (.focus inner)
             (is (identical? inner (dom/active-element)))
             (ui/close! (:open @refs-atom))
             (is (identical? trig (dom/active-element))
                 "closing collapsible while focus is inside :panel restores focus to :trigger")))]))))

(defc ui-accordion-non-collapsible-harness [ctrl-ref]
  (ref acc (ui/use collapsible/accordion-primitive {:default-value :a :collapsible? false}))
  (bind _ (reset! ctrl-ref acc))
  (render
    (<< [:div {:ui/part [acc :root]}
         [:div {:ui/part [acc :item {:value :a}]}
          [:button {:data-test "acc-trig-a" :ui/part [acc :trigger {:value :a}]} "Section A"]
          (ui/when-present [acc :panel {:value :a}]
            (<< [:div {:data-test "acc-panel-a" :ui/part [acc :panel {:value :a}]} "Body A"]))]
         [:div {:ui/part [acc :item {:value :b}]}
          [:button {:data-test "acc-trig-b" :ui/part [acc :trigger {:value :b}]} "Section B"]
          (ui/when-present [acc :panel {:value :b}]
            (<< [:div {:data-test "acc-panel-b" :ui/part [acc :panel {:value :b}]} "Body B"]))]])))

(deftest accordion-non-collapsible-sole-open-aria-disabled-test
  (let [ctrl-ref (atom nil)
        {:keys [q unmount!]} (mount-test! (ui-accordion-non-collapsible-harness ctrl-ref))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           (let [^js ta (q "[data-test='acc-trig-a']")
                 ^js tb (q "[data-test='acc-trig-b']")]
             (is (= "true" (.getAttribute ta "aria-expanded")))
             (is (= "true" (.getAttribute ta "aria-disabled"))
                 "sole open trigger with :collapsible? false gets aria-disabled=true")
             (is (not (.hasAttribute ta "disabled"))
                 "sole open trigger must NOT set native disabled attribute")
             (is (false? (.-disabled ta)))
             (is (= "false" (.getAttribute tb "aria-expanded")))
             (is (nil? (.getAttribute tb "aria-disabled")))
             ;; Clicking sole open trigger keeps it open
             (.click ta)
             (is (= #{:a} (ui/value @ctrl-ref)))
             ;; Clicking B transfers open state and aria-disabled to B
             (.click tb)))

         (fn []
           (let [^js ta (q "[data-test='acc-trig-a']")
                 ^js tb (q "[data-test='acc-trig-b']")]
             (is (= #{:b} (ui/value @ctrl-ref)))
             (is (= "false" (.getAttribute ta "aria-expanded")))
             (is (nil? (.getAttribute ta "aria-disabled")))
             (is (= "true" (.getAttribute tb "aria-expanded")))
             (is (= "true" (.getAttribute tb "aria-disabled")))
             (is (not (.hasAttribute tb "disabled")))))]))))

(defc ui-segmented-regression-harness [refs-atom]
  (ref seg (ui/use segmented/primitive {:default-value :auto}))
  (ref ro-seg (ui/use segmented/primitive {:default-value :auto :read-only? true}))
  (bind _ (swap! refs-atom assoc :seg seg :ro-seg ro-seg))
  (render
    (<< [:div
         [:div {:data-test "seg-root"
                :style {:display "flex" :flex-direction "row" :position "relative"}
                :ui/part [seg :root]}
          [:div {:data-test "seg-ind" :ui/part [seg :indicator]}]
          [:button {:data-test "seg-auto" :style {:width "60px"} :ui/part [seg :item {:value :auto}]} "Auto"]
          [:button {:data-test "seg-eco" :style {:width "60px"} :ui/part [seg :item {:value :eco}]} "Eco"]
          [:button {:data-test "seg-boost" :style {:width "60px"} :ui/part [seg :item {:value :boost}]} "Boost"]]

         [:div {:data-test "ro-root" :ui/part [ro-seg :root]}
          [:button {:data-test "ro-auto" :ui/part [ro-seg :item {:value :auto}]} "Auto"]
          [:button {:data-test "ro-eco" :ui/part [ro-seg :item {:value :eco}]} "Eco"]]])))

(deftest segmented-control-four-way-readonly-and-direction-test
  (let [refs-atom (atom {})
        {:keys [q unmount!]} (mount-test! (ui-segmented-regression-harness refs-atom))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           (let [^js root (q "[data-test='seg-root']")
                 ^js ind (q "[data-test='seg-ind']")
                 ^js b-auto (q "[data-test='seg-auto']")
                 ^js ro-root (q "[data-test='ro-root']")
                 ^js ro-eco (q "[data-test='ro-eco']")]
             (is (= "none" (.getAttribute root "data-activation-direction")))
             (is (= "none" (.getAttribute ind "data-activation-direction")))
             ;; Read-only sets aria-readonly="true" on :root and blocks changes
             (is (= "true" (.getAttribute ro-root "aria-readonly")))
             (is (.hasAttribute ro-root "data-readonly"))
             (.click ro-eco)
             (is (= :auto (ui/value (:ro-seg @refs-atom))) ":read-only? blocks click changes")

             ;; 4-way APG radiogroup: ArrowDown navigates forward and sets direction="right"
             (.focus b-auto)
             (dispatch-key! b-auto "ArrowDown")))

         (fn []
           (let [^js root (q "[data-test='seg-root']")
                 ^js ind (q "[data-test='seg-ind']")
                 ^js b-eco (q "[data-test='seg-eco']")]
             (is (= :eco (ui/value (:seg @refs-atom))) "ArrowDown moved to next item")
             (is (= "right" (.getAttribute root "data-activation-direction"))
                 "moving right sets data-activation-direction=right on :root")
             (is (= "right" (.getAttribute ind "data-activation-direction"))
                 "moving right sets data-activation-direction=right on :indicator")
             (dispatch-key! b-eco "ArrowDown")))

         (fn []
           (let [^js b-boost (q "[data-test='seg-boost']")]
             (is (= :boost (ui/value (:seg @refs-atom))))
             ;; ArrowUp navigates backward and sets direction="left"
             (dispatch-key! b-boost "ArrowUp")))

         (fn []
           (let [^js root (q "[data-test='seg-root']")
                 ^js ind (q "[data-test='seg-ind']")]
             (is (= :eco (ui/value (:seg @refs-atom))) "ArrowUp moved to previous item")
             (is (= "left" (.getAttribute root "data-activation-direction"))
                 "moving left sets data-activation-direction=left on :root")
             (is (= "left" (.getAttribute ind "data-activation-direction"))
                 "moving left sets data-activation-direction=left on :indicator")))]))))

(defc ui-tabs-regression-harness [state-ref ctrl-ref]
  (ref tctrl (ui/use tabs/primitive))
  (bind {:keys [show-btn?]} (sg/watch state-ref))
  (bind _ (reset! ctrl-ref tctrl))
  (render
    (<< [:div {:ui/part [tctrl :root]}
         [:div {:ui/part [tctrl :list]}
          [:button {:data-test "tab-dis" :ui/part [tctrl :tab {:value :disabled :disabled? true}]} "Disabled"]
          [:button {:data-test "tab-first" :ui/part [tctrl :tab {:value :first}]} "First"]
          [:button {:data-test "tab-second" :ui/part [tctrl :tab {:value :second}]} "Second"]]
         (ui/when-present [tctrl :panel {:value :first}]
           (<< [:div {:data-test "panel-first" :ui/part [tctrl :panel {:value :first}]}
                "Text only content"
                (when show-btn?
                  (<< [:button {:data-test "dyn-btn"} "Action"]))]))
         (ui/when-present [tctrl :panel {:value :second}]
           (<< [:div {:data-test "panel-second" :ui/part [tctrl :panel {:value :second}]}
                [:button {:data-test "sec-btn"} "Second Action"]]))])))

(deftest tabs-auto-select-default-and-dynamic-panel-tabindex-test
  (let [state-ref (atom {:show-btn? false})
        ctrl-ref (atom nil)
        {:keys [q unmount!]} (mount-test! (ui-tabs-regression-harness state-ref ctrl-ref))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           ;; Omitting :value and :default-value auto-selects first enabled tab (skipping disabled)
           (is (= :first (ui/value @ctrl-ref))
               "tabs auto-selects first enabled tab when :value and :default-value are omitted")
           (is (= "true" (.getAttribute (q "[data-test='tab-first']") "aria-selected")))
           (let [^js p1 (q "[data-test='panel-first']")]
             (is (some? p1))
             (is (= "0" (.getAttribute p1 "tabindex"))
                 "text-only :panel has tabindex=0")
             ;; Dynamically insert a tabbable button into :panel
             (swap! state-ref assoc :show-btn? true)
             (wait-ms 35)))

         (fn []
           (let [^js p1 (q "[data-test='panel-first']")]
             (is (some? (q "[data-test='dyn-btn']")))
             (is (not (.hasAttribute p1 "tabindex"))
                 ":panel removes tabindex when it contains a tabbable button")
             ;; Remove the tabbable button again -> tabindex="0" restored
             (swap! state-ref assoc :show-btn? false)
             (wait-ms 35)))

         (fn []
           (let [^js p1 (q "[data-test='panel-first']")]
             (is (nil? (q "[data-test='dyn-btn']")))
             (is (= "0" (.getAttribute p1 "tabindex"))
                 ":panel restores tabindex=0 when tabbable button is removed")
             (.click (q "[data-test='tab-second']"))
             (wait-ms 35)))

         (fn []
           (let [^js p2 (q "[data-test='panel-second']")]
             (is (= :second (ui/value @ctrl-ref)))
             (is (some? p2))
             (is (not (.hasAttribute p2 "tabindex"))
                 "initial :panel with tabbable button omits tabindex")))]))))

(def closed-select-items
  [{:value :alpha :label "Alpha"}
   {:value :beta :label "Beta"}
   {:value :bravo :label "Bravo"}
   {:value :delta :label "Delta"}
   {:value :zeta :label "Zeta" :disabled? true}])

(defc ui-select-regression-harness [refs-atom]
  (ref sel (ui/use select/primitive {:default-value :beta :items closed-select-items}))
  (ref combo (ui/use select/primitive {:multiple? true :default-value [:i1]}))
  (bind _ (swap! refs-atom assoc :sel sel :combo combo))
  (render
    (<< [:div
         ;; 1. Single Select with :items for closed-trigger typeahead/Home/End + :clear
         [:div {:ui/part [sel :root]}
          [:button {:data-test "sel-trig" :ui/part [sel :trigger]} "Select"]
          [:button {:data-test "sel-clear" :ui/part [sel :clear]} "X"]
          (ui/when-present [sel :content]
            (<< [:div {:data-test "sel-content" :ui/part [sel :content]}
                 [:div {:ui/part [sel :list]}
                  (sg/each closed-select-items :value [{:keys [value label disabled?]}]
                    (<< [:div {:ui/part [sel :item {:value value :label label :disabled? disabled?}]}
                         label]))]]))]

         ;; 2. Searchable Combobox with :input and :clear
         [:div {:ui/part [combo :root]}
          [:button {:data-test "combo-trig" :ui/part [combo :trigger]} "Pick"]
          (ui/when-present [combo :content]
            (<< [:div {:data-test "combo-content" :ui/part [combo :content]}
                 [:input {:data-test "combo-inp" :aria-label "Search" :ui/part [combo :input]}]
                 [:button {:data-test "combo-clear" :ui/part [combo :clear]} "Clear"]
                 [:div {:ui/part [combo :list]}
                  [:div {:data-test "combo-i1" :ui/part [combo :item {:value :i1 :label "Item 1"}]} "Item 1"]
                  [:div {:data-test "combo-i2" :ui/part [combo :item {:value :i2 :label "Item 2"}]} "Item 2"]]]))]])))

(deftest select-closed-typeahead-searchable-combobox-and-clear-focus-test
  (let [refs-atom (atom {})
        {:keys [q unmount!]} (mount-test! (ui-select-regression-harness refs-atom))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           (let [^js trig (q "[data-test='sel-trig']")
                 ^js clear-btn (q "[data-test='sel-clear']")
                 {:keys [sel]} @refs-atom]
             (is (= "combobox" (.getAttribute trig "role"))
                 "non-searchable select trigger has role=combobox")
             (is (false? (ui/open? sel)))
             (.focus trig)
             ;; Closed-trigger End / Home / typeahead via :items selects without opening
             (dispatch-key! trig "End")
             (is (= :delta (ui/value sel)) "closed End selects last enabled item")
             (is (false? (ui/open? sel)))
             (dispatch-key! trig "Home")
             (is (= :alpha (ui/value sel)) "closed Home selects first enabled item")
             (is (false? (ui/open? sel)))
             (dispatch-key! trig "b")
             (is (= :beta (ui/value sel)) "closed typeahead 'b' selects Beta without opening")
             (is (false? (ui/open? sel)))
             (dispatch-key! trig "b")
             (is (= :bravo (ui/value sel)) "repeated closed typeahead 'b' cycles to Bravo")
             (is (false? (ui/open? sel)))

             ;; Clicking :clear moves focus to :trigger (not body)
             (.focus clear-btn)
             (.click clear-btn)
             (is (nil? (ui/value sel)))
             (is (identical? trig (dom/active-element))
                 "clicking :clear moves focus to :trigger, not body")
             (is (not (identical? js/document.body (dom/active-element))))

             ;; Open searchable combobox where :input mounts inside :content
             (.click (q "[data-test='combo-trig']"))
             (wait-ms 60)))

         (fn []
           (let [^js trig (q "[data-test='combo-trig']")
                 ^js inp (q "[data-test='combo-inp']")
                 ^js clear-btn (q "[data-test='combo-clear']")
                 {:keys [combo]} @refs-atom]
             (is (some? inp))
             (is (= "combobox" (.getAttribute inp "role"))
                 "mounted :input has role=combobox")
             (is (some? (.getAttribute inp "aria-activedescendant"))
                 "mounted :input carries aria-activedescendant while open")
             (is (nil? (.getAttribute trig "role"))
                 "when :input is mounted, :trigger omits role=combobox")
             (is (nil? (.getAttribute trig "aria-activedescendant"))
                 "when :input is mounted, :trigger omits aria-activedescendant")

             ;; Clicking :clear inside open searchable combobox moves focus to :input (not body)
             (.focus clear-btn)
             (.click clear-btn)
             (is (= [] (ui/value combo)))
             (is (identical? inp (dom/active-element))
                 "clicking :clear with mounted :input moves focus to :input, not body")
             (is (not (identical? js/document.body (dom/active-element))))
             (ui/close! combo)
             (wait-ms 50)))]))))
