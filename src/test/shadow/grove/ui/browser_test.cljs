(ns shadow.grove.ui.browser-test
  "CLJS browser integration test suite for `shadow.grove.ui` (compiled via shadow-cljs `:test` `:browser-test` build).
   Tests the real browser DOM runtime: Shadow-Grove `IRefInit`/`IRefDidUpdate`/`IRefDestroy` + `rt/slot-observed?`,
   multi-channel DOM attributes, roving focus, pointer drag, touch repeat, Top-Layer stacking, WAAPI presence,
   and all 14 headless primitives."
  (:require
    [cljs.test :as t :refer (deftest is)]
    [shadow.grove :as sg :refer (defc deftx <<)]
    [shadow.grove.ui :as ui]
    [shadow.grove.ui.behavior.area :as area]
    [shadow.grove.ui.behavior.layers :as layers]
    [shadow.grove.ui.behavior.pointer :as pointer]
    [shadow.grove.ui.behavior.repeat :as repeat]
    [shadow.grove.ui.behavior.viewport :as viewport]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.math :as math]
    [shadow.grove.ui.primitives.autocomplete :as autocomplete]
    [shadow.grove.ui.primitives.button :as button]
    [shadow.grove.ui.primitives.checkbox :as checkbox]
    [shadow.grove.ui.primitives.collapsible :as collapsible]
    [shadow.grove.ui.primitives.combobox :as combobox]
    [shadow.grove.ui.primitives.dialog :as dialog]
    [shadow.grove.ui.primitives.field :as field]
    [shadow.grove.ui.primitives.listbox :as listbox]
    [shadow.grove.ui.primitives.number-input :as number-input]
    [shadow.grove.ui.primitives.popover :as popover]
    [shadow.grove.ui.primitives.radio :as radio]
    [shadow.grove.ui.primitives.segmented-control :as segmented]
    [shadow.grove.ui.primitives.select :as select]
    [shadow.grove.ui.primitives.slider :as slider]
    [shadow.grove.ui.primitives.switch :as switch]
    [shadow.grove.ui.primitives.tabs :as tabs]
    [shadow.grove.ui.primitives.toast :as toast]
    [shadow.grove.ui.primitives.toggle :as toggle]
    [shadow.grove.ui.primitives.toolbar :as toolbar]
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

;; ============================================================================
;; 6. Newly Ported Primitives Acceptance & Parity Tests
;; ============================================================================

;; 6.1 Checkbox & Checkbox Group ----------------------------------------------

(deftx toggle-cb! [{:keys [value]}]
  [tx-env _ ctrl]
  (if (get-in tx-env [:cb-test :locked?])
    (do
      (ui/cancel! ctrl)
      tx-env)
    (assoc-in tx-env [:cb-test :checked?] value)))

(deftx set-cb-lock! [locked?]
  [tx-env _ _]
  (assoc-in tx-env [:cb-test :locked?] locked?))

(defc ui-checkbox-harness [refs-atom]
  (ref tri (ui/use checkbox/primitive {:default-checked? :indeterminate :name "agree" :value "yes"}))
  (ref ro (ui/use checkbox/primitive {:default-checked? false :read-only? true}))
  (ref dis (ui/use checkbox/primitive {:default-checked? true :disabled? true}))
  (ref ctrl-cb (ui/use checkbox/primitive))
  (bind {:keys [checked?]} (sg/kv-lookup :cb-test))
  (hook (ui/sync! ctrl-cb {:checked? checked?}))
  (event ::checkbox/checked-change [env ev ctrl]
    (when (identical? ctrl ctrl-cb)
      (sg/run-tx env (toggle-cb! ev) ctrl)))

  (ref grp (ui/use checkbox/group-primitive {:default-value [:b]}))
  (ref parent-cb (ui/use checkbox/primitive {:group grp :parent? true}))
  (ref ch-a (ui/use checkbox/primitive {:group grp :value :a :disabled? true}))
  (ref ch-b (ui/use checkbox/primitive {:group grp :value :b}))
  (ref ch-c (ui/use checkbox/primitive {:group grp :value :c}))

  (bind _ (swap! refs-atom assoc
            :tri tri :ro ro :dis dis :ctrl-cb ctrl-cb
            :grp grp :parent-cb parent-cb :ch-a ch-a :ch-b ch-b :ch-c ch-c))
  (render
    (<< [:div
         ;; Tri-state checkbox + indicator + hidden input
         [:button {:data-test "tri-btn" :ui/part [tri :root]}
          (ui/when-present [tri :indicator]
            (<< [:span {:data-test "tri-ind" :ui/part [tri :indicator]} "*"]))]
         [:input {:data-test "tri-inp" :ui/part [tri :input]}]

         ;; Read-only & disabled
         [:button {:data-test "ro-btn" :ui/part [ro :root]} "RO"]
         [:button {:data-test "dis-btn" :ui/part [dis :root]} "Dis"]

         ;; Cancelable controlled checkbox
         [:button {:data-test "ctrl-btn" :ui/part [ctrl-cb :root]} "Controlled"]

         ;; Checkbox Group with parent + disabled child + enabled children
         [:div {:data-test "cb-group" :ui/part [grp :group]}
          [:button {:data-test "parent-cb" :ui/part [parent-cb :root]} "All"]
          [:button {:data-test "ch-a" :ui/part [ch-a :root]} "A (disabled)"]
          [:button {:data-test "ch-b" :ui/part [ch-b :root]} "B"]
          [:button {:data-test "ch-c" :ui/part [ch-c :root]} "C"]]])))

(deftest checkbox-tristate-cancel-and-group-test
  (let [refs-atom (atom {})
        {:keys [rt-ref q unmount!]} (mount-test! {:cb-test {:checked? false :locked? false}}
                                      (ui-checkbox-harness refs-atom))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           (wait-ms 30))

         (fn []
           (let [^js tri (q "[data-test='tri-btn']")
                 ^js tri-ind (q "[data-test='tri-ind']")
                 ^js tri-inp (q "[data-test='tri-inp']")
                 ^js ro (q "[data-test='ro-btn']")
                 ^js dis (q "[data-test='dis-btn']")
                 ^js parent-cb (q "[data-test='parent-cb']")
                 ^js ch-a (q "[data-test='ch-a']")
                 ^js ch-b (q "[data-test='ch-b']")
                 ^js ch-c (q "[data-test='ch-c']")]
             ;; 1. Tri-state initial :indeterminate
             (is (= "checkbox" (.getAttribute tri "role")))
             (is (= "mixed" (.getAttribute tri "aria-checked")))
             (is (.hasAttribute tri "data-indeterminate"))
             (is (some? tri-ind) ":indicator present when indeterminate")
             (is (false? (.-checked tri-inp)))
             (is (true? (.-indeterminate tri-inp)))

             ;; Clicking from :indeterminate -> true
             (.click tri)
             (is (= "true" (.getAttribute tri "aria-checked")))
             (is (.hasAttribute tri "data-checked"))
             (is (true? (.-checked tri-inp)))
             (is (false? (.-indeterminate tri-inp)))

             ;; Clicking from true -> false (unmounts indicator)
             (.click tri)
             (is (= "false" (.getAttribute tri "aria-checked")))
             (is (.hasAttribute tri "data-unchecked"))
             (is (false? (.-checked tri-inp)))

             ;; 2. Read-only and disabled block interactions
             (is (= "true" (.getAttribute ro "aria-readonly")))
             (.click ro)
             (is (= "false" (.getAttribute ro "aria-checked")))
             (is (true? (.-disabled dis)))
             (.click dis)
             (is (= "true" (.getAttribute dis "aria-checked")))

             ;; 3. Cancelable controlled checkbox (step 1: click -> wait for deftx render)
             (.click (q "[data-test='ctrl-btn']"))))

         (fn []
           (is (= "true" (.getAttribute (q "[data-test='ctrl-btn']") "aria-checked")))
           (sg/run-tx! rt-ref (set-cb-lock! true))
           (wait-ms 25))

         (fn []
           (let [^js parent-cb (q "[data-test='parent-cb']")
                 ^js ch-a (q "[data-test='ch-a']")
                 ^js ch-b (q "[data-test='ch-b']")
                 ^js ch-c (q "[data-test='ch-c']")]
             ;; Lock enabled -> next click must be vetoed
             (.click (q "[data-test='ctrl-btn']"))
             (wait-ms 25)))

         (fn []
           (let [^js parent-cb (q "[data-test='parent-cb']")
                 ^js ch-a (q "[data-test='ch-a']")
                 ^js ch-b (q "[data-test='ch-b']")
                 ^js ch-c (q "[data-test='ch-c']")]
             (is (= "true" (.getAttribute (q "[data-test='ctrl-btn']") "aria-checked"))
                 "cancelable deftx vetoed checkbox toggle")

             ;; 4. Group parent/child sync + aria-controls + disabled child preservation
             (is (= "mixed" (.getAttribute parent-cb "aria-checked"))
                 "parent is mixed when :b of (:a :b :c) is checked")
             (is (= (str (.getAttribute ch-a "id") " "
                         (.getAttribute ch-b "id") " "
                         (.getAttribute ch-c "id"))
                    (.getAttribute parent-cb "aria-controls"))
                 "parent aria-controls references all child checkbox IDs")
             ;; Clicking parent checks all enabled children (:b and :c) while leaving disabled :a unchecked
             (.click parent-cb)
             (is (= [:b :c] (ui/value (:grp @refs-atom))))
             (is (= "false" (.getAttribute ch-a "aria-checked")))
             (is (= "true" (.getAttribute ch-b "aria-checked")))
             (is (= "true" (.getAttribute ch-c "aria-checked")))
             ;; Parent is still mixed because disabled :a is unchecked,
             ;; and clicking parent when allEnabledChecked is true unchecks all enabled!
             (is (= "mixed" (.getAttribute parent-cb "aria-checked")))
             (.click parent-cb)
             (is (= [] (ui/value (:grp @refs-atom))))
             (is (= "false" (.getAttribute parent-cb "aria-checked")))
             (is (= "false" (.getAttribute ch-b "aria-checked")))
             (is (= "false" (.getAttribute ch-c "aria-checked")))
             (wait-ms 60)))

         (fn []
           (is (nil? (q "[data-test='tri-ind']")) "indicator unmounted cleanly after uncheck"))]))))

;; 6.2 Toggle & Toggle Group --------------------------------------------------

(defc ui-toggle-harness [veto-ref log-ref refs-atom]
  (ref standalone (ui/use toggle/primitive {:default-pressed? false}))
  (ref dis-foc (ui/use toggle/primitive {:disabled? true :focusable-when-disabled? true}))
  (event ::toggle/pressed-change [_ {:keys [value]} ctrl]
    (when (identical? ctrl standalone)
      (swap! log-ref conj value)
      (when @veto-ref
        (ui/cancel! ctrl))))

  (ref single-grp (ui/use toggle/group-primitive {:default-value [:left] :multiple? false :deselectable? false}))
  (ref t-left (ui/use toggle/primitive {:group single-grp :value :left}))
  (ref t-center (ui/use toggle/primitive {:group single-grp :value :center}))
  (ref t-right (ui/use toggle/primitive {:group single-grp :value :right}))

  (ref multi-grp (ui/use toggle/group-primitive {:default-value [] :multiple? true :orientation :vertical}))
  (ref m-bold (ui/use toggle/primitive {:group multi-grp :value :bold}))
  (ref m-italic (ui/use toggle/primitive {:group multi-grp :value :italic}))

  (bind _ (swap! refs-atom assoc
            :standalone standalone :single-grp single-grp :multi-grp multi-grp
            :t-left t-left :t-center t-center :t-right t-right))
  (render
    (<< [:div
         [:button {:data-test "tog-one" :ui/part [standalone :root]} "Pin"]
         [:button {:data-test "tog-dis" :ui/part [dis-foc :root]} "DisFoc"]

         [:div {:data-test "tog-sgrp" :ui/part [single-grp :group]}
          [:button {:data-test "tog-left" :ui/part [t-left :root]} "Left"]
          [:button {:data-test "tog-center" :ui/part [t-center :root]} "Center"]
          [:button {:data-test "tog-right" :ui/part [t-right :root]} "Right"]]

         [:div {:data-test "tog-mgrp" :ui/part [multi-grp :group]}
          [:button {:data-test "tog-bold" :ui/part [m-bold :root]} "Bold"]
          [:button {:data-test "tog-italic" :ui/part [m-italic :root]} "Italic"]]])))

(deftest toggle-and-toggle-group-browser-test
  (let [veto-ref (atom false)
        log-ref (atom [])
        refs-atom (atom {})
        {:keys [q unmount!]} (mount-test! (ui-toggle-harness veto-ref log-ref refs-atom))]
    ;; Immediately on mount (before microtask roving-check), ONLY ONE toggle per group holds tabindex="0"
    (is (= "0" (.getAttribute (q "[data-test='tog-left']") "tabindex"))
        "preferred :left toggle claims tabindex=0 immediately on mount")
    (is (= "-1" (.getAttribute (q "[data-test='tog-center']") "tabindex")))
    (is (= "-1" (.getAttribute (q "[data-test='tog-right']") "tabindex")))
    (is (= "0" (.getAttribute (q "[data-test='tog-bold']") "tabindex"))
        "first enabled toggle claims tabindex=0 immediately when group value is empty")
    (is (= "-1" (.getAttribute (q "[data-test='tog-italic']") "tabindex")))
    (t/async done
      (run-steps! done unmount!
        [(fn []
           (wait-ms 30))

         (fn []
           (let [^js one (q "[data-test='tog-one']")
                 ^js dis (q "[data-test='tog-dis']")
                 ^js sgrp (q "[data-test='tog-sgrp']")
                 ^js left (q "[data-test='tog-left']")
                 ^js center (q "[data-test='tog-center']")
                 ^js right (q "[data-test='tog-right']")
                 ^js mgrp (q "[data-test='tog-mgrp']")
                 ^js bold (q "[data-test='tog-bold']")
                 ^js italic (q "[data-test='tog-italic']")]
             ;; 1. Standalone toggle & cancelable press
             (is (= "false" (.getAttribute one "aria-pressed")))
             (.click one)
             (is (= "true" (.getAttribute one "aria-pressed")))
             (is (.hasAttribute one "data-pressed"))
             (reset! veto-ref true)
             (.click one)
             (is (= "true" (.getAttribute one "aria-pressed")) "ui/cancel! vetoed unpress")

             ;; 2. :focusable-when-disabled? keeps tabindex="0" & aria-disabled="true" without disabled attr
             (is (= "true" (.getAttribute dis "aria-disabled")))
             (is (not (.hasAttribute dis "disabled")))
             (is (= "0" (.getAttribute dis "tabindex")))
             (.click dis)
             (is (= "false" (.getAttribute dis "aria-pressed")))

             ;; 3. Single toggle group (:deselectable? false) + roving tabindex
             (is (= "group" (.getAttribute sgrp "role")))
             (is (= "horizontal" (.getAttribute sgrp "data-orientation")))
             (is (= "0" (.getAttribute left "tabindex")))
             (is (= "-1" (.getAttribute center "tabindex")))
             (.click left)
             (is (= [:left] (ui/value (:single-grp @refs-atom))) ":deselectable? false prevents deselect")
             (.focus left)
             (dispatch-key! left "ArrowRight")
             (is (identical? center (dom/active-element)) "ArrowRight moves focus to Center")
             (is (= [:left] (ui/value (:single-grp @refs-atom))) "ArrowRight does not auto-press toggle")
             (.click center)
             (is (= [:center] (ui/value (:single-grp @refs-atom))))
             (is (= "false" (.getAttribute left "aria-pressed")))
             (is (= "true" (.getAttribute center "aria-pressed")))
             (dispatch-key! center "ArrowRight")
             (is (identical? right (dom/active-element)))

             ;; 4. Multi-select vertical toggle group
             (is (= "vertical" (.getAttribute mgrp "data-orientation")))
             (.click italic)
             (.click bold)
             (is (= [:bold :italic] (ui/value (:multi-grp @refs-atom)))
                 "multi-select toggle group preserves document order")
             (.focus bold)
             (dispatch-key! bold "ArrowDown")
             (is (identical? italic (dom/active-element)))))]))))

;; 6.3 Radio Group ------------------------------------------------------------

(defc ui-radio-harness [refs-atom]
  (ref rad (ui/use radio/primitive {:default-value :m :name "size"}))
  (ref ro-rad (ui/use radio/primitive {:default-value :one :read-only? true :loop? false}))
  (ref dis-first (ui/use radio/primitive {:default-value :b :loop? false}))
  (bind _ (swap! refs-atom assoc :rad rad :ro-rad ro-rad :dis-first dis-first))
  (render
    (<< [:div
         [:div {:data-test "rad-grp" :ui/part [rad :group]}
          [:button {:data-test "rad-s" :ui/part [rad :item {:value :s}]}
           (ui/when-present [rad :indicator {:value :s}]
             (<< [:span {:data-test "ind-s" :ui/part [rad :indicator {:value :s}]} "*"]))
           "Small"]
          [:input {:data-test "inp-s" :ui/part [rad :input {:value :s}]}]
          [:button {:data-test "rad-m" :ui/part [rad :item {:value :m}]}
           (ui/when-present [rad :indicator {:value :m}]
             (<< [:span {:data-test "ind-m" :ui/part [rad :indicator {:value :m}]} "*"]))
           "Medium"]
          [:input {:data-test "inp-m" :ui/part [rad :input {:value :m}]}]
          [:button {:data-test "rad-l" :ui/part [rad :item {:value :l :disabled? true}]} "Large"]
          [:button {:data-test "rad-xl" :ui/part [rad :item {:value :xl}]} "XL"]]

         [:div {:data-test "ro-rad-grp" :ui/part [ro-rad :group]}
          [:button {:data-test "ro-one" :ui/part [ro-rad :item {:value :one}]} "One"]
          [:button {:data-test "ro-two" :ui/part [ro-rad :item {:value :two}]} "Two"]]

         ;; First item disabled, second enabled -> tests per-item disabled lookup on set-value!
         [:div {:data-test "df-grp" :ui/part [dis-first :group]}
          [:button {:data-test "df-a" :ui/part [dis-first :item {:value :a :disabled? true}]} "A"]
          [:button {:data-test "df-b" :ui/part [dis-first :item {:value :b}]} "B"]
          [:button {:data-test "df-c" :ui/part [dis-first :item {:value :c}]} "C"]]])))

(deftest radio-group-navigation-indicator-and-disabled-test
  (let [refs-atom (atom {})
        {:keys [q unmount!]} (mount-test! (ui-radio-harness refs-atom))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           (wait-ms 30))

         (fn []
           (let [^js grp (q "[data-test='rad-grp']")
                 ^js s (q "[data-test='rad-s']")
                 ^js m (q "[data-test='rad-m']")
                 ^js xl (q "[data-test='rad-xl']")
                 ^js inp-m (q "[data-test='inp-m']")
                 ^js ro-one (q "[data-test='ro-one']")
                 ^js ro-two (q "[data-test='ro-two']")]
             (is (= "radiogroup" (.getAttribute grp "role")))
             (is (= "vertical" (.getAttribute grp "aria-orientation")))
             (is (= "radio" (.getAttribute m "role")))
             (is (= "true" (.getAttribute m "aria-checked")))
             (is (= "0" (.getAttribute m "tabindex")))
             (is (= "-1" (.getAttribute s "tabindex")))
             (is (some? (q "[data-test='ind-m']")))
             (is (nil? (q "[data-test='ind-s']")))
             (is (true? (.-checked inp-m)))

             ;; ArrowDown from :m skips disabled :l and selects + focuses :xl
             (.focus m)
             (dispatch-key! m "ArrowDown")
             (is (identical? xl (dom/active-element)))
             (is (= :xl (ui/value (:rad @refs-atom))))
             ;; ArrowRight wraps from :xl back to :s
             (dispatch-key! xl "ArrowRight")
             (is (identical? s (dom/active-element)))
             (is (= :s (ui/value (:rad @refs-atom))))
             (is (some? (q "[data-test='ind-s']")))
             (is (true? (.-checked (q "[data-test='inp-s']"))))

             ;; Read-only radio moves focus on ArrowDown without changing :value
             (.focus ro-one)
             (dispatch-key! ro-one "ArrowDown")
             (is (identical? ro-two (dom/active-element)))
             (is (= :one (ui/value (:ro-rad @refs-atom))))

             ;; Disabled item :a must NOT block selecting enabled item :c,
             ;; and imperative ui/set-value! to disabled item :a (or :l in rad) must be rejected!
             (ui/set-value! (:dis-first @refs-atom) :c)
             (is (= :c (ui/value (:dis-first @refs-atom)))
                 "selecting enabled :c when first item :a is disabled succeeds")
             (is (false? (boolean (ui/set-value! (:dis-first @refs-atom) :a)))
                 "imperative set-value! to disabled item :a must be rejected")
             (is (= :c (ui/value (:dis-first @refs-atom))))
             ;; Also verify when first item :s is enabled and :l is disabled, set-value! :l is rejected!
             (is (false? (boolean (ui/set-value! (:rad @refs-atom) :l)))
                 "imperative set-value! to disabled item :l when first item :s is enabled must be rejected")
             (is (= :s (ui/value (:rad @refs-atom))))

             ;; Home and End must NOT change radio selection or focus
             (.focus s)
             (dispatch-key! s "End")
             (is (identical? s (dom/active-element)) "End does not move focus in radio group")
             (is (= :s (ui/value (:rad @refs-atom))) "End does not change selection in radio group")
             (dispatch-key! s "ArrowDown")
             (is (= :m (ui/value (:rad @refs-atom))))
             (dispatch-key! m "Home")
             (is (identical? m (dom/active-element)) "Home does not move focus in radio group")
             (is (= :m (ui/value (:rad @refs-atom))) "Home does not change selection in radio group")))]))))

(defc ui-radio-unselected-noloop-harness [ctrl-ref]
  (ref rad (ui/use radio/primitive {:loop? false}))
  (bind _ (reset! ctrl-ref rad))
  (render
    (<< [:div {:data-test "nl-grp" :ui/part [rad :group]}
         [:button {:data-test "nl-a" :ui/part [rad :item {:value :a}]} "A"]
         [:button {:data-test "nl-b" :ui/part [rad :item {:value :b}]} "B"]])))

(deftest radio-noloop-unselected-top-boundary-test
  (let [ctrl-ref (atom nil)
        {:keys [q unmount!]} (mount-test! (ui-radio-unselected-noloop-harness ctrl-ref))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           (wait-ms 30))

         (fn []
           (let [^js a (q "[data-test='nl-a']")]
             (is (nil? (ui/value @ctrl-ref)))
             (.focus a)
             ;; Pressing ArrowUp at top boundary with :loop? false clamps on :a and does NOT select :a
             (dispatch-key! a "ArrowUp")
             (is (identical? a (dom/active-element)))
             (is (nil? (ui/value @ctrl-ref))
                 "ArrowUp at top boundary with :loop? false and :value nil must not select :a")))]))))

;; 6.4 Listbox ----------------------------------------------------------------

(def lb-items
  [{:value :alpha :label "Alpha"}
   {:value :beta :label "Beta"}
   {:value :bravo :label "Bravo" :disabled? true}
   {:value :cafe :label "Café"}
   {:value :delta :label "Delta"}])

(defc ui-listbox-harness [stats-ref refs-atom]
  (ref vlist (ui/use listbox/primitive {:deselectable? true}))
  (ref rlist (ui/use listbox/primitive {:virtual-focus? false :orientation :horizontal :default-value :beta}))
  (ref mlist (ui/use listbox/primitive {:multiple? true :activation :manual}))
  (bind _ (swap! refs-atom assoc :vlist vlist :rlist rlist :mlist mlist))
  (render
    (swap! stats-ref update :renders (fnil inc 0))
    (<< [:div
         ;; 1. Virtual-focus single deselectable listbox
         [:div {:data-test "vlb-root" :ui/part [vlist :root]}
          (sg/each lb-items :value [{:keys [value label disabled?]}]
            (<< [:div {:data-test (str "vlb-" (name value))
                       :ui/part [vlist :item {:value value :label label :disabled? disabled?}]}
                 label
                 (ui/when-present [vlist :item-indicator {:value value}]
                   (<< [:span {:data-test (str "vlb-ind-" (name value))
                               :ui/part [vlist :item-indicator {:value value}]} "*"]))]))
          [:a {:data-test "vlb-link" :href "#go" :ui/part [vlist :item {:value :link :label "Go Link"}]} "Go Link"]]

         ;; 2. Roving-focus horizontal listbox
         [:div {:data-test "rlb-root" :ui/part [rlist :root]}
          [:div {:data-test "rlb-a" :ui/part [rlist :item {:value :alpha :label "Alpha"}]} "Alpha"]
          [:div {:data-test "rlb-b" :ui/part [rlist :item {:value :beta :label "Beta"}]} "Beta"]
          [:div {:data-test "rlb-c" :ui/part [rlist :item {:value :cafe :label "Café"}]} "Café"]]

         ;; 3. Multi-select listbox
         [:div {:data-test "mlb-root" :ui/part [mlist :root]}
          [:div {:data-test "mlb-1" :ui/part [mlist :item {:value :k1 :label "One"}]} "One"]
          [:div {:data-test "mlb-2" :ui/part [mlist :item {:value :k2 :label "Two"}]} "Two"]
          [:div {:data-test "mlb-3" :ui/part [mlist :item {:value :k3 :label "Three"}]} "Three"]]])))

(deftest listbox-virtual-roving-and-multiselect-test
  (let [stats-ref (atom {:renders 0})
        refs-atom (atom {})
        {:keys [q unmount!]} (mount-test! (ui-listbox-harness stats-ref refs-atom))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           (wait-ms 30))

         (fn []
           (let [^js vroot (q "[data-test='vlb-root']")
                 ^js rroot (q "[data-test='rlb-root']")
                 ^js rlb-b (q "[data-test='rlb-b']")
                 ^js rlb-c (q "[data-test='rlb-c']")
                 ^js mroot (q "[data-test='mlb-root']")
                 ^js vlink (q "[data-test='vlb-link']")
                 link-clicked (atom false)
                 renders-before (:renders @stats-ref)
                 store-renders-before (store/store-renders (:store (:vlist @refs-atom)))]
             ;; 1. Virtual focus: focus root -> aria-activedescendant + 0 re-renders on Arrow/Typeahead
             (is (= "listbox" (.getAttribute vroot "role")))
             (is (= "0" (.getAttribute vroot "tabindex")))
             (dispatch-focus-event! vroot "focusin" nil)
             (is (= (.getAttribute (q "[data-test='vlb-alpha']") "id")
                    (.getAttribute vroot "aria-activedescendant")))
             (dispatch-key! vroot "ArrowDown")
             (dispatch-key! vroot "ArrowDown") ;; skips disabled :bravo -> :cafe
             (is (= (.getAttribute (q "[data-test='vlb-cafe']") "id")
                    (.getAttribute vroot "aria-activedescendant")))
             (is (.hasAttribute (q "[data-test='vlb-cafe']") "data-highlighted"))
             (is (= renders-before (:renders @stats-ref))
                 "navigating virtual listbox caused 0 component re-renders")
             (is (= store-renders-before (store/store-renders (:store (:vlist @refs-atom))))
                 ":highlighted is :live-only (0 store render bumps)")

             ;; Enter selects :cafe, clicking again deselects (:deselectable? true)
             (dispatch-key! vroot "Enter")
             (is (= :cafe (ui/value (:vlist @refs-atom))))
             (is (some? (q "[data-test='vlb-ind-cafe']")))
             (.click (q "[data-test='vlb-cafe']"))
             (is (nil? (ui/value (:vlist @refs-atom))))

             ;; Diacritic-folded typeahead ("c" matches "Café")
             (dispatch-key! vroot "c")
             (is (= :cafe (:highlighted @(:vlist @refs-atom))))

             ;; End focuses last item (a[href]), Enter activates its .click()
             (dom/on vlink "click" (fn [^js e] (.preventDefault e) (reset! link-clicked true)) nil)
             (dispatch-key! vroot "End")
             (dispatch-key! vroot "Enter")
             (is (true? @link-clicked) "Enter on a[href] option activates link click")

             ;; 2. Roving focus (:virtual-focus? false)
             (is (= "-1" (.getAttribute rroot "tabindex")))
             (is (= "0" (.getAttribute rlb-b "tabindex")))
             (.focus rlb-b)
             (dispatch-key! rlb-b "ArrowRight")
             (is (identical? rlb-c (dom/active-element)))
             (is (= "0" (.getAttribute rlb-c "tabindex")))

             ;; 3. Multi-select: Shift+ArrowDown range & Ctrl+A toggle all
             (is (= "true" (.getAttribute mroot "aria-multiselectable")))
             (.click (q "[data-test='mlb-1']"))
             (is (= [:k1] (ui/value (:mlist @refs-atom))))
             (dispatch-focus-event! mroot "focusin" nil)
             (dispatch-key! mroot "ArrowDown" {:shift? true})
             (is (= [:k1 :k2] (ui/value (:mlist @refs-atom))))
             (.dispatchEvent mroot
               (js/KeyboardEvent. "keydown" #js {:key "a" :ctrlKey true :bubbles true :cancelable true}))
             (is (= [:k1 :k2 :k3] (ui/value (:mlist @refs-atom))))
             (.dispatchEvent mroot
               (js/KeyboardEvent. "keydown" #js {:key "a" :ctrlKey true :bubbles true :cancelable true}))
             (is (= [] (ui/value (:mlist @refs-atom))))))]))))

(defc ui-listbox-regression-harness [state-ref refs-atom]
  (ref alldis (ui/use listbox/primitive {:multiple? true}))
  (ref ctrl-lb (ui/use listbox/primitive {:multiple? true :activation :manual}))
  (bind {:keys [val]} (sg/watch state-ref))
  (hook (ui/sync! ctrl-lb {:value val}))
  (event ::listbox/value-change [_ {:keys [value]} ctrl]
    (when (identical? ctrl ctrl-lb)
      (swap! state-ref assoc :val value)))
  (bind _ (swap! refs-atom assoc :alldis alldis :ctrl-lb ctrl-lb))
  (render
    (<< [:div
         [:div {:data-test "ad-root" :ui/part [alldis :root]}
          [:div {:data-test "ad-1" :ui/part [alldis :item {:value :d1 :label "D1" :disabled? true}]} "D1"]
          [:div {:data-test "ad-2" :ui/part [alldis :item {:value :d2 :label "D2" :disabled? true}]} "D2"]]

         [:div {:data-test "clb-root" :ui/part [ctrl-lb :root]}
          [:div {:data-test "clb-a" :ui/part [ctrl-lb :item {:value :a :label "A"}]} "A"]
          [:div {:data-test "clb-b" :ui/part [ctrl-lb :item {:value :b :label "B"}]} "B"]
          [:div {:data-test "clb-c" :ui/part [ctrl-lb :item {:value :c :label "C"}]} "C"]]])))

(deftest listbox-disabled-ctrl-a-and-controlled-anchor-reset-test
  (let [state-ref (atom {:val []})
        refs-atom (atom {})
        {:keys [q unmount!]} (mount-test! (ui-listbox-regression-harness state-ref refs-atom))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           (wait-ms 30))

         (fn []
           (let [^js ad-root (q "[data-test='ad-root']")]
             ;; 1. Ctrl+A when all items are disabled selects nothing ([])
             (dispatch-focus-event! ad-root "focusin" nil)
             (.dispatchEvent ad-root
               (js/KeyboardEvent. "keydown" #js {:key "a" :ctrlKey true :bubbles true :cancelable true}))
             (is (= [] (ui/value (:alldis @refs-atom)))
                 "Ctrl+A on all-disabled multiselect listbox must select []")

             ;; 2. Click :c (sets Shift anchor to :c), then reset externally to []
             (.click (q "[data-test='clb-c']"))
             (wait-ms 30)))

         (fn []
           (is (= [:c] (:val @state-ref)))
           (swap! state-ref assoc :val [])
           (wait-ms 30))

         (fn []
           (is (= [] (ui/value (:ctrl-lb @refs-atom))))
           ;; Shift+Click :a after external reset to [] must select only [:a], not [:c :a :b]
           (.dispatchEvent (q "[data-test='clb-a']")
             (js/MouseEvent. "click" #js {:bubbles true :cancelable true :shiftKey true}))
           (wait-ms 30))

         (fn []
           (is (= [:a] (:val @state-ref))
               "Shift+Click after controlled reset to [] uses no stale anchor"))]))))

;; 6.5 Combobox (Popup + Inline inside Dialog) ------------------------------

(defc ui-combobox-popup-harness [stats-ref log-ref refs-atom]
  (ref cb (ui/use combobox/primitive {:filter :contains :auto-highlight? :always}))
  (event ::combobox/create [_ {:keys [query]} _]
    (swap! log-ref conj [:create query]))
  (event ::combobox/value-change [_ {:keys [value]} _]
    (swap! log-ref conj [:value value]))
  (bind _ (swap! refs-atom assoc :cb cb))
  (render
    (swap! stats-ref update :renders (fnil inc 0))
    (<< [:div {:ui/part [cb :root]}
         [:input {:data-test "cb-inp" :aria-label "Fruit" :ui/part [cb :input]}]
         [:button {:data-test "cb-trig" :ui/part [cb :trigger]} "v"]
         (ui/when-present [cb :clear]
           (<< [:button {:data-test "cb-clear" :ui/part [cb :clear]} "x"]))
         (ui/when-present [cb :content]
           (<< [:div {:data-test "cb-content" :ui/part [cb :content]}
                [:div {:data-test "cb-list" :ui/part [cb :list]}
                 [:div {:data-test "cb-apple" :ui/part [cb :item {:value :apple :label "Apple"}]} "Apple"]
                 [:div {:data-test "cb-apricot" :ui/part [cb :item {:value :apricot :label "Apricot"}]} "Apricot"]
                 [:div {:data-test "cb-banana" :ui/part [cb :item {:value :banana :label "Banana"}]} "Banana"]
                 (ui/when-present [cb :create]
                   (<< [:div {:data-test "cb-create" :ui/part [cb :create]} "Create"]))
                 (ui/when-present [cb :empty]
                   (<< [:div {:data-test "cb-empty" :ui/part [cb :empty]} "Empty"]))]]))])))

(defc ui-inline-combobox-in-dialog-harness [state-ref log-ref refs-atom]
  (ref dlg (ui/use dialog/primitive {:initial-focus "[data-test='in-inp']"}))
  (ref inline-cb (ui/use combobox/primitive {:inline? true :filter :none :auto-highlight? :always}))
  (bind {:keys [query items]} (sg/watch state-ref))
  (hook (ui/sync! inline-cb {:open? true :query query}))
  (event ::combobox/query-change [_ {:keys [value]} _]
    (swap! state-ref assoc :query value))
  (event ::combobox/value-change [_ {:keys [value]} _]
    (swap! log-ref conj [:inline-select value]))
  (bind _ (swap! refs-atom assoc :dlg dlg :inline-cb inline-cb))
  (render
    (<< [:div
         [:button {:data-test "open-dlg" :ui/part [dlg :trigger]} "Open"]
         (ui/when-present [dlg :content]
           (<< [:div {:data-test "dlg-content" :ui/part [dlg :content]}
                [:h2 {:ui/part [dlg :title]} "Add Item"]
                [:div {:data-test "in-root" :ui/part [inline-cb :root]}
                 [:div
                  [:input {:data-test "in-inp" :aria-label "Search" :ui/part [inline-cb :input]}]
                  [:button {:data-test "in-add"} "+"]]
                 [:div {:data-test "in-list" :ui/part [inline-cb :list]}
                  (sg/each items :value [{:keys [value label]}]
                    (<< [:div {:data-test (str "in-item-" (name value))
                               :ui/part [inline-cb :item {:value value :label label}]}
                         label]))]]]))])))

(deftest combobox-popup-and-inline-dialog-test
  (let [stats-ref (atom {:renders 0})
        log-ref (atom [])
        refs-atom (atom {})
        {:keys [q unmount!]} (mount-test! (ui-combobox-popup-harness stats-ref log-ref refs-atom))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           (let [^js inp (q "[data-test='cb-inp']")]
             (is (= "combobox" (.getAttribute inp "role")))
             (is (= "false" (.getAttribute inp "aria-expanded")))
             (is (nil? (q "[data-test='cb-content']")))
             ;; Typing "Ap" opens popup and filters out Banana
             (.focus inp)
             (set! (.-value inp) "Ap")
             (.dispatchEvent inp (js/Event. "input" #js {:bubbles true}))
             (wait-ms 60)))

         (fn []
           (let [^js inp (q "[data-test='cb-inp']")
                 ^js banana (q "[data-test='cb-banana']")
                 ^js create-el (q "[data-test='cb-create']")
                 renders-before (:renders @stats-ref)
                 store-renders-before (store/store-renders (:store (:cb @refs-atom)))]
             (is (true? (ui/open? (:cb @refs-atom))))
             (is (= "true" (.getAttribute inp "aria-expanded")))
             (is (identical? inp (dom/active-element))
                 "opening combobox must keep focus on :input, not steal to :content")
             (is (.hasAttribute banana "hidden") "Banana hidden when query='Ap'")
             (is (some? create-el) ":create option shown when no exact match")
             (is (= :apple (:highlighted @(:cb @refs-atom))) ":auto-highlight? highlighted first match")

             ;; ArrowDown cycles Apple -> Apricot -> Create with 0 component/store re-renders
             (dispatch-key! inp "ArrowDown")
             (is (= :apricot (:highlighted @(:cb @refs-atom))))
             (is (= renders-before (:renders @stats-ref)))
             (is (= store-renders-before (store/store-renders (:store (:cb @refs-atom)))))
             (dispatch-key! inp "ArrowDown")
             (is (= combobox/create-key (:highlighted @(:cb @refs-atom))))
             (dispatch-key! inp "Enter")
             (is (some #(= [:create "Ap"] %) @log-ref) "Enter on :create fires ::combobox/create")
             (wait-ms 60)))

         (fn []
           ;; Reopen, arrow down to Apricot, Enter selects and fills input label + closes
           (.click (q "[data-test='cb-trig']"))
           (wait-ms 50))

         (fn []
           (let [^js inp (q "[data-test='cb-inp']")]
             (dispatch-key! inp "ArrowDown")
             (dispatch-key! inp "Enter")
             (wait-ms 60)))

         (fn []
           (let [^js inp (q "[data-test='cb-inp']")
                 ^js clr (q "[data-test='cb-clear']")]
             (is (= :apricot (ui/value (:cb @refs-atom))))
             (is (= "Apricot" (.-value inp)))
             (is (false? (ui/open? (:cb @refs-atom))))
             ;; Clicking :clear resets value/query and focuses :input
             (is (some? clr))
             (.click clr)
             (is (nil? (ui/value (:cb @refs-atom))))
             (is (= "" (.-value inp)))
             (is (identical? inp (dom/active-element)))

             ;; Open via trigger and close via Escape (restores focus to input)
             (.click (q "[data-test='cb-trig']"))
             (wait-ms 50)))

         (fn []
           (let [^js inp (q "[data-test='cb-inp']")]
             (is (true? (ui/open? (:cb @refs-atom))))
             (dispatch-key! inp "Escape")
             (wait-ms 50)))

         (fn []
           (let [^js inp (q "[data-test='cb-inp']")]
             (is (false? (ui/open? (:cb @refs-atom))))
             (is (identical? inp (dom/active-element)) "Escape restores focus to :input")))]))))

(deftest combobox-inline-dialog-test
  ;; Inline combobox embedded inside Dialog
  (let [state-ref (atom {:query ""
                         :items [{:value :milk :label "Milk"}
                                 {:value :eggs :label "Eggs"}
                                 {:value :bread :label "Bread"}]})
        log-ref (atom [])
        refs-atom (atom {})
        {:keys [q unmount!]} (mount-test! (ui-inline-combobox-in-dialog-harness state-ref log-ref refs-atom))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           (.click (q "[data-test='open-dlg']"))
           (wait-ms 60))

         (fn []
           (let [^js inp (q "[data-test='in-inp']")
                 ^js list-el (q "[data-test='in-list']")
                 ^js add-btn (q "[data-test='in-add']")]
             (is (some? inp))
             (is (not (.hasAttribute list-el "popover")) "inline combobox does not use popover")
             (is (= :milk (:highlighted @(:inline-cb @refs-atom))))
             ;; Focusout to sibling '+' button must NOT close inline combobox
             (.focus add-btn)
             (is (true? (ui/open? (:inline-cb @refs-atom))))
             (.focus inp)
             ;; Simulate external server/kv filtering (:filter :none) changing items
             (swap! state-ref assoc :items [{:value :bread :label "Bread"}])
             (wait-ms 40)))

         (fn []
           (let [^js inp (q "[data-test='in-inp']")]
             (is (= :bread (:highlighted @(:inline-cb @refs-atom)))
                 "microtask re-settles :highlighted onto new filtered item under :filter :none")
             (dispatch-key! inp "Enter")
             (is (= [[:inline-select :bread]] @log-ref))
             (is (true? (ui/open? (:dlg @refs-atom))) "selecting inline item does not prematurely close dialog")
             ;; Escape on inline combobox bubbles to close parent Dialog!
             (dispatch-key! inp "Escape")
             (wait-ms 60)))

         (fn []
           (is (false? (ui/open? (:dlg @refs-atom)))
               "Escape in :inline? true combobox bubbles and closes enclosing Dialog"))]))))

(def combo-regression-items
  [{:value :apple :label "Apple"}
   {:value :banana :label "Banana"}])

(defc ui-combobox-regression-harness [state-ref refs-atom]
  (ref cb-form (ui/use combobox/primitive {:auto-highlight? false :allow-custom-value? true}))
  (ref cb-inline (ui/use combobox/primitive {:inline? true}))
  (ref cb-ctrl (ui/use combobox/primitive {:items combo-regression-items}))
  (bind {:keys [inline-open? ctrl-val submitted?]} (sg/watch state-ref))
  (hook (ui/sync! cb-inline {:open? inline-open?}))
  (hook (ui/sync! cb-ctrl {:value ctrl-val :items combo-regression-items}))
  (event ::combobox/value-change [_ {:keys [value]} ctrl]
    (when (identical? ctrl cb-ctrl)
      (swap! state-ref assoc :ctrl-val value)))
  (bind _ (swap! refs-atom assoc :cb-form cb-form :cb-inline cb-inline :cb-ctrl cb-ctrl))
  (render
    (<< [:div
         ;; 1. Form-wrapped combobox with :highlighted nil on Enter
         [:form {:data-test "cb-form"
                 :on-submit (fn [^js e]
                              (.preventDefault e)
                              (swap! state-ref assoc :submitted? true))}
          [:div {:ui/part [cb-form :root]}
           [:input {:data-test "cbf-inp" :aria-label "Form Combo" :ui/part [cb-form :input]}]
           (ui/when-present [cb-form :content]
             (<< [:div {:ui/part [cb-form :content]}
                  [:div {:ui/part [cb-form :list]}
                   [:div {:ui/part [cb-form :item {:value :apple :label "Apple"}]} "Apple"]
                   [:div {:ui/part [cb-form :item {:value :banana :label "Banana"}]} "Banana"]]]))]]

         ;; 2. Inline combobox toggling :open? false -> true
         [:div {:ui/part [cb-inline :root]}
          [:input {:data-test "cbi-inp" :aria-label "Inline Closed" :ui/part [cb-inline :input]}]
          (ui/when-present [cb-inline :content]
            (<< [:div {:ui/part [cb-inline :content]}
                 [:div {:data-test "cbi-list" :ui/part [cb-inline :list]}
                  [:div {:ui/part [cb-inline :item {:value :one :label "One"}]} "One"]]]))]

         ;; 3. Controlled single-select combobox syncing :query from :value
         [:div {:ui/part [cb-ctrl :root]}
          [:input {:data-test "cbc-inp" :aria-label "Controlled Combo" :ui/part [cb-ctrl :input]}]
          (ui/when-present [cb-ctrl :content]
            (<< [:div {:ui/part [cb-ctrl :content]}
                 [:div {:ui/part [cb-ctrl :list]}
                  [:div {:ui/part [cb-ctrl :item {:value :apple :label "Apple"}]} "Apple"]
                  [:div {:ui/part [cb-ctrl :item {:value :banana :label "Banana"}]} "Banana"]]]))]])))

(deftest combobox-enter-form-inline-ariacontrols-and-value-query-test
  (let [state-ref (atom {:inline-open? false :ctrl-val :banana :submitted? false})
        refs-atom (atom {})
        {:keys [q unmount!]} (mount-test! (ui-combobox-regression-harness state-ref refs-atom))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           (wait-ms 30))

         (fn []
           (let [^js cbf-inp (q "[data-test='cbf-inp']")
                 ^js cbi-inp (q "[data-test='cbi-inp']")
                 ^js cbc-inp (q "[data-test='cbc-inp']")]
             ;; 1. Controlled single-select :value initializes <input>.value to item label
             (is (= "Banana" (.-value cbc-inp)))
             ;; 2. :inline? true + :open? false (list unmounted) omits aria-controls
             (is (nil? (.getAttribute cbi-inp "aria-controls"))
                 "inline combobox with unmounted :list must omit aria-controls")
             (swap! state-ref assoc :inline-open? true :ctrl-val :apple)

             ;; 3. Enter when :open? true and :highlighted nil inside <form> prevents form submit
             (.focus cbf-inp)
             (set! (.-value cbf-inp) "Banana")
             (.dispatchEvent cbf-inp (js/Event. "input" #js {:bubbles true}))
             (wait-ms 40)))

         (fn []
           (let [^js cbf-inp (q "[data-test='cbf-inp']")
                 ^js cbi-inp (q "[data-test='cbi-inp']")
                 ^js cbi-list (q "[data-test='cbi-list']")
                 ^js cbc-inp (q "[data-test='cbc-inp']")]
             (is (= "Apple" (.-value cbc-inp))
                 "controlled :value sync updates <input>.value when not dirty")
             (is (some? cbi-list))
             (is (= (.getAttribute cbi-list "id") (.getAttribute cbi-inp "aria-controls"))
                 "inline combobox sets aria-controls to mounted :list ID")
             (is (true? (ui/open? (:cb-form @refs-atom))))
             (is (nil? (:highlighted @(:cb-form @refs-atom))))
             (let [ev (js/KeyboardEvent. "keydown" #js {:key "Enter" :bubbles true :cancelable true})]
               (.dispatchEvent cbf-inp ev)
               (is (true? (.-defaultPrevented ev))
                   "Enter with :highlighted nil while open calls preventDefault()"))
             (is (false? (:submitted? @state-ref)) "enclosing form must not submit")
             (is (= :banana (ui/value (:cb-form @refs-atom)))
                 "Enter with :highlighted nil resolves exact label match")
             (wait-ms 40)))

         (fn []
           ;; Custom value on Enter when :highlighted nil and no match
           (let [^js cbf-inp (q "[data-test='cbf-inp']")]
             (set! (.-value cbf-inp) "Mango")
             (.dispatchEvent cbf-inp (js/Event. "input" #js {:bubbles true}))
             (wait-ms 40)))

         (fn []
           (let [^js cbf-inp (q "[data-test='cbf-inp']")]
             (let [ev (js/KeyboardEvent. "keydown" #js {:key "Enter" :bubbles true :cancelable true})]
               (.dispatchEvent cbf-inp ev)
               (is (true? (.-defaultPrevented ev))))
             (is (= "Mango" (ui/value (:cb-form @refs-atom)))
                 "Enter with :highlighted nil commits custom value when :allow-custom-value? true")
             (is (false? (:submitted? @state-ref)))))]))))

;; 6.6 Autocomplete -----------------------------------------------------------

(defc ui-autocomplete-harness [log-ref refs-atom]
  (ref ac (ui/use autocomplete/primitive {:open-on-focus? true :inline-complete? true :submit-on-select? true}))
  (event ::autocomplete/submit [_ {:keys [value]} _]
    (swap! log-ref conj [:submit value]))
  (bind _ (swap! refs-atom assoc :ac ac))
  (render
    (<< [:div {:ui/part [ac :root]}
         [:input {:data-test "ac-inp" :aria-label "City" :ui/part [ac :input]}]
         (ui/when-present [ac :clear]
           (<< [:button {:data-test "ac-clear" :ui/part [ac :clear]} "x"]))
         (ui/when-present [ac :content]
           (<< [:div {:data-test "ac-content" :ui/part [ac :content]}
                [:div {:ui/part [ac :list]}
                 [:div {:data-test "ac-ber" :ui/part [ac :item {:value :ber :label "Berlin"}]} "Berlin"]
                 [:div {:data-test "ac-bern" :ui/part [ac :item {:value :bern :label "Bern"}]} "Bern"]
                 [:div {:data-test "ac-par" :ui/part [ac :item {:value :par :label "Paris"}]} "Paris"]]]))])))

(deftest autocomplete-inline-complete-focus-and-submit-test
  (let [log-ref (atom [])
        refs-atom (atom {})
        {:keys [q unmount!]} (mount-test! (ui-autocomplete-harness log-ref refs-atom))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           (let [^js inp (q "[data-test='ac-inp']")]
             (is (= "both" (.getAttribute inp "aria-autocomplete")))
             ;; :open-on-focus? opens popup on focusin
             (.focus inp)
             (dispatch-focus-event! inp "focusin" nil)
             (wait-ms 50)))

         (fn []
           (let [^js inp (q "[data-test='ac-inp']")]
             (is (true? (ui/open? (:ac @refs-atom))))
             (is (identical? inp (dom/active-element))
                 "opening autocomplete must keep focus on :input, not steal to :content")
             ;; Type "Be" via InputEvent -> inline completes to "Berlin"
             (set! (.-value inp) "Be")
             (when (fn? (.-setSelectionRange inp))
               (.setSelectionRange inp 2 2))
             (.dispatchEvent inp (js/InputEvent. "input" #js {:bubbles true :inputType "insertText" :data "e"}))
             (wait-ms 40)))

         (fn []
           (let [^js inp (q "[data-test='ac-inp']")]
             (is (= "Berlin" (.-value inp)) "inline completion fills matching label")
             (is (= "Berlin" (ui/value (:ac @refs-atom))))
             (is (= 2 (.-selectionStart inp)))
             (is (= 6 (.-selectionEnd inp)))
             ;; Escape reverts completed value back to typed query ("Be") and closes popup
             (dispatch-key! inp "Escape")
             (wait-ms 50)))

         (fn []
           (let [^js inp (q "[data-test='ac-inp']")]
             (is (false? (ui/open? (:ac @refs-atom))))
             (is (= "Be" (.-value inp)) "Escape reverted inline completion to typed query")
             (is (= "Be" (ui/value (:ac @refs-atom))))
             ;; ArrowDown opens & moves, clicking Bern selects + emits ::autocomplete/submit
             (dispatch-key! inp "ArrowDown")
             (wait-ms 50)))

         (fn []
           (.click (q "[data-test='ac-bern']"))
           (wait-ms 50))

         (fn []
           (let [^js inp (q "[data-test='ac-inp']")
                 ^js clr (q "[data-test='ac-clear']")]
             (is (= "Bern" (ui/value (:ac @refs-atom))))
             (is (= [[:submit "Bern"]] @log-ref))
             (is (false? (ui/open? (:ac @refs-atom))))
             (.click clr)
             (is (= "" (ui/value (:ac @refs-atom))))
             (is (identical? inp (dom/active-element)))))]))))

;; 6.7 Field & Fieldset -------------------------------------------------------

(defc ui-field-harness [state-ref refs-atom]
  (ref f-explicit (ui/use field/primitive {:required? true}))
  (ref sel (ui/use select/primitive {:default-value :a}))
  (ref f-found (ui/use field/primitive))
  (ref f-native (ui/use field/primitive))
  (ref fs (ui/use field/fieldset-primitive))

  (bind {:keys [invalid? disabled?]} (sg/watch state-ref))
  (hook (ui/sync! f-explicit {:invalid? invalid? :disabled? disabled? :required? true}))
  (hook (ui/sync! f-found {:invalid? invalid?}))
  (hook (ui/sync! f-native {:invalid? invalid?}))
  (hook (ui/sync! fs {:disabled? disabled?}))
  (bind _ (swap! refs-atom assoc :f-explicit f-explicit :f-found f-found :f-native f-native :sel sel :fs fs))
  (render
    (<< [:div
         ;; 1. Explicit :control composed with select/primitive :trigger
         [:div {:data-test "fe-root" :ui/part [f-explicit :root]}
          [:span {:data-test "fe-label" :ui/part [f-explicit :label]} "Department"]
          [:button {:data-test "fe-trig" :ui/parts [[f-explicit :control] [sel :trigger]]} "Select"]
          [:span {:data-test "fe-desc" :ui/part [f-explicit :description]} "Pick one"]
          (ui/when-present [f-explicit :error]
            (<< [:div {:data-test "fe-err" :ui/part [f-explicit :error]} "Required!"]))]

         ;; 2. Auto-discovered bindFoundControl (no explicit :control part!)
         [:div {:data-test "ff-root" :ui/part [f-found :root]}
          [:label {:data-test "ff-label" :ui/part [f-found :label]} "Title"]
          [:input {:data-test "ff-inp" :type "text"}]
          (ui/when-present [f-found :error]
            (<< [:div {:data-test "ff-err" :ui/part [f-found :error]} "Invalid title"]))]

         ;; 3. Native <input required> inside field without :required? option
         [:div {:data-test "fn-root" :ui/part [f-native :root]}
          [:input {:data-test "fn-inp" :type "text" :required true :ui/part [f-native :control]}]]

         ;; 4. Fieldset
         [:fieldset {:data-test "fs-set" :ui/part [fs :set]}
          [:legend {:data-test "fs-leg" :ui/part [fs :legend]} "Group"]
          [:div {:data-test "fs-desc" :ui/part [fs :description]} "Help"]]])))

(deftest field-and-fieldset-wiring-test
  (let [state-ref (atom {:invalid? false :disabled? false})
        refs-atom (atom {})
        {:keys [q unmount!]} (mount-test! (ui-field-harness state-ref refs-atom))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           (wait-ms 35))

         (fn []
           (let [^js fe-label (q "[data-test='fe-label']")
                 ^js fe-trig (q "[data-test='fe-trig']")
                 ^js fe-desc (q "[data-test='fe-desc']")
                 ^js ff-label (q "[data-test='ff-label']")
                 ^js ff-inp (q "[data-test='ff-inp']")
                 ^js fs-set (q "[data-test='fs-set']")
                 ^js fs-leg (q "[data-test='fs-leg']")
                 ^js fs-desc (q "[data-test='fs-desc']")
                 ^js fn-inp (q "[data-test='fn-inp']")]
             ;; 1. Explicit :control + select/primitive :trigger
             (is (= (.getAttribute fe-label "id") (.getAttribute fe-trig "aria-labelledby")))
             (is (= (.getAttribute fe-desc "id") (.getAttribute fe-trig "aria-describedby")))
             (is (nil? (q "[data-test='fe-err']")))
             ;; Clicking non-native label activates/focuses the composed select trigger
             (.click fe-label)
             (is (identical? fe-trig (dom/active-element))
                 "clicking :label focuses composed [sel :trigger] control")

             ;; 2. Auto-discovered bindFoundControl + focus/invalid/recovery
             (is (= (.getAttribute ff-label "id") (.getAttribute ff-inp "aria-labelledby")))
             (is (= (.getAttribute ff-inp "id") (.getAttribute ff-label "for")))
             (dispatch-focus-event! ff-inp "focusin" nil)
             (is (.hasAttribute (q "[data-test='ff-root']") "data-focused")
                 "focusin sets data-focused on field :root")
             (dispatch-focus-event! ff-inp "focusout" js/document.body)
             (is (not (.hasAttribute (q "[data-test='ff-root']") "data-focused"))
                 "focusout clears data-focused on field :root")

             ;; 3. Native <input required> preserved across ui/sync! {:invalid? false}
             (is (= "true" (.getAttribute fn-inp "aria-required"))
                 "native required attribute on control preserved across ui/sync!")

             ;; 4. Fieldset wiring
             (is (= (.getAttribute fs-leg "id") (.getAttribute fs-set "aria-labelledby")))
             (is (= (.getAttribute fs-desc "id") (.getAttribute fs-set "aria-describedby")))

             ;; Flip invalid? and disabled? true
             (swap! state-ref assoc :invalid? true :disabled? true)
             (wait-ms 35)))

         (fn []
           (let [^js fe-trig (q "[data-test='fe-trig']")
                 ^js fe-desc (q "[data-test='fe-desc']")
                 ^js fe-err (q "[data-test='fe-err']")
                 ^js ff-inp (q "[data-test='ff-inp']")
                 ^js ff-err (q "[data-test='ff-err']")
                 ^js fs-set (q "[data-test='fs-set']")]
             (is (some? fe-err))
             (is (= "alert" (.getAttribute fe-err "role")))
             (is (= "true" (.getAttribute fe-trig "aria-invalid")))
             (is (= (str (.getAttribute fe-desc "id") " " (.getAttribute fe-err "id"))
                    (.getAttribute fe-trig "aria-describedby")))
             (is (true? (.-disabled fe-trig)))
             (is (some? ff-err))
             (is (= "true" (.getAttribute ff-inp "aria-invalid")))
             (is (= (.getAttribute ff-err "id") (.getAttribute ff-inp "aria-describedby")))
             (is (true? (.-disabled fs-set)))
             (is (.hasAttribute fs-set "data-disabled"))

             ;; Native <input required> survives post-mount ui/sync! and updates when required is removed
             (let [^js fn-inp (q "[data-test='fn-inp']")]
               (is (= "true" (.getAttribute fn-inp "aria-required"))
                   "native required attribute on control survives post-mount ui/sync!")
               (.removeAttribute fn-inp "required")
               (wait-ms 35))))

         (fn []
           (is (nil? (.getAttribute (q "[data-test='fn-inp']") "aria-required"))
               "removing native required attribute clears aria-required"))]))))

;; ============================================================================
;; 20. Button Primitive (Async Pending, Focusable-When-Disabled, Fieldset)
;; ============================================================================

(defc ui-button-harness [state-ref log-atom deferred-ref]
  (ref save-btn (ui/use button/primitive {:pending-announcement "Saving"}))
  (ref foc-dis-btn (ui/use button/primitive {:focusable-when-disabled? true}))
  (ref span-btn (ui/use button/primitive {}))
  (ref fs-btn (ui/use button/primitive {}))

  (bind {:keys [disabled? fs-disabled?]} (sg/watch state-ref))
  (bind {:keys [pending?]} (ui/sync! save-btn {:disabled? disabled?}))
  (hook (ui/sync! foc-dis-btn {:disabled? true}))

  (event ::button/action [_ _ ctrl]
    (cond
      (identical? ctrl save-btn)
      (do
        (swap! log-atom conj :save)
        (let [p (js/Promise. (fn [resolve reject]
                               (vreset! deferred-ref {:resolve resolve :reject reject})))]
          (button/wait-until! ctrl p)))

      (identical? ctrl foc-dis-btn)
      (swap! log-atom conj :foc-dis)

      (identical? ctrl span-btn)
      (swap! log-atom conj :span)

      (identical? ctrl fs-btn)
      (swap! log-atom conj :fs)))

  (render
    (<< [:div
         [:button {:data-test "save-btn" :ui/part [save-btn :root]}
          (if pending? "Saving…" "Save")]
         [:button {:data-test "foc-dis-btn" :ui/part [foc-dis-btn :root]} "Publish"]
         [:span {:data-test "span-btn" :ui/part [span-btn :root]} "Custom"]
         [:fieldset {:data-test "btn-fs" :disabled fs-disabled?}
          [:button {:data-test "fs-btn" :ui/part [fs-btn :root]} "In Fieldset"]]])))

(deftest button-primitive-browser-test
  (let [state-ref (atom {:disabled? false :fs-disabled? true})
        log-atom (atom [])
        deferred-ref (volatile! nil)
        {:keys [q unmount!]} (mount-test! (ui-button-harness state-ref log-atom deferred-ref))]
    (t/async done
      (run-steps! done unmount!
        [(fn [] (wait-ms 35))

         (fn []
           (let [^js save-el (q "[data-test='save-btn']")
                 ^js foc-el (q "[data-test='foc-dis-btn']")
                 ^js span-el (q "[data-test='span-btn']")
                 ^js fs-el (q "[data-test='fs-btn']")]
             ;; Focusable-when-disabled keeps focus, uses aria-disabled, refuses presses
             (is (false? (.-disabled foc-el)))
             (is (= "true" (.getAttribute foc-el "aria-disabled")))
             (.focus foc-el)
             (is (identical? foc-el (dom/active-element)))
             (.click foc-el)
             (is (empty? @log-atom))

             ;; Non-native span gets role="button", tabindex="0", and Enter/Space activation
             (is (= "button" (.getAttribute span-el "role")))
             (is (= "0" (.getAttribute span-el "tabindex")))
             (.focus span-el)
             (dispatch-key! span-el "Enter")
             (is (= [:span] @log-atom))

             ;; Ancestor <fieldset disabled> disables fs-btn
             (is (true? (.-disabled fs-el)))
             (is (.hasAttribute fs-el "data-disabled"))
             (.click fs-el)
             (is (= [:span] @log-atom))

             ;; Clicking save-btn enters pending state, keeps focus, suppresses 2nd click
             (.focus save-el)
             (.click save-el)))

         (fn []
           (let [^js save-el (q "[data-test='save-btn']")]
             (is (= [:span :save] @log-atom))
             (is (= "true" (.getAttribute save-el "aria-busy")))
             (is (= "true" (.getAttribute save-el "aria-disabled")))
             (is (.hasAttribute save-el "data-pending"))
             (is (false? (.-disabled save-el)) "pending button keeps focus (no native disabled)")
             (is (identical? save-el (dom/active-element)))
             (.click save-el)
             (is (= [:span :save] @log-atom) "second click while pending is ignored")
             ;; Settle promise
             ((:resolve @deferred-ref) :ok)))

         (fn []
           (let [^js save-el (q "[data-test='save-btn']")]
             (is (nil? (.getAttribute save-el "aria-busy")))
             (is (not (.hasAttribute save-el "data-pending")))
             ;; Enable fieldset and confirm fs-btn becomes active
             (swap! state-ref assoc :fs-disabled? false)))

         (fn []
           (let [^js fs-el (q "[data-test='fs-btn']")]
             (is (false? (.-disabled fs-el)))
             (.click fs-el)
             (is (= [:span :save :fs] @log-atom))))]))))

;; ============================================================================
;; 21. Toolbar + Toggle + Button Composition Browser Test
;; ============================================================================

(defc ui-toolbar-harness [state-ref log-atom]
  (ref tb (ui/use toolbar/primitive {:orientation :horizontal}))
  (ref pkg-tog (ui/use toggle/primitive {:toolbar tb}))
  (ref mute-tog (ui/use toggle/primitive {:toolbar tb}))
  (ref refresh-btn (ui/use button/primitive {}))

  (bind {:keys [disabled? zoom-disabled? pkg? muted?]} (sg/watch state-ref))
  (hook (ui/sync! tb {:disabled? disabled?}))
  (hook (ui/sync! pkg-tog {:pressed? pkg?}))
  (hook (ui/sync! mute-tog {:pressed? muted?}))

  (event ::toggle/pressed-change [_ {:keys [value]} ctrl]
    (cond
      (identical? ctrl pkg-tog) (swap! state-ref assoc :pkg? value)
      (identical? ctrl mute-tog) (swap! state-ref assoc :muted? value)))

  (event ::button/action [_ _ ctrl]
    (when (identical? ctrl refresh-btn)
      (swap! log-atom conj :refresh)
      (button/wait-until! ctrl (wait-ms 60))))

  (event ::zoom-out! [_ _ _] (swap! log-atom conj :zoom-out))
  (event ::zoom-in! [_ _ _] (swap! log-atom conj :zoom-in))

  (render
    (<< [:div {:data-test "tb-root" :aria-label "Camera controls" :ui/part [tb :root]}
         [:div {:data-test "tb-grp" :aria-label "Zoom" :ui/part [tb :group]}
          [:button {:data-test "tb-zout"
                    :ui/part [tb :button {:id :zoom-out :disabled? zoom-disabled?}]
                    :on-click ::zoom-out!} "−"]
          [:button {:data-test "tb-zin"
                    :ui/part [tb :button {:id :zoom-in}]
                    :on-click ::zoom-in!} "+"]]
         [:div {:data-test "tb-sep" :ui/part [tb :separator]}]
         [:button {:data-test "tb-pkg" :ui/part [pkg-tog :root]} "Package"]
         [:button {:data-test "tb-mute" :ui/part [mute-tog :root]} "Audio"]
         [:button {:data-test "tb-refresh"
                   :ui/parts [[refresh-btn :root] [tb :button {:id :refresh}]]} "Refresh"]
         [:input {:data-test "tb-input" :type "text" :value "ab" :ui/part [tb :input {:id :find}]}]])))

(deftest toolbar-and-toggle-composition-browser-test
  (let [state-ref (atom {:disabled? false :zoom-disabled? true :pkg? false :muted? true})
        log-atom (atom [])
        {:keys [q unmount!]} (mount-test! (ui-toolbar-harness state-ref log-atom))]
    (t/async done
      (run-steps! done unmount!
        [(fn [] (wait-ms 40))

         (fn []
           (let [^js root (q "[data-test='tb-root']")
                 ^js sep (q "[data-test='tb-sep']")
                 ^js zout (q "[data-test='tb-zout']")
                 ^js zin (q "[data-test='tb-zin']")
                 ^js pkg (q "[data-test='tb-pkg']")
                 ^js mute (q "[data-test='tb-mute']")
                 ^js refresh (q "[data-test='tb-refresh']")
                 ^js inp (q "[data-test='tb-input']")]
             (is (= "toolbar" (.getAttribute root "role")))
             (is (= "horizontal" (.getAttribute root "aria-orientation")))
             (is (= "separator" (.getAttribute sep "role")))
             (is (= "vertical" (.getAttribute sep "aria-orientation")))

             ;; Disabled zout is focusable (aria-disabled), first enabled zin gets tabindex="0"
             (is (= "true" (.getAttribute zout "aria-disabled")))
             (is (= "0" (.getAttribute zin "tabindex")))
             (is (= "-1" (.getAttribute zout "tabindex")))
             (is (= "-1" (.getAttribute pkg "tabindex")))
             (is (= "-1" (.getAttribute mute "tabindex")))
             (is (= "-1" (.getAttribute refresh "tabindex")))

             ;; Clicking disabled zout is refused by toolbar capture guard
             (.click zout)
             (is (empty? @log-atom))

             ;; ArrowLeft from zin reaches disabled zout, ArrowRight moves through toggles & refresh
             (.focus zin)
             (dispatch-key! zin "ArrowLeft")
             (is (identical? zout (dom/active-element)) "disabled toolbar button remains reachable via arrows")
             (dispatch-key! zout "ArrowRight")
             (is (identical? zin (dom/active-element)))
             (dispatch-key! zin "ArrowRight")
             (is (identical? pkg (dom/active-element)) "arrows move into toolbar-scoped toggle")
             (is (= "false" (.getAttribute pkg "aria-pressed")) "arrowing never presses toggle")
             (is (= "0" (.getAttribute pkg "tabindex")))
             (is (= "-1" (.getAttribute zin "tabindex")))

             ;; Pressing toggle works and keeps focus in toolbar
             (.click pkg)
             (dispatch-key! pkg "ArrowRight")
             (is (identical? mute (dom/active-element)))
             (dispatch-key! mute "ArrowRight")
             (is (identical? refresh (dom/active-element)) "arrows reach composed button/toolbar item")

             ;; Moving forward into text input places caret at end (2), internal arrows stay inside
             (dispatch-key! refresh "ArrowRight")
             (is (identical? inp (dom/active-element)))
             (is (= 2 (.-selectionStart inp)) "entering input forward places caret at far end")
             (.setSelectionRange inp 1 1)
             (dispatch-key! inp "ArrowRight")
             (is (identical? inp (dom/active-element)))
             ;; At end of input, ArrowRight wraps back to zout
             (.setSelectionRange inp 2 2)
             (dispatch-key! inp "ArrowRight")
             (is (identical? zout (dom/active-element)))

             ;; Clicking composed refresh button runs async pending action
             (.click refresh)))

         (fn []
           (let [^js pkg (q "[data-test='tb-pkg']")
                 ^js refresh (q "[data-test='tb-refresh']")]
             (is (= "true" (.getAttribute pkg "aria-pressed")))
             (is (= [:refresh] @log-atom))
             (is (= "true" (.getAttribute refresh "aria-busy")))
             (is (.hasAttribute refresh "data-pending"))
             (wait-ms 80)))

         (fn []
           (let [^js refresh (q "[data-test='tb-refresh']")]
             (is (not (.hasAttribute refresh "data-pending")))
             ;; Disabling toolbar disables nested toggles too
             (swap! state-ref assoc :disabled? true)))

         (fn []
           (let [^js pkg (q "[data-test='tb-pkg']")]
             (is (= "true" (.getAttribute pkg "aria-disabled")))
             (is (.hasAttribute pkg "data-disabled"))))]))))

;; ============================================================================
;; 22. Area (2D Direct Manipulation) + Viewport (Pan/Zoom/Pinch) + Hold Tests
;; ============================================================================

(def test-area-primitive
  (store/define-primitive
    {:name ::test-area
     :controlled #{:pos}
     :state (fn [_] {:pos {:x 0.5 :y 0.5} :disabled? false})
     :sync (fn [_ opts]
             (cond-> {:disabled? (boolean (:disabled? opts))}
               (contains? opts :pos) (assoc :pos (:pos opts))))
     :api (fn [ctx]
            (area/create-area ctx
              {:value :pos
               :set (fn [next-v details] ((:change ctx) :pos next-v details))
               :on-commit (fn [v details] ((:commit ctx) :pos v details))
               :x (constantly {:min 0 :max 1 :step 0.1 :label "Pan X"})
               :y (constantly {:min 0 :max 1 :step 0.1 :label "Pan Y"})
               :invert-y? false
               :disabled? #(:disabled? (store/store-get (:store ctx)))}))
     :slots
     {:pad {:on {:pointerdown (fn [e {:keys [api el]}] (area/pointerdown! api e el))}}
      :thumb {:role "slider"
              :focus :tab-stop
              :keys [:ArrowLeft :ArrowRight :ArrowUp :ArrowDown :PageUp :PageDown :Home :End]
              :attrs (fn [state {:keys [api]}]
                       (assoc (area/thumb-attrs api state)
                         :style (area/thumb-style api state)))
              :on {:keydown (fn [e {:keys [api]}] (area/keydown! api e))}}}}))

(defc ui-area-harness [log-atom]
  (ref pad (ui/use test-area-primitive {}))
  (bind {:keys [pos]} (ui/sync! pad))

  (event ::pos-commit [_ {:keys [value reason]} _]
    (swap! log-atom conj [:commit value reason]))

  (render
    (<< [:div {:data-test "area-pad"
               :style {:position "relative" :width "200px" :height "100px"}
               :ui/part [pad :pad]}
         [:div {:data-test "area-thumb"
                :ui/part [pad :thumb]}]])))

(deftest area-2d-behavior-browser-test
  (let [log-atom (atom [])
        {:keys [q unmount!]} (mount-test! (ui-area-harness log-atom))]
    (t/async done
      (run-steps! done unmount!
        [(fn [] (wait-ms 35))

         (fn []
           (let [^js pad (q "[data-test='area-pad']")
                 ^js thumb (q "[data-test='area-thumb']")
                 ^js r (.getBoundingClientRect pad)]
             (is (= "slider" (.getAttribute thumb "role")))
             (is (= "2D slider" (.getAttribute thumb "aria-roledescription")))
             (is (= "0.5" (.getAttribute thumb "aria-valuenow")))

             ;; Pointerdown at (25%, 80%) on top-down pad (invert-y? false) -> x=0.3, y=0.8 (step 0.1)
             (.dispatchEvent pad
               (js/PointerEvent. "pointerdown"
                 #js {:bubbles true :cancelable true :button 0 :buttons 1 :pointerId 7 :pointerType "mouse"
                      :clientX (+ (.-left r) (* 0.25 (.-width r)))
                      :clientY (+ (.-top r) (* 0.8 (.-height r)))}))
             (.dispatchEvent js/document
               (js/PointerEvent. "pointerup"
                 #js {:bubbles true :cancelable true :button 0 :buttons 0 :pointerId 7 :pointerType "mouse"
                      :clientX (+ (.-left r) (* 0.25 (.-width r)))
                      :clientY (+ (.-top r) (* 0.8 (.-height r)))}))))

         (fn []
           (let [^js thumb (q "[data-test='area-thumb']")]
             (is (= "0.3" (.getAttribute thumb "aria-valuenow")))
             (is (= "Pan X 30%, Pan Y 80%" (.getAttribute thumb "aria-valuetext")))
             ;; Keyboard ArrowRight steps +0.1 on X; ArrowDown steps +0.1 on Y (invert-y? false)
             (.focus thumb)
             (dispatch-key! thumb "ArrowRight")
             (dispatch-key! thumb "ArrowDown")))

         (fn []
           (let [^js thumb (q "[data-test='area-thumb']")]
             (is (= "0.4" (.getAttribute thumb "aria-valuenow")))
             (is (= "Pan X 40%, Pan Y 90%" (.getAttribute thumb "aria-valuetext")))
             (is (= 3 (count @log-atom)))))]))))

(def test-viewport-primitive
  (store/define-primitive
    {:name ::test-vp
     :live #{:viewport}
     :state (fn [_] {:viewport {:x 0.0 :y 0.0 :zoom 1.0}})
     :api (fn [ctx]
            (viewport/create-viewport ctx
              {:key :viewport
               :surface #((:element ctx) :surface)
               :min-zoom (constantly 1.0)
               :max-zoom (constantly 8.0)
               :clamp (fn [vp box] (math/viewport-clamp-bounds vp box 1.0 8.0 0.02))
               :can-pan? (fn [_ vp] (> (:zoom vp) 1.0))}))
     :slots
     {:surface {:attrs (fn [_ _] {:tabindex "0"})
                :on {:pointerdown (fn [e {:keys [api]}] (viewport/pointerdown! api e))
                     :keydown (fn [e {:keys [api]}] (viewport/keydown! api e))}}
      :world {:live (fn [state {:keys [api]}]
                      {:style (viewport/style api state)})}}}))

(defc ui-viewport-harness [render-count refs-atom]
  (ref vp (ui/use test-viewport-primitive {}))
  (hook (swap! refs-atom assoc :vp vp))
  (render
    (do
      (swap! render-count inc)
      (<< [:div {:data-test "vp-surface"
                 :style {:position "relative" :width "400px" :height "200px" :overflow "hidden"}
                 :ui/part [vp :surface]}
           [:div {:data-test "vp-world"
                  :style {:position "absolute" :inset "0"}
                  :ui/part [vp :world]}]]))))

(deftest viewport-bounded-pan-pinch-and-zero-rerender-test
  (let [render-count (atom 0)
        refs-atom (atom {})
        announced (atom [])
        {:keys [q unmount!]} (mount-test! (ui-viewport-harness render-count refs-atom))]
    (dom/set-announcer! (fn [txt _] (swap! announced conj txt)))
    (t/async done
      (run-steps! done
        (fn []
          (dom/set-announcer! nil)
          (unmount!))
        [(fn [] (wait-ms 35))

         (fn []
           (let [^js surf (q "[data-test='vp-surface']")
                 ^js world (q "[data-test='vp-world']")
                 ^js r (.getBoundingClientRect surf)
                 before-renders @render-count]
             ;; At 1x, single touch does NOT preventDefault (preserves vertical page scroll)
             (let [t1 (js/PointerEvent. "pointerdown"
                        #js {:bubbles true :cancelable true :button 0 :buttons 1
                             :pointerId 11 :pointerType "touch"
                             :clientX (+ (.-left r) 100) :clientY (+ (.-top r) 100)})]
               (.dispatchEvent surf t1)
               (is (false? (.-defaultPrevented t1)) "1x single touch leaves native scroll unblocked"))

             ;; Adding 2nd touch finger promotes into pinch-zoom from 1x!
             (let [t2 (js/PointerEvent. "pointerdown"
                        #js {:bubbles true :cancelable true :button 0 :buttons 1
                             :pointerId 12 :pointerType "touch"
                             :clientX (+ (.-left r) 200) :clientY (+ (.-top r) 100)})]
               (.dispatchEvent surf t2)
               (is (true? (.-defaultPrevented t2)) "2nd touch finger engages pinch"))

             ;; Spread fingers 2x apart (100px -> 200px) -> zoom becomes ~2.0
             (.dispatchEvent js/document
               (js/PointerEvent. "pointermove"
                 #js {:bubbles true :cancelable true :button 0 :buttons 1
                      :pointerId 12 :pointerType "touch"
                      :clientX (+ (.-left r) 300) :clientY (+ (.-top r) 100)}))
             (is (.hasAttribute surf "data-panning"))
             (is (= 2.0 (:zoom (viewport/get-viewport (:api (ui/unwrap-inst (:vp @refs-atom)))))))

             ;; Lift both fingers
             (.dispatchEvent js/document
               (js/PointerEvent. "pointerup"
                 #js {:bubbles true :cancelable true :pointerId 12 :pointerType "touch"}))
             (.dispatchEvent js/document
               (js/PointerEvent. "pointerup"
                 #js {:bubbles true :cancelable true :pointerId 11 :pointerType "touch"}))
             (is (not (.hasAttribute surf "data-panning")))

             ;; Keyboard '+' zooms in and announces; '0' resets to 1x
             (.focus surf)
             (dispatch-key! surf "+")
             (is (= 2.5 (:zoom (viewport/get-viewport (:api (ui/unwrap-inst (:vp @refs-atom)))))))
             (is (= ["Zoom 250%"] @announced))

             (dispatch-key! surf "0")
             (is (= 1.0 (:zoom (viewport/get-viewport (:api (ui/unwrap-inst (:vp @refs-atom)))))))
             (is (= "translate(0px, 0px) scale(1)" (.. world -style -transform)))

             ;; Live viewport updates triggered ZERO component re-renders!
             (is (= before-renders @render-count)
                 "live pan/pinch/zoom updates cause 0 component re-renders")))]))))

(deftest bind-hold-behavior-browser-test
  (let [el (js/document.createElement "button")
        events (atom [])
        unbind (repeat/bind-hold! el
                 {:delay-ms 40
                  :on-hold (fn [{:keys [input count]}] (swap! events conj [:hold input count]))
                  :on-end (fn [{:keys [held? canceled?]}] (swap! events conj [:end held? canceled?]))})]
    (js/document.body.appendChild el)
    (t/async done
      (run-steps! done
        (fn []
          (unbind)
          (.remove el))
        [(fn []
           (.dispatchEvent el
             (js/PointerEvent. "pointerdown"
               #js {:bubbles true :cancelable true :button 0 :buttons 1 :pointerId 1 :pointerType "mouse"
                    :clientX 10 :clientY 10}))
           (is (.hasAttribute el "data-holding"))
           (wait-ms 65))

         (fn []
           (is (.hasAttribute el "data-held"))
           (.dispatchEvent js/document
             (js/PointerEvent. "pointerup"
               #js {:bubbles true :cancelable true :button 0 :buttons 0 :pointerId 1 :pointerType "mouse"
                    :clientX 10 :clientY 10}))
           (is (not (.hasAttribute el "data-holding")))
           (is (= [[:hold "mouse" 1] [:end true false]] @events)))]))))
