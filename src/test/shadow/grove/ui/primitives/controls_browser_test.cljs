(ns shadow.grove.ui.primitives.controls-browser-test
  "Browser integration tests for Switch, Segmented Control, Checkbox, Toggle/Group, and Radio Group."
  (:require
    [cljs.test :as t :refer (deftest is)]
    [shadow.grove :as sg :refer (defc deftx <<)]
    [shadow.grove.ui.test-helpers :refer (wait-ms mount-test! run-steps! dispatch-key!)]
    [shadow.grove.ui :as ui]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.primitives.checkbox :as checkbox]
    [shadow.grove.ui.primitives.radio :as radio]
    [shadow.grove.ui.primitives.segmented-control :as segmented]
    [shadow.grove.ui.primitives.switch :as switch]
    [shadow.grove.ui.primitives.toggle :as toggle]))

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
