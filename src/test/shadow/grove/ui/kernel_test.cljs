(ns shadow.grove.ui.kernel-test
  "Pure CLJS kernel tests for `shadow.grove.ui` (no browser DOM globals required;
   runs in both Node `:node-test` and Chromium `:test`).
   Covers WAI-ARIA role contracts across all 14 primitives, pure math algorithms,
   defclass Store/Instance semantics, change/commit/cancellation, ID aliasing, and compose-slot."
  (:require
    [cljs.test :refer (deftest is testing)]
    [shadow.grove.ui.math :as math]
    [shadow.grove.ui.primitives.autocomplete :as autocomplete]
    [shadow.grove.ui.primitives.button :as button]
    [shadow.grove.ui.primitives.checkbox :as checkbox]
    [shadow.grove.ui.primitives.collapsible :as collapsible]
    [shadow.grove.ui.primitives.combobox :as combobox]
    [shadow.grove.ui.primitives.dialog :as dialog]
    [shadow.grove.ui.primitives.field :as field]
    [shadow.grove.ui.primitives.listbox :as listbox]
    [shadow.grove.ui.primitives.number-input :as number-input]
    [shadow.grove.ui.primitives.popover :as popover]
    [shadow.grove.ui.primitives.radio :as radio]
    [shadow.grove.ui.primitives.segmented-control :as segmented]
    [shadow.grove.ui.primitives.select :as select]
    [shadow.grove.ui.primitives.slider :as slider]
    [shadow.grove.ui.primitives.switch :as switch]
    [shadow.grove.ui.primitives.tabs :as tabs]
    [shadow.grove.ui.primitives.toast :as toast]
    [shadow.grove.ui.primitives.toggle :as toggle]
    [shadow.grove.ui.primitives.toolbar :as toolbar]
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
               toast/viewport-primitive
               checkbox/primitive
               checkbox/group-primitive
               toggle/primitive
               toggle/group-primitive
               radio/primitive
               listbox/primitive
               combobox/primitive
               autocomplete/primitive
               field/primitive
               field/fieldset-primitive
               button/primitive
               toolbar/primitive]]
    (is (= 26 (count prims)))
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

;; ============================================================================
;; 4. Newly Ported Primitive Kernel & State Semantics Tests
;; ============================================================================

(deftest checkbox-and-group-kernel-test
  (testing "pure group-checked and order-values helpers"
    (is (false? (checkbox/group-checked [] [:a :b :c])))
    (is (= :indeterminate (checkbox/group-checked [:b] [:a :b :c])))
    (is (true? (checkbox/group-checked [:c :a :b] [:a :b :c])))
    (is (false? (checkbox/group-checked [:a] [])))
    (is (= [:a :c :extra] (checkbox/order-values [:c :a :extra :a] [:a :b :c]))))

  (testing "standalone checkbox tri-state toggle (:indeterminate -> true) and cancelation"
    (let [events (atom [])
          inst (store/create-instance checkbox/primitive
                 {:default-checked? :indeterminate
                  :on-checked-change (fn [_ v details]
                                       (swap! events conj [v (:reason details)])
                                       (when (= v false)
                                         ((:cancel! details))))}
                 {})
          api (:api inst)]
      (is (= :indeterminate (p/-checked? api)))
      (is (= "mixed" (:aria-checked (store/part-attrs inst :root {} nil))))
      (is (true? (store/part-present? inst :indicator {})))
      ;; Toggling from :indeterminate transitions to true (not false)
      (is (true? (p/-toggle-checked! api {:reason :press})))
      (is (true? (p/-checked? api)))
      (is (= "true" (:aria-checked (store/part-attrs inst :root {} nil))))
      ;; Toggling to false is vetoed by :cancel!
      (is (false? (p/-toggle-checked! api {:reason :press})))
      (is (true? (p/-checked? api)))
      (is (= [[true :press] [false :press]] @events))
      (store/destroy-instance! inst)))

  (testing "disabled and read-only checkboxes block toggles and expose expected ARIA attrs"
    (let [ro-inst (store/create-instance checkbox/primitive {:default-checked? false :read-only? true} {})
          dis-inst (store/create-instance checkbox/primitive {:default-checked? true :disabled? true} {})]
      (is (= "true" (:aria-readonly (store/part-attrs ro-inst :root {} nil))))
      (is (nil? (p/-toggle-checked! (:api ro-inst) {:reason :press})))
      (is (false? (p/-checked? (:api ro-inst))))
      (is (= "true" (:aria-disabled (store/part-attrs dis-inst :root {} nil))))
      (is (true? (:disabled (store/part-attrs dis-inst :root {} nil))))
      (is (nil? (p/-toggle-checked! (:api dis-inst) {:reason :press})))
      (is (true? (p/-checked? (:api dis-inst))))
      (store/destroy-instance! ro-inst)
      (store/destroy-instance! dis-inst)))

  (testing "checkbox group + parent/child synchronization with :all-values"
    (let [grp (store/create-instance checkbox/group-primitive
                {:default-value [:b]
                 :all-values [:a :b :c]}
                {})
          parent-cb (store/create-instance checkbox/primitive
                      {:group grp :parent? true}
                      {})
          child-a (store/create-instance checkbox/primitive
                    {:group grp :value :a}
                    {})
          child-b (store/create-instance checkbox/primitive
                    {:group grp :value :b}
                    {})]
      (is (= :indeterminate (p/-checked? (:api parent-cb))))
      (is (false? (p/-checked? (:api child-a))))
      (is (true? (p/-checked? (:api child-b))))
      ;; Toggle parent from :indeterminate -> checks all enabled (:a :b :c)
      (p/-toggle-checked! (:api parent-cb) {:reason :press})
      (is (= [:a :b :c] (p/-value (:api grp))))
      (is (true? (p/-checked? (:api parent-cb))))
      (is (true? (p/-checked? (:api child-a))))
      ;; Toggle parent again -> unchecks all
      (p/-toggle-checked! (:api parent-cb) {:reason :press})
      (is (= [] (p/-value (:api grp))))
      (is (false? (p/-checked? (:api parent-cb))))
      (is (false? (p/-checked? (:api child-b))))
      ;; Toggle child-a -> group becomes [:a], parent becomes :indeterminate
      (p/-toggle-checked! (:api child-a) {:reason :press})
      (is (= [:a] (p/-value (:api grp))))
      (is (= :indeterminate (p/-checked? (:api parent-cb))))
      (store/destroy-instance! child-a)
      (store/destroy-instance! child-b)
      (store/destroy-instance! parent-cb)
      (store/destroy-instance! grp))))

(deftest toggle-and-group-kernel-test
  (testing "standalone toggle IToggle, :focusable-when-disabled?, and cancelation"
    (let [inst (store/create-instance toggle/primitive
                 {:default-pressed? false
                  :on-pressed-change (fn [_ v d]
                                       (when v ((:cancel! d))))}
                 {})]
      (is (= "false" (:aria-pressed (store/part-attrs inst :root {} nil))))
      (is (false? (p/-toggle-checked! (:api inst) {:reason :press})))
      (is (false? (p/-checked? (:api inst))))
      (store/destroy-instance! inst))

    (let [dis-focus (store/create-instance toggle/primitive
                      {:disabled? true :focusable-when-disabled? true}
                      {})
          attrs (store/part-attrs dis-focus :root {} nil)
          live (store/part-live-attrs dis-focus :root {})]
      (is (= "true" (:aria-disabled attrs)))
      (is (nil? (:disabled attrs)))
      (is (= "0" (:tabindex live)))
      (store/destroy-instance! dis-focus)))

  (testing "toggle group single (:deselectable? false) and multiple modes"
    (let [grp (store/create-instance toggle/group-primitive
                {:default-value [:bold] :multiple? false :deselectable? false}
                {})
          t-bold (store/create-instance toggle/primitive {:group grp :value :bold} {})
          t-ital (store/create-instance toggle/primitive {:group grp :value :italic} {})]
      (is (true? (p/-checked? (:api t-bold))))
      (is (false? (p/-checked? (:api t-ital))))
      ;; Pressing active toggle when :deselectable? false is blocked
      (is (false? (p/-toggle-checked! (:api t-bold) {:reason :press})))
      (is (= [:bold] (p/-value (:api grp))))
      ;; Pressing another toggle switches selection
      (is (true? (p/-toggle-checked! (:api t-ital) {:reason :press})))
      (is (= [:italic] (p/-value (:api grp))))
      (is (false? (p/-checked? (:api t-bold))))
      (is (true? (p/-checked? (:api t-ital))))
      (store/destroy-instance! t-bold)
      (store/destroy-instance! t-ital)
      (store/destroy-instance! grp))

    (let [grp (store/create-instance toggle/group-primitive
                {:default-value [] :multiple? true}
                {})
          t1 (store/create-instance toggle/primitive {:group grp :value :a} {})
          t2 (store/create-instance toggle/primitive {:group grp :value :b} {})]
      (p/-toggle-checked! (:api t1) {:reason :press})
      (p/-toggle-checked! (:api t2) {:reason :press})
      (is (= [:a :b] (p/-value (:api grp))))
      (p/-toggle-checked! (:api t1) {:reason :press})
      (is (= [:b] (p/-value (:api grp))))
      (store/destroy-instance! t1)
      (store/destroy-instance! t2)
      (store/destroy-instance! grp))))

(deftest radio-kernel-test
  (testing "radio controlled/uncontrolled selection, read-only/disabled guards, and attrs"
    (let [inst (store/create-instance radio/primitive
                 {:default-value :a :orientation :horizontal :required? true}
                 {})
          g-attrs (store/part-attrs inst :group {} nil)
          a-attrs (store/part-attrs inst :item {:value :a} nil)
          b-attrs (store/part-attrs inst :item {:value :b} nil)]
      (is (= "horizontal" (:aria-orientation g-attrs)))
      (is (= "true" (:aria-required g-attrs)))
      (is (= "true" (:aria-checked a-attrs)))
      (is (= "false" (:aria-checked b-attrs)))
      (is (true? (p/-set-value! (:api inst) :b {:reason :press})))
      (is (= :b (p/-value (:api inst))))
      (store/destroy-instance! inst))

    (let [ro (store/create-instance radio/primitive {:default-value :a :read-only? true} {})
          dis (store/create-instance radio/primitive {:default-value :a :disabled? true} {})]
      (is (false? (p/-set-value! (:api ro) :b {:reason :press})))
      (is (= :a (p/-value (:api ro))))
      (is (false? (p/-set-value! (:api dis) :b {:reason :press})))
      (is (= :a (p/-value (:api dis))))
      (store/destroy-instance! ro)
      (store/destroy-instance! dis))))

(deftest listbox-kernel-test
  (testing "listbox single vs multiple defaults, attrs, and read-only/disabled guards"
    (let [single (store/create-instance listbox/primitive {:default-value :opt-1 :deselectable? true} {})
          multi (store/create-instance listbox/primitive {:multiple? true} {})
          ro (store/create-instance listbox/primitive {:default-value :opt-1 :read-only? true} {})]
      (is (= :opt-1 (p/-value (:api single))))
      (is (= [] (p/-value (:api multi))))
      (is (= "true" (:aria-multiselectable (store/part-attrs multi :root {} nil))))
      (is (= "true" (:aria-selected (store/part-attrs single :item {:value :opt-1} nil))))
      (is (true? (store/part-present? single :item-indicator {:value :opt-1})))
      (is (false? (store/part-present? single :item-indicator {:value :opt-2})))
      ;; Read-only blocks programmatic value change
      (is (nil? (p/-set-value! (:api ro) :opt-2 {:reason :imperative})))
      (is (= :opt-1 (p/-value (:api ro))))
      (store/destroy-instance! single)
      (store/destroy-instance! multi)
      (store/destroy-instance! ro))))

(deftest combobox-and-autocomplete-kernel-test
  (testing "combobox popup vs inline defaults, query sync, and IValue/IOverlay"
    (let [popup-cb (store/create-instance combobox/primitive {:default-value :apple} {})
          inline-cb (store/create-instance combobox/primitive {:inline? true :filter :none} {})]
      (is (false? (p/-open? (:api popup-cb))))
      (is (= "false" (:aria-expanded (store/part-attrs popup-cb :input {} nil))))
      (is (nil? (:aria-controls (store/part-attrs popup-cb :input {} nil))))

      (is (true? (p/-open? (:api inline-cb))))
      (is (= "true" (:aria-expanded (store/part-attrs inline-cb :input {} nil))))
      (is (some? (:aria-controls (store/part-attrs inline-cb :input {} nil))))
      (is (= "" (:data-inline (store/part-attrs inline-cb :root {} nil))))
      (is (true? (store/part-present? inline-cb :content {})))

      ;; Dynamic sync updates :query and :value
      (store/sync-dynamic-options! inline-cb {:query "Tom" :value :tomato})
      (is (= "Tom" (:query @(:store inline-cb))))
      (is (= :tomato (p/-value (:api inline-cb))))
      (store/destroy-instance! popup-cb)
      (store/destroy-instance! inline-cb))

    (let [items [{:value :a :label "Alpha"} {:value :b :label "Beta"}]
          cb-def (store/create-instance combobox/primitive
                   {:default-value :b :items items}
                   {})
          cb-ctrl (store/create-instance combobox/primitive
                    {:value :a :items items}
                    {})
          cb-closed-inline (store/create-instance combobox/primitive
                             {:inline? true :open? false}
                             {})]
      (is (= "Beta" (:query @(:store cb-def)))
          ":default-value initializes :query to matching item label")
      (is (= "Alpha" (:query @(:store cb-ctrl)))
          "controlled :value initializes :query to matching item label")
      (store/sync-dynamic-options! cb-ctrl {:value :b :items items})
      (is (= "Beta" (:query @(:store cb-ctrl)))
          "controlled :value sync updates :query when not dirty")
      (is (nil? (:aria-controls (store/part-attrs cb-closed-inline :input {} nil)))
          ":inline? true with :open? false and unmounted :list omits :aria-controls")
      (store/store-set! (:store cb-closed-inline) {:list-mounted? true})
      (is (some? (:aria-controls (store/part-attrs cb-closed-inline :input {} nil)))
          ":list-mounted? true sets :aria-controls even when :open? false")
      (store/destroy-instance! cb-def)
      (store/destroy-instance! cb-ctrl)
      (store/destroy-instance! cb-closed-inline)))

  (testing "autocomplete free-text :value/:query sync and aria-autocomplete"
    (let [ac-list (store/create-instance autocomplete/primitive {:default-value "App"} {})
          ac-both (store/create-instance autocomplete/primitive {:inline-complete? true :inline? true} {})]
      (is (= "list" (:aria-autocomplete (store/part-attrs ac-list :input {} nil))))
      (is (= "App" (p/-value (:api ac-list))))
      (is (= "App" (:query @(:store ac-list))))

      (is (= "both" (:aria-autocomplete (store/part-attrs ac-both :input {} nil))))
      (is (true? (p/-open? (:api ac-both))))
      (p/-set-value! (:api ac-both) "Banana" {:reason :imperative})
      (is (= "Banana" (p/-value (:api ac-both))))
      (is (= "Banana" (:query @(:store ac-both))))
      (store/destroy-instance! ac-list)
      (store/destroy-instance! ac-both))))

(deftest field-and-fieldset-kernel-test
  (testing "field validity, error presence, and IDREF attribute assembly"
    (let [fld (store/create-instance field/primitive
                {:id "f1" :invalid? false :required? true}
                {})
          ctrl-valid (store/part-attrs fld :control {} nil)]
      (is (false? (store/part-present? fld :error {})))
      (is (= "f1-control" (:id ctrl-valid)))
      (is (= "f1-label" (:aria-labelledby ctrl-valid)))
      (is (= "f1-description" (:aria-describedby ctrl-valid)))
      (is (nil? (:aria-invalid ctrl-valid)))
      (is (= "true" (:aria-required ctrl-valid)))
      (is (= "" (:data-required ctrl-valid)))
      (is (nil? (:data-invalid ctrl-valid)))

      (store/sync-dynamic-options! fld {:invalid? true})
      (let [ctrl-bad (store/part-attrs fld :control {} nil)]
        (is (true? (store/part-present? fld :error {})))
        (is (= "true" (:aria-invalid ctrl-bad)))
        (is (= "" (:data-invalid ctrl-bad)))
        (is (= "f1-description f1-error" (:aria-describedby ctrl-bad))))

      ;; When :bound? is true with no descriptions and 1 error, aria-describedby omits missing description
      (store/store-set! (:store fld) {:bound? true :labels ["f1-label"] :descriptions [] :errors ["f1-error"]})
      (let [ctrl-bound (store/part-attrs fld :control {} nil)]
        (is (= "f1-error" (:aria-describedby ctrl-bound))))
      (store/destroy-instance! fld)))

  (testing "fieldset aria-labelledby/aria-describedby and disabled state"
    (let [fs (store/create-instance field/fieldset-primitive {:id "fs1" :disabled? true} {})]
      (store/store-set! (:store fs) {:legends ["fs1-legend"] :descriptions ["fs1-description"]})
      (let [attrs (store/part-attrs fs :set {} nil)]
        (is (true? (:disabled attrs)))
        (is (= "" (:data-disabled attrs)))
        (is (= "fs1-legend" (:aria-labelledby attrs)))
        (is (= "fs1-description" (:aria-describedby attrs))))
      (store/destroy-instance! fs))))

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

(deftest button-and-toolbar-kernel-test
  (testing "button disabled, focusable-when-disabled, and pending attrs"
    (let [dis-btn (store/create-instance button/primitive {:disabled? true} {})
          foc-btn (store/create-instance button/primitive {:disabled? true :focusable-when-disabled? true} {})
          pend-btn (store/create-instance button/primitive {:pending? true} {})]
      (store/store-set! (:store dis-btn) {:element :button})
      (store/store-set! (:store foc-btn) {:element :button})
      (store/store-set! (:store pend-btn) {:element :button})
      (let [a1 (store/part-attrs dis-btn :root {} nil)
            a2 (store/part-attrs foc-btn :root {} nil)
            a3 (store/part-attrs pend-btn :root {} nil)]
        (is (true? (:disabled a1)))
        (is (nil? (:aria-disabled a1)))
        (is (= "" (:data-disabled a1)))

        (is (nil? (:disabled a2)))
        (is (= "true" (:aria-disabled a2)))
        (is (= "" (:data-disabled a2)))

        (is (nil? (:disabled a3)))
        (is (= "true" (:aria-disabled a3)))
        (is (= "true" (:aria-busy a3)))
        (is (= "" (:data-pending a3))))
      (store/destroy-instance! dis-btn)
      (store/destroy-instance! foc-btn)
      (store/destroy-instance! pend-btn)))

  (testing "toolbar orientation, separator perpendicular orientation, and item disabled attrs"
    (let [tb (store/create-instance toolbar/primitive {:orientation :vertical :disabled? false} {})]
      (is (= "vertical" (:aria-orientation (store/part-attrs tb :root {} nil))))
      (is (= "horizontal" (:aria-orientation (store/part-attrs tb :separator {} nil))))
      (let [dis-attrs (store/part-attrs tb :button {:id :a :disabled? true} nil)
            skip-attrs (store/part-attrs tb :button {:id :b :disabled? true :focusable-when-disabled? false} nil)]
        (is (= "true" (:aria-disabled dis-attrs)))
        (is (nil? (:disabled dis-attrs)))
        (is (true? (:disabled skip-attrs))))
      (store/destroy-instance! tb))))
