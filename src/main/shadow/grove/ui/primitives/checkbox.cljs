(ns shadow.grove.ui.primitives.checkbox
  "Accessible tri-state Checkbox (`role=\"checkbox\"`) and Checkbox Group (`role=\"group\"`)
   primitives with parent/child synchronization and WAAPI indicator transitions.

   Exports: `primitive` (`::checkbox`), `group-primitive` (`::checkbox-group`), `group-checked`.

   Options:
   - `primitive` static (`ui/use`): `:id`, `:default-checked?` (`false` | `true` | `:indeterminate`),
     `:on-checked-change`.
   - `primitive` synced (`ui/sync!`): `:checked?` (controlled), `:group` (`group-primitive` handle),
     `:parent?` (`false`), `:value` (`\"on\"`), `:disabled?` (`false`), `:read-only?` (`false`),
     `:required?` (`false`), `:name`, `:form`.
   - `group-primitive` static (`ui/use`): `:id`, `:default-value` (`[]`), `:on-value-change`,
     `:on-value-commit`.
   - `group-primitive` synced (`ui/sync!`): `:value` (controlled vector), `:all-values`,
     `:disabled?` (`false`), `:read-only?` (`false`), `:required?` (`false`), `:name`, `:form`.

   Slots & Props:
   - `primitive`:
     - `:root` — `role=\"checkbox\"`, `aria-checked`, `aria-controls` (live on `:parent?`),
       `data-checked`/`data-unchecked`/`data-indeterminate`, `data-disabled`, `data-readonly`, `data-required`.
     - `:indicator` (`ui/when-present`, part prop `:keep-mounted?`) — `aria-hidden=\"true\"`,
       `data-checked`/`data-unchecked`/`data-indeterminate`, `data-disabled`,
       `data-starting-style`/`data-ending-style`.
     - `:input` — hidden `<input type=\"checkbox\">` synced for form submission.
   - `group-primitive`: `:group` (`role=\"group\"`, `data-disabled`, `data-readonly`, `data-required`),
     `:group-input` (hidden `<input type=\"checkbox\">`). No CSS custom vars.

   Events: `::checkbox/checked-change` (`primitive`), `::checkbox/value-change` and
   `::checkbox/value-commit` (`group-primitive`), all carrying `{:value :reason :source}`.

   Example:
   ```clojure
   (defc terms-checkbox [checked?]
     (ref cb (ui/use checkbox/primitive {}))
     (hook (ui/sync! cb {:checked? checked?}))
     (render
       (<< [:button {:ui/part [cb :root]}
            (ui/when-present [cb :indicator]
              (<< [:span {:ui/part [cb :indicator]} \"✓\"]))])))
   ```"
  (:require
    [clojure.string :as str]
    [shadow.cljs.modern :as modern]
    [shadow.grove.ui.behavior.layers :as layers]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.protocols :as p]
    [shadow.grove.ui.store :as store]))

;; ============================================================================
;; 1. Checkbox Group (`checkbox/group-primitive`)
;; ============================================================================

(defn group-checked
  "Computes parent checkbox state (`false`, `true`, or `:indeterminate`)
   from `selected` values and `all-keys`."
  [selected all-keys]
  (let [all-vec (vec all-keys)]
    (if (empty? all-vec)
      false
      (let [sel-set (set selected)
            cnt (reduce (fn [n k] (if (contains? sel-set k) (inc n) n)) 0 all-vec)]
        (cond
          (zero? cnt) false
          (= cnt (count all-vec)) true
          :else :indeterminate)))))

(defn order-values [vals all-keys]
  (let [clean (into [] (distinct) vals)]
    (if (empty? all-keys)
      clean
      (let [sel-set (set clean)
            all-set (set all-keys)
            ordered (filterv sel-set all-keys)
            extras (filterv #(not (contains? all-set %)) clean)]
        (into ordered extras)))))

(modern/defclass CheckboxGroupController
  (field store)
  (field options-fn)
  (field change-fn)
  (field commit-fn)
  (field children {}) ;; key -> {:el el :disabled-fn fn}
  (field ^boolean refresh-queued? false)
  (field ^boolean destroyed? false)

  (constructor [this ctx]
    (let [st (:store ctx)
          on-destroy (:on-destroy ctx)]
      (set! store st)
      (set! options-fn (:options ctx))
      (set! change-fn (:change ctx))
      (set! commit-fn (:commit ctx))
      (set! children {})
      (set! refresh-queued? false)
      (set! destroyed? false)
      (on-destroy (fn [] (set! destroyed? true)))))

  Object
  (disabled? [_]
    (boolean (:disabled? (store/store-get store))))

  (read-only? [_]
    (boolean (:read-only? (store/store-get store))))

  (name-val [_]
    (:name (store/store-get store)))

  (form-val [_]
    (:form (store/store-get store)))

  (all-keys [_]
    (let [st (store/store-get store)
          av (:all-values st)]
      (if (some? av)
        (vec av)
        (vec (:children st)))))

  (child-disabled? [_ k]
    (if-let [{:keys [disabled-fn]} (get children k)]
      (boolean (and disabled-fn (disabled-fn)))
      false))

  (checked? [_ k]
    (boolean (some #(= % k) (:value (store/store-get store)))))

  (parent-checked [this]
    (group-checked (:value (store/store-get store)) (.all-keys this)))

  (all-enabled-checked? [this]
    (let [all-ks (.all-keys this)
          cur (set (:value (store/store-get store)))]
      (and (seq all-ks)
           (every? (fn [k] (or (.child-disabled? this k) (contains? cur k))) all-ks))))

  (child-ids [_]
    (:ids (store/store-get store)))

  (subscribe [_ listener]
    (store/store-subscribe store listener {}))

  (first-enabled [_]
    (let [st (store/store-get store)]
      (some (fn [k]
              (when-let [{:keys [^js el disabled-fn]} (get children k)]
                (when (and el (.-isConnected el) (not (and disabled-fn (disabled-fn))))
                  el)))
        (:children st))))

  (refresh-children! [_]
    (set! refresh-queued? false)
    (when-not destroyed?
      (let [connected (into []
                        (keep (fn [[k {:keys [^js el disabled-fn]}]]
                                (when (and el (.-isConnected el))
                                  {:key k :el el :disabled-fn disabled-fn})))
                        children)
            ordered (dom/in-document-order connected)
            ordered-keys (mapv :key ordered)
            enabled-keys (into []
                           (keep (fn [{:keys [key disabled-fn]}]
                                   (when-not (and disabled-fn (disabled-fn))
                                     key)))
                           ordered)
            ids-str (->> ordered
                         (keep (fn [{:keys [^js el]}]
                                 (let [eid (.getAttribute el "id")]
                                   (when (and (string? eid) (not (str/blank? eid)))
                                     eid))))
                         (str/join " "))]
        (store/store-set! store
          {:children ordered-keys
           :enabled enabled-keys
           :ids ids-str}))))

  (queue-refresh! [this]
    (when (and (not destroyed?) (not refresh-queued?))
      (set! refresh-queued? true)
      (js/queueMicrotask #(.refresh-children! this))))

  (register! [this k el disabled-fn]
    (set! children (assoc children k {:el el :disabled-fn disabled-fn}))
    (.queue-refresh! this)
    (fn []
      (when (identical? (:el (get children k)) el)
        (set! children (dissoc children k))
        (.queue-refresh! this))))

  (set-child! [this k checked? details]
    (let [st (store/store-get store)]
      (if (or (:disabled? st) (:read-only? st))
        false
        (let [cur (vec (or (:value st) []))
              next-v (if checked?
                       (if (some #(= % k) cur) cur (conj cur k))
                       (filterv #(not= % k) cur))]
          (p/-set-value! this next-v details)))))

  (set-all! [this checked? details]
    (let [st (store/store-get store)]
      (if (or (:disabled? st) (:read-only? st))
        false
        (let [all-ks (.all-keys this)
              cur (vec (or (:value st) []))
              kept (filterv #(.child-disabled? this %) cur)
              next-v (if checked?
                       (let [seen (set kept)]
                         (into kept
                           (filter #(and (not (.child-disabled? this %))
                                         (not (contains? seen %))))
                           all-ks))
                       kept)]
          (p/-set-value! this next-v details)))))

  p/IValue
  (-value [_]
    (:value (store/store-get store)))

  (-set-value! [this next-v details]
    (let [st (store/store-get store)]
      (if (or (:disabled? st) (:read-only? st))
        false
        (let [ordered (order-values (vec (or next-v [])) (.all-keys this))]
          (if (= ordered (:value st))
            true
            (change-fn :value ordered details))))))

  (-commit-value! [_ details]
    (let [st (store/store-get store)]
      (when-not (or (:disabled? st) (:read-only? st))
        (commit-fn :value (:value st) details)))))

(def group-primitive
  (store/define-primitive
    {:name ::checkbox-group
     :controlled #{:value}
     :live #{:ids}
     :state (fn [opts]
              (let [init-v (vec (if (contains? opts :value)
                                  (:value opts)
                                  (or (:default-value opts) [])))]
                {:value init-v
                 :all-values (when (contains? opts :all-values) (vec (:all-values opts)))
                 :disabled? (boolean (:disabled? opts))
                 :read-only? (boolean (:read-only? opts))
                 :required? (boolean (:required? opts))
                 :name (:name opts)
                 :form (:form opts)
                 :children []
                 :enabled []
                 :ids ""}))
     :sync (fn [state opts]
             (let [av (when (contains? opts :all-values) (vec (:all-values opts)))
                   all-ks (or av (:children state))
                   cur-v (if (contains? opts :value)
                           (vec (or (:value opts) []))
                           (:value state))]
               (cond-> {:all-values av
                        :disabled? (boolean (:disabled? opts))
                        :read-only? (boolean (:read-only? opts))
                        :required? (boolean (:required? opts))
                        :name (:name opts)
                        :form (:form opts)}
                 (contains? opts :value)
                 (assoc :value (order-values cur-v all-ks)))))
     :api (fn [ctx]
            (CheckboxGroupController. ctx))
     :slots
     {:group
      {:role "group"
       :state (fn [state _]
                {:value (:value state)
                 :disabled? (:disabled? state)
                 :read-only? (:read-only? state)
                 :required? (:required? state)})
       :attrs (fn [state _]
                (let [{:keys [disabled? read-only? required?]} state]
                  (merge
                    {:data-readonly (when read-only? "")
                     :data-required (when required? "")}
                    (store/disabled-attrs disabled?))))
       :on {:click (fn [^js e {:keys [api el]}]
                     (when (identical? (.-target e) el)
                       (when-let [target (.first-enabled ^CheckboxGroupController api)]
                         (dom/move-focus! target {}))))}}

      :group-input
      {:attrs (fn [state _]
                {:type "checkbox"
                 :form (:form state)
                 :required (when (:required? state) true)
                 :disabled (when (:disabled? state) true)
                 :aria-hidden "true"
                 :tabindex "-1"})
       :bind (fn [^js el {:keys [store]}]
               (let [sync-el! (fn []
                                (let [st (store/store-get store)]
                                  (set! (.-checked el) (boolean (seq (:value st))))
                                  (set! (.-disabled el) (boolean (:disabled? st)))
                                  (set! (.-required el) (boolean (:required? st)))))
                     unsub (store/store-subscribe store (fn [_] (sync-el!)) {})]
                 (sync-el!)
                 unsub))}}}))

;; ============================================================================
;; 2. Checkbox (`checkbox/primitive`)
;; ============================================================================

(defn normalize-checked [v]
  (cond
    (= v :indeterminate) :indeterminate
    (boolean v) true
    :else false))

(defn unwrap-group ^CheckboxGroupController [g]
  (when g
    (let [inst (if (satisfies? p/IPrimitiveHandle g)
                 (p/-unwrap-instance g)
                 g)
          api (if (or (instance? store/Instance inst) (map? inst))
                (:api inst)
                inst)]
      (when (instance? CheckboxGroupController api)
        api))))

(defn group-derived-state [^CheckboxGroupController grp opts]
  (when grp
    (let [parent? (boolean (:parent? opts))
          k (if (contains? opts :value) (:value opts) "on")]
      {:checked? (if parent?
                   (.parent-checked grp)
                   (.checked? grp k))
       :controls (when parent?
                   (let [ids (.child-ids grp)]
                     (when (seq ids) ids)))
       :name (when-not parent? (or (:name opts) (.name-val grp)))
       :disabled? (or (boolean (:disabled? opts)) (.disabled? grp))
       :read-only? (or (boolean (:read-only? opts)) (.read-only? grp))
       :form (or (:form opts) (.form-val grp))})))

(modern/defclass CheckboxController
  (field store)
  (field options-fn)
  (field change-fn)
  (field element-fn)
  (field prev-checked false)
  (field ^boolean changed? false)
  (field group-unsub nil)
  (field active-group nil)

  (constructor [this ctx]
    (let [st (:store ctx)
          opt-fn (:options ctx)
          el-fn (:element ctx)
          on-options (:on-options ctx)
          on-destroy (:on-destroy ctx)]
      (set! store st)
      (set! options-fn opt-fn)
      (set! change-fn (:change ctx))
      (set! element-fn el-fn)
      (set! prev-checked (:checked? (store/store-get st)))
      (set! changed? false)
      (set! group-unsub nil)
      (set! active-group nil)
      (.attach-group! this (unwrap-group (:group (opt-fn))))
      (on-options
        (fn [next-opts _]
          (.attach-group! this (unwrap-group (:group next-opts)))))
      (let [unsub (store/store-subscribe st
                    (fn [{:keys [next]}]
                      (let [c (:checked? next)]
                        (when (not= c prev-checked)
                          (let [was prev-checked]
                            (set! prev-checked c)
                            (set! changed? true)
                            (when (and (= c false) (not= was false) (some? (el-fn :indicator)))
                              (store/store-set! st {:exiting? true}))))))
                    {})]
        (on-destroy
          (fn []
            (unsub)
            (.detach-group! this))))))

  Object
  (has-changed? [_]
    changed?)

  (detach-group! [_]
    (when group-unsub
      (group-unsub)
      (set! group-unsub nil))
    (set! active-group nil))

  (attach-group! [this ^CheckboxGroupController grp]
    (when-not (identical? grp active-group)
      (.detach-group! this)
      (when grp
        (set! active-group grp)
        (let [follow! (fn []
                        (when-let [derived (group-derived-state grp (options-fn))]
                          (store/store-set! store derived)))]
          (set! group-unsub (.subscribe grp (fn [_] (follow!))))
          (follow!)))))

  (finish-exit! [_]
    (store/store-set! store {:exiting? false}))

  (bind-group-element! [_ ^js el]
    (let [opts (options-fn)
          ^CheckboxGroupController grp (unwrap-group (:group opts))]
      (if-not grp
        (fn [])
        (if (:parent? opts)
          (fn [])
          (let [k (:value (store/store-get store))
                leave-box (volatile! (.register! grp k el #(:disabled? (store/store-get store))))
                prev-val (volatile! k)
                prev-dis (volatile! (:disabled? (store/store-get store)))
                unsub (store/store-subscribe store
                        (fn [{:keys [next]}]
                          (let [v (:value next)
                                d (:disabled? next)]
                            (cond
                              (not= v @prev-val)
                              (do
                                (vreset! prev-val v)
                                (when-let [f @leave-box] (f))
                                (vreset! leave-box (.register! grp v el #(:disabled? (store/store-get store)))))

                              (not= d @prev-dis)
                              (.queue-refresh! grp))
                            (vreset! prev-dis d)))
                        {})]
            (fn []
              (unsub)
              (when-let [f @leave-box] (f))))))))

  p/IToggle
  (-checked? [_]
    (:checked? (store/store-get store)))

  (-set-checked! [_ next-v details]
    (let [st (store/store-get store)]
      (when-not (or (:disabled? st) (:read-only? st))
        (let [norm (normalize-checked next-v)
              opts (options-fn)
              ^CheckboxGroupController grp (unwrap-group (:group opts))]
          (if grp
            (let [{:keys [reason event]} details
                  grp-details {:reason (if (= reason :press) :item-press reason)
                               :event event}
                  parent? (boolean (:parent? opts))
                  accepted? (if parent?
                              (.set-all! grp (and (= norm true) (not (.all-enabled-checked? grp))) grp-details)
                              (.set-child! grp (:value st) (= norm true) grp-details))]
              (when accepted?
                (let [next-c (if parent? (.parent-checked grp) (.checked? grp (:value st)))]
                  (change-fn :checked? next-c details)))
              accepted?)
            (change-fn :checked? norm details))))))

  (-toggle-checked! [this details]
    (let [cur (:checked? (store/store-get store))]
      (p/-set-checked! this (not= true cur) details))))

(def primitive
  (store/define-primitive
    {:name ::checkbox
     :controlled #{:checked?}
     :live #{:controls}
     :state (fn [opts]
              (let [grp (unwrap-group (:group opts))
                    derived (group-derived-state grp opts)
                    init-c (if derived
                             (:checked? derived)
                             (normalize-checked
                               (if (contains? opts :checked?)
                                 (:checked? opts)
                                 (:default-checked? opts false))))]
                {:checked? init-c
                 :disabled? (boolean (or (:disabled? derived) (:disabled? opts)))
                 :read-only? (boolean (or (:read-only? derived) (:read-only? opts)))
                 :required? (boolean (:required? opts))
                 :name (if derived (:name derived) (:name opts))
                 :value (if (contains? opts :value) (:value opts) "on")
                 :form (if derived (:form derived) (:form opts))
                 :exiting? false
                 :controls (:controls derived)}))
     :sync (fn [_state opts]
             (let [grp (unwrap-group (:group opts))
                   derived (group-derived-state grp opts)]
               (if derived
                 (assoc derived
                   :required? (boolean (:required? opts))
                   :value (if (contains? opts :value) (:value opts) "on"))
                 (cond-> {:disabled? (boolean (:disabled? opts))
                          :read-only? (boolean (:read-only? opts))
                          :required? (boolean (:required? opts))
                          :name (:name opts)
                          :value (if (contains? opts :value) (:value opts) "on")
                          :form (:form opts)}
                   (contains? opts :checked?)
                   (assoc :checked? (normalize-checked (:checked? opts)))))))
     :api (fn [ctx]
            (CheckboxController. ctx))
     :slots
     {:root
      {:role "checkbox"
       :focus :tab-stop
       :state (fn [state _]
                (let [c (:checked? state)]
                  {:checked? c
                   :indeterminate? (= :indeterminate c)
                   :disabled? (:disabled? state)
                   :read-only? (:read-only? state)
                   :required? (:required? state)}))
       :attrs (fn [state {:keys [id el]}]
                (let [{:keys [checked? disabled? read-only? required?]} state
                      other? (= :other (dom/button-element el))]
                  (merge
                    {:id id
                     :type "button"
                     ;; Native buttons are tab stops already; preserve any author-supplied tabindex on them.
                     :tabindex (when (and other? (not disabled?)) "0")
                     :aria-checked (cond
                                     (= :indeterminate checked?) "mixed"
                                     checked? "true"
                                     :else "false")
                     :aria-readonly (when read-only? "true")
                     :aria-required (when required? "true")
                     :disabled (when disabled? true)
                     :data-readonly (when read-only? "")
                     :data-required (when required? "")}
                    (store/checked-attrs checked?)
                    (store/disabled-attrs disabled?))))
       :live (fn [state _]
               {:aria-controls (:controls state)})
       :press (fn [{:keys [api]} event]
                (p/-toggle-checked! api {:reason :press :event event}))
       :bind (fn [el {:keys [api]}]
               (.bind-group-element! ^CheckboxController api el))}

      :indicator
      {:present (fn [state {:keys [props]}]
                  (boolean (or (:keep-mounted? props)
                               (not= false (:checked? state))
                               (:exiting? state))))
       :state (fn [state _]
                (let [c (:checked? state)]
                  {:checked? c
                   :indeterminate? (= :indeterminate c)
                   :disabled? (:disabled? state)}))
       :attrs (fn [state _]
                (merge
                  {:aria-hidden "true"}
                  (store/checked-attrs (:checked? state))
                  (store/disabled-attrs (:disabled? state))))
       :bind (fn [^js el {:keys [api store props]}]
               (let [^CheckboxController ctrl api
                     shown (volatile! (not= false (:checked? (store/store-get store))))
                     stop-anim (volatile! nil)]
                 (when (and @shown (.has-changed? ctrl))
                   (vreset! stop-anim (layers/animate-in! el)))
                 (let [unsub (store/store-subscribe store
                               (fn [{:keys [next]}]
                                 (let [c (:checked? next)
                                       now-shown (not= false c)
                                       exiting? (:exiting? next)]
                                   (when (not= now-shown @shown)
                                     (vreset! shown now-shown)
                                     (when-let [s @stop-anim] (s) (vreset! stop-anim nil))
                                     (if now-shown
                                       (vreset! stop-anim (layers/animate-in! el))
                                       (when (or exiting? (:keep-mounted? props))
                                         (vreset! stop-anim
                                           (layers/animate-out! el
                                             (fn []
                                               (vreset! stop-anim nil)
                                               (.finish-exit! ctrl)))))))))
                               {})]
                   (fn []
                     (unsub)
                     (when-let [s @stop-anim] (s))))))}

      :input
      {:attrs (fn [state _]
                {:type "checkbox"
                 :name (:name state)
                 :value (let [v (:value state)]
                          (cond
                            (nil? v) "on"
                            (keyword? v) (name v)
                            :else (str v)))
                 :form (:form state)
                 :required (when (:required? state) true)
                 :disabled (when (:disabled? state) true)
                 :aria-hidden "true"
                 :tabindex "-1"})
       :bind (fn [^js el {:keys [store]}]
               (let [sync-el! (fn []
                                (let [st (store/store-get store)
                                      c (:checked? st)]
                                  (set! (.-checked el) (= true c))
                                  (set! (.-indeterminate el) (= :indeterminate c))
                                  (set! (.-disabled el) (boolean (:disabled? st)))
                                  (set! (.-required el) (boolean (:required? st)))))
                     unsub (store/store-subscribe store (fn [_] (sync-el!)) {})]
                 (sync-el!)
                 unsub))}}}))
