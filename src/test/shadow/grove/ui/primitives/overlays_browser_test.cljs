(ns shadow.grove.ui.primitives.overlays-browser-test
  "Browser integration tests for Dialog, Alert Dialog, Drawer, Popover, Tooltip, Toast, and Top-Layer stacking."
  (:require
    [cljs.test :as t :refer (deftest is)]
    [shadow.grove :as sg :refer (defc deftx <<)]
    [shadow.grove.ui.test-helpers :refer (wait-ms mount-test! run-steps! dispatch-key! dispatch-focus-event! dispatch-pointer!)]
    [shadow.grove.ui :as ui]
    [shadow.grove.ui.behavior.layers :as layers]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.primitives.dialog :as dialog]
    [shadow.grove.ui.primitives.popover :as popover]
    [shadow.grove.ui.primitives.select :as select]
    [shadow.grove.ui.primitives.toast :as toast]
    [shadow.grove.ui.store :as store]))

;; Nested Dialog + 100-item 0-rerender Combobox + Alert Dialog + Top-Layer Toast

(def combo-items
  (mapv (fn [i] {:value (keyword (str "item-" i)) :label (str "Option " i)}) (range 100)))

(defc ui-overlay-stack-harness [refs-atom]
  (ref dlg (ui/use dialog/primitive))
  (ref tip (ui/use popover/tooltip-primitive {:delay 50 :close-delay 50}))
  (ref combo (ui/use select/primitive {:multiple? true :filter :fuzzy}))
  (ref alert (ui/use dialog/alert-primitive))
  (ref vp (ui/use toast/viewport-primitive))
  (bind {:keys [items]} (ui/sync! vp))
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
          (sg/each items :id [{:keys [id title]}]
            (<< [:div {:ui/part [vp :item {:id id}]} title]))]])))

(deftest nested-dialog-combobox-alert-and-persistent-toast-test
  (let [refs-atom (atom {:renders 0})
        {:keys [rt-ref q unmount!]}
        (mount-test! nil
          #(toast/init! % {:limit 3 :default-duration 5000})
          (ui-overlay-stack-harness refs-atom))]
    (t/async done
      (run-steps! done
        (fn []
          (toast/clear! rt-ref)
          (unmount!))
        [(fn []
           ;; Open parent Dialog
           (.click (q "[data-test='open-dlg']"))
           (wait-ms 80))

         (fn []
           (let [^js dlg-el (q "[data-test='dlg-content']")
                 ^js open-dlg-btn (q "[data-test='open-dlg']")
                 ^js toast-vp (q "[data-test='toast-vp']")]
             (is (some? dlg-el) "Dialog mounted")
             (is (= "dialog" (.getAttribute dlg-el "role")))
             (is (some? (.closest open-dlg-btn "[inert]"))
                 "non-portaled modal dialog marks background siblings inert along ancestor chain")
             (is (nil? (.closest dlg-el "[inert]")) "modal dialog itself is not inert")
             (is (nil? (.closest toast-vp "[inert]")) "persistent toast viewport is spared from inert")
             ;; Open 100-item Combobox inside Dialog
             (.click (q "[data-test='combo-trig']"))
             (wait-ms 80)))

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
           (toast/add! rt-ref {:title "Modal-safe Toast" :tone :success})
           (.click (q "[data-test='open-alert']"))
           (wait-ms 80))

         (fn []
           (let [^js alert-el (q "[data-test='alert-content']")
                 ^js open-alert-btn (q "[data-test='open-alert']")
                 ^js open-dlg-btn (q "[data-test='open-dlg']")
                 ^js toast-vp (q "[data-test='toast-vp']")]
             (is (some? alert-el) "Nested Alert Dialog mounted")
             (is (= "alertdialog" (.getAttribute alert-el "role")))
             (is (= 2 (count (layers/active-layers rt-ref))) "2 active modal layers")
             (is (some? (.closest open-alert-btn "[inert]"))
                 "nested modal marks outer dialog controls inert")
             (is (some? (.closest open-dlg-btn "[inert]"))
                 "page background stays inert under nested modal")
             (is (nil? (.closest alert-el "[inert]"))
                 "innermost modal stays non-inert")
             (is (nil? (.closest toast-vp "[inert]"))
                 "persistent toast viewport stays non-inert under nested modals")
             (is (or (not (fn? (.-matches toast-vp)))
                     (.matches toast-vp ":popover-open"))
                 "Persistent toast viewport remains in Top Layer above nested alert dialog")
             ;; Escape #1 closes ONLY Alert Dialog
             (dispatch-key! js/document "Escape")
             (wait-ms 80)))

         (fn []
           (let [^js open-alert-btn (q "[data-test='open-alert']")
                 ^js open-dlg-btn (q "[data-test='open-dlg']")]
             (is (nil? (q "[data-test='alert-content']")) "Alert Dialog closed")
             (is (some? (q "[data-test='dlg-content']")) "Parent Dialog still open")
             (is (nil? (.closest open-alert-btn "[inert]"))
                 "outer dialog controls un-inerted when nested alert closes")
             (is (identical? open-alert-btn (dom/active-element))
                 "closing nested modal clears inert before returning focus to trigger")
             (is (some? (.closest open-dlg-btn "[inert]"))
                 "page background remains inert while parent dialog is still open (ref-counted)")
             ;; Escape #2 closes Dialog
             (dispatch-key! js/document "Escape")
             (wait-ms 80)))

         (fn []
           (let [^js open-dlg-btn (q "[data-test='open-dlg']")]
             (is (zero? (count (layers/active-layers rt-ref))) "0 active layers after closing all dialogs")
             (is (nil? (.closest open-dlg-btn "[inert]"))
                 "page background inert released after closing outer dialog")
             (is (identical? open-dlg-btn (dom/active-element))
                 "closing outer modal clears inert before returning focus to trigger")))]))))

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

(defc ui-toast-regression-harness []
  (ref vp (ui/use toast/viewport-primitive))
  (bind {:keys [items]} (ui/sync! vp))
  (render
    (<< [:div
         [:button {:data-test "outside-focus"} "Outside"]
         [:div {:data-test "toast-vp" :ui/part [vp :viewport]}
          (sg/each items :id [{:keys [id title tone]}]
            (<< [:div {:data-test (str "toast-" id)
                       :ui/part [vp :item {:id id :tone tone}]}
                 [:span title]
                 [:button {:data-test (str "toast-btn-" id)} "Focus"]]))]])))

(deftest toast-eviction-focus-pause-and-urgent-tone-test
  (let [state-box (atom {})
        {:keys [rt-ref q unmount!]}
        (mount-test! nil
          #(toast/init! % {:limit 2 :default-duration 5000})
          (ui-toast-regression-harness))
        mgr (toast/get-manager rt-ref)]
    (t/async done
      (run-steps! done
        (fn []
          (toast/clear! rt-ref)
          (unmount!))
        [(fn []
           ;; 1. :limit eviction cancels evicted toast timer
           (toast/add! rt-ref {:id "t1" :title "Old" :duration 60})
           (toast/add! rt-ref {:id "t2" :title "Mid" :duration 5000})
           (toast/add! rt-ref {:id "t3" :title "New" :duration 5000})
           (is (= ["t2" "t3"] (mapv :id @mgr)) ":limit 2 evicted oldest toast t1")
           (is (nil? (toast/remaining-ms rt-ref "t1")) "evicted toast timer metadata cleared")
           ;; Re-add t1 with long duration; if old 60ms timer had survived, it would dismiss t1
           (toast/add! rt-ref {:id "t1" :title "Readded" :duration 5000})
           (wait-ms 95))

         (fn []
           (is (some #(= "t1" (:id %)) @mgr)
               "evicted toast's old timer was canceled and did not dismiss re-added toast")

           ;; 2. :tone :danger gets role="alert" + aria-live="assertive", normal gets role="status" + aria-live="polite"
           (toast/clear! rt-ref)
           (toast/add! rt-ref {:id "urg" :title "Fault" :tone :danger :duration 5000})
           (toast/add! rt-ref {:id "norm" :title "Saved" :tone :info :duration 5000})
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
             (toast/clear! rt-ref)
             (toast/add! rt-ref {:id "p1" :title "Pausable" :duration 700})
             (wait-ms 220)))

         (fn []
           (let [^js vp (q "[data-test='toast-vp']")
                 ^js inner-btn (q "[data-test='toast-btn-p1']")]
             (is (some? inner-btn))
             ;; Pointer focus inside toast viewport should NOT freeze timers
             (.dispatchEvent inner-btn (js/PointerEvent. "pointerdown" #js {:bubbles true :pointerType "mouse"}))
             (dispatch-focus-event! inner-btn "focusin" nil)
             (is (not (.hasAttribute vp "data-paused")) "pointer focus does not pause toast viewport")
             ;; Keyboard focus inside toast viewport pauses timers
             (.dispatchEvent js/window (js/KeyboardEvent. "keydown" #js {:key "Tab" :bubbles true}))
             (dispatch-focus-event! inner-btn "focusin" nil)
             (is (.hasAttribute vp "data-paused") "keyboard focusin pauses toast viewport")
             (let [rem-paused (toast/remaining-ms rt-ref "p1")]
               (is (and (number? rem-paused) (< rem-paused 600) (> rem-paused 120))
                   (str "paused remaining-ms should reflect elapsed time, got: " rem-paused))
               (swap! state-box assoc :rem-paused rem-paused))
             (wait-ms 180)))

         (fn []
           (let [^js vp (q "[data-test='toast-vp']")
                 ^js out-btn (q "[data-test='outside-focus']")
                 rem-paused (:rem-paused @state-box)]
             (is (= ["p1"] (mapv :id @mgr)) "toast stayed alive while paused")
             (is (= rem-paused (toast/remaining-ms rt-ref "p1"))
                 "remaining-ms stayed frozen during pause")
             (dispatch-focus-event! vp "focusout" out-btn)
             (is (not (.hasAttribute vp "data-paused")) "focusout outside viewport resumes timers")
             (let [rem-resumed (toast/remaining-ms rt-ref "p1")]
               (is (and (number? rem-resumed)
                        (<= rem-resumed (+ (max 250 rem-paused) 40))
                        (< rem-resumed 600))
                   (str "resumed remaining-ms preserved instead of resetting to 2000ms, got: " rem-resumed))
               (wait-ms (+ (max 250 rem-paused) 140)))))

         (fn []
           (is (empty? @mgr) "toast auto-dismissed after preserved remaining duration elapsed"))]))))

(deftx add-tx-toast! [tid title]
  [tx-env _ _]
  (toast/add! tx-env {:id tid :title title :tone :success :duration 5000}))

(defc ui-toast-env-viewport [dismissed-log veto-id]
  (ref vp (ui/use toast/viewport-primitive))
  (bind {:keys [items]} (ui/sync! vp))

  (event ::toast/dismiss [_ {:keys [id reason source]} ctrl]
    (swap! dismissed-log conj {:id id :reason reason :source source})
    (when (= id @veto-id)
      (ui/cancel! ctrl)))

  (render
    (<< [:div
         [:button {:data-test "env-outside-focus"} "Outside"]
         [:div {:data-test "env-toast-vp" :ui/part [vp :viewport]}
          (sg/each items :id [{:keys [id title tone]}]
            (<< [:div {:data-test (str "env-toast-" id)
                       :ui/part [vp :item {:id id :tone tone}]}
                 [:span title]
                 [:button {:data-test (str "env-toast-btn-" id)} "Focus"]
                 [:button {:data-test (str "env-toast-close-" id)
                           :ui/part [vp :close {:id id}]}
                  "×"]]))]])))

(defc ui-toast-env-controls []
  (bind toasts (toast/items))

  (event ::trigger-env-toast! [ev-env _ _]
    (toast/add! ev-env {:id "env-1" :title "From env" :duration 700}))

  (event ::trigger-tx-toast! [ev-env _ _]
    (sg/run-tx ev-env (add-tx-toast! "tx-1" "From deftx")))

  (render
    (<< [:div
         [:button {:data-test "trigger-env-toast" :on-click ::trigger-env-toast!} "Env Toast"]
         [:button {:data-test "trigger-tx-toast" :on-click ::trigger-tx-toast!} "Tx Toast"]
         [:span {:data-test "env-toast-count"} (str (count toasts))]])))

(defc ui-toast-env-harness [dismissed-log veto-id]
  (render
    (<< [:div
         (ui-toast-env-controls)
         (ui-toast-env-viewport dismissed-log veto-id)])))

(deftest toast-env-init-deftx-and-cancelable-dismiss-test
  (let [dismissed-log (atom [])
        veto-id (atom nil)
        {:keys [rt-ref q unmount!]}
        (mount-test! nil
          #(toast/init! % {:limit 3 :default-duration 5000})
          (ui-toast-env-harness dismissed-log veto-id))]
    (t/async done
      (run-steps! done
        (fn []
          (toast/clear! rt-ref)
          (unmount!))
        [(fn []
           ;; 1. Add toast via component ev-env
           (.click (q "[data-test='trigger-env-toast']"))
           (wait-ms 40))

         (fn []
           (is (some? (q "[data-test='env-toast-env-1']"))
               "zero-config viewport rendered toast added via ev-env")
           (is (= "1" (.-textContent (q "[data-test='env-toast-count']")))
               "(toast/items) in sibling component updated count to 1")
           ;; 2. Add toast via deftx (queued ::toast/fx)
           (.click (q "[data-test='trigger-tx-toast']"))
           (wait-ms 50))

         (fn []
           (is (some? (q "[data-test='env-toast-tx-1']"))
               "deftx (toast/add! tx-env ...) rendered toast via ::toast/fx")
           (is (= "2" (.-textContent (q "[data-test='env-toast-count']")))
               "(toast/items) updated count to 2")
           ;; 3. Keyboard focus inside zero-config viewport pauses env-resolved manager
           (let [^js vp (q "[data-test='env-toast-vp']")
                 ^js inner-btn (q "[data-test='env-toast-btn-env-1']")]
             (.dispatchEvent js/window (js/KeyboardEvent. "keydown" #js {:key "Tab" :bubbles true}))
             (dispatch-focus-event! inner-btn "focusin" nil)
             (is (.hasAttribute vp "data-paused") "keyboard focusin pauses env-resolved viewport")
             (let [rem-paused (toast/remaining-ms rt-ref "env-1")]
               (is (and (number? rem-paused) (< rem-paused 700))
                   "remaining-ms via rt-ref reflects paused state")
               ;; Resume on focusout outside viewport
               (dispatch-focus-event! vp "focusout" (q "[data-test='env-outside-focus']"))
               (is (not (.hasAttribute vp "data-paused")) "focusout resumes env-resolved viewport")))
           (wait-ms 30))

         (fn []
           ;; 4. Clicking :close auto-dismisses without manual dismiss! in event handler
           (.click (q "[data-test='env-toast-close-env-1']"))
           (wait-ms 40))

         (fn []
           (is (nil? (q "[data-test='env-toast-env-1']"))
               ":close button auto-dismissed env-1 from manager")
           (is (= "1" (.-textContent (q "[data-test='env-toast-count']"))))
           (let [[ev] @dismissed-log]
             (is (= 1 (count @dismissed-log)))
             (is (= "env-1" (:id ev)))
             (is (= :press (:reason ev)))
             (is (contains? #{:virtual :keyboard :mouse} (:source ev))))
           ;; 5. Calling (ui/cancel! ctrl) inside ::toast/dismiss vetoes auto-dismiss
           (reset! veto-id "tx-1")
           (.click (q "[data-test='env-toast-close-tx-1']"))
           (wait-ms 40))

         (fn []
           (is (some? (q "[data-test='env-toast-tx-1']"))
               "(ui/cancel! ctrl) prevented :close from dismissing tx-1")
           ;; 6. Clearing veto lets :close dismiss tx-1
           (reset! veto-id nil)
           (.click (q "[data-test='env-toast-close-tx-1']"))
           (wait-ms 40))

         (fn []
           (is (nil? (q "[data-test='env-toast-tx-1']"))
               ":close dismissed tx-1 once veto cleared")
           (is (= "0" (.-textContent (q "[data-test='env-toast-count']"))))
           ;; 7. toast/clear! via rt-ref clears active toasts
           (.click (q "[data-test='trigger-tx-toast']"))
           (wait-ms 50))

         (fn []
           (is (some? (q "[data-test='env-toast-tx-1']")))
           (toast/clear! rt-ref)
           (wait-ms 40))

         (fn []
           (is (nil? (q "[data-test='env-toast-tx-1']")) "toast/clear! on rt-ref cleared viewport")
           (is (= "0" (.-textContent (q "[data-test='env-toast-count']")))))]))))

(defc ui-popover-inside-modal-dialog-harness [refs-atom]
  (ref dlg (ui/use dialog/primitive {:default-open? true}))
  (ref pop (ui/use popover/primitive {:modal? true}))
  (bind _ (swap! refs-atom assoc :dlg dlg :pop pop))
  (render
    (<< [:div
         [:button {:data-test "outside-page"} "Page"]
         (ui/when-present [dlg :content]
           (<< [:div {:data-test "modal-dlg" :ui/part [dlg :content]}
                [:h2 {:ui/part [dlg :title]} "Modal"]
                [:button {:data-test "inner-pop-trig" :ui/part [pop :trigger]} "Open Inner"]
                (ui/when-present [pop :content]
                  (<< [:div {:data-test "inner-pop" :ui/part [pop :content]} "Inner Popover"]))]))])))

(deftest modal-dialog-survives-inner-popup-outside-press-and-layer-fixes-test
  (let [refs-atom (atom {})
        {:keys [q unmount!]} (mount-test! (ui-popover-inside-modal-dialog-harness refs-atom))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           (is (true? (ui/open? (:dlg @refs-atom))))
           (.click (q "[data-test='inner-pop-trig']"))
           (wait-ms 50))

         (fn []
           (is (true? (ui/open? (:pop @refs-atom))) "inner modal popover opened")
           ;; Pressing outside both closes ONLY the inner modal popover, NOT the dialog shield beneath
           (let [^js page-btn (q "[data-test='outside-page']")]
             (.dispatchEvent page-btn (js/PointerEvent. "pointerdown" #js {:bubbles true :cancelable true :button 0 :pointerType "mouse"})))
           (wait-ms 50))

         (fn []
           (is (false? (ui/open? (:pop @refs-atom))) "inner popover dismissed")
           (is (true? (ui/open? (:dlg @refs-atom)))
               "parent modal dialog stays open when inner popup consumed the outside press")

           ;; Quiet live region ([role=status][aria-live=off]) is NOT exempt from modal inerting
           (let [^js quiet (js/document.createElement "div")]
             (.setAttribute quiet "role" "status")
             (.setAttribute quiet "aria-live" "off")
             (is (false? (layers/live-region? quiet))))

           ;; bind-findable! removes hidden="until-found" when panel becomes shown before re-render
           (let [^js p (js/document.createElement "div")
                 shown? (atom false)
                 stop (layers/bind-findable! p {:shown? #(deref shown?)
                                                :findable? (constantly true)
                                                :reveal! (fn [_])})]
             (is (= "until-found" (.getAttribute p "hidden")))
             (reset! shown? true)
             (.check ^js stop)
             (is (nil? (.getAttribute p "hidden"))
                 "bind-findable! removes hidden=until-found when panel shows again")
             (stop)))]))))

(defc ui-dialog-viewport-toast-progress-modality-harness [refs-atom]
  (ref dlg (ui/use dialog/primitive {:default-open? false}))
  (ref sel (ui/use select/primitive {:default-value :a}))
  (ref tvp (ui/use toast/viewport-primitive))
  (bind toast-list (toast/items))
  (bind _ (swap! refs-atom assoc :dlg dlg :sel sel :tvp tvp))
  (render
    (<< [:div
         [:button {:data-test "dv-trig" :ui/part [dlg :trigger]} "Open Dialog"]
         (ui/when-present [dlg :viewport]
           (<< [:div {:data-test "dv-viewport" :ui/part [dlg :viewport]}
                (ui/when-present [dlg :content]
                  (<< [:div {:data-test "dv-content" :ui/part [dlg :content]}
                       [:h2 {:ui/part [dlg :title]} "Scrollable Dialog"]
                       [:button {:data-test "dv-close" :ui/part [dlg :close]} "Close"]]))]))

         [:button {:data-test "mod-sel-trig" :ui/part [sel :trigger]} "Pick"]
         (ui/when-present [sel :content]
           (<< [:div {:data-test "mod-sel-content" :ui/part [sel :content]}
                [:div {:ui/part [sel :list]}
                 [:div {:ui/part [sel :item {:value :a :label "Alpha"}]} "Alpha"]
                 [:div {:ui/part [sel :item {:value :b :label "Beta"}]} "Beta"]]]))

         [:div {:data-test "tp-vp" :ui/part [tvp :viewport]}
          (sg/each toast-list :id [{:keys [id title tone duration]}]
            (<< [:div {:data-test (str "tp-item-" id) :ui/part [tvp :item {:id id :tone tone :duration duration}]}
                 [:span title]
                 (ui/when-present [tvp :progress {:id id :duration duration}]
                   (<< [:div {:data-test (str "tp-prog-" id) :ui/part [tvp :progress {:id id :duration duration}]}]))]))]])))

(deftest dialog-viewport-toast-progress-and-popup-modality-test
  (let [refs-atom (atom {})
        {:keys [rt-ref q unmount!]}
        (mount-test! nil
          #(toast/init! % {:default-duration 3000})
          (ui-dialog-viewport-toast-progress-modality-harness refs-atom))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           ;; 1. Dialog :viewport hosts Top Layer and sets data-viewport on :content
           (.click (q "[data-test='dv-trig']"))
           (wait-ms 40))

         (fn []
           (let [^js vp (q "[data-test='dv-viewport']")
                 ^js content (q "[data-test='dv-content']")]
             (is (some? vp))
             (is (some? content))
             (is (= "manual" (.getAttribute vp "popover")) "viewport is promoted to Top Layer host")
             (is (.hasAttribute content "data-viewport") "content carries data-viewport inside viewport")
             (.click (q "[data-test='dv-close']"))
             (wait-ms 40)))

         (fn []
           (is (nil? (q "[data-test='dv-viewport']")) "viewport unmounts on dialog close")

           ;; 2. Toast :progress renders with --toast-duration for timed toasts, omitted for persistent toasts
           (toast/add! rt-ref {:id "timed" :title "Timed" :duration 2500})
           (toast/add! rt-ref {:id "sticky" :title "Sticky" :duration js/Infinity})
           (wait-ms 40))

         (fn []
           (let [^js item (q "[data-test='tp-item-timed']")
                 ^js prog (q "[data-test='tp-prog-timed']")]
             (is (some? prog) "timed toast renders :progress slot")
             (is (= "2500ms" (.. item -style (getPropertyValue "--toast-duration"))))
             (is (= "2500ms" (.. prog -style (getPropertyValue "--toast-duration"))))
             (is (= "true" (.getAttribute prog "aria-hidden")))
             (is (nil? (q "[data-test='tp-prog-sticky']")) "infinite-duration toast omits :progress"))
           (toast/clear! rt-ref)

           ;; 3. Select popup tracks data-modality (keyboard -> pointer -> keyboard)
           (ui/open! (:sel @refs-atom) {:opener :keyboard})
           (wait-ms 40))

         (fn []
           (let [^js sc (q "[data-test='mod-sel-content']")]
             (is (= "keyboard" (.getAttribute sc "data-modality")) "starts in keyboard modality")
             (.dispatchEvent sc (js/PointerEvent. "pointermove" #js {:clientX 10 :clientY 10 :pointerType "mouse" :bubbles true}))
             (.dispatchEvent sc (js/PointerEvent. "pointermove" #js {:clientX 20 :clientY 10 :pointerType "mouse" :bubbles true}))
             (is (= "pointer" (.getAttribute sc "data-modality")) "pointer move >2px switches to pointer modality")
             (dispatch-key! sc "ArrowDown")
             (is (= "keyboard" (.getAttribute sc "data-modality")) "keydown switches back to keyboard modality")))]))))
