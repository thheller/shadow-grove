(ns shadow.grove.ui.adapter-browser-test
  "Browser integration tests for the Shadow-Grove UI adapter (`ui/sync!`, lifecycle,
   non-bubbling/cancelable events, multi-channel `:ui/parts`, author attrs/IDs, and DOM visibility)."
  (:require
    [cljs.test :as t :refer (deftest is)]
    [shadow.grove :as sg :refer (defc <<)]
    [shadow.grove.ui.test-helpers :refer (wait-ms mount-test! run-steps!)]
    [shadow.grove.ui :as ui]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.primitives.dialog :as dialog]
    [shadow.grove.ui.primitives.popover :as popover]
    [shadow.grove.ui.primitives.slider :as slider]
    [shadow.grove.ui.primitives.switch :as switch]
    [shadow.grove.ui.store :as store]))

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
