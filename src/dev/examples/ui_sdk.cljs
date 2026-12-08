(ns examples.ui-sdk
  "`shadow.grove.ui` is a headless, accessible UI primitive SDK built natively for
   Shadow-Grove. Primitives own behavior — keyboard navigation, WAI-ARIA roles and
   relationships, focus management, Top Layer positioning, animations, and input
   modality — while components own markup and styling through plain hiccup, `css`,
   `data-*` attributes, and CSS custom properties.

   Every primitive follows the same adapter shape:

   - `(ref ctrl (ui/use prim static-opts))` owns the instance lifecycle (`IRefInit`,
     `IRefDidUpdate`, `IRefDestroy`).
   - `(hook (ui/sync! ctrl {...}))` pushes dynamic options without subscribing;
     `(bind st (ui/sync! ctrl))` watches state (skipping high-frequency `:live` keys);
     `(bind st (ui/sync! ctrl {...}))` does both in one slot without double execution.
   - `(event ::prim/checked-change [env ev ctrl] ...)` handles non-bubbling EDN change
     and commit events carrying `{:value :reason :source}` with `ctrl` as the 3rd arg.
   - `:ui/part [ctrl :slot props]` and `:ui/parts [[a :slot] [b :slot]]` attach behavior
     directly to native DOM elements without wrapper nodes.
   - `(ui/when-present [ctrl :slot] body)` mounts panels and overlays only while open
     or playing exit animations.

   See `doc/ui-sdk.md` for the full specification, and explore the primitive galleries:
   [ui-controls](/ui-controls/), [ui-disclosure](/ui-disclosure/),
   [ui-overlays](/ui-overlays/), and [ui-select](/ui-select/)."
  (:require
    [examples.common :as c]
    [shadow.grove :as sg :refer (defc deftx << css)]
    [shadow.grove.ui :as ui]
    [shadow.grove.ui.primitives.collapsible :as collapsible]
    [shadow.grove.ui.primitives.popover :as popover]
    [shadow.grove.ui.primitives.switch :as switch]))

(defonce app (sg/get-runtime :app))

;; ## lifecycle, sync, and events
;;
;; Store a primitive handle in a `ref` with `(ui/use prim static-opts)`. The handle
;; initializes once per component instance, flushes queued `:ui/part` bindings after
;; component updates, and cleans up DOM listeners on unmount.
;;
;; For controlled state backed by a KV table, push dynamic options with
;; `(hook (ui/sync! sw {:checked? notifications?}))` — `hook` ignores the return value,
;; so `ui/sync!` attaches no store subscription. Primitives emit namespaced non-bubbling
;; events (`::switch/checked-change`) with pure EDN payloads (`:value`, `:reason`,
;; `:source`) and the handle `ctrl` as the third argument. Toggle the switch below and
;; inspect the log panel.

(def $switch
  (css :relative :inline-flex :items-center :rounded-full :border :cursor-pointer
    {:width "2.5rem"
     :height "1.4rem"
     :padding "0.15rem"
     :border-color "#d1d5db"
     :background "#e5e7eb"
     :transition "background-color 140ms ease, border-color 140ms ease"}
    ["&[data-checked]" {:background "#2563eb"
                        :border-color "#2563eb"}]
    ["&[data-disabled]" {:opacity "0.5"
                         :cursor "not-allowed"}]
    ["&:focus-visible" {:outline "2px solid #2563eb"
                        :outline-offset "2px"}]))

(def $switch-thumb
  (css :rounded-full :bg-white
    {:display "block"
     :width "1rem"
     :height "1rem"
     :box-shadow "0 1px 2px rgba(0,0,0,0.2)"
     :transform "translateX(0)"
     :transition "transform 140ms cubic-bezier(0.2, 0.8, 0.2, 1)"}
    ["&[data-checked]" {:transform "translateX(1.1rem)"}]))

(deftx set-notifications! [{:keys [value reason source]}]
  [tx-env _ _]
  (c/log! "switch" {:value value :reason reason :source source})
  (assoc-in tx-env [:sdk :notifications?] value))

(defc ui-lifecycle-demo []
  (ref sw (ui/use switch/primitive))

  (event ::switch/checked-change [env ev _ctrl]
    (sg/run-tx env (set-notifications! ev)))

  (bind notifications? (sg/kv-lookup :sdk :notifications?))
  (hook (ui/sync! sw {:checked? notifications?}))

  (render
    (<< [:div {:class c/$row}
         [:button {:class $switch
                   :data-test "lifecycle-switch"
                   :aria-label "Enable release notifications"
                   :ui/part [sw :root]}
          [:span {:class $switch-thumb :ui/part [sw :thumb]}]]
         [:span (css :text-sm) "Release notifications"]
         [:span {:class c/$badge :data-test "lifecycle-status"}
          (if notifications? "on" "off")]])))

;; ## synchronous cancellation
;;
;; Any primitive change event can be vetoed synchronously by calling `(ui/cancel! ctrl)`
;; inside an `event` slot or a `deftx` (pass `ctrl` as the 3rd arg of `sg/run-tx`).
;; `(ui/canceled? ctrl)` reports whether the active transition was canceled.
;;
;; The switch below is **uncontrolled** (`{:default-checked? true}`) and read with
;; `(bind {:keys [checked?]} (ui/sync! sw))`. When "Lock switch" is checked, the
;; transaction calls `(ui/cancel! ctrl)` so the primitive skips its internal store write
;; and preserves its current state. Controlled transactions can inspect `(ui/canceled? ctrl)`
;; the same way before updating KV tables.

(deftx toggle-lock! []
  [tx-env _ _]
  (update-in tx-env [:sdk :locked?] not))

(deftx guard-switch! [{:keys [value reason source]}]
  [tx-env _ ctrl]
  (let [locked? (get-in tx-env [:sdk :locked?])]
    (when (and locked? ctrl)
      (ui/cancel! ctrl))
    (c/log! "guarded switch"
      {:value value
       :reason reason
       :source source
       :canceled? (boolean (and ctrl (ui/canceled? ctrl)))})
    tx-env))

(defc ui-cancel-demo []
  (ref sw (ui/use switch/primitive {:default-checked? true}))

  (event ::switch/checked-change [env ev ctrl]
    (sg/run-tx env (guard-switch! ev) ctrl))

  (bind locked? (sg/kv-lookup :sdk :locked?))
  (bind {:keys [checked?]} (ui/sync! sw))

  (render
    (<< [:div {:class c/$row}
         [:button {:class $switch
                   :data-test "guarded-switch"
                   :aria-label "Guarded feature switch"
                   :ui/part [sw :root]}
          [:span {:class $switch-thumb :ui/part [sw :thumb]}]]
         [:span {:class c/$badge :data-test "guarded-status"}
          (if checked? "enabled" "disabled")]
         [:label (css :inline-flex :items-center :gap-2 :text-sm :cursor-pointer {:margin-left "0.75rem"})
          [:input {:type "checkbox"
                   :data-test "lock-switch"
                   :checked locked?
                   :on-change (toggle-lock!)}]
          "Lock switch"]])))

;; ## composing parts on one element
;;
;; Use `:ui/parts [[tip :trigger] [pop :trigger]]` to attach multiple primitives directly
;; to one native `<button>` without wrapper elements or `asChild` prop cloning.
;;
;; `shadow.grove.ui.dom` tracks each part binding in its own attribute channel:
;;
;; - Non-clobbering ARIA: `tooltip-primitive` clears `aria-haspopup` and `aria-expanded`
;;   so `popover/primitive`'s `aria-haspopup="dialog"` and `aria-expanded` stay intact.
;; - Mutually exclusive state flags: opening the popover sets `data-open` and removes
;;   `data-closed`, even while the tooltip channel remains closed.
;; - Press chaining: clicking the button closes any hovered tooltip and toggles the
;;   popover; pressing `Escape` dismisses the popover and returns focus to the button.

(def $popover
  (css :bg-white :border :border-gray-300 :rounded-lg :p-3
    {:width "17rem"
     :max-width "calc(100vw - 1.5rem)"
     :box-shadow "0 10px 25px rgba(17, 24, 39, 0.14)"
     :transform-origin "var(--transform-origin, center top)"
     :opacity "1"
     :transform "scale(1)"
     :transition "opacity 100ms ease, transform 110ms ease"}
    ["&[data-starting-style]" {:opacity "0" :transform "scale(0.96)"}]
    ["&[data-ending-style]" {:opacity "0" :transform "scale(0.96)"}]))

(def $popover-arrow
  (css :absolute :bg-white
    {:width "0.55rem"
     :height "0.55rem"
     :border "1px solid #d1d5db"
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
                           :border-top "0"}]))

(def $tooltip
  (css :rounded :text-xs :text-white
    {:max-width "16rem"
     :background "#111827"
     :padding "0.35rem 0.6rem"
     :line-height "1.35"
     :box-shadow "0 6px 16px rgba(17, 24, 39, 0.2)"
     :pointer-events "none"
     :opacity "1"
     :transition "opacity 100ms ease"}
    ["&[data-starting-style]" {:opacity "0"}]
    ["&[data-ending-style]" {:opacity "0"}]))

(def $tooltip-arrow
  (css :absolute
    {:width "0.45rem"
     :height "0.45rem"
     :background "#111827"
     :pointer-events "none"}
    ["&[data-side='top']" {:bottom "-0.22rem"
                           :left "var(--arrow-offset, 50%)"
                           :transform "translateX(-50%) rotate(45deg)"}]
    ["&[data-side='bottom']" {:top "-0.22rem"
                              :left "var(--arrow-offset, 50%)"
                              :transform "translateX(-50%) rotate(45deg)"}]))

(defc ui-composed-demo []
  (ref tip (ui/use popover/tooltip-primitive {:delay 150 :close-delay 80}))
  (ref pop (ui/use popover/primitive))

  (event ::popover/open-change [_ {:keys [value reason source]} ctrl]
    (when (identical? ctrl pop)
      (c/log! "composed popover" {:open? value :reason reason :source source})))

  (render
    (<< [:div {:class c/$row}
         [:button {:class [c/$btn c/$btn-primary]
                   :data-test "composed-trigger"
                   :ui/parts [[tip :trigger] [pop :trigger]]}
          "Inspector options"]

         (ui/when-present [tip :content]
           (<< [:div {:class $tooltip
                      :data-test "composed-tooltip"
                      :ui/part [tip :content {:side :top :align :center}]}
                [:span {:class $tooltip-arrow :ui/part [tip :arrow]}]
                "Hover tooltip + click popover on one <button>"]))

         (ui/when-present [pop :content]
           (<< [:div {:class $popover
                      :data-test "composed-popover"
                      :ui/part [pop :content {:side :bottom :align :start}]}
                [:span {:class $popover-arrow :ui/part [pop :arrow]}]
                [:div {:class (css :flex :items-center :justify-between :mb-1)}
                 [:strong {:class (css :text-sm) :ui/part [pop :title]} "Inspector Options"]
                 [:button {:class c/$btn
                           :data-test "composed-popover-close"
                           :ui/part [pop :close]}
                  "Close"]]
                [:p {:class c/$muted :ui/part [pop :description]}
                 "Press Escape or click Close to dismiss and restore focus to the shared trigger."]]))])))

;; ## explicit ids and aliasing
;;
;; Never put a DOM `:id` attribute directly on an element carrying `:ui/part` or
;; `:ui/parts`: primitives generate coordinated IDs for `aria-controls`,
;; `aria-labelledby`, `aria-describedby`, and `aria-activedescendant`.
;;
;; Instead, pass `{:id "prefix"}` to `ui/use` for deterministic generated IDs, or pass
;; `{:dom-id "custom-id"}` inside `:ui/part` props when an element needs a specific DOM
;; ID. The store records the alias and automatically rewrites every referencing IDREF
;; attribute across all slots of that primitive instance.
;;
;; Below, `collapsible/accordion-primitive` uses `{:id "notes"}`. The first section keeps
;; its generated IDs (`notes-trig-summary` / `notes-panel-summary`). The second overrides
;; both trigger and panel via `:dom-id`, and the SDK rewrites `aria-controls` and
;; `aria-labelledby` to match automatically. (Single `collapsible/primitive` aliases
;; `:panel`'s `:dom-id` into `:trigger`'s `aria-controls` the same way.)

(def $acc-item
  (css :border :border-gray-200 :rounded :overflow-hidden :bg-white))

(def $acc-trigger
  (css :flex :items-center :justify-between :px-3 :py-2 :text-sm :font-semibold :cursor-pointer :bg-gray-50
    {:width "100%"
     :text-align "left"}
    ["&:hover" {:background "#f3f4f6"}]
    ["&:focus-visible" {:outline "2px solid #2563eb"
                        :outline-offset "-2px"}]))

(def $panel
  (css :overflow-hidden
    {:height "var(--panel-height, auto)"
     :opacity "1"
     :transition "height 160ms ease, opacity 120ms ease"}
    ["&[data-starting-style]" {:height "0px" :opacity "0"}]
    ["&[data-ending-style]" {:height "0px" :opacity "0"}]))

(def $panel-body
  (css :px-3 :py-2 :text-sm :text-gray-600 :border-t :border-gray-200))

(defc ui-ids-demo []
  (ref acc (ui/use collapsible/accordion-primitive
             {:id "notes"
              :multiple? true
              :default-value #{:summary :details}}))

  (render
    (<< [:div {:class (css :flex :gap-2 {:flex-direction "column"})
               :ui/part [acc :root]}
         [:div {:class $acc-item :ui/part [acc :item {:id :summary}]}
          [:button {:class $acc-trigger
                    :data-test "prefixed-trigger"
                    :ui/part [acc :trigger {:id :summary}]}
           [:span "Generated prefix IDs ({:id \"notes\"})"]
           [:span {:class c/$badge} "notes-trig-summary"]]
          (ui/when-present [acc :panel {:id :summary}]
            (<< [:div {:class $panel
                       :data-test "prefixed-panel"
                       :ui/part [acc :panel {:id :summary}]}
                 [:div {:class $panel-body}
                  "Default IDs follow the explicit instance prefix: id=\"notes-panel-summary\" and aria-labelledby=\"notes-trig-summary\"."]]))]

         [:div {:class $acc-item :ui/part [acc :item {:id :details}]}
          [:button {:class $acc-trigger
                    :data-test "aliased-trigger"
                    :ui/part [acc :trigger {:id :details :dom-id "custom-panel-trigger"}]}
           [:span "Aliased IDs ({:dom-id \"custom-panel-trigger\"})"]
           [:span {:class c/$badge} "custom-panel-trigger"]]
          (ui/when-present [acc :panel {:id :details}]
            (<< [:div {:class $panel
                       :data-test "aliased-panel"
                       :ui/part [acc :panel {:id :details :dom-id "custom-panel-body"}]}
                 [:div {:class $panel-body}
                  "Trigger aria-controls rewrites to \"custom-panel-body\" and panel aria-labelledby rewrites to \"custom-panel-trigger\"."]]))]])))

;; ## imperative controls
;;
;; Primitive controllers implement shared protocols in `shadow.grove.ui.protocols`:
;;
;; - `IOverlay`: `(ui/open? ctrl)`, `(ui/open! ctrl)`, `(ui/close! ctrl)`, `(ui/toggle! ctrl)`
;; - `IToggle`: `(ui/checked? ctrl)`, `(ui/set-checked! ctrl v)`, `(ui/toggle! ctrl)`
;; - `IValue`: `(ui/value ctrl)`, `(ui/set-value! ctrl v)`, `(ui/commit! ctrl)`
;;
;; Imperative calls go through the same change pipeline with `:reason :imperative` and
;; `:source :programmatic`, so event slots and cancellation still run.

(defc ui-imperative-demo []
  (ref panel (ui/use collapsible/primitive {:default-open? false}))
  (bind {:keys [open?]} (ui/sync! panel))

  (event ::open! [_ _ _]
    (ui/open! panel))

  (event ::close! [_ _ _]
    (ui/close! panel))

  (event ::toggle! [_ _ _]
    (ui/toggle! panel))

  (event ::collapsible/open-change [_ {:keys [value reason source]} _]
    (c/log! "imperative panel" {:open? value :reason reason :source source}))

  (render
    (<< [:div {:class (css :flex :gap-2 {:flex-direction "column"})
               :ui/part [panel :root]}
         [:div {:class c/$row}
          [:button {:class c/$btn :data-test "imp-open" :on-click ::open!} "open!"]
          [:button {:class c/$btn :data-test "imp-close" :on-click ::close!} "close!"]
          [:button {:class c/$btn :data-test "imp-toggle" :on-click ::toggle!} "toggle!"]
          [:span {:class c/$badge :data-test "imp-status"} (if open? "open" "closed")]]

         [:div {:class $acc-item}
          [:button {:class $acc-trigger
                    :data-test "imp-trigger"
                    :ui/part [panel :trigger]}
           [:span "Collapsible panel trigger"]
           [:span (if open? "▾" "▸")]]
          (ui/when-present [panel :panel]
            (<< [:div {:class $panel
                       :data-test "imp-panel"
                       :ui/part [panel :panel]}
                 [:div {:class $panel-body}
                  "Opened either through the trigger button or imperatively via ui/open!, ui/close!, and ui/toggle!."]]))]])))

;; ## primitives and namespaces
;;
;; ### core namespaces
;;
;; | namespace | role |
;; |---|---|
;; | `shadow.grove.ui` | Shadow-Grove adapter: `ui/use`, `ui/sync!`, `ui/open!`, `ui/close!`, `ui/toggle!`, `ui/checked?`, `ui/set-checked!`, `ui/value`, `ui/set-value!`, `ui/commit!`, `ui/cancel!`, `ui/canceled?`, `ui/when-present`, `ui/flush!`, `:ui/part`, `:ui/parts` |
;; | `shadow.grove.ui.store` | primitive kernel (`define-primitive`, `compose-slot`, `:live` keys, O(1) `:selects` fanout, change/commit pipeline, ID aliasing) |
;; | `shadow.grove.ui.dom` | multi-channel DOM attribute/style patcher, global input modality tracker, tabbable & visibility helpers, `@layer ui-sdk` reset |
;; | `shadow.grove.ui.protocols` | `IPrimitiveHandle`, `ICancelable`, `IOverlay`, `IToggle`, `IValue`, `IRoving`, `IListbox`, `ISelection`, `IPopupController` |
;; | `shadow.grove.ui.roles` | dev-mode WAI-ARIA role and attribute contract checks |
;; | `shadow.grove.ui.math` | exact decimal snapping, percent conversion, collision placement, fuzzy matching, and typeahead |
;; | `shadow.grove.ui.behavior.*` | composable behaviors: `layers`, `popup`, `roving`, `listbox`, `repeat` |
;;
;; ### primitive modules
;;
;; | namespace | exports | summary | example |
;; |---|---|---|---|
;; | `shadow.grove.ui.primitives.switch` | `primitive` | binary toggle (`role="switch"`) | [ui-controls](/ui-controls/#switch) |
;; | `shadow.grove.ui.primitives.slider` | `primitive` | range slider with live vs commit split | [ui-controls](/ui-controls/#slider) |
;; | `shadow.grove.ui.primitives.number-input` | `primitive` | decimal spinbutton with hold-to-repeat steppers | [ui-controls](/ui-controls/#number-input) |
;; | `shadow.grove.ui.primitives.segmented-control` | `primitive` | roving radio strip with sliding indicator | [ui-controls](/ui-controls/#segmented-control) |
;; | `shadow.grove.ui.primitives.collapsible` | `primitive`, `accordion-primitive` | disclosure and single/multi-open accordion | [ui-disclosure](/ui-disclosure/) |
;; | `shadow.grove.ui.primitives.tabs` | `primitive` | automatic and manual tabs with sliding indicator | [ui-disclosure](/ui-disclosure/) |
;; | `shadow.grove.ui.primitives.popover` | `primitive`, `tooltip-primitive` | Top-Layer anchored popover and hover/focus tooltip | [ui-overlays](/ui-overlays/) |
;; | `shadow.grove.ui.primitives.dialog` | `primitive`, `alert-primitive`, `drawer-primitive` | modal dialog, alert dialog, swipeable slide-over drawer | [ui-overlays](/ui-overlays/) |
;; | `shadow.grove.ui.primitives.toast` | `init!`, `viewport-primitive`, `items`, `add!`, `dismiss!`, `clear!`, `create-toast-manager` | persistent Top-Layer toasts above modals | [ui-overlays](/ui-overlays/) |
;; | `shadow.grove.ui.primitives.select` | `primitive` | keyword select with typeahead and searchable multi-select combobox | [ui-select](/ui-select/) |

;; # page

(defc ui-root []
  (render
    (c/page "ui sdk"
      {"lifecycle, sync, and events" (ui-lifecycle-demo)
       "synchronous cancellation" (ui-cancel-demo)
       "composing parts on one element" (ui-composed-demo)
       "explicit ids and aliasing" (ui-ids-demo)
       "imperative controls" (ui-imperative-demo)})))

(defn init []
  (sg/add-kv-table app :sdk {}
    {:notifications? true
     :locked? false})
  (c/render! app (ui-root)))

(defn ^:dev/after-load reload! []
  (c/render! app (ui-root)))
