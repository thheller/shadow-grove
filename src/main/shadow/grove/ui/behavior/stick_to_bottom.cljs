(ns shadow.grove.ui.behavior.stick-to-bottom
  "Auto-following scroll container for streaming chats and logs: tracks bottom follow state,
   preserves reading position via row pinning when scrolled up, tracks `:unseen?`, and
   anchors top-prepends.

   Public API:
     (create-stick-to-bottom & [{:keys [initial? threshold on-change]}]) -> StickToBottom
       :initial?  - start following bottom (default true)
       :threshold - px from bottom considered at-bottom (default 24)
       :on-change - (fn [{:keys [following? at-bottom? unseen?]}])
     (stick-state s) -> {:following? bool :at-bottom? bool :unseen? bool}
     (stick-subscribe s listener) -> unsub-fn
     (stick-connect s el) -> disconnect-fn
     (stick-scroll-to-bottom! s & [{:keys [behavior]}])
     (stick-release! s) (stick-prepend! s) (stick-destroy! s)
   - `StickToBottom` implements `IDeref`, `IWatchable` (`sg/watch`), and `IRefDestroy`
     (disconnects active scroller listeners/observers on unmount).

   Usage in `store/define-primitive` (or standalone):
     :api (fn [ctx]
               (stick/create-stick-to-bottom
                 {:on-change #(store/store-set! (:store ctx) %)}))
     :slots {:viewport {:bind (fn [el {:keys [api]}] (stick/stick-connect api el))}
             :jump-btn {:press (fn [{:keys [api]} _]
                                 (stick/stick-scroll-to-bottom! api {:behavior :smooth}))}}"
  (:require
    [shadow.cljs.modern :as modern]
    [shadow.grove.protocols :as gp]))

(defn- editing-target? [^js target]
  (boolean
    (when (and target (.-tagName target))
      (or (.-isContentEditable target)
          (= "INPUT" (.-tagName target))
          (= "TEXTAREA" (.-tagName target))
          (= "SELECT" (.-tagName target))))))

(defn- rows-parent [^js el]
  (loop [^js p el]
    (let [ch (.-children p)]
      (if (and (= 1 (.-length ch))
               (pos? (.-length (.-children (aget ch 0)))))
        (recur (aget ch 0))
        p))))

(defn- row-offset [^js el ^js row]
  (+ (- (.-top (.getBoundingClientRect row))
        (.-top (.getBoundingClientRect el)))
     (.-scrollTop el)))

(modern/defclass StickToBottom
  (field state)
  (field threshold-val 24)
  (field on-change-fn)
  (field listeners)
  (field watches {})
  (field active-disconnect nil)
  (field scroller nil)
  (field ours nil)
  (field ^number last-top 0.0)
  (field ^number last-height 0.0)
  (field anchor nil)
  (field pinned nil)

  (constructor [_ opts]
    (let [{:keys [initial? threshold on-change]
           :or {initial? true threshold 24}} (or opts {})]
      (set! state {:following? (boolean initial?)
                   :at-bottom? true
                   :unseen? false})
      (set! threshold-val threshold)
      (set! on-change-fn on-change)
      (set! listeners (js/Set.))
      (set! watches {})
      (set! active-disconnect nil)
      (set! scroller nil)
      (set! ours nil)
      (set! last-top 0.0)
      (set! last-height 0.0)
      (set! anchor nil)
      (set! pinned nil)))

  cljs.core/IDeref
  (-deref [_] state)

  cljs.core/IWatchable
  (-notify-watches [this _oldval _newval]
    this)
  (-add-watch [this k f]
    (when-let [old-unsub (get watches k)]
      (old-unsub))
    (let [prev-ref (volatile! state)
          unsub (.subscribe this
                  (fn []
                    (let [prev @prev-ref
                          nxt state]
                      (when (not= prev nxt)
                        (vreset! prev-ref nxt)
                        (f k this prev nxt)))))]
      (set! watches (assoc watches k unsub)))
    this)
  (-remove-watch [this k]
    (when-let [unsub (get watches k)]
      (unsub)
      (set! watches (dissoc watches k)))
    this)

  gp/IRefDestroy
  (-ref-destroy! [this]
    (.destroy! this))

  Object
  (distance [_ ^js el]
    (- (.-scrollHeight el) (.-clientHeight el) (.-scrollTop el)))

  (set-state! [_ patch]
    (let [merged0 (merge state patch)
          merged (if (:at-bottom? merged0) (assoc merged0 :unseen? false) merged0)]
      (when (not= merged state)
        (set! state merged)
        (when (fn? on-change-fn) (on-change-fn merged))
        (doseq [l (js/Array.from listeners)]
          (l)))))

  (pin! [_ ^js el]
    (set! pinned nil)
    (when-not (:following? state)
      (let [^js rows (.-children (rows-parent el))
            ^js box (.getBoundingClientRect el)
            n (.-length rows)
            found (loop [lo 0
                         hi (dec n)
                         hit nil]
                    (if (> lo hi)
                      hit
                      (let [mid (unsigned-bit-shift-right (+ lo hi) 1)
                            probe (loop [p mid]
                                    (if (and (<= p hi)
                                             (zero? (.-length (.getClientRects (aget rows p)))))
                                      (recur (inc p))
                                      p))]
                        (if (> probe hi)
                          (recur lo (dec mid) hit)
                          (let [^js row (aget rows probe)
                                ^js rect (.getBoundingClientRect row)]
                            (if (<= (.-bottom rect) (.-top box))
                              (recur (inc probe) hi hit)
                              (recur lo (dec mid) {:row row :rect rect})))))))]
        (when (and found (< (.-top ^js (:rect found)) (.-bottom box)))
          (set! pinned {:row (:row found)
                        :top (+ (- (.-top ^js (:rect found)) (.-top box))
                                (.-scrollTop el))})))))

  (to-end! [_ ^js el behavior]
    (let [top (- (.-scrollHeight el) (.-clientHeight el))]
      (set! ours (max 0 (js/Math.round top)))
      (if (= behavior :smooth)
        (.scrollTo el #js {:top top :behavior "smooth"})
        (set! (.-scrollTop el) top))))

  (on-resized! [this]
    (when-let [^js el scroller]
      (let [unseen? (cond
                      (and (some? anchor) (not= (.-scrollHeight el) last-height))
                      (let [next-top (js/Math.round (- (.-scrollHeight el) (.-clientHeight el) anchor))]
                        (set! ours next-top)
                        (set! (.-scrollTop el) next-top)
                        (set! anchor nil)
                        false)

                      (:following? state)
                      (do (.to-end! this el nil) false)

                      :else
                      (let [moved (if (and pinned (.contains el (:row pinned)))
                                    (- (row-offset el (:row pinned)) (:top pinned))
                                    0.0)]
                        (when (>= (js/Math.abs moved) 1.0)
                          (let [clamped? (and (< (.-scrollTop el) last-top)
                                              (< (.distance this el) 1.0))
                                next-top (js/Math.round (+ (if clamped? last-top (.-scrollTop el)) moved))]
                            (set! ours next-top)
                            (set! (.-scrollTop el) next-top)))
                        (> (- (.-scrollHeight el) moved) last-height)))]
        (set! last-height (.-scrollHeight el))
        (set! last-top (.-scrollTop el))
        (.pin! this el)
        (.set-state! this (cond-> {:at-bottom? (<= (.distance this el) threshold-val)}
                            unseen? (assoc :unseen? true))))))

  (on-scrolled! [this]
    (when-let [^js el scroller]
      (let [top (.-scrollTop el)
            at-bot? (<= (.distance this el) threshold-val)
            mine? (and (some? ours) (<= (js/Math.abs (- top ours)) 1.0))]
        (cond
          mine?
          (when at-bot? (set! ours nil))

          (and (< top (- last-top 1.0)) (not at-bot?))
          (.set-state! this {:following? false})

          at-bot?
          (.set-state! this {:following? true}))
        (set! last-top top)
        (.set-state! this {:at-bottom? at-bot?})
        (.pin! this el))))

  (get-state [_] state)

  (subscribe [_ listener]
    (.add listeners listener)
    (fn [] (.delete listeners listener)))

  (connect [this ^js el]
    (when active-disconnect
      (active-disconnect))
    (set! scroller el)
    (.. el -style (setProperty "overflow-anchor" "none"))
    (let [^js view (.-defaultView (.-ownerDocument el))
          ^js sizes (when (and view (.-ResizeObserver view))
                      (js/ResizeObserver. (fn [_] (.on-resized! this))))
          watch! (fn []
                   (when sizes
                     (.disconnect sizes)
                     (.observe sizes el)
                     (doseq [^js ch (js/Array.from (.-children el))]
                       (.observe sizes ch))))
          mut-ref (volatile! nil)
          observe-rows! (fn []
                          (when-let [^js mo @mut-ref]
                            (.disconnect mo)
                            (loop [^js p el]
                              (.observe mo p #js {:childList true})
                              (when (= 1 (.-length (.-children p)))
                                (recur (aget (.-children p) 0))))))
          ^js mo (when (and view (.-MutationObserver view))
                   (js/MutationObserver.
                     (fn [_]
                       (watch!)
                       (observe-rows!)
                       (.on-resized! this))))
          _ (vreset! mut-ref mo)
          on-scroll (fn [_] (.on-scrolled! this))
          on-intent (fn [^js ev]
                      (let [up? (case (.-type ev)
                                  "wheel" (neg? (.-deltaY ev))
                                  "keydown" (and (contains? #{"ArrowUp" "PageUp" "Home"} (.-key ev))
                                                 (not (.-defaultPrevented ev))
                                                 (not (editing-target? (.-target ev))))
                                  true)]
                        (when (and up? (> (.-scrollHeight el) (.-clientHeight el)))
                          (set! ours nil)
                          (when (not= "touchmove" (.-type ev))
                            (.set-state! this {:following? false})))))]
      (watch!)
      (observe-rows!)
      (.addEventListener el "scroll" on-scroll #js {:passive true})
      (.addEventListener el "wheel" on-intent #js {:passive true})
      (.addEventListener el "touchmove" on-intent #js {:passive true})
      (.addEventListener el "keydown" on-intent)
      (set! last-height (.-scrollHeight el))
      (when (:following? state)
        (.to-end! this el nil))
      (set! last-top (.-scrollTop el))
      (let [done? (volatile! false)
            cleanup-fn (fn cleanup-fn []
                         (when-not @done?
                           (vreset! done? true)
                           (when sizes (.disconnect sizes))
                           (when mo (.disconnect mo))
                           (.removeEventListener el "scroll" on-scroll)
                           (.removeEventListener el "wheel" on-intent)
                           (.removeEventListener el "touchmove" on-intent)
                           (.removeEventListener el "keydown" on-intent)
                           (when (identical? scroller el)
                             (set! scroller nil)
                             (set! pinned nil))
                           (when (identical? active-disconnect cleanup-fn)
                             (set! active-disconnect nil))))]
        (set! active-disconnect cleanup-fn)
        cleanup-fn)))

  (destroy! [_]
    (when active-disconnect
      (active-disconnect))
    (doseq [[_ unsub] watches]
      (unsub))
    (set! watches {})
    (.clear listeners))

  (scroll-to-bottom! [this {:keys [behavior]}]
    (.set-state! this {:following? true})
    (when scroller
      (.to-end! this scroller behavior)))

  (release! [this]
    (.set-state! this {:following? false})
    (when scroller
      (.pin! this scroller)))

  (prepend! [_]
    (when scroller
      (set! anchor (- last-height (.-clientHeight ^js scroller) (.-scrollTop ^js scroller))))))

(defn create-stick-to-bottom
  "Creates a `StickToBottom` controller for streaming logs/chats.
   Options:
     :initial?  - start following the bottom (default true)
     :threshold - pixels from bottom considered at-bottom (default 24)
     :on-change - optional (fn [{:keys [following? at-bottom? unseen?]}])"
  ([] (create-stick-to-bottom nil))
  ([opts] (StickToBottom. opts)))

(defn stick-state [^StickToBottom s] (.get-state s))
(defn stick-subscribe [^StickToBottom s listener] (.subscribe s listener))
(defn stick-connect [^StickToBottom s el] (.connect s el))
(defn stick-scroll-to-bottom!
  ([^StickToBottom s] (.scroll-to-bottom! s nil))
  ([^StickToBottom s opts] (.scroll-to-bottom! s opts)))
(defn stick-release! [^StickToBottom s] (.release! s))
(defn stick-prepend! [^StickToBottom s] (.prepend! s))
(defn stick-destroy! [^StickToBottom s] (.destroy! s))
