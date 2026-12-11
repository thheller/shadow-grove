(ns shadow.grove.ui.store
  "CLJS behavioral primitive kernel and reactive store.

   Defining Custom Primitives (`define-primitive`):
   - Spec keys: `:name`, `:state` `(fn [opts] map)`, `:sync` `(fn [state opts] patch)`,
     `:live` (set of high-frequency keys skipped by component watches), `:controlled` (set),
     `:api` `(fn [ctx] controller)`, `:slots` `{slot-kw slot-spec}`, `:event-ns`, `:dev-warn`.
   - `ctx` passed to `:api`: `:id`, `:name`, `:name-str`, `:event-ns`, `:env`, `:store`,
     `:options`, `:on-options`, `:on-destroy`, `:parts`, `:element`, `:props`,
     `:destroying?`, `:emit-event`, `:swap-cancel!`, `:warn`, `:change`, `:commit`, `:dispatch`.
   - Slot spec keys: `:role` (or fn + `:roles`), `:focus`, `:keys`, `:state`, `:attrs`,
     `:live`, `:selects`, `:bind`, `:on`, `:press`, `:present`.
   - Part keys: `pctx` includes `:key` computed by `default-part-key`, which reads
     `:id`, `:value`, or `:index` from `:ui/part` props (NOT `:key`).

   Store, Slots & Helpers:
   - `store-get` / `store-set!` / `store-touch!` / `store-subscribe`, `compose-slot`,
     and `store/by-value` for composite keys in `:selects` (e.g. `{:stop (store/by-value ...)}`).
   - Attribute helpers: `open-attrs`, `checked-attrs`, `disabled-attrs`,
     `yield-to-author`, `alias-references`."
  (:require
    [clojure.string :as str]
    [shadow.cljs.modern :as modern]
    [shadow.grove.ui.protocols :as p]
    [shadow.grove.ui.roles :as roles]))

;; ============================================================================
;; 1. Shared Attribute & ID Helpers
;; ============================================================================

(defonce id-counter (volatile! 0))

(defn next-uid [prefix]
  (str (or prefix "ui") "-" (vswap! id-counter inc)))

(defn id-part
  "Encodes any Clojure value (keyword, string, number, vector) into a safe HTML ID token."
  [v]
  (let [raw (cond
              (keyword? v) (if-let [ns-part (namespace v)]
                             (str ns-part "__" (name v))
                             (name v))
              (nil? v) ""
              :else (str v))]
    (-> raw
        (str/replace "%" "%25")
        (str/replace #"\s+" "%20")
        (str/replace #"[^A-Za-z0-9_\-\.%]" "_"))))

(defn open-attrs
  "Standard open/closed data attributes for CSS styling."
  [open?]
  {:data-open (when open? "")
   :data-closed (when-not open? "")})

(defn checked-attrs
  "Standard checked/unchecked/indeterminate data attributes."
  [checked]
  (cond
    (= :indeterminate checked) {:data-indeterminate ""}
    checked {:data-checked ""}
    :else {:data-unchecked ""}))

(defn disabled-attrs
  "Standard disabled data + aria attributes."
  [disabled?]
  {:data-disabled (when disabled? "")
   :aria-disabled (when disabled? "true")})

(def author-owned-attrs
  "Attributes where author-supplied values on the DOM element take precedence over primitive defaults."
  #{:aria-label
    :aria-labelledby
    :aria-description
    :aria-roledescription
    :aria-valuetext
    :title
    :autocomplete
    :autocapitalize
    :autocorrect
    :spellcheck
    :inputmode
    :enterkeyhint})

(def idref-attrs
  "HTML & ARIA attributes containing space-separated element ID references."
  #{:aria-activedescendant
    :aria-controls
    :aria-describedby
    :aria-details
    :aria-errormessage
    :aria-flowto
    :aria-labelledby
    :aria-owns
    :for
    :headers})

(defn yield-to-author
  "Drops primitive-generated author-owned attributes when `(author-has? attr-kw)` is true.
   Also drops primitive-generated `:aria-labelledby` when the author supplied a non-blank
   `:aria-label` (since ARIA gives `aria-labelledby` higher precedence over `aria-label`)."
  ([attrs-map author-has?]
   (yield-to-author attrs-map author-has? nil))
  ([attrs-map author-has? author-val-fn]
   (let [author-names? (and (author-has? :aria-label)
                            (or (nil? author-val-fn)
                                (let [v (author-val-fn :aria-label)]
                                  (or (not (string? v)) (not (str/blank? v))))))]
     (reduce-kv
       (fn [acc k v]
         (cond
           (and (some? v) (contains? author-owned-attrs k) (author-has? k))
           (dissoc acc k)

           (and (= k :aria-labelledby) (some? v) author-names?)
           (dissoc acc k)

           :else
           acc))
       attrs-map
       attrs-map))))

(defn alias-references
  "Rewrites space-separated ID tokens across all IDREF attributes using `aliases` ({made-id -> dom-id})."
  [attrs-map aliases]
  (if (empty? aliases)
    attrs-map
    (reduce-kv
      (fn [acc k v]
        (if (and (contains? idref-attrs k) (string? v) (not (str/blank? v)))
          (let [tokens (str/split v #"\s+")
                rewritten (mapv #(get aliases % %) tokens)]
            (if (= tokens rewritten)
              acc
              (assoc acc k (str/join " " rewritten))))
          acc))
      attrs-map
      attrs-map)))

;; ============================================================================
;; 2. Reactive Store with Live Keys & O(1) Selects Fanout
;; ============================================================================

(defprotocol IStore
  (-store-get [this])
  (-store-set! [this patch delivered?])
  (-store-touch! [this])
  (-store-subscribe [this listener select-spec])
  (-store-renders [this])
  (-store-writes [this]))

(defn moved-values
  "Computes the set of affected discrete values when a state key transitions from `prev` to `next`.
   Supports scalars, maps (changed keys), sets (symmetric difference), and vectors/seqs."
  [prev next-v]
  (cond
    (= prev next-v) #{}

    (and (map? prev) (map? next-v))
    (let [all-ks (into (set (keys prev)) (keys next-v))]
      (into #{} (filter #(not= (get prev %) (get next-v %))) all-ks))

    (and (set? prev) (set? next-v))
    (into (into #{} (remove next-v) prev)
          (remove prev)
          next-v)

    (and (sequential? prev) (sequential? next-v))
    (let [ps (set prev)
          ns (set next-v)]
      (into (into #{} (remove ns) ps)
            (remove ps)
            ns))

    :else
    #{prev next-v}))

(defn by-value
  "`:selects` matcher treating a state key's value as a single atomic value (even when it is
   a composite vector or map key, such as `[:button :save]`) rather than diffing its elements.
   Use as `:selects {:stop (store/by-value (fn [part] [k nil]))}`."
  [values-fn]
  {:values values-fn
   :moved (fn [prev next-v]
            (if (= prev next-v)
              #{}
              #{prev next-v}))})

(defn changed-keys-for [prev patch]
  (reduce-kv
    (fn [acc k v]
      (if (= (get prev k) v)
        acc
        (conj acc k)))
    #{}
    patch))

(defn notify-subscribers!
  [listeners skip-groups select-index custom-moved changed-keys prev-state next-state live-only? delivered?]
  (let [info {:changed changed-keys
              :prev prev-state
              :next next-state
              :live-only? live-only?
              :delivered? delivered?}
        notified (volatile! #{})]
    ;; 1. General listeners
    (doseq [[id f] listeners]
      (vswap! notified conj id)
      (f info))
    ;; 2. Skip-group listeners (O(groups), not O(items))
    (doseq [[skip-set group] skip-groups]
      (when (or (empty? changed-keys)
                (some #(not (contains? skip-set %)) changed-keys))
        (doseq [[id f] group]
          (when-not (contains? @notified id)
            (vswap! notified conj id)
            (f info)))))
    ;; 3. O(1) Selects inverted-index listeners
    (when (seq select-index)
      (doseq [k changed-keys
              :let [val-map (get select-index k)]
              :when (seq val-map)]
        (let [mfn (get custom-moved k)
              moved (if (fn? mfn)
                      (mfn (get prev-state k) (get next-state k))
                      (moved-values (get prev-state k) (get next-state k)))]
          (if (or (= moved :all) (true? moved))
            (doseq [[_ bucket] val-map
                    [id f] bucket]
              (when-not (contains? @notified id)
                (vswap! notified conj id)
                (f info)))
            (doseq [mv moved
                    :let [bucket (get val-map mv)]
                    :when (seq bucket)
                    [id f] bucket]
              (when-not (contains? @notified id)
                (vswap! notified conj id)
                (f info)))))))))

(defn add-select-entries [skip-groups select-index skip-ks value-entries sub-id listener]
  [(assoc-in skip-groups [skip-ks sub-id] listener)
   (reduce
     (fn [acc [k v]]
       (assoc-in acc [k v sub-id] listener))
     select-index
     value-entries)])

(defn remove-select-entries [skip-groups select-index skip-ks value-entries sub-id]
  (let [g (dissoc (get skip-groups skip-ks) sub-id)
        next-sg (if (seq g)
                  (assoc skip-groups skip-ks g)
                  (dissoc skip-groups skip-ks))
        next-idx (reduce
                   (fn [acc [k v]]
                     (let [bucket (dissoc (get-in acc [k v]) sub-id)]
                       (if (seq bucket)
                         (assoc-in acc [k v] bucket)
                         (let [km (dissoc (get acc k) v)]
                           (if (seq km)
                             (assoc acc k km)
                             (dissoc acc k))))))
                   select-index
                   value-entries)]
    [next-sg next-idx]))

(modern/defclass Store
  (field state)
  (field live-keys)
  (field ^number renders 0)
  (field ^number writes 0)
  (field listeners {})
  (field skip-groups {})
  (field select-index {})
  (field custom-moved {})
  (field ^number next-sub-id 0)

  (constructor [this initial-state live-set]
    (set! state initial-state)
    (set! live-keys (set (or live-set #{}))))

  cljs.core/IDeref
  (-deref [_] state)

  IStore
  (-store-get [_] state)
  (-store-renders [_] renders)
  (-store-writes [_] writes)

  (-store-set! [_ patch delivered?]
    (when (seq patch)
      (let [prev state
            changed (changed-keys-for prev patch)]
        (when (seq changed)
          (let [delivered? (boolean delivered?)
                next-state (merge prev patch)
                live-only? (and (seq live-keys)
                                (every? live-keys changed))
                ls listeners
                sg skip-groups
                idx select-index
                cm custom-moved]
            (set! state next-state)
            (when-not live-only?
              (set! renders (inc renders)))
            (when-not delivered?
              (set! writes (inc writes)))
            (notify-subscribers! ls sg idx cm changed prev next-state live-only? delivered?)
            true)))))

  (-store-touch! [_]
    (let [cur state
          ls listeners
          sg skip-groups
          idx select-index
          cm custom-moved]
      (set! renders (inc renders))
      (set! writes (inc writes))
      (notify-subscribers! ls sg idx cm #{} cur cur false false)))

  (-store-subscribe [_ listener select-spec]
    (let [sub-id (inc next-sub-id)]
      (set! next-sub-id sub-id)
      (if-not (seq select-spec)
        (do
          (set! listeners (assoc listeners sub-id listener))
          (fn []
            (set! listeners (dissoc listeners sub-id))))
        (let [skip-ks (into #{} (keys select-spec))
              value-entries (vec (for [[k spec] select-spec
                                       :let [vals (if (map? spec) (:values spec) spec)]
                                       v vals]
                                   [k v]))
              moved-entries (reduce-kv
                              (fn [acc k spec]
                                (if (and (map? spec) (fn? (:moved spec)))
                                  (assoc acc k (:moved spec))
                                  acc))
                              custom-moved
                              select-spec)
              [next-sg next-idx] (add-select-entries skip-groups select-index skip-ks value-entries sub-id listener)]
          (set! skip-groups next-sg)
          (set! select-index next-idx)
          (set! custom-moved moved-entries)
          (fn []
            (let [[sg2 idx2] (remove-select-entries skip-groups select-index skip-ks value-entries sub-id)]
              (set! skip-groups sg2)
              (set! select-index idx2))))))))

(defn make-store
  "Creates a primitive `Store` holding persistent map `initial-state`.
   `live-keys` is a set of keys whose changes do not bump `:renders` (live-only updates)."
  [initial-state live-keys]
  (Store. initial-state live-keys))

(defn store-get [store]
  (-store-get store))

(defn store-renders [store]
  (-store-renders store))

(defn store-writes [store]
  (-store-writes store))

(defn store-set!
  "Merges persistent `patch` map into store. No-op when every value is `=`."
  [store patch]
  (-store-set! store patch false))

(defn store-touch!
  "Bumps render version and notifies listeners (e.g. after dynamic ID aliasing)."
  [store]
  (-store-touch! store))

(defn store-subscribe
  "Subscribes `listener` `(fn [{:keys [changed prev next live-only? delivered?]}] ...)`.
   `select-spec` map (`{}` for all keys): `{state-key -> [watched-values]}` where empty vector `[]`
   means 'skip this key'. Returns an unsubscribe fn."
  [store listener select-spec]
  (-store-subscribe store listener select-spec))

(defn store-listener-count
  "Returns total active general + skip-group subscriptions on `store` (useful in tests)."
  [^Store store]
  (+ (count (.-listeners store))
     (reduce (fn [n [_ g]] (+ n (count g))) 0 (.-skip-groups store))))

;; ============================================================================
;; 3. Controlled / Uncontrolled Change & Commit Pipeline
;; ============================================================================

(defn callback-key
  "Maps a state key and suffix to an option callback keyword:
   :open? + \"change\" -> :on-open-change
   :value + \"commit\" -> :on-value-commit"
  [state-key suffix]
  (let [n (name state-key)
        clean (if (str/ends-with? n "?")
                (subs n 0 (dec (count n)))
                n)]
    (keyword (str "on-" clean "-" suffix))))

(defn event-key
  "Maps a primitive's `:event-ns`, state key, and suffix to a default namespaced event keyword:
   \"shadow.grove.ui.primitives.switch\" + :checked? + \"change\" -> ::switch/checked-change
   \"shadow.grove.ui.primitives.slider\" + :value + \"commit\" -> ::slider/value-commit"
  [event-ns state-key suffix]
  (when event-ns
    (let [n (name state-key)
          clean (if (str/ends-with? n "?")
                  (subs n 0 (dec (count n)))
                  n)]
      (keyword event-ns (str clean "-" suffix)))))

(def dismiss-reasons
  "Dismissal reasons recognized by `dismissal?` (Escape, outside press, focus-out, blur, back, swipe)."
  #{:escape-key :outside-press :focus-out :window-blur :back :swipe})

(defn dismissal?
  "True when `reason` is a dismissal reason in `dismiss-reasons`."
  [reason]
  (contains? dismiss-reasons reason))

(def programmatic-reasons
  #{:imperative :reset :restore :item-removed :timeout :external :anchor-hidden :unmount
    :image-load :image-error :resize :page-hide})

(defn resolve-source
  [reason event-source-fn]
  (cond
    (contains? programmatic-reasons reason) :programmatic
    (fn? event-source-fn) (or (event-source-fn) :programmatic)
    :else :programmatic))

(defn make-change
  "Creates `(fn [state-key new-value details] -> boolean)` handling:
   - no-op equality short-circuit
   - reentrancy guard (same key+value)
   - nested ask supersession
   - synchronous cancellation via `(ui/cancel! ctrl)` (or `:cancel!` in fn callbacks)
   - explicit `:on-<key>-change` fn/event override OR default non-bubbling namespaced event
   - controlled (contains? opts key) vs uncontrolled automatic store write."
  [ctx source-resolver]
  (let [{:keys [env store options emit-event event-ns swap-cancel!]} ctx
        changing (volatile! {})
        asked (volatile! {})]
    (fn [k new-val {:keys [reason event source] :as details}]
      (let [cur-changing (get @changing k ::none)]
        (if (and (not= cur-changing ::none) (= cur-changing new-val))
          false
          (let [ask-num (get (vswap! asked update k (fnil inc 0)) k)
                prev-val (get (store-get store) k)]
            (if (= prev-val new-val)
              false
              (let [canceled-ref (volatile! false)
                    prev-cancel (when swap-cancel! (swap-cancel! canceled-ref))
                    r (or reason :imperative)
                    src (or source
                            (resolve-source reason
                              (when source-resolver #(source-resolver event))))
                    opts (options)
                    controlled? (contains? opts k)
                    cb (get opts (callback-key k "change"))
                    outer-val cur-changing]
                (vswap! changing assoc k new-val)
                (try
                  (cond
                    (fn? cb)
                    (let [cb-details (assoc (or details {})
                                       :reason r
                                       :source src
                                       :cancel! (fn [] (vreset! canceled-ref true))
                                       :canceled? (fn [] @canceled-ref))]
                      (cb env new-val cb-details))

                    (and (some? cb) (fn? emit-event))
                    (emit-event cb {:value new-val :reason r :source src} event)

                    (and (nil? cb) event-ns (fn? emit-event))
                    (when-let [ev-id (event-key event-ns k "change")]
                      (emit-event {:e ev-id :e/bubble? false}
                        {:value new-val :reason r :source src}
                        event)))
                  (let [superseded? (not= (get @asked k) ask-num)]
                    (when (and (not @canceled-ref)
                               (not controlled?)
                               (not superseded?))
                      (store-set! store {k new-val})))
                  (finally
                    (when swap-cancel! (swap-cancel! prev-cancel))
                    (if (= outer-val ::none)
                      (vswap! changing dissoc k)
                      (vswap! changing assoc k outer-val))))
                (not @canceled-ref)))))))))

(defn make-commit
  "Creates `(fn [state-key value details])` that fires `:on-<key>-commit` or default namespaced
   `<key>-commit` event unless destroying."
  [ctx source-resolver]
  (let [{:keys [env options destroying? emit-event event-ns]} ctx]
    (fn [k val {:keys [reason event source] :as details}]
      (when-not (and destroying? (destroying?))
        (let [r (or reason :imperative)
              src (or source
                      (resolve-source reason
                        (when source-resolver #(source-resolver event))))
              opts (options)
              cb (get opts (callback-key k "commit"))]
          (cond
            (fn? cb)
            (cb env val (assoc (or details {}) :reason r :source src))

            (and (some? cb) (fn? emit-event))
            (emit-event cb {:value val :reason r :source src} event)

            (and (nil? cb) event-ns (fn? emit-event))
            (when-let [ev-id (event-key event-ns k "commit")]
              (emit-event {:e ev-id :e/bubble? false}
                {:value val :reason r :source src}
                event))))))))

(defn make-dispatch
  "Creates a dispatch fn for cancelable non-state actions (like `:on-delete`, `:on-create`,
   `:on-submit`, `:on-dismiss`, `:on-action`, `:on-dismiss-attempt`).
   Arities:
     (dispatch callback-kw details)      ; value-less action: invokes `(cb env details)`, emits `{:reason :source ...}`
     (dispatch callback-kw val details)  ; value-bearing action: invokes `(cb env val details)`, emits `{:value val :reason :source ...}`
   `details` may include:
     :cb          - callback/event override from part props
     :payload     - extra keys merged into emitted event maps
     :omit-value? - omit `:value` from emitted event map (e.g. when `:payload` provides `:id`)
     :on-result   - `(fn [res])` called with the return value of a function callback.
   Returns true when the callback/handler called `(ui/cancel! ctrl)` or `(:cancel! details)`."
  [ctx source-resolver]
  (let [{:keys [env options emit-event event-ns swap-cancel!]} ctx
        run! (fn [has-val? cb-key val {:keys [reason event source cb payload omit-value? on-result] :as details}]
               (let [canceled-ref (volatile! false)
                     prev-cancel (when swap-cancel! (swap-cancel! canceled-ref))
                     r (or reason :imperative)
                     src (or source
                             (resolve-source reason
                               (when source-resolver #(source-resolver event))))
                     opts (options)
                     cb (if (some? cb) cb (get opts cb-key))]
                 (try
                   (cond
                     (fn? cb)
                     (let [cb-details (-> (or details {})
                                          (dissoc :cb :payload :omit-value? :on-result)
                                          (assoc :reason r
                                                 :source src
                                                 :cancel! (fn [] (vreset! canceled-ref true))
                                                 :canceled? (fn [] @canceled-ref)))
                           res (if has-val?
                                 (cb env val cb-details)
                                 (cb env cb-details))]
                       (when (fn? on-result)
                         (on-result res)))

                     (and (some? cb) (fn? emit-event))
                     (let [base (if (and has-val? (not omit-value?))
                                  {:value val :reason r :source src}
                                  {:reason r :source src})]
                       (emit-event cb (merge base payload) event))

                     (and (nil? cb) event-ns (fn? emit-event))
                     (let [n (name cb-key)
                           ev-name (if (str/starts-with? n "on-") (subs n 3) n)
                           ev-id (keyword event-ns ev-name)
                           base (if (and has-val? (not omit-value?))
                                  {:value val :reason r :source src}
                                  {:reason r :source src})]
                       (emit-event {:e ev-id :e/bubble? false}
                         (merge base payload)
                         event)))
                   (finally
                     (when swap-cancel! (swap-cancel! prev-cancel))))
                 @canceled-ref))]
    (fn
      ([cb-key details]
       (run! false cb-key nil details))
      ([cb-key val details]
       (run! true cb-key val details)))))

(defn settle-draft
  "Clears a drag/edit draft once the committed value arrives in `store`, so a controlled
   value never flashes its old state between drop and the parent's re-sync.
   `value-fn` reads the current state value; `before` is the value prior to commit."
  [store value-fn before clear-fn]
  (if (not= (value-fn) before)
    (clear-fn)
    (let [done? (volatile! false)
          unsub-ref (volatile! nil)
          timer-ref (volatile! nil)
          done! (fn []
                  (when-not @done?
                    (vreset! done? true)
                    (when-let [u @unsub-ref] (u))
                    (when-let [t @timer-ref] (js/clearTimeout t))
                    (clear-fn)))]
      (vreset! unsub-ref
        (store-subscribe store
          (fn [_]
            (when (not= (value-fn) before)
              (done!)))
          {}))
      (vreset! timer-ref (js/setTimeout done! 0))
      done!)))

(defn derive-state!
  "Subscribes to `store` and writes any non-nil patch returned by `(derive-fn state)`.
   Set `{:live? false}` to ignore live-only updates. Returns the unsubscribe function."
  ([store derive-fn] (derive-state! store derive-fn nil))
  ([store derive-fn {:keys [live?] :or {live? true}}]
   (store-subscribe store
     (fn [{:keys [live-only?]}]
       (when (or live? (not live-only?))
         (when-let [patch (derive-fn (store-get store))]
           (store-set! store patch))))
     {})))

;; ============================================================================
;; 4. Pure Slot Composition Combinator (`compose-slot`)
;; ============================================================================

(defn event-default-prevented? [^js e]
  (boolean (and e (.-defaultPrevented e))))

(defn merge-slot-fn
  "Combines two `(fn [state pctx] map)` functions, merging their returned maps (`b` wins per key)."
  [fa fb]
  (cond
    (and (fn? fa) (fn? fb))
    (fn [state pctx]
      (merge (fa state pctx) (fb state pctx)))
    (fn? fb) fb
    (fn? fa) fa
    :else nil))

(defn merge-select-specs
  "Combines two slot `:selects` maps `{state-key -> vec-or-fn-or-spec-map}`."
  [sa sb]
  (cond
    (and (seq sa) (seq sb))
    (reduce-kv
      (fn [acc k b-spec]
        (if-let [a-spec (get acc k)]
          (let [a-map? (map? a-spec)
                b-map? (map? b-spec)
                a-vf (if a-map? (:values a-spec) a-spec)
                b-vf (if b-map? (:values b-spec) b-spec)
                merged-vals (if (or (fn? a-vf) (fn? b-vf))
                              (fn [pctx]
                                (let [av (if (fn? a-vf) (a-vf pctx) a-vf)
                                      bv (if (fn? b-vf) (b-vf pctx) b-vf)]
                                  (into [] (distinct) (concat av bv))))
                              (into [] (distinct) (concat a-vf b-vf)))
                moved (or (when b-map? (:moved b-spec))
                          (when a-map? (:moved a-spec)))]
            (assoc acc k (if moved {:values merged-vals :moved moved} merged-vals)))
          (assoc acc k b-spec)))
      sa
      sb)
    (seq sb) sb
    (seq sa) sa
    :else nil))

(defn merge-on-maps
  "Combines two `:on` event handler maps. For shared event keys, runs `a` then `b` unless
   `a` prevented default. Explicit `nil` in `b` removes the handler."
  [oa ob]
  (cond
    (and (map? oa) (map? ob))
    (reduce-kv
      (fn [acc ev-kw fb]
        (cond
          (nil? fb)
          (dissoc acc ev-kw)

          (fn? (get acc ev-kw))
          (let [fa (get acc ev-kw)]
            (assoc acc ev-kw
              (fn [e pctx]
                (fa e pctx)
                (when-not (event-default-prevented? e)
                  (fb e pctx)))))

          :else
          (assoc acc ev-kw fb)))
      oa
      ob)
    (map? ob) (into {} (filter (fn [[_ v]] (some? v))) ob)
    (map? oa) oa
    :else nil))

(defn merge-bind-fns
  "Chains two `:bind` effect functions, running cleanups in reverse (LIFO) order."
  [fa fb]
  (cond
    (and (fn? fa) (fn? fb))
    (fn [el pctx]
      (let [c1 (fa el pctx)
            c2 (fb el pctx)]
        (when (or (fn? c1) (fn? c2))
          (fn []
            (when (fn? c2) (c2))
            (when (fn? c1) (c1))))))
    (fn? fb) fb
    (fn? fa) fa
    :else nil))

(defn merge-press-fns
  "Chains two `:press` handlers unless `a` prevented default."
  [fa fb]
  (cond
    (and (fn? fa) (fn? fb))
    (fn [pctx e]
      (fa pctx e)
      (when-not (event-default-prevented? e)
        (fb pctx e)))
    (fn? fb) fb
    (fn? fa) fa
    :else nil))

(defn compose-two-slots [a b]
  (let [attrs (merge-slot-fn (:attrs a) (:attrs b))
        live (merge-slot-fn (:live a) (:live b))
        state (merge-slot-fn (:state a) (:state b))
        selects (merge-select-specs (:selects a) (:selects b))
        on-map (merge-on-maps (:on a) (:on b))
        bind-fn (if (and (contains? b :bind) (nil? (:bind b)))
                  nil
                  (merge-bind-fns (:bind a) (:bind b)))
        press-fn (if (and (contains? b :press) (nil? (:press b)))
                   nil
                   (merge-press-fns (:press a) (:press b)))
        base (merge (dissoc a :attrs :live :state :selects :on :bind :press)
                    (dissoc b :attrs :live :state :selects :on :bind :press))]
    (cond-> base
      (and (contains? b :role) (nil? (:role b))) (dissoc :role)
      (and (contains? b :present) (nil? (:present b))) (dissoc :present)
      (some? attrs) (assoc :attrs attrs)
      (some? live) (assoc :live live)
      (some? state) (assoc :state state)
      (seq selects) (assoc :selects selects)
      (seq on-map) (assoc :on on-map)
      (some? bind-fn) (assoc :bind bind-fn)
      (some? press-fn) (assoc :press press-fn))))

(defn compose-slot
  "Pure slot-definition combinator. Merges `:attrs`, `:live`, `:state`, and `:selects`,
   chains `:on` and `:press` handlers (stopping on `defaultPrevented`) and `:bind` effects
   (LIFO cleanup), and lets later slots override or clear (`nil`) `:role`, `:present`, `:press`, `:bind`."
  [& slots]
  (or (reduce
        (fn [acc s]
          (cond
            (nil? s) acc
            (nil? acc) s
            :else (compose-two-slots acc s)))
        nil
        slots)
      {}))

;; ============================================================================
;; 5. Primitive Definitions & Instances
;; ============================================================================

(defprotocol IInstance
  (-sync-options! [this next-opts])
  (-sync-dynamic-options! [this dynamic-opts])
  (-destroy! [this])
  (-register-part! [this slot-kw props el])
  (-unregister-part! [this pk el])
  (-on-part-props [this pk listener])
  (-get-part [this pk])
  (-get-aliases [this]))

(defn default-part-key [props]
  (cond
    (contains? props :id) (:id props)
    (contains? props :value) (:value props)
    (contains? props :index) (:index props)
    :else :default))

(defn define-primitive
  "Defines a headless UI primitive from a declarative map:
   {:name       :tabs
    :state      (fn [opts] {...})
    :sync       (fn [state opts] {...})   ; optional controlled option projection
    :live       #{:highlighted}           ; optional high-frequency keys
    :controlled #{:value}                 ; optional controlled state keys
    :api        (fn [ctx] controller)     ; returns a protocol-implementing controller
    :slots      {:root {...} :item {...}}}
   Validates WAI-ARIA role contracts and attaches :slot-names & :warnings."
  [{:keys [name state sync live controlled api slots dev-warn] :as spec}]
  (when-not (or (keyword? name) (string? name))
    (throw (ex-info "define-primitive requires :name (keyword or string)" {:spec spec})))
  (when-not (fn? state)
    (throw (ex-info "define-primitive requires :state fn" {:name name})))
  (when-not (map? slots)
    (throw (ex-info "define-primitive requires :slots map" {:name name})))
  (let [prim-name (cljs.core/name name)
        event-ns (or (:event-ns spec)
                     (when (keyword? name) (namespace name)))
        slot-names (reduce-kv
                     (fn [m k _]
                       (assoc m k (if (= k :root)
                                    prim-name
                                    (str prim-name "-" (cljs.core/name k)))))
                     {}
                     slots)
        warnings (into []
                   (mapcat (fn [[slot-kw slot-def]]
                             (roles/check-slot-definition prim-name slot-kw slot-def)))
                   slots)]
    (when (and (seq warnings) (fn? dev-warn))
      (doseq [w warnings] (dev-warn w)))
    (assoc spec
      :name-str prim-name
      :event-ns event-ns
      :live (set (or live #{}))
      :controlled (set (or controlled #{}))
      :sync sync
      :api (or api (constantly {}))
      :slot-names slot-names
      :role-warnings warnings)))

(defn valid-dom-id [props]
  (let [v (:dom-id props)]
    (when (and (string? v) (not (str/blank? v)))
      v)))

(defn compute-next-aliases [prev made-id dom-id]
  (if (and (string? made-id)
           (string? dom-id)
           (not (str/blank? dom-id))
           (not= made-id dom-id))
    (assoc prev made-id dom-id)
    (dissoc prev made-id)))

(defn slot-made-id [inst slot-kw props el]
  (when-let [attrs-fn (get-in inst [:primitive :slots slot-kw :attrs])]
    (when (fn? attrs-fn)
      (let [state (store-get (:store inst))
            pctx {:id (:id inst)
                  :slot slot-kw
                  :key (default-part-key props)
                  :props props
                  :el el
                  :store (:store inst)
                  :api (:api inst)
                  :instance inst}
            own (attrs-fn state pctx)
            raw-id (:id own)]
        (when (string? raw-id)
          raw-id)))))

(defn run-sync-step! [primitive store on-options-list next-opts]
  (let [sync-fn (:sync primitive)
        cur (store-get store)
        synced (when sync-fn (sync-fn cur next-opts))]
    (doseq [listener on-options-list]
      (listener next-opts synced))
    (when (seq synced)
      (let [latest (store-get store)
            landing (if (= cur latest)
                      synced
                      (when sync-fn (sync-fn latest next-opts)))]
        (when (seq landing)
          (-store-set! store landing true))))))

(modern/defclass Instance
  (field primitive)
  (field id)
  (field prim-name)
  (field store)
  (field api nil)
  (field ctx nil)
  (field opts)
  (field parts {})
  (field aliases {})
  (field on-options [])
  (field on-destroy [])
  (field ^boolean destroyed? false)
  (field ^boolean destroying? false)
  (field active-cancel nil)

  (constructor [this prim init-opts hooks]
    (let [clean-opts (or init-opts {})
          {:keys [env source-resolver emit-event warn]} hooks
          inst-id (or (:id clean-opts) (next-uid (:name-str prim)))
          state-fn (:state prim)
          sync-fn (:sync prim)
          base-state (state-fn clean-opts)
          synced-init (when sync-fn (sync-fn base-state clean-opts))
          init-state (if (seq synced-init) (merge base-state synced-init) base-state)
          st (make-store init-state (:live prim))]
      (set! primitive prim)
      (set! id inst-id)
      (set! prim-name (:name prim))
      (set! store st)
      (set! opts clean-opts)
      (set! destroyed? false)
      (set! destroying? false)
      (set! active-cancel nil)
      (let [ctx-base {:id inst-id
                      :name (:name prim)
                      :name-str (:name-str prim)
                      :event-ns (:event-ns prim)
                      :env env
                      :store st
                      :options (fn [] opts)
                      :on-options (fn [f] (set! on-options (conj on-options f)))
                      :on-destroy (fn [f] (set! on-destroy (conj on-destroy f)))
                      :parts (fn
                               ([] (vec (vals parts)))
                               ([slot-kw]
                                (into [] (filter #(= slot-kw (:slot %))) (vals parts))))
                      :element (fn
                                 ([slot-kw]
                                  (some (fn [p] (when (= slot-kw (:slot p)) (:el p))) (vals parts)))
                                 ([slot-kw part-key]
                                  (:el (get parts [slot-kw part-key]))))
                      :props (fn
                               ([slot-kw]
                                (or (:props (get parts [slot-kw :default]))
                                    (some (fn [p] (when (= slot-kw (:slot p)) (:props p))) (vals parts))
                                    {}))
                               ([slot-kw part-key]
                                (or (:props (get parts [slot-kw part-key]))
                                    {})))
                      :destroying? (fn [] destroying?)
                      :emit-event emit-event
                      :swap-cancel! (fn [next-cancel]
                                      (.swap-cancel! this next-cancel))
                      :warn warn}
            full-ctx (assoc ctx-base
                       :change (make-change ctx-base source-resolver)
                       :commit (make-commit ctx-base source-resolver)
                       :dispatch (make-dispatch ctx-base source-resolver))
            api-fn (:api prim)]
        (set! ctx full-ctx)
        (set! api (api-fn full-ctx)))))

  Object
  (swap-cancel! [_ next-cancel]
    (let [prev active-cancel]
      (set! active-cancel next-cancel)
      prev))

  p/IPrimitiveHandle
  (-unwrap-instance [this] this)

  p/ICancelable
  (-cancel! [_]
    (if active-cancel
      (do
        (vreset! active-cancel true)
        true)
      false))
  (-canceled? [_]
    (boolean (and active-cancel @active-cancel)))

  cljs.core/ILookup
  (-lookup
    ([_ k]
     (case k
       :id id
       :name prim-name
       :primitive primitive
       :store store
       :api api
       :ctx ctx
       nil))
    ([_ k not-found]
     (case k
       :id id
       :name prim-name
       :primitive primitive
       :store store
       :api api
       :ctx ctx
       not-found)))

  IInstance
  (-sync-options! [_ next-opts]
    (let [next-opts (or next-opts {})]
      (when-not destroyed?
        (when (not= opts next-opts)
          (set! opts next-opts)
          (run-sync-step! primitive store on-options next-opts)))))

  (-sync-dynamic-options! [this dynamic-opts]
    (when (seq dynamic-opts)
      (-sync-options! this (merge opts dynamic-opts))))

  (-destroy! [_]
    (when-not destroyed?
      (set! destroyed? true)
      (set! destroying? true)
      (try
        (doseq [cleanup (reverse on-destroy)]
          (cleanup))
        (finally
          (set! destroying? false)
          (set! parts {})
          (set! aliases {})))))

  (-register-part! [this slot-kw props el]
    (let [props (or props {})
          k (default-part-key props)
          pk [slot-kw k]
          prev (get parts pk)
          prev-made (:made-id prev)
          dom-id (valid-dom-id props)
          base-entry (-> (or prev {:props-listeners #{}})
                         (assoc :slot slot-kw :key k :props props :el el)
                         (dissoc :made-id))]
      (set! parts (assoc parts pk base-entry))
      (let [made-id (when dom-id
                      (slot-made-id this slot-kw props el))
            next-aliases (cond-> aliases
                           (and (string? prev-made) (not= prev-made made-id))
                           (dissoc prev-made)

                           (string? made-id)
                           (compute-next-aliases made-id dom-id))]
        (when (string? made-id)
          (set! parts (assoc-in parts [pk :made-id] made-id)))
        (when (not= aliases next-aliases)
          (set! aliases next-aliases)
          (store-touch! store)))
      (when (and prev (not= (:props prev) props))
        (doseq [l (:props-listeners prev)]
          (l props)))
      pk))

  (-unregister-part! [_ pk el]
    (let [cur (get parts pk)]
      (when (and cur (or (nil? el) (identical? (:el cur) el)))
        (set! parts (dissoc parts pk))
        (when-let [made (:made-id cur)]
          (let [next-aliases (dissoc aliases made)]
            (when (not= aliases next-aliases)
              (set! aliases next-aliases)
              (store-touch! store)))))))

  (-on-part-props [_ pk listener]
    (set! parts (update-in parts [pk :props-listeners] (fnil conj #{}) listener))
    (fn []
      (set! parts (update-in parts [pk :props-listeners] disj listener))))

  (-get-part [_ pk]
    (get parts pk))

  (-get-aliases [_]
    aliases))

(defn create-instance
  "Instantiates a primitive definition with initial `opts`.
   `runtime-hooks` map (`{}` if none): {:env env :source-resolver fn :emit-event fn :warn fn}."
  [prim opts runtime-hooks]
  (Instance. prim opts runtime-hooks))

(defn sync-options!
  "Synchronizes updated `next-opts` onto a live primitive instance.
   Calls `:sync` and `:on-options` listeners, updating store with `:delivered? true`."
  [inst next-opts]
  (-sync-options! inst next-opts))

(defn sync-dynamic-options!
  "Merges `dynamic-opts` into the instance's current options and runs `sync-options!` when changed.
   Preserves initial options and options synced by earlier calls unless overridden."
  [inst dynamic-opts]
  (-sync-dynamic-options! inst dynamic-opts))

(defn destroy-instance!
  "Idempotently destroys a primitive instance, invoking all `:on-destroy` cleanups."
  [inst]
  (-destroy! inst))

;; ============================================================================
;; 6. Part Registration, Evaluation & Subscription
;; ============================================================================

(defn slot-def [inst slot-kw]
  (or (get-in inst [:primitive :slots slot-kw])
      (throw (ex-info (str "Unknown slot " slot-kw " on primitive " (:name inst))
               {:primitive (:name inst) :slot slot-kw}))))

(defn make-part-ctx
  "Builds the part context map passed to slot :attrs, :live, :state, :present, :on, :press, :bind."
  [inst slot-kw props el]
  (let [props (or props {})
        k (default-part-key props)
        stored (-get-part inst [slot-kw k])]
    {:id (:id inst)
     :slot slot-kw
     :key k
     :props props
     :el (or el (:el stored))
     :store (:store inst)
     :api (:api inst)
     :instance inst}))

(defn register-part!
  "Registers or updates a bound part on `inst`. Returns `[slot-kw part-key]`."
  [inst slot-kw props el]
  (-register-part! inst slot-kw props el))

(defn unregister-part!
  "Unregisters a part if its bound element matches `el`."
  [inst pk el]
  (-unregister-part! inst pk el))

(defn on-part-props
  "Watches prop changes on a registered part `[slot-kw part-key]`. Returns unsubscribe fn."
  [inst pk listener]
  (-on-part-props inst pk listener))

(defn part-present? [inst slot-kw props]
  (let [sdef (slot-def inst slot-kw)
        pred (:present sdef)]
    (if (fn? pred)
      (boolean (pred (store-get (:store inst)) (make-part-ctx inst slot-kw props nil)))
      true)))

(defn part-state [inst slot-kw props]
  (let [sdef (slot-def inst slot-kw)
        state-fn (:state sdef)]
    (if (fn? state-fn)
      (state-fn (store-get (:store inst)) (make-part-ctx inst slot-kw props nil))
      {})))

(defn part-role [inst slot-kw props state]
  (let [sdef (slot-def inst slot-kw)
        declared (:role sdef)]
    (cond
      (string? declared) declared
      (fn? declared) (declared state (make-part-ctx inst slot-kw props nil))
      :else nil)))

(defn part-attrs
  "Evaluates pure HTML/ARIA attributes for a slot, injecting :data-slot and :role,
   overriding :id with optional :dom-id prop, applying ID reference aliasing,
   and yielding author-owned attributes when `author-has?` is given."
  [inst slot-kw props author-has?]
  (let [sdef (slot-def inst slot-kw)
        state (store-get (:store inst))
        pctx (make-part-ctx inst slot-kw props nil)
        attrs-fn (:attrs sdef)
        own (if (fn? attrs-fn) (attrs-fn state pctx) {})
        role (part-role inst slot-kw props state)
        data-slot (get-in inst [:primitive :slot-names slot-kw])
        dom-id (valid-dom-id props)
        base (cond-> (assoc (or own {}) :data-slot data-slot)
               (some? role) (assoc :role role)
               (some? dom-id) (assoc :id dom-id))
        aliases (-get-aliases inst)
        aliased (if (seq aliases)
                  (alias-references base aliases)
                  base)
        result (if (fn? author-has?)
                 (yield-to-author aliased author-has?)
                 aliased)]
    result))

(defn part-live-attrs
  "Evaluates high-frequency :live attributes for a slot, with ID reference aliasing."
  [inst slot-kw props]
  (let [sdef (slot-def inst slot-kw)
        live-fn (:live sdef)]
    (if (fn? live-fn)
      (let [state (store-get (:store inst))
            pctx (make-part-ctx inst slot-kw props nil)
            raw (or (live-fn state pctx) {})
            aliases (-get-aliases inst)]
        (if (seq aliases)
          (alias-references raw aliases)
          raw))
      {})))

(defn part-select-spec
  "Resolves a slot's `:selects` map into `{state-key -> [watched-values] | {:values [...] :moved fn}}`
   for `store-subscribe`."
  [inst slot-kw props]
  (let [sdef (slot-def inst slot-kw)
        sel (:selects sdef)]
    (when (seq sel)
      (let [pctx (make-part-ctx inst slot-kw props nil)]
        (reduce-kv
          (fn [acc k spec]
            (assoc acc k
              (cond
                (map? spec)
                (let [vf (:values spec)]
                  (assoc spec :values (if (fn? vf) (vec (vf pctx)) (vec vf))))
                (fn? spec) (vec (spec pctx))
                :else (vec spec))))
          {}
          sel)))))

(defn part-subscribe
  "Subscribes to store changes relevant to `[slot-kw props]` using O(1) `:selects` when defined."
  [inst slot-kw props listener]
  (store-subscribe (:store inst) listener (part-select-spec inst slot-kw props)))
