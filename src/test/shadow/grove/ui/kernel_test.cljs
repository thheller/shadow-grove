(ns shadow.grove.ui.kernel-test
  "Pure CLJS kernel tests for `shadow.grove.ui` (no browser DOM globals required;
   runs in both Node `:node-test` and Chromium `:test`).
   Covers WAI-ARIA role contracts across all 14 primitives, pure math algorithms,
   defclass Store/Instance semantics, change/commit/cancellation, ID aliasing, and compose-slot."
  (:require
    [cljs.test :refer (deftest is testing)]
    [shadow.grove.ui.math :as math]
    [shadow.grove.ui.primitives.collapsible :as collapsible]
    [shadow.grove.ui.primitives.dialog :as dialog]
    [shadow.grove.ui.primitives.number-input :as number-input]
    [shadow.grove.ui.primitives.popover :as popover]
    [shadow.grove.ui.primitives.segmented-control :as segmented]
    [shadow.grove.ui.primitives.select :as select]
    [shadow.grove.ui.primitives.slider :as slider]
    [shadow.grove.ui.primitives.switch :as switch]
    [shadow.grove.ui.primitives.tabs :as tabs]
    [shadow.grove.ui.primitives.toast :as toast]
    [shadow.grove.ui.protocols :as p]
    [shadow.grove.ui.roles :as roles]
    [shadow.grove.ui.store :as store]))

;; ============================================================================
;; 1. WAI-ARIA Role Ontology & All 14 Primitive Contracts
;; ============================================================================

(deftest roles-slot-definition-checks-test
  (testing "valid switch slot emits zero warnings"
    (is (empty?
          (roles/check-slot-definition "switch" :root
            {:role "switch"
             :focus :tab-stop
             :press (fn [_ _])}))))

  (testing "unknown role emits :unknown-role warning"
    (let [warns (roles/check-slot-definition "foo" :root {:role "not-a-role"})]
      (is (some #(= :unknown-role (:type %)) warns))))

  (testing "focusable, pressable, and keyed roles flag missing declarations"
    (let [warns (roles/check-slot-definition "bad-slider" :thumb {:role "slider"})]
      (is (some #(= :missing-focus (:type %)) warns))
      (is (some #(= :missing-keys (:type %)) warns)))
    (let [warns (roles/check-slot-definition "bad-tab" :tab {:role "tab" :focus :roving})]
      (is (some #(= :missing-press (:type %)) warns))))

  (testing "exemptions {:none \"why\"} satisfy role requirements cleanly"
    (is (empty?
          (roles/check-slot-definition "tablist" :list
            {:role "tablist"
             :keys {:none "handled by roving focus on :tab"}}))))

  (testing ":keys without :on {:keydown ...} warns"
    (let [warns (roles/check-slot-definition "spin" :input
                  {:role "spinbutton" :focus :native :keys [:ArrowUp]})]
      (is (some #(= :keys-without-keydown (:type %)) warns))))

  (testing "dynamic :role fn requires exhaustive :roles vector"
    (let [warns (roles/check-slot-definition "dyn" :item {:role (fn [_ _] "status")})]
      (is (some #(= :missing-roles (:type %)) warns)))
    (is (empty?
          (roles/check-slot-definition "dyn" :item
            {:role (fn [_ _] "status") :roles ["status" "alert"]})))))

(deftest roles-slot-attrs-checks-test
  (testing "required ARIA state attributes are checked across merged attrs + live"
    (is (empty? (roles/check-slot-attrs "switch" :root "switch" {:aria-checked "false"} {})))
    (let [warns (roles/check-slot-attrs "switch" :root "switch" {} {})]
      (is (some #(and (= :missing-required-aria (:type %)) (= :aria-checked (:attr %))) warns))))

  (testing "disallowed role-restricted ARIA attributes warn"
    (let [warns (roles/check-slot-attrs "panel" :panel "tabpanel" {:aria-checked "true"} {})]
      (is (some #(and (= :disallowed-aria (:type %)) (= :aria-checked (:attr %))) warns))))

  (testing "native range input exempts aria-valuenow on slider"
    (is (empty? (roles/check-slot-attrs "slider" :input "slider" {:type "range"} {})))))

(deftest all-primitives-role-contracts-test
  (let [prims [switch/primitive
               segmented/primitive
               tabs/primitive
               collapsible/primitive
               collapsible/accordion-primitive
               slider/primitive
               number-input/primitive
               dialog/primitive
               dialog/alert-primitive
               dialog/drawer-primitive
               popover/primitive
               popover/tooltip-primitive
               select/primitive
               toast/viewport-primitive]]
    (is (= 14 (count prims)))
    (doseq [pr prims]
      (is (empty? (:role-warnings pr))
          (str "Expected 0 ARIA warnings on " (:name pr) ", got: " (pr-str (:role-warnings pr)))))))

;; ============================================================================
;; 2. Pure CLJS Math & Algorithms Tests
;; ============================================================================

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
        (is (= 142.0 (:y res)))))

    (testing "flips from bottom to top when near bottom edge of viewport"
      (let [res (math/compute-placement
                  {:x 200 :y 520 :width 120 :height 36}
                  {:width 200 :height 180}
                  vp
                  {:side :bottom :align :start :side-offset 6 :collision-padding 8})]
        (is (= :top (:side res)))
        (is (< (:y res) 520.0))))

    (testing "clamps horizontally inside viewport collision padding"
      (let [res (math/compute-placement
                  {:x 720 :y 100 :width 70 :height 36}
                  {:width 240 :height 120}
                  vp
                  {:side :bottom :align :start :collision-padding 8})]
        (is (<= (+ (:x res) 240.0) (- 800.0 8.0)))))))

;; ============================================================================
;; 3. CLJS defclass Store, Instance, Change/Commit & compose-slot Tests
;; ============================================================================

(deftest store-live-keys-and-selects-fanout-test
  (let [s (store/make-store {:value :a :highlighted :a :other 0} #{:highlighted})
        general-calls (atom 0)
        item-a-calls (atom 0)
        item-b-calls (atom 0)
        item-c-calls (atom 0)
        u0 (store/store-subscribe s (fn [_] (swap! general-calls inc)) {})
        ua (store/store-subscribe s (fn [_] (swap! item-a-calls inc)) {:value [:a] :highlighted [:a]})
        ub (store/store-subscribe s (fn [_] (swap! item-b-calls inc)) {:value [:b] :highlighted [:b]})
        uc (store/store-subscribe s (fn [_] (swap! item-c-calls inc)) {:value [:c] :highlighted [:c]})]
    (is (= 4 (store/store-listener-count s)))
    (is (= :a (:value @s)) "Store implements IDeref")

    (testing "live-only write bumps :writes but NOT :renders, and wakes ONLY affected O(1) items"
      (store/store-set! s {:highlighted :b})
      (is (= 0 (store/store-renders s)))
      (is (= 1 (store/store-writes s)))
      (is (= 1 @general-calls))
      (is (= 1 @item-a-calls) "item :a lost highlight")
      (is (= 1 @item-b-calls) "item :b gained highlight")
      (is (= 0 @item-c-calls) "unrelated item :c was NOT notified!"))

    (testing "equal write is a complete no-op"
      (is (nil? (store/store-set! s {:highlighted :b})))
      (is (= 1 (store/store-writes s))))

    (testing "non-live key bumps :renders and wakes general + relevant select items"
      (store/store-set! s {:value :c})
      (is (= 1 (store/store-renders s)))
      (is (= 2 @item-a-calls) "item :a lost :value")
      (is (= 1 @item-b-calls) "item :b unaffected by :value :a -> :c")
      (is (= 1 @item-c-calls) "item :c gained :value"))

    (testing "unsubscribing cleans up listeners & select-index cleanly"
      (u0) (ua) (ub) (uc)
      (is (= 0 (store/store-listener-count s))))))

(deftest primitive-change-cancel-controlled-and-aliasing-test
  (let [demo-prim (store/define-primitive
                    {:name :demo
                     :controlled #{:value}
                     :live #{:highlighted}
                     :state (fn [opts]
                              {:value (if (contains? opts :value) (:value opts) (:default-value opts :a))
                               :highlighted nil})
                     :sync (fn [_state opts]
                             (when (contains? opts :value)
                               {:value (:value opts)}))
                     :api (fn [{:keys [change commit]}]
                            {:set-val! (fn [v d] (change :value v d))
                             :commit-val! (fn [v d] (commit :value v d))})
                     :slots
                     {:trigger {:attrs (fn [_ {:keys [id]}]
                                         {:id (str id "-trig")
                                          :aria-controls (str id "-panel")
                                          :aria-label "Default trigger label"})}
                      :panel {:attrs (fn [_ {:keys [id]}]
                                       {:id (str id "-panel")
                                        :aria-labelledby (str id "-trig")})}}})]

    (testing "uncontrolled change passes :env first and updates store unless canceled"
      (let [events (atom [])
            fake-env {:runtime :test-env}
            inst (store/create-instance demo-prim
                   {:default-value :a
                    :on-value-change (fn [env v details]
                                       (swap! events conj [env v (:reason details)])
                                       (when (= v :forbidden)
                                         (let [cancel! (:cancel! details)] (cancel!))))
                    :on-value-commit (fn [env v details]
                                       (swap! events conj [:commit env v (:reason details)]))}
                   {:env fake-env})
            set-val! (:set-val! (:api inst))
            commit-val! (:commit-val! (:api inst))]
        (is (true? (set-val! :b {:reason :press})))
        (is (= :b (:value @(:store inst))))
        (commit-val! :b {:reason :drag-end})
        (is (false? (set-val! :forbidden {:reason :press})))
        (is (= :b (:value @(:store inst))) "canceled change did not write store")
        (is (= [[fake-env :b :press]
                [:commit fake-env :b :drag-end]
                [fake-env :forbidden :press]]
               @events))
        (store/destroy-instance! inst)))

    (testing "controlled mode fires callback without mutating store until sync-options!"
      (let [seen (atom nil)
            inst (store/create-instance demo-prim
                   {:value :a
                    :on-value-change (fn [_env v _] (reset! seen v))}
                   {})
            set-val! (:set-val! (:api inst))]
        (set-val! :b {:reason :press})
        (is (= :b @seen))
        (is (= :a (:value @(:store inst))) "controlled store stays at :a until synced")
        (store/sync-options! inst {:value :b :on-value-change (fn [_env v _] (reset! seen v))})
        (is (= :b (:value @(:store inst))))
        (store/destroy-instance! inst)))

    (testing "sync-dynamic-options! merges dynamic keys over static :base-opts from ref init"
      (let [seen (atom [])
            inst (store/create-instance demo-prim
                   {:on-value-change (fn [_env v _] (swap! seen conj v))}
                   {})
            set-val! (:set-val! (:api inst))]
        (store/sync-dynamic-options! inst {:value :a})
        (is (= :a (:value @(:store inst))))
        (set-val! :b {:reason :press})
        (is (= [:b] @seen) "static :on-value-change from :base-opts preserved")
        (is (= :a (:value @(:store inst))) "dynamic :value made instance controlled")
        (store/sync-dynamic-options! inst {:value :b})
        (is (= :b (:value @(:store inst))))
        (store/destroy-instance! inst)))

    (testing "nested reentrant change supersedes outer ask without clobbering"
      (let [inst-ref (atom nil)
            inst (store/create-instance demo-prim
                   {:default-value :a
                    :on-value-change (fn [_env v _]
                                       (when (= v :b)
                                         (let [set-inner! (:set-val! (:api @inst-ref))]
                                           (set-inner! :c {:reason :imperative}))))}
                   {})
            _ (reset! inst-ref inst)
            set-val! (:set-val! (:api inst))]
        (set-val! :b {:reason :press})
        (is (= :c (:value @(:store inst))) "nested ask :c wins over outer :b")
        (store/destroy-instance! inst)))

    (testing "Explicit :dom-id rewrites IDREF attributes and author-owned attributes yield"
      (let [inst (store/create-instance demo-prim {:id "demo-1"} {})
            pk (store/register-part! inst :panel {:dom-id "my-custom-panel"} nil)]
        (is (= "my-custom-panel" (:id (store/part-attrs inst :panel {:dom-id "my-custom-panel"} nil))))
        (let [trig-attrs (store/part-attrs inst :trigger {} #(= % :aria-label))]
          (is (= "my-custom-panel" (:aria-controls trig-attrs)))
          (is (not (contains? trig-attrs :aria-label))))
        (store/unregister-part! inst pk nil)
        (is (= "demo-1-panel" (:aria-controls (store/part-attrs inst :trigger {} nil))))
        (store/destroy-instance! inst)))

    (testing "Grove event-map callbacks route through :emit-event and Instance implements IPrimitiveHandle"
      (let [emitted (atom [])
            inst (store/create-instance demo-prim
                   {:default-value :a
                    :on-value-change {:e :demo/changed! :id 42}
                    :on-value-commit :demo/committed!}
                   {:emit-event (fn [ev-spec payload _dom-ev]
                                  (swap! emitted conj [ev-spec (:value payload) (:reason payload)]))})
            set-val! (:set-val! (:api inst))
            commit-val! (:commit-val! (:api inst))]
        (is (satisfies? p/IPrimitiveHandle inst))
        (is (identical? inst (p/-unwrap-instance inst)))
        (set-val! :b {:reason :press})
        (commit-val! :b {:reason :drag-end})
        (is (= [[{:e :demo/changed! :id 42} :b :press]
                [:demo/committed! :b :drag-end]]
               @emitted))
        (store/destroy-instance! inst)))))

(defn make-fake-key-event [key-str]
  (let [ev #js {:key key-str :defaultPrevented false}]
    (set! (.-preventDefault ev) (fn [] (set! (.-defaultPrevented ev) true)))
    ev))

(deftest compose-slot-combinator-test
  (testing "merges :attrs, :live, :state, :selects and supports nil overrides/removals"
    (let [base {:role "dialog"
                :attrs (fn [st _] {:id "base-id" :aria-modal "true" :data-base (:x st)})
                :live (fn [st _] {:data-a (:a st)})
                :state (fn [st _] {:open? (:open? st)})
                :selects {:value [:a] :highlighted (fn [pctx] [(:key pctx)])}
                :press (fn [_ _] :base-press)}
          ext {:role nil
               :press nil
               :attrs (fn [_ _] {:aria-modal nil :data-extra "yes"})
               :live (fn [st _] {:data-b (:b st)})
               :state (fn [_ _] {:extra? true})
               :selects {:value [:b :a] :highlighted [:extra] :other [:c]}}
          merged (store/compose-slot base nil ext)
          attrs-fn (:attrs merged)
          live-fn (:live merged)
          state-fn (:state merged)
          sel-hi (get-in merged [:selects :highlighted])]
      (is (not (contains? merged :role)))
      (is (not (contains? merged :press)))
      (is (= {:id "base-id" :aria-modal nil :data-base 1 :data-extra "yes"}
             (attrs-fn {:x 1} {})))
      (is (= {:data-a 10 :data-b 20} (live-fn {:a 10 :b 20} {})))
      (is (= {:open? true :extra? true} (state-fn {:open? true} {})))
      (is (= [:a :b] (get-in merged [:selects :value])))
      (is (= [:k1 :extra] (sel-hi {:key :k1})))
      (is (= [:c] (get-in merged [:selects :other])))))

  (testing "chains :on handlers respecting defaultPrevented and removes nil handlers"
    (let [log (atom [])
          a {:on {:keydown (fn [^js e _]
                             (swap! log conj [:a (.-key e)])
                             (when (= "Escape" (.-key e))
                               (.preventDefault e)))
                  :click (fn [_ _] (swap! log conj :click-a))}}
          b {:on {:keydown (fn [^js e _] (swap! log conj [:b (.-key e)]))
                  :click nil}}
          merged (store/compose-slot a b)
          kd (get-in merged [:on :keydown])]
      (is (nil? (get-in merged [:on :click])))
      (kd (make-fake-key-event "Enter") {})
      (kd (make-fake-key-event "Escape") {})
      (is (= [[:a "Enter"] [:b "Enter"] [:a "Escape"]] @log))))

  (testing "chains :bind effects with reverse (LIFO) cleanup order"
    (let [log (atom [])
          a {:bind (fn [el _]
                     (swap! log conj [:mount-a el])
                     (fn [] (swap! log conj :unmount-a)))}
          b {:bind (fn [el _]
                     (swap! log conj [:mount-b el])
                     (fn [] (swap! log conj :unmount-b)))}
          merged (store/compose-slot a b)
          bind-fn (:bind merged)
          cleanup (bind-fn :el-1 {})]
      (cleanup)
      (is (= [[:mount-a :el-1] [:mount-b :el-1] :unmount-b :unmount-a] @log)))))
