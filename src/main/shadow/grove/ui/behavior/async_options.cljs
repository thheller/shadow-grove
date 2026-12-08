(ns shadow.grove.ui.behavior.async-options
  "Debounced, AbortController-canceling, IME-aware, paginated async option loader
   for remote comboboxes, autocompletes, and search pickers.

   Factory & API (`AsyncOptions`):
   - `(create-async-options load-fn opts?)`:
       load-fn     - (fn [query {:keys [signal page]}] promise-or-items) resolving to
                     a seq/vec of items or `{:items [...] :has-more? bool}`
       :debounce   - ms pause before loading (default 200)
       :query      - initial query string (default \"\")
       :immediate? - load page 0 on creation (default false)
       :min-length - minimum trimmed query length before loading (default 0)
   - `async-state` [ao] -> `{:query :items :status :error :has-more?}`,
     `async-subscribe` [ao listener], `async-set-query!` ([ao q] / [ao q {:keys [composing?]}]),
     `async-reload!` [ao], `async-load-more!` [ao], `async-cancel!` [ao].

   - `AsyncOptions` implements `IDeref`, `IWatchable` (`sg/watch`), and `IRefDestroy` (cancels pending
     fetches when owned via `defc` `(ref ao (async/create-async-options ...))`).

   Usage:
     (store/define-primitive
       {:name :async-picker :state (fn [_] {:items [] :status :idle})
        :api (fn [ctx]
               (let [ao (async/create-async-options (:load ((:options ctx))) {:debounce 250})
                     unsub (async/async-subscribe ao #(store/store-set! (:store ctx) (async/async-state ao)))]
                 ((:on-destroy ctx) (fn [] (unsub) (async/async-cancel! ao)))
                 ao))
        :slots {:input {:on {:input (fn [e {:keys [api]}]
                                      (async/async-set-query! api (.. e -target -value)
                                        {:composing? (.. e -isComposing)}))}}}})"
  (:require
    [clojure.string :as str]
    [shadow.cljs.modern :as modern]
    [shadow.grove.protocols :as gp]))

(modern/defclass AsyncOptions
  (field load-fn)
  (field ^number debounce-ms 200)
  (field ^number min-length 0)
  (field state)
  (field listeners)
  (field watches {})
  (field timer nil)
  (field controller nil)
  (field ^number page 0)

  (constructor [this load opts]
    (let [o (or opts {})
          deb (if (number? (:debounce o)) (:debounce o) 200)
          q (str (or (:query o) ""))
          imm? (boolean (:immediate? o))
          ml (if (number? (:min-length o)) (:min-length o) 0)]
      (set! load-fn load)
      (set! debounce-ms deb)
      (set! min-length ml)
      (set! state {:query q
                   :items []
                   :status :idle
                   :error nil
                   :has-more? false})
      (set! listeners (js/Set.))
      (set! watches {})
      (set! timer nil)
      (set! controller nil)
      (set! page 0)
      (when imm?
        (.run-page! this 0))))

  cljs.core/IDeref
  (-deref [_] state)

  cljs.core/IWatchable
  (-notify-watches [this _oldval _newval]
    this)
  (-add-watch [this k f]
    (when-let [old-unsub (get watches k)]
      (old-unsub))
    (let [prev-ref (volatile! state)
          unsub (.subscribe this
                  (fn []
                    (let [prev @prev-ref
                          nxt state]
                      (when (not= prev nxt)
                        (vreset! prev-ref nxt)
                        (f k this prev nxt)))))]
      (set! watches (assoc watches k unsub)))
    this)
  (-remove-watch [this k]
    (when-let [unsub (get watches k)]
      (unsub)
      (set! watches (dissoc watches k)))
    this)

  gp/IRefDestroy
  (-ref-destroy! [this]
    (.cancel! this)
    (doseq [[_ unsub] watches]
      (unsub))
    (set! watches {})
    (.clear listeners))

  Object
  (set-state! [_ patch]
    (set! state (merge state patch))
    (doseq [l (js/Array.from listeners)]
      (l)))

  (abort-pending! [_]
    (when (some? timer)
      (js/clearTimeout timer)
      (set! timer nil))
    (when controller
      (.abort ^js controller)
      (set! controller nil)))

  (too-short? [_ text]
    (< (count (str/trim (str (or text "")))) min-length))

  (clear-to! [this text]
    (.abort-pending! this)
    (.set-state! this {:query text
                       :items []
                       :status :idle
                       :error nil
                       :has-more? false}))

  (run-page! [this next-page]
    (if (.too-short? this (:query state))
      (.clear-to! this (:query state))
      (do
        (when controller (.abort ^js controller))
        (let [^js ac (js/AbortController.)
              sig (.-signal ac)]
          (set! controller ac)
          (set! page (dec next-page))
          (.set-state! this {:status :loading :error nil})
          (-> (js/Promise.resolve (load-fn (:query state) {:signal sig :page next-page}))
              (.then
                (fn [res]
                  (when-not (.-aborted sig)
                    (set! controller nil)
                    (set! page next-page)
                    (let [raw-items (cond
                                      (map? res) (or (:items res) [])
                                      (sequential? res) res
                                      (array? res) (vec res)
                                      :else [])
                          items-vec (vec raw-items)
                          has-more? (boolean (and (map? res) (:has-more? res)))]
                      (.set-state! this
                        {:items (if (zero? next-page)
                                  items-vec
                                  (into (:items state) items-vec))
                         :status :idle
                         :has-more? has-more?}))))
                (fn [err]
                  (when-not (.-aborted sig)
                    (set! controller nil)
                    (.set-state! this {:status :error :error err})))))))))

  (get-state [_] state)

  (subscribe [_ listener]
    (.add listeners listener)
    (fn [] (.delete listeners listener)))

  (set-query! [this next-q {:keys [composing?]}]
    (when-not composing?
      (let [q (str (or next-q ""))]
        (cond
          (and (= q (:query state))
               (or (= :loading (:status state)) (some? timer)))
          nil

          (.too-short? this q)
          (.clear-to! this q)

          :else
          (do
            (.abort-pending! this)
            (.set-state! this {:query q :status :loading :error nil})
            (set! timer
              (js/setTimeout
                (fn []
                  (set! timer nil)
                  (.run-page! this 0))
                debounce-ms)))))))

  (reload! [this]
    (.abort-pending! this)
    (.run-page! this 0))

  (load-more! [this]
    (when (and (not= :loading (:status state)) (:has-more? state))
      (.run-page! this (inc page))))

  (cancel! [this]
    (.abort-pending! this)
    (when (= :loading (:status state))
      (.set-state! this {:status :idle}))))

(defn create-async-options
  "Creates an `AsyncOptions` loader calling `(load-fn query {:signal abort-signal :page n})`
   which returns a Promise resolving to a seq/vector of items or `{:items [...] :has-more? bool}`.
   Options:
     :debounce   - ms typing pause before loading (default 200)
     :query      - initial query string (default \"\")
     :immediate? - load page 0 immediately on creation (default false)
     :min-length - minimum trimmed query length before loading (default 0)"
  ([load-fn] (create-async-options load-fn nil))
  ([load-fn opts] (AsyncOptions. load-fn opts)))

(defn async-state [^AsyncOptions ao] (.get-state ao))
(defn async-subscribe [^AsyncOptions ao listener] (.subscribe ao listener))
(defn async-set-query!
  ([^AsyncOptions ao q] (.set-query! ao q nil))
  ([^AsyncOptions ao q details] (.set-query! ao q details)))
(defn async-reload! [^AsyncOptions ao] (.reload! ao))
(defn async-load-more! [^AsyncOptions ao] (.load-more! ao))
(defn async-cancel! [^AsyncOptions ao] (.cancel! ao))
