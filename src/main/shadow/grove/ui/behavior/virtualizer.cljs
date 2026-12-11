(ns shadow.grove.ui.behavior.virtualizer
  "Variable-size row/item virtualizer with binary-search windowing, ResizeObserver
   auto-measurement, above-viewport scroll anchoring, infinite-scroll `:on-end`, and `:keep`.

   Public API:
     (create-virtualizer opts) -> Virtualizer
       opts: :count, :estimate, :key (`#(str %)`), :overscan (4), :horizontal? (false),
             :scroll-margin (0), :keep, :on-end, :end-threshold (10)
     (virtual-items v) -> [{:index :key :start :size} ...]
     (virtual-size v) -> total px
     (virtual-subscribe v listener) -> unsub-fn
     (virtual-connect v el) -> disconnect-fn
     (virtual-measure v idx el) -> unmeasure-fn
     (virtual-scroll-to-index! v idx & [{:keys [align behavior]}]) ; align: :auto|:start|:end|:center
     (virtual-refresh! v) (virtual-reset! v) (virtual-destroy! v) (virtual-set-viewport! v offset viewport)
   - `Virtualizer` implements `IDeref` (`{:items ... :size ...}`), `IWatchable` (`sg/watch`),
     `IRefDestroy` (disconnects scroller and resize observers on unmount), and `p/IElementBind`
     for `:ui/bind virt` (and `:ui/bind [virtualizer/bind-measure virt idx]` on rows).

   Usage in a `defc` (via `:ui/bind`) or `store/define-primitive`:
     (ref virt (virtualizer/create-virtualizer {:count #(count items) :estimate (constantly 40)}))
     (bind {:keys [items size]} (sg/watch virt))
     ;; [:div {:ui/bind virt} [:div {:style {:height (str size \"px\")}} ... [:div {:ui/bind [virtualizer/bind-measure virt idx]}]]]"
  (:require
    [shadow.cljs.modern :as modern]
    [shadow.grove.protocols :as gp]
    [shadow.grove.ui.math :as math]
    [shadow.grove.ui.protocols :as p]))

(modern/defclass Virtualizer
  (field count-fn)
  (field estimate-fn)
  (field key-fn)
  (field overscan 4)
  (field horizontal? false)
  (field scroll-margin 0)
  (field keep-fn)
  (field on-end-fn)
  (field end-threshold 10)
  (field sizes)
  (field listeners)
  (field watches {})
  (field active-disconnect nil)
  (field scroller nil)
  (field ^number offset 0.0)
  (field ^number viewport 0.0)
  (field starts)
  (field ^boolean dirty? true)
  (field snapshot [])
  (field ^number total 0.0)
  (field ^number ended-at -1)
  (field measured)
  (field resizes nil)
  (field resized-els)
  (field ^number resize-frame 0)
  (field ^boolean scrolled? false)
  (field ^boolean landed? false)
  (field aimed nil)
  (field elements)

  (constructor [_ opts]
    (set! count-fn (:count opts))
    (set! estimate-fn (:estimate opts))
    (set! key-fn (or (:key opts) (fn [i] (str i))))
    (set! overscan (if (number? (:overscan opts)) (:overscan opts) 4))
    (set! horizontal? (boolean (:horizontal? opts)))
    (set! scroll-margin (double (or (:scroll-margin opts) 0)))
    (set! keep-fn (:keep opts))
    (set! on-end-fn (:on-end opts))
    (set! end-threshold (if (number? (:end-threshold opts)) (:end-threshold opts) 10))
    (set! sizes {})
    (set! listeners (js/Set.))
    (set! watches {})
    (set! active-disconnect nil)
    (set! scroller nil)
    (set! offset 0.0)
    (set! viewport 0.0)
    (set! starts #js [])
    (set! dirty? true)
    (set! snapshot [])
    (set! total 0.0)
    (set! ended-at -1)
    (set! measured (js/Map.))
    (set! resizes nil)
    (set! resized-els (js/Set.))
    (set! resize-frame 0)
    (set! scrolled? false)
    (set! landed? false)
    (set! aimed nil)
    (set! elements (js/Map.)))

  cljs.core/IDeref
  (-deref [this]
    {:items (.items this)
     :size (.size this)})

  cljs.core/IWatchable
  (-notify-watches [this _oldval _newval]
    this)
  (-add-watch [this k f]
    (when-let [old-unsub (get watches k)]
      (old-unsub))
    (let [prev-ref (volatile! (-deref this))
          unsub (.subscribe this
                  (fn []
                    (let [prev @prev-ref
                          nxt (-deref this)]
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
    (.destroy! this))

  p/IElementBind
  (-bind-element! [this el _env]
    (.connect this el))

  Object
  (size-of [_ idx]
    (let [k (key-fn idx)
          hit (get sizes k)]
      (if (some? hit) hit (double (estimate-fn idx)))))

  (layout! [this]
    (let [cnt (int (count-fn))]
      (when (or dirty? (not= (.-length starts) cnt))
        (set! dirty? false)
        (let [arr (js/Array. cnt)]
          (loop [i 0
                 at 0.0]
            (if (= i cnt)
              (do
                (set! starts arr)
                (set! total at))
              (do
                (aset arr i at)
                (recur (inc i) (+ at (.size-of this i))))))))))

  (row-at [this at]
    (let [n (.-length starts)]
      (if (<= n 1)
        0
        (loop [lo 0
               hi (dec n)]
          (if (< lo hi)
            (let [mid (unsigned-bit-shift-right (+ lo hi) 1)]
              (if (<= (+ (aget starts mid) (.size-of this mid)) at)
                (recur (inc mid) hi)
                (recur lo mid)))
            (max 0 lo))))))

  (compute! [this]
    (.layout! this)
    (let [cnt (.-length starts)
          idx-set (volatile! #{})]
      (when (pos? cnt)
        (let [from (.row-at this (max 0.0 (- offset scroll-margin)))
              end (+ (- offset scroll-margin) viewport)
              to (loop [t from]
                   (if (and (< t (dec cnt)) (< (+ (aget starts t) (.size-of this t)) end))
                     (recur (inc t))
                     t))
              _ (cond
                  (and scrolled? (some? aimed))
                  (do
                    (set! landed? false)
                    (when (< (js/Math.abs (- offset aimed)) 1.0)
                      (set! aimed nil)))

                  scrolled?
                  (set! landed?
                    (loop [i from]
                      (cond
                        (> i to) true
                        (contains? sizes (key-fn i)) false
                        :else (recur (inc i))))))
              win-from (max 0 (- from overscan))
              win-to (min (dec cnt) (+ to overscan))]
          (set! scrolled? false)
          (loop [i win-from]
            (when (<= i win-to)
              (vswap! idx-set conj i)
              (recur (inc i))))
          (when (fn? keep-fn)
            (doseq [ki (keep-fn)]
              (when (and (number? ki) (>= ki 0) (< ki cnt))
                (vswap! idx-set conj (int ki)))))
          (when (and (fn? on-end-fn)
                     (>= to (- (dec cnt) end-threshold))
                     (not= ended-at cnt))
            (set! ended-at cnt)
            (js/queueMicrotask #(on-end-fn)))))
      (let [next-snap (mapv (fn [idx]
                              {:index idx
                               :key (key-fn idx)
                               :start (aget starts idx)
                               :size (.size-of this idx)})
                            (sort @idx-set))]
        (if (= next-snap snapshot)
          false
          (do
            (set! snapshot next-snap)
            true)))))

  (notify! [_]
    (doseq [l (js/Array.from listeners)]
      (l)))

  (update! [this]
    (when (.compute! this)
      (.notify! this)))

  (read-scroller! [_]
    (when scroller
      (let [next-off (double (if horizontal? (.-scrollLeft ^js scroller) (.-scrollTop ^js scroller)))]
        (when (not= next-off offset)
          (set! scrolled? true))
        (set! offset next-off)
        (set! viewport (double (if horizontal? (.-clientWidth ^js scroller) (.-clientHeight ^js scroller)))))))

  (record-el! [this ^js el]
    (let [idx (.get measured el)]
      (when (and (some? idx) (.-isConnected el))
        (let [^js r (.getBoundingClientRect el)
              sz (double (if horizontal? (.-width r) (.-height r)))
              k (key-fn idx)]
          (when (and (pos? sz) (not= (get sizes k) sz))
            (.layout! this)
            (let [;; Skip scroll correction for first-time measurements right after a scrollbar jump
                  above? (and (some? scroller)
                              (< (+ (or (aget starts idx) 0.0) scroll-margin) offset)
                              (not (and landed? (not (contains? sizes k)))))
                  delta (- sz (.size-of this idx))]
              (set! sizes (assoc sizes k sz))
              (when (< idx (.-length starts))
                (loop [i (inc idx)]
                  (when (< i (.-length starts))
                    (aset starts i (+ (aget starts i) delta))
                    (recur (inc i))))
                (set! total (+ total delta)))
              (when (and above? scroller)
                (if horizontal?
                  (set! (.-scrollLeft ^js scroller) (+ (.-scrollLeft ^js scroller) delta))
                  (set! (.-scrollTop ^js scroller) (+ (.-scrollTop ^js scroller) delta)))
                (.read-scroller! this)
                (set! scrolled? false))
              (.update! this)))))))

  (items [this]
    (.compute! this)
    snapshot)

  (size [this]
    (.layout! this)
    total)

  (subscribe [_ listener]
    (.add listeners listener)
    (fn [] (.delete listeners listener)))

  (connect [this ^js el]
    (when active-disconnect
      (active-disconnect))
    (set! scroller el)
    (let [on-scroll (fn [_]
                      (.read-scroller! this)
                      (.update! this))
          end-aim (fn [_] (set! aimed nil))
          ^js view (.-defaultView (.-ownerDocument el))
          ^js ro (when (and view (.-ResizeObserver view))
                   (let [r (js/ResizeObserver. (fn [_] (on-scroll nil)))]
                     (.observe r el)
                     r))]
      (.addEventListener el "scroll" on-scroll #js {:passive true})
      (doseq [ev-t ["pointerdown" "keydown" "wheel" "scrollend"]]
        (.addEventListener el ev-t end-aim #js {:capture true :passive true}))
      (on-scroll nil)
      (let [done? (volatile! false)
            cleanup-fn (fn cleanup-fn []
                         (when-not @done?
                           (vreset! done? true)
                           (.removeEventListener el "scroll" on-scroll)
                           (doseq [ev-t ["pointerdown" "keydown" "wheel" "scrollend"]]
                             (.removeEventListener el ev-t end-aim #js {:capture true}))
                           (when ro (.disconnect ro))
                           (when (identical? scroller el)
                             (set! scroller nil))
                           (when (identical? active-disconnect cleanup-fn)
                             (set! active-disconnect nil))))]
        (set! active-disconnect cleanup-fn)
        cleanup-fn)))

  (measure [this idx ^js el]
    (if-not el
      (fn [])
      (let [first? (not (.has measured el))
            before (.get measured el)]
        (when (and (some? before) (not= before idx) (identical? (.get elements before) el))
          (.delete elements before))
        (.set measured el idx)
        (.set elements idx el)
        (when first?
          (let [^js view (.-defaultView (.-ownerDocument el))]
            (when (and (nil? resizes) view (.-ResizeObserver view))
              (set! resizes
                (js/ResizeObserver.
                  (fn [^js entries]
                    ;; Defer row resize writes to the next animation frame so WebKit never reports a ResizeObserver loop
                    (doseq [^js entry (js/Array.from entries)]
                      (.add resized-els (.-target entry)))
                    (when (zero? resize-frame)
                      (set! resize-frame
                        (.requestAnimationFrame view
                          (fn []
                            (set! resize-frame 0)
                            (let [rows (js/Array.from resized-els)]
                              (.clear resized-els)
                              (doseq [^js row rows]
                                (.record-el! this row)))))))))))
            (when resizes
              (.observe resizes el))))
        (.record-el! this el)
        (fn []
          (.delete resized-els el)
          (let [shown (.get measured el)]
            (.delete measured el)
            (when (and (some? shown) (identical? (.get elements shown) el))
              (.delete elements shown))
            (when resizes
              (.unobserve resizes el)
              (when (zero? (.-size measured))
                (.disconnect ^js resizes)
                (set! resizes nil))))))))

  (destroy! [_]
    (when active-disconnect
      (active-disconnect))
    (when (and (pos? resize-frame) (exists? js/cancelAnimationFrame))
      (js/cancelAnimationFrame resize-frame)
      (set! resize-frame 0))
    (.clear resized-els)
    (when resizes
      (.disconnect ^js resizes)
      (set! resizes nil))
    (.clear measured)
    (.clear elements)
    (doseq [[_ unsub] watches]
      (unsub))
    (set! watches {})
    (.clear listeners))

  (scroll-to-index! [this idx {:keys [align behavior] :or {align :auto}}]
    (.layout! this)
    (when (and scroller (>= idx 0) (< idx (.-length starts)))
      (.read-scroller! this)
      (let [st (+ (aget starts idx) scroll-margin)
            sz (.size-of this idx)
            to (case align
                 :start (- st scroll-margin)
                 :end (- (+ st sz) viewport)
                 :center (- (+ st (/ sz 2.0)) (/ (+ viewport scroll-margin) 2.0))
                 (cond
                   (< st (+ offset scroll-margin)) (- st scroll-margin)
                   (> (+ st sz) (+ offset viewport)) (- (+ st sz) viewport)
                   :else offset))
            max-end (max 0.0 (- (if horizontal? (.-scrollWidth ^js scroller) (.-scrollHeight ^js scroller))
                                (if horizontal? (.-clientWidth ^js scroller) (.-clientHeight ^js scroller))))
            target (math/clamp to 0.0 max-end)]
        (when (not= target offset)
          (let [opts #js {}
                ^js view (.-defaultView (.-ownerDocument ^js scroller))
                smooth? (or (= behavior :smooth)
                            (and (not= behavior :instant)
                                 view
                                 (= "smooth" (.-scrollBehavior (.getComputedStyle view scroller)))))]
            (aset opts (if horizontal? "left" "top") target)
            (when behavior (aset opts "behavior" (name behavior)))
            (.scrollTo ^js scroller opts)
            (.read-scroller! this)
            (set! scrolled? false)
            (set! landed? false)
            (set! aimed (when (and smooth? (>= (js/Math.abs (- offset target)) 1.0)) target))
            (.update! this))))))

  (refresh! [this]
    (set! dirty? true)
    (.read-scroller! this)
    (.update! this))

  (reset! [this]
    (set! sizes {})
    (.refresh! this))

  (set-viewport! [this next-offset next-viewport]
    (set! offset (double next-offset))
    (set! viewport (double next-viewport))
    (.update! this)))

(defn create-virtualizer
  "Creates a `Virtualizer` calculating which rows/items to render and where to place them.
   Options:
     :count         - (fn [] int) total item count
     :estimate      - (fn [index] num) estimated item height (or width if `:horizontal?`)
     :key           - optional (fn [index] key) stable item key (default `(str index)`)
     :overscan      - extra items rendered beyond viewport edges (default 4)
     :horizontal?   - virtualize horizontally (default false)
     :scroll-margin - offset before item 0 in scroll container (default 0)
     :keep          - optional (fn [] [indices ...]) indices always kept mounted (e.g. focused row)
     :on-end        - optional (fn []) invoked when scrolling within `:end-threshold` of end
     :end-threshold - items from end before firing `:on-end` (default 10)"
  [opts]
  (Virtualizer. opts))

(defn virtual-items [^Virtualizer v] (.items v))
(defn virtual-size [^Virtualizer v] (.size v))
(defn virtual-subscribe [^Virtualizer v listener] (.subscribe v listener))
(defn virtual-connect [^Virtualizer v el] (.connect v el))
(defn virtual-measure [^Virtualizer v idx el] (.measure v idx el))
(defn bind-measure
  "Element-first wrapper around `virtual-measure` for `:ui/bind [virtualizer/bind-measure virt idx]`."
  [el ^Virtualizer v idx]
  (.measure v idx el))
(defn virtual-scroll-to-index!
  ([^Virtualizer v idx] (.scroll-to-index! v idx nil))
  ([^Virtualizer v idx opts] (.scroll-to-index! v idx opts)))
(defn virtual-refresh! [^Virtualizer v] (.refresh! v))
(defn virtual-reset! [^Virtualizer v] (.reset! v))
(defn virtual-destroy! [^Virtualizer v] (.destroy! v))
(defn virtual-set-viewport!
  "Sets offset & viewport programmatically (useful in headless/Node tests)."
  [^Virtualizer v offset viewport]
  (.set-viewport! v offset viewport))
