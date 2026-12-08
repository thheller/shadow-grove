(ns shadow.grove.ui.behavior.viewport
  "Pan and zoom viewport behavior for infinite canvases and bounded media frames: keeps
   `{:x :y :zoom}` in a `:live` store key, supports pointer drag, 2-finger pinch-zoom, wheel
   pan/zoom, Space/middle-button pan, keyboard zoom, and find-in-page scroll-to-pan.

   Public API:
     (create-viewport ctx opts) -> ViewportBehavior (implements `p/IViewport`)
       opts: :key (:viewport), :surface, :set, :min-zoom (0.1), :max-zoom (4.0),
             :clamp, :can-pan?, :message, :on-panning-change
     Protocol methods (`shadow.grove.ui.protocols`):
       (p/-viewport-get vp) (p/-viewport-set! vp next-vp details)
       (p/-viewport-pan-by! vp dx dy details) (p/-viewport-zoom-to! vp zoom at details)
       (p/-viewport-zoom-by! vp factor at details) (p/-viewport-fit! vp rect fit-opts details)
       (p/-viewport-reveal! vp rect reveal-opts details) (p/-viewport-to-canvas vp cx cy)
       (p/-viewport-to-screen vp pt) (p/-viewport-visible vp) (p/-viewport-style vp state)
     Wrappers & binders:
       (get-viewport vp) (set-viewport! vp v & [details]) (pan-by! vp dx dy & [d])
       (zoom-to! vp z & [at d]) (zoom-by! vp f & [at d]) (fit! vp r & [o d]) (reveal! vp r & [o d])
       (to-canvas vp x y) (to-screen vp pt) (rect-of vp el) (visible vp) (style vp st)
       (wheel! vp ev) (pointerdown! vp ev) (keydown! vp ev & [at])
       (bind-pan! vp el) (bind-findable! vp el)
     Helpers: findable-rest takes-space-selector wheel-unit points-center points-distance

   Usage in `store/define-primitive`:
     :live #{:viewport}
     :api (fn [ctx] (viewport/create-viewport ctx {:surface #((:element ctx) :surface)}))
     :slots {:surface {:on {:pointerdown (fn [ev {:keys [api]}] (viewport/pointerdown! api ev))
                            :wheel (fn [ev {:keys [api]}] (viewport/wheel! api ev))}}
             :content {:live (fn [st {:keys [api]}] {:style (p/-viewport-style api st)})}}"
  (:require
    [shadow.cljs.modern :as modern]
    [shadow.grove.ui.behavior.pointer :as pointer]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.math :as math]
    [shadow.grove.ui.protocols :as p]
    [shadow.grove.ui.store :as store]))

(def findable-rest 100000)

(def takes-space-selector
  (str "button, input, select, textarea, summary, a[href], "
       "[contenteditable]:not([contenteditable=\"false\"]), "
       "[role=\"button\"], [role=\"checkbox\"], [role=\"switch\"], [role=\"radio\"], "
       "[role=\"option\"], [role=\"menuitem\"], [role=\"menuitemcheckbox\"], "
       "[role=\"menuitemradio\"], [role=\"tab\"], [role=\"treeitem\"], "
       "[role=\"textbox\"], [role=\"searchbox\"], [role=\"combobox\"]"))

(defn wheel-unit [^js event ^js surface]
  (case (.-deltaMode event)
    1 16.0
    2 (double (if surface (.-clientHeight surface) 0))
    1.0))

(defn points-center [pts]
  (let [n (count pts)]
    (if (zero? n)
      {:x 0.0 :y 0.0}
      (let [sx (reduce (fn [s p] (+ s (:x p))) 0.0 pts)
            sy (reduce (fn [s p] (+ s (:y p))) 0.0 pts)]
        {:x (/ sx n)
         :y (/ sy n)}))))

(defn points-distance [pts]
  (if (> (count pts) 1)
    (let [p0 (nth pts 0)
          p1 (nth pts 1)]
      (js/Math.hypot (- (:x p0) (:x p1)) (- (:y p0) (:y p1))))
    0.0))

(modern/defclass ViewportBehavior
  (field store)
  (field vp-key)
  (field surface-fn)
  (field set-fn)
  (field env)
  (field min-zoom-fn)
  (field max-zoom-fn)
  (field clamp-fn)
  (field can-pan-fn)
  (field message-fn)
  (field on-panning-fn)
  (field pointers)
  (field gesture nil)
  (field stop-drag nil)
  (field ^boolean space-held? false)
  (field ^boolean panning? false)
  (field ^boolean engaged? false)
  (field ^boolean panned? false)
  (field down-x 0.0)
  (field down-y 0.0)
  (field findable-el nil)
  (field rested {:x 0.0 :y 0.0})

  (constructor [this ctx opts]
    (let [on-destroy (:on-destroy ctx)]
      (set! env (:env ctx))
      (set! store (:store ctx))
      (set! vp-key (or (:key opts) :viewport))
      (set! surface-fn (:surface opts))
      (set! set-fn (:set opts))
      (set! min-zoom-fn (:min-zoom opts))
      (set! max-zoom-fn (:max-zoom opts))
      (set! clamp-fn (:clamp opts))
      (set! can-pan-fn (:can-pan? opts))
      (set! message-fn (:message opts))
      (set! on-panning-fn (:on-panning-change opts))
      (set! pointers (js/Map.))
      (set! gesture nil)
      (set! stop-drag nil)
      (set! space-held? false)
      (set! panning? false)
      (set! engaged? false)
      (set! panned? false)
      (set! down-x 0.0)
      (set! down-y 0.0)
      (set! findable-el nil)
      (set! rested {:x 0.0 :y 0.0})
      (when (fn? on-destroy)
        (on-destroy #(.stop-active-gesture! this)))))

  Object
  (min-zoom [_]
    (double (if (fn? min-zoom-fn) (min-zoom-fn) 0.1)))

  (max-zoom [_]
    (double (if (fn? max-zoom-fn) (max-zoom-fn) 4.0)))

  (clamp-zoom [this z]
    (math/clamp (double z) (.min-zoom this) (.max-zoom this)))

  (surface-box [_]
    (if-let [^js el (when (fn? surface-fn) (surface-fn))]
      (let [^js r (.getBoundingClientRect el)]
        {:left (.-left r)
         :top (.-top r)
         :width (.-width r)
         :height (.-height r)})
      {:left 0.0 :top 0.0 :width 0.0 :height 0.0}))

  (mark-panning! [_]
    (let [active? (or space-held? panning?)]
      (when-let [^js el (when (fn? surface-fn) (surface-fn))]
        (if active?
          (.setAttribute el "data-panning" "")
          (.removeAttribute el "data-panning")))
      (when (fn? on-panning-fn)
        (on-panning-fn active?))))

  (stop-active-gesture! [_]
    (when stop-drag
      (stop-drag)))

  (restyle! [_]
    (store/store-touch! store))

  (points-vec [_]
    (let [acc (transient [])]
      (.forEach pointers (fn [v _] (conj! acc v)))
      (persistent! acc)))

  (begin-gesture! [this]
    (let [pts (.points-vec this)]
      (set! gesture {:center (points-center pts)
                     :distance (points-distance pts)
                     :view (p/-viewport-get this)})))

  (rect-of [this ^js el]
    (let [^js r (.getBoundingClientRect el)
          a (p/-viewport-to-canvas this (.-left r) (.-top r))
          b (p/-viewport-to-canvas this (.-right r) (.-bottom r))]
      {:left (:x a)
       :top (:y a)
       :right (:x b)
       :bottom (:y b)}))

  (wheel! [this ^js event]
    (when-let [^js surface (when (fn? surface-fn) (surface-fn))]
      (.preventDefault event)
      (let [unit (wheel-unit event surface)]
        (if (or (.-ctrlKey event) (.-metaKey event))
          (let [delta (math/clamp (* (.-deltaY event) unit) -50.0 50.0)]
            (p/-viewport-zoom-by! this
              (js/Math.exp (* (- delta) 0.01))
              {:x (.-clientX event) :y (.-clientY event)}
              {:reason :wheel :event event}))
          (p/-viewport-pan-by! this
            (* (- (.-deltaX event)) unit)
            (* (- (.-deltaY event)) unit)
            {:reason :wheel :event event})))))

  (pointerdown! [this ^js event]
    (let [^js surface (when (fn? surface-fn) (surface-fn))
          ptype (.-pointerType event)
          btn (.-button event)
          mouse? (= "mouse" ptype)
          touch? (= "touch" ptype)]
      (when (and surface
                 (or (not mouse?) (= 0 btn) (= 1 btn)))
        (let [vp-now (p/-viewport-get this)
              can-pan? (if (fn? can-pan-fn)
                         (boolean (can-pan-fn event vp-now))
                         true)
              pid (.-pointerId event)
              pt {:x (.-clientX event) :y (.-clientY event)}]
          ;; Allow single-finger touch passthrough when panning is currently disallowed
          ;; (e.g. bounded media at 1x), while still tracking the finger so a 2nd finger
          ;; immediately promotes into pinch-zoom!
          (when (or can-pan? touch? (pos? (.-size pointers)))
            (let [already-listening? (some? stop-drag)
                  ^js doc (or (.-ownerDocument surface) js/document)
                  ^js win (or (.-defaultView doc) js/window)
                  capture-all! (fn []
                                 (when (fn? (.-setPointerCapture surface))
                                   (.forEach pointers
                                     (fn [_ id]
                                       (try (.setPointerCapture surface id) (catch :default _))))))]
              (.set pointers pid pt)
              (when-not already-listening?
                (set! panned? false)
                (set! engaged? false)
                (set! down-x (:x pt))
                (set! down-y (:y pt)))
              (let [multi? (> (.-size pointers) 1)]
                (when (or can-pan? multi?)
                  (.preventDefault event)
                  (capture-all!)
                  (set! engaged? true)
                  (.begin-gesture! this)
                  (when multi?
                    (set! panned? true)
                    (when-not panning?
                      (set! panning? true)
                      (.mark-panning! this)))))
              (when-not already-listening?
                (let [end-ref (volatile! nil)
                      on-move (fn [^js e]
                                (let [mpid (.-pointerId e)]
                                  (when (.has pointers mpid)
                                    (if (and (= "mouse" (.-pointerType e))
                                             (zero? (.-buttons e)))
                                      (when-let [ef @end-ref] (ef))
                                      (do
                                        (.set pointers mpid {:x (.-clientX e) :y (.-clientY e)})
                                        (when (and engaged? gesture)
                                          (let [pts (.points-vec this)
                                                multi-now? (> (count pts) 1)]
                                            (when (and (not panned?)
                                                       (or multi-now?
                                                           (pointer/is-drag?
                                                             (- (.-clientX e) down-x)
                                                             (- (.-clientY e) down-y))))
                                              (set! panned? true))
                                            (when (and panned? (not panning?))
                                              (set! panning? true)
                                              (.mark-panning! this))
                                            (let [center (points-center pts)
                                                  {:keys [view distance] g-center :center} gesture]
                                              (if (and multi-now? (pos? distance))
                                                (let [dist-now (points-distance pts)
                                                      next-z (.clamp-zoom this (* (:zoom view) (/ dist-now distance)))
                                                      box (.surface-box this)
                                                      cx (/ (- (:x g-center) (:left box) (:x view)) (:zoom view))
                                                      cy (/ (- (:y g-center) (:top box) (:y view)) (:zoom view))]
                                                  (p/-viewport-set! this
                                                    {:x (- (:x center) (:left box) (* cx next-z))
                                                     :y (- (:y center) (:top box) (* cy next-z))
                                                     :zoom next-z}
                                                    {:reason :pinch :event e}))
                                                (when panned?
                                                  (p/-viewport-set! this
                                                    {:x (+ (:x view) (- (:x center) (:x g-center)))
                                                     :y (+ (:y view) (- (:y center) (:y g-center)))
                                                     :zoom (:zoom view)}
                                                    {:reason :drag :event e})))))))))))
                      on-up (fn [^js e]
                              (let [upid (.-pointerId e)]
                                (when (.has pointers upid)
                                  (.delete pointers upid)
                                  (when (and (fn? (.-hasPointerCapture surface))
                                             (.hasPointerCapture surface upid))
                                    (try (.releasePointerCapture surface upid) (catch :default _)))
                                  (if (pos? (.-size pointers))
                                    (let [vp-cur (p/-viewport-get this)
                                          still-pan? (if (fn? can-pan-fn)
                                                       (boolean (can-pan-fn e vp-cur))
                                                       true)]
                                      (if (or still-pan? (> (.-size pointers) 1))
                                        (do
                                          (set! engaged? true)
                                          (.begin-gesture! this))
                                        (do
                                          (set! engaged? false)
                                          (set! gesture nil)
                                          (when panning?
                                            (set! panning? false)
                                            (.mark-panning! this)))))
                                    (do
                                      (when panned?
                                        (pointer/swallow-next-click! doc))
                                      (when-let [ef @end-ref] (ef)))))))
                      on-blur (fn [_]
                                (when-let [ef @end-ref] (ef)))
                      end! (fn []
                             (.forEach pointers
                               (fn [_ id]
                                 (when (and (fn? (.-hasPointerCapture surface))
                                            (.hasPointerCapture surface id))
                                   (try (.releasePointerCapture surface id) (catch :default _)))))
                             (.clear pointers)
                             (set! gesture nil)
                             (set! engaged? false)
                             (set! panned? false)
                             (when panning?
                               (set! panning? false)
                               (.mark-panning! this))
                             (.removeEventListener doc "pointermove" on-move)
                             (.removeEventListener doc "pointerup" on-up)
                             (.removeEventListener doc "pointercancel" on-up)
                             (.removeEventListener win "blur" on-blur)
                             (set! stop-drag nil))]
                  (vreset! end-ref end!)
                  (.addEventListener doc "pointermove" on-move)
                  (.addEventListener doc "pointerup" on-up)
                  (.addEventListener doc "pointercancel" on-up)
                  (.addEventListener win "blur" on-blur)
                  (set! stop-drag end!)))))))))

  (keydown! [this ^js event at]
    (if (or (.-altKey event) (.-ctrlKey event) (.-metaKey event))
      false
      (let [factor (case (.-key event)
                     ("+" "=") 1.25
                     ("-" "_") 0.8
                     "0" 0
                     nil)]
        (if (nil? factor)
          false
          (do
            (.preventDefault event)
            (let [done? (if (pos? factor)
                          (p/-viewport-zoom-by! this factor at {:reason :zoom-key :event event})
                          (p/-viewport-zoom-to! this 1.0 at {:reason :zoom-key :event event}))]
              (when done?
                (let [z (:zoom (p/-viewport-get this))
                      msg (if (fn? message-fn)
                            (message-fn z)
                            (str "Zoom " (js/Math.round (* z 100.0)) "%"))]
                  (dom/announce! env msg)))
              true))))))

  (bind-pan! [this ^js el]
    (let [^js doc (or (.-ownerDocument el) js/document)
          ^js win (or (.-defaultView doc) js/window)
          hold! (fn [next?]
                  (when (not= space-held? next?)
                    (set! space-held? (boolean next?))
                    (.mark-panning! this)))
          offs [(dom/on el "keydown"
                  (fn [^js e]
                    (let [mod? (or (.-altKey e) (.-ctrlKey e) (.-metaKey e) (.-shiftKey e))
                          ^js t (first (when (fn? (.-composedPath e)) (.composedPath e)))]
                      (when (and (= " " (.-key e))
                                 (not mod?)
                                 (not (.-defaultPrevented e))
                                 (not (and t (fn? (.-closest t)) (.closest t takes-space-selector))))
                        (.preventDefault e)
                        (hold! true))))
                  nil)
                (dom/on doc "keyup"
                  (fn [^js e]
                    (when (= " " (.-key e))
                      (hold! false)))
                  nil)
                (dom/on win "blur" (fn [_] (hold! false)) nil)
                (dom/on el "pointerdown"
                  (fn [^js e]
                    (when (or (= 1 (.-button e))
                              (and space-held? (= 0 (.-button e))))
                      (.stopImmediatePropagation e)
                      (.pointerdown! this e)))
                  true)]]
      (fn []
        (hold! false)
        (doseq [off offs] (when off (off))))))

  (bind-findable! [this ^js el]
    (let [^js doc (or (.-ownerDocument el) js/document)
          ^js win (or (.-defaultView doc) js/window)
          ^js spacer (.createElement doc "div")
          bound? (volatile! true)
          frame (volatile! 0)
          focusing? (volatile! false)
          settle! (fn []
                    (when @bound?
                      (when-not (.-isConnected spacer)
                        (.append el spacer))
                      (let [rtl? (dom/is-rtl? el)]
                        (set! (.-scrollLeft el) (if rtl? (- findable-rest) findable-rest))
                        (set! (.-scrollTop el) findable-rest)
                        (let [at {:x (.-scrollLeft el) :y (.-scrollTop el)}]
                          (when (not= at rested)
                            (set! rested at)
                            (.restyle! this))))))
          on-focus-in (fn [_]
                        (vreset! focusing? true)
                        (.requestAnimationFrame win #(vreset! focusing? false)))
          on-scroll (fn [^js e]
                      (if (or (not (.-isConnected spacer))
                              (and (zero? (.-scrollLeft el)) (zero? (.-scrollTop el))))
                        (settle!)
                        (let [dx (- (.-scrollLeft el) (:x rested))
                              dy (- (.-scrollTop el) (:y rested))]
                          (when (or (not (zero? dx)) (not (zero? dy)))
                            (settle!)
                            (p/-viewport-pan-by! this (- dx) (- dy)
                              {:reason (if @focusing? :focus-in :find-in-page)
                               :event e})
                            (.cancelAnimationFrame win @frame)
                            (vreset! frame (.requestAnimationFrame win settle!))))))
          ^js ro (when (and win (.-ResizeObserver win))
                   (let [r (js/ResizeObserver. settle!)]
                     (.observe r el)
                     r))]
      (.setAttribute spacer "aria-hidden" "true")
      (set! (.. spacer -style -cssText)
        (str "position:absolute;inset-inline-start:" (* findable-rest 2) "px;"
             "inset-block-start:" (* findable-rest 2) "px;"
             "width:1px;height:1px;visibility:hidden;pointer-events:none"))
      (set! findable-el el)
      (set! rested {:x 0.0 :y 0.0})
      (settle!)
      (.addEventListener el "scroll" on-scroll)
      (.addEventListener el "focusin" on-focus-in)
      (fn []
        (vreset! bound? false)
        (.cancelAnimationFrame win @frame)
        (when ro (.disconnect ro))
        (.removeEventListener el "scroll" on-scroll)
        (.removeEventListener el "focusin" on-focus-in)
        (.remove spacer)
        (when (identical? findable-el el)
          (set! findable-el nil)
          (set! rested {:x 0.0 :y 0.0})
          (set! (.-scrollLeft el) 0)
          (set! (.-scrollTop el) 0)
          (.restyle! this)))))

  p/IViewport
  (-viewport-get [_]
    (or (get (store/store-get store) vp-key)
        {:x 0.0 :y 0.0 :zoom 1.0}))

  (-viewport-to-canvas [this client-x client-y]
    (math/viewport-to-canvas (p/-viewport-get this) (.surface-box this) client-x client-y))

  (-viewport-to-screen [this pt]
    (math/viewport-to-screen (p/-viewport-get this) (.surface-box this) pt))

  (-viewport-visible [this]
    (math/viewport-visible (p/-viewport-get this) (.surface-box this)))

  (-viewport-set! [this value details]
    (let [raw {:x (double (or (:x value) 0.0))
               :y (double (or (:y value) 0.0))
               :zoom (.clamp-zoom this (or (:zoom value) 1.0))}
          next-vp (if (fn? clamp-fn)
                    (clamp-fn raw (.surface-box this))
                    raw)
          cur (p/-viewport-get this)]
      (if (and (= (:x next-vp) (:x cur))
               (= (:y next-vp) (:y cur))
               (= (:zoom next-vp) (:zoom cur)))
        false
        (let [d (or details {:reason :imperative})]
          (if (fn? set-fn)
            (boolean (set-fn next-vp d))
            (do
              (store/store-set! store {vp-key next-vp})
              true))))))

  (-viewport-pan-by! [this dx dy details]
    (let [{:keys [x y zoom]} (p/-viewport-get this)]
      (p/-viewport-set! this {:x (+ x (double dx)) :y (+ y (double dy)) :zoom zoom} details)))

  (-viewport-zoom-to! [this zoom at details]
    (let [next-vp (math/viewport-zoom-to
                    (p/-viewport-get this)
                    (.surface-box this)
                    zoom
                    at
                    (.min-zoom this)
                    (.max-zoom this))]
      (p/-viewport-set! this next-vp details)))

  (-viewport-zoom-by! [this factor at details]
    (p/-viewport-zoom-to! this (* (:zoom (p/-viewport-get this)) (double factor)) at details))

  (-viewport-fit! [this rect fit-opts details]
    (let [next-vp (math/viewport-fit
                    (.surface-box this)
                    rect
                    (or fit-opts {})
                    (.min-zoom this)
                    (.max-zoom this))]
      (p/-viewport-set! this next-vp details)))

  (-viewport-reveal! [this rect reveal-opts details]
    (let [{:keys [dx dy]} (math/viewport-reveal-delta
                            (p/-viewport-get this)
                            (.surface-box this)
                            rect
                            (or reveal-opts {}))]
      (if (or (not (zero? dx)) (not (zero? dy)))
        (p/-viewport-pan-by! this dx dy (or details {:reason :focus-in}))
        false)))

  (-viewport-style [_ state]
    (let [{:keys [x y zoom]} (or (get state vp-key) {:x 0.0 :y 0.0 :zoom 1.0})
          at (if findable-el rested {:x 0.0 :y 0.0})]
      {:transform (str "translate(" (+ (double x) (:x at)) "px, " (+ (double y) (:y at)) "px) scale(" zoom ")")
       :transform-origin "0 0"
       :--canvas-zoom (str zoom)})))

(defn create-viewport
  "Creates a `ViewportBehavior` implementing `p/IViewport` on `ctx`.
   Options:
     :key               - store state key holding `{:x :y :zoom}` (default `:viewport`; put in `:live`)
     :surface           - (fn [] surface-el)
     :set               - optional (fn [next-vp details] bool); pass `(:change ctx)` to make controllable
     :min-zoom          - optional (fn [] num) (default 0.1)
     :max-zoom          - optional (fn [] num) (default 4.0)
     :clamp             - optional (fn [vp box] clamped-vp) for bounded media frames
     :can-pan?          - optional (fn [event vp] bool) (default always true)
     :message           - optional (fn [zoom] string) for screen-reader zoom announcements
     :on-panning-change - optional (fn [panning?] ...)"
  [ctx opts]
  (ViewportBehavior. ctx opts))

(defn get-viewport [vp] (p/-viewport-get vp))
(defn to-canvas [vp client-x client-y] (p/-viewport-to-canvas vp client-x client-y))
(defn to-screen [vp pt] (p/-viewport-to-screen vp pt))
(defn rect-of [^ViewportBehavior vp el] (.rect-of vp el))
(defn visible [vp] (p/-viewport-visible vp))

(defn set-viewport!
  ([vp value] (p/-viewport-set! vp value {:reason :imperative}))
  ([vp value details] (p/-viewport-set! vp value details)))

(defn pan-by!
  ([vp dx dy] (p/-viewport-pan-by! vp dx dy {:reason :imperative}))
  ([vp dx dy details] (p/-viewport-pan-by! vp dx dy details)))

(defn zoom-to!
  ([vp zoom] (p/-viewport-zoom-to! vp zoom nil {:reason :imperative}))
  ([vp zoom at] (p/-viewport-zoom-to! vp zoom at {:reason :imperative}))
  ([vp zoom at details] (p/-viewport-zoom-to! vp zoom at details)))

(defn zoom-by!
  ([vp factor] (p/-viewport-zoom-by! vp factor nil {:reason :imperative}))
  ([vp factor at] (p/-viewport-zoom-by! vp factor at {:reason :imperative}))
  ([vp factor at details] (p/-viewport-zoom-by! vp factor at details)))

(defn fit!
  ([vp rect] (p/-viewport-fit! vp rect {} {:reason :imperative}))
  ([vp rect fit-opts] (p/-viewport-fit! vp rect fit-opts {:reason :imperative}))
  ([vp rect fit-opts details] (p/-viewport-fit! vp rect fit-opts details)))

(defn reveal!
  ([vp rect] (p/-viewport-reveal! vp rect {} {:reason :focus-in}))
  ([vp rect reveal-opts] (p/-viewport-reveal! vp rect reveal-opts {:reason :focus-in}))
  ([vp rect reveal-opts details] (p/-viewport-reveal! vp rect reveal-opts details)))

(defn wheel! [^ViewportBehavior vp event] (.wheel! vp event))
(defn pointerdown! [^ViewportBehavior vp event] (.pointerdown! vp event))
(defn keydown!
  ([^ViewportBehavior vp event] (.keydown! vp event nil))
  ([^ViewportBehavior vp event at] (.keydown! vp event at)))
(defn bind-pan! [^ViewportBehavior vp el] (.bind-pan! vp el))
(defn bind-findable! [^ViewportBehavior vp el] (.bind-findable! vp el))
(defn style [vp state] (p/-viewport-style vp state))
