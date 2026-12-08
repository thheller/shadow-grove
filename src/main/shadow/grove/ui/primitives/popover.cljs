(ns shadow.grove.ui.primitives.popover
  "Accessible anchored Popover (`role=\"dialog\"`) and hover/focus Tooltip (`role=\"tooltip\"`)
   primitives over Top-Layer `behavior/popup` with collision avoidance and payload handoff.

   Exports: `primitive` (`::popover`), `tooltip-primitive` (`::tooltip`).

   Options:
   - Static (`ui/use`): `:id`, `:default-open?` (`false`), `:default-payload`,
     `:outside-press` (`:pointerdown`), `:positioned?` (`true`), `:on-open-change`,
     `:on-payload-change`, `:on-dismiss-attempt`.
   - Synced (`ui/sync!`) / live popup options: `:open?`, `:payload` (controlled), `:modal?` (`false`),
     `:trap-focus?` (`false`), `:dismissible?` (`true`), `:anchor`, `:side` (`:bottom` popover, `:top`
     tooltip), `:align` (`:start` popover, `:center` tooltip), `:side-offset`, `:align-offset`,
     `:collision-padding` (`8`), `:arrow-padding` (`8`), `:close-on-anchor-hidden?` (`true`),
     `:initial-focus` (`:auto` | `:none` | `:content` | selector | fn), `:final-focus` (`:trigger`
     | `:none` | selector | fn), plus tooltip `:delay` (`250`), `:close-delay` (`120`), `:close-on-press?` (`true`).

   Slots & Props:
   - `:trigger` (keyed `:id`/`:value`/`:index`, props `:payload`, `:disabled?`) — `aria-haspopup=\"dialog\"`,
     `aria-expanded`, `aria-controls` on popover; `aria-describedby` on tooltip; `data-open`/`data-closed`,
     `data-disabled`.
   - `:content` (`ui/when-present`, props `:keep-mounted?`, `:anchor`, `:side`, `:align`, `:side-offset`,
     `:align-offset`, `:collision-padding`, `:arrow-padding`) — `role=\"dialog\"` or `\"tooltip\"`,
     `data-open`/`data-closed`, `data-side`, `data-align`, `data-starting-style`/`data-ending-style`;
     `--available-width`, `--available-height`, `--anchor-width`, `--anchor-height`, `--transform-origin`,
     `--arrow-offset`.
   - `:arrow` (`aria-hidden=\"true\"`, `data-side`, `data-align`, `--arrow-offset`),
     `:title`, `:description`, `:close` (popover only).

   Events: `::popover/open-change`, `::popover/payload-change` (`{:value :reason :source}`),
   `::popover/dismiss-attempt` (`{:reason}` when `:dismissible? false`).

   Example:
   ```clojure
   (defc info-popover []
     (ref pop (ui/use popover/primitive {:side :bottom :align :start}))
     (render
       (<< [:button {:ui/part [pop :trigger]} \"Info\"]
           (ui/when-present [pop :content]
             (<< [:div {:ui/part [pop :content]}
                  [:div {:ui/part [pop :arrow]}]
                  [:h3 {:ui/part [pop :title]} \"Details\"]
                  [:button {:ui/part [pop :close]} \"Done\"]])))))
   ```"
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
