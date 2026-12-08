(ns shadow.grove.ui.behavior.repeat
  "Press-and-hold and auto-repeat behaviors for buttons, steppers, and long-press actions.
   Mouse press steps immediately and repeats; touch/pen defers stepping until hold or tap
   release so scrolling stays intact; keyboard/assistive clicks (`detail === 0`) step once.

   Public API:
     (bind-hold! el {:keys [delay-ms repeat-ms tolerance keys disabled? on-press on-hold on-end]})
       delay-ms 500, repeat-ms nil (single hold), tolerance 10px, keys #{\" \" \"Enter\"}
     (bind-repeat! el {:keys [disabled? on-step on-done delay-ms interval-ms touch-slop]})
       delay-ms 400, interval-ms 75, touch-slop 10px
     (point-in-rect? x y rect) -> bool

   Usage in `store/define-primitive`:
     :slots
     {:increment
      {:bind (fn [el {:keys [api]}]
               (repeat/bind-repeat! el
                 {:disabled? #(:disabled? (store/store-get (:store api)))
                  :on-step (fn [ev] (.step! api 1 ev))
                  :on-done (fn [ev] (.commit! api ev))}))}}"
  (:require
    [shadow.grove.ui.behavior.pointer :as pointer]
    [shadow.grove.ui.dom :as dom]))

(defn bind-hold!
  "Binds press-and-hold interaction to `el`.
   Sets `--hold-delay`, `data-holding` while pressed, and `data-held` once `delay-ms` elapses.
   Works with mouse, touch, pen, and keyboard (`:keys`, default `[\" \" \"Enter\"]`).
   Options:
     :delay-ms  - hold duration before firing `:on-hold` (default 500)
     :repeat-ms - optional repeat interval after first hold (default nil = fire once)
     :tolerance - pointer movement in px before canceling hold (default 10; use `js/Infinity` to disable)
     :keys      - seq of key strings that trigger hold (default `[\" \" \"Enter\"]`)
     :disabled? - (fn [] bool)
     :on-press  - (fn [{:keys [event input]}]) returning false refuses the press
     :on-hold   - (fn [{:keys [event input count]}]) returning false stops repeating
     :on-end    - (fn [{:keys [event input held? canceled?]}])"
  [^js el {:keys [delay-ms repeat-ms tolerance keys disabled? on-press on-hold on-end]}]
  (let [^js doc (or (.-ownerDocument el) js/document)
        ^js view (or (.-defaultView doc) js/window)
        delay (if (and (number? delay-ms) (>= delay-ms 0)) delay-ms 500)
        tol (if (number? tolerance) tolerance 10)
        key-set (if (some? keys) (set keys) #{" " "Enter"})
        is-disabled? (or disabled? (constantly false))
        press (volatile! nil)
        swallow-key! (fn [k]
                       (let [cs (volatile! [])
                             clear! (fn []
                                      (doseq [c @cs] (when c (c)))
                                      (vreset! cs []))]
                         (vreset! cs
                           [(dom/on el "keydown" (fn [^js d] (when (= (.-key d) k) (.preventDefault d))) nil)
                            (dom/on el "keyup" (fn [^js u]
                                                 (when (= (.-key u) k)
                                                   (.preventDefault u)
                                                   (clear!)))
                              nil)
                            (dom/on el "blur" (fn [_] (clear!)) nil)])))
        stop! (fn []
                (when-let [cur @press]
                  (vreset! press nil)
                  (.clearTimeout view (:timer cur))
                  (when-let [un (:unlisten cur)] (un))
                  (.removeAttribute el "data-holding")
                  (.removeAttribute el "data-held")
                  cur))
        end! (fn [^js ev canceled?]
               (when-let [cur (stop!)]
                 (let [{:keys [input pid key held?]} cur]
                   (when (and (some? pid) (or held? canceled?) (not= "pointercancel" (.-type ev)))
                     (let [released? (= "pointerup" (.-type ev))]
                       (pointer/swallow-next-click! doc (not released?) (when-not released? pid))))
                   (when (and (some? key) canceled? (identical? (.-activeElement doc) el))
                     (swallow-key! key))
                   (when on-end
                     (on-end {:event ev :input input :held? held? :canceled? (boolean canceled?)}))
                   (when (and (some? key) (not held?) (not canceled?))
                     (dom/synthesize-key-click! el)))))
        cancels (fn []
                  [(dom/on doc "keydown"
                     (fn [^js e]
                       (when (= "Escape" (.-key e))
                         (.preventDefault e)
                         (.stopPropagation e)
                         (end! e true)))
                     true)
                   (dom/on el "blur" (fn [^js b] (end! b true)) nil)
                   (dom/on view "blur" (fn [^js b] (end! b true)) nil)])
        start! (fn [details extra listen-fn]
                 (if (or @press (is-disabled?) (and on-press (false? (on-press details))))
                   false
                   (let [cnt (volatile! 0)
                         entry-ref (volatile! nil)
                         tick (fn tick []
                                (let [cur @press]
                                  (when (and cur (identical? cur @entry-ref) (not (is-disabled?)))
                                    (let [updated (assoc cur :held? true)]
                                      (vreset! entry-ref updated)
                                      (vreset! press updated))
                                    (.setAttribute el "data-held" "")
                                    (let [next-c (vswap! cnt inc)
                                          keep-going? (not (false? (when on-hold (on-hold (assoc details :count next-c)))))]
                                      (when (and keep-going? repeat-ms (pos? repeat-ms) (identical? @press @entry-ref))
                                        (let [t (.setTimeout view tick repeat-ms)
                                              u (assoc @entry-ref :timer t)]
                                          (vreset! entry-ref u)
                                          (vreset! press u)))))))
                         ls (listen-fn)
                         t (.setTimeout view tick delay)
                         entry (merge {:input (:input details)
                                       :held? false
                                       :timer t
                                       :unlisten (fn [] (doseq [u ls] (when u (u))))}
                                      extra)]
                     (vreset! entry-ref entry)
                     (vreset! press entry)
                     (.setAttribute el "data-holding" "")
                     true)))
        off-pd (dom/on el "pointerdown"
                 (fn [^js e]
                   (let [secondary? (and (false? (.-isPrimary e)) (not= "mouse" (.-pointerType e)))]
                     (when (and (= 0 (.-button e))
                                (not secondary?)
                                (not (.-defaultPrevented e)))
                       (let [input (if (seq (.-pointerType e)) (.-pointerType e) "mouse")
                             pid (.-pointerId e)
                             sx (.-clientX e)
                             sy (.-clientY e)
                             ours? (fn [^js m] (= (.-pointerId m) pid))]
                         (start! {:event e :input input} {:pid pid}
                           (fn []
                             (into
                               [(dom/on doc "pointermove"
                                  (fn [^js m]
                                    (when (ours? m)
                                      (if (and (= "mouse" (.-pointerType m)) (zero? (.-buttons m)))
                                        (end! m false)
                                        (when (and (not (:held? @press))
                                                   (> (js/Math.hypot (- (.-clientX m) sx) (- (.-clientY m) sy)) tol))
                                          (end! m true)))))
                                  nil)
                                (dom/on doc "pointerup" (fn [^js u] (when (ours? u) (end! u false))) nil)
                                (dom/on doc "pointercancel" (fn [^js c] (when (ours? c) (end! c true))) nil)
                                (dom/on doc "contextmenu" (fn [^js m] (when (not= "mouse" input) (.preventDefault m))) nil)]
                               (cancels))))))))
                 nil)
        off-kd (dom/on el "keydown"
                 (fn [^js e]
                   (when (and (identical? (.-target e) el)
                              (contains? key-set (.-key e)))
                     (if (= "keyboard" (:input @press))
                       (.preventDefault e)
                       (when-not (or (.-repeat e)
                                     (.-defaultPrevented e)
                                     (.-altKey e)
                                     (.-ctrlKey e)
                                     (.-metaKey e))
                         (let [k (.-key e)]
                           (when (start! {:event e :input "keyboard"} {:key k}
                                   (fn []
                                     (into
                                       [(dom/on el "keyup"
                                          (fn [^js u]
                                            (when (= (.-key u) k)
                                              (.preventDefault u)
                                              (end! u false)))
                                          nil)]
                                       (cancels))))
                             (.preventDefault e)))))))
                 nil)]
    (.. el -style (setProperty "--hold-delay" (str delay "ms")))
    (.. el -style (setProperty "-webkit-touch-callout" "none"))
    (fn []
      (stop!)
      (when off-pd (off-pd))
      (when off-kd (off-kd))
      (.. el -style (removeProperty "--hold-delay"))
      (.. el -style (removeProperty "-webkit-touch-callout")))))

(defn point-in-rect? [x y ^js rect]
  (and rect
       (pos? (.-width rect))
       (pos? (.-height rect))
       (>= x (.-left rect))
       (<= x (.-right rect))
       (>= y (.-top rect))
       (<= y (.-bottom rect))))

(defn bind-repeat!
  "Binds press-and-hold auto-repeat to `el`.
   Options:
     :disabled?   - fn returning boolean
     :on-step     - (fn [event]) called on each step
     :on-done     - (fn [event]) called once when a press that stepped ends (for commit!)
     :delay-ms    - initial hold delay before repeating (default 400)
     :interval-ms - repeat cadence (default 75)
     :touch-slop  - touch/pen movement threshold in px to cancel pending hold (default 10)"
  [^js el {:keys [disabled? on-step on-done delay-ms interval-ms touch-slop]}]
  (let [is-disabled? (or disabled? (constantly false))
        delay (if (and (number? delay-ms) (>= delay-ms 0)) delay-ms 400)
        interval (if (and (number? interval-ms) (pos? interval-ms)) interval-ms 75)
        slop (if (and (number? touch-slop) (>= touch-slop 0)) touch-slop 10)
        press (volatile! nil)
        held? (volatile! false)
        paused? (volatile! false)
        steps (volatile! 0)
        delay-timer (volatile! nil)
        interval-timer (volatile! nil)
        clear-timers! (fn []
                        (when-let [t @delay-timer]
                          (js/clearTimeout t)
                          (vreset! delay-timer nil))
                        (when-let [t @interval-timer]
                          (js/clearInterval t)
                          (vreset! interval-timer nil)))
        capture-pointer! (fn [pid]
                           (when (and el (fn? (.-setPointerCapture el)))
                             (try
                               (.setPointerCapture el pid)
                               true
                               (catch :default _ false))))
        release-pointer! (fn [pid]
                           (when (and el (fn? (.-hasPointerCapture el)) (.hasPointerCapture el pid))
                             (try
                               (.releasePointerCapture el pid)
                               (catch :default _))))
        cleanup-press! (fn []
                         (clear-timers!)
                         (when-let [p @press]
                           (vreset! press nil)
                           (vreset! held? false)
                           (vreset! paused? false)
                           (vreset! steps 0)
                           (doseq [c (:cleanups p)]
                             (when c (c)))
                           (when (:captured? p)
                             (release-pointer! (:pid p)))
                           p))
        do-step! (fn [ev]
                   (vswap! steps inc)
                   (when on-step (on-step ev)))
        finish! (fn [ev canceled?]
                  (when @press
                    (let [was-held? @held?
                          step-count @steps
                          p (cleanup-press!)
                          mouse? (:mouse? p)]
                      (cond
                        (and (not mouse?)
                             (not canceled?)
                             (not was-held?)
                             (zero? step-count)
                             (not (is-disabled?)))
                        (do
                          (when on-step (on-step ev))
                          (when on-done (on-done ev)))

                        (pos? step-count)
                        (when on-done (on-done ev))))))
        start-interval! (fn [ev]
                          (when-let [t @interval-timer]
                            (js/clearInterval t))
                          (vreset! interval-timer
                            (js/setInterval
                              (fn []
                                (when @press
                                  (cond
                                    (is-disabled?) (finish! ev false)
                                    (not @paused?) (do-step! ev))))
                              interval)))
        off-pd (dom/on el "pointerdown"
                 (fn [^js e]
                   (when (and (nil? @press)
                              (zero? (.-button e))
                              (not (.-defaultPrevented e))
                              (not (is-disabled?)))
                     (let [raw-pt (.-pointerType e)
                           pt (if (seq raw-pt) raw-pt "mouse")
                           mouse? (= "mouse" pt)
                           pid (.-pointerId e)
                           start-x (.-clientX e)
                           start-y (.-clientY e)
                           bounds (when (fn? (.-getBoundingClientRect el))
                                    (.getBoundingClientRect el))
                           down-inside? (point-in-rect? start-x start-y bounds)
                           track-mouse-buttons? (and mouse? (pos? (.-buttons e)))
                           u-move (dom/on js/window "pointermove"
                                    (fn [^js me]
                                      (when (and @press (= pid (.-pointerId me)))
                                        (cond
                                          (and track-mouse-buttons? (zero? (.-buttons me)))
                                          (finish! me false)

                                          (and (not mouse?) (not @held?))
                                          (when (> (js/Math.hypot (- (.-clientX me) start-x)
                                                                  (- (.-clientY me) start-y))
                                                   slop)
                                            (finish! me true))

                                          (and down-inside? (or mouse? @held?))
                                          (vreset! paused?
                                            (not (point-in-rect? (.-clientX me) (.-clientY me) bounds))))))
                                    nil)
                           u-up (dom/on js/window "pointerup"
                                  (fn [^js ue]
                                    (when (and @press (= pid (.-pointerId ue)))
                                      (finish! ue false)))
                                  nil)
                           u-cancel (dom/on js/window "pointercancel"
                                      (fn [^js ce]
                                        (when (and @press (= pid (.-pointerId ce)))
                                          (finish! ce true)))
                                      nil)
                           u-blur (dom/on js/window "blur"
                                    (fn [^js be]
                                      (when @press
                                        (finish! be true)))
                                    nil)
                           u-lost (dom/on el "lostpointercapture"
                                    (fn [^js le]
                                      (when (and @press (= pid (.-pointerId le)))
                                        (finish! le false)))
                                    nil)
                           u-leave (dom/on el "pointerleave"
                                     (fn [_]
                                       (when (and @press (or mouse? @held?))
                                         (vreset! paused? true)))
                                     nil)
                           u-enter (dom/on el "pointerenter"
                                     (fn [_]
                                       (when (and @press (or mouse? @held?))
                                         (vreset! paused? false)))
                                     nil)
                           u-ctx (when-not mouse?
                                   (dom/on js/document "contextmenu"
                                     (fn [^js ce]
                                       (when @press
                                         (.preventDefault ce)))
                                     nil))
                           cleanups [u-move u-up u-cancel u-blur u-lost u-leave u-enter u-ctx]]
                       (vreset! held? false)
                       (vreset! paused? false)
                       (vreset! steps 0)
                       (if mouse?
                         (do
                           (.preventDefault e)
                           (let [captured? (boolean (capture-pointer! pid))]
                             (vreset! press {:pid pid :mouse? true :captured? captured? :cleanups cleanups}))
                           (do-step! e)
                           (when @press
                             (clear-timers!)
                             (vreset! delay-timer
                               (js/setTimeout
                                 (fn []
                                   (vreset! delay-timer nil)
                                   (when @press
                                     (if (is-disabled?)
                                       (finish! e false)
                                       (do
                                         (vreset! held? true)
                                         (start-interval! e)))))
                                 delay))))
                         (do
                           ;; Touch/pen: do NOT preventDefault and do NOT step immediately
                           ;; so native page scrolling remains uninterrupted.
                           (vreset! press {:pid pid :mouse? false :captured? false :cleanups cleanups})
                           (clear-timers!)
                           (vreset! delay-timer
                             (js/setTimeout
                               (fn []
                                 (vreset! delay-timer nil)
                                 (when @press
                                   (if (is-disabled?)
                                     (finish! e true)
                                     (do
                                       (vreset! held? true)
                                       (when (capture-pointer! pid)
                                         (vswap! press assoc :captured? true))
                                       (do-step! e)
                                       (when @press
                                         (if (is-disabled?)
                                           (finish! e false)
                                           (start-interval! e)))))))
                               delay)))))))
                 nil)
        off-click (dom/on el "click"
                    (fn [^js e]
                      (cond
                        (is-disabled?)
                        (.preventDefault e)

                        ;; Keyboard / screen-reader / programmatic click (detail === 0);
                        ;; normal mouse clicks and touch taps have detail >= 1 and are
                        ;; already handled by the pointer sequence above.
                        (and (zero? (.-detail e))
                             (not (.-defaultPrevented e)))
                        (do
                          (when on-step (on-step e))
                          (when on-done (on-done e)))))
                    nil)]
    (fn []
      (cleanup-press!)
      (when off-pd (off-pd))
      (when off-click (off-click)))))
