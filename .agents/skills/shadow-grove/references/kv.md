# Shadow-Grove KV Store & Transactions

## Tables & Initialization

Register KV tables on the runtime during app `init`:

```clojure
(defonce app (sg/get-runtime :app))

(defn init []
  ;; Singleton table (no :primary-key)
  (sg/add-kv-table app :ui {}
    {:active-tab :general
     :enabled? true})

  ;; Entity table (indexed by :primary-key)
  (sg/add-kv-table app :items
    {:primary-key :id}
    {})

  ;; Populate initial data (kv/merge-seq normalizes entities and stores id vec at target path)
  (sg/kv-init app
    (fn [db]
      (-> db
          (kv/merge-seq :items
            [{:id :a :label "Alpha"}
             {:id :b :label "Beta"}]
            [:ui :item-ids]))))

  (sg/render app js/document.body (ui-root)))
```

## Reading Data

- `(sg/kv-lookup :ui :active-tab)` — subscribes the `bind` slot to that exact key path.
- `(sg/kv-lookup :items id)` — subscribes to the entity map for `id`.
- `(sg/kv-lookup :items id :label)` — equivalent to `(get-in (sg/kv-lookup :items id) [:label])`.
- `(sg/kv-lookups :items ids)` — subscribes to a map of `{id -> entity}` for a sequence of IDs.
- For derived queries across multiple tables/keys, use `(sg/query ?my-query arg)` where `(defn ?my-query [env arg] (get-in env [:items arg]))`.

## Transactions (`deftx`) & Side Effects (`fx`)

`deftx` defines a pure transaction event constructor + handler (use `deftx` for global/KV state transitions; use component `(event ...)` for local UI/primitive coordination that may call `(sg/run-tx env ...)` or `(ui/cancel! ctrl)`):

```clojure
(deftx rename-item! [id new-label]
  [tx-env ev e]
  (assoc-in tx-env [:items id :label] new-label))
```

- Calling `(rename-item! :a "Renamed")` returns a plain event map `{:e ::rename-item! :id :a :new-label "Renamed"}`.
- Dispatch from hiccup (`{:on-click (rename-item! id "X")}`), from `(event ...)` via `(sg/run-tx env (rename-item! id val))`, or externally via `(sg/run-tx! app (rename-item! id val))`.
- Queue asynchronous side effects after committing state via `sg/queue-fx` and register handlers during `init` via `sg/reg-fx`:

```clojure
(deftx save-settings! []
  [tx-env _ _]
  (-> tx-env
      (assoc-in [:ui :saving?] true)
      (sg/queue-fx :persist-settings {:settings (:ui tx-env)})))

(sg/reg-fx app :persist-settings
  (fn [fx-env {:keys [settings]}]
    ;; perform async work, then call (sg/run-tx fx-env (save-done!))
    ))
```
