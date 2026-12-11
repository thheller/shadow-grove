(ns shadow.grove.ui.primitives.toggle
  "Accessible toggle button (`role=\"button\"`, `aria-pressed`) and toggle group (`role=\"group\"`)
   primitives with roving focus, `:toolbar` scope integration, and `<fieldset>` inheritance.

   Exports:
   - `group-primitive` — `define-primitive` spec (`::toggle-group`, controlled `#{:value}`,
     live `#{:stop}`).
   - `primitive` — `define-primitive` spec (`::toggle`, controlled `#{:pressed?}`, live
     `#{:tab-stop?}`).

   Options:
   - `group-primitive`: static (`ui/use`) `:default-value` (`[]`), `:loop?` (`true`),
     `:on-value-change`, `:on-value-commit`; synced (`ui/sync!`) `:value`, `:multiple?`
     (`false`), `:deselectable?` (`true`), `:disabled?` (`false`), `:orientation`
     (`:horizontal`), `:toolbar` (`toolbar/primitive` handle).
   - `primitive`: static (`ui/use`) `:default-pressed?` (`false`), `:value` (key within
     `:group`, default instance ID), `:on-pressed-change`; synced (`ui/sync!`) `:pressed?`,
     `:disabled?` (`false`), `:focusable-when-disabled?` (`false`, `true` when scoped),
     `:group`, `:toolbar`.

   Slots & Props:
   - `group-primitive` `:group` — container (`role=\"group\"`, `data-orientation`,
     `data-disabled`).
   - `primitive` `:root` — button (`role=\"button\"`, `type=\"button\"`, `aria-pressed`,
     `tabindex`, `disabled` unless `:focusable-when-disabled?`, `data-pressed`,
     `data-orientation`, `data-disabled`).
   - No `ui/when-present` slots, part-props, or CSS custom vars.

   Events:
   - `group-primitive`: `::value-change` (`:on-value-change`) and `::value-commit`
     (`:on-value-commit`), payload `{:value vec :reason :source}`.
   - `primitive`: `::pressed-change` (`:on-pressed-change`), payload `{:value bool :reason
     :source}` (cancelable via `(ui/cancel! ctrl)` or `:cancel!`).

   Example:
     (defc align-toggles []
       (ref grp (ui/use toggle/group-primitive {:default-value [:left]}))
       (ref l (ui/use toggle/primitive {:group grp :value :left}))
       (ref r (ui/use toggle/primitive {:group grp :value :right}))
       (render
         (<< [:div {:ui/part [grp :group]}
              [:button {:ui/part [l :root]} \"Left\"]
              [:button {:ui/part [r :root]} \"Right\"]])))"
  (:require
    [shadow.cljs.modern :as modern]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.math :as math]
    [shadow.grove.ui.protocols :as p]
    [shadow.grove.ui.store :as store]))

(defn unwrap-roving-scope [x]
  (when x
    (let [inst (if (satisfies? p/IPrimitiveHandle x)
                 (p/-unwrap-instance x)
                 x)
          api (if (or (instance? store/Instance inst) (map? inst))
                (:api inst)
                inst)]
      (when (satisfies? p/IRovingScope api)
        api))))

(defn group-disabled? [state]
  (boolean (or (:disabled? state) (:form-disabled? state) (:scope-disabled? state))))

(defn toggle-disabled? [state]
  (boolean (or (:disabled? state) (:group-disabled? state) (:form-disabled? state))))

;; ============================================================================
;; 1. Toggle Group (`toggle/group-primitive`)
;; ============================================================================

(defn order-toggle-values [vals ordered-keys]
  (let [clean (into [] (distinct) vals)]
    (if (empty? ordered-keys)
      clean
      (let [sel-set (set clean)
            known (set ordered-keys)
            in-order (filterv sel-set ordered-keys)
            extras (filterv #(not (contains? known %)) clean)]
        (into in-order extras)))))

(modern/defclass ToggleGroupController
  (field store)
  (field options-fn)
  (field change-fn)
  (field commit-fn)
  (field registered {}) ;; roving-key -> {:key item-val :roving-key rk :el el :disabled-fn fn}
  (field remembered nil)
  (field holder nil)
  (field claimed-key nil)
  (field ^boolean moving? false)
  (field ^boolean check-queued? false)
  (field ^boolean destroyed? false)
  (field toolbar-scope nil)
  (field toolbar-unsub nil)

  (constructor [this ctx]
    (let [st (:store ctx)
          opt-fn (:options ctx)
          on-options (:on-options ctx)
          on-destroy (:on-destroy ctx)]
      (set! store st)
      (set! options-fn opt-fn)
      (set! change-fn (:change ctx))
      (set! commit-fn (:commit ctx))
      (set! registered {})
      (set! remembered nil)
      (set! holder nil)
      (set! claimed-key nil)
      (set! moving? false)
      (set! check-queued? false)
      (set! destroyed? false)
      (set! toolbar-scope nil)
      (set! toolbar-unsub nil)
      (.attach-toolbar! this (unwrap-roving-scope (:toolbar (opt-fn))))
      (on-options
        (fn [next-opts _]
          (.attach-toolbar! this (unwrap-roving-scope (:toolbar next-opts)))))
      (let [unsub (store/store-subscribe st
                    (fn [{:keys [changed]}]
                      (when (and (not moving?) (not (contains? changed :stop)))
                        (if toolbar-scope
                          (p/-scope-queue-check! toolbar-scope)
                          (.queue-check! this))))
                    {})]
        (on-destroy
          (fn []
            (set! destroyed? true)
            (.detach-toolbar! this)
            (unsub))))))

  Object
  (detach-toolbar! [_]
    (when toolbar-unsub
      (toolbar-unsub)
      (set! toolbar-unsub nil))
    (set! toolbar-scope nil))

  (attach-toolbar! [this tb]
    (when-not (identical? tb toolbar-scope)
      (.detach-toolbar! this)
      (when tb
        (set! toolbar-scope tb)
        (let [sync-dis! #(store/store-set! store {:scope-disabled? (p/-scope-disabled? tb)})]
          (set! toolbar-unsub (p/-scope-subscribe tb (fn [_] (sync-dis!))))
          (sync-dis!)))))

  (in-toolbar? [_]
    (some? toolbar-scope))

  (subscribe [_ listener]
    (store/store-subscribe store listener {}))

  (disabled? [_]
    (group-disabled? (store/store-get store)))

  (orientation [_]
    (or (:orientation (store/store-get store)) :horizontal))

  (current-stop [_]
    (if toolbar-scope
      (p/-scope-stop toolbar-scope)
      (:stop (store/store-get store))))

  (claim! [this rk item-key item-disabled?]
    (if toolbar-scope
      (p/-scope-claim! toolbar-scope
        {:key rk
         :disabled-fn #(boolean (or item-disabled? (.disabled? this)))
         :focusable-fn (constantly true)})
      (let [st (store/store-get store)
            stop (:stop st)]
        (cond
          (some? stop) (= stop rk)
          (= claimed-key rk) true
          (some? claimed-key) false
          :else
          (let [grp-dis? (group-disabled? st)
                preferred? (.is-pressed? this item-key)
                eligible? (or grp-dis?
                              (and (not item-disabled?)
                                   (or (empty? (:value st)) preferred?)))]
            (when eligible?
              (set! claimed-key rk)
              true))))))

  (is-pressed? [_ k]
    (boolean (some #(= % k) (:value (store/store-get store)))))

  (ordered-entries [_]
    (let [connected (into []
                      (keep (fn [[_ entry]]
                              (let [^js el (:el entry)]
                                (when (and el (.-isConnected el))
                                  entry))))
                      registered)]
      (dom/in-document-order connected)))

  (ordered-keys [this]
    (mapv :item-key (.ordered-entries this)))

  (item-disabled? [_ k]
    (boolean
      (some (fn [[_ {:keys [item-key disabled-fn]}]]
              (when (= item-key k)
                (and disabled-fn (disabled-fn))))
        registered)))

  (allows? [this k pressed?]
    (let [{:keys [multiple? deselectable?]} (store/store-get store)]
      (cond
        (or (.disabled? this) (.item-disabled? this k)) false
        (= pressed? (.is-pressed? this k)) false
        :else (boolean (or pressed? multiple? deselectable?)))))

  (press-item! [this k pressed? details]
    (when (.allows? this k pressed?)
      (let [{:keys [value multiple?]} (store/store-get store)
            next-v (if-not multiple?
                     (if pressed? [k] [])
                     (let [others (filterv #(not= % k) (or value []))
                           cand (if pressed? (conj others k) others)]
                       (order-toggle-values cand (.ordered-keys this))))]
        (change-fn :value next-v details))))

  (set-stop! [_ rk]
    (set! moving? true)
    (try
      (store/store-set! store {:stop rk})
      (finally
        (set! moving? false))))

  (compute-stop [this]
    (let [entries (.ordered-entries this)
          grp-dis? (.disabled? this)]
      (when (seq entries)
        (let [cands (mapv (fn [{:keys [key item-key el disabled-fn]}]
                            {:key key
                             :disabled? (boolean (or grp-dis? (and disabled-fn (disabled-fn))))
                             :focusable? (dom/el-visible? el)
                             :preferred? (.is-pressed? this item-key)})
                      entries)
              held (some #(when (identical? (:el %) holder) (:key %)) entries)]
          (math/roving-stop cands (or held remembered))))))

  (queue-check! [this]
    (when (and (not destroyed?) (not check-queued?))
      (set! check-queued? true)
      (js/queueMicrotask
        (fn []
          (set! check-queued? false)
          (when-not destroyed?
            (p/-roving-check! this))))))

  (register! [this item-key roving-key ^js el disabled-fn]
    (set! registered (assoc registered roving-key {:key roving-key :item-key item-key :el el :disabled-fn disabled-fn}))
    (if toolbar-scope
      (let [leave-tb (p/-scope-register! toolbar-scope el
                       {:key roving-key
                        :disabled-fn disabled-fn
                        :focusable-fn (constantly true)})]
        (fn []
          (when leave-tb (leave-tb))
          (when (identical? (:el (get registered roving-key)) el)
            (set! registered (dissoc registered roving-key)))))
      (let [off-focus (dom/on el "focus"
                        (fn [_]
                          (set! holder el)
                          (set! remembered roving-key)
                          (.set-stop! this roving-key))
                        nil)
            off-blur (dom/on el "blur"
                       (fn [_]
                         (when (identical? holder el)
                           (set! holder nil)
                           (.queue-check! this)))
                       nil)]
        (.queue-check! this)
        (fn []
          (when off-focus (off-focus))
          (when off-blur (off-blur))
          (let [had-focus? (or (identical? (dom/active-element) el)
                               (identical? holder el))]
            (when (identical? holder el)
              (set! holder nil))
            (when (identical? (:el (get registered roving-key)) el)
              (set! registered (dissoc registered roving-key)))
            (when (= claimed-key roving-key)
              (set! claimed-key nil))
            (js/queueMicrotask
              (fn []
                (when-not destroyed?
                  (p/-roving-check! this)
                  (when had-focus?
                    (let [next-rk (:stop (store/store-get store))
                          next-el (:el (get registered next-rk))]
                      (when next-el
                        (dom/move-focus! next-el {:prevent-scroll? true}))))))))))))

  p/IRovingScope
  (-scope-register! [this el item]
    (.register! this (:item-key item (:key item)) (:key item) el (:disabled-fn item)))

  (-scope-claim! [this item]
    (.claim! this (:key item) (:item-key item (:key item))
      (boolean (when-let [f (:disabled-fn item)] (f)))))

  (-scope-queue-check! [this]
    (if toolbar-scope
      (p/-scope-queue-check! toolbar-scope)
      (.queue-check! this)))

  (-scope-keydown [this event el]
    (if toolbar-scope
      (p/-scope-keydown toolbar-scope event el)
      (p/-roving-keydown this event el)))

  (-scope-stop [this]
    (.current-stop this))

  (-scope-subscribe [_ listener]
    (let [u1 (store/store-subscribe store listener {})
          u2 (when toolbar-scope (p/-scope-subscribe toolbar-scope listener))]
      (fn []
        (when u2 (u2))
        (when u1 (u1)))))

  (-scope-orientation [this]
    (.orientation this))

  (-scope-disabled? [this]
    (.disabled? this))

  p/IValue
  (-value [_]
    (:value (store/store-get store)))

  (-set-value! [this next-v details]
    (let [st (store/store-get store)]
      (if (group-disabled? st)
        false
        (let [raw (vec (or next-v []))
              ordered (if (:multiple? st)
                        (order-toggle-values raw (.ordered-keys this))
                        (vec (take 1 raw)))]
          (if (= ordered (:value st))
            true
            (change-fn :value ordered details))))))

  (-commit-value! [_ details]
    (let [st (store/store-get store)]
      (when-not (group-disabled? st)
        (commit-fn :value (:value st) details))))

  p/IRoving
  (-roving-items [this]
    (.ordered-entries this))

  (-roving-check! [this]
    (let [next-stop (.compute-stop this)]
      (when (some? next-stop)
        (.set-stop! this next-stop))))

  (-roving-tab-index [this state part]
    (let [cur-stop (:stop state)]
      (if (some? cur-stop)
        (if (= cur-stop (:key part)) "0" "-1")
        (let [entries (.ordered-entries this)]
          (if (empty? entries)
            (if (= (:key part) (first (keys registered))) "0" "-1")
            (if (= (.compute-stop this) (:key part)) "0" "-1"))))))

  (-roving-focus! [this item-key]
    (let [entries (.ordered-entries this)]
      (if (nil? item-key)
        (let [stop-rk (or (:stop (store/store-get store)) (.compute-stop this))
              target (or (:el (get registered stop-rk))
                         (:el (first entries)))]
          (dom/move-focus! target {:prevent-scroll? false}))
        (let [target (some #(when (or (= (:item-key %) item-key) (= (:key %) item-key)) (:el %)) entries)]
          (dom/move-focus! target {:prevent-scroll? false})))))

  (-roving-keydown [this ^js event ^js el]
    (when-not (or (.-defaultPrevented event)
                  (.-altKey event)
                  (.-ctrlKey event)
                  (.-metaKey event)
                  (.-shiftKey event))
      (let [orient (.orientation this)
            step (math/step-for (.-key event) orient (dom/is-rtl? el))]
        (when (some? step)
          (let [grp-dis? (.disabled? this)
                all (filterv (fn [{:keys [disabled-fn el]}]
                               (and (not grp-dis?)
                                    (not (and disabled-fn (disabled-fn)))
                                    (dom/el-visible? el)))
                      (.ordered-entries this))
                idx (loop [i 0]
                      (cond
                        (= i (count all)) -1
                        (identical? (:el (nth all i)) el) i
                        :else (recur (inc i))))]
            (when (>= idx 0)
              (let [from (nth all idx)
                    loop? (if (contains? (options-fn) :loop?)
                            (boolean (:loop? (options-fn)))
                            true)
                    next-idx (math/move-index idx step (count all) loop?)
                    to (when (some? next-idx) (nth all next-idx))]
                (when to
                  (.preventDefault event)
                  (set! remembered (:key to))
                  (.set-stop! this (:key to))
                  (when-not (identical? (:el to) (:el from))
                    (dom/move-focus! (:el to) {:prevent-scroll? false}))
                  {:key (:key to)
                   :item-key (:item-key to)
                   :from (:key from)
                   :el (:el to)}))))))))

  (-roving-bind [this el part]
    (.register! this (:item-key part) (:key part) el (:disabled-fn part))))

(def group-primitive
  (store/define-primitive
    {:name ::toggle-group
     :controlled #{:value}
     :live #{:stop}
     :state (fn [opts]
              (let [tb (unwrap-roving-scope (:toolbar opts))
                    init-v (vec (if (contains? opts :value)
                                  (:value opts)
                                  (or (:default-value opts) [])))]
                {:value init-v
                 :multiple? (boolean (:multiple? opts))
                 :deselectable? (if (contains? opts :deselectable?)
                                  (boolean (:deselectable? opts))
                                  true)
                 :disabled? (boolean (:disabled? opts))
                 :form-disabled? false
                 :scope-disabled? (boolean (when tb (p/-scope-disabled? tb)))
                 :orientation (or (:orientation opts) :horizontal)
                 :stop nil}))
     :sync (fn [_state opts]
             (let [tb (unwrap-roving-scope (:toolbar opts))]
               (cond-> {:multiple? (boolean (:multiple? opts))
                        :deselectable? (if (contains? opts :deselectable?)
                                         (boolean (:deselectable? opts))
                                         true)
                        :disabled? (boolean (:disabled? opts))
                        :scope-disabled? (boolean (when tb (p/-scope-disabled? tb)))
                        :orientation (or (:orientation opts) :horizontal)}
                 (contains? opts :value) (assoc :value (vec (or (:value opts) []))))))
     :api (fn [ctx]
            (ToggleGroupController. ctx))
     :slots
     {:group
      {:role "group"
       :state (fn [state _]
                {:value (:value state)
                 :multiple? (:multiple? state)
                 :disabled? (group-disabled? state)
                 :orientation (:orientation state)})
       :attrs (fn [state _]
                (merge
                  {:data-orientation (name (:orientation state))}
                  (store/disabled-attrs (group-disabled? state))))
       :bind (fn [el {:keys [store]}]
               (dom/watch-form-disabled! el store))}}}))

;; ============================================================================
;; 2. Toggle (`toggle/primitive`)
;; ============================================================================

(defn unwrap-toggle-group ^ToggleGroupController [g]
  (when g
    (let [inst (if (satisfies? p/IPrimitiveHandle g)
                 (p/-unwrap-instance g)
                 g)
          api (if (or (instance? store/Instance inst) (map? inst))
                (:api inst)
                inst)]
      (when (instance? ToggleGroupController api)
        api))))

(defn toggle-key [opts inst-id]
  (if (contains? opts :value)
    (:value opts)
    inst-id))

(defn scope-toggle-state [grp tb opts inst-id]
  (cond
    grp
    (let [k (toggle-key opts inst-id)
          dis? (boolean (:disabled? opts))]
      {:roving? true
       :focusable-when-disabled? true
       :pressed? (.is-pressed? ^ToggleGroupController grp k)
       :group-disabled? (boolean (or (.disabled? ^ToggleGroupController grp)
                                     (when tb (p/-scope-disabled? tb))))
       :orientation (.orientation ^ToggleGroupController grp)
       :tab-stop? (.claim! ^ToggleGroupController grp inst-id k dis?)})

    tb
    (let [dis? (boolean (:disabled? opts))]
      {:roving? true
       :focusable-when-disabled? true
       :group-disabled? (p/-scope-disabled? tb)
       :orientation (p/-scope-orientation tb)
       :tab-stop? (p/-scope-claim! tb {:key inst-id
                                       :disabled-fn #(boolean (or dis? (p/-scope-disabled? tb)))
                                       :focusable-fn (constantly true)})})

    :else nil))

(defn- normalize-pressed [v]
  (if (or (= v :mixed) (= v "mixed"))
    :mixed
    (boolean v)))

(modern/defclass ToggleController
  (field inst-id)
  (field store)
  (field options-fn)
  (field change-fn)
  (field dispatch-fn)
  (field env)
  (field scope-unsub nil)
  (field active-group nil)
  (field active-toolbar nil)

  (constructor [this ctx]
    (let [st (:store ctx)
          opt-fn (:options ctx)
          on-options (:on-options ctx)
          on-destroy (:on-destroy ctx)]
      (set! inst-id (:id ctx))
      (set! store st)
      (set! options-fn opt-fn)
      (set! change-fn (:change ctx))
      (set! dispatch-fn (:dispatch ctx))
      (set! env (:env ctx))
      (set! scope-unsub nil)
      (set! active-group nil)
      (set! active-toolbar nil)
      (.attach-scope! this (unwrap-toggle-group (:group (opt-fn))) (unwrap-roving-scope (:toolbar (opt-fn))))
      (on-options
        (fn [next-opts _]
          (.attach-scope! this (unwrap-toggle-group (:group next-opts)) (unwrap-roving-scope (:toolbar next-opts)))))
      (on-destroy #(.detach-scope! this))))

  Object
  (detach-scope! [_]
    (when scope-unsub
      (scope-unsub)
      (set! scope-unsub nil))
    (set! active-group nil)
    (set! active-toolbar nil))

  (attach-scope! [this ^ToggleGroupController grp tb]
    (when-not (and (identical? grp active-group) (identical? tb active-toolbar))
      (.detach-scope! this)
      (when (or grp tb)
        (set! active-group grp)
        (set! active-toolbar tb)
        (let [follow! (fn []
                        (when-let [derived (scope-toggle-state grp tb (options-fn) inst-id)]
                          (store/store-set! store derived)))
              u1 (when grp (p/-scope-subscribe grp (fn [_] (follow!))))
              u2 (when (and tb (not (and grp (.in-toolbar? grp))))
                   (p/-scope-subscribe tb (fn [_] (follow!))))]
          (set! scope-unsub (fn []
                              (when u2 (u2))
                              (when u1 (u1))))
          (follow!)))))

  (fire-pressed-hook! [_ pressed? details]
    (not (dispatch-fn :on-pressed-change pressed? details)))

  (bind-scope! [_ ^js el]
    (let [opts (options-fn)
          ^ToggleGroupController grp (unwrap-toggle-group (:group opts))
          tb (unwrap-roving-scope (:toolbar opts))
          scope (or grp tb)
          unwatch-fs (dom/watch-form-disabled! el store)]
      (if-not scope
        unwatch-fs
        (let [k (toggle-key opts inst-id)
              dis-fn #(toggle-disabled? (store/store-get store))
              leave (if grp
                      (.register! grp k inst-id el dis-fn)
                      (p/-scope-register! tb el {:key inst-id
                                                 :disabled-fn dis-fn
                                                 :focusable-fn (constantly true)}))
              prev-dis (volatile! (dis-fn))
              unsub (store/store-subscribe store
                      (fn [_]
                        (let [d (dis-fn)]
                          (when (not= d @prev-dis)
                            (vreset! prev-dis d)
                            (p/-scope-queue-check! scope))))
                      {})]
          (fn []
            (when unwatch-fs (unwatch-fs))
            (when unsub (unsub))
            (when leave (leave)))))))

  (handle-keydown! [_ ^js event ^js el]
    (let [opts (options-fn)
          scope (or (unwrap-toggle-group (:group opts))
                    (unwrap-roving-scope (:toolbar opts)))]
      (when scope
        (p/-scope-keydown scope event el))))

  p/IToggle
  (-checked? [_]
    (= true (:pressed? (store/store-get store))))

  (-set-checked! [this next-v details]
    (let [st (store/store-get store)]
      (when-not (toggle-disabled? st)
        (let [norm (normalize-pressed next-v)
              pressed? (= true norm)
              opts (options-fn)
              ^ToggleGroupController grp (unwrap-toggle-group (:group opts))]
          (if grp
            (let [k (toggle-key opts inst-id)]
              (if (and (.allows? grp k pressed?)
                       (.fire-pressed-hook! this pressed? details))
                (let [{:keys [reason event]} details]
                  (.press-item! grp k pressed?
                    {:reason (if (= reason :press) :item-press reason)
                     :event event}))
                false))
            (change-fn :pressed? norm details))))))

  (-toggle-checked! [this details]
    ;; Pressing a :mixed toggle transitions to true
    (p/-set-checked! this (not= true (:pressed? (store/store-get store))) details)))

(def primitive
  (store/define-primitive
    {:name ::toggle
     :controlled #{:pressed?}
     :live #{:tab-stop?}
     :state (fn [opts]
              (let [grp (unwrap-toggle-group (:group opts))
                    tb (unwrap-roving-scope (:toolbar opts))
                    scope (or grp tb)
                    init-p (if grp
                             (.is-pressed? ^ToggleGroupController grp (toggle-key opts (:id opts)))
                             (normalize-pressed
                               (if (contains? opts :pressed?)
                                 (:pressed? opts)
                                 (:default-pressed? opts false))))]
                {:pressed? init-p
                 :disabled? (boolean (:disabled? opts))
                 :form-disabled? false
                 :group-disabled? (boolean (or (when grp (.disabled? ^ToggleGroupController grp))
                                               (when tb (p/-scope-disabled? tb))))
                 :focusable-when-disabled? (boolean (or scope (:focusable-when-disabled? opts)))
                 :roving? (boolean scope)
                 :tab-stop? false
                 :orientation (cond
                                grp (.orientation ^ToggleGroupController grp)
                                tb (p/-scope-orientation tb)
                                :else nil)}))
     :sync (fn [_state opts]
             (let [grp (unwrap-toggle-group (:group opts))
                   tb (unwrap-roving-scope (:toolbar opts))]
               (cond
                 grp
                 {:disabled? (boolean (:disabled? opts))
                  :group-disabled? (boolean (or (.disabled? ^ToggleGroupController grp)
                                                (when tb (p/-scope-disabled? tb))))
                  :roving? true
                  :focusable-when-disabled? true
                  :orientation (.orientation ^ToggleGroupController grp)}

                 tb
                 (cond-> {:disabled? (boolean (:disabled? opts))
                          :group-disabled? (p/-scope-disabled? tb)
                          :roving? true
                          :focusable-when-disabled? true
                          :orientation (p/-scope-orientation tb)}
                   (contains? opts :pressed?)
                   (assoc :pressed? (normalize-pressed (:pressed? opts))))

                 :else
                 (cond-> {:disabled? (boolean (:disabled? opts))
                          :focusable-when-disabled? (boolean (:focusable-when-disabled? opts))}
                   (contains? opts :pressed?)
                   (assoc :pressed? (normalize-pressed (:pressed? opts)))))))
     :api (fn [ctx]
            (ToggleController. ctx))
     :slots
     {:root
      {:role "button"
       :focus (fn [state _] (if (:roving? state) :roving :tab-stop))
       :state (fn [state _]
                (let [p (:pressed? state)]
                  {:pressed? (= true p)
                   :mixed? (= :mixed p)
                   :disabled? (toggle-disabled? state)}))
       :attrs (fn [state _]
                (let [p (:pressed? state)
                      pressed? (= true p)
                      mixed? (= :mixed p)
                      disabled? (toggle-disabled? state)
                      focusable? (boolean (:focusable-when-disabled? state))]
                  (merge
                    {:type "button"
                     :aria-pressed (cond
                                     mixed? "mixed"
                                     pressed? "true"
                                     :else "false")
                     :disabled (when (and disabled? (not focusable?)) true)
                     :data-pressed (when pressed? "")
                     :data-mixed (when mixed? "")
                     :data-orientation (when-let [o (:orientation state)] (name o))}
                    (store/disabled-attrs disabled?))))
       :live (fn [state _]
               (let [disabled? (toggle-disabled? state)
                     focusable? (boolean (:focusable-when-disabled? state))]
                 {:tabindex (cond
                              (:roving? state) (if (:tab-stop? state) "0" "-1")
                              (and disabled? (not focusable?)) nil
                              :else "0")}))
       :press (fn [{:keys [api el store]} event]
                (let [st (store/store-get store)]
                  (if (toggle-disabled? st)
                    (when event (.preventDefault ^js event))
                    (do
                      (when (and (:roving? st) el (not (identical? (dom/active-element) el)))
                        (dom/move-focus! el {:prevent-scroll? true}))
                      (p/-toggle-checked! api {:reason :press :event event})))))
       :on {:keydown (fn [event {:keys [api el]}]
                       (.handle-keydown! ^ToggleController api event el))}
       :bind (fn [el {:keys [api]}]
               (.bind-scope! ^ToggleController api el))}}}))
