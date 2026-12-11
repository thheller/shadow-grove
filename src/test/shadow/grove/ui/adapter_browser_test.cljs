(ns shadow.grove.ui.adapter-browser-test
  "Browser integration tests for the Shadow-Grove UI adapter (`ui/sync!`, lifecycle,
   non-bubbling/cancelable events, multi-channel `:ui/parts`, author attrs/IDs, and DOM visibility)."
  (:require
    [cljs.test :as t :refer (deftest is)]
    [shadow.grove :as sg :refer (defc deftx <<)]
    [shadow.grove.devtools.protocols :as devp]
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

(def dup-probe-prim
  (store/define-primitive
    {:name ::dup-probe
     :state (fn [_] {:ok true})
     :slots {:root {:bind (fn [el {:keys [id props]}]
                            (let [log (:log props)]
                              (swap! log conj [:bind id (.-isConnected el)])
                              #(swap! log conj [:unbind id])))}}}))

(defc ui-dup-a [events]
  (ref p (ui/use dup-probe-prim {:id "shared-id"}))
  (render (<< [:div {:data-test "dup-a" :ui/part [p :root {:log events}]}])))

(defc ui-dup-b [events]
  (ref p (ui/use dup-probe-prim {:id "shared-id"}))
  (render (<< [:div {:data-test "dup-b" :ui/part [p :root {:log events}]}])))

(defc ui-dup-pair [show-b? events]
  (bind b? (sg/watch show-b?))
  (render (<< [:div (ui-dup-a events) (when b? (ui-dup-b events))])))

(deftest duplicate-explicit-id-phase2-isolation-test
  (let [events (atom [])
        show-b? (atom true)
        {:keys [unmount!]} (mount-test! (ui-dup-pair show-b? events))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           (is (= [[:bind "shared-id" true] [:bind "shared-id" true]] @events)
               "both duplicate-id instances bound independently")
           (reset! events [])
           (reset! show-b? false))
         (fn []
           (is (= [[:unbind "shared-id"]] @events)
               "destroying second instance only unbinds second instance"))]))))

(def suspense-probe-prim
  (store/define-primitive
    {:name ::suspense-probe
     :state (fn [_] {})
     :slots {:root {:bind (fn [^js el {:keys [props]}]
                            (let [events (:events props)]
                              (swap! events conj {:connected? (.-isConnected el)})
                              #(swap! events conj :unbound)))}}}))

(defc ui-suspense-part [events]
  (ref p (ui/use suspense-probe-prim))
  (render (<< [:div {:data-test "suspense-part" :ui/part [p :root {:events events}]} "Ready Part"])))

(defc ui-suspense-gate [ready?]
  (bind ok? (sg/watch ready?))
  (hook (when-not ok? (sg/suspend!)))
  (render (<< [:span {:data-test "suspense-done"} "Loaded"])))

(defc ui-suspense-host [ready? events]
  (render
    (<< [:div
         (sg/suspense {:fallback (<< [:span {:data-test "suspense-fb"} "Loading"])}
           (<< [:div (ui-suspense-part events) (ui-suspense-gate ready?)]))])))

(deftest suspense-offscreen-phase2-gating-test
  (let [ready? (atom false)
        events (atom [])
        {:keys [q unmount!]} (mount-test! (ui-suspense-host ready? events))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           (is (some? (q "[data-test='suspense-fb']")) "suspense fallback is visible")
           (is (empty? @events) ":bind must NOT run while offscreen/suspended")
           (reset! ready? true)
           (wait-ms 40))
         (fn []
           (is (nil? (q "[data-test='suspense-fb']")))
           (is (some? (q "[data-test='suspense-done']")))
           (is (= [{:connected? true}] @events)
               ":bind runs once unsuspended & inserted into DOM with isConnected=true"))]))))

(defc ui-wp-child [item mounts]
  (render
    (swap! mounts conj item)
    (<< [:span {:data-test "wp-item"} (str item)])))

(defc ui-wp-host [state-ref mounts]
  (ref dlg (ui/use dialog/primitive))
  (ref static-dlg (ui/use dialog/primitive))
  (bind {:keys [open? item]} (sg/watch state-ref))
  (hook (ui/sync! dlg {:open? open?}))
  (hook (ui/sync! static-dlg {:open? open?}))
  (render
    (<< [:div
         (ui/when-present [dlg :content]
           (<< [:div {:data-test "wp-content" :ui/part [dlg :content]}
                (ui-wp-child item mounts)]))
         (ui/when-present [static-dlg :content]
           (<< [:div {:data-test "wp-static" :ui/part [static-dlg :content]} "Static"]))])))

(deftest when-present-no-stale-mount-static-reconcile-and-snapshot-test
  (let [state-ref (atom {:open? false :item nil})
        mounts (atom [])
        {:keys [q ^js host unmount!]} (mount-test! (ui-wp-host state-ref mounts))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           (is (nil? (q "[data-test='wp-content']")))
           (is (nil? (q "[data-test='wp-static']")))
           (is (empty? @mounts))
           ;; Verify WhenPresentNode extends ISnapshot under goog.DEBUG
           (let [comp-node (-> host .-sg$root .-root .-node)
                 frag-node (-> comp-node .-root .-node)
                 wp-node (some #(when (instance? ui/WhenPresentNode %) %) (array-seq (.-exports frag-node)))]
             (is (some? wp-node))
             (is (satisfies? devp/ISnapshot wp-node))
             (is (= {:type `ui/WhenPresentNode :slot :content :present? false :children []}
                    (devp/snapshot wp-node {}))))
           (swap! state-ref assoc :open? true :item :ready))
         (fn []
           (is (some? (q "[data-test='wp-content']")))
           (is (some? (q "[data-test='wp-static']")) "static when-present body still mounts via after-render")
           (is (= [:ready] @mounts)
               "WhenPresentNode must NOT mount stale item nil before owner render"))]))))

(deftx multi-sync-tx! [tag]
  [tx-env {:keys [value]} _]
  (-> tx-env
      (assoc-in [:ui :last-tag] tag)
      (assoc-in [:ui :checked?] value)))

(defc ui-multi-sync-switch [tag-ref]
  (ref sw (ui/use switch/primitive))
  (bind tag (sg/watch tag-ref))
  (bind checked? (sg/kv-lookup :ui :checked?))
  (hook (ui/sync! sw {:checked? checked?}))
  (hook (ui/sync! sw {:on-checked-change (multi-sync-tx! tag)}))
  (render
    (<< [:button {:data-test "multi-sync-btn" :ui/part [sw :root]} "Toggle"])))

(deftest cumulative-multi-slot-sync-and-deftx-option-test
  (let [tag-ref (atom :alpha)
        {:keys [rt-ref q unmount!]} (mount-test! {:ui {:checked? false :last-tag nil}} (ui-multi-sync-switch tag-ref))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           (.click (q "[data-test='multi-sync-btn']")))
         (fn []
           (is (= true (get-in @rt-ref [::sg/kv :ui :checked?])))
           (is (= :alpha (get-in @rt-ref [::sg/kv :ui :last-tag])))
           (is (= "true" (.getAttribute (q "[data-test='multi-sync-btn']") "aria-checked")))
           ;; Updating only tag re-runs the callback hook without clobbering :checked?
           (reset! tag-ref :beta))
         (fn []
           (is (= "true" (.getAttribute (q "[data-test='multi-sync-btn']") "aria-checked"))
               "re-running second ui/sync! hook preserves :checked? from first hook")
           (.click (q "[data-test='multi-sync-btn']")))
         (fn []
           (is (= false (get-in @rt-ref [::sg/kv :ui :checked?])))
           (is (= :beta (get-in @rt-ref [::sg/kv :ui :last-tag])))
           (is (= "false" (.getAttribute (q "[data-test='multi-sync-btn']") "aria-checked"))))]))))

(deftx direct-tx-switch! []
  [tx-env {:keys [value reason source]} _]
  (assoc-in tx-env [:ui :last-switch] {:value value :reason reason :source source}))

(defc ui-direct-tx-switch []
  (ref sw (ui/use switch/primitive {:on-checked-change (direct-tx-switch!)}))
  (bind last-sw (sg/kv-lookup :ui :last-switch))
  (render
    (<< [:div
         [:button {:data-test "direct-tx-btn" :ui/part [sw :root]} "Switch"]
         [:span {:data-test "direct-tx-val"} (pr-str last-sw)]])))

(deftest direct-deftx-option-and-dom-untrack-input-test
  (let [{:keys [rt-ref q unmount!]} (mount-test! {:ui {:last-switch nil}} (ui-direct-tx-switch))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           (.click (q "[data-test='direct-tx-btn']")))
         (fn []
           (let [recorded (get-in @rt-ref [::sg/kv :ui :last-switch])]
             (is (true? (:value recorded)))
             (is (= :press (:reason recorded)))
             (is (keyword? (:source recorded))))
           (dom/untrack-input!)
           (is (false? (:installed? @dom/modality-state)))
           (dom/track-input!)
           (is (true? (:installed? @dom/modality-state))))]))))

(defn- track-el-bind! [el log-atom tag]
  (swap! log-atom conj [:mount tag (.-isConnected el)])
  (fn []
    (swap! log-atom conj [:unmount tag])))

(defc ui-element-bind-harness [state-ref log-atom]
  (bind {:keys [tag count extra?]} (sg/watch state-ref))
  (render
    (<< [:div
         [:span {:data-test "eb-count"} (str count)]
         [:div {:data-test "eb-single"
                :ui/bind [track-el-bind! log-atom tag]}]
         [:div {:data-test "eb-multi"
                :ui/binds [(when true [track-el-bind! log-atom :a])
                           (when extra? [track-el-bind! log-atom :b])]}]])))

(deftest ui-bind-and-binds-lifecycle-test
  (let [state-ref (atom {:tag :first :count 0 :extra? false})
        log-atom (atom [])
        {:keys [q unmount!]} (mount-test! (ui-element-bind-harness state-ref log-atom))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           (is (= [[:mount :first true] [:mount :a true]] @log-atom)
               ":ui/bind and :ui/binds mount in Phase 2 after DOM insertion")
           ;; Unrelated re-render does NOT re-bind equal specs
           (swap! state-ref update :count inc))
         (fn []
           (is (= "1" (.-textContent (q "[data-test='eb-count']"))))
           (is (= [[:mount :first true] [:mount :a true]] @log-atom)
               "equal bind specs skip teardown/rebind across re-renders")
           ;; Changing spec tears down old and binds new; adding :b to :ui/binds keeps :a intact
           (swap! state-ref assoc :tag :second :extra? true))
         (fn []
           (is (= [[:mount :first true]
                   [:mount :a true]
                   [:unmount :first]
                   [:mount :second true]
                   [:mount :b true]]
                  @log-atom))
           (unmount!))
         (fn []
           (is (= #{:first :second :a :b}
                  (set (keep (fn [[op tag]] (when (= op :unmount) tag)) @log-atom)))
               "unmounting component runs every :ui/bind and :ui/binds cleanup"))]))))

(deftest button-type-strip-link-role-and-aria-label-precedence-test
  (let [^js host (js/document.createElement "div")
        ^js div-el (js/document.createElement "div")
        ^js btn-el (js/document.createElement "button")
        ^js link-role-el (js/document.createElement "span")
        ^js labeled-el (js/document.createElement "div")]
    (.setAttribute link-role-el "role" "link")
    (.setAttribute labeled-el "aria-label" "Explicit author label")
    (.append host div-el btn-el link-role-el labeled-el)
    (.append (.-body js/document) host)
    (try
      ;; 1. Button :type is stripped from non-button elements (<div>), preserved on <button>
      (dom/apply-attrs! div-el {:type "button" :role "button"} :ch1)
      (dom/apply-attrs! btn-el {:type "button"} :ch1)
      (is (nil? (.getAttribute div-el "type")) "type=button dropped from <div>")
      (is (= "button" (.getAttribute btn-el "type")) "type=button preserved on <button>")

      ;; 2. [role=link] without href classifies as :link (not :other)
      (is (= :link (dom/button-element link-role-el)))

      ;; 3. Author aria-label supersedes primitive-generated aria-labelledby
      (dom/apply-attrs! labeled-el {:aria-labelledby "dialog-1-title" :role "dialog"} :ch1)
      (is (= "Explicit author label" (.getAttribute labeled-el "aria-label")))
      (is (nil? (.getAttribute labeled-el "aria-labelledby"))
          "generated aria-labelledby suppressed when element has non-blank authored aria-label")

      ;; 4. Non-native :press ignores child keydown and repeated Enter, synthesizes click with :keyboard source
      (let [presses (atom [])
            ^js child-inp (js/document.createElement "input")]
        (.append div-el child-inp)
        (let [off (ui/attach-press-listeners! div-el
                    (fn [^js e]
                      (swap! presses conj (dom/source-of e))))]
          ;; Enter inside child <input> does not fire parent's :press
          (.dispatchEvent child-inp (js/KeyboardEvent. "keydown" #js {:key "Enter" :bubbles true :cancelable true}))
          (is (empty? @presses) "child input Enter must not trigger parent non-native :press")
          ;; Repeated Enter ignored
          (.dispatchEvent div-el (js/KeyboardEvent. "keydown" #js {:key "Enter" :repeat true :bubbles true :cancelable true}))
          (is (empty? @presses) "repeated Enter ignored")
          ;; Non-repeated Enter synthesizes click with :keyboard source
          (.dispatchEvent div-el (js/KeyboardEvent. "keydown" #js {:key "Enter" :bubbles true :cancelable true}))
          (is (= [:keyboard] @presses))
          (off)))
      (finally
        (dom/release-attrs! div-el :ch1)
        (dom/release-attrs! btn-el :ch1)
        (dom/release-attrs! labeled-el :ch1)
        (.remove host)))))
