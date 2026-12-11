(ns shadow.grove.ui.behavior.pointer
  "Pointer drag tracking, rAF move coalescing, click suppression, and single-drag sessions.

   Exports:
   - `(create-drag-session on-destroy)` -> `DragSession` enforcing at most one active
     pointer drag with auto-cancel on destroy; methods `.active?`, `.accepts?` [ev],
     `.start!` [el down opts], `.start-on-move!` [el down {:keys [pick on-tap] ...}], `.cancel!`.
   - `(bind-drag! el down opts)`:
       :threshold (default 0), :lock?, :cancel-on-escape?, :coalesce? (default true),
       :on-start (fn [ev]), :on-move (fn [{:keys [x y movement-x movement-y locked? event]}]),
       :on-end (fn [ev canceled?]). Returns zero-arg `stop!` cleanup fn.
   - `drag-threshold` (3), `is-drag?` [dx dy], `is-drag-press?` [ev],
     `secondary-pointer?` [ev], `request-pointer-lock!` [el], `swallow-next-click!`.

   Usage:
     (store/define-primitive
       {:name :draggable :state (fn [_] {})
        :api (fn [ctx] (pointer/create-drag-session (:on-destroy ctx)))
        :slots {:handle {:on {:pointerdown (fn [e {:keys [api el]}]
                                             (when (.accepts? api e)
                                               (.start! api el e {:threshold pointer/drag-threshold
                                                                  :on-move (fn [{:keys [x y]}] ...)})))}}}})"
  (:require
    [shadow.cljs.modern :as modern]
    [shadow.grove.ui.dom :as dom]))

(def drag-threshold
  "Pointer movement in pixels before a press is considered a drag (and clicks are swallowed)."
  3)

(defn is-drag?
  "True when pointer displacement `(dx, dy)` reaches `drag-threshold`."
  [dx dy]
  (or (>= (js/Math.abs (double dx)) drag-threshold)
      (>= (js/Math.abs (double dy)) drag-threshold)))

(defonce followed-presses (js/WeakSet.))

(defn is-drag-press?
  "True when `event` has already been claimed by `bind-drag!`."
  [^js event]
  (boolean (and event (.has followed-presses event))))

(defn secondary-pointer? [^js event]
  (boolean
    (and (false? (.-isPrimary event))
         (let [pt (.-pointerType event)]
           (and (not= "mouse" pt) (not= "" pt))))))

(defn request-pointer-lock! [^js el]
  (when (and el (fn? (.-requestPointerLock el)))
    (try
      (let [res (.requestPointerLock el)]
        (when (and res (fn? (.-catch res)))
          (.catch res (fn [_]))))
      (catch :default _))))

(defn lost-pointer-event
  "Creates a synthetic `pointercancel` event at the last known position when window focus is lost."
  [^js view ^js last-ev]
  (let [Ctor (or (when view (.-PointerEvent view))
                 (when (exists? js/PointerEvent) js/PointerEvent))]
    (if Ctor
      (Ctor. "pointercancel"
        #js {:pointerId (.-pointerId last-ev)
             :pointerType (.-pointerType last-ev)
             :isPrimary (.-isPrimary last-ev)
             :clientX (.-clientX last-ev)
             :clientY (.-clientY last-ev)})
      last-ev)))

(defn swallow-next-click!
  "Suppresses the synthetic `click` / `auxclick` fired after a drag or hold completes."
  ([^js doc] (swallow-next-click! doc false nil nil))
  ([^js doc until-release? pointer-id] (swallow-next-click! doc until-release? pointer-id nil))
  ([^js doc until-release? pointer-id spared]
   (when doc
     (let [^js view (or (.-defaultView doc) js/window)
           ours? (fn [^js e]
                   (or (nil? pointer-id)
                       (nil? (.-pointerId e))
                       (= (.-pointerId e) pointer-id)))
           spared-target? (fn [^js t]
                            (boolean
                              (and t (seq spared)
                                   (some (fn [^js el] (and el (.contains el t))) spared))))
           swallow-ref (volatile! nil)
           forget-ref (volatile! nil)
           press-ref (volatile! nil)
           release-ref (volatile! nil)
           forget! (fn []
                     (when-let [s @swallow-ref]
                       (.removeEventListener doc "click" s true)
                       (.removeEventListener doc "auxclick" s true))
                     (when-let [p @press-ref]
                       (.removeEventListener doc "pointerdown" p true))
                     (when-let [r @release-ref]
                       (.removeEventListener doc "pointerup" r true)
                       (.removeEventListener doc "pointercancel" r true)))
           swallow! (fn [^js e]
                      (when (ours? e)
                        (when-not (spared-target? (.-target e))
                          (.preventDefault e)
                          (.stopPropagation e))
                        (when-let [s @swallow-ref]
                          (.removeEventListener doc "click" s true)
                          (.removeEventListener doc "auxclick" s true))))
           on-press (fn [^js e]
                      (when (ours? e)
                        (forget!)))
           on-release (fn [^js e]
                        (when (ours? e)
                          (.setTimeout view forget! 0)))]
       (vreset! swallow-ref swallow!)
       (vreset! forget-ref forget!)
       (vreset! press-ref on-press)
       (vreset! release-ref on-release)
       (.addEventListener doc "click" swallow! true)
       (.addEventListener doc "auxclick" swallow! true)
       (.addEventListener doc "pointerdown" on-press true)
       (if-not until-release?
         (.setTimeout view forget! 0)
         (do
           (.addEventListener doc "pointerup" on-release true)
           (.addEventListener doc "pointercancel" on-release true)))
       forget!))))

(defn bind-drag!
  "Follows a single pointer press from `down` until release, cancel, or optional Escape.
   Coalesces `pointermove` callbacks to animation frames (flushing before `on-end`) and
   suppresses the trailing click when movement crossed `drag-threshold`.

   Options:
     :threshold         - pixels to move before starting (default 0)
     :lock?             - request pointer lock for mouse drags once moving
     :cancel-on-escape? - press Escape to cancel the drag
     :coalesce?         - coalesce pointermove via rAF (default true)
     :on-start          - (fn [event]) returning false aborts the drag
     :on-move           - (fn [{:keys [x y movement-x movement-y locked? event]}])
     :on-end            - (fn [event canceled?])
   Returns a zero-arg `stop!` cleanup function."
  [^js el ^js down {:keys [threshold lock? cancel-on-escape? coalesce? on-start on-move on-end]
                    :or {coalesce? true}}]
  (.add followed-presses down)
  (let [^js doc (or (.-ownerDocument el) js/document)
        ^js view (or (.-defaultView doc) js/window)
        pid (.-pointerId down)
        thresh (double (or threshold 0))
        frame (volatile! 0)
        has-pending? (volatile! false)
        pending (volatile! {:x (.-clientX down)
                            :y (.-clientY down)
                            :movement-x 0.0
                            :movement-y 0.0
                            :locked? false
                            :event down})
        last-x (volatile! (.-clientX down))
        last-y (volatile! (.-clientY down))
        started? (volatile! (and (zero? thresh) (nil? on-start)))
        dragged? (volatile! false)
        stopped? (volatile! false)
        esc-attached? (volatile! false)
        capture! (fn []
                   (when (fn? (.-setPointerCapture el))
                     (try (.setPointerCapture el pid) (catch :default _))))
        locked? (fn []
                  (identical? (.-pointerLockElement doc) el))
        flush! (fn []
                 (vreset! frame 0)
                 (when @has-pending?
                   (vreset! has-pending? false)
                   (let [sample @pending]
                     (vswap! pending assoc :movement-x 0.0 :movement-y 0.0)
                     (when on-move
                       (on-move sample)))))
        stop-ref (volatile! nil)
        end-ref (volatile! nil)
        on-escape (fn [^js e]
                    (when (= "Escape" (.-key e))
                      (.preventDefault e)
                      (.stopPropagation e)
                      (when @dragged?
                        (swallow-next-click! doc true pid))
                      (when-let [ef @end-ref]
                        (ef (:event @pending) true))))
        attach-escape! (fn []
                         (when (and cancel-on-escape? (not @esc-attached?))
                           (vreset! esc-attached? true)
                           (.addEventListener doc "keydown" on-escape true)))
        on-move-ev (fn [^js e]
                     (when (and (not @stopped?) (= (.-pointerId e) pid))
                       (if (and (= "mouse" (.-pointerType e)) (zero? (.-buttons e)))
                         (when-let [ef @end-ref]
                           (ef e false))
                         (let [proceed?
                               (if @started?
                                 true
                                 (let [dx (js/Math.abs (- (.-clientX e) (.-clientX down)))
                                       dy (js/Math.abs (- (.-clientY e) (.-clientY down)))]
                                   (if (and (pos? thresh) (< dx thresh) (< dy thresh))
                                     false
                                     (do
                                       (vreset! started? true)
                                       (if (and on-start (false? (on-start e)))
                                         (do (when-let [sf @stop-ref] (sf))
                                             false)
                                         (do
                                           (when (pos? thresh)
                                             (capture!))
                                           (attach-escape!)
                                           true))))))]
                           (when proceed?
                             (when (and (not @dragged?)
                                        (is-drag? (- (.-clientX e) (.-clientX down))
                                                  (- (.-clientY e) (.-clientY down))))
                               (vreset! dragged? true)
                               (when (and lock? (= "mouse" (.-pointerType down)))
                                 (request-pointer-lock! el)))
                             (let [is-lk? (locked?)
                                   cx (.-clientX e)
                                   cy (.-clientY e)
                                   mx (if is-lk? (.-movementX e) (- cx @last-x))
                                   my (if is-lk? (.-movementY e) (- cy @last-y))]
                               (vreset! last-x cx)
                               (vreset! last-y cy)
                               (vswap! pending
                                 (fn [p]
                                   {:x cx
                                    :y cy
                                    :movement-x (+ (:movement-x p) mx)
                                    :movement-y (+ (:movement-y p) my)
                                    :locked? is-lk?
                                    :event e}))
                               (vreset! has-pending? true)
                               (if coalesce?
                                 (when (zero? @frame)
                                   (vreset! frame (.requestAnimationFrame view flush!)))
                                 (flush!))))))))
        on-up-ev (fn [^js e]
                   (when (and (not @stopped?) (= (.-pointerId e) pid))
                     (when @dragged?
                       (swallow-next-click! doc))
                     (when-let [ef @end-ref]
                       (ef e false))))
        on-cancel-ev (fn [^js e]
                       (when (and (not @stopped?) (= (.-pointerId e) pid))
                         (when-let [ef @end-ref]
                           (ef e true))))
        on-blur-ev (fn [_]
                     (when-not @stopped?
                       (when-let [ef @end-ref]
                         (ef (lost-pointer-event view (:event @pending)) true))))
        stop! (fn []
                (when-not @stopped?
                  (vreset! stopped? true)
                  (when (pos? @frame)
                    (.cancelAnimationFrame view @frame)
                    (vreset! frame 0))
                  (.removeEventListener doc "pointermove" on-move-ev)
                  (.removeEventListener doc "pointerup" on-up-ev)
                  (.removeEventListener doc "pointercancel" on-cancel-ev)
                  (.removeEventListener view "blur" on-blur-ev)
                  (when @esc-attached?
                    (vreset! esc-attached? false)
                    (.removeEventListener doc "keydown" on-escape true))
                  (when (and (fn? (.-hasPointerCapture el)) (.hasPointerCapture el pid))
                    (try (.releasePointerCapture el pid) (catch :default _)))
                  (when (locked?)
                    (try (.exitPointerLock doc) (catch :default _)))))
        end! (fn [ev canceled?]
               (when-not @stopped?
                 (flush!)
                 (stop!)
                 (when on-end
                   (on-end ev (boolean canceled?)))))]
    (vreset! stop-ref stop!)
    (vreset! end-ref end!)
    (when (zero? thresh)
      (capture!))
    (.addEventListener doc "pointermove" on-move-ev)
    (.addEventListener doc "pointerup" on-up-ev)
    (.addEventListener doc "pointercancel" on-cancel-ev)
    (.addEventListener view "blur" on-blur-ev)
    (when @started?
      (attach-escape!))
    stop!))

(modern/defclass DragSession
  (field running nil)

  (constructor [this on-destroy]
    (set! running nil)
    (when (fn? on-destroy)
      (on-destroy #(.cancel! this))))

  Object
  (active? [_]
    (some? running))

  (accepts? [_ ^js event]
    (cond
      (or (nil? event)
          (not= 0 (.-button event))
          (secondary-pointer? event)
          (.-defaultPrevented event))
      false

      :else
      (do
        (when (and running
                   (not (identical? (:down running) event))
                   (= (.-pointerType ^js (:down running)) (.-pointerType event)))
          ((:cancel running)))
        (nil? running))))

  (start! [_ ^js el ^js down opts]
    (let [drag-box (volatile! nil)
          finish! (fn []
                    (when (identical? running @drag-box)
                      (set! running nil)))
          user-on-start (:on-start opts)
          user-on-end (:on-end opts)
          stop! (bind-drag! el down
                  (assoc opts
                    :on-start (when user-on-start
                                (fn [ev]
                                  (let [res (user-on-start ev)]
                                    (when (false? res)
                                      (finish!))
                                    res)))
                    :on-end (fn [ev canceled?]
                              (finish!)
                              (when user-on-end
                                (user-on-end ev canceled?)))))
          entry {:down down
                 :cancel (fn []
                           (finish!)
                           (stop!)
                           (when user-on-end
                             (user-on-end down true)))}]
      (vreset! drag-box entry)
      (set! running entry)
      entry))

  (start-on-move! [this ^js el ^js down {:keys [pick on-tap] :as opts}]
    (let [^js doc (or (.-ownerDocument el) js/document)
          pid (.-pointerId down)
          ours? (fn [^js e] (= (.-pointerId e) pid))
          waiting-box (volatile! nil)
          cleanups-ref (volatile! [])
          stop-waiting! (fn []
                          (let [cs @cleanups-ref]
                            (vreset! cleanups-ref [])
                            (doseq [c cs] (when c (c))))
                          (when (identical? running @waiting-box)
                            (set! running nil)))
          drag-opts (dissoc opts :pick :on-tap)
          user-on-end (:on-end drag-opts)
          u-move (dom/on doc "pointermove"
                   (fn [^js move]
                     (when (ours? move)
                       (let [picked (pick move)]
                         (when (some? picked)
                           (stop-waiting!)
                           (when picked
                             (.start! this el move
                               (assoc drag-opts
                                 :on-end (fn [^js up canceled?]
                                           (let [drag-from? (fn [^js origin]
                                                              (is-drag? (- (.-clientX up) (.-clientX origin))
                                                                        (- (.-clientY up) (.-clientY origin))))]
                                             (when (and (not canceled?) (drag-from? down) (not (drag-from? move)))
                                               (swallow-next-click! doc)))
                                           (when user-on-end
                                             (user-on-end up canceled?))))))))))
                   nil)
          u-up (dom/on doc "pointerup"
                 (fn [^js up]
                   (when (ours? up)
                     (stop-waiting!)
                     (when on-tap (on-tap up))))
                 nil)
          u-cancel (dom/on doc "pointercancel"
                     (fn [^js cancel]
                       (when (ours? cancel)
                         (stop-waiting!)))
                     nil)
          entry {:down down :cancel stop-waiting!}]
      (vreset! cleanups-ref [u-move u-up u-cancel])
      (vreset! waiting-box entry)
      (set! running entry)
      entry))

  (cancel! [_]
    (when-let [{:keys [cancel]} running]
      (cancel))))

(defn create-drag-session
  "Creates a `DragSession` that allows at most one active pointer drag on a controller
   and cancels automatically when `on-destroy` runs."
  ([on-destroy]
   (DragSession. on-destroy)))
