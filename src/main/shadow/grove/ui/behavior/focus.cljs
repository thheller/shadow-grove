(ns shadow.grove.ui.behavior.focus
  "Spatial navigation, 2D grid focus, focus recovery on unmount, and focus preservation helpers.

   Exports:
   - Spatial nav: `(spatial-move {:keys [rect]}?)` (`roving` `:move` callback),
     `nearest-in-direction` [from-rect candidates [dx dy]], `rect-coords`, `arrow-directions`.
   - 2D Grid focus (`GridFocus`): `(create-grid-focus ctx opts)` (`:key` `:active`, `:rows`,
     `:cols`, `:disabled?`, `:page-size` 10, `:reveal`, `:on-move`), `by-cell` (`:selects`),
     `grid-active`, `grid-tab-index`, `grid-active?`, `grid-place-of`, `grid-bind`,
     `grid-focus!`, `grid-keydown!`, `same-cell?`, `cell-name`.
   - Focus recovery & preservation: `(create-focus-recovery {:keys [fallback]})`,
     `recovery-bind` [rec el part], `keep-focus!` [element-fn], `focus-lost?`,
     `hold-focus!`, `press-keeps-focus` (`{:pointerdown hold-focus! :mousedown hold-focus!}`).

   Usage:
     (store/define-primitive
       {:name :grid :selects {:cell focus/by-cell} :state (fn [_] {:active {:row 0 :col 0}})
        :api (fn [ctx] (focus/create-grid-focus ctx {:rows (constantly 4) :cols (constantly 4)}))
        :slots {:cell {:attrs (fn [st {:keys [api props]}] {:tabindex (focus/grid-tab-index api st props)})
                       :bind (fn [el {:keys [api props]}] (focus/grid-bind api el props))
                       :on {:keydown (fn [e {:keys [api]}] (focus/grid-keydown! api e))}}}})"
  (:require
    [shadow.cljs.modern :as modern]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.store :as store]))

;; ============================================================================
;; 1. Spatial Navigation
;; ============================================================================

(def arrow-directions
  {"ArrowUp" [0 -1]
   "ArrowDown" [0 1]
   "ArrowLeft" [-1 0]
   "ArrowRight" [1 0]})

(defn rect-coords [r]
  (if (map? r)
    [(:left r) (:right r) (:top r) (:bottom r)]
    [(.-left ^js r) (.-right ^js r) (.-top ^js r) (.-bottom ^js r)]))

(defn nearest-in-direction
  "Finds the key of the candidate nearest to `from-rect` in `[dx dy]` direction.
   Prefers candidates inside the 90-degree cone (`aside <= ahead`), scoring by `ahead + 2 * aside`.
   `from-rect` and each candidate's `:rect` may be a DOMRect or `{:left :right :top :bottom}` map.
   Pure CLJS — runs in both Node and browser."
  [from-rect candidates [dx dy]]
  (let [[fl fr ft fb] (rect-coords from-rect)
        cx (/ (+ (double fl) (double fr)) 2.0)
        cy (/ (+ (double ft) (double fb)) 2.0)
        dx (double dx)
        dy (double dy)]
    (:key
      (reduce
        (fn [best {:keys [key rect]}]
          (let [[rl rr rt rb] (rect-coords rect)
                x (- (/ (+ (double rl) (double rr)) 2.0) cx)
                y (- (/ (+ (double rt) (double rb)) 2.0) cy)
                ahead (+ (* x dx) (* y dy))]
            (if (<= ahead 0.0)
              best
              (let [aside (js/Math.abs (if (not (zero? dx)) y x))
                    cone? (<= aside ahead)
                    score (+ ahead (* aside 2.0))]
                (if (or (nil? best)
                        (and cone? (not (:cone? best)))
                        (and (= cone? (:cone? best)) (< score (:score best))))
                  {:key key :score score :cone? cone?}
                  best)))))
        nil
        candidates))))

(defn spatial-move
  "Returns a `:move` callback for `roving/create-roving-focus` that navigates spatially
   by rendered element rectangles (`ArrowUp`/`ArrowDown`/`ArrowLeft`/`ArrowRight`/`Home`/`End`).
   Options:
     :rect - optional `(fn [el key] DOMRect-or-map)` (defaults to `.getBoundingClientRect`)."
  ([] (spatial-move nil))
  ([{:keys [rect]}]
   (let [rect-of (or rect (fn [^js el _] (.getBoundingClientRect el)))]
     (fn [^js event {:keys [from items]}]
       (when-not (or (.-altKey event) (.-ctrlKey event) (.-metaKey event))
         (let [k (.-key event)]
           (cond
             (= k "Home") (:key (first items))
             (= k "End") (:key (peek (vec items)))
             :else
             (when-let [dir (get arrow-directions k)]
               (let [from-k (:key from)
                     cands (into []
                             (keep (fn [{:keys [key el]}]
                                     (when (not= key from-k)
                                       {:key key :rect (rect-of el key)})))
                             items)]
                 (nearest-in-direction (rect-of (:el from) from-k) cands dir))))))))))

;; ============================================================================
;; 2. 2D Grid Focus
;; ============================================================================

(defn same-cell? [a b]
  (boolean (and a b (= (:row a) (:row b)) (= (:col a) (:col b)))))

(defn cell-name [cell]
  (str (:row cell) ":" (:col cell)))

(def by-cell
  "`:selects` matcher for a cell state key `{:row r :col c}` so only the leaving
   and entering cells re-run on grid focus changes."
  {:values (fn [{:keys [props]}] [(cell-name props)])
   :moved (fn [prev next-v]
            (if (or (nil? prev) (nil? next-v))
              :all
              #{(cell-name prev) (cell-name next-v)}))})

(defn watch-move-wait!
  "Calls `(on-leave target event)` once the user presses a key or pointer, or focus moves elsewhere
   while waiting for a late-rendering (e.g. virtualized) item to mount. Returns a cleanup fn."
  [^js from on-leave]
  (if-not (exists? js/document)
    (fn [])
    (let [^js doc (or (when from (.-ownerDocument from)) js/document)
          watching? (volatile! true)
          stop-ref (volatile! nil)
          left! (fn [target ev]
                  (when @watching?
                    (when-let [s @stop-ref] (s))
                    (on-leave target ev)))
          on-focusin (fn [^js ev] (left! (.-target ev) ev))
          on-pressed (fn [^js ev] (left! nil ev))
          on-focusout (fn [^js ev]
                        (when (and from (identical? (.-target ev) from) (nil? (.-relatedTarget ev)))
                          (js/queueMicrotask
                            (fn []
                              (when (and (.-isConnected from)
                                         (not (identical? (dom/active-element) from)))
                                (left! nil nil))))))
          offs [(dom/on doc "focusin" on-focusin true)
                (dom/on doc "focusout" on-focusout true)
                (dom/on doc "pointerdown" on-pressed true)
                (dom/on doc "keydown" on-pressed true)]
          stop! (fn []
                  (when @watching?
                    (vreset! watching? false)
                    (doseq [off offs] (when off (off)))))]
      (vreset! stop-ref stop!)
      stop!)))

(modern/defclass GridFocus
  (field ctx)
  (field store)
  (field state-key)
  (field rows-fn)
  (field cols-fn)
  (field disabled-fn)
  (field page-size-fn)
  (field reveal-fn)
  (field on-move-fn)
  (field cells)
  (field pending nil)
  (field unwatch-move nil)
  (field first-cache nil)

  (constructor [this init-ctx opts]
    (set! ctx init-ctx)
    (set! store (:store init-ctx))
    (set! state-key (or (:key opts) :active))
    (set! rows-fn (:rows opts))
    (set! cols-fn (:cols opts))
    (set! disabled-fn (:disabled? opts))
    (set! page-size-fn (:page-size opts))
    (set! reveal-fn (:reveal opts))
    (set! on-move-fn (:on-move opts))
    (set! cells (js/Map.))
    (set! pending nil)
    (set! unwatch-move nil)
    (set! first-cache nil)
    (when-let [on-destroy (:on-destroy init-ctx)]
      (on-destroy
        (fn []
          (.clear-move-wait! this)
          (set! pending nil)))))

  Object
  (active [_]
    (get (store/store-get store) state-key))

  (allowed? [_ cell]
    (let [r (:row cell)
          c (:col cell)]
      (boolean
        (and (number? r) (number? c)
             (>= r 0) (>= c 0)
             (< r (rows-fn)) (< c (cols-fn))
             (not (and (fn? disabled-fn) (disabled-fn cell)))))))

  (first-allowed [this state]
    (let [r-cnt (rows-fn)
          c-cnt (cols-fn)
          cur-opts (when-let [o (:options ctx)] (o))]
      (if (and first-cache
               (identical? (:state first-cache) state)
               (identical? (:options first-cache) cur-opts)
               (= (:rows first-cache) r-cnt)
               (= (:cols first-cache) c-cnt))
        (:cell first-cache)
        (let [found (loop [r 0]
                      (when (< r r-cnt)
                        (or (loop [c 0]
                              (when (< c c-cnt)
                                (let [cell {:row r :col c}]
                                  (if (.allowed? this cell)
                                    cell
                                    (recur (inc c))))))
                            (recur (inc r)))))]
          (set! first-cache {:state state :options cur-opts :rows r-cnt :cols c-cnt :cell found})
          found))))

  (step-from [this cell dr dc]
    (let [r-cnt (rows-fn)
          c-cnt (cols-fn)]
      (loop [r (+ (:row cell) dr)
             c (+ (:col cell) dc)]
        (if (and (>= r 0) (>= c 0) (< r r-cnt) (< c c-cnt))
          (let [cand {:row r :col c}]
            (if (.allowed? this cand)
              cand
              (recur (+ r dr) (+ c dc))))
          cell))))

  (grid-end [this forward?]
    (let [r-cnt (rows-fn)
          c-cnt (cols-fn)
          start-col (if forward? -1 c-cnt)
          dc (if forward? 1 -1)]
      (loop [i 0]
        (when (< i r-cnt)
          (let [row (if forward? i (- r-cnt 1 i))
                cell (.step-from this {:row row :col start-col} 0 dc)]
            (if (not= (:col cell) start-col)
              cell
              (recur (inc i))))))))

  (places [_]
    (let [^js rendered (js/Map. cells)]
      (when-let [get-parts (:parts ctx)]
        (doseq [{:keys [el props]} (get-parts)]
          (when (and el (.has cells el) (number? (:row props)) (number? (:col props)))
            (.set rendered el {:row (:row props) :col (:col props)}))))
      rendered))

  (element-at [this cell]
    (let [found (volatile! nil)]
      (.forEach (.places this)
        (fn [place el]
          (when (same-cell? place cell)
            (vreset! found el))))
      @found))

  (clear-move-wait! [_]
    (when unwatch-move
      (let [u unwatch-move]
        (set! unwatch-move nil)
        (u))))

  (focus-element! [this cell before]
    (.clear-move-wait! this)
    (let [^js el (.element-at this cell)]
      (if (and el (.-isConnected el))
        (do
          (set! pending nil)
          (when (not (identical? (dom/active-element) el))
            (dom/move-focus! el {:prevent-scroll? false})))
        (do
          (set! pending cell)
          (let [from (dom/active-element)]
            (set! unwatch-move
              (watch-move-wait! from
                (fn [target ^js ev]
                  (when (same-cell? pending cell)
                    (set! pending nil)
                    (set! unwatch-move nil)
                    (let [on-cell (if (and ev (= "keydown" (.-type ev))) (.-target ev) target)]
                      (when (and (same-cell? (.active this) cell)
                                 (not (.has (.places this) on-cell)))
                        (let [prev-el (when before (.element-at this before))]
                          (store/store-set! store
                            {state-key (when (and prev-el (.-isConnected prev-el)) before)})))))))))))))

  (tab-index [this state cell]
    (if (same-cell? (or (get state state-key) (.first-allowed this state)) cell)
      "0"
      "-1"))

  (active? [_ state cell]
    (same-cell? (get state state-key) cell))

  (place-of [this el]
    (.get (.places this) el))

  (bind [this ^js el cell]
    (.delete cells el)
    (.set cells el {:row (:row cell) :col (:col cell)})
    (when (same-cell? pending cell)
      (js/queueMicrotask
        (fn []
          (when (same-cell? pending cell)
            (.focus-element! this cell nil)))))
    (fn []
      (.delete cells el)))

  (focus! [this cell details]
    (if-not (.allowed? this cell)
      false
      (let [d (or details {:reason :imperative})
            from (.active this)
            target {:row (:row cell) :col (:col cell)}
            moved? (not (same-cell? from target))]
        (when moved?
          (store/store-set! store {state-key target}))
        (when (fn? reveal-fn)
          (reveal-fn target))
        (.focus-element! this target from)
        (when (and moved? (fn? on-move-fn))
          (on-move-fn target {:from from
                              :reason (:reason d)
                              :event (:event d)
                              :shift? (boolean (:shift? d))}))
        true)))

  (keydown! [this ^js event]
    (if (or (.-defaultPrevented event) (.-altKey event))
      false
      (let [from (or (.active this) (.first-allowed this (store/store-get store)))]
        (if-not from
          false
          (let [target (.-target event)
                rtl? (boolean (and target (instance? js/Element target) (dom/is-rtl? target)))
                page (if (fn? page-size-fn) (page-size-fn) 10)
                last-r (dec (rows-fn))
                last-c (dec (cols-fn))
                ctrl? (or (.-ctrlKey event) (.-metaKey event))
                k (.-key event)
                to (cond
                     (and (= k "ArrowUp") (not ctrl?)) (.step-from this from -1 0)
                     (and (= k "ArrowDown") (not ctrl?)) (.step-from this from 1 0)
                     (and (= k "ArrowLeft") (not ctrl?)) (.step-from this from 0 (if rtl? 1 -1))
                     (and (= k "ArrowRight") (not ctrl?)) (.step-from this from 0 (if rtl? -1 1))
                     (= k "Home") (if ctrl?
                                    (.grid-end this true)
                                    (.step-from this {:row (:row from) :col -1} 0 1))
                     (= k "End") (if ctrl?
                                   (.grid-end this false)
                                   (.step-from this {:row (:row from) :col (inc last-c)} 0 -1))
                     (= k "PageUp") (.step-from this {:row (inc (max 0 (- (:row from) page))) :col (:col from)} -1 0)
                     (= k "PageDown") (.step-from this {:row (dec (min last-r (+ (:row from) page))) :col (:col from)} 1 0)
                     :else nil)]
            (if-not to
              false
              (do
                (.preventDefault event)
                (.focus! this to {:reason :list-navigation
                                  :event event
                                  :shift? (boolean (.-shiftKey event))})))))))))

(defn create-grid-focus
  "Creates a 2D `GridFocus` controller on `ctx` supporting virtualized/unrendered cells.
   Options:
     :key       - state key storing `{:row r :col c}` (default :active; works with `by-cell`)
     :rows      - (fn [] int) total row count
     :cols      - (fn [] int) total column count
     :disabled? - optional (fn [{:keys [row col]}] bool)
     :page-size - optional (fn [] int) rows per PageUp/PageDown (default 10)
     :reveal    - optional (fn [{:keys [row col]}]) called before focusing (e.g. scroll virtualizer)
     :on-move   - optional (fn [cell {:keys [from reason event shift?]}])"
  [ctx opts]
  (GridFocus. ctx opts))

(defn grid-active [^GridFocus gf] (.active gf))
(defn grid-tab-index [^GridFocus gf state cell] (.tab-index gf state cell))
(defn grid-active? [^GridFocus gf state cell] (.active? gf state cell))
(defn grid-place-of [^GridFocus gf el] (.place-of gf el))
(defn grid-bind [^GridFocus gf el cell] (.bind gf el cell))
(defn grid-focus!
  ([^GridFocus gf cell] (.focus! gf cell nil))
  ([^GridFocus gf cell details] (.focus! gf cell details)))
(defn grid-keydown! [^GridFocus gf event] (.keydown! gf event))

;; ============================================================================
;; 3. Focus Recovery
;; ============================================================================

(modern/defclass FocusRecovery
  (field bound)
  (field holder nil)
  (field fallback-fn)

  (constructor [_ opts]
    (set! bound (js/WeakMap.))
    (set! holder nil)
    (set! fallback-fn (:fallback opts)))

  Object
  (innermost [_ node]
    (loop [^js el (when (and node (instance? js/Element node)) node)]
      (when el
        (if (.has bound el)
          el
          (recur (.-parentElement el))))))

  (bind [this ^js el part]
    (.set bound el part)
    (when (identical? (.innermost this (dom/active-element)) el)
      (set! holder el))
    (let [on-focusin (fn [^js ev]
                       (when (identical? (.innermost this (.-target ev)) el)
                         (set! holder el)))
          on-focusout (fn [_]
                        (js/queueMicrotask
                          (fn []
                            (when (and (identical? holder el)
                                       (.-isConnected el)
                                       (not (dom/composed-contains? el (dom/active-element))))
                              (set! holder nil)))))
          off-in (dom/on el "focusin" on-focusin nil)
          off-out (dom/on el "focusout" on-focusout nil)]
      (fn []
        (when off-in (off-in))
        (when off-out (off-out))
        (.delete bound el)
        (let [^js doc (or (.-ownerDocument el) (when (exists? js/document) js/document))
              ^js active (dom/active-element)
              held? (or (and active (dom/composed-contains? el active))
                        (and (identical? holder el)
                             (or (nil? active) (identical? active (.-body doc)))))]
          (when (identical? holder el)
            (set! holder nil))
          (when held?
            (let [lost {:key (:key part) :props (:props part) :el el}]
              (js/queueMicrotask
                (fn []
                  (let [^js now (dom/active-element)]
                    ;; If the same element bound again in this update and still holds focus, keep it
                    (when-not (or (and (.has bound el) (dom/composed-contains? el now))
                                  (and now
                                       (not (identical? now (.-body doc)))
                                       (.-isConnected now)
                                       (not (dom/composed-contains? el now))))
                      (when-let [^js target (when (fn? fallback-fn) (fallback-fn lost))]
                        (when (.-isConnected target)
                          (dom/move-focus! target {:prevent-scroll? true}))))))))))))))

(defn create-focus-recovery
  "Creates a `FocusRecovery` tracker that calls `(:fallback opts)` with `{:key :props :el}`
   when a focused bound element unmounts, and focuses the returned fallback element."
  [opts]
  (FocusRecovery. opts))

(defn recovery-bind [^FocusRecovery rec el part]
  (.bind rec el part))

;; ============================================================================
;; 4. Keep Focus & Press Keeps Focus
;; ============================================================================

(defn focus-lost?
  ([^js active] (focus-lost? active nil))
  ([^js active ^js el]
   (if-not active
     true
     (let [^js doc (.-ownerDocument active)]
       (boolean
         (or (and doc (identical? active (.-body doc)))
             (not (.-isConnected active))
             (and (fn? (.-matches active)) (.matches active ":disabled"))
             (some? (.closest active "[inert]"))
             (not (dom/el-rendered? active))
             (and el (not (identical? active el)) (.contains active el))))))))

(defn keep-focus!
  "Preserves focus on the element returned by `(element-fn)` across a DOM move/re-render
   (checking on microtask and next task)."
  [element-fn]
  (let [restore! (fn []
                   (when-let [^js el (element-fn)]
                     (let [^js active (dom/active-element)]
                       (when (and (not (identical? active el))
                                  (or (nil? active) (focus-lost? active el)))
                         (.focus el)))))]
    (js/queueMicrotask restore!)
    (js/setTimeout restore! 0)
    nil))

(def editable-fields-selector
  "input, textarea, select, [contenteditable]:not([contenteditable=\"false\"])")

(defn hold-focus!
  "Event handler for `:pointerdown` / `:mousedown` that prevents stealing focus unless the
   event target is a nested form field inside the control."
  [^js event {:keys [^js el]}]
  (let [^js target (.-target event)
        ^js field (when (and target (fn? (.-closest target)))
                    (.closest target editable-fields-selector))]
    (when-not (and field (not (.contains field el)))
      (.preventDefault event))))

(def press-keeps-focus
  "Reusable `:on` event map `{:pointerdown hold-focus! :mousedown hold-focus!}` so pressing
   a button or handle keeps focus where it already was."
  {:pointerdown hold-focus!
   :mousedown hold-focus!})
