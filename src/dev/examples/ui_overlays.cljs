(ns examples.ui-overlays
  "Overlay primitives (`popover`, `tooltip`, `dialog`, `alert-dialog`, `drawer`, and
   `toast`) render in the browser's native Top Layer (`popover=\"manual\"`), so they
   escape `overflow: clip` and stacking contexts without [portal](/portal/) wrappers or
   `z-index` coordination.

   All overlays share one global layer stack (`shadow.grove.ui.behavior.layers`):

   - **Escape** dismisses only the topmost active layer, unwinding nested overlays one
     level at a time.
   - **Modal overlays** (`dialog`, `alert-dialog`, `drawer`) trap `Tab` focus, mark
     background siblings `inert`, lock body scroll (ref-counted across nested modals),
     and restore focus to the trigger on close.
   - **Exit animations** run through `ui/when-present`: when `:open?` turns false, the
     slot keeps its DOM node mounted with `data-ending-style` until WAAPI/CSS
     transitions finish, then hides the Top Layer and unmounts.
   - **Persistent layers** (`toast/viewport-primitive`) are exempt from modal `inert`
     and re-promote themselves above newly opened modals."
  (:require
    [examples.common :as c]
    [shadow.grove :as sg :refer (defc deftx << css)]
    [shadow.grove.ui :as ui]
    [shadow.grove.ui.behavior.layers :as layers]
    [shadow.grove.ui.primitives.dialog :as dialog]
    [shadow.grove.ui.primitives.popover :as popover]
    [shadow.grove.ui.primitives.select :as select]
    [shadow.grove.ui.primitives.toast :as toast]))

(defonce app (sg/get-runtime :app))

;; shared modal backdrop used by dialogs, alert dialogs, and drawers
(def $backdrop
  (css :fixed :inset-0
    {:background "rgba(17, 24, 39, 0.35)"
     :opacity "1"
     :transition "opacity 160ms ease"}
    ["&[data-starting-style]" {:opacity "0"}]
    ["&[data-ending-style]" {:opacity "0"}]))

;; ## anchored popover in overflow: clip
;;
;; One `popover/primitive` can serve any number of trigger buttons. Pass each trigger
;; its own `{:id ... :payload ...}` in `:ui/part` and read `:payload` from the function
;; passed to `(ui/when-present [quick-pop :content] (fn [{:keys [payload]}] ...))`.
;; Clicking a second trigger while open moves the anchor and updates the payload in
;; place.
;;
;; Even though the content is declared inside an `overflow: clip` box, `showPopover()`
;; promotes it into the Top Layer so neither the panel nor its arrow gets clipped.
;;
;; Check **Block outside-press** to see synchronous event cancellation: the
;; `::popover/open-change` slot checks `(= :outside-press reason)` and calls
;; `(ui/cancel! ctrl)`, rejecting outside dismissal while `Escape` and the close button
;; still work.

(def $clip-box
  (css :rounded-lg :p-3 :flex :flex-col :gap-2
    {:overflow "clip"
     :border "1px dashed #f59e0b"
     :background "#fffbeb"}))

(def $item-row
  (css :flex :items-center :justify-between :gap-2 :px-3 :py-2 :bg-white :border :border-gray-200 :rounded))

(def $popover
  (css :bg-white :border :border-gray-300 :rounded-lg :shadow-lg :p-3 :flex :flex-col :gap-2
    {:width "18rem"
     :max-width "calc(100vw - 1.5rem)"
     :transform-origin "var(--transform-origin, center top)"
     :opacity "1"
     :transform "scale(1)"
     :transition "opacity 130ms ease, transform 150ms cubic-bezier(0.2, 0.8, 0.2, 1)"}
    ["&[data-starting-style]" {:opacity "0"
                               :transform "scale(0.95)"}]
    ["&[data-ending-style]" {:opacity "0"
                             :transform "scale(0.96)"}]))

(def $popover-arrow
  (css :bg-white :border :border-gray-300
    {:position "absolute"
     :width "0.55rem"
     :height "0.55rem"
     :pointer-events "none"}
    ["&[data-side='bottom']" {:top "-0.3rem"
                              :left "var(--arrow-offset, 50%)"
                              :transform "translateX(-50%) rotate(45deg)"
                              :border-right "0"
                              :border-bottom "0"}]
    ["&[data-side='top']" {:bottom "-0.3rem"
                           :left "var(--arrow-offset, 50%)"
                           :transform "translateX(-50%) rotate(45deg)"
                           :border-left "0"
                           :border-top "0"}]
    ["&[data-side='left']" {:right "-0.3rem"
                            :top "var(--arrow-offset, 50%)"
                            :transform "translateY(-50%) rotate(45deg)"
                            :border-left "0"
                            :border-bottom "0"}]
    ["&[data-side='right']" {:left "-0.3rem"
                             :top "var(--arrow-offset, 50%)"
                             :transform "translateY(-50%) rotate(45deg)"
                             :border-right "0"
                             :border-top "0"}]))

(def project-items
  [{:id :api-gateway  :label "API Gateway"  :summary "HTTP ingress and rate limits"}
   {:id :worker-queue :label "Worker Queue" :summary "Background job dispatcher"}
   {:id :search-index :label "Search Index" :summary "Full-text query shard"}])

(deftx pin-item! [item-id]
  [tx-env _ _]
  (update-in tx-env [:ui :pinned]
    (fn [xs] (if (some #(= % item-id) xs) xs (conj xs item-id)))))

(defc ui-popover-demo []
  (ref quick-pop (ui/use popover/primitive))
  (ref block-outside (atom false))

  (bind block? (sg/watch block-outside))
  (bind pinned (sg/kv-lookup :ui :pinned))

  (event ::toggle-block! [_ _ _]
    (swap! block-outside not))

  (event ::popover/open-change [_ {:keys [value reason]} ctrl]
    (when (and (not value) (= :outside-press reason) @block-outside)
      (ui/cancel! ctrl))
    (c/log! "popover open-change"
      {:open? value :reason reason :canceled? (ui/canceled? ctrl)}))

  (event ::pin-item! [env {:keys [item]} _]
    (when-let [item-id (:id item)]
      (c/log! "popover pinned" item-id)
      (sg/run-tx env (pin-item! item-id))
      (ui/close! quick-pop)))

  (event ::close-popover! [_ _ _]
    (ui/close! quick-pop))

  (render
    (<< [:div {:class [c/$row (css :mb-3)]}
         [:label {:class (css :inline-flex :items-center :gap-2 :text-sm :cursor-pointer)}
          [:input {:type "checkbox"
                   :data-test "block-outside-toggle"
                   :checked block?
                   :on-change ::toggle-block!}]
          "Block outside-press"]
         [:span {:class c/$badge :data-test "popover-outside-target"}
          (str "pinned: " (count pinned))]]

        [:div {:class $clip-box :data-test "clip-box"}
         [:div {:class (css :flex :items-center :justify-between :gap-2)}
          [:span {:class (css :text-sm :font-semibold)} "overflow: clip container"]
          [:span {:class c/$badge} "Top Layer"]]

         (sg/each project-items :id [{:keys [id label summary] :as item}]
           (<< [:div {:class $item-row}
                [:div
                 [:div {:class (css :text-sm :font-semibold)} label]
                 [:div {:class c/$muted} summary]]
                [:button {:class c/$btn
                          :data-test (str "pop-trigger-" (name id))
                          :ui/part [quick-pop :trigger {:id id :payload item}]}
                 "Inspect…"]]))

         (ui/when-present [quick-pop :content]
           (fn [{:keys [payload]}]
             (<< [:div {:class $popover
                        :data-test "quick-popover-content"
                        :ui/part [quick-pop :content {:side :bottom :align :end}]}
                  [:span {:class $popover-arrow :ui/part [quick-pop :arrow]}]
                  [:div {:class (css :flex :items-center :justify-between :gap-2)}
                   [:h3 {:class (css :text-sm :font-semibold)
                         :ui/part [quick-pop :title]}
                    (or (:label payload) "Item")]
                   [:button {:class c/$btn
                             :data-test "quick-popover-close"
                             :ui/part [quick-pop :close]}
                    "✕"]]
                  [:p {:class c/$muted :ui/part [quick-pop :description]}
                   (str (or (:summary payload) "") " (" (pr-str (:id payload)) ")")]
                  [:div {:class c/$row}
                   [:button {:class [c/$btn c/$btn-primary]
                             :type "button"
                             :data-test "quick-popover-pin"
                             :on-click {:e ::pin-item! :item payload}}
                    "Pin item"]
                   [:button {:class c/$btn
                             :type "button"
                             :on-click ::close-popover!}
                    "Done"]]])))])))

;; ## modal dialog and nested alert dialog
;;
;; `dialog/primitive` (`role="dialog"`, `aria-modal="true"`) is controlled here from KV
;; via `(hook (ui/sync! settings-dlg {:open? dialog-open?}))`. Opening it locks body
;; scroll, marks background siblings `inert`, traps `Tab` focus, and restores focus to
;; the trigger when closed.
;;
;; Inside the dialog sit three overlay interactions that exercise the global layer stack:
;;
;; - A nested `select/primitive` choosing the deployment environment (`:dev`, `:staging`,
;;   `:prod`). Pressing `Escape` while the list is open closes only the select.
;; - A nested `dialog/alert-primitive` (`role="alertdialog"`) with outside-press
;;   dismissal disabled. First `Escape` closes only the alert; second `Escape` closes
;;   the parent settings dialog.
;; - **Send Toast Above Modal** fires a notification into the persistent Top Layer so it
;;   stays visible and clickable even above two stacked modals.

(def $dialog
  (css :fixed :bg-white :border :border-gray-200 :rounded-lg :shadow-xl :flex :flex-col :gap-4
    {:top "50%"
     :left "50%"
     :padding "1.25rem"
     :width "min(32rem, calc(100vw - 2rem))"
     :max-height "calc(100dvh - 2rem)"
     :overflow-y "auto"
     :transform "translate(-50%, -50%) scale(1)"
     :opacity "1"
     :transition "opacity 150ms ease, transform 170ms cubic-bezier(0.2, 0.8, 0.2, 1)"}
    ["&[data-starting-style]" {:opacity "0"
                               :transform "translate(-50%, -48%) scale(0.96)"}]
    ["&[data-ending-style]" {:opacity "0"
                             :transform "translate(-50%, -48%) scale(0.96)"}]))

(def $alert-dialog
  (css :fixed :bg-white :border :border-red-300 :rounded-lg :shadow-xl :flex :flex-col :gap-3
    {:top "50%"
     :left "50%"
     :padding "1.25rem"
     :width "min(24rem, calc(100vw - 2rem))"
     :transform "translate(-50%, -50%) scale(1)"
     :opacity "1"
     :transition "opacity 140ms ease, transform 160ms cubic-bezier(0.2, 0.8, 0.2, 1)"}
    ["&[data-starting-style]" {:opacity "0"
                               :transform "translate(-50%, -48%) scale(0.95)"}]
    ["&[data-ending-style]" {:opacity "0"
                             :transform "translate(-50%, -48%) scale(0.95)"}]))

(def $btn-danger-solid
  (css :inline-flex :items-center :gap-1 :px-3 :py-1 :border :rounded :text-sm :cursor-pointer
    {:background "#dc2626"
     :border-color "#dc2626"
     :color "#fff"}
    [:hover {:background "#b91c1c"}]))

(def $select-trigger
  (css :inline-flex :items-center :justify-between :gap-2 :px-3 :py-1 :border :border-gray-300 :rounded :bg-white :text-sm :cursor-pointer
    {:min-width "12rem"}
    [:hover :bg-gray-50]
    ["&[data-open]" {:border-color "#2563eb"}]))

(def $select-content
  (css :bg-white :border :border-gray-300 :rounded-lg :shadow-lg :p-1 :flex :flex-col
    {:min-width "var(--anchor-width, 12rem)"
     :transform-origin "var(--transform-origin, center top)"
     :opacity "1"
     :transform "scale(1)"
     :transition "opacity 110ms ease, transform 130ms ease"}
    ["&[data-starting-style]" {:opacity "0"
                               :transform "scale(0.97)"}]
    ["&[data-ending-style]" {:opacity "0"
                             :transform "scale(0.97)"}]))

(def $select-list
  (css :flex :flex-col
    {:gap "0.1rem"
     :max-height "min(14rem, calc(var(--available-height, 220px) - 1rem))"
     :overflow-y "auto"
     :outline "none"}))

(def $select-option
  (css :flex :items-center :justify-between :gap-2 :px-2 :py-1 :rounded :text-sm :cursor-pointer
    {:user-select "none"}
    ["&[data-highlighted]" {:background "#eff6ff"
                            :color "#1d4ed8"}]
    ["&[data-selected]" {:font-weight "600"}]
    ["&[data-selected]::after" {:content "\"✓\""
                                :font-size "0.78rem"
                                :color "#2563eb"}]))

(def environments
  [{:value :dev     :label "Development"}
   {:value :staging :label "Staging"}
   {:value :prod    :label "Production"}])

(def env-label-by-key
  (into {} (map (juxt :value :label)) environments))

(deftx set-dialog-open! [open?]
  [tx-env _ _]
  (assoc-in tx-env [:ui :dialog-open?] (boolean open?)))

(deftx set-env! [env-key]
  [tx-env _ _]
  (assoc-in tx-env [:ui :env] env-key))

(deftx reset-settings! []
  [tx-env _ _]
  (-> tx-env
      (assoc-in [:ui :env] :dev)
      (assoc-in [:ui :pinned] [])
      (toast/add!
        {:title "Settings reset"
         :description "Environment restored to Development."
         :tone :success})))

(defc ui-dialog-demo []
  (ref settings-dlg (ui/use dialog/primitive))
  (ref reset-alert (ui/use dialog/alert-primitive))
  (ref env-sel (ui/use select/primitive {:items environments}))

  (bind {:keys [dialog-open? env]} (sg/kv-lookup :ui))

  (hook (ui/sync! settings-dlg {:open? dialog-open?}))
  (hook (ui/sync! env-sel {:value env}))

  (event ::dialog/open-change [ev-env {:keys [value reason]} ctrl]
    (if (identical? ctrl settings-dlg)
      (do
        (c/log! "dialog open-change" {:open? value :reason reason})
        (sg/run-tx ev-env (set-dialog-open! value)))
      (c/log! "alert-dialog open-change" {:open? value :reason reason})))

  (event ::select/value-change [ev-env {:keys [value reason]} _]
    (c/log! "select value-change" {:value value :reason reason})
    (sg/run-tx ev-env (set-env! value)))

  (event ::send-modal-toast! [ev-env _ _]
    (c/log! "modal toast sent" {:active-layers (count (layers/active-layers ev-env))})
    (toast/add! ev-env
      {:title "Notification above modal"
       :description "Persistent Top Layer stays visible and interactive."
       :tone :info}))

  (event ::confirm-reset! [ev-env _ _]
    (c/log! "settings reset confirmed")
    (sg/run-tx ev-env (reset-settings!))
    (ui/close! reset-alert))

  (render
    (<< [:div {:class c/$row}
         [:button {:class [c/$btn c/$btn-primary]
                   :data-test "open-settings-dialog"
                   :ui/part [settings-dlg :trigger]}
          "Workspace Settings…"]
         [:span {:class c/$badge :data-test "current-env"}
          (str "env: " (get env-label-by-key env (name env)))]]

        (ui/when-present [settings-dlg :backdrop]
          (<< [:div {:class $backdrop
                     :data-test "settings-dialog-backdrop"
                     :ui/part [settings-dlg :backdrop]}]))

        (ui/when-present [settings-dlg :content]
          (<< [:div {:class $dialog
                     :data-test "settings-dialog-content"
                     :ui/part [settings-dlg :content]}
               [:div {:class (css :flex :items-center :justify-between :gap-2)}
                [:h3 {:class (css :text-lg :font-semibold)
                      :ui/part [settings-dlg :title]}
                 "Workspace Settings"]
                [:button {:class c/$btn
                          :data-test "settings-dialog-close"
                          :ui/part [settings-dlg :close {:id :header}]}
                 "Close"]]

               [:p {:class c/$muted :ui/part [settings-dlg :description]}
                "Try opening the environment selector or reset alert below, then press Escape twice to unwind the stack."]

               ;; nested Select inside modal Dialog
               [:div {:class (css :flex :items-center :justify-between :gap-2)
                      :ui/part [env-sel :root]}
                [:span {:class (css :text-sm :font-semibold)} "Target environment"]
                [:div
                 [:button {:class $select-trigger
                           :data-test "env-select-trigger"
                           :aria-label "Target environment"
                           :ui/part [env-sel :trigger]}
                  [:span (get env-label-by-key env (name env))]
                  [:span "▾"]]
                 (ui/when-present [env-sel :content]
                   (<< [:div {:class $select-content
                              :data-test "env-select-content"
                              :ui/part [env-sel :content {:side :bottom :align :end}]}
                        [:div {:class $select-list
                               :data-test "env-select-list"
                               :ui/part [env-sel :list]}
                         (sg/each environments :value [{:keys [value label]}]
                           (<< [:div {:class $select-option
                                      :data-test (str "env-option-" (name value))
                                      :ui/part [env-sel :item {:value value :label label}]}
                                [:span label]]))]]))]]

               [:div {:class (css :flex :items-center :justify-between :gap-2 :flex-wrap)}
                [:div {:class c/$row}
                 [:button {:class c/$btn
                           :type "button"
                           :data-test "modal-toast-btn"
                           :on-click ::send-modal-toast!}
                  "Send Toast Above Modal"]

                 [:button {:class [c/$btn c/$btn-danger]
                           :data-test "open-reset-alert"
                           :ui/part [reset-alert :trigger]}
                  "Reset Settings…"]]

                [:button {:class [c/$btn c/$btn-primary]
                          :ui/part [settings-dlg :close {:id :footer}]}
                 "Done"]]

               ;; nested Alert Dialog (outside-press disabled, role="alertdialog")
               (ui/when-present [reset-alert :backdrop]
                 (<< [:div {:class $backdrop
                            :data-test "reset-alert-backdrop"
                            :ui/part [reset-alert :backdrop]}]))

               (ui/when-present [reset-alert :content]
                 (<< [:div {:class $alert-dialog
                            :data-test "reset-alert-content"
                            :ui/part [reset-alert :content]}
                      [:h3 {:class (css :text-lg :font-semibold)
                            :ui/part [reset-alert :title]}
                       "Reset workspace settings?"]
                      [:p {:class c/$muted :ui/part [reset-alert :description]}
                       "Outside-press is disabled on alertdialog. Press Escape to close only this alert while keeping Workspace Settings open."]
                      [:div {:class (css :flex :items-center :justify-between :gap-2)}
                       [:button {:class c/$btn
                                 :data-test "reset-alert-cancel"
                                 :ui/part [reset-alert :close]}
                        "Cancel"]
                       [:button {:class $btn-danger-solid
                                 :type "button"
                                 :data-test "reset-alert-confirm"
                                 :on-click ::confirm-reset!}
                        "Confirm Reset"]]]))])))))

;; ## slide-over drawer with composed tooltip
;;
;; `dialog/drawer-primitive` (`{:side :left}`) slides in from an edge with a focus trap,
;; backdrop, swipe-to-dismiss, and `data-side` attribute.
;;
;; Notice the trigger button uses `:ui/parts [[tip :trigger] [drawer :trigger]]` to attach
;; both `popover/tooltip-primitive` and `dialog/drawer-primitive` to the same `<button>`
;; with no wrapper elements. Multi-channel attribute merging keeps the drawer's
;; `aria-haspopup="dialog"`, `aria-expanded`, `aria-controls`, and `data-open` intact
;; while the tooltip adds hover/focus `aria-describedby` and closes automatically on
;; press.

(def $tooltip
  (css :text-white :text-xs :rounded :shadow-md
    {:background "#111827"
     :max-width "16rem"
     :line-height "1.35"
     :padding "0.4rem 0.65rem"
     :pointer-events "none"
     :opacity "1"
     :transform "translateY(0)"
     :transition "opacity 110ms ease, transform 110ms ease"}
    ["&[data-starting-style]" {:opacity "0"
                               :transform "translateY(3px)"}]
    ["&[data-ending-style]" {:opacity "0"
                             :transform "translateY(3px)"}]))

(def $tooltip-arrow
  (css
    {:position "absolute"
     :width "0.45rem"
     :height "0.45rem"
     :background "#111827"
     :pointer-events "none"}
    ["&[data-side='top']" {:bottom "-0.22rem"
                           :left "var(--arrow-offset, 50%)"
                           :transform "translateX(-50%) rotate(45deg)"}]
    ["&[data-side='bottom']" {:top "-0.22rem"
                              :left "var(--arrow-offset, 50%)"
                              :transform "translateX(-50%) rotate(45deg)"}]
    ["&[data-side='left']" {:right "-0.22rem"
                            :top "var(--arrow-offset, 50%)"
                            :transform "translateY(-50%) rotate(45deg)"}]
    ["&[data-side='right']" {:left "-0.22rem"
                             :top "var(--arrow-offset, 50%)"
                             :transform "translateY(-50%) rotate(45deg)"}]))

(def $drawer
  (css :fixed :bg-white :shadow-xl :flex :flex-col :gap-3
    {:top "0"
     :bottom "0"
     :left "0"
     :padding "1.25rem"
     :width "min(20rem, 86vw)"
     :border-right "1px solid #e5e7eb"
     :overflow-y "auto"
     :overscroll-behavior "contain"
     :touch-action "pan-y"
     :transform "translateX(0)"
     :opacity "1"
     :transition "transform 180ms cubic-bezier(0.2, 0.8, 0.2, 1), opacity 160ms ease"}
    ["&[data-starting-style]" {:transform "translateX(-100%)"
                               :opacity "0.6"}]
    ["&[data-ending-style]" {:transform "translateX(-100%)"
                             :opacity "0.6"}]))

(def $nav-item
  (css :w-full :flex :items-center :justify-between :px-3 :py-2 :border :border-gray-200 :rounded :bg-gray-50 :text-sm :cursor-pointer
    {:text-align "left"}
    [:hover :bg-gray-100]
    ["&[data-selected]" {:background "#eff6ff"
                         :border-color "#93c5fd"
                         :color "#1d4ed8"
                         :font-weight "600"}]))

(def workspace-sections
  [{:id :overview     :label "Overview"}
   {:id :deployments  :label "Deployments"}
   {:id :environments :label "Environments"}
   {:id :audit-log    :label "Audit Log"}])

(def section-label-by-key
  (into {} (map (juxt :id :label)) workspace-sections))

(deftx set-section! [section-id]
  [tx-env _ _]
  (assoc-in tx-env [:ui :section] section-id))

(defc ui-drawer-demo []
  (ref drawer (ui/use dialog/drawer-primitive {:side :left}))
  (ref tip (ui/use popover/tooltip-primitive {:delay 150 :close-delay 80}))

  (bind section (sg/kv-lookup :ui :section))

  (event ::dialog/open-change [_ {:keys [value reason]} _]
    (c/log! "drawer open-change" {:open? value :reason reason}))

  (event ::select-section! [ev-env {:keys [id]} _]
    (c/log! "drawer selected" id)
    (sg/run-tx ev-env (set-section! id))
    (ui/close! drawer))

  (render
    (<< [:div {:class c/$row}
         [:button {:class [c/$btn c/$btn-primary]
                   :data-test "drawer-tooltip-trigger"
                   :ui/parts [[tip :trigger] [drawer :trigger]]}
          "Workspace Navigation"]
         [:span {:class c/$badge :data-test "current-section"}
          (str "section: " (get section-label-by-key section (name section)))]]

        (ui/when-present [tip :content]
          (<< [:div {:class $tooltip
                     :data-test "drawer-tooltip-content"
                     :ui/part [tip :content {:side :top :align :center}]}
               [:span {:class $tooltip-arrow :ui/part [tip :arrow]}]
               "Opens left navigation drawer (composed via :ui/parts)"]))

        (ui/when-present [drawer :backdrop]
          (<< [:div {:class $backdrop
                     :data-test "drawer-backdrop"
                     :ui/part [drawer :backdrop]}]))

        (ui/when-present [drawer :content]
          (<< [:div {:class $drawer
                     :data-test "drawer-content"
                     :ui/part [drawer :content]}
               [:div {:class (css :flex :items-center :justify-between :gap-2)}
                [:h3 {:class (css :text-lg :font-semibold)
                      :ui/part [drawer :title]}
                 "Workspace"]
                [:button {:class c/$btn
                          :data-test "drawer-close"
                          :ui/part [drawer :close]}
                 "✕"]]
               [:p {:class c/$muted :ui/part [drawer :description]}
                "Pick a section or press Escape to close and restore focus."]
               (sg/each workspace-sections :id [{:keys [id label]}]
                 (<< [:button {:class $nav-item
                               :type "button"
                               :data-test (str "drawer-item-" (name id))
                               :data-selected (when (= section id) "")
                               :on-click {:e ::select-section! :id id}}
                      [:span label]
                      [:span {:class c/$muted} (name id)]]))])))))

;; ## persistent top-layer toasts
;;
;; `(toast/init! app {:limit 4 :default-duration 4500})` attaches a `ToastManager` to the
;; runtime `rt-ref` and registers the `::toast/fx` effect handler. That avoids globals and
;; lets components, `deftx` handlers (`reset-settings!` above), and the viewport all share
;; one queue cleanly by resolving the manager from `rt-ref` in `env`:
;;
;; - `(toast/add! tx-env ...)` queues an fx in `deftx`; `(toast/add! ev-env ...)` runs immediately.
;; - `(toast/items)` resolves the manager from `rt-ref` in `env` and watches it via `sg/watch`.
;; - `(ui/use toast/viewport-primitive)` resolves the manager from `rt-ref` in `env`, syncs `:items`
;;   through `(ui/sync! vp)`, and auto-dismisses on `:close` unless `(ui/cancel! ctrl)`
;;   cancels the `::toast/dismiss` event.
;;
;; `toast/viewport-primitive` calls `layers/bind-persistent-layer!` to keep the viewport in
;; `:popover-open` Top Layer state, pause auto-dismiss timers on hover/focus/hidden tab,
;; and re-promote itself above newly opened modals. Urgent tones (`:danger` / `:error`)
;; receive `role="alert"` and `aria-live="assertive"`; informational and success tones use
;; `role="status"` and `aria-live="polite"`. The viewport is rendered once beside
;; `(c/page ...)` in `ui-root` so notifications stay alive across the whole page.

(def $toast-viewport
  (css :fixed :flex :flex-col :gap-2
    {:right "1rem"
     :bottom "1rem"
     :width "min(22rem, calc(100vw - 2rem))"
     :pointer-events "none"}))

(def $toast-card
  (css :flex :items-start :justify-between :gap-3 :p-3 :bg-white :border :border-gray-300 :rounded-lg :shadow-lg :text-sm
    {:pointer-events "auto"}
    ["&[data-tone='success']" {:border-color "#6ee7b7"
                               :background "#ecfdf5"}]
    ["&[data-tone='danger']" {:border-color "#fca5a5"
                              :background "#fef2f2"}]))

(defc ui-toast-viewport []
  (ref vp (ui/use toast/viewport-primitive))

  (event ::toast/dismiss [_ {:keys [id]} _]
    (c/log! "toast dismissed" id))

  (bind {:keys [items]} (ui/sync! vp))

  (render
    (<< [:div {:class $toast-viewport
               :data-test "toast-viewport"
               :ui/part [vp :viewport]}
         (sg/each items :id [{:keys [id title description tone]}]
           (<< [:div {:class $toast-card
                      :data-test "toast-card"
                      :ui/part [vp :item {:id id :tone tone}]}
                [:div
                 [:div {:class (css :font-semibold :text-sm)} title]
                 (when description
                   (<< [:div {:class c/$muted} description]))]
                [:button {:class c/$btn
                          :data-test "toast-close"
                          :ui/part [vp :close {:id id}]}
                 "✕"]]))])))

(defc ui-toast-demo []
  (bind toasts (toast/items))

  (event ::add-toast! [ev-env {:keys [title description tone]} _]
    (let [tid (toast/add! ev-env {:title title :description description :tone tone})]
      (c/log! "toast added" {:id tid :tone tone})))

  (event ::clear-toasts! [ev-env _ _]
    (c/log! "toasts cleared")
    (toast/clear! ev-env))

  (render
    (<< [:div {:class c/$row}
         [:button {:class c/$btn
                   :type "button"
                   :data-test "toast-info-btn"
                   :on-click {:e ::add-toast!
                              :title "Build queued"
                              :description "Workspace artifacts scheduled for packaging."
                              :tone :info}}
          "Info Toast"]
         [:button {:class [c/$btn c/$btn-primary]
                   :type "button"
                   :data-test "toast-success-btn"
                   :on-click {:e ::add-toast!
                              :title "Deployment live"
                              :description "Release v2.4 rolled out across all nodes."
                              :tone :success}}
          "Success Toast"]
         [:button {:class [c/$btn c/$btn-danger]
                   :type "button"
                   :data-test "toast-urgent-btn"
                   :on-click {:e ::add-toast!
                              :title "Quota threshold reached"
                              :description "API rate limit reached 95% of hourly budget."
                              :tone :danger}}
          "Urgent Toast"]
         [:button {:class c/$btn
                   :type "button"
                   :data-test "toast-clear-btn"
                   :on-click ::clear-toasts!}
          "Clear All"]
         [:span {:class c/$badge :data-test "toast-count"}
          (str "active: " (count toasts))]])))

;; # page

(defc ui-root []
  (render
    (<< (c/page "ui overlays"
          {"anchored popover in overflow: clip"
           (ui-popover-demo)

           "modal dialog and nested alert dialog"
           (ui-dialog-demo)

           "slide-over drawer with composed tooltip"
           (ui-drawer-demo)

           "persistent top-layer toasts"
           (ui-toast-demo)})
        (ui-toast-viewport))))

(defn init []
  (toast/init! app {:limit 4 :default-duration 4500})
  (sg/add-kv-table app :ui {}
    {:dialog-open? false
     :env :staging
     :section :overview
     :pinned []})
  (c/render! app (ui-root)))

(defn ^:dev/after-load reload! []
  (c/render! app (ui-root)))
