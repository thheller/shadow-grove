(ns shadow.grove.ui.primitives-test
  "Pure CLJS kernel & state-semantics tests for `shadow.grove.ui.primitives.*`
   (no browser DOM globals required; runs in both Node `:node-test` and Chromium `:test`)."
  (:require
    [cljs.test :refer (deftest is testing)]
    [shadow.grove :as sg]
    [shadow.grove.ui.primitives.autocomplete :as autocomplete]
    [shadow.grove.ui.primitives.button :as button]
    [shadow.grove.ui.primitives.checkbox :as checkbox]
    [shadow.grove.ui.primitives.combobox :as combobox]
    [shadow.grove.ui.primitives.field :as field]
    [shadow.grove.ui.primitives.listbox :as listbox]
    [shadow.grove.ui.primitives.radio :as radio]
    [shadow.grove.ui.primitives.toast :as toast]
    [shadow.grove.ui.primitives.toggle :as toggle]
    [shadow.grove.ui.primitives.toolbar :as toolbar]
    [shadow.grove.ui.protocols :as p]
    [shadow.grove.ui.store :as store]))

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

(deftest toast-init-and-tx-fx-test
  (testing "pure tx-env queues ::toast/fx without side effects and threads tx-env"
    (let [tx-env {::sg/fx []}
          out (-> tx-env
                  (toast/add! {:id "t1" :title "Hello"})
                  (toast/pause-all!)
                  (toast/resume-all!)
                  (toast/dismiss! "t1")
                  (toast/clear!))]
      (is (= [[::toast/fx [:add {:id "t1" :title "Hello"}]]
              [::toast/fx [:pause-all]]
              [::toast/fx [:resume-all]]
              [::toast/fx [:dismiss "t1"]]
              [::toast/fx [:clear]]]
             (::sg/fx out)))))

  (testing "toast/init! configures rt-ref without ::sg/env-init, supports fx-env execution, and hot-reload reuse"
    (let [rt-ref (sg/get-runtime ::toast-unit-test-rt)
          _ (is (nil? (toast/get-manager rt-ref)))
          _ (is (thrown? js/Error (toast/add! rt-ref {:title "Missing"})))
          res (toast/init! rt-ref {:limit 2 :default-duration 5000})
          mgr (toast/get-manager rt-ref)
          root-env {::sg/runtime-ref rt-ref}]
      (is (identical? rt-ref res))
      (is (some? mgr))
      (is (empty? (::sg/env-init @rt-ref)))
      (is (identical? mgr (toast/get-manager root-env)))
      (is (identical? mgr (toast/get-manager ::toast-unit-test-rt)))
      (is (nil? (toast/get-manager {::toast/manager mgr})))

      ;; Direct ops work with rt-ref, root-env, and fx-env (map with :transact!)
      (is (= "a" (toast/add! root-env {:id "a" :title "Alpha"})))
      (let [fx-env {::sg/fx [] :transact! (fn [_]) ::sg/runtime-ref rt-ref}]
        (is (= "b" (toast/add! fx-env {:id "b" :title "Beta"})))
        (is (= [] (::sg/fx fx-env)) "fx-env executes immediately rather than queueing ::sg/fx"))
      (is (= ["a" "b"] (mapv :id @mgr)))

      ;; Repeated toast/init! updates config in place without replacing manager or touching env-init
      (toast/init! rt-ref {:limit 4 :default-duration 3000})
      (is (identical? mgr (toast/get-manager rt-ref)))
      (is (empty? (::sg/env-init @rt-ref)))
      (is (= ["a" "b"] (mapv :id @mgr)))
      (toast/add! rt-ref {:id "c" :title "Gamma"})
      (toast/add! rt-ref {:id "d" :title "Delta"})
      (is (= ["a" "b" "c" "d"] (mapv :id @mgr)) "configured :limit 4 applied in place")

      ;; Missing rt-ref in env throws
      (is (thrown? js/Error (toast/clear! {})))
      (toast/clear! rt-ref)
      (is (empty? @mgr))))

  (testing "viewport-primitive resolves manager via rt-ref in :env into :items and cleans up watch on destroy"
    (let [rt-ref (sg/get-runtime ::toast-vp-unit-test-rt)
          _ (toast/init! rt-ref {:limit 3 :default-duration 5000})
          _ (toast/add! rt-ref {:id "pre" :title "Pre-existing"})
          inst (store/create-instance toast/viewport-primitive {} {:env {::sg/runtime-ref rt-ref}})]
      (is (= ["pre"] (mapv :id (:items @(:store inst)))))
      (toast/add! rt-ref {:id "post" :title "Post"})
      (is (= ["pre" "post"] (mapv :id (:items @(:store inst)))))
      (store/destroy-instance! inst)
      (toast/clear! rt-ref)
      (toast/add! rt-ref {:id "after-destroy" :title "Ignored"})
      (is (= ["pre" "post"] (mapv :id (:items @(:store inst))))
          "destroyed viewport stops watching manager")
      (toast/clear! rt-ref))))

(deftest grouped-toggle-and-cancelable-dispatch-test
  (testing "grouped toggle dispatches ::toggle/pressed-change and supports cancelation & keyword overrides"
    (let [emit-log (atom [])
          veto? (atom false)
          inst-ref (volatile! nil)
          grp (store/create-instance toggle/group-primitive {:default-value [] :multiple? true} {})
          t-def (store/create-instance toggle/primitive {:group grp :value :a}
                  {:emit-event (fn [ev payload _]
                                 (swap! emit-log conj [ev (:value payload) (:reason payload)])
                                 (when @veto?
                                   (p/-cancel! @inst-ref)))})
          t-kw (store/create-instance toggle/primitive {:group grp :value :b :on-pressed-change ::grp-toggle!}
                 {:emit-event (fn [ev payload _]
                                (swap! emit-log conj [ev (:value payload) (:reason payload)]))})]
      (vreset! inst-ref t-def)
      ;; Toggle t-def on -> emits non-bubbling ::toggle/pressed-change
      (is (true? (p/-toggle-checked! (:api t-def) {:reason :press})))
      (is (= [:a] (p/-value (:api grp))))
      ;; Toggle t-kw on -> emits ::grp-toggle!
      (is (true? (p/-toggle-checked! (:api t-kw) {:reason :press})))
      (is (= [:a :b] (p/-value (:api grp))))
      (is (= [[{:e ::toggle/pressed-change :e/bubble? false} true :press]
              [::grp-toggle! true :press]]
             @emit-log))
      ;; Veto toggling t-def off via p/-cancel! (simulating (ui/cancel! ctrl))
      (reset! veto? true)
      (is (false? (p/-toggle-checked! (:api t-def) {:reason :press})))
      (is (= [:a :b] (p/-value (:api grp))) "canceled grouped toggle did not mutate group")
      (store/destroy-instance! t-kw)
      (store/destroy-instance! t-def)
      (store/destroy-instance! grp)))

  (testing "autocomplete submit! and combobox trigger-create! honor cancelation via dispatch"
    (let [submitted (atom [])
          ac (store/create-instance autocomplete/primitive
               {:default-value "Query"
                :on-submit (fn [_ val {:keys [cancel!]}]
                             (swap! submitted conj val)
                             (when (= val "Block")
                               (cancel!)))}
               {})
          ^js ac-api (:api ac)]
      (is (true? (.submit! ac-api nil)))
      (p/-set-value! ac-api "Block" {:reason :imperative})
      (is (false? (.submit! ac-api nil)) "canceled :on-submit returns false")
      (is (= ["Query" "Block"] @submitted))
      (store/destroy-instance! ac))

    (let [created (atom [])
          cb (store/create-instance combobox/primitive
               {:multiple? true
                :default-open? true
                :on-create (fn [_ q {:keys [cancel!]}]
                             (swap! created conj q)
                             (cancel!))}
               {})
          ^js cb-api (:api cb)]
      (store/store-set! (:store cb) {:query "New Tag"})
      (.trigger-create! cb-api {:reason :item-press})
      (is (= ["New Tag"] @created))
      ;; When :on-create cancels, query must NOT be cleared
      (is (= "New Tag" (:query @(:store cb))))
      (store/destroy-instance! cb)))

  (testing "toggle supports :mixed pressed state and pressing from :mixed transitions to true"
    (let [tog (store/create-instance toggle/primitive {:default-pressed? :mixed} {})
          api (:api tog)
          attrs (store/part-attrs tog :root {} nil)
          st (store/part-state tog :root {})]
      (is (= "mixed" (:aria-pressed attrs)))
      (is (= "" (:data-mixed attrs)))
      (is (nil? (:data-pressed attrs)))
      (is (= {:pressed? false :mixed? true :disabled? false} st))
      (is (false? (p/-checked? api)))
      ;; Pressing from :mixed transitions to true
      (is (true? (p/-toggle-checked! api {:reason :press})))
      (is (true? (p/-checked? api)))
      (let [attrs2 (store/part-attrs tog :root {} nil)]
        (is (= "true" (:aria-pressed attrs2)))
        (is (= "" (:data-pressed attrs2)))
        (is (nil? (:data-mixed attrs2))))
      (store/destroy-instance! tog))))
