# `shadow.grove.ui` — Headless UI Primitives & Composable Behaviors

`shadow.grove.ui` is an idiomatic ClojureScript port of `@ui-sdk/core` built natively for Shadow-Grove and Shadow-CSS.

**Core rule — separation of behavior from presentation:**
- Primitives and behaviors own **state machines, keyboard navigation, WAI-ARIA semantics, focus management, Top-Layer stacking, collision positioning, drag/drop, and exit-animation lifecycles**.
- Components own **hiccup markup, Shadow-CSS styling, and KV-backed application state**.

---

## 1. Shadow-Grove Adapter API (`shadow.grove.ui`)

### Lifecycle, Sync, and Events

```clojure
(defc ui-slider-example [track-id]
  ;; 1. Static lifecycle setup (no dynamic args or volatile smuggling)
  (ref vol (ui/use slider/primitive {:min 0 :max 100 :step 1 :large-step 10}))

  ;; 2. Reactive sync & read
  ;;    (hook (ui/sync! ctrl {:value v}))       -> push-only (no store watch)
  ;;    (bind st (ui/sync! ctrl))               -> watch-only (skips :live keys)
  ;;    (bind st (ui/sync! ctrl {:value v}))    -> push + watch in 1 slot (no double-run)
  (bind {:keys [volume]} (sg/kv-lookup :tracks track-id))
  (bind {:keys [value]} (ui/sync! vol {:value volume}))

  ;; 3. Non-bubbling pure-EDN events: 3rd arg is PrimitiveHandle (`ctrl`)
  (event ::slider/value-change [env {:keys [value]} _ctrl]
    (sg/run-tx env (preview-volume! track-id value)))
  (event ::slider/value-commit [env {:keys [value]} _ctrl]
    (sg/run-tx env (commit-volume! track-id value)))

  (render
    (<< [:div {:ui/part [vol :root]}
         [:div {:ui/part [vol :track]}
          [:div {:ui/part [vol :indicator]}]
          [:div {:aria-label "Volume" :ui/part [vol :thumb]}]]])))
```

- **Default event keywords** are `<primitive-ns>/<key>-change`, `<primitive-ns>/<key>-commit`, `<primitive-ns>/dismiss-attempt`, `<primitive-ns>/action`, etc., dispatched with `:e/bubble? false`.
- **Multiple primitives of the same type in one `defc`**: branch on `(identical? ctrl my-ref)` in the `(event ...)` handler, OR pass a static event keyword option such as `{:on-checked-change ::my-toggle!}` to `ui/use`.
- **Synchronous cancellation**: call `(ui/cancel! ctrl)` inside `(event ...)` (or inside `deftx` after forwarding `(sg/run-tx env (my-tx! ev) ctrl)`) to veto an uncontrolled state change; check with `(ui/canceled? ctrl)`.
- **Imperative protocol helpers**: `(ui/open? ctrl)`, `(ui/open! ctrl opts?)`, `(ui/close! ctrl opts?)`, `(ui/toggle! ctrl opts?)`, `(ui/checked? ctrl)`, `(ui/set-checked! ctrl v)`, `(ui/value ctrl)`, `(ui/set-value! ctrl v)`, `(ui/commit! ctrl)`.

### Element Binding (`:ui/part` & `:ui/parts`)

- Single part: `:ui/part [ctrl :slot]` or `:ui/part [ctrl :slot {:value k :disabled? false}]`.
- Composing multiple primitives on **one native element** without wrapper nodes:
  ```clojure
  [:button {:class $btn :ui/parts [[tb :button {:id :info}] [tip :trigger] [pop :trigger]]}
   "Info"]
  ```
  Each binding writes to an isolated attribute channel (`dom/apply-attrs!`), preserving Shadow-CSS `:class`, author-owned attributes (`:aria-label`, `:title`), and non-clobbering ARIA across composed primitives.
- **Explicit IDs**: NEVER put a raw `:id` attribute on an element with `:ui/part` or `:ui/parts`. Pass `{:id "prefix"}` to `(ui/use prim ...)` or `{:dom-id "exact-id"}` in `:ui/part` props so all `aria-controls`/`aria-labelledby`/`aria-describedby` references stay synchronized.
- **No attribute overlap**: do not manually set ARIA/visibility attributes managed by a primitive (`:aria-expanded`, `:aria-selected`, `:aria-checked`, `:hidden`, `:tabindex`). Style via `data-*` selectors (`&[data-open]`, `&[data-closed]`, `&[data-checked]`, `&[data-indeterminate]`, `&[data-selected]`, `&[data-highlighted]`, `&[data-disabled]`, `&[data-pending]`, `&[data-dragging]`, `&[data-invalid]`, `&[data-starting-style]`, `&[data-ending-style]`) and CSS custom properties (`--slider-percent`, `--indicator-left`, `--indicator-width`, `--panel-height`, `--anchor-width`, `--available-height`, `--transform-origin`, `--arrow-offset`).

### Presence & Exit Animations (`ui/when-present`)

Always wrap overlay content and collapsible panels in `(ui/when-present [ctrl :slot props?] (<< ...))` (or pass `(fn [slot-state] (<< ...))`) so elements stay mounted during WAAPI `data-ending-style` exit transitions before unmounting.

### High-Performance Lists (`sg/each`)

Pair constant-identity `ref` handles with `(sg/each items :value [item] (<< [:div {:ui/part [combo :item {:value (:value item) :label (:label item)}]} ...]))`. Style selection/highlight via CSS (`&[data-selected]` / `&[data-highlighted]`) instead of closing over the selected set inside `sg/each`, keeping list items 0-rerender during keyboard navigation.

---

## 2. Complete Primitive Inventory (`shadow.grove.ui.primitives.*`)

Inspect the target `.cljs` source from the `shadow-grove` dependency (disk or jar) for exact slot names, props, options, and event names before wiring.

| Namespace | Exports | Purpose & Key Slots |
|---|---|---|
| `button` | `primitive`, `wait-until!`, `set-pending!`, `pending?` | Accessible button with async `pending?` (`aria-busy`, double-press suppression, delayed SR announcement), `focusable-when-disabled?`, `<fieldset>` support. Slot: `:root`. Event: `::button/action`. |
| `toolbar` | `primitive`, `focus!` | `role="toolbar"` single-tab-stop roving focus across `:button`, `:link`, `:input`, `:group`, `:separator`, and nested `toggle` primitives (`{:toolbar tb}`). |
| `switch` | `primitive` | Binary `role="switch"` toggle. Slots: `:root`, `:thumb`. Event: `::switch/checked-change`. |
| `checkbox` | `primitive`, `group-primitive` | Tri-state (`true`/`false`/`:indeterminate`) checkbox + parent/child group sync (`{:group grp :value k}` for children, `{:group grp :parent? true}` for Select All). Slots: `:root`, `:indicator`. |
| `toggle` | `primitive`, `group-primitive` | Pressed toggle button (`aria-pressed`) & roving single/multi toggle group; integrates with `toolbar`. |
| `radio` | `primitive` | Roving `radiogroup` / `radio`. Slots: `:root`, `:item`, `:indicator`. |
| `segmented-control` | `primitive` | Roving radio strip with sliding active indicator CSS vars (`--indicator-left`, `--indicator-width`). Slots: `:root`, `:item`, `:indicator`. |
| `tabs` | `primitive` | `tablist`/`tab`/`tabpanel` with automatic or manual activation & sliding indicator. Slots: `:root`, `:list`, `:tab`, `:indicator`, `:panel`. |
| `collapsible` | `primitive`, `accordion-primitive` | Single disclosure (`:root`, `:trigger`, `:panel`) & single/multi-open accordion (`:root`, `:item`, `:trigger`, `:panel` keyed by `{:id k}`) with animated `--panel-height`. |
| `slider` | `primitive` | Drag + keyboard `role="slider"` with live preview (`::slider/value-change`) and release/keyboard commit (`::slider/value-commit`). Slots: `:root`, `:track`, `:indicator`, `:thumb`. |
| `number-input` | `primitive` | Decimal-safe `role="spinbutton"` with min/max/step clamping and hold-to-repeat steppers. Slots: `:root`, `:group`, `:input`, `:increment`, `:decrement`, `:scrub`. |
| `dialog` | `primitive`, `alert-primitive`, `drawer-primitive` | Top-Layer modal dialog (focus trap, ancestor-chain `inert`, scroll lock, Escape, focus return), non-outside-dismiss alert dialog, and swipeable slide-over drawer. Slots: `:trigger`, `:backdrop`, `:content`, `:title`, `:description`, `:close`. |
| `popover` | `primitive`, `tooltip-primitive` | Top-Layer anchored popover with collision flip/clamp + arrow, and delayed hover/focus tooltip (`role="tooltip"`, `aria-describedby`). Slots: `:trigger`, `:content`, `:arrow` (+ `:title`, `:description`, `:close` on popover). |
| `select` | `primitive` | Single select with typeahead and searchable multi-select (`:multiple? true`). Slots: `:root`, `:trigger`, `:value`, `:content`, `:input`, `:list`, `:item`, `:group`, `:group-label`, `:empty`, `:clear`. |
| `listbox` | `primitive` | Standalone listbox (virtual or roving focus, single/multi/Shift-range selection, typeahead). |
| `combobox` | `primitive` | Searchable popup or `:inline? true` combobox with `:filter` (`:contains`/`:starts-with`/`:fuzzy`/`:none`/fn), `:auto-highlight?`, `:multiple?`, `:create`, `:clear`. Slots: `:root`, `:label`, `:input`, `:trigger`, `:clear`, `:content`, `:list`, `:item`, `:empty`, `:create`. |
| `autocomplete` | `primitive` | Free-text autocomplete (`:inline-complete?`, `:open-on-focus?`, `:submit-on-select?`). |
| `field` | `primitive`, `fieldset-primitive` | Auto-linked form field (`:root`, `:label`, `:control`, `:description`, `:error` with `role="alert"`) and fieldset (`:set`, `:legend`, `:description`), supporting explicit `:ui/parts` or automatic DOM control discovery. |
| `toast` | `create-toast-manager`, `add!`, `dismiss!`, `clear!`, `pause-all!`, `resume-all!`, `viewport-primitive` | Persistent Top-Layer toast stack that stays visible above open modals, with auto-dismiss and hover/focus pause. Slots: `:viewport`, `:item`, `:title`, `:description`, `:close`. |

---

## 3. Composable Behaviors (`shadow.grove.ui.behavior.*`) & Authoring Custom Primitives

When an interaction is not already a pre-packaged primitive, check `shadow.grove.ui.behavior.*` BEFORE writing custom DOM/pointer/keyboard code:

- **Focus & Navigation**: `roving` (`create-roving-focus`, `bind-indicator!`), `focus` (`spatial-move`, `create-grid-focus`, `by-cell`, `create-focus-recovery`, `keep-focus!`, `hold-focus!`), `shortcuts` (`create-shortcuts`, `global-shortcuts`, platform formatting, scopes, layer gating).
- **Overlays & Popups**: `layers` (Top Layer, `bind-layer!`, `inert-outside!`, `lock-scroll!`, `position!`, WAAPI motion, `bind-findable!`), `popup` (`create-popup`, `popup-*-slot` builders), `preview` (hover/focus warm-group preview).
- **Lists, Selection & Trees**: `listbox` (`create-listbox`, `create-selection`, `create-typeahead`), `selection` (`create-lasso`, `create-cell-range`), `tree` (`create-tree-collection`, `tree-from-paths`, `visible-tree-rows`, `tree-checked-states`, `toggle-tree-checked`), `virtualizer` (`create-virtualizer`), `stick_to_bottom`, `scroll_picker`, `async_options`.
- **Direct Manipulation & Drag-and-Drop**: `pointer` (`bind-drag!`, `create-drag-session`, `swallow-next-click!`), `gesture` (velocity, snap, spring, rubber-band, sector), `dnd` (`create-auto-scroll`, `bind-drag-preview!`, `create-draft-move`), `reorder` (`create-reorder`, `drop-index`, `grid-drop-index`, `moved-to` — pointer drag + keyboard reorder + live SR announcements), `tree_reorder`, `transfer` (cross-list / kanban), `move`, `resize`, `spans` (timeline spans + lane stacking), `swipe_actions`, `area` (2D pad), `viewport` (pan/zoom), `connect` (node edges), `repeat` (`bind-hold!`, `bind-repeat!`), `inline_edit` (`create-inline-edit` — Enter/F2/double-click/type to edit, Enter/Tab to commit, Escape to cancel, focus restoration).
- **Text, History, Storage & Mobile**: `text` (locale folding, fuzzy scoring/filter, highlight segments, caret rects, input history), `undo` (`create-undo-stack` with coalescing), `preferences` (storage, typed prefs, `color-scheme`, `pointer-kind`), `mobile` (`bind-viewport!`, `bind-avoid-keyboard!`, `matches-sheet?`).

### Wrapping Behaviors in `store/define-primitive`

To turn one or more behaviors into a first-class primitive usable with `(ref ctrl (ui/use my-prim opts))`, `(ui/sync! ctrl ...)`, `(event ...)`, and `:ui/part`:

```clojure
(def my-primitive
  (store/define-primitive
    {:name ::my-widget
     :controlled #{:order}
     :live #{:stop}
     :state (fn [opts] {:order (vec (:default-order opts)) :stop nil :editing nil})
     :sync (fn [state opts]
             (when (and (contains? opts :order) (not= (:order state) (:order opts)))
               {:order (vec (:order opts))}))
     :api (fn [ctx]
            ;; Instantiate behaviors with `ctx` (:store, :change, :commit, :dispatch,
            ;; :options, :element, :parts, :on-destroy, :emit-event, etc.)
            ;; Prefer `shadow.cljs.modern/defclass` for stateful controllers.
            ...)
     :slots {:list {:role "list"}
             :item {:role "listitem"
                    :focus :roving
                    :selects {:stop (store/by-value (fn [{:keys [key]}] [key nil]))}
                    :bind (fn [el {:keys [api] :as part}] ...)
                    :on {:keydown (fn [e {:keys [key api]}] ...)}}}}))
```

### Key Rules & Gotchas

- **`:live` keys & `:selects`**: Put high-frequency keys (`:highlighted`, `:dragging?`, `:stop`) in `:live` so DOM patches bypass component re-renders. When a `:selects` key stores a single composite value (like a vector tuple `[:button :save]` or map) rather than a multi-select collection, wrap its selector in `(store/by-value (fn [part] [k nil]))` so `moved-values` treats it atomically instead of diffing its elements.
- **`store-set!` vs `change`**: Use `store/store-set!` for internal/ephemeral state (`:mounted?`, `:stop`, `:editing`, `:reorder-draft`) and `(:change ctx)` / `(:commit ctx)` for user-facing controllable state (`:value`, `:open?`, `:checked?`, `:order`).
- **Keep `shadow-grove` primitives headless**: Use `store/compose-slot` when extending reusable slots like `popup/popup-trigger-slot`. Always return cleanup functions from `:bind`.
- **Browser check**: After building with `clojure -M:dev:release`, verify roving `tabindex`, modal `inert` + Escape focus restoration, and Top-Layer overlays in a real browser (with zero `goog.DEBUG` WAI-ARIA role warnings).
