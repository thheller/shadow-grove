(ns shadow.grove.ui.primitives.disclosure-browser-test
  "Browser integration tests for Collapsible, Accordion, and Tabs."
  (:require
    [cljs.test :as t :refer (deftest is)]
    [shadow.grove :as sg :refer (defc <<)]
    [shadow.grove.ui.test-helpers :refer (wait-ms mount-test! run-steps!)]
    [shadow.grove.ui :as ui]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.primitives.collapsible :as collapsible]
    [shadow.grove.ui.primitives.tabs :as tabs]))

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
