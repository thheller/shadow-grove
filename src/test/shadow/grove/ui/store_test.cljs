(ns shadow.grove.ui.store-test
  "Pure CLJS tests for `shadow.grove.ui.store`
   (Store, Instance, :live keys, O(1) & custom :selects, change/commit/dispatch, cancellation,
   ID aliasing, dismissal?, and compose-slot; runs in Node `:node-test` and Chromium `:test`)."
  (:require
    [cljs.test :refer (deftest is testing)]
    [shadow.grove.ui.behavior.focus :as focus]
    [shadow.grove.ui.behavior.selection :as selection]
    [shadow.grove.ui.protocols :as p]
    [shadow.grove.ui.store :as store]))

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

    (testing "sync-dynamic-options! merges dynamic keys cumulatively over current opts"
      (let [seen (atom [])
            inst (store/create-instance demo-prim
                   {:on-value-change (fn [_env v _] (swap! seen conj v))}
                   {})
            set-val! (:set-val! (:api inst))]
        (store/sync-dynamic-options! inst {:value :a})
        (is (= :a (:value @(:store inst))))
        (set-val! :b {:reason :press})
        (is (= [:b] @seen) "initial :on-value-change preserved")
        (is (= :a (:value @(:store inst))) "dynamic :value made instance controlled")
        (store/sync-dynamic-options! inst {:on-value-change (fn [_env v _] (swap! seen conj [:v2 v]))})
        (set-val! :c {:reason :press})
        (is (= [:b [:v2 :c]] @seen) "updated callback applies while preserving prior :value")
        (is (= :a (:value @(:store inst))) "previously synced :value is preserved")
        (store/sync-dynamic-options! inst {:value :b})
        (is (= :b (:value @(:store inst))))
        (set-val! :c {:reason :press})
        (is (= [:b [:v2 :c] [:v2 :c]] @seen) "later :value sync preserves prior :on-value-change")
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

(deftest store-dispatch-dismissal-and-custom-selects-test
  (testing "dismissal? classifies dismiss reasons"
    (is (true? (store/dismissal? :escape-key)))
    (is (true? (store/dismissal? :outside-press)))
    (is (true? (store/dismissal? :swipe)))
    (is (false? (store/dismissal? :imperative))))

  (testing "ctx :dispatch fires cancelable non-state actions"
    (let [log (atom [])
          prim (store/define-primitive
                 {:name ::action-test
                  :state (fn [_] {})
                  :api (fn [ctx]
                         {:delete! (fn [id] ((:dispatch ctx) :on-delete id {:reason :remove-press}))})
                  :slots {:root {}}})
          inst1 (store/create-instance prim
                  {:on-delete (fn [_ v {:keys [reason]}]
                                (swap! log conj [:allow v reason]))}
                  {})
          inst2 (store/create-instance prim
                  {:on-delete (fn [_ v {:keys [cancel!]}]
                                (swap! log conj [:veto v])
                                (cancel!))}
                  {})]
      (is (false? ((:delete! (:api inst1)) :row-1)))
      (is (true? ((:delete! (:api inst2)) :row-2)))
      (is (= [[:allow :row-1 :remove-press] [:veto :row-2]] @log))
      (store/destroy-instance! inst1)
      (store/destroy-instance! inst2)))

  (testing "custom :selects matchers (by-cell & by-cell-range) notify only affected cells"
    (let [st (store/make-store {:active {:row 0 :col 0}
                                :range nil}
               #{:active :range})
          hits (atom [])
          sub-cell (fn [r c]
                     (store/store-subscribe st
                       (fn [_] (swap! hits conj [:cell r c]))
                       {:active {:values [(str r ":" c)]
                                 :moved (:moved focus/by-cell)}
                        :range []}))
          sub-rng (fn [r c]
                    (store/store-subscribe st
                      (fn [_] (swap! hits conj [:rng r c]))
                      {:active []
                       :range {:values [(str r ":" c)]
                               :moved (:moved selection/by-cell-range)}}))
          u1 (sub-cell 0 0)
          u2 (sub-cell 0 1)
          u3 (sub-cell 2 2)
          u4 (sub-rng 0 0)
          u5 (sub-rng 0 1)
          u6 (sub-rng 2 2)]
      (store/store-set! st {:active {:row 0 :col 1}})
      (is (= #{[:cell 0 0] [:cell 0 1]} (set @hits)))
      (reset! hits [])
      (store/store-set! st {:range {:anchor {:row 0 :col 0} :end {:row 0 :col 1}}})
      (is (= #{[:rng 0 0] [:rng 0 1]} (set @hits)))
      (doseq [u [u1 u2 u3 u4 u5 u6]] (u))))

  (testing "store/by-value notifies composite vector/map keys atomically without unpacking elements"
    (let [st (store/make-store {:stop [:button :help]} #{:stop})
          hits (atom [])
          sub (fn [k]
                (store/store-subscribe st
                  (fn [_] (swap! hits conj k))
                  {:stop (assoc (store/by-value nil) :values [k nil])}))
          u1 (sub [:button :help])
          u2 (sub [:button :reset])
          u3 (sub [:button :save])]
      (store/store-set! st {:stop [:button :reset]})
      (is (= #{[:button :help] [:button :reset]} (set @hits))
          "only leaving [:button :help] and entering [:button :reset] are notified")
      (reset! hits [])
      (store/store-set! st {:stop [:button :save]})
      (is (= #{[:button :reset] [:button :save]} (set @hits)))
      (doseq [u [u1 u2 u3]] (u))))

  (testing "author-owned-attrs includes aria-valuetext/aria-roledescription and aria-label supersedes aria-labelledby"
    (is (contains? store/author-owned-attrs :aria-valuetext))
    (is (contains? store/author-owned-attrs :aria-roledescription))
    (let [attrs {:aria-labelledby "dialog-1-title" :aria-valuetext "50%" :aria-roledescription "slide" :role "dialog"}]
      (is (= {:role "dialog"}
             (store/yield-to-author attrs
               #{:aria-label :aria-valuetext :aria-roledescription}
               {:aria-label "Custom name"})))
      (is (= {:aria-labelledby "dialog-1-title" :aria-valuetext "50%" :aria-roledescription "slide" :role "dialog"}
             (store/yield-to-author attrs
               #{:aria-label}
               {:aria-label "   "}))
          "blank author aria-label leaves generated aria-labelledby intact"))))
