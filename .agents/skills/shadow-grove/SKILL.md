---
name: shadow-grove
description: Build browser frontends in ClojureScript using shadow-grove (defc components, KV store, deftx transactions, fragments), shadow-css, and the shadow.grove.ui headless accessible UI primitives and composable behaviors.
---

# shadow-grove

**shadow-grove** is a ClojureScript UI library combining compiled fragments (`<<`), slot-based incremental components (`defc`), a normalized Key-Value store (`shadow.grove.kv`) with pure transactions (`deftx`), `shadow-css` styling, and headless accessible UI primitives & behaviors (`shadow.grove.ui`).

## Core Workflow

1. **Use `shadow.grove.ui` primitives and behaviors first.** Before implementing any interactive UI pattern (buttons with pending state, toolbars, switches, tri-state checkboxes, toggle groups, radios, segmented controls, tabs, accordions/collapsibles, sliders, spinbuttons, dialogs/alert-dialogs/drawers, popovers/tooltips, selects/listboxes/comboboxes/autocompletes, form fields/fieldsets, toasts, roving focus, drag-and-drop reordering, kanban transfers, inline editing, keyboard shortcuts, undo stacks, trees, virtual lists, etc.), consult `references/ui.md` and use the built-in `shadow.grove.ui.primitives.*` primitive or compose `shadow.grove.ui.behavior.*` behaviors via `shadow.grove.ui.store/define-primitive`.
2. **Inspect exact API headers in one batch command before writing code.** Every `shadow.grove.ui.{primitives,behavior}.*` namespace documents its exports, options, slots/part-props, events, and a minimal example in its top `ns` docstring. Never guess slot names, option keys, or event keywords — extract all needed headers in a single shell command from `clojure -Spath`:
   ```bash
   SRC=$(clojure -Spath | tr ':' '\n' | grep -E 'shadow-grove[^/]*\.jar$|shadow-grove/src/main$' | head -n1)
   for f in primitives/tabs primitives/dialog behavior/reorder; do
     echo "=== $f ==="
     if [ -f "$SRC" ]; then
       unzip -p "$SRC" "shadow/grove/ui/${f}.cljs"
     else
       cat "$SRC/shadow/grove/ui/${f}.cljs"
     fi | awk 'NR==1{print;next} /^  (\(:require|\(:refer-clojure|\{:shadow)|^\(def/{exit} {print}'
   done
   ```
   Only read the full `.cljs` source when you need implementation details beyond the `ns` docstring.
3. **Separate behavior, domain state, and presentation.** Primitives own state machines, WAI-ARIA roles/attributes, keyboard navigation, focus management, Top-Layer stacking, collision positioning, and exit-animation lifecycles. Components own hiccup (`<<`), `shadow-css` styling (`data-*` selectors and CSS custom properties), and KV-backed domain state (`deftx` + `sg/queue-fx`).
4. **Build and verify.** Run the project's CSS + JS build (e.g. `clojure -M:dev:release`) to verify zero warnings and clean Closure `:advanced` compilation.

## Primary Namespace Convention

```clojure
(ns my.app
  (:require
    [shadow.grove :as sg :refer (defc deftx css <<)]
    [shadow.grove.ui :as ui]))
```

## Bundled References

Read the reference files alongside this skill as needed:
- `references/components.md` — `defc` slots (`ref`, `bind`, `hook`, `event`, `render`), `<<` fragments, `sg/each`, `sg/svg`, `sg/portal`, and `shadow-css` patterns.
- `references/kv.md` — KV tables (`add-kv-table`, `kv-init`, `kv-lookup`, `kv-lookups`, `kv/merge-seq`, `sg/query`), `deftx`, `sg/run-tx`, and side effects (`sg/queue-fx`, `sg/reg-fx`).
- `references/ui.md` — Complete `shadow.grove.ui` adapter API, primitive catalog with part-key props and default events, composable behaviors catalog, custom primitives with `store/define-primitive` + `store/by-value`, and common gotchas.
