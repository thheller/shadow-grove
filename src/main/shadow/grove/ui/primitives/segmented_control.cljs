(ns shadow.grove.ui.primitives.segmented-control
  "Accessible segmented control primitive (`role=\"radiogroup\"` / `role=\"radio\"`) with roving
   tabindex, 4-way arrow selection, activation-direction tracking, and sliding indicator.

   Exports:
   - `primitive` — `define-primitive` spec (`::segmented-control`, controlled `#{:value}`,
     live `#{:stop}`).

   Options:
   - Static (`ui/use`): `:default-value` (nil), `:loop?` (`true`), `:on-value-change`,
     `:on-value-commit`.
   - Synced (`ui/sync!`): `:value` (controlled), `:orientation` (`:horizontal`),
     `:disabled?` (`false`), `:read-only?` (`false`).

   Slots & Props:
   - `:root` — container (`role=\"radiogroup\"`, `aria-orientation`, `aria-readonly`,
     `data-orientation`, `data-activation-direction`, `data-readonly`, `data-disabled`).
   - `:item` (`{:value k :disabled? bool}`) — option button (`role=\"radio\"`, roving
     `tabindex`, `aria-checked`, `data-selected`, `data-checked`/`data-unchecked`,
     `data-disabled`).
   - `:indicator` — sliding active indicator (`aria-hidden=\"true\"`, `data-orientation`,
     `data-activation-direction`, `data-visible`; always mounted, no `ui/when-present`).
   - CSS custom vars (on `:indicator`): `--indicator-left`, `--indicator-top`,
     `--indicator-width`, `--indicator-height`.

   Events:
   - `::value-change` (`:on-value-change`) and `::value-commit` (`:on-value-commit`), payload
     `{:value :reason :source}` (change cancelable via `(ui/cancel! ctrl)`).

   Example:
     (defc layout-strip []
       (ref seg (ui/use segmented/primitive {:default-value :auto}))
       (bind {:keys [value]} (ui/sync! seg))
       (render
         (<< [:div {:ui/part [seg :root]}
              [:span {:ui/part [seg :indicator]}]
              (sg/each [:auto :eco :boost] identity [k]
                (<< [:button {:ui/part [seg :item {:value k}]} (name k)]))])"
  (:require
    [shadow.cljs.modern :as modern]
    [shadow.grove.ui.behavior.roving :as roving]
    [shadow.grove.ui.protocols :as p]
    [shadow.grove.ui.store :as store]))

(modern/defclass SegmentedController
  (field store)
  (field change-fn)
  (field commit-fn)
  (field element-fn)
  (field roving)

  (constructor [this ctx]
    (let [st (:store ctx)
          options (:options ctx)
          el-fn (:element ctx)
          on-destroy (:on-destroy ctx)]
      (set! store st)
      (set! change-fn (:change ctx))
      (set! commit-fn (:commit ctx))
      (set! element-fn el-fn)
      (set! roving
        (roving/create-roving-focus ctx
          {:slot :item
           :key :stop
           :orientation (constantly :both)
           :loop? (fn [] (if (contains? (options) :loop?)
                           (boolean (:loop? (options)))
                           true))
           :disabled? (fn [entry]
                        (or (:disabled? (store/store-get st))
                            (boolean (get-in entry [:props :disabled?]))))
           :preferred? (fn [entry]
                         (= (:key entry) (:value (store/store-get st))))}))
      (let [unsub (store/store-subscribe st
                    (fn [{:keys [changed prev next]}]
                      (when (contains? changed :value)
                        (let [prev-v (:value prev)
                              next-v (:value next)
                              ^js prev-el (when (some? prev-v) (el-fn :item prev-v))
                              ^js next-el (when (some? next-v) (el-fn :item next-v))
                              dir (if (and prev-el next-el)
                                    (roving/direction-between
                                      (.getBoundingClientRect prev-el)
                                      (.getBoundingClientRect next-el)
                                      (:orientation next))
                                    :none)]
                          (store/store-set! st {:direction dir}))))
                    {})]
        (on-destroy unsub))))

  Object
  (root-el [_]
    (element-fn :root))

  (active-el [_]
    (let [v (:value (store/store-get store))]
      (when (some? v)
        (element-fn :item v))))

  p/IValue
  (-value [_]
    (:value (store/store-get store)))

  (-set-value! [_ next-v details]
    (let [st (store/store-get store)]
      (when-not (or (:disabled? st) (:read-only? st))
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
    {:name ::segmented-control
     :controlled #{:value}
     :live #{:stop}
     :state (fn [opts]
              {:value (if (contains? opts :value)
                        (:value opts)
                        (:default-value opts))
               :stop nil
               :direction :none
               :orientation (or (:orientation opts) :horizontal)
               :disabled? (boolean (:disabled? opts))
               :read-only? (boolean (:read-only? opts))})
     :sync (fn [_state opts]
             (cond-> {:orientation (or (:orientation opts) :horizontal)
                      :disabled? (boolean (:disabled? opts))
                      :read-only? (boolean (:read-only? opts))}
               (contains? opts :value) (assoc :value (:value opts))))
     :api (fn [ctx]
            (SegmentedController. ctx))
     :slots
     {:root
      {:role "radiogroup"
       :keys {:none "arrow keys handled on focused :item via roving focus"}
       :attrs (fn [state _]
                (merge
                  {:aria-orientation (name (:orientation state))
                   :aria-readonly (when (:read-only? state) "true")
                   :data-orientation (name (:orientation state))
                   :data-activation-direction (name (or (:direction state) :none))
                   :data-readonly (when (:read-only? state) "")}
                  (store/disabled-attrs (:disabled? state))))}

      :item
      {:role "radio"
       :focus :roving
       :selects {:value (store/by-value (fn [{:keys [key]}] [key]))
                 :stop (store/by-value (fn [{:keys [key]}] [key]))}
       :state (fn [state {:keys [key props]}]
                {:selected? (= (:value state) key)
                 :disabled? (boolean (or (:disabled? state) (:disabled? props)))})
       :attrs (fn [state {:keys [key props]}]
                (let [selected? (= (:value state) key)
                      disabled? (boolean (or (:disabled? state) (:disabled? props)))]
                  (merge
                    {:type "button"
                     :aria-checked (if selected? "true" "false")
                     :disabled (when disabled? true)
                     :data-selected (when selected? "")}
                    (store/checked-attrs selected?)
                    (store/disabled-attrs disabled?))))
       :live (fn [state {:keys [api props] :as part}]
               (let [disabled? (boolean (or (:disabled? state) (:disabled? props)))]
                 {:tabindex (if disabled? "-1" (p/-roving-tab-index api state part))}))
       :press (fn [{:keys [api key props store]} event]
                (when-not (or (:disabled? (store/store-get store)) (:disabled? props))
                  (p/-set-value! api key {:reason :press :event event})))
       :on {:keydown (fn [event {:keys [api el]}]
                       (when-let [moved (p/-roving-keydown api event el)]
                         (p/-set-value! api (:key moved) {:reason :arrow-key :event event})))}
       :bind (fn [el part]
               (p/-roving-bind (:api part) el part))}

      :indicator
      {:attrs (fn [state _]
                {:aria-hidden "true"
                 :data-orientation (name (:orientation state))
                 :data-activation-direction (name (or (:direction state) :none))})
       :bind (fn [el {:keys [api store]}]
               (let [^SegmentedController ctrl api]
                 (roving/bind-indicator! el
                   {:list-el #(.root-el ctrl)
                    :active-el #(.active-el ctrl)
                    :subscribe-fn (fn [cb]
                                    (store/store-subscribe store
                                      (fn [{:keys [live-only?]}]
                                        (when-not live-only? (cb)))
                                      {}))})))}}}))
