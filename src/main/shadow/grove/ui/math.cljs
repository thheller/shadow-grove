(ns shadow.grove.ui.math
  "Pure CLJS behavioral algorithms (see doc/ui-sdk.md).
   Ported from `@ui-sdk/core` `foundation/{focus,number,selection,text,popups/position}`:
   roving focus navigation, decimal-safe numeric/slider snapping, persistent selection ranges,
   diacritic-folded fuzzy/typeahead matching, and popup anchor placement/collision math."
  (:require
    [clojure.string :as str]))

;; ============================================================================
;; 1. Roving Focus & Collection Navigation
;; ============================================================================

(defn step-for
  "Maps a keyboard event key to a navigation step (:first, :last, 1, -1, or nil)
   given orientation (:horizontal, :vertical, :both) and RTL flag."
  [key-str orientation rtl?]
  (let [horiz? (not= orientation :vertical)
        vert? (not= orientation :horizontal)]
    (case key-str
      "Home" :first
      "End" :last
      "ArrowDown" (when vert? 1)
      "ArrowUp" (when vert? -1)
      "ArrowRight" (when horiz? (if rtl? -1 1))
      "ArrowLeft" (when horiz? (if rtl? 1 -1))
      nil)))

(defn move-index
  "Computes the next index in a collection of size `total` from `from-idx` by `step`
   (:first, :last, or integer delta), optionally wrapping when `loop?` is true."
  [from-idx step total loop?]
  (when (pos? total)
    (cond
      (= step :first) 0
      (= step :last) (dec total)
      (number? step)
      (let [raw (+ from-idx step)]
        (if loop?
          (mod raw total)
          (max 0 (min (dec total) raw))))
      :else nil)))

(defn roving-stop
  "Selects which candidate key should hold tabindex=\"0\".
   Each candidate is {:key k :disabled? bool :focusable? bool :preferred? bool}.
   Priority: preferred focusable & enabled -> remembered if focusable & enabled ->
   first focusable & enabled -> first focusable."
  [candidates remembered-key]
  (let [focusable (filterv #(not= false (:focusable? %)) candidates)
        enabled (filterv #(not (:disabled? %)) focusable)]
    (or (some #(when (:preferred? %) (:key %)) enabled)
        (when (some? remembered-key)
          (some #(when (= remembered-key (:key %)) (:key %)) enabled))
        (:key (first enabled))
        (:key (first focusable)))))

;; ============================================================================
;; 2. Numbers, Stepping & Slider Geometry
;; ============================================================================

(defn clamp [v lo hi]
  (max lo (min hi v)))

(defn decimal-places
  "Counts fractional decimal places in a positive step (e.g. 0.5 -> 1, 0.05 -> 2, 5 -> 0)."
  [step]
  (let [s (str (double step))
        dot (str/index-of s ".")]
    (if (nil? dot)
      0
      (let [frac (subs s (inc dot))]
        (if (= frac "0") 0 (count frac))))))

(defn round-to
  "Rounds `v` to `decimals` fractional digits to eliminate floating-point drift."
  [v decimals]
  (if (<= decimals 0)
    (js/Math.round (double v))
    (let [factor (js/Math.pow 10.0 decimals)]
      (/ (js/Math.round (* (double v) factor))
         factor))))

(defn snap-value
  "Clamps `v` to [lo, hi] and snaps to nearest `step` anchored at `lo`."
  [v lo hi step]
  (let [lo (double (or lo 0))
        hi (double (or hi 100))
        step (double (if (and (number? step) (pos? step)) step 1))
        clamped (clamp (double v) lo hi)
        steps (js/Math.round (/ (- clamped lo) step))
        snapped (+ lo (* steps step))
        decs (max (decimal-places step) (decimal-places lo))]
    (clamp (round-to snapped decs) lo hi)))

(defn value->percent
  "Converts a numeric value within [lo, hi] to a percentage in [0, 100]."
  [v lo hi]
  (let [lo (double (or lo 0))
        hi (double (or hi 100))
        span (- hi lo)]
    (if (<= span 0.0)
      0.0
      (clamp (* 100.0 (/ (- (double v) lo) span)) 0.0 100.0))))

(defn percent->value
  "Converts a percentage in [0, 100] to a snapped value within [lo, hi]."
  [pct lo hi step]
  (let [lo (double (or lo 0))
        hi (double (or hi 100))
        p (clamp (double pct) 0.0 100.0)
        raw (+ lo (* (/ p 100.0) (- hi lo)))]
    (snap-value raw lo hi step)))

(defn format-number
  "Formats a number with `decimals` fixed fractional places (or integer string when step is integral)."
  [v decimals]
  (if (nil? v)
    ""
    (if (<= decimals 0)
      (str (js/Math.round (double v)))
      (.toFixed (double v) decimals))))

;; ============================================================================
;; 3. Selection Model (Persistent Vectors & Sets)
;; ============================================================================

(defn toggle-key
  "Adds `k` to `selected` vector if absent, removes it if present."
  [selected k]
  (let [cur (vec (or selected []))]
    (if (some #(= % k) cur)
      (filterv #(not= % k) cur)
      (conj cur k))))

(defn range-selection
  "Computes Shift-range selection from `anchor-key` to `to-key` over `ordered-keys`.
   When `additive?` is true, merges with `base-selected`; otherwise replaces with the range."
  [ordered-keys anchor-key base-selected to-key {:keys [additive? selectable?]
                                                :or {additive? true selectable? (constantly true)}}]
  (let [idx-map (into {} (map-indexed (fn [i k] [k i])) ordered-keys)
        a-idx (get idx-map anchor-key)
        b-idx (get idx-map to-key)]
    (if (or (nil? a-idx) (nil? b-idx))
      (vec (or base-selected []))
      (let [lo (min a-idx b-idx)
            hi (max a-idx b-idx)
            slice (->> (subvec (vec ordered-keys) lo (inc hi))
                       (filterv selectable?))]
        (if additive?
          (let [seen (set base-selected)]
            (into (vec base-selected) (remove seen) slice))
          slice)))))

(defn toggle-all
  "If all `selectable-keys` are already in `selected`, returns []; otherwise returns all `selectable-keys`."
  [selected selectable-keys]
  (let [sel-set (set selected)
        avail (vec selectable-keys)]
    (if (and (seq avail) (every? sel-set avail))
      []
      avail)))

;; ============================================================================
;; 4. Text Normalization, Fuzzy Ranking & Typeahead
;; ============================================================================

(defn fold-text
  "Case-folds, trims, and strips combining diacritics."
  [s]
  (-> (str (or s ""))
      (.normalize "NFD")
      (.replace (js/RegExp. "[\\u0300-\\u036f]" "g") "")
      (.toLowerCase)
      (.trim)))

(defn fuzzy-score
  "Subsequence fuzzy matcher returning a positive score or nil when no match.
   Rewards prefix matches, word-boundary hits, and consecutive character runs."
  [query text]
  (let [q (fold-text query)
        t (fold-text text)]
    (cond
      (str/blank? q) 1
      (str/blank? t) nil
      (= q t) 1000
      (str/starts-with? t q) (+ 500 (- 100 (min 99 (- (count t) (count q)))))
      :else
      (let [qn (count q)
            tn (count t)]
        (loop [qi 0
               ti 0
               score 0
               streak 0
               prev-match -2]
          (cond
            (= qi qn) (+ score (max 0 (- 50 (- tn qn))))
            (= ti tn) nil
            :else
            (let [qc (nth q qi)
                  tc (nth t ti)]
              (if (= qc tc)
                (let [consec? (= ti (inc prev-match))
                      boundary? (or (zero? ti)
                                    (let [p (nth t (dec ti))]
                                      (or (= p \space) (= p \-) (= p \_) (= p \/))))
                      next-streak (if consec? (inc streak) 1)
                      pts (+ 10
                             (if consec? (* 5 next-streak) 0)
                             (if boundary? 15 0)
                             (if (zero? ti) 20 0))]
                  (recur (inc qi) (inc ti) (+ score pts) next-streak ti))
                (recur qi (inc ti) score 0 prev-match)))))))))

(defn match-query
  "Tests whether `text` (and optional `keywords` seq) matches `query` under `mode`
   (:contains, :starts-with, :fuzzy, or a custom predicate fn)."
  [mode query text keywords]
  (let [q (fold-text query)]
    (if (str/blank? q)
      true
      (let [candidates (if (seq keywords)
                         (cons text keywords)
                         [text])]
        (cond
          (fn? mode)
          (boolean (some #(mode q %) candidates))

          (= mode :starts-with)
          (boolean (some #(str/starts-with? (fold-text %) q) candidates))

          (= mode :fuzzy)
          (boolean (some #(some? (fuzzy-score q %)) candidates))

          :else
          (boolean (some #(str/includes? (fold-text %) q) candidates)))))))

(defn typeahead-scan
  "Scans `labels` circularly starting at `start-idx` for the first label whose
   folded text starts with `prefix`. Returns matching index or -1."
  [labels prefix start-idx]
  (let [n (count labels)
        p (fold-text prefix)]
    (if (or (zero? n) (str/blank? p))
      -1
      (loop [step 0]
        (if (= step n)
          -1
          (let [idx (mod (+ start-idx step) n)]
            (if (str/starts-with? (fold-text (nth labels idx)) p)
              idx
              (recur (inc step)))))))))

;; ============================================================================
;; 5. Popup Anchor Placement & Viewport Collision Math
;; ============================================================================

(def opposite-side-map
  {:top :bottom
   :bottom :top
   :left :right
   :right :left})

(defn vertical-side? [side]
  (or (= side :top) (= side :bottom)))

(defn physical-side [side rtl?]
  (case side
    (:start :inline-start) (if rtl? :right :left)
    (:end :inline-end) (if rtl? :left :right)
    (or side :bottom)))

(defn physical-align [side align rtl?]
  (if (and rtl? (vertical-side? side) (not= align :center))
    (if (= align :start) :end :start)
    (or align :start)))

(defn place-point
  [{ax :x ay :y aw :width ah :height}
   {pw :width ph :height}
   side align side-offset align-offset]
  (let [vert? (vertical-side? side)
        x (cond
            (= side :right) (+ ax aw side-offset)
            (= side :left) (- ax pw side-offset)
            vert? (case align
                    :start (+ ax align-offset)
                    :center (+ ax (/ aw 2.0) (- (/ pw 2.0)) align-offset)
                    :end (- (+ ax aw) pw align-offset)
                    (+ ax align-offset)))
        y (cond
            (= side :bottom) (+ ay ah side-offset)
            (= side :top) (- ay ph side-offset)
            :else (case align
                    :start (+ ay align-offset)
                    :center (+ ay (/ ah 2.0) (- (/ ph 2.0)) align-offset)
                    :end (- (+ ay ah) ph align-offset)
                    (+ ay align-offset)))]
    {:x x :y y}))

(defn side-overflow
  [side {:keys [x y]} {pw :width ph :height} {vx :x vy :y vw :width vh :height} pad]
  (case side
    :bottom (- (+ y ph) (- (+ vy vh) pad))
    :top (- (+ vy pad) y)
    :right (- (+ x pw) (- (+ vx vw) pad))
    :left (- (+ vx pad) x)
    0.0))

(defn available-space
  [side {ax :x ay :y aw :width ah :height} {vx :x vy :y vw :width vh :height} side-offset pad]
  (let [h (case side
            :bottom (- (+ vy vh) pad (+ ay ah side-offset))
            :top (- ay side-offset pad vy)
            (- vh (* 2.0 pad)))
        w (case side
            :right (- (+ vx vw) pad (+ ax aw side-offset))
            :left (- ax side-offset pad vx)
            (- vw (* 2.0 pad)))]
    {:width (max 0.0 w)
     :height (max 0.0 h)}))

(defn compute-transform-origin
  [side align rtl? {ax :x ay :y aw :width ah :height} {pw :width ph :height} {:keys [x y]}]
  (if (vertical-side? side)
    (let [ox (case align
               :center (- (+ ax (/ aw 2.0)) x)
               :start (if rtl? (- (+ ax aw) x) (- ax x))
               :end (if rtl? (- ax x) (- (+ ax aw) x))
               (- ax x))
          oy (if (= side :bottom) 0.0 ph)]
      [(clamp ox 0.0 pw) oy])
    (let [ox (if (= side :right) 0.0 pw)
          oy (case align
               :center (- (+ ay (/ ah 2.0)) y)
               :start (- ay y)
               :end (- (+ ay ah) y)
               (- ay y))]
      [ox (clamp oy 0.0 ph)])))

(defn compute-placement
  "Pure anchor placement with flip-on-overflow, cross-axis clamping, available space,
   transform-origin, and arrow offset.
   anchor:   {:x :y :width :height}
   size:     {:width :height}
   viewport: {:x :y :width :height} (x/y default to 0)
   opts:     {:side :align :side-offset :align-offset :collision-padding :arrow-padding :rtl?}"
  [anchor size viewport {:keys [side align side-offset align-offset collision-padding arrow-padding rtl?]
                         :or {side :bottom align :start side-offset 6 align-offset 0
                              collision-padding 8 arrow-padding 8 rtl? false}}]
  (let [vp {:x (double (or (:x viewport) 0))
            :y (double (or (:y viewport) 0))
            :width (double (:width viewport))
            :height (double (:height viewport))}
        a {:x (double (:x anchor))
           :y (double (:y anchor))
           :width (double (:width anchor))
           :height (double (:height anchor))}
        sz {:width (double (:width size))
            :height (double (:height size))}
        pad (double collision-padding)
        so (double side-offset)
        ao (double align-offset)
        pref-side (physical-side side rtl?)
        p-align (physical-align pref-side align rtl?)
        p1 (place-point a sz pref-side p-align so ao)
        ov1 (side-overflow pref-side p1 sz vp pad)
        [final-side pt0]
        (if (pos? ov1)
          (let [other (get opposite-side-map pref-side)
                p2 (place-point a sz other p-align so ao)
                ov2 (side-overflow other p2 sz vp pad)]
            (if (< ov2 ov1) [other p2] [pref-side p1]))
          [pref-side p1])
        avail (available-space final-side a vp so pad)
        pt (if (vertical-side? final-side)
             (let [max-x (max (+ (:x vp) pad) (- (+ (:x vp) (:width vp)) (:width sz) pad))
                   cx (clamp (:x pt0) (+ (:x vp) pad) max-x)
                   max-y (max (+ (:y vp) pad) (- (+ (:y vp) (:height vp)) (:height sz) pad))
                   cy (if (pos? (side-overflow final-side pt0 sz vp pad))
                        (clamp (:y pt0) (+ (:y vp) pad) max-y)
                        (:y pt0))]
               {:x cx :y cy})
             (let [max-y (max (+ (:y vp) pad) (- (+ (:y vp) (:height vp)) (:height sz) pad))
                   cy (clamp (:y pt0) (+ (:y vp) pad) max-y)
                   max-x (max (+ (:x vp) pad) (- (+ (:x vp) (:width vp)) (:width sz) pad))
                   cx (if (pos? (side-overflow final-side pt0 sz vp pad))
                        (clamp (:x pt0) (+ (:x vp) pad) max-x)
                        (:x pt0))]
               {:x cx :y cy}))
        [ox oy] (compute-transform-origin final-side align rtl? a sz pt)
        arrow-pad (double arrow-padding)
        arrow-off (if (vertical-side? final-side)
                    (let [center (- (+ (:x a) (/ (:width a) 2.0)) (:x pt))]
                      (clamp center arrow-pad (max arrow-pad (- (:width sz) arrow-pad))))
                    (let [center (- (+ (:y a) (/ (:height a) 2.0)) (:y pt))]
                      (clamp center arrow-pad (max arrow-pad (- (:height sz) arrow-pad)))))]
    {:x (:x pt)
     :y (:y pt)
     :side final-side
     :align align
     :available avail
     :transform-origin [ox oy]
     :arrow-offset arrow-off}))
