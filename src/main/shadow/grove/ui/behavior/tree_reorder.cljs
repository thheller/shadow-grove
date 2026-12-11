(ns shadow.grove.ui.behavior.tree-reorder
  "Hierarchical tree drag-and-drop and keyboard reordering/nesting behavior, moving subtrees
   intact with horizontal indent/outdent depth clamping on flat `{:key :depth}` row vectors.

   Public API:
     Pure math: (subtree-end rows idx) (place-of rows idx) (depth-range above below & [max-d])
                (moved-rows rows k before-k depth) (placed-rows rows k before-k depth & [max-d])
                (tree-reorder-message ctx)
     Controller: (create-tree-reorder ctx opts) -> TreeReorderBehavior
       opts: :key (:rows), :draft (:tree-reorder-draft), :set, :disabled?, :max-depth,
             :indent (24), :preview? (false), :auto-scroll, :label, :message
     (tree-reorder-bind tr el k) (tree-reorder-rows tr st)
     (tree-reorder-moving? tr st k) (tree-reorder-dragging? tr st k)
     (tree-reorder-keydown! tr ev k) (tree-reorder-pointerdown! tr ev k)
     (tree-reorder-grab! tr k) (tree-reorder-place! tr slot-idx depth)
     (tree-reorder-drop! tr & [ev]) (tree-reorder-cancel! tr)
     (tree-reorder-move! tr k before-k depth)

   Usage in `store/define-primitive`:
     :live #{:tree-reorder-draft}
     :api (fn [ctx] (tree-reorder/create-tree-reorder ctx {:key :rows :set #(...)}))
     :slots {:row {:bind (fn [el {:keys [api key]}] (tree-reorder/tree-reorder-bind api el key))
                   :on {:pointerdown (fn [ev {:keys [api key]}]
                                       (tree-reorder/tree-reorder-pointerdown! api ev key))
                        :keydown (fn [ev {:keys [api key]}]
                                   (tree-reorder/tree-reorder-keydown! api ev key))}}}"
  (:require
    [shadow.cljs.modern :as modern]
    [shadow.grove.ui.behavior.dnd :as dnd]
    [shadow.grove.ui.behavior.pointer :as pointer]
    [shadow.grove.ui.behavior.reorder :as reorder]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.math :as math]))

;; ============================================================================
;; 1. Pure Tree Row Reorder Math (Node- & Browser-Testable)
;; ============================================================================

(defn tree-reorder-message
  "Default screen-reader announcement for tree reorder events (`:grab`, `:move`, `:drop`, `:cancel`)."
  [{:keys [type label parent level position total]}]
  (let [at (str "level " level (when parent (str " in " parent)) ", position " position " of " total)]
    (case type
      :grab (str "Picked up " label ", " at ".")
      :move (str label ", " at ".")
      :drop (str "Dropped " label " at " at ".")
      (str "Moved " label " back to " at "."))))

(defn subtree-end
  "Returns the first index after the subtree rooted at `index` in flat `rows` (`[{:key :depth} ...]`)."
  [rows index]
  (let [n (count rows)
        root-depth (:depth (nth rows index))]
    (loop [end (inc index)]
      (if (and (< end n) (> (:depth (nth rows end)) root-depth))
        (recur (inc end))
        end))))

(defn place-of
  "Finds `{:parent parent-idx-or-nil :position sibling-0-based-idx}` for row at `index`."
  [rows index]
  (let [depth (:depth (nth rows index))]
    (loop [i (dec index)
           pos 0]
      (if (neg? i)
        {:parent nil :position pos}
        (let [d (:depth (nth rows i))]
          (cond
            (= d depth) (recur (dec i) (inc pos))
            (< d depth) {:parent i :position pos}
            :else (recur (dec i) pos)))))))

(defn depth-range
  "Computes legal `{:min :max}` depth for an insertion slot between `above` and `below` rows.
   When `max-depth` prevents any depth from fitting without reparenting `below`, `:min` exceeds `:max`."
  ([above below] (depth-range above below js/Infinity))
  ([above below max-depth]
   (let [max-d (min (if (some? max-depth) max-depth js/Infinity)
                    (if above (inc (:depth above)) 0))
         min-d (if below (:depth below) 0)]
     {:min min-d
      :max max-d})))

(defn- block-max-depth [rows block-set max-depth]
  (when (some? max-depth)
    (let [block (filterv #(contains? block-set (:key %)) rows)
          below (- (apply max (map :depth block)) (:depth (first block)))]
      (max 0 (- max-depth below)))))

(defn- row-index [rows k]
  (let [n (count rows)]
    (loop [i 0]
      (cond
        (= i n) -1
        (= (:key (nth rows i)) k) i
        :else (recur (inc i))))))

(defn moved-rows
  "Moves the subtree rooted at `k` before row `before-key` (or to end when nil) at `depth`."
  [rows k before-key depth]
  (let [rows-v (vec rows)
        from (row-index rows-v k)]
    (if (neg? from)
      rows-v
      (let [end (subtree-end rows-v from)
            shift (- depth (:depth (nth rows-v from)))
            block (mapv (fn [r] (if (zero? shift) r (assoc r :depth (+ (:depth r) shift))))
                        (subvec rows-v from end))
            rest-rows (into (subvec rows-v 0 from) (subvec rows-v end))
            at (if (nil? before-key) (count rest-rows) (row-index rest-rows before-key))]
        (if (or (neg? at) (and (zero? shift) (= at from)))
          rows-v
          (into (into (subvec rest-rows 0 at) block) (subvec rest-rows at)))))))

(defn placed-rows
  "Clamps `depth` to the legal `depth-range` before `before-key` and moves subtree `k` there."
  ([rows k before-key depth] (placed-rows rows k before-key depth nil))
  ([rows k before-key depth max-depth]
   (let [rows-v (vec rows)
         from (row-index rows-v k)]
     (if (neg? from)
       rows-v
       (let [block-set (into #{} (map :key) (subvec rows-v from (subtree-end rows-v from)))
             rest-rows (filterv #(not (contains? block-set (:key %))) rows-v)
             at (if (nil? before-key) (count rest-rows) (row-index rest-rows before-key))
             {:keys [min max]} (depth-range (when (pos? at) (nth rest-rows (dec at)))
                                            (when (< at (count rest-rows)) (nth rest-rows at))
                                            (block-max-depth rows-v block-set max-depth))]
         (if (> min max)
           rows-v
           (moved-rows rows-v k before-key (math/clamp depth min max))))))))

;; ============================================================================
;; 2. Tree Reorder Controller
;; ============================================================================

(modern/defclass TreeReorderBehavior
  (field env)
  (field store)
  (field value-key)
  (field draft-key)
  (field set-fn)
  (field disabled-fn)
  (field max-depth-fn)
  (field indent-fn)
  (field label-fn)
  (field message-fn)
  (field preview?)
  (field auto-scroll-opt)
  (field els)
  (field ^number aim 0)
  (field ^dnd/DraftMove dm)
  (field ^pointer/DragSession drags)

  (constructor [this ctx opts]
    (let [st (:store ctx)
          vk (or (:key opts) :rows)
          dk (or (:draft opts) :tree-reorder-draft)]
      (set! env (:env ctx))
      (set! store st)
      (set! value-key vk)
      (set! draft-key dk)
      (set! set-fn (:set opts))
      (set! disabled-fn (:disabled? opts))
      (set! max-depth-fn (:max-depth opts))
      (set! indent-fn (:indent opts))
      (set! label-fn (:label opts))
      (set! message-fn (:message opts))
      (set! preview? (boolean (:preview? opts)))
      (set! auto-scroll-opt (:auto-scroll opts))
      (set! els {})
      (set! aim 0)
      (set! drags (pointer/create-drag-session (:on-destroy ctx)))
      (set! dm
        (dnd/create-draft-move
          {:store st
           :draft dk
           :value vk
           :on-destroy (:on-destroy ctx)
           :shown :rows
           :same? =
           :rebase (fn [cur now moved?]
                     (let [now-v (vec now)
                           idx (row-index now-v (:key cur))]
                       (when (>= idx 0)
                         (let [ks (mapv :key (subvec now-v idx (subtree-end now-v idx)))]
                           (if-not moved?
                             (assoc cur :keys ks :rows now-v)
                             (let [present (into #{} (map :key) now-v)
                                   cur-kset (set (:keys cur))
                                   next-kset (set ks)
                                   at (row-index (:rows cur) (:key cur))
                                   before (some (fn [r]
                                                  (when (and (contains? present (:key r))
                                                             (not (contains? cur-kset (:key r)))
                                                             (not (contains? next-kset (:key r))))
                                                    (:key r)))
                                                (subvec (:rows cur) (max 0 at)))
                                   next-rows (placed-rows now-v (:key cur) before
                                               (:depth (nth (:rows cur) (max 0 at)))
                                               (when (fn? max-depth-fn) (max-depth-fn)))]
                               (assoc cur :keys ks :rows next-rows)))))))
           :commit (fn [cur details]
                     (.commit-rows! this (:rows cur) (:key cur) details))
           :say (fn [type cur rows]
                  (.say! this type (:key cur) rows))
           :element (fn [k] (get els k))}))))

  Object
  (shown? [_ row]
    (let [^js el (get els (:key row))]
      (boolean (and el (.-isConnected el)))))

  (say! [_ type k rows]
    (let [idx (row-index rows k)]
      (when (>= idx 0)
        (let [{:keys [parent position]} (place-of rows idx)
              depth (:depth (nth rows idx))
              total (loop [i (if (nil? parent) 0 (inc parent))
                           t 0]
                      (if (and (< i (count rows)) (>= (:depth (nth rows i)) depth))
                        (recur (inc i) (if (= (:depth (nth rows i)) depth) (inc t) t))
                        t))
              name-of (fn [nk]
                        (or (when (fn? label-fn) (label-fn nk))
                            (when-let [^js el (get els nk)] (dom/element-label el))
                            (if (keyword? nk) (name nk) (str nk))))
              msg {:type type
                   :key k
                   :label (name-of k)
                   :parent (when (some? parent) (name-of (:key (nth rows parent))))
                   :level (inc depth)
                   :position (inc position)
                   :total total}]
          (dom/announce! env ((or message-fn tree-reorder-message) msg) {:priority :assertive})))))

  (commit-rows! [_ rows k details]
    (let [idx (row-index rows k)
          {:keys [parent position]} (place-of rows idx)]
      (boolean
        (set-fn rows (assoc (or details {})
                       :key k
                       :parent (when (some? parent) (:key (nth rows parent)))
                       :index position)))))

  (grab! [this k pointer?]
    (let [rows (vec (.value dm))
          idx (row-index rows k)]
      (if (or (.draft dm) (neg? idx) (and (fn? disabled-fn) (disabled-fn k)))
        false
        (do
          (set! aim (:depth (nth rows idx)))
          (let [ks (mapv :key (subvec rows idx (subtree-end rows idx)))]
            (.set-draft! dm {:key k :keys ks :rows rows :pointer? (boolean pointer?)})
            (.say! this :grab k rows)
            true)))))

  (slots-info [this cur]
    (let [kset (set (:keys cur))
          rows (:rows cur)
          others (filterv #(and (not (contains? kset (:key %))) (.shown? this %)) rows)
          at (row-index rows (:key cur))
          slot-idx (count (filter #(and (not (contains? kset (:key %))) (.shown? this %))
                                  (subvec rows 0 (max 0 at))))]
      {:others others
       :slot slot-idx
       :depth (:depth (nth rows (max 0 at)))}))

  (place! [this slot-idx depth]
    (if-let [cur (.draft dm)]
      (let [{:keys [others]} (.slots-info this cur)
            to (math/clamp slot-idx 0 (count others))
            deepest (block-max-depth (:rows cur) (set (:keys cur))
                      (when (fn? max-depth-fn) (max-depth-fn)))
            {:keys [min max]} (depth-range (when (pos? to) (nth others (dec to)))
                                           (when (< to (count others)) (nth others to))
                                           deepest)]
        (if (> min max)
          false
          (let [fitted (math/clamp depth min max)
                before-k (when (< to (count others)) (:key (nth others to)))
                next-rows (moved-rows (:rows cur) (:key cur) before-k fitted)]
            (if (= next-rows (:rows cur))
              false
              (do
                (.set-draft! dm (assoc cur :rows next-rows))
                (.say! this :move (:key cur) next-rows)
                (when-not (:pointer? cur)
                  (.focus-later! dm (:key cur)))
                true)))))
      false))

  (pointerdown! [this ^js event k]
    (let [^js el (get els k)]
      (when (and el (.accepts? drags event) (nil? (.draft dm)))
        (let [start {:x (.-clientX event) :y (.-clientY event)}
              pt (volatile! start)
              start-depth (volatile! 0)
              last-move (volatile! nil)
              dp-ref (volatile! nil)
              dragging? (volatile! false)
              track! (fn []
                       (when-let [cur (.draft dm)]
                         (let [{:keys [others]} (.slots-info this cur)
                               middles (mapv (fn [r]
                                               (let [^js rel (get els (:key r))
                                                     ^js rect (.getBoundingClientRect rel)]
                                                 (+ (.-top rect) (/ (.-height rect) 2.0))))
                                             others)
                               {:keys [x y]} @pt
                               sideways (* (- x (:x start)) (if (dom/is-rtl? el) -1.0 1.0))
                               indent (double (if (fn? indent-fn) (indent-fn) 24))]
                           (.place! this
                             (reorder/drop-index middles y)
                             (+ @start-depth (js/Math.round (/ sideways indent)))))))
              scroller (when (and preview? (not= auto-scroll-opt false))
                         (dnd/create-auto-scroll
                           (merge (when (map? auto-scroll-opt) auto-scroll-opt)
                                  {:ignore #(get els k)
                                   :on-scroll track!})))]
          (.start! drags el event
            {:threshold pointer/drag-threshold
             :cancel-on-escape? true
             :on-start (fn [_]
                         (if-not (.grab! this k true)
                           false
                           (let [rows (.value dm)
                                 idx (row-index rows k)]
                             (vreset! start-depth (if (>= idx 0) (:depth (nth rows idx)) 0))
                             (vreset! dragging? true)
                             (when preview?
                               (let [dp (dnd/bind-drag-preview! el start)
                                     ^js pel (dnd/preview-el dp)
                                     cnt (count (:keys (.draft dm)))]
                                 (.removeAttribute pel "data-moving")
                                 (.removeAttribute pel "data-dragging")
                                 (when (> cnt 1)
                                   (.setAttribute pel "data-drag-count" (str cnt)))
                                 (vreset! dp-ref dp)))
                             true)))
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
                             (.drop! dm :drag (or @last-move end-ev))))))}))))
        nil)

  (bind [_ ^js el k]
    (set! els (assoc els k el))
    (fn []
      (when (identical? (get els k) el)
        (set! els (dissoc els k)))))

  (rows [_ state]
    (or (:rows (get state draft-key))
        (get state value-key)))

  (moving? [_ state k]
    (boolean (some #(= % k) (:keys (get state draft-key)))))

  (dragging? [_ state k]
    (let [cur (get state draft-key)]
      (boolean (and (:pointer? cur) (some #(= % k) (:keys cur))))))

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
              (let [{:keys [slot depth others]} (.slots-info this cur)
                    target (.-target event)
                    rtl? (boolean (and target (instance? js/Element target) (dom/is-rtl? target)))
                    inward? (= ev-key (if rtl? "ArrowLeft" "ArrowRight"))
                    outward? (= ev-key (if rtl? "ArrowRight" "ArrowLeft"))]
                (cond
                  (or (= ev-key " ") (= ev-key "Enter"))
                  (do (.preventDefault event) (.drop! dm :move-key event))

                  (= ev-key "Escape")
                  (do (.preventDefault event) (.stopPropagation event) (.cancel! dm true))

                  mod? nil

                  (or (= ev-key "ArrowUp") (= ev-key "ArrowDown"))
                  (do (.preventDefault event)
                      (let [step (if (= ev-key "ArrowUp") -1 1)]
                        (loop [to (+ slot step)]
                          (when (and (>= to 0) (<= to (count others)))
                            (when-not (.place! this to aim)
                              (recur (+ to step)))))))

                  (or (= ev-key "Home") (= ev-key "End"))
                  (do (.preventDefault event)
                      (.place! this (if (= ev-key "Home") 0 (count others)) aim))

                  (or inward? outward?)
                  (do (.preventDefault event)
                      (when (.place! this slot (+ depth (if inward? 1 -1)))
                        (set! aim (:depth (.slots-info this (.draft dm)))))))
                ;; Keep swallowed keys (like mod+z undo) from reaching page shortcuts while picked up
                (.stopPropagation event)
                true)))))))

  (drop! [_ event] (.drop! dm :move-key event))
  (cancel! [_] (.cancel! dm true))

  (move! [this k before-key depth]
    (let [rows (vec (.value dm))
          next-rows (placed-rows rows k before-key depth
                      (when (fn? max-depth-fn) (max-depth-fn)))]
      (if (= next-rows rows)
        false
        (dnd/keeping-focus
          #(get els k)
          (fn []
            (if-not (.commit-rows! this next-rows k {:reason :imperative})
              false
              (do
                (.say! this :drop k next-rows)
                true))))))))

(defn create-tree-reorder
  "Creates a `TreeReorderBehavior` for reordering and nesting flat `{:key :depth}` tree rows.
   Options:
     :key         - state key holding vector of `{:key k :depth int}` (default :rows)
     :draft       - state key holding active draft (default :tree-reorder-draft)
     :set         - (fn [next-rows {:keys [reason event key parent index]}] bool)
     :disabled?   - optional (fn [key] bool)
     :max-depth   - optional (fn [] int)
     :indent      - optional (fn [] px) horizontal drag distance per nesting level (default 24)
     :preview?    - when true, floats drag preview + auto-scroll
     :auto-scroll - false or options map for `dnd/create-auto-scroll`
     :label       - optional (fn [key] string)
     :message     - optional (fn [{:keys [type key label parent level position total]}] string)"
  [ctx opts]
  (TreeReorderBehavior. ctx opts))

(defn tree-reorder-bind [^TreeReorderBehavior tr el k] (.bind tr el k))
(defn tree-reorder-rows [^TreeReorderBehavior tr state] (.rows tr state))
(defn tree-reorder-moving? [^TreeReorderBehavior tr state k] (.moving? tr state k))
(defn tree-reorder-dragging? [^TreeReorderBehavior tr state k] (.dragging? tr state k))
(defn tree-reorder-keydown! [^TreeReorderBehavior tr event k] (.keydown! tr event k))
(defn tree-reorder-pointerdown! [^TreeReorderBehavior tr event k] (.pointerdown! tr event k))
(defn tree-reorder-grab! [^TreeReorderBehavior tr k] (.grab! tr k false))
(defn tree-reorder-place! [^TreeReorderBehavior tr slot-idx depth] (.place! tr slot-idx depth))
(defn tree-reorder-drop!
  ([^TreeReorderBehavior tr] (.drop! tr nil))
  ([^TreeReorderBehavior tr event] (.drop! tr event)))
(defn tree-reorder-cancel! [^TreeReorderBehavior tr] (.cancel! tr))
(defn tree-reorder-move! [^TreeReorderBehavior tr k before-key depth] (.move! tr k before-key depth))
