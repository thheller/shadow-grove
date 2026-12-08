(ns shadow.grove.ui.behavior.gesture
  "Pure CLJS gesture physics and motion calculations (Node & browser compatible).

   Exports:
   - Velocity tracking (`VelocityTracker`): `(create-velocity-tracker opts?)`
     (`:horizon` 70, `:stale-after` 40, `:max-speed` 8, `:capacity` 20),
     `track-sample!` [t time pos], `current-velocity` [t now], `reset-tracker!` [t],
     `linear-slope`, `least-squares-velocity`.
   - Momentum projection & snapping: `project-distance` [velocity rate],
     `nearest-index` [candidates val], `first-beyond`,
     `choose-snap-target` `{:extent :velocity :candidates :min-fling-velocity :rate :skip-snap-points?}`.
   - Damped spring solver: `solve-spring` [response damping-ratio displacement velocity],
     `settle-time` [solver opts?], `spring-linear-easing` [solver from to duration step?].
   - Rubber-band & radial sectors: `ios-rubber-band-coefficient`, `rubber-band`,
     `rubber-band-inverse`, `rubber-band-slope`, `sector-of` [dx dy count opts?].

   Usage (standalone fling + spring easing):
     (let [vt (gesture/create-velocity-tracker)]
       ;; on move: (gesture/track-sample! vt (.-timeStamp ev) offset)
       (let [v (gesture/current-velocity vt (js/performance.now))
             idx (gesture/choose-snap-target {:extent offset :velocity v :candidates [0 240]})
             sp (gesture/solve-spring 0.35 0.9 (- offset (nth [0 240] idx)) v)]
         (gesture/spring-linear-easing sp offset (nth [0 240] idx) (gesture/settle-time sp))))"
  (:require
    [clojure.string :as str]
    [shadow.cljs.modern :as modern]))

;; ============================================================================
;; 1. Velocity Tracking
;; ============================================================================

(defn linear-slope
  "Ordinary least-squares linear slope over `[start, end)` of parallel numeric arrays."
  [^js times ^js positions start end]
  (let [cnt (- end start)]
    (if (< cnt 2)
      0.0
      (let [[mt mp] (loop [i start
                           sum-t 0.0
                           sum-p 0.0]
                      (if (= i end)
                        [(/ sum-t cnt) (/ sum-p cnt)]
                        (recur (inc i)
                               (+ sum-t (aget times i))
                               (+ sum-p (aget positions i)))))
            [cov var-t] (loop [i start
                               c 0.0
                               v 0.0]
                          (if (= i end)
                            [c v]
                            (let [dt (- (aget times i) mt)]
                              (recur (inc i)
                                     (+ c (* dt (- (aget positions i) mp)))
                                     (+ v (* dt dt))))))]
        (if (pos? var-t) (/ cov var-t) 0.0)))))

(defn least-squares-velocity
  "Estimates instantaneous velocity at the newest sample in `[start, end)` using quadratic
   least-squares fit (falling back to linear slope when fewer than 4 points or ill-conditioned)."
  ([^js times ^js positions]
   (least-squares-velocity times positions 0 (.-length times)))
  ([^js times ^js positions start end]
   (let [cnt (- end start)]
     (cond
       (< cnt 2) 0.0
       (< cnt 4) (linear-slope times positions start end)
       :else
       (let [newest (aget times (dec end))]
         (loop [i start
                s0 0.0 s1 0.0 s2 0.0 s3 0.0 s4 0.0
                x0 0.0 x1 0.0 x2 0.0]
           (if (= i end)
             (let [det (- (* s0 (- (* s2 s4) (* s3 s3)))
                          (* s1 (- (* s1 s4) (* s3 s2)))
                          (* (- s2) (- (* s1 s3) (* s2 s2))))]
               (if (< (js/Math.abs det) 1e-9)
                 (linear-slope times positions start end)
                 (let [num (+ (* s0 (- (* x1 s4) (* s3 x2)))
                              (- (* x0 (- (* s1 s4) (* s3 s2))))
                              (* s2 (- (* s1 x2) (* x1 s2))))]
                   (/ num det))))
             (let [t (- (aget times i) newest)
                   x (aget positions i)
                   t2 (* t t)]
               (recur (inc i)
                      (+ s0 1.0) (+ s1 t) (+ s2 t2) (+ s3 (* t2 t)) (+ s4 (* t2 t2))
                      (+ x0 x) (+ x1 (* x t)) (+ x2 (* x t2)))))))))))

(modern/defclass VelocityTracker
  (field ^number horizon 70)
  (field ^number stale-after 40)
  (field ^number max-speed 8)
  (field ^number capacity 20)
  (field times)
  (field positions)
  (field window-times)
  (field window-positions)
  (field ^number cnt 0)
  (field ^number newest-index -1)

  (constructor [_ opts]
    (let [o (or opts {})
          h (if (number? (:horizon o)) (:horizon o) 70)
          sa (if (number? (:stale-after o)) (:stale-after o) 40)
          ms (if (number? (:max-speed o)) (:max-speed o) 8)
          cap (if (number? (:capacity o)) (:capacity o) 20)]
      (set! horizon h)
      (set! stale-after sa)
      (set! max-speed ms)
      (set! capacity cap)
      (set! times (js/Float64Array. cap))
      (set! positions (js/Float64Array. cap))
      (set! window-times (js/Float64Array. cap))
      (set! window-positions (js/Float64Array. cap))
      (set! cnt 0)
      (set! newest-index -1)))

  Object
  (add! [_ time position]
    (when-not (and (pos? cnt) (<= time (aget times newest-index)))
      (let [next-idx (mod (inc newest-index) capacity)]
        (set! newest-index next-idx)
        (aset times next-idx (double time))
        (aset positions next-idx (double position))
        (set! cnt (min (inc cnt) capacity)))))

  (velocity [_ now]
    (if (< cnt 2)
      0.0
      (let [newest (aget times newest-index)]
        (if (> (- now newest) stale-after)
          0.0
          (let [win-cnt
                (loop [age (dec cnt)
                       wc 0]
                  (if (neg? age)
                    wc
                    (let [idx (mod (+ (- newest-index age) capacity) capacity)]
                      (if (> (- newest (aget times idx)) horizon)
                        (recur (dec age) wc)
                        (do
                          (aset window-times wc (aget times idx))
                          (aset window-positions wc (aget positions idx))
                          (recur (dec age) (inc wc)))))))
                fitted (least-squares-velocity window-times window-positions 0 win-cnt)]
            (max (- max-speed) (min max-speed fitted)))))))

  (reset! [_]
    (set! cnt 0)
    (set! newest-index -1)))

(defn create-velocity-tracker
  "Creates a ring-buffer `VelocityTracker` measuring pointer velocity in px/ms.
   Options:
     :horizon     - sample window in ms before newest sample (default 70)
     :stale-after - ms after which a stationary pointer reports 0 (default 40)
     :max-speed   - velocity clamp in px/ms (default 8)
     :capacity    - ring buffer size (default 20)"
  ([] (create-velocity-tracker nil))
  ([opts] (VelocityTracker. opts)))

(defn track-sample! [^VelocityTracker tracker time position]
  (.add! tracker time position))

(defn current-velocity [^VelocityTracker tracker now]
  (.velocity tracker now))

(defn reset-tracker! [^VelocityTracker tracker]
  (.reset! tracker))

;; ============================================================================
;; 2. Momentum Projection & Snap Target Selection
;; ============================================================================

(defn project-distance
  "Estimates resting travel distance for initial `velocity` (px/ms) decelerating at `rate` per ms
   (e.g. `0.998` for UIScrollView normal deceleration, `0.99` for fast deceleration)."
  [velocity rate]
  (/ (* (double velocity) (double rate))
     (- 1.0 (double rate))))

(defn nearest-index
  "Returns index of candidate in `candidates` closest to `value`."
  [candidates value]
  (let [n (count candidates)]
    (if (zero? n)
      -1
      (loop [i 1
             best 0
             best-d (js/Math.abs (- (double (nth candidates 0)) (double value)))]
        (if (= i n)
          best
          (let [d (js/Math.abs (- (double (nth candidates i)) (double value)))]
            (if (< d best-d)
              (recur (inc i) i d)
              (recur (inc i) best best-d))))))))

(defn first-beyond [candidates extent dir]
  (let [n (count candidates)
        ext (double extent)]
    (if (pos? dir)
      (loop [i 0]
        (cond
          (= i n) -1
          (> (double (nth candidates i)) (+ ext 0.5)) i
          :else (recur (inc i))))
      (loop [i (dec n)]
        (cond
          (neg? i) -1
          (< (double (nth candidates i)) (- ext 0.5)) i
          :else (recur (dec i)))))))

(defn choose-snap-target
  "Picks a candidate snap index given `{:extent :velocity :candidates :min-fling-velocity :rate :skip-snap-points?}`."
  [{:keys [extent velocity candidates min-fling-velocity rate skip-snap-points?]
    :or {min-fling-velocity 0.3 rate 0.998 skip-snap-points? true}}]
  (let [v (double velocity)
        ext (double extent)]
    (if (< (js/Math.abs v) (double min-fling-velocity))
      (nearest-index candidates ext)
      (let [projected (+ ext (project-distance v rate))
            next-in-dir (first-beyond candidates ext (if (pos? v) 1 -1))
            t0 (nearest-index candidates projected)
            behind? (if (pos? v)
                      (<= (double (nth candidates t0)) (+ ext 0.5))
                      (>= (double (nth candidates t0)) (- ext 0.5)))
            t1 (if (and behind? (not= next-in-dir -1)) next-in-dir t0)]
        (if (and (not skip-snap-points?) (not= next-in-dir -1))
          (if (pos? v) (min t1 next-in-dir) (max t1 next-in-dir))
          t1)))))

;; ============================================================================
;; 3. Analytical Damped Spring Solver
;; ============================================================================

(defn solve-spring
  "Solves a damped harmonic oscillator with period `response` (seconds), `damping-ratio` (zeta),
   initial `displacement` (`x0` = start - target), and initial `velocity` (`v0` in units/ms).
   Returns `{:position (fn [t-ms] num) :velocity (fn [t-ms] num)}`."
  [response damping-ratio displacement velocity]
  (let [omega (/ (* 2.0 js/Math.PI) (* (double response) 1000.0))
        zeta (double damping-ratio)
        x0 (double displacement)
        v0 (double velocity)]
    (cond
      (< (js/Math.abs (- zeta 1.0)) 1e-6)
      (let [b (+ v0 (* omega x0))]
        {:position (fn [t]
                     (let [t (double t)]
                       (* (js/Math.exp (* (- omega) t)) (+ x0 (* b t)))))
         :velocity (fn [t]
                     (let [t (double t)]
                       (* (js/Math.exp (* (- omega) t)) (- b (* omega (+ x0 (* b t)))))))})

      (< zeta 1.0)
      (let [decay (* zeta omega)
            damped (* omega (js/Math.sqrt (- 1.0 (* zeta zeta))))
            b (/ (+ v0 (* decay x0)) damped)]
        {:position (fn [t]
                     (let [t (double t)]
                       (* (js/Math.exp (* (- decay) t))
                          (+ (* x0 (js/Math.cos (* damped t)))
                             (* b (js/Math.sin (* damped t)))))))
         :velocity (fn [t]
                     (let [t (double t)
                           c (js/Math.cos (* damped t))
                           s (js/Math.sin (* damped t))]
                       (* (js/Math.exp (* (- decay) t))
                          (- (* (- (* b damped) (* decay x0)) c)
                             (* (+ (* x0 damped) (* decay b)) s)))))})

      :else
      (let [root (js/Math.sqrt (- (* zeta zeta) 1.0))
            fast (* (- omega) (+ zeta root))
            slow (* (- omega) (- zeta root))
            slow-w (/ (- v0 (* fast x0)) (- slow fast))
            fast-w (- x0 slow-w)]
        {:position (fn [t]
                     (let [t (double t)]
                       (+ (* slow-w (js/Math.exp (* slow t)))
                          (* fast-w (js/Math.exp (* fast t))))))
         :velocity (fn [t]
                     (let [t (double t)]
                       (+ (* slow-w slow (js/Math.exp (* slow t)))
                          (* fast-w fast (js/Math.exp (* fast t))))))}))))

(defn settle-time
  "Finds the earliest time `t` (in ms, up to `:limit`) where both `|position(t)| <= :position-tolerance`
   and `|velocity(t)| <= :velocity-tolerance`."
  ([solver] (settle-time solver nil))
  ([{:keys [position velocity]} {:keys [position-tolerance velocity-tolerance step limit]
                                 :or {position-tolerance 0.5 velocity-tolerance 0.02 step 1 limit 10000}}]
   (let [pt (double position-tolerance)
         vt (double velocity-tolerance)
         st (double step)
         lim (double limit)]
     (loop [t 0.0]
       (cond
         (> t lim) lim
         (and (<= (js/Math.abs (position t)) pt)
              (<= (js/Math.abs (velocity t)) vt))
         t
         :else
         (recur (+ t st)))))))

(defn spring-linear-easing
  "Samples `solver` from `from` to `to` over `duration` ms into a CSS `linear(...)` easing string."
  ([solver from to duration]
   (spring-linear-easing solver from to duration (/ 1000.0 120.0)))
  ([{:keys [position]} from to duration step]
   (let [dist (- (double to) (double from))]
     (if (< (js/Math.abs dist) 1e-6)
       "linear"
       (let [dur (double duration)
             st (double step)
             round4 (fn [v] (str (/ (js/Math.round (* v 10000.0)) 10000.0)))
             stops (loop [t 0.0
                          acc (transient [])]
                     (if (>= t dur)
                       (persistent! (conj! acc "1"))
                       (recur (+ t st)
                              (conj! acc (round4 (+ 1.0 (/ (position t) dist)))))))]
         (str "linear(" (str/join ", " stops) ")"))))))

;; ============================================================================
;; 4. iOS Rubber-Band Resistance
;; ============================================================================

(def ios-rubber-band-coefficient 0.55)

(defn rubber-band
  "Compresses `overshoot` past a boundary of size `dimension` with iOS rubber-band damping."
  ([overshoot dimension] (rubber-band overshoot dimension ios-rubber-band-coefficient))
  ([overshoot dimension coefficient]
   (let [ov (double overshoot)]
     (if (<= ov 0.0)
       0.0
       (let [dim (double dimension)
             c (double coefficient)]
         (* (- 1.0 (/ 1.0 (+ (/ (* ov c) dim) 1.0))) dim))))))

(defn rubber-band-inverse
  "Inverse of `rubber-band`: recovers raw overshoot from displayed rubber-banded distance `shown`."
  ([shown dimension] (rubber-band-inverse shown dimension ios-rubber-band-coefficient))
  ([shown dimension coefficient]
   (let [sh (double shown)]
     (if (<= sh 0.0)
       0.0
       (let [dim (double dimension)
             c (double coefficient)
             ratio (min (/ sh dim) 0.999999)]
         (/ (* (- (/ 1.0 (- 1.0 ratio)) 1.0) dim) c))))))

(defn rubber-band-slope
  "Instantaneous derivative `d(rubber-band)/d(overshoot)` at `overshoot`."
  ([overshoot dimension] (rubber-band-slope overshoot dimension ios-rubber-band-coefficient))
  ([overshoot dimension coefficient]
   (let [ov (double overshoot)]
     (if (<= ov 0.0)
       1.0
       (let [dim (double dimension)
             c (double coefficient)
             base (+ (/ (* ov c) dim) 1.0)]
         (/ c (* base base)))))))

;; ============================================================================
;; 5. Radial Sector Picker
;; ============================================================================

(defn sector-of
  "Converts a 2D stroke `(dx, dy)` into a sector index in `[0, count)` starting from 12 o'clock
   clockwise, or `-1` when within `:dead-zone` (default 18px) or `count < 1`.
   Option `:start` shifts the zero turn angle (default 0, in turns `[0..1)`)."
  ([dx dy count] (sector-of dx dy count nil))
  ([dx dy count {:keys [dead-zone start] :or {dead-zone 18 start 0}}]
   (if (or (< count 1) (< (js/Math.hypot (double dx) (double dy)) (double dead-zone)))
     -1
     (let [turn (mod (+ (- (/ (js/Math.atan2 (double dx) (- (double dy)))
                              (* 2.0 js/Math.PI))
                           (double start))
                        2.0)
                     1.0)]
       (mod (js/Math.round (* turn count)) count)))))
