(ns shadow.grove.ui.primitives.switch
  "Accessible binary toggle switch primitive (`role=\"switch\"`, `aria-checked`) with
   controlled/uncontrolled checked state, read-only/disabled guards, and cancelable changes.

   Exports:
   - `primitive` — `define-primitive` spec (`::switch`, controlled `#{:checked?}`).

   Options:
   - Static (`ui/use`): `:default-checked?` (`false`), `:on-checked-change`.
   - Synced (`ui/sync!`): `:checked?` (controlled), `:disabled?` (`false`),
     `:read-only?` (`false`).

   Slots & Props:
   - `:root` — interactive switch (`role=\"switch\"`, `type=\"button\"`, `tabindex`,
     `aria-checked`, `aria-readonly`, `disabled`, `data-checked`/`data-unchecked`,
     `data-readonly`, `data-disabled`).
   - `:thumb` — decorative knob (`aria-hidden=\"true\"`, `data-checked`/`data-unchecked`,
     `data-disabled`).
   - All slots stay mounted (no `ui/when-present`); no part-props or CSS custom vars.

   Events:
   - `::checked-change` (`:on-checked-change`), payload `{:value :reason :source}`
     (cancelable via `(ui/cancel! ctrl)`).

   Example:
     (defc mute-switch []
       (ref sw (ui/use switch/primitive {:default-checked? false}))
       (bind {:keys [checked?]} (ui/sync! sw))
       (render
         (<< [:button {:aria-label \"Mute\" :ui/part [sw :root]}
              [:span {:ui/part [sw :thumb]}]])))"
  (:require
    [shadow.cljs.modern :as modern]
    [shadow.grove.ui.dom :as dom]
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
       :attrs (fn [state {:keys [el]}]
                (let [{:keys [checked? disabled? read-only?]} state
                      other? (= :other (dom/button-element el))]
                  (merge
                    {:type "button"
                     ;; Native buttons are tab stops already; preserve any author-supplied tabindex on them.
                     :tabindex (when (and other? (not disabled?)) "0")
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
