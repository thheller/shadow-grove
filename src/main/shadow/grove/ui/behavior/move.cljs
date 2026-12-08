(ns shadow.grove.ui.behavior.move
  "Free-position 2D drag and Alt+Arrow nudge behavior for canvas items and nodes.

   Factory & helpers (`MoveBehavior`):
   - `(create-move ctx opts)`:
       :key             - state key holding `{item-key -> {:x :y}}` (default :positions)
       :draft           - live state key for `{:keys [...] :dx :dy ...}` (default :move-draft)
       :set             - (fn [next-positions details] bool)
       :step / :large-step / :scale / :bounds / :snap / :group / :disabled? / :label / :message
       :on-draft-change - optional (fn [draft {:keys [event]}])
   - `move-by!` ([m ks dx dy] / [m ks dx dy details]), `move-to!` ([m k pt] / [m k pt details]),
     `move-keydown!` [m ev k], `move-pointerdown!` [m ev k el],
     `move-dragging?` [m state k], `move-style` [m state k], `move-message`.

   Usage:
     (store/define-primitive
       {:name :canvas :live #{:move-draft} :state (fn [_] {:positions {} :move-draft nil})
        :api (fn [ctx] (move/create-move ctx {:set (fn [v d] ((:change ctx) :positions v d))}))
        :slots {:item {:style (fn [st {:keys [api key]}] (move/move-style api st key))
                       :on {:pointerdown (fn [e {:keys [api key el]}] (move/move-pointerdown! api e key el))
                            :keydown (fn [e {:keys [api key]}] (move/move-keydown! api e key))}}}})"
  (:require
    [shadow.cljs.modern :as modern]
    [shadow.grove.ui.behavior.pointer :as pointer]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.math :as math]
    [shadow.grove.ui.store :as store]))

(defn move-message
  "Default screen-reader announcement after moving one or more items."
  [{:keys [keys label at]}]
  (str (if (> (count keys) 1) (str (count keys) " items") label)
       " moved to " (:x at) ", " (:y at) "."))

(def ^:private arrow-dirs
  {"ArrowUp" [0 -1]
   "ArrowDown" [0 1]
   "ArrowLeft" [-1 0]
   "ArrowRight" [1 0]})

(modern/defclass MoveBehavior
  (field store)
  (field state-key)
  (field draft-key)
  (field env)
  (field set-fn)
  (field step-fn)
  (field large-step-fn)
  (field scale-fn)
  (field bounds-fn)
  (field snap-fn)
  (field group-fn)
  (field disabled-fn)
  (field label-fn)
  (field message-fn)
  (field on-draft-change-fn)
  (field ^pointer/DragSession drags)

  (constructor [_ ctx opts]
    (set! env (:env ctx))
    (set! store (:store ctx))
    (set! state-key (or (:key opts) :positions))
    (set! draft-key (or (:draft opts) :move-draft))
    (set! set-fn (:set opts))
    (set! step-fn (:step opts))
    (set! large-step-fn (:large-step opts))
    (set! scale-fn (:scale opts))
    (set! bounds-fn (:bounds opts))
    (set! snap-fn (:snap opts))
    (set! group-fn (:group opts))
    (set! disabled-fn (:disabled? opts))
    (set! label-fn (:label opts))
    (set! message-fn (:message opts))
    (set! on-draft-change-fn (:on-draft-change opts))
    (set! drags (pointer/create-drag-session (:on-destroy ctx))))

  Object
  (positions [_]
    (or (get (store/store-get store) state-key) {}))

  (set-draft! [_ d ev]
    (store/store-set! store {draft-key d})
    (when (fn? on-draft-change-fn)
      (on-draft-change-fn d {:event ev})))

  (group-for [_ k]
    (let [ks (if (fn? group-fn) (vec (group-fn k)) [k])]
      (if (fn? disabled-fn)
        (filterv #(not (disabled-fn %)) ks)
        ks)))

  (place-point [_ k x y step-size]
    (let [s (double (or step-size 1))
          rx (* (js/Math.round (/ (double x) s)) s)
          ry (* (js/Math.round (/ (double y) s)) s)
          pt {:x rx :y ry}]
      (if-let [box (when (fn? bounds-fn) (bounds-fn k))]
        {:x (math/clamp (:x pt) (:min-x box) (:max-x box))
         :y (math/clamp (:y pt) (:min-y box) (:max-y box))}
        pt)))

  (move-by! [this ks dx dy details]
    (let [d (or details {:reason :imperative})
          cur (.positions this)
          step-sz (if (= (:reason d) :imperative)
                    1
                    (if (fn? step-fn) (step-fn) 1))
          next-map (reduce
                     (fn [acc k]
                       (let [at (or (get cur k) {:x 0 :y 0})]
                         (assoc acc k (.place-point this k (+ (:x at) dx) (+ (:y at) dy) step-sz))))
                     cur
                     ks)]
      (if (every? (fn [k]
                    (let [a (get cur k)
                          b (get next-map k)]
                      (and (= (:x a) (:x b)) (= (:y a) (:y b)))))
                  ks)
        false
        (let [done? (boolean (set-fn next-map d))]
          (when (and done? (seq ks))
            (let [k0 (first ks)
                  lbl (or (when (fn? label-fn) (label-fn k0))
                          (if (keyword? k0) (name k0) (str k0)))]
              (dom/announce! env
                ((or message-fn move-message) {:keys (vec ks) :label lbl :at (get next-map k0)})
                {:priority :assertive})))
          done?))))

  (move-to! [this k pt details]
    (let [at (or (get (.positions this) k) {:x 0 :y 0})]
      (.move-by! this [k] (- (:x pt) (:x at)) (- (:y pt) (:y at)) (or details {:reason :imperative}))))

  (keydown! [this ^js event k]
    (let [dir (get arrow-dirs (.-key event))]
      (if (or (nil? dir)
              (not (.-altKey event))
              (and (fn? disabled-fn) (disabled-fn k)))
        false
        (do
          (.preventDefault event)
          (let [st (if (fn? step-fn) (step-fn) 1)
                by (if (.-shiftKey event)
                     (if (fn? large-step-fn) (large-step-fn) (* st 10))
                     st)]
            (.move-by! this (.group-for this k) (* (nth dir 0) by) (* (nth dir 1) by)
              {:reason :move-key :event event}))
          true))))

  (pointerdown! [this ^js event k ^js el]
    (when (and el (.accepts? drags event) (not (and (fn? disabled-fn) (disabled-fn k))))
      (let [sx (.-clientX event)
            sy (.-clientY event)]
        (.start! drags el event
          {:threshold pointer/drag-threshold
           :cancel-on-escape? true
           :on-start (fn [start-ev]
                       (.set-draft! this {:keys (.group-for this k) :dx 0 :dy 0} start-ev))
           :on-move (fn [{:keys [x y event]}]
                      (when-let [cur (get (store/store-get store) draft-key)]
                        (let [sc (double (if (fn? scale-fn) (scale-fn) 1.0))
                              offset {:dx (/ (- x sx) sc)
                                      :dy (/ (- y sy) sc)}
                              ks (:keys cur)
                              snapped (if (fn? snap-fn)
                                        (snap-fn offset {:keys ks :event event})
                                        offset)]
                          (.set-draft! this (merge {:keys ks} snapped) event))))
           :on-end (fn [end-ev canceled?]
                     (when-let [cur (get (store/store-get store) draft-key)]
                       (.set-draft! this nil end-ev)
                       (when (and (not canceled?)
                                  (or (not (zero? (:dx cur))) (not (zero? (:dy cur)))))
                         (.move-by! this (:keys cur) (:dx cur) (:dy cur)
                           {:reason :drag :event end-ev}))))}))))

  (dragging? [_ state k]
    (boolean (some #(= % k) (:keys (get state draft-key)))))

  (style [_ state k]
    (let [d (get state draft-key)]
      (when (and d (some #(= % k) (:keys d)))
        {:translate (str (:dx d) "px " (:dy d) "px")
         :--move-x (str (:dx d) "px")
         :--move-y (str (:dy d) "px")}))))

(defn create-move
  "Creates a `MoveBehavior` for free 2D drag and Alt+Arrow keyboard nudging.
   Options:
     :key             - state key holding `{item-key -> {:x :y}}` (default :positions)
     :draft           - live state key holding `{:keys [...] :dx :dy ...}` (default :move-draft)
     :set             - (fn [next-positions details] bool)
     :step            - optional (fn [] num) grid snap & nudge step (default 1)
     :large-step      - optional (fn [] num) Shift+Alt+Arrow step (default step * 10)
     :scale           - optional (fn [] num) canvas zoom scale divisor (default 1)
     :bounds          - optional (fn [key] {:min-x :max-x :min-y :max-y})
     :snap            - optional (fn [{:keys [dx dy]} {:keys [keys event]}] {:dx :dy :guides ...})
     :group           - optional (fn [key] [keys ...]) for multi-selected moves
     :disabled?       - optional (fn [key] bool)
     :label           - optional (fn [key] string)
     :message         - optional (fn [{:keys [keys label at]}] string)
     :on-draft-change - optional (fn [draft {:keys [event]}])"
  [ctx opts]
  (MoveBehavior. ctx opts))

(defn move-by!
  ([^MoveBehavior m ks dx dy] (.move-by! m ks dx dy nil))
  ([^MoveBehavior m ks dx dy details] (.move-by! m ks dx dy details)))
(defn move-to!
  ([^MoveBehavior m k pt] (.move-to! m k pt nil))
  ([^MoveBehavior m k pt details] (.move-to! m k pt details)))
(defn move-keydown! [^MoveBehavior m event k] (.keydown! m event k))
(defn move-pointerdown! [^MoveBehavior m event k el] (.pointerdown! m event k el))
(defn move-dragging? [^MoveBehavior m state k] (.dragging? m state k))
(defn move-style [^MoveBehavior m state k] (.style m state k))
