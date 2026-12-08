(ns shadow.grove.kv
  (:refer-clojure :exclude (set)))

(def NOT-FOUND (js/Object.))

(defprotocol IObserved
  (observed-keys [this]))

(defn is-nil-allowed? [data]
  (:allow-nil-key? (::config (meta data))))

(deftype ObservedData [^:mutable seq-used ^:mutable keys-used ^not-native data]
  IObserved
  (observed-keys [_]
    [seq-used (persistent! keys-used)])

  IMeta
  (-meta [_]
    (-meta data))

  ;; map? predicate checks for this protocol
  IMap
  (-dissoc [coll k]
    (throw (ex-info "observed data is read-only" {})))

  ICollection
  (-conj [coll o]
    (throw (ex-info "observed data is read-only, conj not allowed" {:o o})))

  IEmptyableCollection
  (-empty [_]
    (empty data))

  ICounted
  (-count [_]
    (set! seq-used true)
    (-count data))

  IEquiv
  (-equiv [_ other]
    (set! seq-used true)
    (if (instance? ObservedData other)
      (do (set! (.-seq-used ^ObservedData other) true)
          (= data (.-data ^ObservedData other)))
      (= data other)))

  IHash
  (-hash [_]
    (set! seq-used true)
    (hash data))

  IAssociative
  (-contains-key? [_ k]
    (when (nil? k)
      (when-not (is-nil-allowed? data)
        (throw (ex-info "cannot read nil key" {}))))
    (set! keys-used (conj! keys-used k))
    (-contains-key? data k))
  (-assoc [coll k v]
    (throw (ex-info "observed data is read-only, assoc not allowed" {:k k :v v})))

  IFind
  (-find [_ k]
    (when (nil? k)
      (when-not (is-nil-allowed? data)
        (throw (ex-info "cannot read nil key" {}))))
    (set! keys-used (conj! keys-used k))
    (-find data k))

  ISeqable
  (-seq [this]
    ;; FIXME: would be nice to only track which keys the seq used
    ;; which the custom ObservedDataSeq ensures
    ;; but we also need to trigger when new things are added
    ;; so the simplest way is to just always trigger
    ;; vs. tracking if a seq was fully traversed?
    (set! seq-used true)
    (-seq data))

  IIterable
  (-iterator [_]
    (set! seq-used true)
    (-iterator data))

  IReduce
  (-reduce [_ f]
    (set! seq-used true)
    (-reduce data f))
  (-reduce [_ f start]
    (set! seq-used true)
    (-reduce data f start))

  IKVReduce
  (-kv-reduce [_ f init]
    (set! seq-used true)
    (-kv-reduce data f init))

  ILookup
  (-lookup [_ key]
    (when (nil? key)
      (when-not (is-nil-allowed? data)
        (throw (ex-info "cannot read nil key" {}))))
    (set! keys-used (conj! keys-used key))
    (-lookup data key))

  (-lookup [_ key default]
    (when (nil? key)
      (when-not (is-nil-allowed? data)
        (throw (ex-info "cannot read nil key" {}))))
    (set! keys-used (conj! keys-used key))
    (-lookup data key default))

  IFn
  (-invoke [this key]
    (-lookup this key))
  (-invoke [this key default]
    (-lookup this key default))

  IPrintWithWriter
  (-pr-writer [_ writer opts]
    (set! seq-used true)
    (-pr-writer data writer opts)))

(defn observed [data]
  (ObservedData. false (transient #{}) data))

(defprotocol ITxCommit
  (tx-snapshot [this])
  (tx-commit! [this]))

(deftype TransactedData
  [data-before
   ^not-native data
   ^:mutable ^not-native keys-new
   ^:mutable ^not-native keys-updated
   ^:mutable ^not-native keys-removed
   ;; using a ref not a mutable local since it must apply to all created instances of this
   ;; every "write" creates a new instance
   completed-ref]

  ;; useful for debugging purposes that want the actual data
  IDeref
  (-deref [_]
    data)

  IMeta
  (-meta [_]
    (-meta data))

  IWithMeta
  (-with-meta [this meta]
    (.check-completed! this)
    (TransactedData.
      data-before
      (-with-meta data meta)
      keys-new
      keys-updated
      keys-removed
      completed-ref))

  ISeqable
  (-seq [this]
    (.check-completed! this)
    (-seq data))

  IIterable
  (-iterator [this]
    (.check-completed! this)
    (-iterator data))

  IReduce
  (-reduce [this f]
    (.check-completed! this)
    (-reduce data f))
  (-reduce [this f start]
    (.check-completed! this)
    (-reduce data f start))

  IKVReduce
  (-kv-reduce [this f init]
    (.check-completed! this)
    (-kv-reduce data f init))

  ILookup
  (-lookup [this key]
    (.check-completed! this)
    (-lookup data key))

  (-lookup [this key default]
    (.check-completed! this)
    (-lookup data key default))

  IFn
  (-invoke [this key]
    (.check-completed! this)
    (-lookup data key))
  (-invoke [this key default]
    (.check-completed! this)
    (-lookup data key default))

  IFind
  (-find [this key]
    (.check-completed! this)
    (-find data key))

  ICounted
  (-count [this]
    (.check-completed! this)
    (-count data))

  IEquiv
  (-equiv [this other]
    (.check-completed! this)
    (if (instance? TransactedData other)
      (do (.check-completed! ^TransactedData other)
          (= data (.-data ^TransactedData other)))
      (= data other)))

  IHash
  (-hash [this]
    (.check-completed! this)
    (hash data))

  IEmptyableCollection
  (-empty [this]
    (.check-completed! this)
    (empty data))

  IPrintWithWriter
  (-pr-writer [_ writer opts]
    (-pr-writer data writer opts))

  IMap
  (-dissoc [this key]
    (.check-completed! this)
    (if-not (-contains-key? data key)
      this
      (let [was-added-in-tx? (contains? keys-new key)]
        (TransactedData.
          data-before
          (-dissoc data key)
          ;; removal means the key is no longer new or modified
          (-disjoin! keys-new key)
          (-disjoin! keys-updated key)
          ;; if created and removed in same tx, just don't record it at all
          (if was-added-in-tx?
            keys-removed
            (-conj! keys-removed key))
          completed-ref))))

  IAssociative
  (-contains-key? [this k]
    (.check-completed! this)
    (-contains-key? data k))

  (-assoc [this key value]
    (.check-completed! this)

    (when (nil? key)
      (when-not (is-nil-allowed? data)
        (throw (ex-info "nil key not allowed" {:value value}))))

    ;; validation should be done here and not in tx interceptor after
    ;; should fail as soon as possible, so dev knows where invalid data was written
    ;; expecting user supplied function to throw for invalid keys or values
    (let [config (::config (meta data))]
      (when-some [validate-fn (:validate-fn config)]
        (validate-fn data key value)))

    (let [prev-val (-lookup data key NOT-FOUND)]
      (if (identical? prev-val value)
        this
        (let [data-next (-assoc data key value)
              new? (identical? NOT-FOUND prev-val)
              removed-in-tx? (contains? keys-removed key)]

          (cond
            ;; dissoc/assoc in one tx, instead count as update
            (and new? removed-in-tx?)
            (TransactedData.
              data-before
              data-next
              keys-new
              (conj! keys-updated key)
              (disj! keys-removed key)
              completed-ref)

            new?
            (TransactedData.
              data-before
              data-next
              (conj! keys-new key)
              keys-updated
              keys-removed
              completed-ref)

            :update-with-previous-value
            ;; using assert here since it is just a sanity check, shouldn't happen ever
            ;; so assert just removes the check in release builds
            (do (assert (not removed-in-tx?) "updating a removed key?")
                (TransactedData.
                  data-before
                  data-next
                  keys-new
                  ;; new keys are only recorded as new, not modified in the same tx
                  (if (contains? keys-new key)
                    keys-updated
                    (conj! keys-updated key))
                  keys-removed
                  completed-ref)))))))

  ICollection
  (-conj [coll ^not-native entry]
    (.check-completed! coll)
    (if (vector? entry)
      (-assoc coll (-nth entry 0) (-nth entry 1))
      (loop [^not-native ret coll
             es (seq entry)]
        (if (nil? es)
          ret
          (let [^not-native e (first es)]
            (if (vector? e)
              (recur
                (-assoc ret (-nth e 0) (-nth e 1))
                (next es))
              (throw (js/Error. "conj on a map takes map entries or seqables of map entries"))))))))

  ITxCommit
  (tx-snapshot [this]
    (let [new (persistent! keys-new)
          updated (persistent! keys-updated)
          removed (persistent! keys-removed)]

      ;; FIXME: is there another way to have a persistent snapshot of a transient?
      ;; doing this here kinda sucks
      (set! keys-new (transient new))
      (set! keys-updated (transient updated))
      (set! keys-removed (transient removed))

      {:data-before data-before
       :data data
       :keys-new new
       :keys-updated updated
       :keys-removed removed}))

  (tx-commit! [_]
    (vreset! completed-ref true)

    {:data-before data-before
     :data data
     :keys-new (persistent! keys-new)
     :keys-updated (persistent! keys-updated)
     :keys-removed (persistent! keys-removed)})

  Object
  (check-completed! [this]
    (when @completed-ref
      (throw (ex-info "transaction concluded, don't hold on to db while in tx" {}))))

  ;; same result as a dissoc for every key, without a new map and instance per key
  (dissoc-all [this]
    (.check-completed! this)
    (if (zero? (-count data))
      this
      (let [none-new? (zero? (count keys-new))

            ;; keys created in this tx leave no trace, same as in -dissoc
            removed
            (reduce-kv
              (fn [removed key _]
                (if (or none-new? (not (contains? keys-new key)))
                  (conj! removed key)
                  removed))
              keys-removed
              data)]

        (TransactedData.
          data-before
          (empty data)
          ;; all new and updated keys are in data, so none are left
          (transient #{})
          (transient #{})
          removed
          completed-ref))))

  ;; next is the whole table after the tx. only its difference to data-before matters,
  ;; not what was done to this instance. tracks keys like an assoc for every entry
  ;; and a dissoc for every missing key would, without touching a map per key
  (replace-all [this ^not-native next]
    (.check-completed! this)
    (let [^not-native before data-before
          config (::config (-meta before))
          validate-fn (:validate-fn config)
          nil-allowed? (:allow-nil-key? config)

          ;; transient sets are edited in place, conj! always returns the same instance
          new (transient #{})
          updated (transient #{})
          removed (transient #{})]

      (-kv-reduce
        next
        (fn [_ key value]
          (let [prev (-lookup before key NOT-FOUND)]
            (when-not (identical? prev value)
              (when (and (nil? key) (not nil-allowed?))
                (throw (ex-info "nil key not allowed" {:value value})))

              (when-not (nil? validate-fn)
                (validate-fn before key value))

              (if (identical? NOT-FOUND prev)
                (conj! new key)
                (conj! updated key))))
          nil)
        nil)

      ;; entries of next that are not new were in before
      ;; if that covers all of before nothing was removed and the scan can be skipped
      (when-not (== (-count before) (- (-count next) (count new)))
        (-kv-reduce
          before
          (fn [_ key _]
            (when-not (-contains-key? next key)
              (conj! removed key))
            nil)
          nil))

      (TransactedData.
        before
        (if (and (zero? (count new)) (zero? (count updated)) (zero? (count removed)))
          ;; nothing changed, keeping the instance signals that to tx-commit! users
          before
          ;; table config lives in meta
          (-with-meta next (-meta before)))
        new
        updated
        removed
        completed-ref))))

(defn transacted [data]
  {:pre [(map? data)]}
  (TransactedData.
    data
    data
    (transient #{})
    (transient #{})
    (transient #{})
    (volatile! false)))

(defn transacted-clear
  "returns the table with all entries removed"
  [^TransactedData tx-table]
  {:pre [(instance? TransactedData tx-table)]}
  (.dissoc-all tx-table))

(defn transacted-replace
  "tx-table is a table from the tx, new-table the plain map a handler put in its place.
   returns the table as if new-table had been written entry by entry"
  [^TransactedData tx-table new-table]
  {:pre [(instance? TransactedData tx-table)
         (map? new-table)]}
  (.replace-all tx-table new-table))

(defn get-kv! [env kv-table]
  (let [kv (get env kv-table)]
    (if (and (map? kv) (::config (meta kv)))
      kv
      (let [orig (some-> (::before env) (get kv-table))
            config (some-> orig (meta) ::config)]
        (if (and config (or (nil? kv) (map? kv)))
          (vary-meta (or kv {}) assoc ::config config)
          (throw (ex-info "can only work with grove-kv" {:kv-table kv-table :not-kv kv})))))))

;; utility fns to work with grove kv
;; although totally valid to just use assoc and stuff
;; this should make for a nicer API hopefully

(defn make-primary-key-fn [x]
  (cond
    (keyword? x)
    x

    (and (vector? x)
         (every? keyword? x)
         (seq x))
    (fn [val]
      (mapv #(get val %) x))

    :else
    (throw (ex-info "invalid :primary-key value" {:x x}))))

(defn init [kv-table {:keys [primary-key] :as config} init-data]
  (let [config
        (-> config
            (assoc :kv-table kv-table)
            (cond->
              primary-key
              (assoc :primary-key-fn (make-primary-key-fn primary-key))))]

    (vary-meta init-data assoc
      ::config config)))

(defn set [env kv-table key val]
  (let [kv (get-kv! env kv-table)]
    (assoc env kv-table (assoc kv key val))))

(defn update-val [env kv-table key update-fn & args]
  (let [kv (get-kv! env kv-table)
        val (get kv key)
        next-val (apply update-fn val args)]
    (assoc env kv-table (assoc kv key next-val))))

(defn remove-all [env kv-table]
  (let [kv (get-kv! env kv-table)]
    (assoc env kv-table
      (if (instance? TransactedData kv)
        (.dissoc-all ^TransactedData kv)
        ;; not in a tx, e.g. standalone table map or replaced plain map
        (reduce dissoc kv (keys kv))))))

(defn- normalize* [imports-ref env kv-table item]
  (let [kv
        (get-kv! env kv-table)

        {:keys [primary-key-fn joins]}
        (::config (meta kv))

        _ (when-not primary-key-fn
            (throw (ex-info "no primary-key defined for table" {:kv-table kv-table})))

        pkey
        (primary-key-fn item)

        _ (when-not pkey
            (throw (ex-info "item with invalid primary key" {:kv-table kv-table :item item :pkey pkey})))

        item
        (reduce-kv
          (fn [item key join-kv]
            (let [curr-val
                  (get item key NOT-FOUND)

                  norm-val
                  (cond
                    (map? curr-val)
                    (normalize* imports-ref env join-kv curr-val)

                    (vector? curr-val)
                    (mapv #(normalize* imports-ref env join-kv %) curr-val)

                    :else
                    curr-val)]

              (if (identical? curr-val norm-val)
                item
                (assoc item key norm-val))))
          item
          joins)]

    (swap! imports-ref conj [kv-table pkey item])

    pkey))

(defn- normalize
  "returns a seq of [[ident item] ...] tuples"
  [env kv-table vals]
  (let [imports-ref (atom [])]

    (cond
      (map? vals)
      (normalize* imports-ref env kv-table vals)

      (sequential? vals)
      (doseq [item vals]
        (normalize* imports-ref env kv-table item))

      :else
      (throw (ex-info "cannot import" {:kv-table kv-table :vals vals})))

    @imports-ref
    ))

;; a new item is stored as is, (merge nil item) would copy it into a plain map
(defn- merge-item [prev item]
  (if (nil? prev) item (merge prev item)))

;; imports for one table usually arrive in a row, so the table is only put back
;; into env when the table changes, instead of once per item
(defn- merge-imports [env ^not-native imports]
  (let [n (-count imports)]
    (loop [env env
           i 0
           cur-table nil
           cur-kv nil]
      (if (>= i n)
        (if (nil? cur-kv) env (assoc env cur-table cur-kv))
        (let [^not-native imp (-nth imports i)
              kv-table (-nth imp 0)
              pkey (-nth imp 1)
              item (-nth imp 2)]
          (if (and (some? cur-kv) (keyword-identical? kv-table cur-table))
            (recur env (inc i) cur-table (assoc cur-kv pkey (merge-item (get cur-kv pkey) item)))
            (let [env (if (nil? cur-kv) env (assoc env cur-table cur-kv))
                  kv (get-kv! env kv-table)]
              (recur env (inc i) kv-table (assoc kv pkey (merge-item (get kv pkey) item))))))))))

(defn merge-seq
  ([env kv-table coll]
   (merge-seq env kv-table coll (fn [env items] env)))
  ([env kv-table coll target-path-or-fn]
   {:pre [(map? env)
          (keyword? kv-table)
          (sequential? coll)
          (or (fn? target-path-or-fn)
              (vector? target-path-or-fn))]}

   (let [^not-native kv
         (get-kv! env kv-table)

         {:keys [primary-key-fn] :as config}
         (::config (meta kv))

         _ (when-not primary-key-fn
             (throw (ex-info "no primary key defined for table" {:kv-table kv-table})))

         coll-keys
         (mapv primary-key-fn coll)

         imports
         (normalize env kv-table coll)]

     (-> env
         (merge-imports imports)
         (cond->
           (fn? target-path-or-fn)
           (target-path-or-fn coll-keys)

           (vector? target-path-or-fn)
           (assoc-in target-path-or-fn coll-keys)
           )))))



(defn add [env kv-table val]
  (let [imports (normalize env kv-table [val])]
    (merge-imports env imports)))

(comment
  (let [obs (observed {1 :foo 2 :bar})]
    (get obs 1)
    ;; FIXME: missing CLJ impl
    #_(first obs)
    #_(second obs)
    #_(mapv val obs)

    (let [keys (observed-keys obs)]
      (prn [:keys keys])
      )))