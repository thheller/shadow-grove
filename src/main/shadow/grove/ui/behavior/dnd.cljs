(ns shadow.grove.ui.behavior.dnd
  "Shared drag-and-drop building blocks: edge auto-scrolling, floating drag previews,
   controlled-value draft settling, and draft-move coordination.

   Exports:
   - `settle-draft`: alias to `store/settle-draft`.
   - Auto-scroll: `(create-auto-scroll opts?)` (`:edge` 48, `:speed` 18, `:ignore`, `:on-scroll`),
     `auto-scroll-update!` [as x y], `auto-scroll-stop!` [as], `edge-scroll-velocity`.
   - Drag preview: `(bind-drag-preview! el {:keys [x y]})` -> `DragPreview`,
     `preview-el` [dp], `preview-move!` [dp x y], `preview-remove!` [dp].
   - Draft move coordinator: `(create-draft-move opts)` (`:store :draft :value :shown
     :same? :rebase :commit :say :element :on-destroy`) used by reorder/transfer behaviors.

   Usage (standalone preview + auto-scroll inside pointer drag):
     (let [dp (dnd/bind-drag-preview! el {:x start-x :y start-y})
           sc (dnd/create-auto-scroll {:ignore #(dnd/preview-el dp)})]
       ;; on move: (dnd/preview-move! dp x y) (dnd/auto-scroll-update! sc x y)
       ;; on end:  (dnd/auto-scroll-stop! sc) (dnd/preview-remove! dp))"
  (:require
    [shadow.cljs.modern :as modern]
    [shadow.grove.ui.behavior.focus :as focus]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.store :as store]))

(def settle-draft
  "Alias to `shadow.grove.ui.store/settle-draft`."
  store/settle-draft)

;; ============================================================================
;; 1. Edge Auto-Scroll
;; ============================================================================

(def ^:private scroll-overflow-re #"auto|scroll|overlay")

(defn- scrollable-axis? [^js el axis]
  (let [^js cs (js/getComputedStyle el)
        ov (if (= axis :x) (.-overflowX cs) (.-overflowY cs))]
    (boolean
      (and (re-find scroll-overflow-re (or ov ""))
           (if (= axis :x)
             (> (.-scrollWidth el) (.-clientWidth el))
             (> (.-scrollHeight el) (.-clientHeight el)))))))

(defn edge-scroll-velocity
  "Computes scroll speed (px/frame) near `[start, end]` edges within `edge` px band."
  [at start end edge speed]
  (let [at (double at)
        start (double start)
        end (double end)
        speed (double speed)
        band (min (double edge) (/ (- end start) 3.0))]
    (cond
      (<= band 0.0) 0.0
      (< at (+ start band)) (* (- speed) (min 1.0 (/ (- (+ start band) at) band)))
      (> at (- end band)) (* speed (min 1.0 (/ (- at (- end band)) band)))
      :else 0.0)))

(modern/defclass AutoScroll
  (field edge 48)
  (field speed 18)
  (field ignore-fn)
  (field on-scroll-fn)
  (field point nil)
  (field ^number frame 0)

  (constructor [_ opts]
    (let [o (or opts {})
          e (if (number? (:edge o)) (:edge o) 48)
          sp (if (number? (:speed o)) (:speed o) 18)]
      (set! edge e)
      (set! speed sp)
      (set! ignore-fn (:ignore o))
      (set! on-scroll-fn (:on-scroll o))
      (set! point nil)
      (set! frame 0)))

  Object
  (tick! [this]
    (set! frame 0)
    (when (and point (exists? js/document))
      (let [px (:x point)
            py (:y point)
            ^js ignored (when (fn? ignore-fn) (ignore-fn))
            hits (if (fn? (.-elementsFromPoint js/document))
                   (.elementsFromPoint js/document px py)
                   #js [])
            start-el (loop [i 0
                            n (.-length hits)]
                       (when (< i n)
                         (let [^js h (aget hits i)]
                           (if (and ignored (.contains ignored h))
                             (recur (inc i) n)
                             h))))
            [done-x? done-y? moved?]
            (loop [^js el start-el
                   dx? false
                   dy? false
                   mv? false]
              (if (or (nil? el) (and dx? dy?))
                [dx? dy? mv?]
                (let [^js rect (.getBoundingClientRect el)
                      [dx1 mv1]
                      (if (and (not dx?) (scrollable-axis? el :x))
                        (let [v (edge-scroll-velocity px (.-left rect) (.-right rect) edge speed)]
                          (if (not (zero? v))
                            (let [before (.-scrollLeft el)]
                              (set! (.-scrollLeft el) (+ before v))
                              (if (not= (.-scrollLeft el) before)
                                [true true]
                                [dx? mv?]))
                            [dx? mv?]))
                        [dx? mv?])
                      [dy1 mv2]
                      (if (and (not dy?) (scrollable-axis? el :y))
                        (let [v (edge-scroll-velocity py (.-top rect) (.-bottom rect) edge speed)]
                          (if (not (zero? v))
                            (let [before (.-scrollTop el)]
                              (set! (.-scrollTop el) (+ before v))
                              (if (not= (.-scrollTop el) before)
                                [true true]
                                [dy? mv1]))
                            [dy? mv1]))
                        [dy? mv1])]
                  (recur (.-parentElement el) dx1 dy1 mv2))))
            ^js view (.-defaultView js/document)
            moved-final? (if (and view (not done-y?))
                           (let [v (edge-scroll-velocity py 0 (.-innerHeight view) edge speed)]
                             (if (not (zero? v))
                               (let [before (.-scrollY view)]
                                 (.scrollBy view 0 v)
                                 (or moved? (not= (.-scrollY view) before)))
                               moved?))
                           moved?)]
        (when moved-final?
          (when (fn? on-scroll-fn)
            (on-scroll-fn))
          (set! frame (js/requestAnimationFrame #(.tick! this)))))))

  (update! [this x y]
    (set! point {:x (double x) :y (double y)})
    (when (zero? frame)
      (set! frame (js/requestAnimationFrame #(.tick! this)))))

  (stop! [_]
    (set! point nil)
    (when (pos? frame)
      (js/cancelAnimationFrame frame)
      (set! frame 0))))

(defn create-auto-scroll
  "Creates an `AutoScroll` controller that smoothly scrolls the nearest scrollable ancestor
   or window when the pointer nears an edge.
   Options:
     :edge      - hot zone width in px (default 48)
     :speed     - max scroll speed in px/frame (default 18)
     :ignore    - optional (fn [] el) element to ignore under pointer (e.g. drag preview)
     :on-scroll - optional (fn []) called after each scroll frame"
  ([] (create-auto-scroll nil))
  ([opts] (AutoScroll. opts)))

(defn auto-scroll-update! [^AutoScroll as x y] (.update! as x y))
(defn auto-scroll-stop! [^AutoScroll as] (.stop! as))

;; ============================================================================
;; 2. Floating Drag Preview
;; ============================================================================

(def ^:private preview-kept-props
  ["color" "font-family" "font-size" "font-style" "font-weight" "letter-spacing"
   "line-height" "text-align" "text-transform" "direction" "background-color"
   "padding-top" "border-top-width" "border-top-style" "border-top-color"
   "padding-right" "border-right-width" "border-right-style" "border-right-color"
   "padding-bottom" "border-bottom-width" "border-bottom-style" "border-bottom-color"
   "padding-left" "border-left-width" "border-left-style" "border-left-color"
   "border-top-left-radius" "border-top-right-radius"
   "border-bottom-right-radius" "border-bottom-left-radius"])

(def ^:private grouped-selector "input[type=radio][name], details[name]")

(modern/defclass DragPreview
  (field el)
  (field from-x 0.0)
  (field from-y 0.0)

  (constructor [_ copy fx fy]
    (set! el copy)
    (set! from-x (double fx))
    (set! from-y (double fy)))

  Object
  (move! [_ x y]
    (set! (.. el -style -translate)
      (str (- (double x) from-x) "px " (- (double y) from-y) "px")))

  (remove! [_]
    (.remove el)))

(defn bind-drag-preview!
  "Creates an inert visual clone of `el` positioned above the page (in Top Layer when supported)
   that tracks pointer deltas from `{:x :y}`."
  [^js el {:keys [x y]}]
  (let [^js doc (.-ownerDocument el)
        ^js rect (.getBoundingClientRect el)
        ^js computed (js/getComputedStyle el)
        ^js copy (.cloneNode el true)]
    (.removeAttribute copy "id")
    (doseq [^js node (js/Array.from (.querySelectorAll copy "[id]"))]
      (.removeAttribute node "id"))
    (when (.matches copy grouped-selector)
      (.removeAttribute copy "name"))
    (doseq [^js node (js/Array.from (.querySelectorAll copy grouped-selector))]
      (.removeAttribute node "name"))
    (.setAttribute copy "aria-hidden" "true")
    (.setAttribute copy "data-drag-preview" "")
    (.removeAttribute copy "tabindex")
    (set! (.-inert copy) true)
    (let [^js st (.-style copy)]
      (doseq [prop preview-kept-props]
        (.setProperty st prop (.getPropertyValue computed prop)))
      (set! (.-position st) "fixed")
      (set! (.-inset st) "auto")
      (set! (.-left st) (str (.-left rect) "px"))
      (set! (.-top st) (str (.-top rect) "px"))
      (set! (.-width st) (str (.-width rect) "px"))
      (set! (.-height st) (str (.-height rect) "px"))
      (set! (.-margin st) "0")
      (set! (.-boxSizing st) "border-box")
      (set! (.-overflow st) "visible")
      (set! (.-pointerEvents st) "none")
      (set! (.-zIndex st) "2147483647")
      (set! (.-translate st) "none"))
    (.append (.-body doc) copy)
    (when (dom/supports-top-layer?)
      (.setAttribute copy "popover" "manual")
      (try (.showPopover copy) (catch :default _)))
    (DragPreview. copy x y)))

(defn preview-el [^DragPreview dp] (.-el dp))
(defn preview-move! [^DragPreview dp x y] (.move! dp x y))
(defn preview-remove! [^DragPreview dp] (.remove! dp))

;; ============================================================================
;; 3. Shared Draft Move Coordinator
;; ============================================================================

(modern/defclass DraftMove
  (field store)
  (field draft-key)
  (field value-key)
  (field shown-fn)
  (field same-fn)
  (field rebase-fn)
  (field commit-fn)
  (field say-fn)
  (field element-fn)
  (field ^boolean held? false)
  (field ^boolean moved? false)
  (field grabbed-at nil)
  (field unsub-derive nil)

  (constructor [this opts]
    (set! store (:store opts))
    (set! draft-key (:draft opts))
    (set! value-key (:value opts))
    (set! shown-fn (:shown opts))
    (set! same-fn (or (:same? opts) =))
    (set! rebase-fn (:rebase opts))
    (set! commit-fn (:commit opts))
    (set! say-fn (:say opts))
    (set! element-fn (:element opts))
    (set! held? false)
    (set! moved? false)
    (set! grabbed-at nil)
    (let [unsub (store/derive-state! (:store opts)
                  (fn [st]
                    (let [cur (get st draft-key)]
                      (when (and cur held?)
                        (let [next-d (rebase-fn cur (get st value-key) moved?)]
                          (when-not (and next-d (same-fn (shown-fn next-d) (shown-fn cur)))
                            {draft-key next-d}))))))]
      (set! unsub-derive unsub)
      (when-let [on-destroy (:on-destroy opts)]
        (on-destroy unsub))))

  Object
  (draft [_] (get (store/store-get store) draft-key))
  (value [_] (get (store/store-get store) value-key))

  (focus-index-in [_ k]
    (when-let [^js item (element-fn k)]
      (let [^js doc (.-ownerDocument item)
            ^js active (when doc (.-activeElement doc))]
        (when (and active (.contains item active))
          (let [^js nodes (.querySelectorAll item dom/tabbable-selector)
                n (.-length nodes)]
            (loop [i 0]
              (cond
                (= i n) -1
                (identical? (aget nodes i) active) i
                :else (recur (inc i)))))))))

  (set-draft! [this next-d]
    (let [cur (.draft this)]
      (when (and next-d (nil? cur))
        (set! grabbed-at (.focus-index-in this (:key next-d))))
      (set! moved? (boolean (and next-d cur)))
      (set! held? (boolean next-d))
      (store/store-set! store {draft-key next-d})))

  (focus-later! [this k]
    (let [at (or (.focus-index-in this k) grabbed-at -1)]
      (focus/keep-focus!
        (fn []
          (when-let [^js item (element-fn k)]
            (if (>= at 0)
              (let [^js nodes (.querySelectorAll item dom/tabbable-selector)]
                (or (aget nodes at) item))
              item))))))

  (drop! [this reason event]
    (when-let [cur (.draft this)]
      (set! held? false)
      (let [before (.value this)
            shown-v (shown-fn cur)
            changed? (not (same-fn shown-v before))]
        (if (and changed? (not (commit-fn cur {:reason reason :event event})))
          (do
            (.set-draft! this nil)
            (when say-fn (say-fn :cancel cur (.value this))))
          (do
            (when say-fn (say-fn :drop cur shown-v))
            (if-not changed?
              (.set-draft! this nil)
              (store/settle-draft store #(.value this) before
                (fn []
                  (when (= (:key (.draft this)) (:key cur))
                    (.set-draft! this nil)))))))
        (when-not (:pointer? cur)
          (.focus-later! this (:key cur))))))

  (cancel! [this refocus?]
    (when-let [cur (.draft this)]
      (.set-draft! this nil)
      (when say-fn (say-fn :cancel cur (.value this)))
      (when (and (not (:pointer? cur)) refocus?)
        (.focus-later! this (:key cur))))))

(defn create-draft-move
  "Internal shared coordinator for keyboard/pointer draft moves (used by `reorder`, `tree-reorder`, `transfer`)."
  [opts]
  (DraftMove. opts))
