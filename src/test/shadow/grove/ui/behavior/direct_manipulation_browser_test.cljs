(ns shadow.grove.ui.behavior.direct-manipulation-browser-test
  "Browser integration tests for area 2D, viewport pan/zoom/pinch, move, resize, spans,
   swipe-actions, preview, and connect behaviors."
  (:require
    [cljs.test :as t :refer (deftest is)]
    [shadow.grove :refer (defc <<)]
    [shadow.grove.ui.test-helpers :refer (wait-ms mount-test! run-steps! dispatch-key!)]
    [shadow.grove.ui :as ui]
    [shadow.grove.ui.behavior.area :as area]
    [shadow.grove.ui.behavior.connect :as connect]
    [shadow.grove.ui.behavior.move :as move]
    [shadow.grove.ui.behavior.preview :as preview]
    [shadow.grove.ui.behavior.resize :as resize]
    [shadow.grove.ui.behavior.spans :as spans]
    [shadow.grove.ui.behavior.swipe-actions :as swipe]
    [shadow.grove.ui.behavior.viewport :as viewport]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.math :as math]
    [shadow.grove.ui.store :as store]))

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

(deftest direct-manipulation-and-connect-browser-test
  (let [host (js/document.createElement "div")
        _ (do (set! (.. host -style -cssText) "position:fixed;top:0;left:0;width:400px;height:400px")
              (js/document.body.appendChild host))
        ;; 1. Move
        m-prim (store/define-primitive
                 {:name ::mv-test
                  :live #{:draft}
                  :state (fn [_] {:pos {:n1 {:x 10 :y 20}} :draft nil})
                  :api (fn [ctx]
                         (move/create-move ctx
                           {:key :pos :draft :draft :step (constantly 5)
                            :set (fn [nxt _] (store/store-set! (:store ctx) {:pos nxt}) true)}))
                  :slots {:item {}}})
        m-inst (store/create-instance m-prim {} {})
        mv (:api m-inst)
        ;; 2. Resize
        rz-prim (store/define-primitive
                  {:name ::rz-test
                   :live #{:draft}
                   :state (fn [_] {:boxes {:b1 {:x 0 :y 0 :width 100 :height 50}} :draft nil})
                   :api (fn [ctx]
                          (resize/create-resize ctx
                            {:key :boxes :draft :draft :step (constantly 10)
                             :set (fn [nxt _] (store/store-set! (:store ctx) {:boxes nxt}) true)}))
                   :slots {:box {}}})
        rz-inst (store/create-instance rz-prim {} {})
        rz (:api rz-inst)
        ;; 3. Spans
        sp-prim (store/define-primitive
                  {:name ::sp-test
                   :state (fn [_] {:spans [{:id :e1 :track :mon :start 10 :end 20}] :draft nil})
                   :api (fn [ctx]
                          (spans/create-spans ctx
                            {:key :spans :draft :draft :min (constantly 0) :max (constantly 100) :step (constantly 5)
                             :tracks (constantly [:mon :tue])
                             :set (fn [nxt _] (store/store-set! (:store ctx) {:spans nxt}) true)}))
                   :slots {:span {}}})
        sp-inst (store/create-instance sp-prim {} {})
        sp (:api sp-inst)
        ;; 4. Swipe actions
        sw-prim (store/define-primitive
                  {:name ::sw-test
                   :live #{:draft}
                   :state (fn [_] {:open nil :draft nil})
                   :api (fn [ctx] (swipe/create-swipe-actions ctx {:key :open :draft :draft}))
                   :slots {:row {}}})
        sw-inst (store/create-instance sw-prim {} {})
        sw (:api sw-inst)
        sw-row (js/document.createElement "div")
        sw-act (js/document.createElement "div")
        sw-btn (js/document.createElement "button")
        _ (do (set! (.. sw-act -style -cssText) "width:80px;height:40px")
              (.appendChild sw-act sw-btn)
              (.appendChild sw-row sw-act)
              (.appendChild host sw-row))
        un-sw-row (swipe/swipe-bind-row sw sw-row :r1)
        un-sw-act (swipe/swipe-bind-actions sw sw-act :r1 :end)
        ;; 5. Preview
        chosen (atom nil)
        pr-prim (store/define-primitive
                  {:name ::pr-test
                   :live #{:preview}
                   :state (fn [_] {:preview nil})
                   :api (fn [ctx]
                          (preview/create-preview ctx
                            {:key :preview :slot :item
                             :value #(deref chosen)
                             :choose (fn [k _] (reset! chosen k) true)}))
                   :slots {:item {}}})
        pr-inst (store/create-instance pr-prim {} {})
        pr (:api pr-inst)
        ;; 6. Connect
        edges (atom [])
        cn-prim (store/define-primitive
                  {:name ::cn-test
                   :live #{:draft}
                   :state (fn [_] {:draft nil})
                   :api (fn [ctx]
                          (connect/create-connect ctx
                            {:slot :port :draft :draft
                             :connect (fn [from to _] (swap! edges conj [from to]) true)}))
                   :slots {:port {}}})
        cn-inst (store/create-instance cn-prim {} {})
        cn (:api cn-inst)
        p1 (js/document.createElement "button")
        p2 (js/document.createElement "button")
        _ (do (set! (.. p1 -style -cssText) "position:absolute;left:10px;top:10px;width:20px;height:20px")
              (set! (.. p2 -style -cssText) "position:absolute;left:120px;top:10px;width:20px;height:20px")
              (.appendChild host p1)
              (.appendChild host p2)
              (store/register-part! cn-inst :port {:id :out} p1)
              (store/register-part! cn-inst :port {:id :in} p2))]
    (dom/set-announcer! (fn [_ _]))
    (try
      ;; Move Alt+ArrowRight nudges +5
      (is (true? (move/move-keydown! mv (js/KeyboardEvent. "keydown" #js {:key "ArrowRight" :altKey true :cancelable true}) :n1)))
      (is (= {:x 15 :y 20} (get-in (store/store-get (:store m-inst)) [:pos :n1])))

      ;; Resize ArrowRight on :e expands width +10
      (is (true? (resize/resize-keydown! rz (js/KeyboardEvent. "keydown" #js {:key "ArrowRight" :cancelable true}) :b1 :e)))
      (is (= 110.0 (:width (resize/resize-box-of rz (store/store-get (:store rz-inst)) :b1))))
      (is (= "ew-resize" (get-in (resize/resize-handle-attrs rz :e) [:style :cursor])))

      ;; Spans ArrowDown moves +5, Shift+ArrowDown resizes end +5, ArrowRight switches track -> :tue
      (spans/spans-keydown! sp (js/KeyboardEvent. "keydown" #js {:key "ArrowDown" :cancelable true}) :e1)
      (is (= {:id :e1 :track :mon :start 15.0 :end 25.0} (first (:spans (store/store-get (:store sp-inst))))))
      (spans/spans-keydown! sp (js/KeyboardEvent. "keydown" #js {:key "ArrowDown" :shiftKey true :cancelable true}) :e1)
      (is (= {:id :e1 :track :mon :start 15.0 :end 30.0} (first (:spans (store/store-get (:store sp-inst))))))
      (spans/spans-keydown! sp (js/KeyboardEvent. "keydown" #js {:key "ArrowRight" :cancelable true}) :e1)
      (is (= :tue (:track (first (:spans (store/store-get (:store sp-inst)))))))

      ;; Swipe actions show/close & attrs
      (is (true? (swipe/swipe-show! sw :r1 :end {:focus? true})))
      (is (= {:key :r1 :side :end} (swipe/swipe-open sw)))
      (is (= -80.0 (swipe/swipe-offset sw (store/store-get (:store sw-inst)) :r1)))
      (is (nil? (:inert (swipe/swipe-actions-attrs sw (store/store-get (:store sw-inst)) :r1 :end))))
      (swipe/swipe-close! sw)
      (is (nil? (swipe/swipe-open sw)))

      ;; Preview show + Enter chooses
      (is (true? (preview/preview-show! pr :serif {:reason :list-navigation})))
      (is (= :serif (:preview (store/store-get (:store pr-inst)))))
      (is (true? (preview/preview-keydown! pr (js/KeyboardEvent. "keydown" #js {:key "Enter" :cancelable true}) :sans)))
      (is (= :serif @chosen))
      (is (nil? (:preview (store/store-get (:store pr-inst)))))

      ;; Connect keyboard flow: start :out, ArrowRight -> :in, Enter commits
      (is (true? (connect/connect-start! cn :out)))
      (is (= :source (connect/connect-role cn (store/store-get (:store cn-inst)) :out)))
      (is (= :candidate (connect/connect-role cn (store/store-get (:store cn-inst)) :in)))
      (connect/connect-keydown! cn (js/KeyboardEvent. "keydown" #js {:key "ArrowRight" :cancelable true}))
      (is (= :target (connect/connect-role cn (store/store-get (:store cn-inst)) :in)))
      (connect/connect-keydown! cn (js/KeyboardEvent. "keydown" #js {:key "Enter" :cancelable true}))
      (is (= [[:out :in]] @edges))
      (is (false? (connect/connect-active? cn)))
      (finally
        (dom/set-announcer! nil)
        (un-sw-row) (un-sw-act)
        (store/destroy-instance! m-inst)
        (store/destroy-instance! rz-inst)
        (store/destroy-instance! sp-inst)
        (store/destroy-instance! sw-inst)
        (store/destroy-instance! pr-inst)
        (store/destroy-instance! cn-inst)
        (.remove host)))))
