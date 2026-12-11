(ns shadow.grove.ui.behavior.reorder
  "List and grid drag-and-drop / keyboard reordering behavior with live ARIA announcements,
   multi-item group dragging, auto-scroll, and optional floating drag preview.

   Factory & helpers (`ReorderBehavior`):
   - `(create-reorder ctx opts)`:
       :key         - state key holding ordered vector of keys (default :order)
       :draft       - state key holding active reorder draft (default :reorder-draft)
       :set         - (fn [next-order details] bool) commits reordered vector
       :orientation - optional (fn [] :vertical | :horizontal | :grid) (default :vertical)
       :disabled?   - optional (fn [item-entry] bool)
       :group       - optional (fn [key] seq-of-keys) for multi-item dragging
       :preview?    - float a Top-Layer drag preview clone + auto-scroll
       :auto-scroll - false or opts map for `dnd/create-auto-scroll`
       :label / :message
   - `reorder-bind` [r el part], `reorder-order` [r state], `reorder-moving?` [r state k],
     `reorder-dragging?` [r state k], `reorder-keydown!` [r ev k], `reorder-pointerdown!` [r ev k],
     `reorder-grab!` [r k], `reorder-move-to!` [r idx], `reorder-drop!`, `reorder-cancel!`, `reorder-move!`.
   - Pure math: `drop-index`, `grid-drop-index`, `columns-of`, `index-of`, `moved-to`, `gathered`, `reorder-message`.

   Usage:
     (store/define-primitive
       {:name :sortable :live #{:reorder-draft} :state (fn [_] {:order [:a :b :c] :reorder-draft nil})
        :api (fn [ctx] (reorder/create-reorder ctx {:set (fn [ord d] ((:change ctx) :order ord d))}))
        :slots {:item {:bind (fn [el part] (reorder/reorder-bind (:api part) el part))
                       :attrs (fn [st {:keys [api key]}] {:data-moving (when (reorder/reorder-moving? api st key) \"\")})
                       :on {:pointerdown (fn [e {:keys [api key]}] (reorder/reorder-pointerdown! api e key))
                            :keydown (fn [e {:keys [api key]}] (reorder/reorder-keydown! api e key))}}}})"
  (:require
    [shadow.cljs.modern :as modern]
    [shadow.grove.ui.behavior.dnd :as dnd]
    [shadow.grove.ui.behavior.pointer :as pointer]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.math :as math]
    [shadow.grove.ui.store :as store]))

;; ============================================================================
;; 1. Pure Reorder Math (Node- & Browser-Testable)
;; ============================================================================

(defn reorder-message
  "Default screen-reader announcement for reorder events (`:grab`, `:move`, `:drop`, `:cancel`)."
  [{:keys [type label count position total]}]
  (let [at (str "position " position " of " total)
        lbl (if (and (number? count) (> count 1)) (str count " items") label)]
    (case type
      :grab (str "Picked up " lbl ", " at ".")
      :move (str lbl ", " at ".")
      :drop (str "Dropped " lbl " at " at ".")
      (str "Moved " lbl " back to " at "."))))

(defn drop-index
  "Counts how many item midpoints `pointer` has passed (reversed for RTL horizontal lists)."
  ([middles pointer] (drop-index middles pointer nil))
  ([middles pointer {:keys [reversed?]}]
   (let [p (double pointer)]
     (reduce
       (fn [idx mid]
         (let [m (double mid)]
           (if (if reversed? (> m p) (< m p))
             (inc idx)
             idx)))
       0
       middles))))

(defn grid-drop-index
  "Computes insertion index for a 2D wrapping grid of rects `{:left :right :top :bottom}`."
  ([rects point] (grid-drop-index rects point nil))
  ([rects {:keys [x y]} {:keys [reversed?]}]
   (let [px (double x)
         py (double y)]
     (reduce
       (fn [idx r]
         (let [rl (double (if (map? r) (:left r) (.-left ^js r)))
               rr (double (if (map? r) (:right r) (.-right ^js r)))
               rt (double (if (map? r) (:top r) (.-top ^js r)))
               rb (double (if (map? r) (:bottom r) (.-bottom ^js r)))
               mid (/ (+ rl rr) 2.0)
               passed? (if reversed? (< px mid) (> px mid))]
           (if (or (> py rb) (and (>= py rt) passed?))
             (inc idx)
             idx)))
       0
       rects))))

(defn columns-of
  "Infers column count from sorted item top coordinates (items sharing first row within 1px)."
  [tops]
  (if (empty? tops)
    1
    (let [t0 (double (first tops))
          n (count tops)]
      (max 1
        (loop [i 0]
          (if (and (< i n) (< (js/Math.abs (- (double (nth tops i)) t0)) 1.0))
            (recur (inc i))
            i))))))

(defn index-of [coll item]
  (let [v (vec coll)
        n (count v)]
    (loop [i 0]
      (cond
        (= i n) -1
        (= (nth v i) item) i
        :else (recur (inc i))))))

(defn moved-to
  "Moves `key-or-keys` (single key or collection of keys in `order`) to insertion index `index`."
  [order key-or-keys index]
  (let [ord (vec order)
        ks (if (or (vector? key-or-keys) (set? key-or-keys) (seq? key-or-keys))
             (let [kset (set key-or-keys)]
               (filterv #(contains? kset %) ord))
             [key-or-keys])
        kset (set ks)
        rest-items (filterv #(not (contains? kset %)) ord)
        to (max 0 (min (count rest-items) (int index)))
        same? (and (<= (+ to (count ks)) (count ord))
                   (every? (fn [i] (= (nth ord (+ to i)) (nth ks i))) (range (count ks))))]
    (if same?
      ord
      (into (into (subvec rest-items 0 to) ks) (subvec rest-items to)))))

(defn gathered
  "Gathers a multi-item `keys` group around primary `k` in `order`."
  [order k keys]
  (let [ord (vec order)]
    (if (<= (count keys) 1)
      ord
      (let [pos (max 0 (index-of ord k))
            kset (set keys)
            before (count (filter #(not (contains? kset %)) (subvec ord 0 pos)))]
        (moved-to ord keys before)))))

;; ============================================================================
;; 2. Reorder Behavior Controller
;; ============================================================================

(modern/defclass ReorderBehavior
  (field env)
  (field store)
  (field props-fn)
  (field value-key)
  (field draft-key)
  (field orientation-fn)
  (field set-fn)
  (field disabled-fn)
  (field group-fn)
  (field label-fn)
  (field message-fn)
  (field preview?)
  (field auto-scroll-opt)
  (field items-map)
  (field ^dnd/DraftMove dm)
  (field ^pointer/DragSession drags)

  (constructor [this ctx opts]
    (let [st (:store ctx)
          vk (or (:key opts) :order)
          dk (or (:draft opts) :reorder-draft)]
      (set! env (:env ctx))
      (set! store st)
      (set! props-fn (:props ctx))
      (set! value-key vk)
      (set! draft-key dk)
      (set! orientation-fn (or (:orientation opts) (constantly :vertical)))
      (set! set-fn (:set opts))
      (set! disabled-fn (:disabled? opts))
      (set! group-fn (:group opts))
      (set! label-fn (:label opts))
      (set! message-fn (:message opts))
      (set! preview? (boolean (:preview? opts)))
      (set! auto-scroll-opt (:auto-scroll opts))
      (set! items-map {})
      (set! drags (pointer/create-drag-session (:on-destroy ctx)))
      (set! dm
        (dnd/create-draft-move
          {:store st
           :draft dk
           :value vk
           :on-destroy (:on-destroy ctx)
           :step (:step opts)
           :shown :order
           :same? =
           :rebase (fn [cur now moved?]
                     (let [now-v (vec now)]
                       (when (some #(= % (:key cur)) now-v)
                         (let [cur-kset (set (:keys cur))
                               ks (filterv #(contains? cur-kset %) now-v)
                               ord (gathered now-v (:key cur) ks)]
                           (if-not moved?
                             (assoc cur :keys ks :order ord)
                             (let [now-set (set now-v)
                                   at (max 0 (index-of (:order cur) (first (:keys cur))))
                                   idx (count (filter #(contains? now-set %) (subvec (:order cur) 0 at)))]
                               (assoc cur :keys ks :order (moved-to ord ks idx))))))))
           :commit (fn [cur details]
                     (boolean (set-fn (:order cur) details)))
           :say (fn [type cur ord]
                  (.say! this type (:key cur) ord (count (:keys cur))))
           :element (fn [k] (.element-for this k))}))))

  Object
  (ordered-items [_]
    (dom/in-document-order
      (into []
        (keep (fn [[_ entry]]
                (let [^js el (:el entry)]
                  (when (and el (.-isConnected el)) entry))))
        items-map)))

  (element-for [this k]
    (or (:el (get items-map k))
        (some #(when (= (:key %) k) (:el %)) (.ordered-items this))))

  (say! [this type k ord cnt]
    (let [^js el (.element-for this k)
          lbl (or (when (fn? label-fn) (label-fn k))
                  (when el (dom/element-label el))
                  (if (keyword? k) (name k) (str k)))
          pos (inc (max 0 (index-of ord k)))
          msg {:type type :key k :label lbl :count (or cnt 1) :position pos :total (count ord)}]
      (dom/announce! env ((or message-fn reorder-message) msg) {:priority :assertive})))

  (is-disabled? [_ k]
    (when-let [entry (get items-map k)]
      (let [live-props (or (when (and props-fn (:slot entry))
                             (props-fn (:slot entry) k))
                           (:props entry))]
        (boolean (and (fn? disabled-fn) (disabled-fn (assoc entry :props live-props)))))))

  (grab! [this k pointer?]
    (let [cur-ord (vec (.value dm))]
      (if (or (.draft dm)
              (not (some #(= % k) cur-ord))
              (.is-disabled? this k))
        false
        (let [grp (set (when (fn? group-fn) (group-fn k)))
              ks (filterv #(or (= % k) (and (contains? grp %) (not (.is-disabled? this %)))) cur-ord)
              ord (gathered cur-ord k ks)]
          (.set-draft! dm {:key k :keys ks :order ord :pointer? (boolean pointer?)})
          (.say! this :grab k ord (count ks))
          (when (and (not pointer?) (> (count ks) 1))
            (.focus-later! dm k))
          true))))

  (move-to! [this idx]
    (when-let [cur (.draft dm)]
      (let [next-ord (moved-to (:order cur) (:keys cur) idx)]
        (when (not= next-ord (:order cur))
          (.set-draft! dm (assoc cur :order next-ord))
          (.say! this :move (:key cur) next-ord (count (:keys cur)))
          (when-not (:pointer? cur)
            (.focus-later! dm (:key cur)))))))

  (step-of [this key-str rtl?]
    (let [kind (orientation-fn)]
      (if (not= kind :grid)
        (math/step-for key-str kind rtl?)
        (if (and (not= key-str "ArrowUp") (not= key-str "ArrowDown"))
          (math/step-for key-str :horizontal rtl?)
          (let [cols (columns-of (mapv #(.-top (.getBoundingClientRect ^js (:el %))) (.ordered-items this)))]
            (if (= key-str "ArrowUp") (- cols) cols))))))

  (index-at [this x y]
    (let [moving (set (:keys (.draft dm)))
          others (filterv #(not (contains? moving (:key %))) (.ordered-items this))
          rects (mapv #(.getBoundingClientRect ^js (:el %)) others)
          kind (orientation-fn)
          rev? (boolean (and (not= kind :vertical) (seq others) (dom/is-rtl? (:el (first others)))))]
      (if (= kind :grid)
        (grid-drop-index rects {:x x :y y} {:reversed? rev?})
        (let [vert? (= kind :vertical)
              middles (mapv (fn [^js r]
                              (if vert?
                                (+ (.-top r) (/ (.-height r) 2.0))
                                (+ (.-left r) (/ (.-width r) 2.0))))
                            rects)]
          (drop-index middles (if vert? y x) {:reversed? rev?})))))

  (follow-drag [this k start]
    (let [pt (volatile! {:x (:x start) :y (:y start)})
          place! (fn []
                   (when-let [^js el (.element-for this k)]
                     (let [{:keys [x y]} @pt]
                       (.. el -style (setProperty "--drag-x"
                                       (str (- x (:x start) (- (.-offsetLeft el) (:left start))) "px")))
                       (.. el -style (setProperty "--drag-y"
                                       (str (- y (:y start) (- (.-offsetTop el) (:top start))) "px"))))))
          ^js el0 (.element-for this k)
          ^js view (when el0 (.-defaultView (.-ownerDocument el0)))
          frame (volatile! 0)
          unsub (store/store-subscribe store
                  (fn [_]
                    (when (and view (zero? @frame))
                      (vreset! frame (.requestAnimationFrame view (fn [] (vreset! frame 0) (place!))))))
                  {})]
      {:track (fn [px py]
                (vreset! pt {:x px :y py})
                (.move-to! this (.index-at this px py))
                (place!))
       :stop (fn []
               (unsub)
               (when (and view (pos? @frame))
                 (.cancelAnimationFrame view @frame))
               (when-let [^js el (.element-for this k)]
                 (.. el -style (removeProperty "--drag-x"))
                 (.. el -style (removeProperty "--drag-y"))))}))

  (float-drag [this k ^js el start]
    (let [pt (volatile! {:x (:x start) :y (:y start)})
          dp (dnd/bind-drag-preview! el start)
          ^js pel (dnd/preview-el dp)
          cnt (count (:keys (.draft dm)))
          _ (do
              (.removeAttribute pel "data-moving")
              (.removeAttribute pel "data-dragging")
              (when (> cnt 1)
                (.setAttribute pel "data-drag-count" (str cnt))
                (.. pel -style (setProperty "--drag-count" (str cnt)))))
          scroller (when (not= auto-scroll-opt false)
                     (dnd/create-auto-scroll
                       (merge (when (map? auto-scroll-opt) auto-scroll-opt)
                              {:ignore #(.element-for this k)
                               :on-scroll #(let [{:keys [x y]} @pt]
                                             (.move-to! this (.index-at this x y)))})))]
      {:track (fn [px py]
                (vreset! pt {:x px :y py})
                (dnd/preview-move! dp px py)
                (when scroller (dnd/auto-scroll-update! scroller px py))
                (.move-to! this (.index-at this px py)))
       :stop (fn []
               (when scroller (dnd/auto-scroll-stop! scroller))
               (dnd/preview-remove! dp))}))

  (pointerdown! [this ^js event k]
    (let [^js el (.element-for this k)]
      (when (and el (.accepts? drags event) (nil? (.draft dm)))
        (let [start {:x (.-clientX event) :y (.-clientY event)
                     :left (.-offsetLeft el) :top (.-offsetTop el)}
              drag-ref (volatile! nil)
              last-move (volatile! nil)]
          (.start! drags el event
            {:threshold pointer/drag-threshold
             :cancel-on-escape? true
             :on-start (fn [_]
                         (if-not (.grab! this k true)
                           false
                           (do
                             (vreset! drag-ref
                               (if preview?
                                 (.float-drag this k el start)
                                 (.follow-drag this k start)))
                             true)))
             :on-move (fn [{:keys [x y ^js event]}]
                        (.preventDefault event)
                        (vreset! last-move event)
                        (when-let [d @drag-ref]
                          ((:track d) x y)))
             :on-end (fn [end-ev canceled?]
                       (when-let [d @drag-ref]
                         ((:stop d))
                         (vreset! drag-ref nil)
                         (if canceled?
                           (.cancel! dm true)
                           (.drop! dm :drag (or @last-move end-ev)))))})))))

  (bind [_ ^js el part]
    (let [k (:key part)
          entry {:key k :el el :slot (:slot part) :props (:props part)}]
      (set! items-map (assoc items-map k entry))
      (fn []
        (when (identical? (:el (get items-map k)) el)
          (set! items-map (dissoc items-map k))))))

  (order [_ state]
    (or (:order (get state draft-key))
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
              (let [target (.-target event)
                    rtl? (boolean (and target (instance? js/HTMLElement target) (dom/is-rtl? target)))
                    step (when-not mod? (.step-of this ev-key rtl?))]
                (cond
                  (some? step)
                  (let [_ (.preventDefault event)
                        idx (index-of (:order cur) (first (:keys cur)))
                        cnt (inc (- (count (:order cur)) (count (:keys cur))))
                        off? (and (number? step) (> (js/Math.abs step) 1)
                                  (or (< (+ idx step) 0) (>= (+ idx step) cnt)))]
                    (when-not off?
                      (.move-to! this (math/move-index idx step cnt false))))

                  (or (= ev-key " ") (= ev-key "Enter"))
                  (do (.preventDefault event) (.drop! dm :move-key event))

                  (= ev-key "Escape")
                  (do (.preventDefault event) (.stopPropagation event) (.cancel! dm true)))
                true)))))))

  (drop! [_ event] (.drop! dm :move-key event))
  (cancel! [_] (.cancel! dm true))

  (move! [this k idx]
    (let [ord (vec (.value dm))]
      (if-not (some #(= % k) ord)
        false
        (let [next-ord (moved-to ord k idx)]
          (if (= next-ord ord)
            false
            (dnd/keeping-focus
              #(.element-for this k)
              (fn []
                (if-not (set-fn next-ord {:reason :imperative})
                  false
                  (do
                    (.say! this :drop k next-ord 1)
                    true))))))))))

(defn create-reorder
  "Creates a `ReorderBehavior` for pointer & keyboard list/grid reordering.
   Options:
     :key         - state key holding ordered vector of item keys (default :order)
     :draft       - state key holding active reorder draft (default :reorder-draft)
     :set         - (fn [next-order details] bool) commits the reordered vector
     :orientation - optional (fn [] :vertical | :horizontal | :grid) (default :vertical)
     :disabled?   - optional (fn [item-entry] bool)
     :group       - optional (fn [key] seq-of-keys) for multi-item dragging
     :preview?    - when true, floats a Top-Layer drag preview clone + auto-scroll
     :auto-scroll - false to disable auto-scroll, or opts map for `dnd/create-auto-scroll`
     :label       - optional (fn [key] string)
     :message     - optional (fn [{:keys [type key label count position total]}] string)"
  [ctx opts]
  (ReorderBehavior. ctx opts))

(defn reorder-bind [^ReorderBehavior r el part] (.bind r el part))
(defn reorder-order [^ReorderBehavior r state] (.order r state))
(defn reorder-moving? [^ReorderBehavior r state k] (.moving? r state k))
(defn reorder-dragging? [^ReorderBehavior r state k] (.dragging? r state k))
(defn reorder-keydown! [^ReorderBehavior r event k] (.keydown! r event k))
(defn reorder-pointerdown! [^ReorderBehavior r event k] (.pointerdown! r event k))
(defn reorder-grab! [^ReorderBehavior r k] (.grab! r k false))
(defn reorder-move-to! [^ReorderBehavior r idx] (.move-to! r idx))
(defn reorder-drop!
  ([^ReorderBehavior r] (.drop! r nil))
  ([^ReorderBehavior r event] (.drop! r event)))
(defn reorder-cancel! [^ReorderBehavior r] (.cancel! r))
(defn reorder-move! [^ReorderBehavior r k idx] (.move! r k idx))
