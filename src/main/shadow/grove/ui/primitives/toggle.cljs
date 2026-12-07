(ns shadow.grove.ui.primitives.toggle
  "Accessible Toggle button (`aria-pressed`) and Toggle Group (`role=\"group\"`) primitives.
   Supports standalone pressed state, single/multiple Toggle Group with `:deselectable?`,
   roving tabindex navigation, `:focusable-when-disabled?`, and cancelable changes."
  (:require
    [shadow.cljs.modern :as modern]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.math :as math]
    [shadow.grove.ui.protocols :as p]
    [shadow.grove.ui.store :as store]))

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

  (constructor [this ctx]
    (let [st (:store ctx)
          on-destroy (:on-destroy ctx)]
      (set! store st)
      (set! options-fn (:options ctx))
      (set! change-fn (:change ctx))
      (set! commit-fn (:commit ctx))
      (set! registered {})
      (set! remembered nil)
      (set! holder nil)
      (set! claimed-key nil)
      (set! moving? false)
      (set! check-queued? false)
      (set! destroyed? false)
      (let [unsub (store/store-subscribe st
                    (fn [{:keys [changed]}]
                      (when (and (not moving?) (not (contains? changed :stop)))
                        (.queue-check! this)))
                    {})]
        (on-destroy
          (fn []
            (set! destroyed? true)
            (unsub))))))

  Object
  (subscribe [_ listener]
    (store/store-subscribe store listener {}))

  (disabled? [_]
    (boolean (:disabled? (store/store-get store))))

  (orientation [_]
    (or (:orientation (store/store-get store)) :horizontal))

  (current-stop [_]
    (:stop (store/store-get store)))

  (claim! [this rk item-key item-disabled?]
    (let [st (store/store-get store)
          stop (:stop st)]
      (cond
        (some? stop) (= stop rk)
        (= claimed-key rk) true
        (some? claimed-key) false
        :else
        (let [grp-dis? (boolean (:disabled? st))
              preferred? (.is-pressed? this item-key)
              eligible? (or grp-dis?
                            (and (not item-disabled?)
                                 (or (empty? (:value st)) preferred?)))]
          (when eligible?
            (set! claimed-key rk)
            true)))))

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
    (let [{:keys [multiple? deselectable? disabled?]} (store/store-get store)]
      (cond
        (or disabled? (.item-disabled? this k)) false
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
                      (dom/move-focus! next-el {:prevent-scroll? true})))))))))))

  p/IValue
  (-value [_]
    (:value (store/store-get store)))

  (-set-value! [this next-v details]
    (let [st (store/store-get store)]
      (if (:disabled? st)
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
      (when-not (:disabled? st)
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
              (let [init-v (vec (if (contains? opts :value)
                                  (:value opts)
                                  (or (:default-value opts) [])))]
                {:value init-v
                 :multiple? (boolean (:multiple? opts))
                 :deselectable? (if (contains? opts :deselectable?)
                                  (boolean (:deselectable? opts))
                                  true)
                 :disabled? (boolean (:disabled? opts))
                 :orientation (or (:orientation opts) :horizontal)
                 :stop nil}))
     :sync (fn [_state opts]
             (cond-> {:multiple? (boolean (:multiple? opts))
                      :deselectable? (if (contains? opts :deselectable?)
                                       (boolean (:deselectable? opts))
                                       true)
                      :disabled? (boolean (:disabled? opts))
                      :orientation (or (:orientation opts) :horizontal)}
               (contains? opts :value) (assoc :value (vec (or (:value opts) [])))))
     :api (fn [ctx]
            (ToggleGroupController. ctx))
     :slots
     {:group
      {:role "group"
       :state (fn [state _]
                {:value (:value state)
                 :multiple? (:multiple? state)
                 :disabled? (:disabled? state)
                 :orientation (:orientation state)})
       :attrs (fn [state _]
                (merge
                  {:data-orientation (name (:orientation state))}
                  (store/disabled-attrs (:disabled? state))))}}}))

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

(defn group-toggle-state [^ToggleGroupController grp opts inst-id]
  (when grp
    (let [k (toggle-key opts inst-id)
          dis? (boolean (:disabled? opts))]
      {:roving? true
       :focusable-when-disabled? true
       :pressed? (.is-pressed? grp k)
       :group-disabled? (.disabled? grp)
       :orientation (.orientation grp)
       :tab-stop? (.claim! grp inst-id k dis?)})))

(modern/defclass ToggleController
  (field inst-id)
  (field store)
  (field options-fn)
  (field change-fn)
  (field env)
  (field group-unsub nil)
  (field active-group nil)

  (constructor [this ctx]
    (let [st (:store ctx)
          opt-fn (:options ctx)
          on-options (:on-options ctx)
          on-destroy (:on-destroy ctx)]
      (set! inst-id (:id ctx))
      (set! store st)
      (set! options-fn opt-fn)
      (set! change-fn (:change ctx))
      (set! env (:env ctx))
      (set! group-unsub nil)
      (set! active-group nil)
      (.attach-group! this (unwrap-toggle-group (:group (opt-fn))))
      (on-options
        (fn [next-opts _]
          (.attach-group! this (unwrap-toggle-group (:group next-opts)))))
      (on-destroy #(.detach-group! this))))

  Object
  (detach-group! [_]
    (when group-unsub
      (group-unsub)
      (set! group-unsub nil))
    (set! active-group nil))

  (attach-group! [this ^ToggleGroupController grp]
    (when-not (identical? grp active-group)
      (.detach-group! this)
      (when grp
        (set! active-group grp)
        (let [follow! (fn []
                        (when-let [derived (group-toggle-state grp (options-fn) inst-id)]
                          (store/store-set! store derived)))]
          (set! group-unsub (.subscribe grp (fn [_] (follow!))))
          (follow!)))))

  (fire-pressed-hook! [_ pressed? {:keys [reason event]}]
    (let [opts (options-fn)
          cb (:on-pressed-change opts)
          canceled? (volatile! false)]
      (when (fn? cb)
        (cb env pressed? {:reason (or reason :imperative)
                          :event event
                          :cancel! #(vreset! canceled? true)
                          :canceled? #(deref canceled?)}))
      (not @canceled?)))

  (bind-group! [_ ^js el]
    (let [opts (options-fn)
          ^ToggleGroupController grp (unwrap-toggle-group (:group opts))]
      (if-not grp
        (fn [])
        (let [k (toggle-key opts inst-id)
              dis-fn #(let [st (store/store-get store)]
                        (boolean (or (:disabled? st) (:group-disabled? st))))
              leave (.register! grp k inst-id el dis-fn)
              prev-dis (volatile! (dis-fn))
              unsub (store/store-subscribe store
                      (fn [_]
                        (let [d (dis-fn)]
                          (when (not= d @prev-dis)
                            (vreset! prev-dis d)
                            (.queue-check! grp))))
                      {})]
          (fn []
            (unsub)
            (leave))))))

  (handle-keydown! [_ ^js event ^js el]
    (when-let [^ToggleGroupController grp (unwrap-toggle-group (:group (options-fn)))]
      (p/-roving-keydown grp event el)))

  p/IToggle
  (-checked? [_]
    (boolean (:pressed? (store/store-get store))))

  (-set-checked! [this next-v details]
    (let [st (store/store-get store)
          disabled? (or (:disabled? st) (:group-disabled? st))]
      (when-not disabled?
        (let [pressed? (boolean next-v)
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
            (change-fn :pressed? pressed? details))))))

  (-toggle-checked! [this details]
    (p/-set-checked! this (not (:pressed? (store/store-get store))) details)))

(def primitive
  (store/define-primitive
    {:name ::toggle
     :controlled #{:pressed?}
     :live #{:tab-stop?}
     :state (fn [opts]
              (let [grp (unwrap-toggle-group (:group opts))
                    init-p (if grp
                             (.is-pressed? grp (toggle-key opts (:id opts)))
                             (boolean (if (contains? opts :pressed?)
                                        (:pressed? opts)
                                        (:default-pressed? opts false))))]
                {:pressed? init-p
                 :disabled? (boolean (:disabled? opts))
                 :group-disabled? (boolean (when grp (.disabled? grp)))
                 :focusable-when-disabled? (boolean (or grp (:focusable-when-disabled? opts)))
                 :roving? (boolean grp)
                 :tab-stop? false
                 :orientation (when grp (.orientation grp))}))
     :sync (fn [_state opts]
             (let [grp (unwrap-toggle-group (:group opts))]
               (if grp
                 {:disabled? (boolean (:disabled? opts))
                  :group-disabled? (.disabled? grp)
                  :roving? true
                  :focusable-when-disabled? true
                  :orientation (.orientation grp)}
                 (cond-> {:disabled? (boolean (:disabled? opts))
                          :focusable-when-disabled? (boolean (:focusable-when-disabled? opts))}
                   (contains? opts :pressed?)
                   (assoc :pressed? (boolean (:pressed? opts)))))))
     :api (fn [ctx]
            (ToggleController. ctx))
     :slots
     {:root
      {:role "button"
       :focus (fn [state _] (if (:roving? state) :roving :tab-stop))
       :state (fn [state _]
                {:pressed? (boolean (:pressed? state))
                 :disabled? (boolean (or (:disabled? state) (:group-disabled? state)))})
       :attrs (fn [state _]
                (let [pressed? (boolean (:pressed? state))
                      disabled? (boolean (or (:disabled? state) (:group-disabled? state)))
                      focusable? (boolean (:focusable-when-disabled? state))]
                  (merge
                    {:type "button"
                     :aria-pressed (if pressed? "true" "false")
                     :disabled (when (and disabled? (not focusable?)) true)
                     :data-pressed (when pressed? "")
                     :data-orientation (when-let [o (:orientation state)] (name o))}
                    (store/disabled-attrs disabled?))))
       :live (fn [state _]
               (let [disabled? (boolean (or (:disabled? state) (:group-disabled? state)))
                     focusable? (boolean (:focusable-when-disabled? state))]
                 {:tabindex (cond
                              (:roving? state) (if (:tab-stop? state) "0" "-1")
                              (and disabled? (not focusable?)) nil
                              :else "0")}))
       :press (fn [{:keys [api el store]} event]
                (let [st (store/store-get store)]
                  (if (or (:disabled? st) (:group-disabled? st))
                    (when event (.preventDefault ^js event))
                    (do
                      (when (and (:roving? st) el (not (identical? (dom/active-element) el)))
                        (dom/move-focus! el {:prevent-scroll? true}))
                      (p/-toggle-checked! api {:reason :press :event event})))))
       :on {:keydown (fn [event {:keys [api el]}]
                       (.handle-keydown! ^ToggleController api event el))}
       :bind (fn [el {:keys [api]}]
               (.bind-group! ^ToggleController api el))}}}))
