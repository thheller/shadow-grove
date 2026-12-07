(ns shadow.grove.ui.primitives.popover
  "Accessible Popover and Tooltip primitives.
   - `primitive` (:popover): positioned in Top Layer with flip/clamp collision avoidance,
     `--anchor-width` / `--available-height` / `--transform-origin` CSS vars, and multi-trigger payload handoff.
   - `tooltip-primitive` (:tooltip): non-modal hover/focus tooltip (`role=\"tooltip\"`)
     with configurable open/close delay and `aria-describedby` linking."
  (:require
    [shadow.grove.ui.behavior.popup :as popup]
    [shadow.grove.ui.store :as store]))

(def primitive
  (store/define-primitive
    {:name ::popover
     :controlled #{:open? :payload}
     :state popup/popup-state
     :sync popup/popup-sync
     :api (fn [ctx]
            (popup/create-popup ctx {:preset :popover}))
     :slots
     {:trigger (popup/popup-trigger-slot {:haspopup "dialog"})
      :content (popup/popup-content-slot {:role "dialog" :modal-attr? false})
      :arrow (popup/popup-arrow-slot)
      :title (popup/popup-title-slot)
      :description (popup/popup-description-slot)
      :close (popup/popup-close-slot)}}))

(def tooltip-primitive
  (store/define-primitive
    {:name ::tooltip
     :controlled #{:open? :payload}
     :state popup/popup-state
     :sync popup/popup-sync
     :api (fn [ctx]
            (popup/create-popup ctx {:preset :tooltip}))
     :slots
     {:trigger
      (store/compose-slot
        (popup/popup-trigger-slot {:haspopup nil :hover? true :close-on-press? true})
        {:attrs (fn [state {:keys [id key]}]
                  (let [active? (or (nil? (:trigger state)) (= (:trigger state) key))
                        open? (and (:open? state) active?)]
                    {:aria-controls nil
                     :aria-expanded nil
                     :aria-haspopup nil
                     :aria-describedby (when open? (str id "-content"))}))})

      :content
      (store/compose-slot
        (popup/popup-content-slot {:role "tooltip" :modal-attr? false :hover? true})
        {:attrs (fn [_ _]
                  {:tabindex nil
                   :aria-labelledby nil
                   :aria-describedby nil
                   :aria-modal nil})})

      :arrow (popup/popup-arrow-slot)}}))
