# Shadow-Grove Components, Fragments & CSS

## `defc` Components & Slots

Components are defined with `(defc name [args] ...)` and invoked like regular functions `(my-comp arg1)`. A component body contains ordered slots that compile to dependency-tracked slot functions:

- `(ref name init-expr)` — initialized once on mount (supports `IRefInit`, `IRefDidUpdate`, `IRefDestroy`). Ideal for `shadow.grove.ui` primitive handles: `(ref ctrl (ui/use prim static-opts))`.
- `(bind binding expr)` — reactive named value (supports destructuring). Re-runs only when its upstream args/binds or claimed subscription invalidates.
- `(hook expr)` — side-effect-only slot (no return value consumed by downstream slots). When used with `(hook (ui/sync! ctrl {...}))`, skips store subscription.
- `(event ::ev-kw [env ev dom-or-ctrl] ...)` — component-scoped event handler. Can see args, binds, and refs dynamically; may appear before or after `render`.
- `(render (<< ...))` — produces the rendered fragment (exactly one `render` per `defc`).

```clojure
(defc ui-item [id]
  (bind {:keys [title done?]}
    (sg/kv-lookup :items id))

  (render
    (<< [:div (css :flex :items-center :gap-2)
         [:span title]
         [:button {:on-click (toggle-item! id)}
          (if done? "Undo" "Done")]])))
```

Mark stable non-changing arguments (such as a parent ref handle or static manager) with `^:stable` metadata (`(defc ui-row [^:stable grp id] ...)`) if needed to keep equality checks cheap.

## Fragments (`<<`), Lists, SVG & Portals

- `<<` compiles hiccup vectors at compile time for minimal DOM diffing.
- Because `<<` backs off on non-vector expressions (`when`, `if`, `let`, `cond`), wrap hiccup inside nested control flow with `(<< ...)`:
  ```clojure
  (<< [:div
       (when show?
         (<< [:p "Visible"]))])
  ```
- Invoke child components as normal function calls inside `<<`, never as hiccup vectors: `(ui-item id)`, NOT `[ui-item id]`.
- For keyed collections, use `(sg/each coll :id [item] (<< ...))` or `(sg/each coll :id [item idx] (<< ...))` or `(sg/simple-seq ids ui-item)` instead of `(for ...)` so DOM nodes preserve identity and avoid unnecessary re-renders.
- Inline SVG works in `<<` or explicitly via `(sg/svg [:svg {:viewBox "0 0 24 24"} ...])`.
- Portaling into another DOM container (rarely needed when using Top-Layer `shadow.grove.ui` primitives, which handle stacking and ancestor-chain `inert` natively) is available via `(sg/portal fragment)` or `(shadow.grove.ui.portal/portal target-el fragment)`.

## Events

- DOM events can dispatch a `deftx` map (`{:on-click (save! id)}`), a component keyword (`{:on-click ::reset!}`), a map (`{:on-click {:e ::remove! :id id}}`), or a vector (`{:on-click [::select! id]}`).
- Inside `(event ::foo [env ev e] ...)`, call `(sg/run-tx env (my-tx! ...))` (passing an optional 3rd arg `ctrl` when forwarding a `shadow.grove.ui` handle for synchronous `ui/cancel!`).

## Styling with `shadow-css`

- Define reusable class constants with `(def $card (css :rounded-lg :border :p-4 {:background "#fff"}))` or inline `(css ...)` directly inside hiccup (`[:div (css :flex :gap-2) ...]`).
- Combine multiple class defs with `{:class [$btn (when active? $btn-active)]}`.
- Include custom static CSS files (keyframes, root tokens, resets) via namespace metadata `{:shadow.css/include ["my/app.css"]}`.
- Style interactive and primitive states via attribute selectors and pseudo-classes:
  ```clojure
  (def $switch
    (css :relative :inline-flex :items-center :rounded-full :cursor-pointer
      {:width "2.5rem" :height "1.4rem" :background "#d1d5db"
       :transition "background-color 140ms ease"}
      ["&[data-checked]" {:background "#2563eb"}]
      ["&[data-disabled]" {:opacity "0.5" :cursor "not-allowed"}]
      ["&:focus-visible" {:outline "2px solid #2563eb" :outline-offset "2px"}]))
  ```
- Remember that `shadow-css` statically indexes `css` forms at build time (`build/css-release`), so keep CSS tokens/maps static inside `(css ...)`.
- `shadow/grove/ui/base.css` (`@layer ui-sdk` reset for `[data-slot][hidden]` and `[data-slot][popover]`) is automatically included by `shadow-css` via the library jar's `shadow-css-index.edn` whenever `shadow.grove.ui` is required (never manually link or copy it).
