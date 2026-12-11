# `shadow.grove.ui` — Headless UI Primitives for ClojureScript & Shadow-Grove

`shadow.grove.ui` is an idiomatic ClojureScript port of the behavioral architecture of [`@ui-sdk/core`](https://www.npmjs.com/package/@ui-sdk/core) (initially ported from `0.1.0-beta.24`, synced through upstream commit `12379238` / post `0.1.0-beta.25`), adapted for persistent Clojure data structures, Shadow-Grove (`defc`, `ref`, `hook`, `bind`, `sg/watch`, `sg/each`, `deftx`), and Shadow-CSS.

Its core rule is **separation of behavior from presentation**:
- Primitives own **state machines, keyboard navigation, WAI-ARIA semantics, focus management, Top-Layer stacking, collision positioning, and exit-animation lifecycle**.
- Components own **HTML structure, Shadow-CSS styling, and application state** (via Grove KV tables and `deftx` transactions).

For live interactive examples covering every primitive, run `npx shadow-cljs watch examples` and visit:
- [`/ui-sdk/`](http://localhost:3020/ui-sdk/) (`src/dev/examples/ui_sdk.cljs`) — Overview & architecture showcase
- [`/ui-controls/`](http://localhost:3020/ui-controls/) (`src/dev/examples/ui_controls.cljs`) — Switch, Segmented Control, Slider, Number Input
- [`/ui-disclosure/`](http://localhost:3020/ui-disclosure/) (`src/dev/examples/ui_disclosure.cljs`) — Collapsible, Accordion, Tabs
- [`/ui-overlays/`](http://localhost:3020/ui-overlays/) (`src/dev/examples/ui_overlays.cljs`) — Dialog, Alert Dialog, Drawer, Popover, Tooltip, Toast
- [`/ui-select/`](http://localhost:3020/ui-select/) (`src/dev/examples/ui_select.cljs`) — Single Select & Searchable Multi-Select Combobox

---

## 1. Architecture Overview

```
Pure CLJS Kernel (tested in Node & Chromium via src/test/shadow/grove/ui/{roles,math,store,primitives}_test.cljs)
├── shadow.grove.ui.protocols  Core behavioral protocols (IPrimitiveHandle, ICancelable, IElementBind, IOverlay, IToggle, IValue, IRoving, IListbox, ISelection, IPopupController, IArea, IViewport, IUndoStack)
├── shadow.grove.ui.roles      WAI-ARIA role ontology & static/runtime invariant checks
├── shadow.grove.ui.math       Pure algorithms: roving focus, decimal snap, on-grid, selection, fuzzy/typeahead, placement
└── shadow.grove.ui.store      define-primitive, defclass Store/Instance (0 atoms per instance), :live keys, O(1) & custom :selects, change/commit/dispatch, settle-draft, derive-state!, dismissal?, compose-slot, ID aliasing

Browser Platform & Composable Behaviors (CLJS — built with `shadow.cljs.modern/defclass` + protocols; pure tests in `behavior/behaviors_test.cljs`, browser tests in `*_browser_test.cljs`)
├── shadow/grove/ui/base.css   Static @layer ui-sdk reset (included via :shadow.css/include)
├── shadow.grove.ui.dom        Input modality tracker, multi-channel DOM patcher, tabbables/visibility/order, runtime-scoped live announcements (`init-announcer!`, `announce!` + `deftx` fx), button/fieldset helpers
└── shadow.grove.ui.behavior.*
    ├── roving                 RovingFocus (IRoving, supports custom `:move`) + sliding active indicator CSS vars
    ├── focus                  2D spatial navigation (`spatial-move`), 2D grid roving (`create-grid-focus`, `by-cell`), focus recovery, focus guards (`keep-focus!`, `hold-focus!`)
    ├── pointer                rAF-coalesced drag (`bind-drag!`), single-drag `DragSession`, click suppression (`swallow-next-click!`)
    ├── gesture                Velocity tracking, inertial projection, snap target choice, analytical spring solver/easing, rubber-band, radial sectors
    ├── area                   2D direct-manipulation surface (`create-area` / IArea — color pads, XY mixers, pan minimaps)
    ├── viewport               Pan/zoom/pinch/wheel/keyboard viewport (`create-viewport` / IViewport — infinite canvases & bounded media frames)
    ├── layers                 Runtime-scoped overlay stack, Top Layer, `bind-layer!`, ref-counted inert & scroll-lock, position!, WAAPI motion, `hidden="until-found"` (`bind-findable!`)
    ├── popup                  PopupController (IOverlay, IPopupController) + presets + reusable popup-*-slot builders
    ├── preview                Hover/focus delayed preview with warm-group instant handoff (`create-preview`)
    ├── listbox                Typeahead, SelectionModel (ISelection), Listbox (IListbox)
    ├── selection              Marquee lasso (`create-lasso`), 2D cell-range selection & TSV clipboard helpers (`create-cell-range`, `by-cell-range`)
    ├── tree                   Tree collection indexing (`create-tree-collection`), `tree-from-paths`, visible row flattening, tri-state cascade checking
    ├── repeat                 Press-and-hold (`bind-hold!`) and hold-to-repeat (`bind-repeat!`) for steppers & actions
    ├── undo                   Coalesced undo/redo stack (`create-undo-stack` / IUndoStack, `IDeref`/`IWatchable`/`IRefDestroy`)
    ├── text                   Locale-aware folding (per-runtime `set-match-locale!`), fuzzy matching & highlight segments, caret rects, input edge checks, Up/Down input history, input hints
    ├── shortcuts              Runtime-scoped keyboard shortcuts (`init!`, `use`, `entries`, `scope!`, `deftx` `set-scope!` fx), per-runtime platform, layer gating, `aria-keyshortcuts`
    ├── dnd                    Edge auto-scroll, floating drag preview, optimistic `create-draft-move`, `settle-draft`
    ├── reorder                1D list & 2D grid drag/keyboard reorder (`create-reorder`, `drop-index`, `grid-drop-index`)
    ├── tree_reorder           Tree drag/keyboard reorder with reparenting & depth clamping (`create-tree-reorder`)
    ├── transfer               Cross-list / kanban drag & keyboard transfer (`create-transfer`)
    ├── move                   2D freeform drag & keyboard move with grid snap & bounds (`create-move`)
    ├── resize                 8-handle / 2-edge box & split-pane resize with aspect lock (`create-resize`, `resize-box`)
    ├── spans                  Timeline / calendar span create, move, resize & lane stacking (`create-spans`, `stack-spans`)
    ├── swipe_actions          Touch swipe-to-reveal action drawers with velocity/spring settle (`create-swipe-actions`)
    ├── connect                Node-graph port-to-port edge creation with magnetic snapping (`create-connect`)
    ├── virtualizer            Variable-size virtual scroll windowing with ResizeObserver & scroll correction (`create-virtualizer`)
    ├── stick_to_bottom        Chat/log auto-scroll tailing with user-scroll pause (`create-stick-to-bottom`)
    ├── scroll_picker          Scroll-snap wheel picker binding (`bind-scroll-picker!`)
    ├── inline_edit            Inline edit-in-place state machine (`create-inline-edit`)
    ├── async_options          Debounced, AbortController-guarded async search & pagination (`create-async-options`)
    ├── preferences            `localStorage`/`sessionStorage`/cookie storage, typed preferences (`init!`, `watch`, `get-pref`, `deftx` `set-pref!`/`cycle-pref!` fx, `IRefDestroy`), SSR pre-paint script, `color-scheme`, `pointer-kind`
    └── mobile                 VisualViewport & soft-keyboard inset tracking (`bind-viewport!`, `bind-avoid-keyboard!`, `matches-sheet?`, reactive `sheet?` / `create-sheet-media`)

Shadow-Grove Adapter
└── shadow.grove.ui            (ref ctrl (ui/use ...)), (hook (ui/sync! ...)) / (bind ... (ui/sync! ...)),
                               imperative protocol helpers (ui/open!, ui/close!, ui/toggle!, ui/set-checked!, ui/set-value!, ui/commit!),
                               (ui/when-present [ctrl :slot] ...), :ui/part, :ui/parts, :ui/bind, :ui/binds

Headless Primitives (shadow.grove.ui.primitives.*)
├── button                     Action button with async `pending?` / `wait-until!`, `aria-busy`, `focusable-when-disabled?`, `<fieldset>` support
├── toolbar                    `role="toolbar"` roving tab stop (`:root`, `:button`, `:link`, `:input`, `:group`, `:separator`) + nested `toggle` integration
├── switch                     role="switch", cancelable toggle
├── checkbox                   Tri-state Checkbox (primitive) + Checkbox Group (group-primitive)
├── toggle                     Pressed Toggle button (primitive) + roving Toggle Group (group-primitive), composable inside `toolbar`
├── radio                      Radio Group (radiogroup/radio), roving focus, Arrow navigation
├── segmented-control          radiogroup/radio, roving focus, sliding indicator
├── tabs                       tablist/tab/tabpanel, automatic/manual activation, sliding indicator
├── collapsible                Single disclosure (primitive) + keyed multi/single Accordion (accordion-primitive)
├── slider                     role="slider", pointer drag + live preview vs commit split
├── number-input               role="spinbutton", decimal-safe stepping + hold-to-repeat
├── dialog                     Modal Dialog (primitive), Alert Dialog (alert-primitive), Slide-over Drawer (drawer-primitive)
├── popover                    Anchored Popover (primitive) + Hover/Focus Tooltip (tooltip-primitive)
├── select                     Single Select & Searchable Multi-Select Combobox (200+ items, 0-rerender highlight)
├── listbox                    Standalone Listbox (virtual or roving focus, single/multi-select, typeahead)
├── combobox                   Searchable Combobox (popup or :inline? true, :filter, :auto-highlight?, :create)
├── autocomplete               Free-text Autocomplete (:inline-complete?, :open-on-focus?, :submit-on-select?)
├── field                      Form Field (primitive: label/control/description/error + bindFoundControl) & Fieldset (fieldset-primitive)
└── toast                      Persistent Top-Layer Toast (`toast/init!` on `rt-ref` + `deftx` fx, `viewport-primitive`)
```

---

## 2. Using Primitives in Shadow-Grove Components

### 2.1 Lifecycle (`ref`), Events (`event`), Unified Sync & Watch (`ui/sync!`), & Imperative Protocols

Split **static lifecycle setup** (`ref`), **reactive dynamic syncing** (`ui/sync!`), and **event handling** (`event`):

- **`(ref ctrl (ui/use prim static-opts))`** — uses Shadow-Grove's `IRefInit`, `IRefDidUpdate` (flushing queued `:ui/part` bindings automatically after every update), and `IRefDestroy`. Because callbacks are handled via `(event ...)`, `ref` never needs dynamic args or `volatile!` smuggling — only static structural options (like `:side :right` or `:multiple? true`).
- **`(event ::slider/value-commit [env {:keys [value reason source]} ctrl] ...)`** — every primitive emits default non-bubbling namespaced events (`:e/bubble? false`) with a **pure EDN** flat event map (`:e`, `:value`, `:reason`, `:source`) and the `PrimitiveHandle` (`ctrl`) as the 3rd argument (replacing the raw DOM event, which the primitive already handled). Unhandled default events are silent no-ops and never bubble into parent components.
  - Default event keywords follow `<primitive-ns>/<key>-change` and `<primitive-ns>/<key>-commit` (e.g. `::switch/checked-change`, `::collapsible/open-change`, `::slider/value-change`, `::slider/value-commit`, `::number-input/value-commit`, `::segmented/value-change`, `::tabs/value-change`, `::select/value-change`, `::dialog/open-change`, `::dialog/dismiss-attempt`, `::popover/open-change`, `::toast/dismiss`).
  - When a single `defc` owns multiple primitives of the same type, either branch on `(identical? ctrl my-ref)` in the default event handler, or pass a static event keyword option (e.g. `(ui/use switch/primitive {:on-checked-change ::toggle-lock!})`) which dispatches through standard bubbling `gp/handle-event!`.
- **`(hook (ui/sync! ctrl {:value v}))`** — push-only; checks `shadow.grove.runtime/slot-observed?` and skips subscribing to `ctrl`'s store.
- **`(bind {:keys [open?]} (ui/sync! ctrl))`** — watch-only; subscribes to non-`:live` store changes (skipping `:highlighted`, `:dragging?`, `:stop`).
- **`(bind {:keys [value open?]} (ui/sync! ctrl {:value v :min mn}))`** — sync + watch atomically in **one** slot, suppressing self-invalidation while that slot runs so syncing options never triggers a redundant second slot execution or re-schedule. *(Primitive handles also implement `IDeref` + `IWatchable`, so `@ctrl` inside `(event ...)` and standalone `(sg/watch ctrl)` still work if needed.)*
- **Standard controlled vs uncontrolled modes**: `slider/primitive` and `number-input/primitive` implement standard `@ui-sdk/core` controlled (`:value` + `::value-change` + `::value-commit`) and uncontrolled (`:default-value`) modes. Application-specific optimistic drafts or debouncing live in userland above the SDK.
- **Imperative protocol controls**: `PrimitiveHandle` delegates `IOverlay`, `IToggle`, `IValue`, and `ICancelable`, so components call `(ui/open! panel)`, `(ui/close! quick-pop {:focus? false})`, `(ui/toggle! sw)`, `(ui/set-value! vol-slider 75)`, `(ui/commit! vol-slider)`, and `(ui/cancel! ctrl)` directly.

```clojure
(ns my.app.ui
  (:require
    [shadow.grove :as sg :refer (defc deftx <<)]
    [shadow.grove.ui :as ui]
    [shadow.grove.ui.primitives.collapsible :as collapsible]
    [shadow.grove.ui.primitives.slider :as slider]))

(defc ui-volume-panel [track-id]
  ;; 1. Static lifecycle only — no dynamic args, no closures, no volatiles.
  (ref vol-slider (ui/use slider/primitive {:min 0 :max 100 :step 1 :large-step 10}))
  (ref details (ui/use collapsible/primitive {:default-open? false}))

  ;; 2. Read app state from Grove KV table + reactive primitive state via ui/sync!.
  (bind {:keys [volume]} (sg/kv-lookup :track track-id))
  (bind {:keys [open?]} (ui/sync! details))
  (bind {:keys [value]} (ui/sync! vol-slider {:value volume}))

  ;; 3. Handle primitive events via Grove `(event ...)` — sees args, binds, and refs dynamically!
  (event ::slider/value-change [env {:keys [value]} _]
    (sg/run-tx env (preview-volume! track-id value)))
  (event ::slider/value-commit [env {:keys [value]} _]
    (sg/run-tx env (commit-volume! track-id value)))

  (render
    (<< [:div
         [:button {:ui/part [details :trigger]} (if open? "Hide mixer" "Volume")]
         (ui/when-present [details :panel]
           (<< [:div {:class $panel :ui/part [details :panel]}
                [:span (str value "%")]
                [:div {:class $track :ui/part [vol-slider :track]}
                 [:div {:class $fill :ui/part [vol-slider :indicator]}]
                 [:div {:class $thumb :aria-label "Volume" :ui/part [vol-slider :thumb]}]]]))])))
```

### 2.2 Synchronous Cancellation via `(ui/cancel! ctrl)` & Direct `deftx` Options

Primitive change events dispatch synchronously inside `make-change`, allowing component `(event ...)` slots to veto an uncontrolled transition or inspect cancellation state via `(ui/cancel! ctrl)` / `(ui/canceled? ctrl)`:

```clojure
(event ::dialog/open-change [env {:keys [value reason] :as ev} ctrl]
  (if (and (not value) (= :outside-press reason) unsaved-changes?)
    (ui/cancel! ctrl)
    (sg/run-tx env (set-dialog-open! value))))
```

Keep imperative `(ui/cancel! ctrl)` calls inside `(event ...)` handlers rather than inside `deftx` transactions so transactions remain pure `tx-env -> tx-env` functions (controlled components backed by KV naturally guard transitions in `deftx` by deciding whether to update state). For simple KV updates that do not need component locals, you can pass a `deftx` directly in `:on-*` options (e.g. `(ui/use switch/primitive {:on-checked-change (set-notifications!)})`), skipping the `(event ...)` bridge altogether.

If you need an event to bubble up to a parent component or runtime `reg-event`, pass an explicit keyword or map via the `:on-*` option (e.g. `{:on-checked-change ::my-parent-event}` or `{:on-checked-change {:e ::my-event :slot :mute}}`).

### 2.3 Direct Element Binding (`:ui/part` and `:ui/parts`)

- Single part: `:ui/part [ctrl :slot]` or `:ui/part [ctrl :slot {:value k :disabled? false}]`.
- Composing multiple primitives onto **one native element** (replaces React's `asChild` / Web Components wrappers):
  ```clojure
  [:button {:class $btn :ui/parts [[tooltip :trigger] [drawer :trigger]]} "Open"]
  ```
  Each part writes to its own tracked attribute channel (`[:part inst-id slot key]` and `[:live inst-id slot key]`), so composed primitives never clobber each other or Shadow-CSS `:class` attributes.
- **Avoid attribute overlap**: do not declare the same dynamic ARIA/state attribute (e.g. `:aria-expanded`, `:hidden`) on both `(<< [...])` and a bound `:ui/part`. Style state declaratively in Shadow-CSS via `&[data-open]`, `&[data-checked]`, `&[data-selected]`, `&[data-highlighted]`, `&[data-disabled]`, `&[data-dragging]`, `&[data-starting-style]`, `&[data-ending-style]`, and CSS variables (`--slider-percent`, `--indicator-left`, `--panel-height`, `--anchor-width`, `--available-height`, `--transform-origin`).
- **Explicit IDs (`{:id ...}` / `:dom-id`) & `author-owned-attrs`**: never combine a DOM `:id` attribute with `:ui/part` or `:ui/parts`. To customize generated IDs, pass `{:id "my-prefix"}` to `(ui/use prim ...)` or `{:dom-id "exact-id"}` inside `:ui/part` props — referencing `aria-controls` / `aria-labelledby` attributes automatically rewrite to match. Author-supplied `:aria-label`, `:title`, `:autocomplete`, etc. are never overwritten.

### 2.4 Presence & Exit Animations (`ui/when-present`)

`(ui/when-present [ctrl :content] (<< ...))` mounts its body only while the slot's `:present` predicate is true — keeping overlay/panel DOM mounted while WAAPI `data-ending-style` CSS transitions finish before setting `:mounted? false`.

Pass a 1-arg function to read slot-derived state (such as a multi-trigger popover's `:payload`):

```clojure
(ui/when-present [quick-pop :content]
  (fn [{:keys [payload]}]
    (<< [:div {:class $popover :ui/part [quick-pop :content {:side :bottom :align :end}]}
         (:label payload)])))
```

### 2.5 Lists with `sg/each`

Because `(ref combo (ui/use select/primitive ...))` has constant identity, pairing it with `sg/each` avoids re-rendering list items on state changes:

```clojure
(sg/each items :value [{:keys [value label keywords]}]
  (<< [:div {:class $option :ui/part [combo :item {:value value :label label :keywords keywords}]}
       [:span label]]))
```

Style selected indicators with CSS (`&[data-selected]::after { content: "✓"; }`) so item templates don't even need to close over the current selection.

---

## 3. Authoring New Primitives (`store/define-primitive`)

### 3.1 Primitive Specification Map

```clojure
(def primitive
  (store/define-primitive
    {:name       ::my-widget       ;; namespaced keyword derives default event ns (::my-widget/value-change) and data-slot="my-widget"
     :controlled #{:value}         ;; documentation/contract of controllable state keys
     :live       #{:highlighted}   ;; high-frequency keys: updates bypass component re-renders & sg/watch!
     :state      (fn [opts] ...)   ;; (fn [initial-opts] -> initial persistent state map)
     :sync       (fn [state opts] ...) ;; optional (fn [cur-state merged-opts] -> patch map or nil)
     :api        (fn [ctx] ...)    ;; stitches behaviors together; returns a defclass controller implementing shadow.grove.ui.protocols
     :slots      {:root   {...}
                  :item   {...}}}))
```

Prefer **`shadow.cljs.modern/defclass`** (`[shadow.cljs.modern :refer (defclass)]` or `:as modern`) for stateful behavior/primitive controllers and implement the shared protocols in `shadow.grove.ui.protocols` (`IOverlay`, `IToggle`, `IValue`, `IRoving`, `IListbox`, `ISelection`, `IPopupController`). That compiles to compact JS classes with mutable fields (zero per-instance atoms), static protocol dispatch, and Closure `:advanced` dead-code elimination.

When extending reusable slot definitions (such as `popup/popup-trigger-slot` or `popup/popup-content-slot`), use **`store/compose-slot`**:

```clojure
:content
(store/compose-slot
  (popup/popup-content-slot {:role "dialog" :modal-attr? true})
  {:attrs (fn [state _] {:data-side (name (:side state))})})
```

`store/compose-slot` merges `:attrs`, `:live`, `:state`, and `:selects`, chains `:on` / `:press` handlers (honoring `defaultPrevented`) and `:bind` effects (with reverse LIFO cleanup), and allows explicit `nil` overrides (`{:role nil :press nil :attrs (fn [_ _] {:tabindex nil})}`) to clear inherited attributes or behaviors cleanly.

### 3.2 `ctx` Passed to `:api`

| Key | Type / Signature | Purpose |
| --- | --- | --- |
| `:id` | `string` | Unique instance ID (`(:id opts)` or auto-generated `"<name>-N"`). |
| `:name` / `:name-str` | `keyword` / `string` | Primitive name. |
| `:env` | `map \| nil` | Immutable Shadow-Grove component `env` (from `IRefInit`). |
| `:store` | store map | Use `store/store-get`, `store/store-set!`, `store/store-subscribe`. |
| `:options` | `(fn [] merged-opts)` | Always returns latest merged static + dynamic options. |
| `:change` | `(fn [k new-val details] -> bool)` | Controlled/uncontrolled state change with cancelable details & reentrancy guard. |
| `:commit` | `(fn [k val details])` | Fires `:on-<k>-commit` (skipped while destroying). |
| `:dispatch` | `(fn [k payload details] -> bool)` | Fires cancelable semantic/action events (`:on-<k>` or default event) with reentrancy guard. |
| `:parts` | `(fn [])` / `(fn [slot-kw])` | Registered part records `{:slot :key :props :el ...}` across all slots or for `slot-kw`. |
| `:element` | `(fn [slot-kw])` / `(fn [slot-kw part-key])` | Live DOM element for a bound part. |
| `:props` | `(fn [slot-kw])` | Current props map for a bound part. |
| `:on-options` | `(fn [listener])` | Subscribe to `sync-options!` calls `(fn [next-opts synced-patch])`. |
| `:on-destroy` | `(fn [cleanup-fn])` | Register cleanup run in reverse order on `destroy-instance!`. |
| `:destroying?` | `(fn [] bool)` | True during teardown. |
| `:emit-event` / `:warn` | fns | Runtime hooks supplied by `shadow.grove.ui`. |

### 3.3 Slot Definition Map

| Key | Signature / Type | Purpose |
| --- | --- | --- |
| `:role` | `string` or `(fn [state part] role-str)` | WAI-ARIA role (sets `role` attr and enables contract checking). Dynamic fns must also set `:roles [...]`. |
| `:focus` | `:roving \| :tab-stop \| :active-descendant \| :native \| {:none "why"}` | Required by `roles.cljs` for focusable ARIA roles. |
| `:keys` | `[:ArrowDown ...] \| {:none "why"}` | Required by `roles.cljs` for keyed ARIA roles (must pair with `:on {:keydown ...}` unless exempt). |
| `:selects` | `{state-key (fn [part] [watched-vals])}` or `{state-key {:values fn :moved fn}}` | **O(1) subscription filter**: part only updates when `state-key` transitions into/out of `watched-vals` (empty `[]` skips key), or when custom `:moved` returns keys intersecting `:values` (use `store/by-value` for composite vector/map scalar keys like `[:button :save]`, or `focus/by-cell` / `selection/by-cell-range`). |
| `:present` | `(fn [state part] bool)` | Controls `ui/when-present` mounting (keep true while exit animations run!). |
| `:state` | `(fn [state part] map)` | Derived slot state passed to `(ui/when-present ... (fn [slot-state] ...))`. |
| `:attrs` | `(fn [state part] attr-map)` | Pure HTML/ARIA/data attributes + optional `:style {:--var "..."}`. Re-run on non-live store changes. |
| `:live` | `(fn [state part] attr-map)` | High-frequency attributes patched directly to DOM on live writes (`tabindex`, `data-highlighted`, `data-dragging`, `aria-activedescendant`). |
| `:press` | `(fn [part dom-event])` | WAI-ARIA press handler (native click + Enter/Space on non-native elements; respects author `preventDefault()` & disabled state). |
| `:on` | `{:keydown (fn [dom-event part]) ...}` | Native DOM listeners attached *after* author `:on-*` handlers (skips `defaultPrevented` & IME composition on `keydown`). |
| `:bind` | `(fn [el part] cleanup-fn?)` | Post-enter DOM effect (roving focus, pointer drag, Top Layer, WAAPI motion, repeat). Runs once per mounted part; return zero-arg cleanup fn. |

Every slot function receives `part`:
`{:id :slot :key :props :el :store :api :instance}` where `:key` defaults via `store/default-part-key` (`:id` -> `:value` -> `:index` -> `:default`).

### 3.4 Coding & Testing Rules for New Primitives

1. **Keep pure algorithms in `math.cljs` / `store.cljs` / `behavior/*.cljs` and cover them in `src/test/shadow/grove/ui/*_test.cljs`** (runs in Node `:node-test` and Chromium `:test`), and cover DOM/ARIA/Grove/pointer/Top-Layer behaviors in `src/test/shadow/grove/ui/**/*_browser_test.cljs` (Chromium `:test` only, using `shadow.grove.ui.test-helpers`).
2. **Never shadow CLJS `set!`** in a local `let` binding (use `set-val!` or `write-val!`).
3. **Prefer `shadow.grove.ui.protocols` + `shadow.cljs.modern/defclass` over maps of closures** — zero per-instance atoms, static protocol dispatch, and Closure `:advanced` dead-code elimination.
4. **Zero `:role-warnings`**: verify `(empty? (:role-warnings my-prim/primitive))` in `shadow.grove.ui.roles-test/all-primitives-role-contracts-test`.
5. **Pointer capture / drag safety**: when parent and child slots can both initiate a drag (like Slider `:track` + `:thumb`), keep ONE shared `drag-state` field on the controller class, `stopPropagation` on `pointerdown`, listen to `pointermove`/`pointerup`/`pointercancel`/`blur` on `js/window` while active, and auto-end on mouse `pointermove` with `(zero? (.-buttons e))`.
6. **Always guard `store-set!` vs `change`**: internal/ephemeral state (`:mounted?`, `:titled?`, `:highlighted`, `:dragging?`, `:stop`) uses `store/store-set!`; user-facing controllable state (`:value`, `:open?`, `:checked?`, `:query`) goes through `change` (and `commit` on completion).
7. **Keep `shadow.grove.ui.*` strictly unstyled**: only structural/reset rules live in `shadow/grove/ui/base.css` inside `@layer ui-sdk`. Build styled kits in a thin component layer above the headless primitives.

---

## 4. Porting Guide & `@ui-sdk/core` Cross-Reference

> **Upstream sync checkpoint:** `123792385d262fed6243714fc47d47025ed40097` (2026-12-10, 9 commits past `@ui-sdk/core@0.1.0-beta.25`, `#2169`).
> To audit newer upstream changes in `packages/core`, run:
> ```bash
> git -C ~/oss/ui log 12379238..HEAD --oneline -- packages/core/src
> ```

### 4.1 Foundation Mapping

| `@ui-sdk/core` (`dist/foundation/...`) | `shadow.grove.ui` Equivalent | Notes |
| --- | --- | --- |
| `kernel/primitive.ts`, `store.ts`, `selects.ts`, `change.ts`, `dispatch.ts`, `settle.ts`, `derive.ts`, `dismiss.ts`, `part.ts`, `details.ts`, `attrs.ts` | `shadow.grove.ui.store` (`.cljs`) | Persistent maps/sets/vectors + `modern/defclass` `Store`/`Instance`; `change`/`commit`/`dispatch` pass immutable `env` first for `sg/run-tx`; `settle-draft`, `derive-state!`, `dismissal?`, custom `:selects` matchers. |
| `kernel/roles.ts`, `dev.ts` | `shadow.grove.ui.roles` (`.cljs`) | Full WAI-ARIA role/focus/press/keys/required-state/disallowed-attr checks. |
| `kernel/modality.ts`, `input-source.ts`, `elements.ts`, `order.ts`, `events.ts`, `inline-style.ts` | `shadow.grove.ui.dom` (`.cljs`) + `shadow/grove/ui/base.css` | Capture-phase input modality tracker + multi-channel WeakMap attribute patcher + static `@layer ui-sdk`. |
| `focus/roving.ts`, `motion/indicator.ts` | `shadow.grove.ui.behavior.roving` + `math` | `create-roving-focus` (with custom `:move`), `bind-indicator!`, `direction-between`. |
| `focus/{spatial,grid,recover,hold}.ts` | `shadow.grove.ui.behavior.focus` | `nearest-in-direction`, `spatial-move`, `create-grid-focus`, `by-cell`, `create-focus-recovery`, `keep-focus!`, `hold-focus!`, `press-keeps-focus`. |
| `popups/layers.ts`, `popups/inert.ts`, `popups/scroll-lock.ts`, `popups/position.ts`, `motion/presence.ts`, `disclosure/{panel,findable}.ts` | `shadow.grove.ui.behavior.layers` + `math` | Runtime-scoped overlay stack, `bind-layer!`, persistent Top Layer (`bind-persistent-layer!`), ref-counted `inert` & scroll lock, live `position!`, WAAPI `animate-in!`/`animate-out!`/`bind-panel!`, `bind-findable!`. |
| `popups/popup.ts`, `popups/presets.ts` | `shadow.grove.ui.behavior.popup` | Presets `:popover`, `:dialog`, `:alert-dialog`, `:drawer`, `:select`, `:tooltip` + reusable `popup-*-slot` builders. |
| `popups/preview.ts` | `shadow.grove.ui.behavior.preview` | `create-preview` delayed hover/focus preview with warm-group instant handoff. |
| `lists/listbox.ts`, `lists/typeahead.ts`, `selection/selection.ts` | `shadow.grove.ui.behavior.listbox` + `math` | Virtual/real focus, fuzzy/contains/starts-with filtering, diacritic-folded typeahead, single/multi/Shift-range selection. |
| `selection/{lasso,cell-range}.ts` | `shadow.grove.ui.behavior.selection` | `create-lasso`, `rects-touch?`, `create-cell-range`, `by-cell-range`, `cells->text`, `text->cells`. |
| `lists/tree.ts`, `selection/tree-checked.ts` | `shadow.grove.ui.behavior.tree` | `create-tree-collection`, `tree-data-nodes`, `tree-from-paths`, `visible-tree-rows`, `tree-checked-states`, `toggle-tree-checked`. |
| `lists/virtual.ts`, `lists/stick-to-bottom.ts`, `lists/scroll-picker.ts` | `shadow.grove.ui.behavior.{virtualizer,stick_to_bottom,scroll_picker}` | Variable-size virtualizer, chat/log auto-tailing, scroll-snap wheel picker. |
| `lists/async-options.ts` | `shadow.grove.ui.behavior.async_options` | `create-async-options` debounced, abort-safe async option search & pagination. |
| `text/{locale,fold,match,fuzzy,caret,edge,history,hints}.ts` | `shadow.grove.ui.behavior.text` | Locale folding, match highlight ranges/segments, fuzzy scoring/filter, caret rects, text edge detection, Up/Down input history, input hints. |
| `shortcuts/*` | `shadow.grove.ui.behavior.shortcuts` | Runtime-scoped `init!`, `use`, `entries`, `scope!` hook, `deftx` `set-scope!` fx, per-runtime platform formatting, `aria-keyshortcuts`, layer gating. |
| `history/undo.ts` | `shadow.grove.ui.behavior.undo` | `create-undo-stack` (`IUndoStack`, `IDeref`, `IWatchable`, `IRefDestroy`) with time-window coalescing, `seal!`, `map-entries!`. |
| `gesture/{velocity,snap,spring,rubber-band,sector}.ts` | `shadow.grove.ui.behavior.gesture` | Velocity tracker, inertial projection, snap target selection, analytical spring solver/CSS `linear()` easing, rubber-band, radial sectors. |
| `number/{step,repeat}.ts`, `direct-manipulation/{hold,repeat}.ts` | `shadow.grove.ui.behavior.repeat` + `math` | `bind-hold!` & `bind-repeat!` with pointer-leave pause, touch scroll safety & click suppression; `math/snap`, `math/on-grid`. |
| `direct-manipulation/area.ts` | `shadow.grove.ui.behavior.area` | `create-area` 2D direct-manipulation surface (pointer drag + 2D slider keyboard/ARIA). |
| `direct-manipulation/{move,resize,spans,swipe-actions,inline-edit}.ts` | `shadow.grove.ui.behavior.{move,resize,spans,swipe_actions,inline_edit}` | 2D move, 8-handle/split resize, timeline spans + stacking, swipe-to-reveal drawers, inline edit-in-place. |
| `drag-and-drop/{pointer,auto-scroll,preview,draft-move}.ts` | `shadow.grove.ui.behavior.{pointer,dnd}` | `bind-drag!`, `create-drag-session`, `swallow-next-click!`, `create-auto-scroll`, `bind-drag-preview!`, `create-draft-move`. |
| `drag-and-drop/{reorder,tree-reorder,transfer}.ts` | `shadow.grove.ui.behavior.{reorder,tree_reorder,transfer}` | 1D/grid reorder, tree reparenting reorder, cross-list/kanban transfer (pointer + keyboard + live announcements). |
| `canvas/{viewport,connect}.ts` | `shadow.grove.ui.behavior.{viewport,connect}` + `math` | `create-viewport` pan/zoom/pinch/wheel/keyboard + `create-connect` node-graph port wiring. |
| `storage/storage.ts`, `preferences/{preference,color-scheme,pointer-kind}.ts` | `shadow.grove.ui.behavior.preferences` | Local/session/cookie storage, typed preferences (`init!`, `watch`, `get-pref`, `deftx` `set-pref!`/`cycle-pref!` fx, `IRefDestroy`), pre-paint `preferences-script`, `create-color-scheme`, `create-pointer-kind`. |
| `mobile/{sheet-media,viewport,avoid-keyboard}.ts` | `shadow.grove.ui.behavior.mobile` | `matches-sheet?`, reactive `sheet?` / `create-sheet-media`, `bind-viewport!`, `bind-avoid-keyboard!`, `keyboard-inset`. |
| `platform/{announce,button}.ts`, `forms/form.ts` | `shadow.grove.ui.dom` | `init-announcer!`, `set-announcer!`, `announce!` (runtime-scoped + `deftx` fx), `prepare-announcements!`, `button-element*`, `watch-form-disabled!`. |
| `@ui-sdk/react` (`preview`/`view`/`handOver`/`keep`/`asChild`) & `@ui-sdk/web` (Custom Elements) | `shadow.grove.ui` (`.cljs`) | Replaced entirely by Shadow-Grove `IRefInit`/`IRefDidUpdate`/`IRefDestroy`/`IDeref`/`IWatchable` + `:ui/part`/`:ui/parts`/`:ui/bind`/`:ui/binds` custom attributes. |

### 4.1b Primitives Mapping

| `@ui-sdk/core` (`dist/components/...`) | `shadow.grove.ui.primitives.*` | Exports / Notes |
| --- | --- | --- |
| `autocomplete/autocomplete.ts` | `autocomplete` | `primitive` |
| `button/button.ts` | `button` | `primitive`, `wait-until!`, `set-pending!`, `pending?` |
| `checkbox/checkbox.ts`, `checkbox/checkbox-group.ts` | `checkbox` | `primitive`, `group-primitive` |
| `collapsible/collapsible.ts`, `accordion/accordion.ts` | `collapsible` | `primitive`, `accordion-primitive` |
| `combobox/combobox.ts` | `combobox` | `primitive` |
| `dialog/dialog.ts`, `dialog/alert-dialog.ts`, `drawer/drawer.ts` | `dialog` | `primitive`, `alert-primitive`, `drawer-primitive` |
| `field/field.ts`, `field/fieldset.ts` | `field` | `primitive`, `fieldset-primitive` |
| `listbox/listbox.ts` | `listbox` | `primitive` |
| `number-input/number-input.ts` | `number-input` | `primitive` |
| `popover/popover.ts`, `tooltip/tooltip.ts` | `popover` | `primitive`, `tooltip-primitive` |
| `radio/radio.ts` | `radio` | `primitive` |
| `segmented-control/segmented-control.ts` | `segmented-control` | `primitive` |
| `select/select.ts` | `select` | `primitive` |
| `slider/slider.ts` | `slider` | `primitive` |
| `switch/switch.ts` | `switch` | `primitive` |
| `tabs/tabs.ts` | `tabs` | `primitive` |
| `toast/toast.ts` | `toast` | `init!`, `items`, `get-manager`, `add!`, `dismiss!`, `clear!`, `pause-all!`, `resume-all!`, `viewport-primitive` |
| `toggle/toggle.ts`, `toggle/toggle-group.ts` | `toggle` | `primitive`, `group-primitive` |
| `toolbar/toolbar.ts` | `toolbar` | `primitive`, `focus!` |

### 4.2 TS-to-CLJS Translation Cheat-Sheet

When reading a primitive under `node_modules/@ui-sdk/core/dist/components/<name>/`:
- `definePrimitive({ name, state, sync, live, api, slots })` → `(store/define-primitive {:name :... :controlled #{...} :live #{...} :state ... :sync ... :api ... :slots {...}})`
- String keys (`value: string`, `defaultValue: string`) → arbitrary Clojure values (keywords like `:item/alpha`, vectors, sets); use `store/id-part` only when generating HTML `id` strings.
- `store.get()` / `store.set({ ... })` → `(store/store-get store)` / `(store/store-set! store {...})`.
- `change("value", next, { reason, event })` → `(change :value next {:reason :... :event event})`.
- `commit("value", val, { reason, event })` → `(commit :value val {:reason :... :event event})`.
- `selects: { value: (p) => [p.key] }` → `:selects {:value (fn [{:keys [key]}] [key])}`.
- `attr: { "data-open": open ? "" : undefined }` → `(store/open-attrs open?)` (nil/false removes attribute; `""`/true sets empty boolean attribute).
- `style: { "--x": "10px" }` → `:style {:--x "10px"}` inside `:attrs` or `:live`.
- `ctx.element("content")` / `ctx.elements("item")` → `(element :content)` / `(dom/elements-in-order ctx :item)`.
- `onDestroy(fn)` → `(on-destroy fn)`.

### 4.3 Candidate `@ui-sdk/core` Primitives for Future Porting

| Primitive | Composes Existing `shadow.grove.ui` Behaviors | Additional Foundation Needed | Typical Use Cases |
| --- | --- | --- | --- |
| **`menu` / `context-menu`** | `popup` (`:popover` / `:select` preset) + `listbox` (`focus: :real`) + `roving` + `preview` | Submenu hover-intent triangle (optional) | Table row action menus, right-click context menus, overflow tool menus |
| **`command` (⌘K palette)** | `dialog` + `listbox` + `text/fuzzy-filter` + `shortcuts` | None (all behaviors ported) | Command palettes, global quick-jump navigation, fuzzy action search |
| **`color-picker`** | `slider` (1D hue/alpha) + `behavior/area` (2D pad) + `math/clamp` | `foundation/color` HSV/RGB/OKLCH conversions | Theme editors, design canvases, brand/palette pickers |
| **`date-picker` / `calendar`** | `popup` + `focus/create-grid-focus` + `selection/create-cell-range` | Pure CLJS calendar grid math (`foundation/date`) | Scheduling inputs, booking forms, custom date-range filters for charts |
| **`tree`** | `behavior/tree` + `roving` + `listbox/create-selection` + `tree_reorder` | None (tree collection, visible rows, tri-state checking & tree reorder ported) | File explorers, nested navigation sidebars, JSON/schema inspectors |
| **`meter` / `progress`** | `store` + `math/value->percent` | None (~35 LOC) | Upload/task progress indicators, storage/quota gauges, health meters |

---

## 5. Verification

1. **Pure kernel tests in Node (`:node-test`)**:
   ```bash
   npx shadow-cljs compile node-test && node out/node-test/test.js
   # Or run a single UI test namespace:
   node out/node-test/test.js --test=shadow.grove.ui.store-test
   ```
2. **Browser unit & integration tests (`:test`, `:browser-test` target)**:
   - Headless Chromium CLI:
     ```bash
     npx shadow-cljs compile test && node scripts/browser-test.mjs out/browser-test
     ```
     (supports `--test=...`, `--filter=...`, `--json`, `--console`, `--timeout=ms`).
   - Interactive browser runner: run `npx shadow-cljs watch test` and open `http://localhost:3010` (auto-runs affected tests on hot-reload).
3. **Interactive examples & CDP scenario tests (`:examples`)**:
   - Start the examples dev server (`http://localhost:3020/`):
     ```bash
     npx shadow-cljs watch examples
     ```
     Browse `/ui-sdk/`, `/ui-controls/`, `/ui-disclosure/`, `/ui-overlays/`, and `/ui-select/`.
   - Run the automated CDP scenarios:
     ```bash
     node examples/test/run.mjs ui-sdk ui-controls ui-disclosure ui-overlays ui-select
     ```
4. **CSS index & example CSS rebuild**:
   - Evaluate `(build/css-release)` in `src/dev/build.clj`. This regenerates `src/ui-release/shadow-css-index.edn` (so downstream Shadow-CSS apps automatically pick up `shadow/grove/ui/base.css` via `:shadow.css/include`) and rebuilds the example stylesheets.
