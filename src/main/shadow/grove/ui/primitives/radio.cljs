(ns shadow.grove.ui.primitives.radio
  "Accessible radio group primitive (`role=\"radiogroup\"` / `role=\"radio\"`) with roving focus,
   4-way arrow-key selection, hidden radio inputs, and animated selection indicators.

   Exports:
   - `primitive` — `define-primitive` spec (`::radio`, controlled `#{:value}`, live `#{:stop}`).

   Options:
   - Static (`ui/use`): `:default-value` (nil), `:loop?` (`true`), `:on-value-change`,
     `:on-value-commit`.
   - Synced (`ui/sync!`): `:value` (controlled), `:orientation` (`:vertical`),
     `:disabled?` (`false`), `:read-only?` (`false`), `:required?` (`false`), `:name`, `:form`.

   Slots & Props:
   - `:group` — container (`role=\"radiogroup\"`, `aria-orientation`, `aria-readonly`,
     `aria-required`, `data-orientation`, `data-readonly`, `data-required`, `data-disabled`).
   - `:item` (`{:value k :disabled? bool}`) — radio button (`role=\"radio\"`, roving `tabindex`,
     `aria-checked`, `data-selected`, `data-checked`/`data-unchecked`, `data-disabled`,
     `data-readonly`, `data-required`).
   - `:indicator` (`{:value k :keep-mounted? bool}`, mount via `ui/when-present`) — WAAPI
     enter/exit indicator (`aria-hidden=\"true\"`, `data-checked`/`data-unchecked`, `data-disabled`).
   - `:input` (`{:value k :disabled? bool}`) — hidden native `<input type=\"radio\">`.
   - CSS custom vars: none.

   Events:
   - `::value-change` (`:on-value-change`) and `::value-commit` (`:on-value-commit`), payload
     `{:value :reason :source}` (change cancelable via `(ui/cancel! ctrl)`).

   Example:
     (defc size-radio []
       (ref rad (ui/use radio/primitive {:default-value :m :name \"size\"}))
       (render
         (<< [:div {:ui/part [rad :group]}
              (sg/each [:s :m :l] identity [k]
                (<< [:button {:ui/part [rad :item {:value k}]}
                     (ui/when-present [rad :indicator {:value k}]
                       (<< [:span {:ui/part [rad :indicator {:value k}]} \"*\"]))
                     (name k)]))])"
  (:require
    [shadow.cljs.modern :as modern]
    [shadow.grove.ui.behavior.layers :as layers]
    [shadow.grove.ui.behavior.roving :as roving]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.protocols :as p]
    [shadow.grove.ui.store :as store]))

(modern/defclass RadioGroupController
  (field store)
  (field options-fn)
  (field change-fn)
  (field commit-fn)
  (field element-fn)
  (field parts-fn)
  (field roving)
  (field prev-value nil)
  (field ^boolean changed? false)

  (constructor [this ctx]
    (let [st (:store ctx)
          opt-fn (:options ctx)
          el-fn (:element ctx)
          on-destroy (:on-destroy ctx)]
      (set! store st)
      (set! options-fn opt-fn)
      (set! change-fn (:change ctx))
      (set! commit-fn (:commit ctx))
      (set! element-fn el-fn)
      (set! parts-fn (:parts ctx))
      (set! prev-value (:value (store/store-get st)))
      (set! changed? false)
      (set! roving
        (roving/create-roving-focus ctx
          {:slot :item
           :key :stop
           :orientation (constantly :both)
           :loop? (fn [] (if (contains? (opt-fn) :loop?)
                           (boolean (:loop? (opt-fn)))
                           true))
           :disabled? (fn [entry]
                        (or (:disabled? (store/store-get st))
                            (boolean (get-in entry [:props :disabled?]))))
           :preferred? (fn [entry]
                         (= (:key entry) (:value (store/store-get st))))}))
      (let [unsub (store/store-subscribe st
                    (fn [{:keys [next]}]
                      (let [v (:value next)]
                        (when (not= v prev-value)
                          (let [from prev-value]
                            (set! prev-value v)
                            (set! changed? true)
                            (let [exiting (disj (or (:exiting next) #{}) v)
                                  exiting' (if (and (some? from)
                                                    (some? (el-fn :indicator from)))
                                             (conj exiting from)
                                             exiting)]
                              (when (not= exiting' (:exiting next))
                                (store/store-set! st {:exiting exiting'})))
                            (p/-roving-check! this)))))
                    {})]
        (on-destroy unsub))))

  Object
  (has-changed? [_]
    changed?)

  (finish-exit! [_ k]
    (let [cur (:exiting (store/store-get store))]
      (when (contains? cur k)
        (store/store-set! store {:exiting (disj cur k)}))))

  p/IValue
  (-value [_]
    (:value (store/store-get store)))

  (-set-value! [_ next-v details]
    (let [st (store/store-get store)
          item-dis? (when (some? next-v)
                      (boolean
                        (some (fn [part]
                                (when (= next-v (:key part))
                                  (get-in part [:props :disabled?])))
                              (parts-fn :item))))]
      (if (or (:disabled? st) (:read-only? st) item-dis?)
        false
        (change-fn :value next-v details))))

  (-commit-value! [_ details]
    (let [st (store/store-get store)]
      (when-not (or (:disabled? st) (:read-only? st))
        (commit-fn :value (:value st) details))))

  p/IRoving
  (-roving-items [_] (p/-roving-items roving))
  (-roving-check! [_] (p/-roving-check! roving))
  (-roving-tab-index [_ state part] (p/-roving-tab-index roving state part))
  (-roving-focus! [_ item-key] (p/-roving-focus! roving item-key))
  (-roving-keydown [_ event el] (p/-roving-keydown roving event el))
  (-roving-bind [_ el part] (p/-roving-bind roving el part)))

(def primitive
  (store/define-primitive
    {:name ::radio
     :controlled #{:value}
     :live #{:stop}
     :state (fn [opts]
              {:value (if (contains? opts :value)
                        (:value opts)
                        (:default-value opts))
               :stop nil
               :exiting #{}
               :orientation (or (:orientation opts) :vertical)
               :disabled? (boolean (:disabled? opts))
               :read-only? (boolean (:read-only? opts))
               :required? (boolean (:required? opts))
               :name (:name opts)
               :form (:form opts)})
     :sync (fn [_state opts]
             (cond-> {:orientation (or (:orientation opts) :vertical)
                      :disabled? (boolean (:disabled? opts))
                      :read-only? (boolean (:read-only? opts))
                      :required? (boolean (:required? opts))
                      :name (:name opts)
                      :form (:form opts)}
               (contains? opts :value) (assoc :value (:value opts))))
     :api (fn [ctx]
            (RadioGroupController. ctx))
     :slots
     {:group
      {:role "radiogroup"
       :keys {:none "arrow keys handled on focused :item via roving focus"}
       :state (fn [state _]
                {:value (:value state)
                 :disabled? (:disabled? state)
                 :read-only? (:read-only? state)
                 :required? (:required? state)
                 :orientation (:orientation state)})
       :attrs (fn [state _]
                (let [{:keys [orientation disabled? read-only? required?]} state]
                  (merge
                    {:aria-orientation (name orientation)
                     :data-orientation (name orientation)
                     :aria-readonly (when read-only? "true")
                     :aria-required (when required? "true")
                     :data-readonly (when read-only? "")
                     :data-required (when required? "")}
                    (store/disabled-attrs disabled?))))
       :on {:click (fn [^js e {:keys [api el]}]
                     (when (identical? (.-target e) el)
                       (p/-roving-focus! api nil)))}}

      :item
      {:role "radio"
       :focus :roving
       :selects {:value (store/by-value (fn [{:keys [key]}] [key nil]))
                 :stop (store/by-value (fn [{:keys [key]}] [key nil]))}
       :state (fn [state {:keys [key props]}]
                {:checked? (= (:value state) key)
                 :disabled? (boolean (or (:disabled? state) (:disabled? props)))
                 :read-only? (:read-only? state)
                 :required? (:required? state)})
       :attrs (fn [state {:keys [key props]}]
                (let [checked? (= (:value state) key)
                      disabled? (boolean (or (:disabled? state) (:disabled? props)))]
                  (merge
                    {:type "button"
                     :aria-checked (if checked? "true" "false")
                     :disabled (when disabled? true)
                     :data-selected (when checked? "")
                     :data-readonly (when (:read-only? state) "")
                     :data-required (when (:required? state) "")}
                    (store/checked-attrs checked?)
                    (store/disabled-attrs disabled?))))
       :live (fn [state {:keys [api props] :as part}]
               (let [disabled? (boolean (or (:disabled? state) (:disabled? props)))]
                 {:tabindex (if disabled? "-1" (p/-roving-tab-index api state part))}))
       :press (fn [{:keys [api key props store]} event]
                (when-not (or (:disabled? (store/store-get store)) (:disabled? props))
                  (p/-set-value! api key {:reason :press :event event})))
       :on {:keydown (fn [^js event {:keys [api el store]}]
                       (when (and (not (or (.-shiftKey event) (.-altKey event) (.-ctrlKey event) (.-metaKey event)))
                                  (contains? #{"ArrowDown" "ArrowUp" "ArrowLeft" "ArrowRight"} (.-key event)))
                         (when-let [moved (p/-roving-keydown api event el)]
                           (when (and (not= (:key moved) (:from moved))
                                      (not (:read-only? (store/store-get store))))
                             (p/-set-value! api (:key moved) {:reason :arrow-key :event event})))))}
       :bind (fn [el part]
               (p/-roving-bind (:api part) el part))}

      :indicator
      {:selects {:value (store/by-value (fn [{:keys [key]}] [key]))
                 :exiting (fn [{:keys [key]}] [key])}
       :present (fn [state {:keys [key props]}]
                  (boolean (or (:keep-mounted? props)
                               (= (:value state) key)
                               (contains? (:exiting state) key))))
       :state (fn [state {:keys [key props]}]
                {:checked? (= (:value state) key)
                 :disabled? (boolean (or (:disabled? state) (:disabled? props)))})
       :attrs (fn [state {:keys [key props]}]
                (let [checked? (= (:value state) key)
                      disabled? (boolean (or (:disabled? state) (:disabled? props)))]
                  (merge
                    {:aria-hidden "true"}
                    (store/checked-attrs checked?)
                    (store/disabled-attrs disabled?))))
       :bind (fn [^js el {:keys [api key store props]}]
               (let [^RadioGroupController ctrl api
                     shown (volatile! (= (:value (store/store-get store)) key))
                     stop-anim (volatile! nil)]
                 (when (and @shown (.has-changed? ctrl))
                   (vreset! stop-anim (layers/animate-in! el)))
                 (let [unsub (store/store-subscribe store
                               (fn [{:keys [next]}]
                                 (let [now-shown (= (:value next) key)
                                       exiting? (contains? (:exiting next) key)]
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
                                               (.finish-exit! ctrl key)))))))))
                               {:value [key] :exiting [key]})]
                   (fn []
                     (unsub)
                     (when-let [s @stop-anim] (s))))))}

      :input
      {:attrs (fn [state {:keys [id key props]}]
                {:type "radio"
                 :name (or (:name state) (when (:required? state) id))
                 :value (if (keyword? key) (name key) (str key))
                 :form (:form state)
                 :required (when (:required? state) true)
                 :disabled (when (or (:disabled? state) (:disabled? props)) true)
                 :aria-hidden "true"
                 :tabindex "-1"})
       :bind (fn [^js el {:keys [key props store]}]
               (let [sync-el! (fn []
                                (let [st (store/store-get store)]
                                  (set! (.-checked el) (= (:value st) key))
                                  (set! (.-disabled el) (boolean (or (:disabled? st) (:disabled? props))))
                                  (set! (.-required el) (boolean (:required? st)))))
                     unsub (store/store-subscribe store (fn [_] (sync-el!)) {:value [key]})]
                 (sync-el!)
                 unsub))}}}))
