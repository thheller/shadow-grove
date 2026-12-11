(ns shadow.grove.ui.math-test
  "Pure CLJS tests for `shadow.grove.ui.math` algorithms
   (roving, snapping, selection, text/typeahead, placement, field key guard, and viewport math;
   runs in both Node `:node-test` and Chromium `:test`)."
  (:require
    [cljs.test :refer (deftest is testing)]
    [shadow.grove.ui.math :as math]))

(deftest roving-math-test
  (testing "step-for handles horizontal, vertical, both, and RTL mirroring"
    (is (= 1 (math/step-for "ArrowRight" :horizontal false)))
    (is (= -1 (math/step-for "ArrowRight" :horizontal true)))
    (is (= 1 (math/step-for "ArrowLeft" :horizontal true)))
    (is (nil? (math/step-for "ArrowDown" :horizontal false)))
    (is (= 1 (math/step-for "ArrowDown" :vertical false)))
    (is (= :first (math/step-for "Home" :horizontal false)))
    (is (= :last (math/step-for "End" :vertical false))))

  (testing "move-index handles wrapping loop vs clamped boundaries"
    (is (= 0 (math/move-index 2 1 3 true)))
    (is (= 2 (math/move-index 0 -1 3 true)))
    (is (= 2 (math/move-index 2 1 3 false)))
    (is (= 0 (math/move-index 0 -1 3 false)))
    (is (= 0 (math/move-index 2 :first 3 false)))
    (is (= 2 (math/move-index 0 :last 3 false))))

  (testing "roving-stop picks preferred > remembered > first enabled focusable"
    (let [items [{:key :a :disabled? true :focusable? true :preferred? false}
                 {:key :b :disabled? false :focusable? true :preferred? false}
                 {:key :c :disabled? false :focusable? true :preferred? true}]
          no-pref [{:key :a :disabled? true :focusable? true :preferred? false}
                   {:key :b :disabled? false :focusable? true :preferred? false}
                   {:key :c :disabled? false :focusable? true :preferred? false}]]
      (is (= :c (math/roving-stop items :b)))
      (is (= :b (math/roving-stop no-pref :b)))
      (is (= :b (math/roving-stop no-pref :a))))))

(deftest slider-and-number-math-test
  (testing "fractional snapping avoids floating-point drift (0.5 and 0.1 steps)"
    (is (= 21.5 (math/snap-value 21.48 16.0 28.0 0.5)))
    (is (= 16.0 (math/snap-value 10.0 16.0 28.0 0.5)))
    (is (= 28.0 (math/snap-value 35.0 16.0 28.0 0.5)))
    (is (= 0.3 (math/snap-value (+ 0.1 0.2) 0.0 1.0 0.1))))

  (testing "percent round-trip and formatting"
    (is (= 50.0 (math/value->percent 50 0 100)))
    (is (= 22.0 (math/percent->value 50 16.0 28.0 0.5)))
    (is (= "21.5" (math/format-number 21.5 (math/decimal-places 0.5))))
    (is (= "21.0" (math/format-number 21 (math/decimal-places 0.5))))))

(deftest selection-math-test
  (testing "toggle-key adds and removes preserving order"
    (is (= [:a :b :c] (math/toggle-key [:a :b] :c)))
    (is (= [:a :c] (math/toggle-key [:a :b :c] :b))))

  (testing "range-selection handles forward, backward, disabled skip, and additive mode"
    (let [order [:a :b :c :d :e]]
      (is (= [:b :c :d]
             (math/range-selection order :b [] :d {:additive? false})))
      (is (= [:a :b :c :d]
             (math/range-selection order :d [:a] :b {:additive? true})))
      (is (= [:b :d]
             (math/range-selection order :b [] :d {:additive? false :selectable? #(not= % :c)})))))

  (testing "toggle-all selects all or clears when all already selected"
    (is (= [:a :b :c] (math/toggle-all [:a] [:a :b :c])))
    (is (= [] (math/toggle-all [:a :b :c] [:a :b :c])))))

(deftest text-fuzzy-and-typeahead-test
  (testing "JS String.prototype.normalize diacritic folding and fuzzy matching"
    (is (= "resume" (math/fold-text "Résumé")))
    (is (= "cafe" (math/fold-text "Café")))
    (is (= "uber" (math/fold-text "Über")))
    (is (pos? (math/fuzzy-score "avt" "Audio Volume Track")))
    (is (nil? (math/fuzzy-score "xyz" "Audio Volume Track")))
    (is (true? (math/match-query :fuzzy "eq" "Audio Volume" ["eq" "mixer"]))))

  (testing "typeahead-scan wraps around and supports repeated first letter cycling"
    (let [labels ["Alpha" "Beta" "Bravo" "Charlie"]]
      (is (= 1 (math/typeahead-scan labels "b" 0)))
      (is (= 2 (math/typeahead-scan labels "b" 2)))
      (is (= 2 (math/typeahead-scan labels "br" 0)))
      (is (= -1 (math/typeahead-scan labels "z" 0))))))

(deftest placement-collision-math-test
  (let [vp {:x 0 :y 0 :width 800 :height 600}]
    (testing "fits cleanly on preferred bottom side"
      (let [res (math/compute-placement
                  {:x 200 :y 100 :width 120 :height 36}
                  {:width 200 :height 180}
                  vp
                  {:side :bottom :align :start :side-offset 6})]
        (is (= :bottom (:side res)))
        (is (= 200.0 (:x res)))
        (is (= 142.0 (:y res)))
        ;; Transform origin sits on anchor's bottom edge across the 6px side-offset (-6px from popup top)
        (is (= [0.0 -6.0] (:transform-origin res)))))

    (testing "flips from bottom to top when near bottom edge of viewport"
      (let [res (math/compute-placement
                  {:x 200 :y 520 :width 120 :height 36}
                  {:width 200 :height 180}
                  vp
                  {:side :bottom :align :start :side-offset 6 :collision-padding 8})]
        (is (= :top (:side res)))
        (is (< (:y res) 520.0))
        ;; Transform origin sits on anchor's top edge across the 6px side-offset (186px from popup top)
        (is (= [0.0 186.0] (:transform-origin res)))))

    (testing "clamps horizontally inside viewport collision padding"
      (let [res (math/compute-placement
                  {:x 720 :y 100 :width 70 :height 36}
                  {:width 240 :height 120}
                  vp
                  {:side :bottom :align :start :collision-padding 8})]
        (is (<= (+ (:x res) 240.0) (- 800.0 8.0)))))))

(deftest field-keeps-key-and-viewport-math-test
  (testing "field-keeps-key? protects caret navigation and releases at input boundaries"
    (is (true? (math/field-keeps-key? "Home" {:start 0 :end 0 :length 5 :rtl? false :uses-up-down? false})))
    (is (true? (math/field-keeps-key? "End" {:start 5 :end 5 :length 5 :rtl? false :uses-up-down? false})))
    (is (false? (math/field-keeps-key? "ArrowLeft" {:start 0 :end 0 :length 5 :rtl? false :uses-up-down? false})))
    (is (true? (math/field-keeps-key? "ArrowLeft" {:start 2 :end 2 :length 5 :rtl? false :uses-up-down? false})))
    (is (false? (math/field-keeps-key? "ArrowRight" {:start 5 :end 5 :length 5 :rtl? false :uses-up-down? false})))
    (is (true? (math/field-keeps-key? "ArrowRight" {:start 2 :end 2 :length 5 :rtl? false :uses-up-down? false})))
    (is (true? (math/field-keeps-key? "ArrowLeft" {:start 0 :end 3 :length 5 :rtl? false :uses-up-down? false})))
    (is (false? (math/field-keeps-key? "ArrowUp" {:start 0 :end 0 :length 5 :rtl? false :uses-up-down? false})))
    (is (true? (math/field-keeps-key? "ArrowUp" {:start 0 :end 0 :length 5 :rtl? false :uses-up-down? true})))
    ;; RTL flips backward/forward
    (is (false? (math/field-keeps-key? "ArrowRight" {:start 0 :end 0 :length 5 :rtl? true :uses-up-down? false})))
    (is (true? (math/field-keeps-key? "ArrowLeft" {:start 0 :end 0 :length 5 :rtl? true :uses-up-down? false}))))

  (testing "canvas viewport coordinate conversions, zoom-around-point, fit, and reveal"
    (let [box {:left 100.0 :top 50.0 :width 400.0 :height 200.0}
          vp {:x -40.0 :y -20.0 :zoom 2.0}
          pt (math/viewport-to-canvas vp box 200.0 150.0)
          back (math/viewport-to-screen vp box pt)
          vis (math/viewport-visible vp box)]
      (is (= {:x 70.0 :y 60.0} pt))
      (is (= {:x 200.0 :y 150.0} back))
      (is (= {:left 20.0 :top 10.0 :right 220.0 :bottom 110.0} vis))

      ;; Zooming around a client point preserves the canvas point beneath it
      (let [at {:x 260.0 :y 130.0}
            before (math/viewport-to-canvas vp box (:x at) (:y at))
            vp2 (math/viewport-zoom-to vp box 4.0 at 0.1 8.0)
            after (math/viewport-to-canvas vp2 box (:x at) (:y at))]
        (is (= 4.0 (:zoom vp2)))
        (is (< (js/Math.abs (- (:x before) (:x after))) 1e-6))
        (is (< (js/Math.abs (- (:y before) (:y after))) 1e-6)))

      ;; Fit centers a rect inside box with padding
      (let [fitted (math/viewport-fit box {:left 0 :top 0 :right 200 :bottom 100} {:padding 0 :max-zoom 4} 0.1 4)]
        (is (= 2.0 (:zoom fitted)))
        (is (= 0.0 (:x fitted)))
        (is (= 0.0 (:y fitted))))

      ;; Reveal computes minimal shift to bring an off-screen box into view
      (let [delta (math/viewport-reveal-delta {:x 0.0 :y 0.0 :zoom 1.0} box
                    {:left 450 :top 20 :right 500 :bottom 60} {:padding 10})]
        (is (= -110.0 (:dx delta)))
        (is (= 0.0 (:dy delta))))))

  (testing "bounded viewport clamping, normalized frame coordinates, and center-on-fraction"
    (let [box {:left 0.0 :top 0.0 :width 400.0 :height 200.0}]
      (is (= {:x 0.0 :y 0.0 :zoom 1.0}
             (math/viewport-clamp-bounds {:x -50.0 :y -50.0 :zoom 1.01} box 1.0 8.0 0.02)))
      (is (= {:x -400.0 :y -200.0 :zoom 2.0}
             (math/viewport-clamp-bounds {:x -999.0 :y -999.0 :zoom 2.0} box 1.0 8.0 0.02)))
      (is (= {:x 0.0 :y 0.0 :zoom 2.0}
             (math/viewport-clamp-bounds {:x 50.0 :y 50.0 :zoom 2.0} box 1.0 8.0 0.02)))

      (let [norm (math/viewport-normalized {:x -200.0 :y -100.0 :zoom 2.0} box)]
        (is (= 2.0 (:zoom norm)))
        (is (= 0.25 (:pan-x norm)))
        (is (= 0.25 (:pan-y norm)))
        (is (= 0.5 (:width norm)))
        (is (= 0.5 (:height norm)))
        (is (= 0.5 (:center-x norm)))
        (is (= 0.5 (:center-y norm))))

      (let [centered (math/viewport-center-on-fraction 2.0 box 0.5 0.5 1.0 8.0)]
        (is (= {:x -200.0 :y -100.0 :zoom 2.0} centered)))
      (let [clamped-corner (math/viewport-center-on-fraction 2.0 box 1.0 1.0 1.0 8.0)]
        (is (= {:x -400.0 :y -200.0 :zoom 2.0} clamped-corner))))))
