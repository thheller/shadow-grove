(ns shadow.grove.ui.primitives.numeric-browser-test
  "Browser integration tests for Slider, Number Input, touch-vs-tap repeat, and commit suppression."
  (:require
    [cljs.test :as t :refer (deftest is)]
    [shadow.grove :as sg :refer (defc <<)]
    [shadow.grove.ui.test-helpers :refer (wait-ms mount-test! run-steps! dispatch-key! dispatch-keyup! dispatch-pointer!)]
    [shadow.grove.ui :as ui]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.primitives.dialog :as dialog]
    [shadow.grove.ui.primitives.number-input :as number-input]
    [shadow.grove.ui.primitives.slider :as slider]
    [shadow.grove.ui.store :as store]))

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

(deftest slider-escape-cancels-drag-and-reverts-value-test
  (let [log-ref (atom [])
        refs-atom (atom {})
        veto-ref (atom false)
        {:keys [q unmount!]} (mount-test! (ui-noop-commit-harness veto-ref log-ref refs-atom))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           (let [^js track (q "[data-test='track']")
                 ^js thumb (q "[data-test='thumb']")
                 ^js rect (.getBoundingClientRect track)]
             (is (= 50 (ui/value (:sl @refs-atom))))
             ;; Start drag and move to ~80
             (dispatch-pointer! thumb "pointerdown" {:client-x (+ (.-left rect) 100) :button 0 :buttons 1 :pointer-id 41})
             (dispatch-pointer! js/window "pointermove" {:client-x (+ (.-left rect) 160) :buttons 1 :pointer-id 41})
             (is (= 80 (ui/value (:sl @refs-atom))))
             ;; Escape mid-drag reverts to 50 and emits 0 commits
             (dispatch-key! js/document "Escape")
             (is (= 50 (ui/value (:sl @refs-atom))) "Escape reverted slider to pre-drag value")
             (is (empty? @log-ref) "Escape drag cancel does not emit ::slider/value-commit")
             ;; Releasing pointer after Escape does nothing
             (dispatch-pointer! js/window "pointerup" {:client-x (+ (.-left rect) 160) :buttons 0 :pointer-id 41})
             (is (= 50 (ui/value (:sl @refs-atom))))
             (is (empty? @log-ref))))]))))
