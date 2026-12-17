# `shadow.grove.ui` — Headless UI Primitives & Composable Behaviors

`shadow.grove.ui` provides headless, WAI-ARIA-compliant UI primitives and composable interaction behaviors built natively for Shadow-Grove and Shadow-CSS.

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

### Element Binding (`:ui/part`, `:ui/parts`, `:ui/bind`, `:ui/binds`)

- Single part: `:ui/part [ctrl :slot]` or `:ui/part [ctrl :slot {:value k :disabled? false}]`.
- Composing multiple primitives on **one native element** without wrapper nodes:
  ```clojure
  [:button {:class $btn :ui/parts [[tb :button {:id :info}] [tip :trigger] [pop :trigger]]}
   "Info"]
  ```
  Each binding writes to an isolated attribute channel, preserving Shadow-CSS `:class`, author-owned attributes (`:aria-label`, `:title`), and non-clobbering ARIA across composed primitives.
- Standalone element behaviors: `:ui/bind spec` / `:ui/binds [spec ...]` accept `p/IElementBind` controllers (`Virtualizer`, `StickToBottom`), 1-arg fns `(fn [el] cleanup)`, or `[bind-fn & args]` vectors (invoked as `(apply bind-fn el args)` in Phase 2, diffed by value equality, cleaned up on change/unmount).
- **Explicit IDs**: NEVER put a raw `:id` attribute on an element with `:ui/part` or `:ui/parts`. Pass `{:id "prefix"}` to `(ui/use prim ...)` or `{:dom-id "exact-id"}` in `:ui/part` props so all `aria-controls`/`aria-labelledby`/`aria-describedby` references stay synchronized.
- **No attribute overlap**: do not manually set ARIA/visibility attributes managed by a primitive (`:aria-expanded`, `:aria-selected`, `:aria-checked`, `:hidden`, `:tabindex`). Style via `data-*` selectors (`&[data-open]`, `&[data-closed]`, `&[data-checked]`, `&[data-indeterminate]`, `&[data-selected]`, `&[data-highlighted]`, `&[data-disabled]`, `&[data-pending]`, `&[data-dragging]`, `&[data-invalid]`, `&[data-starting-style]`, `&[data-ending-style]`) and CSS custom properties (`--slider-percent`, `--indicator-left`, `--indicator-width`, `--panel-height`, `--anchor-width`, `--available-height`, `--transform-origin`, `--arrow-offset`).

### Presence & Exit Animations (`ui/when-present`)

Always wrap overlay content and collapsible panels in `(ui/when-present [ctrl :slot props?] (<< ...))` (or pass `(fn [slot-state] (<< ...))`) so elements stay mounted during WAAPI `data-ending-style` exit transitions before unmounting.

### High-Performance Lists (`sg/each`)

Pair constant-identity `ref` handles with `(sg/each items :value [item] (<< [:div {:ui/part [combo :item {:value (:value item) :label (:label item)}]} ...]))`. Style selection/highlight via CSS (`&[data-selected]` / `&[data-highlighted]`) instead of closing over the selected set inside `sg/each`, keeping list items 0-rerender during keyboard navigation.

---

## 2. Primitive Inventory (`shadow.grove.ui.primitives.*`)

Extract the `ns` docstrings of the primitives you need in one batch command (see `SKILL.md`) for exact options, slots, and examples before wiring.

| Namespace | Exports | Key Slots & Part-Key Prop | Default Events |
|---|---|---|---|
| `button` | `primitive`, `wait-until!`, `set-pending!`, `pending?` | `:root` | `::button/action` |
| `toolbar` | `primitive`, `focus!` | `:root`, `:button`, `:link`, `:input`, `:group`, `:separator` (item prop: `:id`) | — |
| `switch` | `primitive` | `:root`, `:thumb` | `::switch/checked-change` |
| `checkbox` | `primitive`, `group-primitive`, `group-checked` | `:root`, `:indicator`, `:input`, `:group` (opts: `{:group grp :value k}` or `{:group grp :parent? true}`) | `::checkbox/checked-change`, `::checkbox/value-change`, `::checkbox/value-commit` |
| `toggle` | `primitive`, `group-primitive` | `:group` (`group-primitive`), `:root` (`primitive`, item opt: `{:group grp :value k}` / `{:toolbar tb :id k}`) | `::toggle/pressed-change`, `::toggle/value-change`, `::toggle/value-commit` |
| `radio` | `primitive` | `:group`, `:item`, `:indicator`, `:input` (item prop: `:value`) | `::radio/value-change`, `::radio/value-commit` |
| `segmented-control` | `primitive` | `:root`, `:item` (prop: `:value`), `:indicator` (`--indicator-*`) | `::segmented-control/value-change`, `::segmented-control/value-commit` |
| `tabs` | `primitive` | `:root`, `:list`, `:tab`, `:indicator`, `:panel` (prop: `:value`; `:panel` uses `ui/when-present`) | `::tabs/value-change`, `::tabs/value-commit` |
| `collapsible` | `primitive`, `accordion-primitive` | `:root`, `:item` (`accordion-primitive`), `:trigger`, `:panel` (`ui/when-present`, `--panel-height`; accordion prop: `:id`) | `::collapsible/open-change`, `::collapsible/value-change`, `::collapsible/value-commit` |
| `slider` | `primitive` | `:root`, `:control`, `:track`, `:indicator`, `:thumb` (`--slider-percent`) | `::slider/value-change`, `::slider/value-commit` |
| `number-input` | `primitive` | `:root`, `:group`, `:input`, `:decrement`, `:increment` | `::number-input/value-change`, `::number-input/value-commit` |
| `dialog` | `primitive`, `alert-primitive`, `drawer-primitive` | `:trigger`, `:backdrop`, `:content`, `:title`, `:description`, `:close` (`:backdrop`/`:content` use `ui/when-present`; drawer `data-side`) | `::dialog/open-change`, `::dialog/payload-change`, `::dialog/dismiss-attempt` |
| `popover` | `primitive`, `tooltip-primitive` | `:trigger`, `:content` (`ui/when-present`), `:arrow`, `:title`, `:description`, `:close` | `::popover/open-change`, `::popover/payload-change`, `::popover/dismiss-attempt` |
| `select` | `primitive` | `:root`, `:trigger`, `:value`, `:content` (`ui/when-present`), `:input`, `:list`, `:item` (prop: `:value`), `:group`, `:group-label`, `:empty`, `:clear`, `:arrow` | `::select/value-change`, `::select/value-commit`, `::select/open-change`, `::select/query-change`, `::select/dismiss-attempt` |
| `listbox` | `primitive` | `:root`, `:item` (prop: `:value`), `:item-indicator`, `:group`, `:group-label`, `:separator` | `::listbox/value-change`, `::listbox/value-commit` |
| `combobox` | `primitive` | `:root`, `:label`, `:input`, `:trigger`, `:content` (`ui/when-present` unless `:inline?`), `:list`, `:item` (prop: `:value`), `:create`, `:empty`, `:clear`, `:arrow` | `::combobox/value-change`, `::combobox/query-change`, `::combobox/open-change`, `::combobox/value-commit`, `::combobox/create`, `::combobox/dismiss-attempt` |
| `autocomplete` | `primitive` | `:root`, `:label`, `:input`, `:trigger`, `:clear`, `:content` (`ui/when-present` unless `:inline?`), `:list`, `:item` (prop: `:value`), `:empty`, `:arrow` | `::autocomplete/value-change`, `::autocomplete/open-change`, `::autocomplete/value-commit`, `::autocomplete/submit`, `::autocomplete/dismiss-attempt` |
| `field` | `primitive`, `fieldset-primitive` | Field: `:root`, `:label`, `:control`, `:description`, `:error`. Fieldset: `:set`, `:legend`, `:description` | — |
| `toast` | `init!`, `items`, `get-manager`, `add!`, `dismiss!`, `clear!`, `pause-all!`, `resume-all!`, `viewport-primitive` | `:viewport`, `:item` (prop: `:id`), `:close` (prop: `:id`, auto-dismisses unless canceled) | `::toast/dismiss` |

---

## 3. Composable Behaviors (`shadow.grove.ui.behavior.*`) & Custom Primitives

When an interaction is not already a pre-packaged primitive, inspect `shadow.grove.ui.behavior.*` BEFORE writing custom DOM/pointer/keyboard code:

- **Focus & Navigation**: `roving` (`create-roving-focus`, `p/-roving-items`/`-roving-check!`/`-roving-tab-index`/`-roving-focus!`/`-roving-keydown`/`-roving-bind`, `bind-indicator!`), `focus` (`spatial-move`, `create-grid-focus`, `by-cell`, `create-focus-recovery`, `keep-focus!`, `hold-focus!`), `shortcuts` (`init!`, `use`, `entries`, `scope!` hook, `deftx` `set-scope!` fx, per-runtime platform formatting, layer gating).
- **Overlays & Popups**: `layers` (runtime-scoped overlay stack, Top Layer, `bind-layer!`, `inert-outside!`, `lock-scroll!`, `position!`, WAAPI motion, `bind-findable!`), `popup` (`create-popup`, `popup-*-slot` builders), `preview` (hover/focus warm-group preview).
- **Lists, Selection & Trees**: `listbox` (`create-listbox`, `create-selection`, `create-typeahead`), `selection` (`create-lasso`, `create-cell-range`), `tree` (`create-tree-collection`, `tree-from-paths`, `visible-tree-rows`, `tree-checked-states`, `toggle-tree-checked`), `virtualizer` (`create-virtualizer`, `bind-measure`, `IDeref`/`IWatchable`/`IRefDestroy`/`IElementBind`), `stick_to_bottom` (`IDeref`/`IWatchable`/`IRefDestroy`/`IElementBind`), `scroll_picker`, `async_options` (`IDeref`/`IWatchable`/`IRefDestroy`).
- **Direct Manipulation & Drag-and-Drop**: `pointer` (`bind-drag!`, `create-drag-session`, `swallow-next-click!`), `gesture` (velocity, snap, spring, rubber-band, sector), `dnd` (`create-auto-scroll`, `bind-drag-preview!`, `create-draft-move`), `reorder` (`create-reorder`, `reorder-bind`, `reorder-keydown!`, `reorder-order`, `reorder-moving?`, `reorder-dragging?`, `reorder-move!`, `drop-index`, `grid-drop-index`, `moved-to`), `tree_reorder`, `transfer` (cross-list / kanban), `move`, `resize`, `spans` (timeline spans + lane stacking), `swipe_actions`, `area` (2D pad), `viewport` (pan/zoom), `connect` (node edges), `repeat` (`bind-hold!`, `bind-repeat!`), `inline_edit` (`create-inline-edit`, `edit-id`, `edit-start!`, `edit-keydown!`, `edit-dblclick!`, `edit-bind-input`, `edit-input-keydown!`, `edit-end!`, `edit-cancel!`).
- **Text, History, Storage & Mobile**: `text` (per-runtime locale folding, fuzzy scoring/filter, highlight segments, caret rects, input history), `undo` (`create-undo-stack`, `IDeref`/`IWatchable`/`IRefDestroy`), `preferences` (`init!`, `watch`, `get-pref`, `deftx` `set-pref!`/`cycle-pref!` fx, storage, typed prefs, `color-scheme`, `pointer-kind`, `IDeref`/`IWatchable`/`IRefDestroy`), `mobile` (`bind-viewport!`, `bind-avoid-keyboard!`, `matches-sheet?`, reactive `sheet?` / `create-sheet-media`), `dom` (`init-announcer!`, `set-announcer!`, `announce!` + `deftx` fx).

### Wrapping Behaviors in `store/define-primitive`

```clojure
(def my-primitive
  (store/define-primitive
    {:name ::my-widget
     :controlled #{:order}
     :live #{:stop :reorder-draft}
     :state (fn [opts] {:order (vec (:default-order opts)) :stop nil :editing nil :reorder-draft nil})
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

- **Part-key extraction (`store/default-part-key`)**: `pctx` gets `:key` from `:id`, `:value`, or `:index` in `:ui/part` props — **NOT `:key`** (unless the slot spec provides a custom `:key fn`).
- **Protocol methods vs wrapper fns**: `behavior/roving` exposes `p/IRoving` protocol methods (`p/-roving-items`, `p/-roving-check!`, `p/-roving-tab-index`, `p/-roving-focus!`, `p/-roving-keydown`, `p/-roving-bind`) from `shadow.grove.ui.protocols`, while `behavior/reorder` (`reorder/reorder-*`) and `behavior/inline-edit` (`inline-edit/edit-*`) expose direct wrapper functions.
- **`:live` keys & `:selects`**: Put high-frequency keys (`:highlighted`, `:dragging?`, `:stop`, `:reorder-draft`) in `:live` so DOM patches bypass component re-renders. When a `:selects` key stores a single composite value (like `[key nil]`) rather than a multi-select collection, wrap its selector in `(store/by-value (fn [part] [k nil]))`.
- **`store-set!` vs `change` vs `emit-event`**: Use `store/store-set!` for internal/ephemeral state (`:mounted?`, `:stop`, `:editing`, `:reorder-draft`). Use `((:change ctx) :order next details)` for controllable state (automatically emits `<ns>/<key>-change`), or `((:emit-event ctx) {:e ::my-ev :e/bubble? false} payload dom-ev)` for custom actions (like inline rename).
- **Cleanup composition**: Always return a single cleanup function from `:bind` that invokes every behavior cleanup function.
- **iOS WebKit dialogs + auto-focused inputs**: Do not run CSS `opacity` or `transform` enter transitions (`[data-starting-style]`) on `position: fixed` / Top-Layer mobile dialog sheets that focus an `<input>` on open. On iOS WebKit (`CriOS`/Safari), a composited transition running while the virtual keyboard resizes the viewport shifts nested `overflow-y: auto` (`WKChildScrollView`) touch hit-testing down by the keyboard height; disable transitions (`transition: none; opacity: 1; transform: none;`) on the mobile breakpoint instead.
- **Browser check**: Verify zero `goog.DEBUG` WAI-ARIA role warnings, roving `tabindex`, modal `inert` + Escape focus restoration, and Top-Layer overlays.
