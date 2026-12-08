(ns shadow.grove.ui.behavior.swipe-actions
  "Mobile/list-row swipe-to-reveal actions with velocity flick, rubber-band resistance,
   optional full-swipe trigger, outside-press dismiss, and keyboard arrow support.

   Public API:
     (create-swipe-actions ctx opts) -> SwipeActionsBehavior
       opts: :key (:swipe-open), :draft (:swipe-draft), :disabled?, :full-swipe (0.6), :on-full-swipe
     (swipe-open s) (swipe-offset s st k)
     (swipe-content-attrs s st k) (swipe-actions-attrs s st k side) ; side :start | :end
     (swipe-bind-row s el k) (swipe-bind-actions s el k side)
     (swipe-show! s k side & [{:keys [focus?]}]) (swipe-close! s & [{:keys [focus?]}])
     (swipe-pointerdown! s ev k el) (swipe-keydown! s ev k)

   Usage in `store/define-primitive`:
     :live #{:swipe-draft}
     :api (fn [ctx] (swipe/create-swipe-actions ctx {:on-full-swipe #(...)}))
     :slots {:row     {:bind (fn [el {:keys [api key]}] (swipe/swipe-bind-row api el key))}
             :content {:attrs (fn [st {:keys [api key]}] (swipe/swipe-content-attrs api st key))
                       :on {:pointerdown (fn [ev {:keys [api key el]}]
                                           (swipe/swipe-pointerdown! api ev key el))}}
             :actions {:attrs (fn [st {:keys [api props]}]
                                (swipe/swipe-actions-attrs api st (:row props) (:side props)))
                       :bind (fn [el {:keys [api props]}]
                               (swipe/swipe-bind-actions api el (:row props) (:side props)))}}"
  (:require
    [shadow.cljs.modern :as modern]
    [shadow.grove.ui.behavior.gesture :as gesture]
    [shadow.grove.ui.behavior.pointer :as pointer]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.store :as store]))

(def ^:private swipe-slop 8.0)
(def ^:private swipe-flick 0.3)

(modern/defclass SwipeActionsBehavior
  (field store)
  (field open-key)
  (field draft-key)
  (field disabled-fn)
  (field full-swipe-fn)
  (field on-full-swipe-fn)
  (field rows)
  (field actions)
  (field off-outside nil)
  (field ^pointer/DragSession drags)

  (constructor [this ctx opts]
    (set! store (:store ctx))
    (set! open-key (or (:key opts) :swipe-open))
    (set! draft-key (or (:draft opts) :swipe-draft))
    (set! disabled-fn (:disabled? opts))
    (set! full-swipe-fn (:full-swipe opts))
    (set! on-full-swipe-fn (:on-full-swipe opts))
    (set! rows {})
    (set! actions {})
    (set! off-outside nil)
    (set! drags (pointer/create-drag-session (:on-destroy ctx)))
    (when-let [on-destroy (:on-destroy ctx)]
      (on-destroy #(.clear-outside! this))))

  Object
  (clear-outside! [_]
    (when off-outside
      (off-outside)
      (set! off-outside nil)))

  (open [_]
    (get (store/store-get store) open-key))

  (rtl? [_ k]
    (let [^js el (get rows k)]
      (boolean (and el (dom/is-rtl? el)))))

  (sign [this k side]
    (if (not= (= side :start) (.rtl? this k)) 1.0 -1.0))

  (side-of [this k x]
    (if (not= (pos? (double x)) (.rtl? this k)) :start :end))

  (action-width [_ k side]
    (if-let [^js el (get actions [k side])]
      (.-width (.getBoundingClientRect el))
      0.0))

  (action-buttons [_ k side]
    (if-let [^js el (get actions [k side])]
      (vec (js/Array.from (.querySelectorAll el "button, [href], [tabindex]")))
      []))

  (set-open! [this next-open]
    (store/store-set! store {open-key next-open draft-key nil})
    (.clear-outside! this)
    (when next-open
      (when-let [^js row-el (get rows (:key next-open))]
        (when-let [^js doc (.-ownerDocument row-el)]
          (set! off-outside
            (dom/on doc "pointerdown"
              (fn [^js e]
                (when (and (.-isPrimary e)
                           (not (some-> (get rows (:key next-open)) (.contains (.-target e)))))
                  (.close! this {})))
              true))))))

  (offset [this state k]
    (let [swiping (get state draft-key)]
      (if (and swiping (= (:key swiping) k))
        (:x swiping)
        (let [shown (get state open-key)]
          (if (and shown (= (:key shown) k))
            (* (.sign this k (:side shown)) (.action-width this k (:side shown)))
            0.0)))))

  (content-attrs [this state k]
    (let [swiping (get state draft-key)
          mine? (and swiping (= (:key swiping) k))
          x (.offset this state k)]
      {:style {:--swipe-x (str x "px")}
       :data-swipe (when (not (zero? x)) (name (.side-of this k x)))
       :data-swiping (when mine? "")
       :data-full (when (and mine? (:full? swiping)) "")}))

  (actions-attrs [_ state k side]
    (let [shown (get state open-key)
          vis? (and shown (= (:key shown) k) (= (:side shown) side))]
      {:data-side (name side)
       :inert (when-not vis? "")}))

  (bind-row [_ ^js el k]
    (set! rows (assoc rows k el))
    (fn []
      (when (identical? (get rows k) el)
        (set! rows (dissoc rows k)))))

  (bind-actions [_ ^js el k side]
    (let [aid [k side]]
      (set! actions (assoc actions aid el))
      (fn []
        (when (identical? (get actions aid) el)
          (set! actions (dissoc actions aid))))))

  (show! [this k side {:keys [focus?]}]
    (if (or (zero? (.action-width this k side))
            (and (fn? disabled-fn) (disabled-fn k)))
      false
      (do
        (.set-open! this {:key k :side side})
        (when focus?
          (when-let [^js el (get actions [k side])]
            (set! (.-inert el) false))
          (when-let [^js btn (first (.action-buttons this k side))]
            (dom/move-focus! btn {:prevent-scroll? false})))
        true)))

  (close! [this {:keys [focus?]}]
    (if-let [shown (.open this)]
      (do
        (when focus?
          (when-let [^js row-el (get rows (:key shown))]
            (dom/move-focus! row-el {:prevent-scroll? false})))
        (.set-open! this nil)
        true)
      false))

  (pointerdown! [this ^js event k ^js el]
    (when (and el (.accepts? drags event) (not (and (fn? disabled-fn) (disabled-fn k))))
      (let [shown (.open this)
            in-actions? (and shown (= (:key shown) k)
                             (some-> (get actions [k (:side shown)])
                                     (.contains (.-target event))))]
        (when-not in-actions?
          (let [from (if (and shown (= (:key shown) k))
                       (* (.sign this k (:side shown)) (.action-width this k (:side shown)))
                       0.0)]
            (when (or (not (zero? from))
                      (pos? (.action-width this k :start))
                      (pos? (.action-width this k :end)))
              (let [row-w (let [w (.-width (.getBoundingClientRect el))] (if (pos? w) w 1.0))
                    frac (double (if (fn? full-swipe-fn) (full-swipe-fn) 0.6))
                    vel (gesture/create-velocity-tracker)
                    _ (gesture/track-sample! vel (.-timeStamp event) (.-clientX event))
                    last-ref (volatile! {:x from :side (.side-of this k from) :full? false})
                    place! (fn [dx]
                             (let [raw (+ from dx)
                                   side (.side-of this k raw)
                                   room (.action-width this k side)
                                   allow-full? (and (fn? on-full-swipe-fn) (pos? room))
                                   lim (if allow-full? row-w room)
                                   past (- (js/Math.abs raw) lim)
                                   x (if (pos? past)
                                       (* (if (neg? raw) -1.0 1.0) (+ lim (gesture/rubber-band past row-w)))
                                       raw)
                                   st {:x x :side side :full? (boolean (and allow-full? (>= (js/Math.abs raw) (* row-w frac))))}]
                               (vreset! last-ref st)
                               (store/store-set! store {draft-key (assoc st :key k)})))
                    finish! (fn [^js end-ev canceled?]
                              (if (and (fn? disabled-fn) (disabled-fn k))
                                (.set-open! this nil)
                                (let [{:keys [x side full?]} @last-ref]
                                  (if (and (not canceled?) full? (fn? on-full-swipe-fn)
                                           (on-full-swipe-fn k side {:event end-ev}))
                                    (.set-open! this nil)
                                    (let [room (.action-width this k side)
                                          spd (if canceled? 0.0 (gesture/current-velocity vel (.-timeStamp end-ev)))
                                          opening? (if (>= (js/Math.abs spd) swipe-flick)
                                                     (= (pos? spd) (pos? x))
                                                     (>= (js/Math.abs x) (/ room 2.0)))]
                                      (.set-open! this (when (and opening? (pos? room) (not (zero? x)))
                                                         {:key k :side side})))))))]
                (.start-on-move! drags el event
                  {:pick (fn [^js move]
                           (let [dx (- (.-clientX move) (.-clientX event))
                                 dy (- (.-clientY move) (.-clientY event))]
                             (cond
                               (< (js/Math.hypot dx dy) swipe-slop) nil
                               (>= (js/Math.abs dy) (js/Math.abs dx)) false
                               :else (do
                                       (gesture/track-sample! vel (.-timeStamp move) (.-clientX move))
                                       (place! dx)
                                       true))))
                   :on-move (fn [{:keys [x ^js event]}]
                              (gesture/track-sample! vel (.-timeStamp event) x)
                              (place! (- x (.-clientX event))))
                   :on-end finish!
                   :on-tap (fn [_] (when (not (zero? from)) (.close! this {})))}))))))))

  (keydown! [this ^js event k]
    (if (or (.-defaultPrevented event)
            (.-altKey event)
            (.-ctrlKey event)
            (.-metaKey event)
            (.-shiftKey event))
      false
      (let [cur-open (.open this)
            shown (when (and cur-open (= (:key cur-open) k)) cur-open)
            ev-key (.-key event)]
        (cond
          (and (= ev-key "Escape") shown)
          (do (.preventDefault event) (.close! this {:focus? true}))

          (and (not= ev-key "ArrowLeft") (not= ev-key "ArrowRight"))
          false

          :else
          (let [dx (if (= ev-key "ArrowRight") 1 -1)]
            (if-not shown
              (if (.show! this k (.side-of this k dx) {:focus? true})
                (do (.preventDefault event) true)
                false)
              (do
                (.preventDefault event)
                (let [btns (.action-buttons this k (:side shown))
                      idx (loop [i 0]
                            (cond
                              (= i (count btns)) -1
                              (identical? (nth btns i) (.-target event)) i
                              :else (recur (inc i))))
                      nxt (if (= idx -1) 0 (+ idx (if (.rtl? this k) (- dx) dx)))
                      same-sign? (= (pos? dx) (pos? (.sign this k (:side shown))))]
                  (if (if (= idx -1) same-sign? (or (< nxt 0) (>= nxt (count btns))))
                    (when same-sign? (.close! this {:focus? true}))
                    (dom/move-focus! (nth btns nxt) {:prevent-scroll? false})))
                true))))))))

(defn create-swipe-actions
  "Creates a `SwipeActionsBehavior` for row swipe-to-reveal actions (`:start` and `:end` sides).
   Options:
     :key           - state key holding `{:key k :side :start|:end}` or nil (default :swipe-open)
     :draft         - live state key holding `{:key k :x num :side kw :full? bool}` (default :swipe-draft)
     :disabled?     - optional (fn [key] bool)
     :full-swipe    - optional (fn [] fraction-of-row-width) (default 0.6)
     :on-full-swipe - optional (fn [key side {:keys [event]}] bool)"
  [ctx opts]
  (SwipeActionsBehavior. ctx opts))

(defn swipe-open [^SwipeActionsBehavior s] (.open s))
(defn swipe-offset [^SwipeActionsBehavior s state k] (.offset s state k))
(defn swipe-content-attrs [^SwipeActionsBehavior s state k] (.content-attrs s state k))
(defn swipe-actions-attrs [^SwipeActionsBehavior s state k side] (.actions-attrs s state k side))
(defn swipe-bind-row [^SwipeActionsBehavior s el k] (.bind-row s el k))
(defn swipe-bind-actions [^SwipeActionsBehavior s el k side] (.bind-actions s el k side))
(defn swipe-show!
  ([^SwipeActionsBehavior s k side] (.show! s k side nil))
  ([^SwipeActionsBehavior s k side opts] (.show! s k side opts)))
(defn swipe-close!
  ([^SwipeActionsBehavior s] (.close! s nil))
  ([^SwipeActionsBehavior s opts] (.close! s opts)))
(defn swipe-pointerdown! [^SwipeActionsBehavior s event k el] (.pointerdown! s event k el))
(defn swipe-keydown! [^SwipeActionsBehavior s event k] (.keydown! s event k))
