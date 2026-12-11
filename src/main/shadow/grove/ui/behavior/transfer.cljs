(ns shadow.grove.ui.behavior.transfer
  "Cross-list (kanban / dual-list) drag-and-drop and keyboard item transfer behavior.
   Tracks live drag/keyboard move drafts and commits updated `{list-key -> [item-keys ...]}` maps.

   Public API:
     Pure helpers: (list-with lists k) (transferred lists k target-list idx) (transfer-message ctx)
     Controller: (create-transfer ctx opts) -> TransferBehavior
       opts: :key (:lists), :draft (:transfer-draft), :set, :order, :accepts?, :disabled?,
             :label, :list-label, :message, :auto-scroll
     (transfer-bind-list t el lst) (transfer-bind-item t el k)
     (transfer-lists t st) (transfer-moving? t st k) (transfer-dragging? t st k)
     (transfer-keydown! t ev k) (transfer-pointerdown! t ev k)
     (transfer-grab! t k) (transfer-move-to! t lst idx) (transfer-drop! t & [ev])
     (transfer-cancel! t) (transfer-move! t k lst idx)

   Usage in `store/define-primitive`:
     :live #{:transfer-draft}
     :api (fn [ctx] (transfer/create-transfer ctx {:key :lists :set #(...)}))
     :slots {:list {:bind (fn [el {:keys [api key]}] (transfer/transfer-bind-list api el key))}
             :item {:bind (fn [el {:keys [api key]}] (transfer/transfer-bind-item api el key))
                    :on {:pointerdown (fn [ev {:keys [api key]}] (transfer/transfer-pointerdown! api ev key))
                         :keydown (fn [ev {:keys [api key]}] (transfer/transfer-keydown! api ev key))}}}"
  (:require
    [shadow.cljs.modern :as modern]
    [shadow.grove.ui.behavior.dnd :as dnd]
    [shadow.grove.ui.behavior.pointer :as pointer]
    [shadow.grove.ui.behavior.reorder :as reorder]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.math :as math]
    [shadow.grove.ui.store :as store]))

;; ============================================================================
;; 1. Pure Transfer Map Operations (Node- & Browser-Testable)
;; ============================================================================

(defn transfer-message
  "Default screen-reader announcement for transfer events (`:grab`, `:move`, `:drop`, `:cancel`)."
  [{:keys [type label count list position total] :or {count 1}}]
  (let [at (str list ", position " position " of " total)
        what (if (> count 1) (str count " items") label)]
    (case type
      :grab (str "Picked up " what ", " at ".")
      :move (str what ", " at ".")
      :drop (str "Dropped " what " in " at ".")
      (str "Moved " what " back to " at "."))))

(defn list-with
  "Finds the list key in `lists` map `{list-id -> [item-keys ...]}` containing `k`, or nil."
  [lists k]
  (some (fn [[list-k items]]
          (when (some #(= % k) items)
            list-k))
        lists))

(defn transferred-keys
  "Moves every key in `ks` out of any list in `lists` and inserts them as one block
   into `target-list` at `index`."
  [lists ks target-list index]
  (let [kset (set ks)
        cleaned (reduce-kv
                  (fn [acc lk items]
                    (assoc acc lk (filterv #(not (contains? kset %)) items)))
                  {}
                  lists)
        cur-target (vec (get cleaned target-list []))
        idx (math/clamp (int index) 0 (count cur-target))]
    (assoc cleaned target-list
      (into (into (subvec cur-target 0 idx) ks) (subvec cur-target idx)))))

(defn transferred
  "Moves `k` out of any list in `lists` and inserts it into `target-list` at `index`."
  [lists k target-list index]
  (transferred-keys lists [k] target-list index))

(defn gathered-lists
  "Gathers `ks` into one contiguous block at `k`'s position inside `list-k`."
  [lists list-k k ks]
  (if (< (count ks) 2)
    lists
    (let [kset (set ks)
          items (vec (get lists list-k []))
          at (max 0 (reorder/index-of items k))
          before (count (filter #(not (contains? kset %)) (subvec items 0 at)))]
      (transferred-keys lists ks list-k before))))

;; ============================================================================
;; 2. Transfer Behavior Controller
;; ============================================================================

(modern/defclass TransferBehavior
  (field store)
  (field value-key)
  (field draft-key)
  (field set-fn)
  (field env)
  (field order-fn)
  (field accepts-fn)
  (field group-fn)
  (field disabled-fn)
  (field label-fn)
  (field list-label-fn)
  (field message-fn)
  (field auto-scroll-opt)
  (field item-els)
  (field list-els)
  (field ^dnd/DraftMove dm)
  (field ^pointer/DragSession drags)

  (constructor [this ctx opts]
    (let [st (:store ctx)
          vk (or (:key opts) :lists)
          dk (or (:draft opts) :transfer-draft)
          acc-fn (:accepts? opts)
          takes? (fn [cur-lists lst ks]
                   (or (nil? acc-fn)
                       (every? (fn [k]
                                 (or (some #(= % k) (get cur-lists lst))
                                     (acc-fn k lst)))
                         ks)))]
      (set! env (:env ctx))
      (set! store st)
      (set! value-key vk)
      (set! draft-key dk)
      (set! set-fn (:set opts))
      (set! order-fn (:order opts))
      (set! accepts-fn acc-fn)
      (set! group-fn (:group opts))
      (set! disabled-fn (:disabled? opts))
      (set! label-fn (:label opts))
      (set! list-label-fn (:list-label opts))
      (set! message-fn (:message opts))
      (set! auto-scroll-opt (:auto-scroll opts))
      (set! item-els {})
      (set! list-els {})
      (set! drags (pointer/create-drag-session (:on-destroy ctx)))
      (set! dm
        (dnd/create-draft-move
          {:store st
           :draft dk
           :value vk
           :on-destroy (:on-destroy ctx)
           :step (:step opts)
           :shown :lists
           :same? =
           :rebase (fn [cur now moved?]
                     (when-let [from (list-with now (:key cur))]
                       (let [cur-kset (set (or (:keys cur) [(:key cur)]))
                             ks (into [] (comp cat (filter #(contains? cur-kset %))) (vals now))]
                         (if-not moved?
                           (assoc cur
                             :keys ks
                             :from from
                             :lists (gathered-lists now from (:key cur) ks))
                           (let [lst (list-with (:lists cur) (:key cur))]
                             (when (and (contains? now lst) (takes? now lst ks))
                               (let [cur-ks (vec (get (:lists cur) lst))
                                     now-set (set (get now lst))
                                     at (max 0 (reorder/index-of cur-ks (first (or (:keys cur) [(:key cur)]))))
                                     idx (count (filter #(contains? now-set %) (subvec cur-ks 0 at)))]
                                 (assoc cur
                                   :keys ks
                                   :from from
                                   :lists (transferred-keys now ks lst idx)))))))))
           :commit (fn [cur details]
                     (let [to (or (list-with (:lists cur) (:key cur)) (:from cur))
                           idx (max 0 (reorder/index-of (get (:lists cur) to) (:key cur)))
                           before (get (store/store-get st) vk)
                           kset (set (or (:keys cur) [(:key cur)]))
                           moved (into []
                                   (mapcat (fn [[lk items]]
                                             (keep (fn [k]
                                                     (when (contains? kset k)
                                                       {:key k :from lk}))
                                               items)))
                                   before)]
                       (boolean
                         (set-fn (:lists cur)
                           (assoc (or details {})
                             :key (:key cur)
                             :from (:from cur)
                             :to to
                             :index idx
                             :moved moved)))))
           :say (fn [type cur cur-lists]
                  (.say! this type (:key cur) cur-lists (count (or (:keys cur) [(:key cur)]))))
           :element (fn [k] (get item-els k))}))))

  Object
  (takes? [_ cur-lists lst ks]
    (or (nil? accepts-fn)
        (every? (fn [k]
                  (or (some #(= % k) (get cur-lists lst))
                      (accepts-fn k lst)))
          ks)))

  (list-order [_]
    (if (fn? order-fn)
      (vec (order-fn))
      (vec (keys (.value dm)))))

  (say! [_ type k cur-lists cnt]
    (let [^js el (get item-els k)
          lst (list-with cur-lists k)
          lst-items (get cur-lists lst [])
          lbl (or (when (fn? label-fn) (label-fn k))
                  (when el (dom/element-label el))
                  (if (keyword? k) (name k) (str k)))
          llbl (or (when (fn? list-label-fn) (list-label-fn lst))
                   (if (keyword? lst) (name lst) (str (or lst ""))))
          msg {:type type
               :key k
               :label lbl
               :count (or cnt 1)
               :list llbl
               :position (inc (max 0 (reorder/index-of lst-items k)))
               :total (count lst-items)}]
      (dom/announce! env ((or message-fn transfer-message) msg) {:priority :assertive})))

  (grab! [this k pointer?]
    (let [cur-lists (.value dm)
          from (list-with cur-lists k)]
      (if (or (.draft dm)
              (nil? from)
              (and (fn? disabled-fn) (disabled-fn k)))
        false
        (let [grp (set (when (fn? group-fn) (group-fn k)))
              ks (into []
                   (comp cat
                         (filter (fn [ik]
                                   (or (= ik k)
                                       (and (contains? grp ik)
                                            (not (and (fn? disabled-fn) (disabled-fn ik)))
                                            (.takes? this cur-lists from [ik]))))))
                   (vals cur-lists))
              lists' (gathered-lists cur-lists from k ks)]
          (.set-draft! dm {:key k :keys ks :from from :lists lists' :pointer? (boolean pointer?)})
          (.say! this :grab k lists' (count ks))
          (when (and (not pointer?) (> (count ks) 1))
            (.focus-later! dm k))
          true))))

  (move-to! [this target-list idx]
    (if-let [cur (.draft dm)]
      (let [ks (or (:keys cur) [(:key cur)])]
        (if-not (.takes? this (:lists cur) target-list ks)
          false
          (let [next-lists (transferred-keys (:lists cur) ks target-list idx)]
            (if (= next-lists (:lists cur))
              false
              (do
                (.set-draft! dm (assoc cur :lists next-lists))
                (.say! this :move (:key cur) next-lists (count ks))
                (when-not (:pointer? cur)
                  (.focus-later! dm (:key cur)))
                true)))))
      false))

  (list-at [_ x y]
    (let [px (double x)
          py (double y)]
      (:list
        (reduce-kv
          (fn [best lst ^js el]
            (if (and el (.-isConnected el))
              (let [^js r (.getBoundingClientRect el)
                    dx (cond (< px (.-left r)) (- (.-left r) px)
                             (> px (.-right r)) (- px (.-right r))
                             :else 0.0)
                    dy (cond (< py (.-top r)) (- (.-top r) py)
                             (> py (.-bottom r)) (- py (.-bottom r))
                             :else 0.0)
                    dist (js/Math.hypot dx dy)]
                (if (or (nil? best) (< dist (:dist best)))
                  {:list lst :dist dist}
                  best))
              best))
          nil
          list-els))))

  (pointerdown! [this ^js event k]
    (let [^js start-el (get item-els k)]
      (when (and start-el (.accepts? drags event) (nil? (.draft dm)))
        (let [pt (volatile! {:x (.-clientX event) :y (.-clientY event)})
              dragging? (volatile! false)
              focused? (volatile! false)
              last-move (volatile! nil)
              dp-ref (volatile! nil)
              track! (fn [& _]
                       (let [cur (.draft dm)
                             {:keys [x y]} @pt
                             lst (.list-at this x y)]
                         (when (and cur (some? lst))
                           (let [kset (set (or (:keys cur) [(:key cur)]))
                                 others (filterv #(not (contains? kset %)) (get (:lists cur) lst []))
                                 middles (mapv (fn [ok]
                                                 (if-let [^js oel (get item-els ok)]
                                                   (let [^js r (.getBoundingClientRect oel)]
                                                     (+ (.-top r) (/ (.-height r) 2.0)))
                                                   0.0))
                                               others)]
                             (.move-to! this lst (reorder/drop-index middles y))))))
              scroller (when (not= auto-scroll-opt false)
                         (dnd/create-auto-scroll
                           (merge (when (map? auto-scroll-opt) auto-scroll-opt)
                                  {:ignore #(get item-els k)
                                   :on-scroll track!}))) ]
          (.start! drags start-el event
            {:threshold pointer/drag-threshold
             :cancel-on-escape? true
             :on-start (fn [_]
                         (let [^js before (.getBoundingClientRect start-el)]
                           (if-not (.grab! this k true)
                             false
                             (let [^js after (.getBoundingClientRect start-el)
                                   dp (dnd/bind-drag-preview! start-el
                                        {:x (+ (.-clientX event) (- (.-left after) (.-left before)))
                                         :y (+ (.-clientY event) (- (.-top after) (.-top before)))})
                                   ^js pel (dnd/preview-el dp)
                                   cnt (count (or (:keys (.draft dm)) [k]))]
                               (.removeAttribute pel "data-moving")
                               (.removeAttribute pel "data-dragging")
                               (when (> cnt 1)
                                 (.setAttribute pel "data-drag-count" (str cnt))
                                 (.. pel -style (setProperty "--drag-count" (str cnt))))
                               (vreset! dp-ref dp)
                               (vreset! dragging? true)
                               (vreset! focused?
                                 (boolean (.contains start-el (dom/active-element))))
                               true))))
             :on-move (fn [{:keys [x y ^js event]}]
                        (.preventDefault event)
                        (vreset! last-move event)
                        (vreset! pt {:x x :y y})
                        (when-let [dp @dp-ref] (dnd/preview-move! dp x y))
                        (when scroller (dnd/auto-scroll-update! scroller x y))
                        (track!))
             :on-end (fn [end-ev canceled?]
                       (let [was-drag? @dragging?]
                         (when scroller (dnd/auto-scroll-stop! scroller))
                         (when-let [dp @dp-ref] (dnd/preview-remove! dp))
                         (vreset! dp-ref nil)
                         (vreset! dragging? false)
                         (when was-drag?
                           (if canceled?
                             (.cancel! dm true)
                             (.drop! dm :drag (or @last-move end-ev)))
                           (when @focused?
                             (.focus-later! dm k)))))})))))

  (bind-list [_ ^js el lst]
    (set! list-els (assoc list-els lst el))
    (fn []
      (when (identical? (get list-els lst) el)
        (set! list-els (dissoc list-els lst)))))

  (bind-item [_ ^js el k]
    (set! item-els (assoc item-els k el))
    (fn []
      (when (identical? (get item-els k) el)
        (set! item-els (dissoc item-els k)))))

  (lists [_ state]
    (or (:lists (get state draft-key))
        (get state value-key)))

  (moving? [_ state k]
    (let [cur (get state draft-key)]
      (boolean (and cur (some #(= % k) (or (:keys cur) [(:key cur)]))))))

  (dragging? [_ state k]
    (let [cur (get state draft-key)]
      (boolean (and cur (:pointer? cur) (some #(= % k) (or (:keys cur) [(:key cur)]))))))

  (keydown! [this ^js event k]
    (let [cur (.draft dm)]
      (if (or (.-defaultPrevented event) (:pointer? cur))
        (boolean cur)
        (let [mod? (or (.-altKey event) (.-ctrlKey event) (.-metaKey event))
              ev-key (.-key event)]
          (if-not cur
            (if (or mod? (and (not= ev-key " ") (not= ev-key "Enter")) (not (.grab! this k false)))
              false
              (do
                (.preventDefault event)
                (.cancel-when-focus-leaves! dm k)
                true))
            (cond
              (= ev-key "Tab")
              (do (.cancel! dm false) true)

              :else
              (let [lst (or (list-with (:lists cur) (:key cur)) (:from cur))
                    idx (max 0 (reorder/index-of (get (:lists cur) lst) (first (or (:keys cur) [(:key cur)]))))
                    target (.-target event)
                    rtl? (boolean (and target (instance? js/Element target) (dom/is-rtl? target)))
                    across (case ev-key
                             "ArrowLeft" (if rtl? 1 -1)
                             "ArrowRight" (if rtl? -1 1)
                             0)]
                (cond
                  (or (= ev-key " ") (= ev-key "Enter"))
                  (do (.preventDefault event) (.drop! dm :move-key event))

                  (= ev-key "Escape")
                  (do (.preventDefault event) (.stopPropagation event) (.cancel! dm true))

                  (or (= ev-key "ArrowUp") (= ev-key "ArrowDown"))
                  (do (.preventDefault event)
                      (.move-to! this lst (+ idx (if (= ev-key "ArrowUp") -1 1))))

                  (or (= ev-key "Home") (= ev-key "End"))
                  (do (.preventDefault event)
                      (.move-to! this lst (if (= ev-key "Home") 0 (count (get (:lists cur) lst)))))

                  (and (not (zero? across)) (not mod?))
                  (do
                    (.preventDefault event)
                    (let [names (.list-order this)
                          start-i (reorder/index-of names lst)]
                      (loop [i (+ start-i across)]
                        (when (and (>= i 0) (< i (count names)))
                          (when-not (.move-to! this (nth names i) idx)
                            (recur (+ i across))))))))
                true)))))))

  (drop! [_ event] (.drop! dm :move-key event))
  (cancel! [_] (.cancel! dm true))

  (move! [this k target-list idx]
    (let [cur-lists (.value dm)
          from (list-with cur-lists k)]
      (if (or (nil? from) (not (.takes? this cur-lists target-list [k])))
        false
        (let [next-lists (transferred cur-lists k target-list idx)]
          (if (= next-lists cur-lists)
            false
            (dnd/keeping-focus
              #(get item-els k)
              (fn []
                (if-not (set-fn next-lists {:reason :imperative
                                            :key k
                                            :from from
                                            :to target-list
                                            :index idx
                                            :moved [{:key k :from from}]})
                  false
                  (do
                    (.say! this :drop k next-lists 1)
                    true))))))))))

(defn create-transfer
  "Creates a `TransferBehavior` moving items within or across named lists (e.g. Kanban columns).
   Options:
     :key         - state key holding `{list-key -> [item-keys ...]}` (default :lists)
     :draft       - state key holding active draft (default :transfer-draft)
     :set         - (fn [next-lists {:keys [reason event key from to index]}] bool)
     :order       - optional (fn [] [list-keys ...]) column order for Left/Right keyboard moves
     :accepts?    - optional (fn [item-key target-list] bool)
     :disabled?   - optional (fn [item-key] bool)
     :auto-scroll - false or options map for `dnd/create-auto-scroll`
     :label       - optional (fn [item-key] string)
     :list-label  - optional (fn [list-key] string)
     :message     - optional (fn [{:keys [type key label list position total]}] string)"
  [ctx opts]
  (TransferBehavior. ctx opts))

(defn transfer-bind-list [^TransferBehavior t el lst] (.bind-list t el lst))
(defn transfer-bind-item [^TransferBehavior t el k] (.bind-item t el k))
(defn transfer-lists [^TransferBehavior t state] (.lists t state))
(defn transfer-moving? [^TransferBehavior t state k] (.moving? t state k))
(defn transfer-dragging? [^TransferBehavior t state k] (.dragging? t state k))
(defn transfer-keydown! [^TransferBehavior t event k] (.keydown! t event k))
(defn transfer-pointerdown! [^TransferBehavior t event k] (.pointerdown! t event k))
(defn transfer-grab! [^TransferBehavior t k] (.grab! t k false))
(defn transfer-move-to! [^TransferBehavior t lst idx] (.move-to! t lst idx))
(defn transfer-drop!
  ([^TransferBehavior t] (.drop! t nil))
  ([^TransferBehavior t event] (.drop! t event)))
(defn transfer-cancel! [^TransferBehavior t] (.cancel! t))
(defn transfer-move! [^TransferBehavior t k lst idx] (.move! t k lst idx))
