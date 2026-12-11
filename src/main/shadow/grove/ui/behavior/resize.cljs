(ns shadow.grove.ui.behavior.resize
  "8-handle box resizing, moving, surface drawing, aspect-ratio locking, and bounds clamping.
   Tracks active drag drafts in a `:live` store key and commits rounded bounds on release.

   Public API:
     (create-resize ctx opts) -> ResizeBehavior
       opts: :boxes, :key (:boxes), :draft (:resize-draft), :set, :bounds, :min, :max,
             :aspect, :snap, :step (1), :large-step (step*10), :scale (1), :disabled?,
             :label, :message, :on-draft-change
     (resize-box from handle dx dy & [limits]) ; pure {:x :y :width :height} calc
     (resize-box-of r state k) (resize-dragging r state k) (resize-style r state k)
     (resize-box-style r state k) (resize-handle-attrs r handle)
     (resize-to! r k box & [details handle]) (resize-by! r k handle dx dy & [details])
     (resize-keydown! r ev k handle) (resize-pointerdown! r ev k handle el)
     (resize-surface-pointerdown! r ev k at surface) (resize-message ctx) resize-cursors

   Usage in `store/define-primitive`:
     :live #{:resize-draft}
     :api (fn [ctx] (resize/create-resize ctx {:key :boxes :set #(...)}))
     :slots
     {:box {:style (fn [st {:keys [api key]}]
                     (merge (resize/resize-box-style api st key)
                            (resize/resize-style api st key)))}
      :handle {:attrs (fn [_ {:keys [api props]}] (resize/resize-handle-attrs api (:handle props)))
               :on {:pointerdown (fn [ev {:keys [api el props]}]
                                   (resize/resize-pointerdown! api ev (:box props) (:handle props) el))
                    :keydown (fn [ev {:keys [api props]}]
                               (resize/resize-keydown! api ev (:box props) (:handle props)))}}}"
  (:require
    [clojure.string :as str]
    [shadow.cljs.modern :as modern]
    [shadow.grove.ui.behavior.pointer :as pointer]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.math :as math]
    [shadow.grove.ui.store :as store]))

;; ============================================================================
;; 1. Pure Box Resize Geometry (Node- & Browser-Testable)
;; ============================================================================

(defn resize-message
  "Default screen-reader announcement for resize/move operations."
  [{:keys [label handle box]}]
  (if (= handle :move)
    (str label " moved to " (:x box) ", " (:y box) ".")
    (str label " resized to " (:width box) " by " (:height box) ".")))

(def resize-cursors
  {:n "ns-resize"
   :s "ns-resize"
   :e "ew-resize"
   :w "ew-resize"
   :ne "nesw-resize"
   :sw "nesw-resize"
   :nw "nwse-resize"
   :se "nwse-resize"
   :move "move"})

(def ^:private arrow-dirs
  {"ArrowUp" [0 -1]
   "ArrowDown" [0 1]
   "ArrowLeft" [-1 0]
   "ArrowRight" [1 0]})

(def ^:private size-keys
  {"Home" js/-Infinity
   "End" js/Infinity
   "PageUp" 1
   "PageDown" -1})

(def ^:private edge-handles #{:n :s :e :w})

(defn- handle-kw [h]
  (if (keyword? h) h (keyword (str h))))

(defn resize-box
  "Pure box resize/move calculation given `from` (`{:x :y :width :height}`), `handle`
   (`:n :s :e :w :ne :nw :se :sw :move`), pointer/key delta `(dx, dy)`, and `limits`
   (`{:bounds {:left :top :right :bottom} :min {:width :height} :max {:width :height} :aspect num}`)."
  ([from handle dx dy] (resize-box from handle dx dy nil))
  ([from handle dx dy limits]
   (let [h (handle-kw handle)
         area (:bounds limits)
         left (double (if (some? (:left area)) (:left area) (- js/Infinity)))
         top (double (if (some? (:top area)) (:top area) (- js/Infinity)))
         right (double (if (some? (:right area)) (:right area) js/Infinity))
         bottom (double (if (some? (:bottom area)) (:bottom area) js/Infinity))
         fx (double (:x from))
         fy (double (:y from))
         fw (double (:width from))
         fh (double (:height from))
         dx (double dx)
         dy (double dy)]
     (if (= h :move)
       (assoc from
         :x (math/clamp (+ fx dx) left (max left (- right fw)))
         :y (math/clamp (+ fy dy) top (max top (- bottom fh))))
       (let [min-w (double (or (get-in limits [:min :width]) 1.0))
             min-h (double (or (get-in limits [:min :height]) 1.0))
             max-w (double (if (some? (get-in limits [:max :width])) (get-in limits [:max :width]) js/Infinity))
             max-h (double (if (some? (get-in limits [:max :height])) (get-in limits [:max :height]) js/Infinity))
             hs (name h)
             west? (str/includes? hs "w")
             east? (str/includes? hs "e")
             north? (str/includes? hs "n")
             south? (str/includes? hs "s")
             anchor-x (if west? (+ fx fw) fx)
             anchor-y (if north? (+ fy fh) fy)
             room-x (min max-w (if west? (- anchor-x left) (- right anchor-x)))
             room-y (min max-h (if north? (- anchor-y top) (- bottom anchor-y)))
             raw-w (cond west? (- fw dx) east? (+ fw dx) :else fw)
             raw-h (cond north? (- fh dy) south? (+ fh dy) :else fh)
             ratio (:aspect limits)
             [w h-final]
             (if (and (number? ratio) (pos? ratio))
               (let [r (double ratio)
                     [w1 _h1] (cond
                                (and (or west? east?) (or north? south?))
                                (let [w-leads? (if (and (pos? fw) (pos? fh))
                                                 (>= (js/Math.abs (- (/ raw-w fw) 1.0))
                                                     (js/Math.abs (- (/ raw-h fh) 1.0)))
                                                 (>= raw-w (* raw-h r)))]
                                  (if w-leads? [raw-w (/ raw-w r)] [(* raw-h r) raw-h]))

                                (or west? east?) [raw-w (/ raw-w r)]
                                :else [(* raw-h r) raw-h])
                     mid-y (+ fy (/ fh 2.0))
                     mid-x (+ fx (/ fw 2.0))
                     fit-y (if (or north? south?) room-y (* 2.0 (min (- mid-y top) (- bottom mid-y) (/ max-h 2.0))))
                     fit-x (if (or west? east?) room-x (* 2.0 (min (- mid-x left) (- right mid-x) (/ max-w 2.0))))
                     clamped-w (math/clamp w1 (max min-w (* min-h r)) (min fit-x (* fit-y r)))]
                 [clamped-w (/ clamped-w r)])
               [(math/clamp raw-w min-w (max min-w room-x))
                (math/clamp raw-h min-h (max min-h room-y))])
             x (cond west? (- anchor-x w) east? anchor-x :else (+ fx (/ (- fw w) 2.0)))
             y (cond north? (- anchor-y h-final) south? anchor-y :else (+ fy (/ (- fh h-final) 2.0)))]
         {:x x :y y :width w :height h-final})))))

(defn- from-handle? [^js event h]
  (let [^js t (.-target event)]
    (boolean (and (= h :move) t (fn? (.-closest t)) (.closest t "[data-resize-handle]")))))

(defn- round-box [{:keys [x y width height]} step-sz]
  (let [s (double (or step-sz 1))]
    {:x (* (js/Math.round (/ (double x) s)) s)
     :y (* (js/Math.round (/ (double y) s)) s)
     :width (* (js/Math.round (/ (double width) s)) s)
     :height (* (js/Math.round (/ (double height) s)) s)}))

;; ============================================================================
;; 2. Resize Behavior Controller
;; ============================================================================

(modern/defclass ResizeBehavior
  (field store)
  (field draft-key)
  (field boxes-fn)
  (field env)
  (field set-fn)
  (field bounds-fn)
  (field min-fn)
  (field max-fn)
  (field aspect-fn)
  (field snap-fn)
  (field step-fn)
  (field large-step-fn)
  (field scale-fn)
  (field disabled-fn)
  (field label-fn)
  (field message-fn)
  (field on-draft-change-fn)
  (field ^pointer/DragSession drags)

  (constructor [_ ctx opts]
    (set! env (:env ctx))
    (set! store (:store ctx))
    (set! draft-key (or (:draft opts) :resize-draft))
    (set! boxes-fn (or (:boxes opts) (fn [st] (get st (or (:key opts) :boxes) {}))))
    (set! set-fn (:set opts))
    (set! bounds-fn (:bounds opts))
    (set! min-fn (:min opts))
    (set! max-fn (:max opts))
    (set! aspect-fn (:aspect opts))
    (set! snap-fn (:snap opts))
    (set! step-fn (:step opts))
    (set! large-step-fn (:large-step opts))
    (set! scale-fn (:scale opts))
    (set! disabled-fn (:disabled? opts))
    (set! label-fn (:label opts))
    (set! message-fn (:message opts))
    (set! on-draft-change-fn (:on-draft-change opts))
    (set! drags (pointer/create-drag-session (:on-destroy ctx))))

  Object
  (boxes [_] (or (boxes-fn (store/store-get store)) {}))

  (set-draft! [_ d ev]
    (store/store-set! store {draft-key d})
    (when (fn? on-draft-change-fn)
      (on-draft-change-fn d {:event ev})))

  (fit-box [_ k from h dx dy keep-ratio?]
    (let [given-aspect (when (fn? aspect-fn) (aspect-fn k))
          aspect (or given-aspect
                     (when (and keep-ratio? (pos? (:height from)))
                       (/ (double (:width from)) (double (:height from)))))]
      (resize-box from h dx dy
        {:bounds (when (fn? bounds-fn) (bounds-fn k))
         :min (when (fn? min-fn) (min-fn k))
         :max (when (fn? max-fn) (max-fn k))
         :aspect aspect})))

  (apply-drag! [this k h box ev]
    (let [snapped (if (fn? snap-fn)
                    (snap-fn box {:key k :handle h :event ev})
                    box)
          guides (:guides snapped)
          clean-box (dissoc snapped :guides)]
      (.set-draft! this (cond-> {:key k :handle h :box clean-box}
                          (some? guides) (assoc :guides guides))
        ev)))

  (drop-drag! [this ev canceled?]
    (when-let [cur (get (store/store-get store) draft-key)]
      (.set-draft! this nil ev)
      (when-not canceled?
        (.resize-to! this
          (:key cur)
          (round-box (:box cur) (if (fn? step-fn) (step-fn) 1))
          {:reason :drag :event ev}
          (:handle cur)))))

  (box [_ state k]
    (let [d (get state draft-key)]
      (if (and d (= (:key d) k))
        (:box d)
        (get (boxes-fn state) k))))

  (resize-to! [this k box details handle]
    (let [cur (get (.boxes this) k)
          h (handle-kw (or handle :se))
          d (or details {:reason :imperative})]
      (if (and cur
               (= (:x cur) (:x box))
               (= (:y cur) (:y box))
               (= (:width cur) (:width box))
               (= (:height cur) (:height box)))
        false
        (let [done? (boolean (set-fn (assoc (.boxes this) k box) d))]
          (when done?
            (let [lbl (or (when (fn? label-fn) (label-fn k))
                          (if (keyword? k) (name k) (str k)))]
              (dom/announce! env
                ((or message-fn resize-message) {:key k :label lbl :handle h :box box})
                {:priority :assertive})))
          done?))))

  (resize-by! [this k handle dx dy details]
    (let [h (handle-kw handle)
          from (get (.boxes this) k)]
      (if (or (nil? from) (and (fn? disabled-fn) (disabled-fn k)))
        false
        (.resize-to! this k (.fit-box this k from h dx dy false) (or details {:reason :imperative}) h))))

  (size-key! [this ^js event k h]
    (let [from (get (.boxes this) k)]
      (if (or (nil? from) (and (fn? disabled-fn) (disabled-fn k)))
        false
        (let [vertical? (or (= h :n) (= h :s))
              amount (get size-keys (.-key event))
              st (if (fn? step-fn) (step-fn) 1)
              lg (if (fn? large-step-fn) (large-step-fn) (* st 10))
              by (if (js/Number.isFinite amount)
                   (* (cond vertical? (- amount) (= h :e) amount :else (- amount)) lg)
                   (* (if (or (= h :s) (= h :e)) 1 -1) amount))
              box (.fit-box this k from h (if vertical? 0 by) (if vertical? by 0) false)]
          ;; Without finite max/bounds, End cannot jump to a largest size
          (if (or (not (js/Number.isFinite (:width box)))
                  (not (js/Number.isFinite (:height box))))
            false
            (do
              (.preventDefault event)
              (.resize-to! this k box {:reason :resize-key :event event} h)
              true))))))

  (keydown! [this ^js event k handle]
    (let [h (handle-kw handle)
          ev-key (.-key event)
          mod? (or (.-altKey event) (.-metaKey event) (.-ctrlKey event))]
      (cond
        (or mod? (from-handle? event h))
        false

        (and (contains? size-keys ev-key) (contains? edge-handles h))
        (.size-key! this event k h)

        :else
        (let [dir (get arrow-dirs ev-key)]
          (if (nil? dir)
            false
            (let [[dx dy] dir]
              (if (or (and (not (zero? dx)) (or (= h :n) (= h :s)))
                      (and (not (zero? dy)) (or (= h :e) (= h :w))))
                false
                (do
                  (.preventDefault event)
                  (let [st (if (fn? step-fn) (step-fn) 1)
                        by (if (.-shiftKey event)
                             (if (fn? large-step-fn) (large-step-fn) (* st 10))
                             st)]
                    (.resize-by! this k h (* dx by) (* dy by) {:reason :resize-key :event event}))
                  true))))))))

  (pointerdown! [this ^js event k handle ^js el]
    (let [h (handle-kw handle)
          from (get (.boxes this) k)]
      (when (and from el (.accepts? drags event)
                 (not (and (fn? disabled-fn) (disabled-fn k)))
                 (not (from-handle? event h)))
        (let [sx (.-clientX event)
              sy (.-clientY event)]
          (.start! drags el event
            {:threshold pointer/drag-threshold
             :cancel-on-escape? true
             :on-start (fn [start-ev]
                         (.set-draft! this {:key k :handle h :box from} start-ev))
             :on-move (fn [{:keys [x y ^js event]}]
                        (let [sc (double (if (fn? scale-fn) (scale-fn) 1.0))
                              box (.fit-box this k from h (/ (- x sx) sc) (/ (- y sy) sc) (.-shiftKey event))]
                          (.apply-drag! this k h box event)))
             :on-end (fn [end-ev canceled?]
                       (.drop-drag! this end-ev canceled?))})))))

  (surface-pointerdown! [this ^js event k at ^js surface]
    (when (and surface (.accepts? drags event) (not (and (fn? disabled-fn) (disabled-fn k))))
      (let [from {:x (:x at) :y (:y at) :width 0.0 :height 0.0}
            sx (.-clientX event)
            sy (.-clientY event)]
        (.start! drags surface event
          {:threshold pointer/drag-threshold
           :cancel-on-escape? true
           :on-start (fn [start-ev]
                       (.set-draft! this {:key k :handle :se :box from} start-ev))
           :on-move (fn [{:keys [x y ^js event]}]
                      (let [sc (double (if (fn? scale-fn) (scale-fn) 1.0))
                            dx (/ (- x sx) sc)
                            dy (/ (- y sy) sc)
                            h (keyword (str (if (neg? dy) "n" "s") (if (neg? dx) "w" "e")))
                            given-aspect (when (fn? aspect-fn) (aspect-fn k))
                            box (resize-box from h dx dy
                                  {:bounds (when (fn? bounds-fn) (bounds-fn k))
                                   :min (when (fn? min-fn) (min-fn k))
                                   :max (when (fn? max-fn) (max-fn k))
                                   :aspect (or given-aspect (when (.-shiftKey event) 1.0))})]
                        (.apply-drag! this k h box event)))
           :on-end (fn [end-ev canceled?]
                     (.drop-drag! this end-ev canceled?))}))))

  (dragging [_ state k]
    (let [d (get state draft-key)]
      (when (and d (= (:key d) k))
        (:handle d))))

  (box-style [_ state k]
    (when-let [b (get (boxes-fn state) k)]
      {:position "absolute"
       :left (str "var(--resize-x, " (:x b) "px)")
       :top (str "var(--resize-y, " (:y b) "px)")
       :width (str "var(--resize-width, " (:width b) "px)")
       :height (str "var(--resize-height, " (:height b) "px)")}))

  (style [_ state k]
    (let [d (get state draft-key)]
      (when (and d (= (:key d) k))
        (let [{:keys [x y width height]} (:box d)]
          {:--resize-x (str x "px")
           :--resize-y (str y "px")
           :--resize-width (str width "px")
           :--resize-height (str height "px")}))))

  (handle-attrs [_ handle]
    (let [h (handle-kw handle)]
      {:data-resize-handle (name h)
       :style {:cursor (get resize-cursors h)
               :touch-action "none"}})))

(defn create-resize
  "Creates a `ResizeBehavior` for 8-handle box resizing, moving, and drawing new boxes on a surface.
   Options:
     :boxes           - (fn [state] {k -> {:x :y :width :height}}) (or pass :key for `(get state key)`)
     :draft           - live state key for active resize draft (default :resize-draft)
     :set             - (fn [next-boxes details] bool)
     :bounds          - optional (fn [key] {:left :top :right :bottom})
     :min / :max      - optional (fn [key] {:width :height})
     :aspect          - optional (fn [key] ratio-or-nil)
     :snap            - optional (fn [box {:keys [key handle event]}] box-with-optional-guides)
     :step            - optional (fn [] num) (default 1)
     :large-step      - optional (fn [] num) (default step * 10)
     :scale           - optional (fn [] num) zoom divisor (default 1)
     :disabled?       - optional (fn [key] bool)
     :label           - optional (fn [key] string)
     :message         - optional (fn [{:keys [key label handle box]}] string)
     :on-draft-change - optional (fn [draft {:keys [event]}])"
  [ctx opts]
  (ResizeBehavior. ctx opts))

(defn resize-box-of [^ResizeBehavior r state k] (.box r state k))
(defn resize-to!
  ([^ResizeBehavior r k box] (.resize-to! r k box nil :se))
  ([^ResizeBehavior r k box details] (.resize-to! r k box details :se))
  ([^ResizeBehavior r k box details handle] (.resize-to! r k box details handle)))
(defn resize-by!
  ([^ResizeBehavior r k handle dx dy] (.resize-by! r k handle dx dy nil))
  ([^ResizeBehavior r k handle dx dy details] (.resize-by! r k handle dx dy details)))
(defn resize-keydown! [^ResizeBehavior r event k handle] (.keydown! r event k handle))
(defn resize-pointerdown! [^ResizeBehavior r event k handle el] (.pointerdown! r event k handle el))
(defn resize-surface-pointerdown! [^ResizeBehavior r event k at surface] (.surface-pointerdown! r event k at surface))
(defn resize-dragging [^ResizeBehavior r state k] (.dragging r state k))
(defn resize-box-style [^ResizeBehavior r state k] (.box-style r state k))
(defn resize-style [^ResizeBehavior r state k] (.style r state k))
(defn resize-handle-attrs [^ResizeBehavior r handle] (.handle-attrs r handle))
