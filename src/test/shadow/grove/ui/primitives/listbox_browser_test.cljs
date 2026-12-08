(ns shadow.grove.ui.primitives.listbox-browser-test
  "Browser integration tests for standalone Listbox (virtual/roving focus, multi-select, disabled, Ctrl+A)."
  (:require
    [cljs.test :as t :refer (deftest is)]
    [shadow.grove :as sg :refer (defc <<)]
    [shadow.grove.ui.test-helpers :refer (wait-ms mount-test! run-steps! dispatch-key! dispatch-focus-event!)]
    [shadow.grove.ui :as ui]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.primitives.listbox :as listbox]
    [shadow.grove.ui.store :as store]))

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
