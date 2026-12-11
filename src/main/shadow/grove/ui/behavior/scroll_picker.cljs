(ns shadow.grove.ui.behavior.scroll-picker
  "Wheel/drum scroll picker behavior: detects the centered `[role=\"option\"]` in a scroll
   container, writes `--picker-offset` CSS vars, supports mouse drag coasting and PageUp/PageDown.

   Public API:
     (bind-scroll-picker! list-el & [{:keys [orientation on-select]}]) -> cleanup-fn
       :orientation - :vertical (default) or :horizontal (or inferred from `aria-orientation`)
       :on-select   - (fn [index {:keys [el event]}]) fired when centered option changes
     (picker-position centers at) -> continuous fractional option index
     (nearest-enabled position cnt disabled-fn) -> nearest enabled index or -1

   Usage in `store/define-primitive` (or standalone `:bind`):
     :slots
     {:list
      {:attrs (fn [_ _] {:role \"listbox\"})
       :bind (fn [el {:keys [api]}]
               (scroll-picker/bind-scroll-picker! el
                 {:orientation :vertical
                  :on-select (fn [idx {:keys [event]}] (.select-index! api idx event))}))}}"
  (:require
    [shadow.grove.ui.behavior.gesture :as gesture]
    [shadow.grove.ui.behavior.pointer :as pointer]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.math :as math]))

(def ^:private rest-timeout-ms 120)
(def ^:private deceleration-rate 0.998)

(defn picker-position
  "Computes continuous fractional option index corresponding to scroll center `at`
   given sorted item `centers`."
  [centers at]
  (let [n (count centers)
        last-i (dec n)]
    (if (< last-i 1)
      0.0
      (let [at (double at)
            lo (loop [l 0
                      h (dec last-i)]
                 (if (< l h)
                   (let [mid (unsigned-bit-shift-right (+ l h 1) 1)]
                     (if (<= (double (nth centers mid)) at)
                       (recur mid h)
                       (recur l (dec mid))))
                   l))
            c0 (double (nth centers lo))
            c1 (double (nth centers (inc lo)))
            span (- c1 c0)]
        (if (pos? span)
          (+ lo (/ (- at c0) span))
          (double lo))))))

(defn nearest-enabled
  "Finds the nearest enabled option index to continuous `position` in `[0, count)`, or `-1`."
  [position cnt disabled-fn]
  (if (<= cnt 0)
    -1
    (let [pos-d (double position)
          start (math/clamp (js/Math.round pos-d) 0 (dec cnt))
          lean (if (>= pos-d start) 1 -1)]
      (loop [dist 0]
        (if (= dist cnt)
          -1
          (let [near (+ start (* dist lean))
                far (- start (* dist lean))]
            (cond
              (and (>= near 0) (< near cnt) (not (disabled-fn near))) near
              (and (>= far 0) (< far cnt) (not (disabled-fn far))) far
              :else (recur (inc dist)))))))))

(defn- disabled-option? [^js el]
  (= "true" (.getAttribute el "aria-disabled")))

(defn- prefers-reduced-motion? []
  (boolean
    (and (exists? js/matchMedia)
         (.-matches (js/matchMedia "(prefers-reduced-motion: reduce)")))))

(defn bind-scroll-picker!
  "Binds wheel/scroll-picker selection behavior to scroll container `list-el`.
   Options:
     :orientation - :vertical (default) or :horizontal (or inferred from `aria-orientation`)
     :on-select   - (fn [index {:keys [el event]}]) called when the centered option changes
   Returns a zero-arg cleanup function."
  ([^js list-el] (bind-scroll-picker! list-el nil))
  ([^js list-el {:keys [orientation on-select]}]
   (let [^js doc (.-ownerDocument list-el)
         ^js view (or (.-defaultView doc) js/window)
         supports-scrollend? (js-in "onscrollend" list-el)
         tracker (gesture/create-velocity-tracker)
         vertical? (volatile! true)
         rtl? (volatile! false)
         items (volatile! [])
         centers (volatile! [])
         sized? (volatile! false)
         painted (volatile! [])
         position (volatile! 0.0)
         selected (volatile! -1)
         target (volatile! nil)
         scrolling? (volatile! false)
         touching? (volatile! false)
         rest-missed? (volatile! false)
         last-event (volatile! nil)
         frame (volatile! 0)
         rest-timer (volatile! 0)
         drag (volatile! nil)
         off-drag (volatile! [])
         observed (js/Set.)
         overridden (js/Map.)
         resizes-ref (volatile! nil)
         override-style! (fn [prop v]
                           (when-not (.has overridden prop)
                             (.set overridden prop
                               [(.. list-el -style (getPropertyValue prop))
                                (.. list-el -style (getPropertyPriority prop))]))
                           (.. list-el -style (setProperty prop v)))
         restore-style! (fn [prop]
                          (when-let [[v prio] (.get overridden prop)]
                            (.delete overridden prop)
                            (.. list-el -style (setProperty prop v prio))))
         read-scroll (fn []
                       (if @vertical?
                         (.-scrollTop list-el)
                         (if @rtl? (- (.-scrollLeft list-el)) (.-scrollLeft list-el))))
         view-size (fn [] (if @vertical? (.-clientHeight list-el) (.-clientWidth list-el)))
         max-scroll (fn []
                      (if @vertical?
                        (- (.-scrollHeight list-el) (.-clientHeight list-el))
                        (- (.-scrollWidth list-el) (.-clientWidth list-el))))
         along (fn [^js ev]
                 (if @vertical?
                   (.-clientY ev)
                   (if @rtl? (- (.-clientX ev)) (.-clientX ev))))
         busy? (fn [] (boolean (or @scrolling? @touching? (:moved? @drag))))
         write-scroll! (fn [to behavior]
                         (let [b (or behavior "instant")]
                           (if @vertical?
                             (.scrollTo list-el #js {:top to :behavior b})
                             (.scrollTo list-el #js {:left (if @rtl? (- to) to) :behavior b}))))
         measure! (fn []
                    (let [orient (or orientation
                                     (when-let [ao (.getAttribute list-el "aria-orientation")]
                                       (keyword ao)))
                          v? (not= orient :horizontal)
                          r? (and (not v?) (dom/is-rtl? list-el))
                          its (vec (js/Array.from (.querySelectorAll list-el "[role=\"option\"]")))
                          ^js box (.getBoundingClientRect list-el)
                          sz (if v? (.-height box) (.-width box))
                          lay (if v? (.-offsetHeight list-el) (.-offsetWidth list-el))
                          sc (if (and (pos? sz) (> (js/Math.abs (- lay sz)) 0.5)) (/ lay sz) 1.0)
                          _ (do (vreset! vertical? v?)
                                (vreset! rtl? r?)
                                (vreset! items its)
                                (vreset! painted [])
                                (vreset! sized? (pos? sz)))
                          at (read-scroll)
                          ctrs (mapv (fn [^js item]
                                       (let [^js rect (.getBoundingClientRect item)
                                             off (if v?
                                                   (- (* (- (+ (.-top rect) (/ (.-height rect) 2.0)) (.-top box)) sc)
                                                      (.-clientTop list-el))
                                                   (- (* (- (+ (.-left rect) (/ (.-width rect) 2.0)) (.-left box)) sc)
                                                      (.-clientLeft list-el)))]
                                         (+ (if r? (- (.-clientWidth list-el) off) off) at)))
                                     its)]
                      (vreset! centers ctrs)
                      (when-let [^js ro @resizes-ref]
                        (doseq [^js item its]
                          (when-not (.has observed item)
                            (.add observed item)
                            (.observe ro item)))
                        (doseq [^js item (js/Array.from observed)]
                          (when-not (.-isConnected item)
                            (.delete observed item)
                            (.unobserve ro item))))))
         paint! (fn []
                  (vreset! frame 0)
                  (let [at (+ (read-scroll) (/ (view-size) 2.0))
                        ctrs @centers
                        pos0 (picker-position ctrs at)
                        nearest (js/Math.round pos0)
                        ctr-n (if (and (>= nearest 0) (< nearest (count ctrs)))
                                (nth ctrs nearest)
                                js/Infinity)
                        pos (if (< (js/Math.abs (- ctr-n at)) 1.0) (double nearest) pos0)
                        its @items]
                    (vreset! position pos)
                    (loop [i 0
                           p @painted]
                      (if (= i (count its))
                        (vreset! painted p)
                        (let [off-str (str (/ (js/Math.round (* (- i pos) 1000.0)) 1000.0))
                              prev-s (get p i)]
                          (when (not= prev-s off-str)
                            (.. ^js (nth its i) -style (setProperty "--picker-offset" off-str)))
                          (recur (inc i) (assoc p i off-str)))))))
         focus-along! (fn [^js el]
                        (let [^js act (dom/active-element)]
                          (when (and act
                                     (not (identical? act el))
                                     (some #(identical? % act) @items)
                                     (.hasAttribute el "tabindex"))
                            (dom/move-focus! el {:prevent-scroll? true}))))
         select! (fn [idx ev]
                   (vreset! selected idx)
                   (let [^js el (nth @items idx nil)]
                     (when (and el on-select)
                       (on-select idx {:el el :event ev}))
                     (when el (focus-along! el))))
         arrive! (fn []
                   (vreset! target nil)
                   (restore-style! "scroll-snap-type"))
         on-rest-ref (volatile! nil)
         wheel-at (volatile! js/-Infinity)
         wheel-held? (volatile! false)
         wheel-holds? (fn []
                        (let [h (< (- (.now js/performance) @wheel-at) rest-timeout-ms)]
                          (vreset! wheel-held? h)
                          h))
         wait-for-rest! (fn []
                          (.clearTimeout view @rest-timer)
                          (when (or (not supports-scrollend?) (some? @target) @wheel-held?)
                            (vreset! rest-timer
                              (.setTimeout view (fn [] (when-let [f @on-rest-ref] (f))) rest-timeout-ms))))
         center-on! (fn [idx animate?]
                      (let [ctrs @centers]
                        (when (and (>= idx 0) (< idx (count ctrs)))
                          (let [to (math/clamp (- (nth ctrs idx) (/ (view-size) 2.0)) 0.0 (max 0.0 (max-scroll)))]
                            (if (< (js/Math.abs (- to (read-scroll))) 1.0)
                              (arrive!)
                              (do
                                (vreset! target to)
                                (write-scroll! to (if (and animate? (not (prefers-reduced-motion?))) "smooth" "instant"))
                                (wait-for-rest!)))))))
         selected-index (fn []
                          (let [its @items]
                            (loop [i 0]
                              (cond
                                (= i (count its)) -1
                                (= "true" (.getAttribute ^js (nth its i) "aria-selected")) i
                                :else (recur (inc i))))))
         follow! (fn []
                   (paint!)
                   (let [its @items]
                     (when (and (nil? @target) @scrolling? (seq its))
                       (let [idx (math/clamp (js/Math.round @position) 0 (dec (count its)))]
                         (when (and (not= idx @selected) (not (disabled-option? (nth its idx))))
                           (select! idx @last-event))))))
         settle-at! (fn [at ev]
                      (let [its @items
                            idx (nearest-enabled at (count its) #(disabled-option? (nth its %)))]
                        (if (= idx -1)
                          (arrive!)
                          (do
                            (when (not= idx @selected)
                              (select! idx ev))
                            (center-on! idx true)))))
         on-resize! (fn []
                      (measure!)
                      (when (and (not= @selected -1) (not (busy?)) (nil? @target))
                        (center-on! @selected false))
                      (paint!))
         on-rest! (fn []
                    (.clearTimeout view @rest-timer)
                    (cond
                      (some? @target)
                      (do
                        ;; WebKit can drop a smooth scroll started during initial layout; snap to target
                        (when (>= (js/Math.abs (- (read-scroll) @target)) 1.0)
                          (write-scroll! @target "instant"))
                        (arrive!))

                      (or (not @scrolling?) (:moved? @drag)) nil
                      @touching? (vreset! rest-missed? true)
                      (wheel-holds?) (wait-for-rest!)
                      :else (do
                              (vreset! scrolling? false)
                              (paint!)
                              (settle-at! @position @last-event))))
         _ (vreset! on-rest-ref on-rest!)
         on-scroll (fn [^js ev]
                     (if-not @sized?
                       (on-resize!)
                       (do
                         (cond
                           (some? @target)
                           (if (< (js/Math.abs (- (read-scroll) @target)) 1.0)
                             (arrive!)
                             (wait-for-rest!))

                           (not (:moved? @drag))
                           (do
                             (vreset! scrolling? true)
                             (vreset! last-event ev)
                             (wait-for-rest!)))
                         (when (zero? @frame)
                           (vreset! frame (.requestAnimationFrame view follow!))))))
         on-scrollend (fn [_]
                        (when (or (nil? @target) (< (js/Math.abs (- (read-scroll) @target)) 1.0))
                          (on-rest!)))
         on-wheel (fn [^js ev]
                    (let [shifted? (and (.-shiftKey ev) (zero? (.-deltaX ev)))
                          sideways (if shifted? (.-deltaY ev) (.-deltaX ev))
                          down (if shifted? 0 (.-deltaY ev))
                          along-axis? (not (zero? (if vertical? down sideways)))]
                      (when along-axis?
                        (vreset! wheel-at (.now js/performance))
                        (vreset! target nil))))
         on-touchstart (fn [_]
                         (vreset! touching? true)
                         (vreset! rest-missed? false)
                         (vreset! target nil))
         on-touchend (fn [_]
                       (vreset! touching? false)
                       (when @rest-missed?
                         (vreset! rest-missed? false)
                         (on-rest!)))
         on-pointermove (fn [^js ev]
                          (when-let [d @drag]
                            (when (= (.-pointerId ev) (:id d))
                              (let [at (along ev)]
                                (if (or (:moved? d)
                                        (>= (js/Math.abs (- at (:from d))) pointer/drag-threshold))
                                  (do
                                    (when-not (:moved? d)
                                      (vreset! drag (assoc d :moved? true))
                                      (vreset! scrolling? true)
                                      (override-style! "scroll-snap-type" "none")
                                      (override-style! "user-select" "none")
                                      (when-let [sel (.getSelection doc)] (.removeAllRanges sel))
                                      (try (.setPointerCapture list-el (.-pointerId ev)) (catch :default _)))
                                    (gesture/track-sample! tracker (.-timeStamp ev) at)
                                    (vreset! last-event ev)
                                    (write-scroll! (- (:scroll d) (- at (:from d))) "instant"))
                                  nil)))))
         on-pointerup (fn [^js ev]
                        (when-let [d @drag]
                          (when (= (.-pointerId ev) (:id d))
                            (vreset! drag nil)
                            (doseq [off @off-drag] (when off (off)))
                            (vreset! off-drag [])
                            (when (:moved? d)
                              (restore-style! "user-select")
                              (pointer/swallow-next-click! doc)
                              (vreset! scrolling? false)
                              (let [vel (if (= "pointercancel" (.-type ev))
                                          0.0
                                          (gesture/current-velocity tracker (.-timeStamp ev)))
                                    coast (math/clamp
                                            (- (read-scroll) (gesture/project-distance vel deceleration-rate))
                                            0.0
                                            (max 0.0 (max-scroll)))]
                                (settle-at! (picker-position @centers (+ coast (/ (view-size) 2.0))) ev))))))
         on-pointerdown (fn [^js ev]
                          (vreset! target nil)
                          (when (and (not= "touch" (.-pointerType ev))
                                     (zero? (.-button ev))
                                     (nil? @drag)
                                     (not (and (identical? (.-target ev) list-el)
                                               (or (> (.-offsetX ev) (.-clientWidth list-el))
                                                   (> (.-offsetY ev) (.-clientHeight list-el))))))
                            (let [from (along ev)]
                              (vreset! drag {:id (.-pointerId ev)
                                             :from from
                                             :scroll (read-scroll)
                                             :moved? false})
                              (gesture/reset-tracker! tracker)
                              (gesture/track-sample! tracker (.-timeStamp ev) from)
                              (vreset! off-drag
                                [(dom/on doc "pointermove" on-pointermove true)
                                 (dom/on doc "pointerup" on-pointerup true)
                                 (dom/on doc "pointercancel" on-pointerup true)]))))
         on-mousedown (fn [^js ev]
                        (let [^js t (.-target ev)]
                          (when (and t (fn? (.-closest t)) (.closest t "[role=\"option\"]"))
                            (.preventDefault ev))))
         on-keydown (fn [^js ev]
                      (let [dir (case (.-key ev) "PageDown" 1 "PageUp" -1 0)
                            its @items]
                        (when (and (not (zero? dir))
                                   (not (.-defaultPrevented ev))
                                   (>= (count its) 2)
                                   (.contains list-el (.-target ev)))
                          (.preventDefault ev)
                          (let [ctrs @centers
                                spacing (/ (- (peek ctrs) (first ctrs)) (dec (count its)))
                                page (if (pos? spacing) (max 1 (dec (js/Math.round (/ (view-size) spacing)))) 1)
                                from (if (= @selected -1) (js/Math.round @position) @selected)]
                            (settle-at! (math/clamp (+ from (* dir page)) 0 (dec (count its))) ev)))))
         on-mutations (fn [^js muts]
                        (when (some (fn [^js m]
                                      (or (= "childList" (.-type m))
                                          (not= "aria-selected" (.-attributeName m))))
                                    (js/Array.from muts))
                          (measure!)
                          (paint!))
                        (let [idx (selected-index)]
                          (when (and (not= idx -1) (not= idx @selected) (not (busy?)))
                            (let [anim? (not= @selected -1)]
                              (vreset! selected idx)
                              (focus-along! (nth @items idx))
                              (center-on! idx anim?)))))
         ^js ro (when (.-ResizeObserver view) (js/ResizeObserver. (fn [_] (on-resize!))))
         ^js mo (when (.-MutationObserver view) (js/MutationObserver. on-mutations))]
     (vreset! resizes-ref ro)
     (measure!)
     (when ro (.observe ro list-el))
     (when mo (.observe mo list-el #js {:subtree true
                                        :childList true
                                        :attributeFilter #js ["aria-selected" "aria-orientation" "role"]}))
     (vreset! selected (selected-index))
     (when (not= @selected -1)
       (center-on! @selected false))
     (paint!)
     (let [offs (cond-> [(dom/on list-el "scroll" on-scroll #js {:passive true})
                         (dom/on list-el "wheel" on-wheel #js {:passive true})
                         (dom/on list-el "touchstart" on-touchstart #js {:passive true})
                         (dom/on list-el "touchend" on-touchend #js {:passive true})
                         (dom/on list-el "touchcancel" on-touchend #js {:passive true})
                         (dom/on list-el "pointerdown" on-pointerdown nil)
                         (dom/on list-el "mousedown" on-mousedown nil)
                         (dom/on doc "keydown" on-keydown nil)]
                  supports-scrollend? (conj (dom/on list-el "scrollend" on-scrollend nil)))]
       (fn []
         (doseq [off offs] (when off (off)))
         (doseq [off @off-drag] (when off (off)))
         (vreset! off-drag [])
         (when ro (.disconnect ro))
         (when mo (.disconnect mo))
         (.cancelAnimationFrame view @frame)
         (.clearTimeout view @rest-timer)
         (restore-style! "user-select")
         (arrive!)
         (doseq [^js item @items]
           (.. item -style (removeProperty "--picker-offset"))))))))
