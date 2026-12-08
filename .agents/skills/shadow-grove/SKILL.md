---
name: shadow-grove
description: Build browser frontends in ClojureScript using shadow-grove (defc components, KV store, deftx transactions, fragments), shadow-css, and the shadow.grove.ui headless accessible UI primitives and composable behaviors SDK.
---

# shadow-grove

**shadow-grove** is a ClojureScript UI library combining compiled fragments (`<<`), slot-based incremental components (`defc`), a normalized Key-Value store (`shadow.grove.kv`) with pure transactions (`deftx`), `shadow-css` styling, and a headless accessible UI SDK (`shadow.grove.ui`).

## Core Workflow

1. **Use `shadow.grove.ui` primitives and behaviors first.** Before implementing any interactive UI pattern (buttons with pending state, toolbars, switches, tri-state checkboxes, toggle groups, radios, segmented controls, tabs, accordions/collapsibles, sliders, spinbuttons, dialogs/alert-dialogs/drawers, popovers/tooltips, selects/listboxes/comboboxes/autocompletes, form fields/fieldsets, toasts, roving focus, drag-and-drop reordering, kanban transfers, inline editing, keyboard shortcuts, undo stacks, trees, virtual lists, etc.), consult `references/ui-sdk.md` and use the built-in `shadow.grove.ui.primitives.*` primitive or compose `shadow.grove.ui.behavior.*` behaviors via `shadow.grove.ui.store/define-primitive`.
2. **Verify exact slots, options, and event keywords from library source.** Never guess slot or option keys — locate `shadow-grove` via `deps.edn` or `clojure -Spath` and inspect the `.cljs` source directly:
   - Local checkout (`:local/root`): read `<root>/src/main/shadow/grove/ui/primitives/<name>.cljs` or `behavior/<name>.cljs`.
   - Maven jar (`:mvn/version`): find the jar with `clojure -Spath | tr ':' '\n' | grep shadow-grove` and inspect with `unzip -p <jar> shadow/grove/ui/primitives/<name>.cljs`.
3. **Separate behavior, domain state, and presentation.** Primitives own state machines, WAI-ARIA roles/attributes, keyboard navigation, focus management, Top-Layer stacking, collision positioning, and exit-animation lifecycles. Components own hiccup (`<<`), `shadow-css` styling (`data-*` selectors and CSS custom properties), and KV-backed domain state (`deftx` + `sg/queue-fx`).
4. **Build and verify interactively.** Run the project's CSS + JS build (e.g. `clojure -M:dev:release`) to verify zero warnings and clean Closure `:advanced` compilation. When modifying interactive UI, verify keyboard navigation, focus management, overlays, and console cleanliness in a real browser rather than assuming defaults worked.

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
- `references/ui-sdk.md` — Complete `shadow.grove.ui` adapter API, full catalog of all 19 primitive namespaces and 32 composable behavior namespaces, authoring custom primitives with `store/define-primitive` + `store/by-value`, and common gotchas.
