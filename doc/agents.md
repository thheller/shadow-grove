# Using Coding Agents with `shadow-grove`

`shadow-grove` ships with a distributable **Agent Skill** ([`.agents/skills/shadow-grove/`](../.agents/skills/shadow-grove/SKILL.md)) and copy-pasteable **`AGENTS.md` templates** below so coding agents consistently use `shadow.grove.ui` headless primitives and behaviors instead of hand-rolling state machines, ARIA attributes, keyboard navigation, overlays, or drag-and-drop interactions.

## Recommended Setup: Lean `AGENTS.md` + `shadow-grove` Skill

Based on side-by-side evaluations of `shadow-stack-mvp` apps, pairing a **short `AGENTS.md`** with the **progressive-disclosure `shadow-grove` skill** yields the best balance of 100% SDK coverage, jar-readiness (agents only need to inspect `.cljs` source on disk or in the Maven jar), and minimal context overhead.

### 1. Install the `shadow-grove` Skill

Copy `.agents/skills/shadow-grove/` from this repository into either your project (`.agents/skills/shadow-grove/`) or your global user skills directory (`~/.agents/skills/shadow-grove/`):

```bash
# Project-local (checked into VCS for your team)
mkdir -p .agents/skills
cp -r /path/to/shadow-grove/.agents/skills/shadow-grove .agents/skills/

# Or machine-global
mkdir -p ~/.agents/skills
cp -r /path/to/shadow-grove/.agents/skills/shadow-grove ~/.agents/skills/
```

### 2. Paste into your project's `AGENTS.md` (Lean Version — with Skill)

```markdown
## Shadow-Grove Frontend Conventions

- This frontend uses **shadow-cljs**, **shadow-grove** (`defc`, KV tables, `deftx`, `<<`), and **shadow-css** (`css`).
- **UI Primitives & Behaviors (`shadow.grove.ui`)**: Always load the `shadow-grove` skill and use the built-in `shadow.grove.ui.primitives.*` primitives and `shadow.grove.ui.behavior.*` behaviors instead of hand-rolling WAI-ARIA attributes, keyboard navigation, roving focus, Top-Layer overlays, positioning, drag/reorder, inline editing, or exit animations.
- Inspect exact slot names, options, and default event keywords directly from the `shadow-grove` dependency source (`deps.edn` `:local/root` or jar via `clojure -Spath` + `unzip -p <jar> shadow/grove/ui/...`).
- After UI changes, verify the build compiles with 0 warnings and spot-check keyboard navigation, focus restoration, overlays, and browser console errors.
```

---

## Standalone `AGENTS.md` Template (No Skill Installed)

If your agent harness only loads `AGENTS.md` (without Agent Skills support), paste the self-contained block below into your project's `AGENTS.md`:

```markdown
## Shadow-Grove & `shadow.grove.ui` Reference

This frontend uses **shadow-cljs**, **shadow-grove**, and **shadow-css**.

### Build & Verification
- Full CSS + JS release build: `clojure -M:dev:release` (adjust to your project's build command).
- Verify 0 compiler/CSS warnings and check interactive keyboard, focus, and overlay behavior in a browser after UI changes.

### Shadow-Grove Essentials
- Components use `(defc ui-name [args] ...)` with ordered slots (`ref`, `bind`, `hook`, `event`, `render`). `<<` compiles hiccup fragments; wrap nested conditionals (`when`, `if`, `let`) in `(<< ...)`. Invoke child components as function calls `(ui-child id)`, never `[ui-child id]`.
- Store application state in KV tables (`sg/add-kv-table`, `sg/kv-init`, `kv/merge-seq`), read with `(sg/kv-lookup :table k ...)` / `(sg/kv-lookups :table ids)` / `(sg/query ...)`, update via pure `(deftx name! [...] [tx-env ev e] ...)`, and queue async side effects with `(sg/queue-fx tx-env :fx-key data)`.
- Render keyed lists with `(sg/each coll :key-fn [item] (<< ...))` or `(sg/simple-seq ids ui-item)`.
- Style with `(css :flex :gap-2 {:background "#fff"} ["&[data-open]" {:opacity "1"}])`. `shadow/grove/ui/base.css` (`@layer ui-sdk`) is automatically included by `shadow-css` when `shadow.grove.ui` is required.

### Headless UI Primitives & Behaviors (`shadow.grove.ui`)

**Always use `shadow.grove.ui` primitives and behaviors before writing custom interactive logic** — do not hand-roll WAI-ARIA roles/attributes, keyboard navigation, roving tabindex, focus trapping/restoration, Top-Layer overlays/positioning, hold-to-repeat steppers, drag/reorder, inline editing, or exit animations when `shadow.grove.ui` provides them.

Core adapter pattern:

```clojure
(defc ui-example []
  ;; 1. Static lifecycle ref (IRefInit / IRefDidUpdate / IRefDestroy)
  (ref sw (ui/use switch/primitive))
  (ref pop (ui/use popover/primitive))

  ;; 2. Sync dynamic options and/or watch state (skips high-frequency :live keys)
  ;;    (hook (ui/sync! ctrl {:value v}))    ; push-only
  ;;    (bind st (ui/sync! ctrl))            ; watch-only
  ;;    (bind st (ui/sync! ctrl {:value v})) ; push + watch atomically
  (bind enabled? (sg/kv-lookup :db :enabled?))
  (hook (ui/sync! sw {:checked? enabled?}))

  ;; 3. Handle non-bubbling pure-EDN primitive events (3rd arg is PrimitiveHandle `ctrl`)
  (event ::switch/checked-change [env {:keys [value]} _ctrl]
    (sg/run-tx env (set-enabled! value)))

  (render
    (<< [:div
         ;; Single part: :ui/part [ctrl :slot] or [ctrl :slot props]
         [:button {:ui/part [sw :root]} [:span {:ui/part [sw :thumb]}]]
         ;; Compose multiple primitives onto one native element via :ui/parts
         ;; e.g. :ui/parts [[tb :button {:id :help}] [tip :trigger] [pop :trigger]]
         [:button {:ui/part [pop :trigger]} "Details"]
         ;; Exit-animation-aware conditional mounting
         (ui/when-present [pop :content]
           (<< [:div {:ui/part [pop :content {:side :bottom}]} "Popover body"]))])))
```

Key rules:
- Never put a raw DOM `:id` attribute on an element with `:ui/part` / `:ui/parts`; pass `{:id "prefix"}` to `ui/use` or `{:dom-id "exact"}` in `:ui/part` props instead.
- Do not duplicate dynamic ARIA/hidden attrs managed by a primitive (`:aria-expanded`, `:aria-selected`, `:aria-checked`, `:hidden`, `:tabindex`). Style states in `shadow-css` via `&[data-open]`, `&[data-checked]`, `&[data-indeterminate]`, `&[data-selected]`, `&[data-highlighted]`, `&[data-disabled]`, `&[data-pending]`, `&[data-starting-style]`, `&[data-ending-style]`, and CSS vars (`--slider-percent`, `--indicator-left`, `--indicator-width`, `--panel-height`, `--anchor-width`, `--available-height`, `--transform-origin`, `--arrow-offset`).
- Imperative controls work on handles: `ui/open!`, `ui/close!`, `ui/toggle!`, `ui/set-checked!`, `ui/set-value!`, `ui/commit!`, `ui/cancel!`, `ui/canceled?`.

Available primitives (`shadow.grove.ui.primitives.*`):
- `button` (`primitive`, `wait-until!`, `set-pending!`), `toolbar` (`primitive`, `focus!`), `switch` (`primitive`), `checkbox` (`primitive`, `group-primitive`), `toggle` (`primitive`, `group-primitive`), `radio` (`primitive`), `segmented-control` (`primitive`), `tabs` (`primitive`), `collapsible` (`primitive`, `accordion-primitive`), `slider` (`primitive`), `number-input` (`primitive`), `dialog` (`primitive`, `alert-primitive`, `drawer-primitive`), `popover` (`primitive`, `tooltip-primitive`), `select` (`primitive`), `listbox` (`primitive`), `combobox` (`primitive`), `autocomplete` (`primitive`), `field` (`primitive`, `fieldset-primitive`), `toast` (`create-toast-manager`, `add!`, `dismiss!`, `viewport-primitive`).

Available composable behaviors (`shadow.grove.ui.behavior.*`) — compose with `shadow.grove.ui.store/define-primitive` (use `store/by-value` in `:selects` for composite vector/map keys) when no pre-built primitive exists:
- `roving`, `focus`, `pointer`, `gesture`, `area`, `viewport`, `layers`, `popup`, `preview`, `listbox`, `selection`, `tree`, `repeat`, `undo`, `text`, `shortcuts`, `dnd`, `reorder`, `tree_reorder`, `transfer`, `move`, `resize`, `spans`, `swipe_actions`, `connect`, `virtualizer`, `stick_to_bottom`, `scroll_picker`, `inline_edit`, `async_options`, `preferences`, `mobile`.

Inspecting exact APIs:
- Read `shadow/grove/ui/primitives/<name>.cljs` or `shadow/grove/ui/behavior/<name>.cljs` directly from the `shadow-grove` dependency (via `:local/root` on disk, or `clojure -Spath | tr ':' '\n' | grep shadow-grove` + `unzip -p <jar> ...`) whenever you need exact slot names, option keys, or default event keywords.
```
