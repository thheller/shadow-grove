(ns shadow.grove.ui.behavior.selection
  "Spatial rubber-band lasso selection and 2D spreadsheet cell-range selection with TSV copy/paste.

   Public API:
     Lasso: (create-lasso ctx opts) -> LassoBehavior
       opts: :slot (:item), :draft (:lasso), :selected, :set, :selectable?, :message
       (lasso-pointerdown! lasso ev surface) (lasso-touches? lasso st k) (lasso-style lasso st)
       (rects-touch? a b)
     Cell Range: (create-cell-range ctx opts) -> CellRange
       opts: :key (:range), :grid (`focus/GridFocus`), :rows, :cols, :set, :reveal, :message
       (range-bind cr el cell) (range-keydown! cr ev) (range-pointerdown! cr ev cell)
       (range-cell-attrs cr st cell) (range-bounds-of cr st) (range-contains? cr st cell)
       (range-select! cr rng & [details]) (range-select-all! cr & [details])
       (range-select-rows! cr from & [to details]) (range-select-columns! cr from & [to details])
       (range-text cr st read-fn) (range-bounds rng) (cell-range-message b)
       by-cell-range (`:selects` matcher) (cells->text rows) (text->cells text)

   Usage in `store/define-primitive`:
     :live #{:lasso}
     :api (fn [ctx] (selection/create-lasso ctx {:slot :item :set #(...)}))
     :slots {:surface {:on {:pointerdown (fn [ev {:keys [api el]}]
                                           (selection/lasso-pointerdown! api ev el))}}
             :overlay {:style (fn [st {:keys [api]}] (selection/lasso-style api st))}}"
  (:require
    [clojure.string :as str]
    [shadow.cljs.modern :as modern]
    [shadow.grove.ui.behavior.dnd :as dnd]
    [shadow.grove.ui.behavior.focus :as focus]
    [shadow.grove.ui.behavior.pointer :as pointer]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.math :as math]
    [shadow.grove.ui.store :as store]))

;; ============================================================================
;; 1. Spatial Lasso Selection
;; ============================================================================

(defn rects-touch? [a b]
  (and (< (:left a) (:right b))
       (> (:right a) (:left b))
       (< (:top a) (:bottom b))
       (> (:bottom a) (:top b))))

(modern/defclass LassoBehavior
  (field ctx)
  (field store)
  (field slot)
  (field draft-key)
  (field selected-fn)
  (field set-fn)
  (field selectable-fn)
  (field message-fn)
  (field ^pointer/DragSession drags)

  (constructor [_ init-ctx opts]
    (set! ctx init-ctx)
    (set! store (:store init-ctx))
    (set! slot (or (:slot opts) :item))
    (set! draft-key (or (:draft opts) :lasso))
    (set! selected-fn (or (:selected opts) (constantly [])))
    (set! set-fn (:set opts))
    (set! selectable-fn (:selectable? opts))
    (set! message-fn (:message opts))
    (set! drags (pointer/create-drag-session (:on-destroy init-ctx))))

  Object
  (set-draft! [_ d]
    (store/store-set! store {draft-key d}))

  (pointerdown! [this ^js event ^js surface]
    (when (and surface (.accepts? drags event))
      (let [^js box (.getBoundingClientRect surface)
            bl (.-left box)
            bt (.-top box)
            x0 (- (.-clientX event) bl)
            y0 (- (.-clientY event) bt)
            base (if (.-shiftKey event) (vec (selected-fn)) [])
            items (into []
                    (keep (fn [{:keys [key ^js el]}]
                            (when (or (nil? selectable-fn) (selectable-fn key))
                              (let [^js r (.getBoundingClientRect el)]
                                {:key key
                                 :rect {:left (- (.-left r) bl)
                                        :top (- (.-top r) bt)
                                        :right (- (.-right r) bl)
                                        :bottom (- (.-bottom r) bt)}}))))
                    (dom/elements-in-order ctx slot))]
        (.start! drags surface event
          {:threshold pointer/drag-threshold
           :cancel-on-escape? true
           :on-move (fn [{:keys [x y]}]
                      (let [x1 (- x bl)
                            y1 (- y bt)
                            rect {:left (min x0 x1)
                                  :top (min y0 y1)
                                  :right (max x0 x1)
                                  :bottom (max y0 y1)}
                            hit (into []
                                  (keep (fn [item]
                                          (when (rects-touch? rect (:rect item))
                                            (:key item))))
                                  items)
                            merged (into [] (distinct) (concat base hit))]
                        (.set-draft! this (assoc rect :keys merged))))
           :on-end (fn [end-ev canceled?]
                     (let [d (get (store/store-get store) draft-key)]
                       (.set-draft! this nil)
                       (when (and d (not canceled?) (fn? set-fn))
                         (let [ks (:keys d)]
                           (when (set-fn ks {:reason :lasso :event end-ev})
                             (let [n (count ks)
                                   msg (if (fn? message-fn)
                                         (message-fn n)
                                         (str n " " (if (= n 1) "item" "items") " selected."))]
                               (dom/announce! (:env ctx) msg)))))))}))))

  (touches? [_ state k]
    (let [d (get state draft-key)]
      (boolean (and d (some #(= % k) (:keys d))))))

  (style [_ state]
    (if-let [d (get state draft-key)]
      {:position "absolute"
       :pointer-events "none"
       :left (str (:left d) "px")
       :top (str (:top d) "px")
       :width (str (- (:right d) (:left d)) "px")
       :height (str (- (:bottom d) (:top d)) "px")}
      {:display "none"})))

(defn create-lasso
  "Creates a rubber-band `LassoBehavior` selecting items overlapping a pointer-drawn rectangle.
   Options:
     :slot        - item slot keyword (default :item)
     :draft       - live state key storing active rectangle `{:left :top :right :bottom :keys}` (default :lasso)
     :selected    - (fn [] seq) current selection (used when Shift-dragging)
     :set         - (fn [keys details] bool) commits selected keys
     :selectable? - optional (fn [key] bool)
     :message     - optional (fn [count] string) announcement formatter"
  [ctx opts]
  (LassoBehavior. ctx opts))

(defn lasso-pointerdown! [^LassoBehavior lasso event surface] (.pointerdown! lasso event surface))
(defn lasso-touches? [^LassoBehavior lasso state k] (.touches? lasso state k))
(defn lasso-style [^LassoBehavior lasso state] (.style lasso state))

;; ============================================================================
;; 2. 2D Cell Range Selection & TSV Copy/Paste
;; ============================================================================

(defn range-bounds [{:keys [anchor end]}]
  {:top (min (:row anchor) (:row end))
   :left (min (:col anchor) (:col end))
   :bottom (max (:row anchor) (:row end))
   :right (max (:col anchor) (:col end))})

(defn cell-range-message
  "Default screen-reader announcement for a selected cell-range bounds map `{:top :left :bottom :right}`."
  [{:keys [top left bottom right]}]
  (let [rows (inc (- bottom top))
        cols (inc (- right left))]
    (if (= 1 (* rows cols))
      "1 cell selected"
      (str rows " " (if (= rows 1) "row" "rows")
           " by " cols " " (if (= cols 1) "column" "columns") " selected"))))

(defn- add-outside-cells! [acc bounds other]
  (loop [r (:top bounds)
         acc acc]
    (if (> r (:bottom bounds))
      acc
      (let [inside? (and other (>= r (:top other)) (<= r (:bottom other)))
            acc' (loop [c (:left bounds)
                        a acc]
                   (if (> c (:right bounds))
                     a
                     (if (and inside? (>= c (:left other)) (<= c (:right other)))
                       (recur (inc (:right other)) a)
                       (recur (inc c) (conj! a (str r ":" c))))))]
        (recur (inc r) acc')))))

(defn- add-moved-sides! [acc before after]
  (let [add-row (fn [a b at]
                  (loop [c (:left b) a a]
                    (if (> c (:right b)) a (recur (inc c) (conj! a (str at ":" c))))))
        add-col (fn [a b at]
                  (loop [r (:top b) a a]
                    (if (> r (:bottom b)) a (recur (inc r) (conj! a (str r ":" at))))))]
    (cond-> acc
      (not= (:top before) (:top after)) (-> (add-row before (:top before)) (add-row after (:top after)))
      (not= (:bottom before) (:bottom after)) (-> (add-row before (:bottom before)) (add-row after (:bottom after)))
      (not= (:left before) (:left after)) (-> (add-col before (:left before)) (add-col after (:left after)))
      (not= (:right before) (:right after)) (-> (add-col before (:right before)) (add-col after (:right after))))))

(def by-cell-range
  "`:selects` matcher for a cell-range state key `{:anchor {:row :col} :end {:row :col}}`
   notifying only cells entering/leaving the range or whose boundary edges changed."
  {:values (fn [{:keys [props]}] [(str (:row props) ":" (:col props))])
   :moved (fn [prev next-v]
            (let [before (when prev (range-bounds prev))
                  after (when next-v (range-bounds next-v))
                  acc (transient #{})
                  acc (if before (add-outside-cells! acc before after) acc)
                  acc (if after (add-outside-cells! acc after before) acc)
                  acc (if (and before after) (add-moved-sides! acc before after) acc)]
              (persistent! acc)))})

(defn cells->text
  "Formats a 2D vector of string rows into RFC-4180-style TSV (tab-separated, newline rows)."
  [rows]
  (let [quote-cell (fn [v]
                     (let [s (str (or v ""))]
                       (if (re-find #"[\t\n\r\"]" s)
                         (str "\"" (str/replace s "\"" "\"\"") "\"")
                         s)))]
    (->> rows
         (map (fn [row] (str/join "\t" (map quote-cell row))))
         (str/join "\n"))))

(defn text->cells
  "Parses pasted TSV text into a 2D vector of string rows, handling quoted cells and CRLF."
  [^string text]
  (let [s (str (or text ""))
        n (.-length s)]
    (loop [i 0
           rows []
           row []
           cell ""
           quoted? false]
      (if (>= i n)
        (let [all-rows (conj rows (conj row cell))]
          (if (and (> (count all-rows) 1)
                   (= (peek all-rows) [""]))
            (pop all-rows)
            all-rows))
        (let [ch (.charAt s i)]
          (cond
            quoted?
            (cond
              (and (= ch "\"") (< (inc i) n) (= (.charAt s (inc i)) "\""))
              (recur (+ i 2) rows row (str cell "\"") true)

              (= ch "\"")
              (recur (inc i) rows row cell false)

              :else
              (recur (inc i) rows row (str cell ch) true))

            (and (= ch "\"") (empty? cell))
            (recur (inc i) rows row cell true)

            (= ch "\t")
            (recur (inc i) rows (conj row cell) "" false)

            (or (= ch "\n") (= ch "\r"))
            (let [next-i (if (and (= ch "\r") (< (inc i) n) (= (.charAt s (inc i)) "\n"))
                           (+ i 2)
                           (inc i))]
              (recur next-i (conj rows (conj row cell)) [] "" false))

            :else
            (recur (inc i) rows row (str cell ch) false)))))))

(modern/defclass CellRange
  (field env)
  (field store)
  (field state-key)
  (field ^focus/GridFocus grid)
  (field rows-fn)
  (field cols-fn)
  (field set-fn)
  (field reveal-fn)
  (field message-fn)
  (field joined)
  (field ^pointer/DragSession drags)

  (constructor [_ ctx opts]
    (set! env (:env ctx))
    (set! store (:store ctx))
    (set! state-key (or (:key opts) :range))
    (set! grid (:grid opts))
    (set! rows-fn (:rows opts))
    (set! cols-fn (:cols opts))
    (set! set-fn (:set opts))
    (set! reveal-fn (:reveal opts))
    (set! message-fn (:message opts))
    (set! joined (js/WeakSet.))
    (set! drags (pointer/create-drag-session (:on-destroy ctx))))

  Object
  (current [_] (get (store/store-get store) state-key))

  (write-range! [_ rng details]
    (if (fn? set-fn)
      (boolean (set-fn rng details))
      (do
        (store/store-set! store {state-key rng})
        true)))

  (clamp-cell [_ cell]
    {:row (math/clamp (:row cell) 0 (max 0 (dec (rows-fn))))
     :col (math/clamp (:col cell) 0 (max 0 (dec (cols-fn))))})

  (every-cell [_]
    {:anchor {:row 0 :col 0}
     :end {:row (max 0 (dec (rows-fn))) :col (max 0 (dec (cols-fn)))}})

  (say! [this rng]
    (when-let [b (.bounds this {state-key rng})]
      (dom/announce! env ((or message-fn cell-range-message) b))))

  (bounds [_ state]
    (if-let [rng (get state state-key)]
      (range-bounds rng)
      (when-let [act (focus/grid-active grid)]
        {:top (:row act) :left (:col act) :bottom (:row act) :right (:col act)})))

  (contains? [this state cell]
    (let [b (.bounds this state)]
      (boolean
        (and b
             (>= (:row cell) (:top b))
             (<= (:row cell) (:bottom b))
             (>= (:col cell) (:left b))
             (<= (:col cell) (:right b))))))

  (cell-attrs [this state cell]
    (let [rng (get state state-key)
          sel? (boolean (and rng (.contains? this state cell)))]
      (if-not sel?
        {:aria-selected "false"}
        (let [{:keys [top left bottom right]} (range-bounds rng)
              edges (cond-> []
                      (= (:row cell) top) (conj "top")
                      (= (:col cell) right) (conj "right")
                      (= (:row cell) bottom) (conj "bottom")
                      (= (:col cell) left) (conj "left"))]
          {:aria-selected "true"
           :data-selected ""
           :data-range-edge (when (seq edges) (str/join " " edges))}))))

  (select! [this rng details]
    (let [next-r (when rng
                   {:anchor (.clamp-cell this (:anchor rng))
                    :end (.clamp-cell this (:end rng))})
          prev (.current this)]
      (if (= prev next-r)
        false
        (.write-range! this next-r (or details {:reason :imperative})))))

  (select-all! [this details]
    (.select! this (.every-cell this) details))

  (select-rows! [this from-r to-r details]
    (.select! this
      {:anchor {:row from-r :col 0}
       :end {:row (or to-r from-r) :col (max 0 (dec (cols-fn)))}}
      details))

  (select-columns! [this from-c to-c details]
    (.select! this
      {:anchor {:row 0 :col from-c}
       :end {:row (max 0 (dec (rows-fn))) :col (or to-c from-c)}}
      details))

  (bind [_ ^js el cell]
    (.add joined el)
    (let [leave (focus/grid-bind grid el cell)]
      (fn []
        (.delete joined el)
        (leave))))

  (keydown! [this ^js event]
    (if (or (.-defaultPrevented event) (.-altKey event))
      false
      (let [act (or (focus/grid-active grid) {:row 0 :col 0})
            rng (.current this)
            mod? (or (.-ctrlKey event) (.-metaKey event))
            shift? (.-shiftKey event)
            k (.-key event)
            done! (fn [next-r]
                    (.preventDefault event)
                    (when (.select! this next-r {:reason :list-navigation :event event})
                      (.say! this next-r))
                    true)]
        (cond
          (and mod? (not shift?) (= "a" (str/lower-case k)))
          (done! (.every-cell this))

          (and (= k " ") shift? (not mod?))
          (let [{:keys [top bottom]} (if rng (range-bounds rng) {:top (:row act) :bottom (:row act)})]
            (done! {:anchor {:row top :col 0}
                    :end {:row bottom :col (max 0 (dec (cols-fn)))}}))

          (and (= k " ") mod? (not shift?))
          (let [{:keys [left right]} (if rng (range-bounds rng) {:left (:col act) :right (:col act)})]
            (done! {:anchor {:row 0 :col left}
                    :end {:row (max 0 (dec (rows-fn))) :col right}}))

          (and (= k "Escape") (some? rng))
          (done! nil)

          shift?
          (let [target (.-target event)
                rtl? (boolean (and target (instance? js/Element target) (dom/is-rtl? target)))
                end-c (or (:end rng) act)
                last-r (max 0 (dec (rows-fn)))
                last-c (max 0 (dec (cols-fn)))
                far (fn [to edge] (if mod? edge to))
                to (case k
                     "ArrowUp" {:row (far (dec (:row end-c)) 0) :col (:col end-c)}
                     "ArrowDown" {:row (far (inc (:row end-c)) last-r) :col (:col end-c)}
                     "ArrowLeft" {:row (:row end-c) :col (far (+ (:col end-c) (if rtl? 1 -1)) (if rtl? last-c 0))}
                     "ArrowRight" {:row (:row end-c) :col (far (+ (:col end-c) (if rtl? -1 1)) (if rtl? 0 last-c))}
                     "Home" (if mod? {:row 0 :col 0} {:row (:row end-c) :col 0})
                     "End" (if mod? {:row last-r :col last-c} {:row (:row end-c) :col last-c})
                     nil)]
            (if to
              (let [next-r {:anchor (or (:anchor rng) act)
                            :end (.clamp-cell this to)}]
                (when (fn? reveal-fn) (reveal-fn (:end next-r)))
                (done! (when-not (= (:anchor next-r) (:end next-r)) next-r)))
              (if (focus/grid-keydown! grid event)
                (do (.select! this nil {:reason :list-navigation :event event}) true)
                false)))

          :else
          (if (focus/grid-keydown! grid event)
            (do (.select! this nil {:reason :list-navigation :event event}) true)
            false)))))

  (pointerdown! [this ^js event cell]
    (when (.accepts? drags event)
      (let [act (focus/grid-active grid)]
        (if (and (.-shiftKey event) act)
          (do
            (.preventDefault event)
            (.select! this {:anchor (or (:anchor (.current this)) act) :end cell}
              {:reason :item-press :event event}))
          (do
            (focus/grid-focus! grid cell {:reason :item-press :event event})
            (.select! this nil {:reason :item-press :event event})
            (let [^js cur-t (.-currentTarget event)
                  ^js start-el (cond
                                 (and cur-t (instance? js/Element cur-t) (.has joined cur-t)) cur-t
                                 (instance? js/Element (.-target event)) (.-target event)
                                 :else nil)
                  ^js el (loop [^js n start-el]
                           (when n
                             (if (.has joined n) n (recur (.-parentElement n)))))]
              (when (and el (instance? js/HTMLElement el))
                (let [last-pt (volatile! {:x (.-clientX event) :y (.-clientY event)})
                      paint! (fn []
                               (let [{:keys [x y]} @last-pt
                                     ^js doc (.-ownerDocument el)
                                     hits (if (fn? (.-elementsFromPoint doc))
                                            (.elementsFromPoint doc x y)
                                            #js [])
                                     hit (loop [i 0 n (.-length hits)]
                                           (when (< i n)
                                             (let [^js node (aget hits i)]
                                               (if-let [p (when (.has joined node)
                                                            (focus/grid-place-of grid node))]
                                                 p
                                                 (recur (inc i) n)))))]
                                 (when hit
                                   (.select! this
                                     (when-not (and (= (:row hit) (:row cell))
                                                    (= (:col hit) (:col cell)))
                                       {:anchor cell :end hit})
                                     {:reason :drag :event event}))))
                      scroll (dnd/create-auto-scroll {:on-scroll paint!})]
                  (.start! drags el event
                    {:on-move (fn [{:keys [x y]}]
                                (vreset! last-pt {:x x :y y})
                                (dnd/auto-scroll-update! scroll x y)
                                (paint!))
                     :on-end (fn [_ _]
                               (dnd/auto-scroll-stop! scroll))})))))))))

  (text [this state read-fn]
    (if-let [{:keys [top left bottom right]} (.bounds this state)]
      (cells->text
        (mapv (fn [r]
                (mapv (fn [c] (read-fn {:row r :col c}))
                      (range left (inc right))))
              (range top (inc bottom))))
      "")))

(defn create-cell-range
  "Creates a 2D `CellRange` selection behavior built on `focus/create-grid-focus`.
   Options:
     :key     - state key holding `{:anchor {:row :col} :end {:row :col}}` or nil (default :range)
     :grid    - `GridFocus` controller from `focus/create-grid-focus`
     :rows    - (fn [] int)
     :cols    - (fn [] int)
     :set     - optional (fn [range details] bool) for controlled range
     :reveal  - optional (fn [{:keys [row col]}])
     :message - optional (fn [{:keys [top left bottom right]}] string)"
  [ctx opts]
  (CellRange. ctx opts))

(defn range-bounds-of [^CellRange cr state] (.bounds cr state))
(defn range-contains? [^CellRange cr state cell] (.contains? cr state cell))
(defn range-cell-attrs [^CellRange cr state cell] (.cell-attrs cr state cell))
(defn range-select!
  ([^CellRange cr rng] (.select! cr rng nil))
  ([^CellRange cr rng details] (.select! cr rng details)))
(defn range-select-all!
  ([^CellRange cr] (.select-all! cr nil))
  ([^CellRange cr details] (.select-all! cr details)))
(defn range-select-rows!
  ([^CellRange cr from-r] (.select-rows! cr from-r from-r nil))
  ([^CellRange cr from-r to-r] (.select-rows! cr from-r to-r nil))
  ([^CellRange cr from-r to-r details] (.select-rows! cr from-r to-r details)))
(defn range-select-columns!
  ([^CellRange cr from-c] (.select-columns! cr from-c from-c nil))
  ([^CellRange cr from-c to-c] (.select-columns! cr from-c to-c nil))
  ([^CellRange cr from-c to-c details] (.select-columns! cr from-c to-c details)))
(defn range-bind [^CellRange cr el cell] (.bind cr el cell))
(defn range-keydown! [^CellRange cr event] (.keydown! cr event))
(defn range-pointerdown! [^CellRange cr event cell] (.pointerdown! cr event cell))
(defn range-text [^CellRange cr state read-fn] (.text cr state read-fn))
