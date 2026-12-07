(ns shadow.grove.ui.primitives.switch
  "Accessible binary toggle switch primitive (`role=\"switch\"`).
   Supports controlled/uncontrolled `:checked?`, `:disabled?`, `:read-only?`,
   Space/Enter activation, and cancelable `:on-checked-change`."
  (:require
    [shadow.cljs.modern :as modern]
    [shadow.grove.ui.protocols :as p]
    [shadow.grove.ui.store :as store]))

(modern/defclass SwitchController
  (field store)
  (field change-fn)

  (constructor [this ctx]
    (set! store (:store ctx))
    (set! change-fn (:change ctx)))

  p/IToggle
  (-checked? [_]
    (boolean (:checked? (store/store-get store))))

  (-set-checked! [_ next-v details]
    (let [st (store/store-get store)]
      (when-not (or (:disabled? st) (:read-only? st))
        (change-fn :checked? (boolean next-v) details))))

  (-toggle-checked! [this details]
    (p/-set-checked! this (not (:checked? (store/store-get store))) details)))

(def primitive
  (store/define-primitive
    {:name ::switch
     :controlled #{:checked?}
     :state (fn [opts]
              {:checked? (boolean (if (contains? opts :checked?)
                                    (:checked? opts)
                                    (:default-checked? opts false)))
               :disabled? (boolean (:disabled? opts))
               :read-only? (boolean (:read-only? opts))})
     :sync (fn [_state opts]
             (cond-> {:disabled? (boolean (:disabled? opts))
                      :read-only? (boolean (:read-only? opts))}
               (contains? opts :checked?) (assoc :checked? (boolean (:checked? opts)))))
     :api (fn [ctx]
            (SwitchController. ctx))
     :slots
     {:root
      {:role "switch"
       :focus :tab-stop
       :state (fn [state _]
                {:checked? (:checked? state)
                 :disabled? (:disabled? state)
                 :read-only? (:read-only? state)})
       :attrs (fn [state _]
                (let [{:keys [checked? disabled? read-only?]} state]
                  (merge
                    {:type "button"
                     :tabindex (if disabled? nil "0")
                     :aria-checked (if checked? "true" "false")
                     :aria-readonly (when read-only? "true")
                     :disabled (when disabled? true)
                     :data-readonly (when read-only? "")}
                    (store/checked-attrs checked?)
                    (store/disabled-attrs disabled?))))
       :press (fn [{:keys [api]} event]
                (p/-toggle-checked! api {:reason :press :event event}))}

      :thumb
      {:attrs (fn [state _]
                (merge
                  {:aria-hidden "true"}
                  (store/checked-attrs (:checked? state))
                  (store/disabled-attrs (:disabled? state))))}}}))
