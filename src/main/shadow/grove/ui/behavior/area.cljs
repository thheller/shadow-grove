(ns shadow.grove.ui.behavior.area
  "Two-dimensional direct-manipulation surface behavior (color pads, XY mixers, pan minimaps).

   Factory & `p/IArea` wrappers (`[area ...]`):
   - `(create-area ctx opts)` -> `AreaBehavior` implementing `p/IArea`:
       :value      - (fn [state] {:x num :y num})
       :set        - (fn [{:keys [x y]} details] bool)
       :on-commit  - optional (fn [{:keys [x y]} details])
       :x / :y     - optional (fn [] {:min :max :step :label}) (default 0..1, step 0.01)
       :invert-y?  - true (default: y=0 bottom, y=1 top) or false (top-down)
       :disabled?  - optional (fn [] bool)
       :value-text - optional (fn [{:keys [x y]}] string)
   - `set-value!` ([area v] / [area v details]), `pointerdown!` [area ev el],
     `keydown!` [area ev], `fractions` [area state], `thumb-style` [area state],
     `thumb-attrs` [area state]. Helpers: `normalize-axis`, `axis-fraction`.

   Usage:
     (store/define-primitive
       {:name :pad :state (fn [_] {:pos {:x 0.5 :y 0.5}})
        :api (fn [ctx]
               (area/create-area ctx
                 {:value :pos :set (fn [v d] ((:change ctx) :pos v d))}))
        :slots {:track {:on {:pointerdown (fn [e {:keys [api el]}] (area/pointerdown! api e el))
                             :keydown (fn [e {:keys [api]}] (area/keydown! api e))}}
                :thumb {:attrs (fn [st {:keys [api]}] (area/thumb-attrs api st))
                        :style (fn [st {:keys [api]}] (area/thumb-style api st))}}})"
  (:require
    [shadow.cljs.modern :as modern]
    [shadow.grove.ui.behavior.pointer :as pointer]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.math :as math]
    [shadow.grove.ui.protocols :as p]
    [shadow.grove.ui.store :as store]))

(defn normalize-axis [axis]
  (let [mn (double (if (number? (:min axis)) (:min axis) 0.0))
        mx (double (if (number? (:max axis)) (:max axis) 1.0))
        st (let [s (double (if (number? (:step axis)) (:step axis) 0.01))]
             (if (pos? s) s 0.01))]
    {:min mn
     :max (max mn mx)
     :step st
     :label (:label axis)}))

(defn axis-fraction [v {:keys [min max]}]
  (let [span (- max min)]
    (if (zero? span)
      0.0
      (math/clamp (/ (- (double v) min) span) 0.0 1.0))))

(modern/defclass AreaBehavior
  (field store)
  (field destroying-fn)
  (field value-fn)
  (field set-fn)
  (field on-commit-fn)
  (field x-fn)
  (field y-fn)
  (field disabled-fn)
  (field value-text-fn)
  (field ^boolean invert-y? true)
  (field ^pointer/DragSession drags)

  (constructor [_ ctx opts]
    (set! store (:store ctx))
    (set! destroying-fn (or (:destroying? ctx) (constantly false)))
    (set! value-fn (:value opts))
    (set! set-fn (:set opts))
    (set! on-commit-fn (:on-commit opts))
    (set! x-fn (:x opts))
    (set! y-fn (:y opts))
    (set! disabled-fn (:disabled? opts))
    (set! value-text-fn (:value-text opts))
    (set! invert-y? (if (contains? opts :invert-y?) (boolean (:invert-y? opts)) true))
    (set! drags (pointer/create-drag-session (:on-destroy ctx))))

  Object
  (x-axis [_]
    (normalize-axis (when (fn? x-fn) (x-fn))))

  (y-axis [_]
    (normalize-axis (when (fn? y-fn) (y-fn))))

  (is-disabled? [_]
    (boolean (and (fn? disabled-fn) (disabled-fn))))

  (current-value [_]
    (value-fn (store/store-get store)))

  (point-at [this ^js el client-x client-y]
    (let [^js rect (.getBoundingClientRect el)
          w (.-width rect)
          h (.-height rect)
          raw-fx (if (pos? w) (/ (- client-x (.-left rect)) w) 0.0)
          fx (math/clamp (if (dom/is-rtl? el) (- 1.0 raw-fx) raw-fx) 0.0 1.0)
          raw-fy (if (pos? h) (/ (- client-y (.-top rect)) h) 0.0)
          fy (math/clamp (if invert-y? (- 1.0 raw-fy) raw-fy) 0.0 1.0)
          ax (.x-axis this)
          ay (.y-axis this)]
      {:x (+ (:min ax) (* fx (- (:max ax) (:min ax))))
       :y (+ (:min ay) (* fy (- (:max ay) (:min ay))))}))

  p/IArea
  (-area-set! [this next-val details]
    (let [ax (.x-axis this)
          ay (.y-axis this)
          snapped {:x (math/snap-value (:x next-val) (:min ax) (:max ax) (:step ax))
                   :y (math/snap-value (:y next-val) (:min ay) (:max ay) (:step ay))}
          cur (.current-value this)]
      (if (and (= (:x snapped) (:x cur)) (= (:y snapped) (:y cur)))
        false
        (boolean (set-fn snapped (or details {:reason :imperative}))))))

  (-area-pointerdown! [this ^js event ^js el]
    (when (and el (.accepts? drags event) (not (.is-disabled? this)))
      (.preventDefault event)
      (p/-area-set! this (.point-at this el (.-clientX event) (.-clientY event))
        {:reason :track-press :event event})
      (when-let [^js thumb (.querySelector el "[data-area-thumb]")]
        (dom/move-focus! thumb {:prevent-scroll? true}))
      (let [reason-ref (volatile! :track-press)
            unsub (store/store-subscribe store
                    (fn [_]
                      (when (.is-disabled? this)
                        (.cancel! drags)))
                    {})]
        (.start! drags el event
          {:on-move (fn [{:keys [x y event]}]
                      (when (p/-area-set! this (.point-at this el x y)
                              {:reason :drag :event event})
                        (vreset! reason-ref :drag)))
           :on-end (fn [end-ev _canceled?]
                     (unsub)
                     (when (and (fn? on-commit-fn) (not (destroying-fn)))
                       (on-commit-fn (.current-value this)
                         {:reason @reason-ref :event end-ev})))}))))

  (-area-keydown! [this ^js event]
    (if (or (.-defaultPrevented event)
            (.is-disabled? this)
            (.-altKey event)
            (.-ctrlKey event)
            (.-metaKey event))
      false
      (let [ax (.x-axis this)
            ay (.y-axis this)
            cur (.current-value this)
            times (if (.-shiftKey event) 10.0 1.0)
            target (.-target event)
            rtl? (boolean (and target (instance? js/Element target) (dom/is-rtl? target)))
            y-up-sign (if invert-y? 1.0 -1.0)
            next-val
            (case (.-key event)
              ("ArrowLeft" "ArrowRight")
              (let [sign (* (if (= "ArrowRight" (.-key event)) 1.0 -1.0)
                            (if rtl? -1.0 1.0))]
                (assoc cur :x (+ (:x cur) (* sign (:step ax) times))))

              ("ArrowUp" "ArrowDown")
              (let [sign (* (if (= "ArrowUp" (.-key event)) 1.0 -1.0) y-up-sign)]
                (assoc cur :y (+ (:y cur) (* sign (:step ay) times))))

              ("PageUp" "PageDown")
              (let [sign (* (if (= "PageUp" (.-key event)) 1.0 -1.0) y-up-sign)
                    span (/ (- (:max ay) (:min ay)) 10.0)]
                (assoc cur :y (+ (:y cur) (* sign span))))

              "Home"
              (assoc cur :x (:min ax))

              "End"
              (assoc cur :x (:max ax))

              nil)]
        (if-not next-val
          false
          (do
            (.preventDefault event)
            (when (p/-area-set! this next-val {:reason :step-key :event event})
              (when (fn? on-commit-fn)
                (on-commit-fn (.current-value this) {:reason :step-key :event event})))
            true)))))

  (-area-fractions [this state]
    (let [cur (value-fn state)]
      {:x (axis-fraction (:x cur) (.x-axis this))
       :y (axis-fraction (:y cur) (.y-axis this))}))

  (-area-thumb-style [this state]
    (let [{fx :x fy :y} (p/-area-fractions this state)
          pct (fn [n] (/ (js/Math.round (* n 10000.0)) 100.0))
          top-f (if invert-y? (- 1.0 fy) fy)]
      {:position "absolute"
       :inset-inline-start (str (pct fx) "%")
       :top (str (pct top-f) "%")
       :--area-x (str fx)
       :--area-y (str fy)}))

  (-area-thumb-attrs [this state]
    (let [cur (value-fn state)
          ax (.x-axis this)
          ay (.y-axis this)
          dis? (.is-disabled? this)
          pct-str (fn [n axis] (str (js/Math.round (* (axis-fraction n axis) 100.0)) "%"))
          text (if (fn? value-text-fn)
                 (value-text-fn cur)
                 (str (or (:label ax) "X") " " (pct-str (:x cur) ax) ", "
                      (or (:label ay) "Y") " " (pct-str (:y cur) ay)))]
      {:tabindex (if dis? "-1" "0")
       :aria-roledescription "2D slider"
       :aria-valuemin (str (:min ax))
       :aria-valuemax (str (:max ax))
       :aria-valuenow (str (:x cur))
       :aria-valuetext text
       :aria-disabled (when dis? "true")
       :data-area-thumb ""})))

(defn create-area
  "Creates an `AreaBehavior` implementing `p/IArea` on `ctx`.
   Options:
     :value      - (fn [state] {:x num :y num})
     :set        - (fn [{:keys [x y]} details] bool)
     :on-commit  - optional (fn [{:keys [x y]} details])
     :x / :y     - optional fns returning {:min :max :step :label} (default 0..1 step 0.01)
     :invert-y?  - when true (default), y=0 is bottom and y=1 is top;
                   pass false for top-down image/minimap coordinates
     :disabled?  - optional (fn [] bool)
     :value-text - optional (fn [{:keys [x y]}] string)"
  [ctx opts]
  (AreaBehavior. ctx opts))

(defn set-value!
  ([area next-val] (p/-area-set! area next-val {:reason :imperative}))
  ([area next-val details] (p/-area-set! area next-val details)))

(defn pointerdown! [area event el]
  (p/-area-pointerdown! area event el))

(defn keydown! [area event]
  (p/-area-keydown! area event))

(defn fractions [area state]
  (p/-area-fractions area state))

(defn thumb-style [area state]
  (p/-area-thumb-style area state))

(defn thumb-attrs [area state]
  (p/-area-thumb-attrs area state))
