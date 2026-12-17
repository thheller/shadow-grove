(ns shadow.grove.ui.behavior.layers
  "Composable overlay infrastructure: layer stack, modal inert/scroll lock, live anchor
   positioning, presence transitions, and collapsible panel motion.

   Exports:
   - Layer stack: `(bind-layer! el {:keys [on-dismiss contains? modal? top-layer? close-on-blur?]})`,
     `push-layer!`, `find-layer`, `bind-persistent-layer!`, `raise-persistent-layers!`,
     `active-layers`, `dismissal?`.
   - Modal & scroll: `inert-outside!` [keep-els], `lock-scroll!` [].
   - Anchor positioning: `(position! anchor-fn el opts-fn)` (`:side :align :side-offset
     :align-offset :collision-padding :arrow-padding :arrow-el :arrow-fn :on-anchor-hidden`),
     `sync-arrow!`, `visible-viewport`, `virtual-anchor-rect`, `dom-element?`, `dom-anchor-hidden?`.
   - Presence & panels: `animate-in!`, `animate-out!`, `animate-out-together!`,
     `when-animations-finished!`, `supports-hidden-until-found?`, `hidden-attrs`,
     `bind-findable!`, `(bind-panel! el {:keys [open? exiting? subscribe-fn on-exited animate-initial?]})`.

   Usage (standalone slot `:bind` for positioned overlay):
     (store/define-primitive
       {:name :floating :state (fn [_] {:open? false})
        :slots {:content {:bind (fn [el {:keys [instance]}]
                                  (let [stop-p (layers/position! #((:element (:ctx instance)) :trigger) el {:side :bottom})
                                        stop-l (layers/bind-layer! el {:on-dismiss (fn [_ _] (close!))})]
                                    (fn [] (stop-p) (stop-l))))}}})"
  (:require
    [shadow.arborist.dom-scheduler :as ds]
    [shadow.grove.runtime :as rt]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.math :as math]
    [shadow.grove.ui.store :as store]))

;; ============================================================================
;; 1. Runtime-Scoped Overlay Layer Stack
;; ============================================================================

(defn- make-layer-realm []
  (atom {:stack []
         :persistent #{}
         :on-top #{}
         :idle-fns {}
         :next-order 0
         :last-escape-at js/-Infinity
         :listening-count 0
         :stop-listeners nil}))

(defonce ^:private default-layer-realm
  (make-layer-realm))

(defn- resolve-realm [target]
  (if-let [rt-ref (rt/find-rt-ref target)]
    (or (::realm @rt-ref)
        (let [r (make-layer-realm)]
          (swap! rt-ref (fn [rt] (if (::realm rt) rt (assoc rt ::realm r))))
          (::realm @rt-ref)))
    default-layer-realm))

(defn- active-layers-in [realm]
  (filterv (fn [layer]
             (let [f (:active? layer)]
               (boolean (and f (f)))))
    (:stack @realm)))

(defn active-layers
  "Returns active overlay layers for `target` (`env`, `rt-ref`, or runtime keyword),
   or for the standalone fallback realm when omitted."
  ([] (active-layers-in default-layer-realm))
  ([target] (active-layers-in (resolve-realm target))))

(defn- in-persistent-layer-in? [realm ^js el]
  (boolean
    (some (fn [^js p-el] (dom/composed-contains? p-el el))
      (:persistent @realm))))

(defn in-persistent-layer?
  ([^js el] (in-persistent-layer-in? default-layer-realm el))
  ([^js el target] (in-persistent-layer-in? (resolve-realm target) el)))

(defn- inside-layer-tree-in? [realm layer ^js el ^js event]
  (let [contains-fn (:contains? layer)]
    (or (boolean (and contains-fn (contains-fn el event)))
        (boolean
          (some (fn [other]
                  (and (identical? (:parent other) layer)
                       (inside-layer-tree-in? realm other el event)))
            (active-layers-in realm))))))

(defn inside-layer-tree?
  ([layer ^js el ^js event] (inside-layer-tree-in? default-layer-realm layer el event))
  ([layer ^js el ^js event target] (inside-layer-tree-in? (resolve-realm target) layer el event)))

(defn find-layer
  "Finds the topmost active layer containing `el` (scoped to `target`'s runtime realm when given)."
  ([^js el] (find-layer el nil))
  ([^js el target]
   (when el
     (let [realm (resolve-realm target)]
       (some (fn [layer]
               (let [contains-fn (:contains? layer)]
                 (when (and contains-fn (contains-fn el nil))
                   layer)))
         (rseq (active-layers-in realm)))))))

(defn pressed-scrollbar? [^js event ^js target]
  (boolean
    (and target
         (= 1 (.-nodeType target))
         (let [w (.-clientWidth target)
               h (.-clientHeight target)]
           (or (and (pos? w) (> (.-offsetWidth target) w)
                    (>= (.-clientX event) (+ (.-left (.getBoundingClientRect target)) w)))
               (and (pos? h) (> (.-offsetHeight target) h)
                    (>= (.-clientY event) (+ (.-top (.getBoundingClientRect target)) h))))))))

(defn- plan-outside-dismiss-in [realm ^js event ^js target]
  (if (in-persistent-layer-in? realm target)
    {:dismissed [] :consume? false}
    (loop [layers (rseq (:stack @realm))
           dismissed []
           consume? false]
      (if-let [layer (first layers)]
        (let [act-fn (:active? layer)
              is-active? (and act-fn (act-fn))]
          (if is-active?
            (if (inside-layer-tree-in? realm layer target event)
              {:dismissed dismissed :consume? consume?}
              (if (and (:shield? layer) consume?)
                ;; A press a popup above already consumed never reaches a modal shield beneath.
                {:dismissed dismissed :consume? consume?}
                (let [consume' (or consume? (boolean (:modal? layer)))
                      dismissed' (conj dismissed layer)]
                  (if (:shield? layer)
                    {:dismissed dismissed' :consume? consume'}
                    (recur (next layers) dismissed' consume')))))
            (recur (next layers) dismissed consume?)))
        {:dismissed dismissed :consume? consume?}))))

(defn- escape-target-in [realm]
  (some (fn [layer]
          (let [takes (:takes-escape? layer)]
            (when (or (nil? takes) (not= false (takes)))
              layer)))
    (rseq (active-layers-in realm))))

(defn escapes-layer-above?
  "True when Escape would go to an active layer opened after `order`."
  ([order] (escapes-layer-above? order nil))
  ([order target]
   (let [realm (resolve-realm target)
         top (escape-target-in realm)]
     (boolean (and top
                   (:on-escape top)
                   (> (or (:order top) 0) order))))))

(defn last-escape-at
  "Timestamp (performance.now ms) when a layer last handled Escape in `target`'s realm."
  ([] (last-escape-at nil))
  ([target] (or (:last-escape-at @(resolve-realm target)) js/-Infinity)))

(defn install-global-listeners! [realm]
  (if-not (and (exists? js/window) (exists? js/document))
    (fn [])
    (let [swallow-click (volatile! false)
        touch-down (volatile! nil)
        pending-click (volatile! nil)
        dismiss-all! (fn [layers ^js e]
                       (doseq [layer layers]
                         (when-let [f (:on-outside-press layer)]
                           (f e))))
        off-pd (dom/on js/window "pointerdown"
                 (fn [^js e]
                   (vreset! swallow-click false)
                   (let [path (when (fn? (.-composedPath e)) (.composedPath e))
                         target (or (when (and path (pos? (.-length path))) (aget path 0))
                                    (.-target e))]
                     (if (= "touch" (.-pointerType e))
                       (vreset! touch-down {:x (.-clientX e) :y (.-clientY e) :target target})
                       (do
                         (vreset! touch-down nil)
                         (vreset! pending-click nil)
                         (when-not (pressed-scrollbar? e target)
                           (let [{:keys [dismissed consume?]} (plan-outside-dismiss-in realm e target)
                                 top-d (first dismissed)]
                             (cond
                               (and top-d (= :click (:outside-press top-d)))
                               (when (zero? (.-button e))
                                 (vreset! pending-click {:layer top-d :target target})
                                 (when consume?
                                   (.preventDefault e)
                                   (vreset! swallow-click true)))

                               :else
                               (do
                                 (when consume?
                                   (.preventDefault e)
                                   (vreset! swallow-click true))
                                 (dismiss-all! dismissed e)))))))))
                 #js {:capture true})
        off-pu (dom/on js/window "pointerup"
                 (fn [^js e]
                   (when-let [{:keys [layer target]} @pending-click]
                     (vreset! pending-click nil)
                     (let [act-fn (:active? layer)
                           path (when (fn? (.-composedPath e)) (.composedPath e))
                           up-target (or (when (and path (pos? (.-length path))) (aget path 0))
                                         (.-target e))]
                       (when (and act-fn (act-fn)
                                  (not (inside-layer-tree-in? realm layer up-target e)))
                         (let [{:keys [dismissed]} (plan-outside-dismiss-in realm e target)]
                           (dismiss-all! dismissed e))))))
                 #js {:capture true})
        off-click (dom/on js/window "click"
                    (fn [^js e]
                      (cond
                        (and @swallow-click (pos? (.-detail e)))
                        (do
                          (vreset! swallow-click false)
                          (.preventDefault e)
                          (.stopPropagation e))

                        :else
                        (do
                          (vreset! swallow-click false)
                          (when-let [{:keys [x y target]} @touch-down]
                            (vreset! touch-down nil)
                            (when (<= (js/Math.hypot (- (.-clientX e) x) (- (.-clientY e) y)) 10)
                              (let [{:keys [dismissed consume?]} (plan-outside-dismiss-in realm e target)]
                                (dismiss-all! dismissed e)
                                (when consume?
                                  (.preventDefault e)
                                  (.stopPropagation e))))))))
                    #js {:capture true})
        off-key (dom/on js/document "keydown"
                  (fn [^js e]
                    (when (and (= "Escape" (.-key e))
                               (not (.-defaultPrevented e))
                               (not (dom/is-composing? e)))
                      (when-let [top (escape-target-in realm)]
                        (when-let [on-esc (:on-escape top)]
                          (swap! realm assoc :last-escape-at (if (exists? js/performance) (.now js/performance) 0))
                          (on-esc e)))))
                  nil)
        off-blur (dom/on js/window "blur"
                   (fn [^js e]
                     (doseq [layer (rseq (active-layers-in realm))]
                       (when-let [f (:on-blur layer)]
                         (f e))))
                   nil)]
    (fn []
      (when off-pd (off-pd))
      (when off-pu (off-pu))
      (when off-click (off-click))
      (when off-key (off-key))
      (when off-blur (off-blur))))))

(defn push-layer!
  "Pushes an overlay layer descriptor onto the runtime's layer stack and returns a pop cleanup fn."
  ([layer] (push-layer! layer nil))
  ([layer target]
   (let [realm (resolve-realm (or target (:target layer) (:env layer)))
         order (:next-order (swap! realm update :next-order inc))
         entry (assoc layer :order order)
         popped? (volatile! false)]
     (swap! realm
       (fn [r]
         (let [r1 (-> r
                      (update :stack conj entry)
                      (update :listening-count inc))]
           (if (nil? (:stop-listeners r1))
             (assoc r1 :stop-listeners (install-global-listeners! realm))
             r1))))
     (fn []
       (when-not @popped?
         (vreset! popped? true)
         (let [stop-fn (volatile! nil)]
           (swap! realm
             (fn [r]
               (let [cnt (max 0 (dec (:listening-count r)))
                     r1 (-> r
                            (update :stack (fn [s] (filterv #(not (identical? % entry)) s)))
                            (assoc :listening-count cnt))]
                 (if (zero? cnt)
                   (do (vreset! stop-fn (:stop-listeners r1))
                       (assoc r1 :stop-listeners nil))
                   r1))))
           (when-let [f @stop-fn] (f))))))))

(defn dismissal?
  "True when `reason` is a dismissal reason (`:escape-key`, `:outside-press`, etc.)."
  [reason]
  (store/dismissal? reason))

(defn bind-layer!
  "Registers `el` on the overlay stack so Escape, outside-press, and optional
   window blur call `(on-dismiss reason event)`.
   Options:
     :on-dismiss    - (fn [reason event]) where reason is :escape-key | :outside-press | :window-blur
     :contains?     - optional (fn [target-node] bool) for additional inside elements (e.g. trigger)
     :modal?        - when true, blocks outside presses from reaching the page (default false)
     :top-layer?    - when true, promotes `el` into browser Top Layer via `popover=\"manual\"` (default false)
     :close-on-blur? - when true, dismisses on window blur (default false)
     :target / :env - optional runtime target (`env`, `rt-ref`, or keyword) scoping the layer realm"
  [^js el {:keys [on-dismiss contains? modal? top-layer? close-on-blur? target env]}]
  (let [active? (volatile! true)
        top? (boolean (and top-layer? (dom/supports-top-layer?)))
        layer {:el el
               :component :layer
               :modal? (boolean modal?)
               :active? (fn [] @active?)
               :contains? (fn [^js t]
                            (boolean (or (dom/composed-contains? el t)
                                         (and (fn? contains?) (contains? t)))))
               :on-escape (fn [^js e]
                            (.preventDefault e)
                            (when on-dismiss (on-dismiss :escape-key e)))
               :on-outside-press (fn [^js e]
                                   (when on-dismiss (on-dismiss :outside-press e)))
               :on-blur (fn [^js e]
                          (when (and close-on-blur? on-dismiss)
                            (on-dismiss :window-blur e)))}]
    (when top?
      (.setAttribute el "popover" "manual")
      (try
        (when-not (.matches el ":popover-open")
          (.showPopover el))
        (catch :default _)))
    (let [pop! (push-layer! layer (or target env))]
      (fn []
        (vreset! active? false)
        (pop!)
        (when top?
          (try
            (when (.matches el ":popover-open")
              (.hidePopover el))
            (catch :default _)))))))

(defn- show-persistent-again! [^js el]
  (when (and el (.-isConnected el) (dom/supports-top-layer?))
    (let [focused (dom/active-element)]
      (try
        (when (.matches el ":popover-open")
          (.hidePopover el))
        (.showPopover el)
        (catch :default _))
      (when (and focused (not (identical? focused (dom/active-element))))
        (dom/restore-focus! focused)))))

(defn raise-persistent-layers!
  "Re-shows connected non-idle persistent top-layer elements (e.g. Toasts) so they render above new popovers.
   Persistent layers registered with `:keep-on-top? true` are always raised last so they stay topmost."
  ([] (raise-persistent-layers! nil))
  ([target]
   (let [{:keys [persistent on-top idle-fns]} @(resolve-realm target)
         active-p (filterv (fn [^js el]
                             (let [idle-fn (get idle-fns el)]
                               (not (and (fn? idle-fn) (idle-fn)))))
                    persistent)
         ordered (into (filterv #(not (contains? on-top %)) active-p)
                   (filter #(contains? on-top %))
                   active-p)]
     (doseq [^js el ordered]
       (show-persistent-again! el)))))

(defn bind-persistent-layer!
  "Promotes and registers a top-layer persistent overlay (like a Toast host) that stays interactive
   above modal dialogs and is exempt from outside-press dismissal and background inerting.
   Optional 3rd arg `opts`:
     :keep-on-top? - keep this layer above other persistent layers (e.g. toasts)
     :idle?        - (fn [] bool) when true, skip raising this layer when other popups open"
  ([^js el] (bind-persistent-layer! el nil nil))
  ([^js el target] (bind-persistent-layer! el target nil))
  ([^js el target {:keys [keep-on-top? idle?]}]
   (when el
     (let [realm (resolve-realm target)]
       (when (dom/supports-top-layer?)
         (.setAttribute el "popover" "manual")
         (when (.-isConnected el)
           (try
             (when-not (.matches el ":popover-open")
               (.showPopover el))
             (catch :default _))))
       (swap! realm
         (fn [r]
           (cond-> (update r :persistent conj el)
             keep-on-top? (update :on-top conj el)
             (fn? idle?) (assoc-in [:idle-fns el] idle?))))
       ;; If another persistent layer mounted below a keep-on-top layer, keep on-top layers above it
       (when-not keep-on-top?
         (let [{:keys [persistent on-top idle-fns]} @realm]
           (doseq [^js top-el on-top]
             (when (and (contains? persistent top-el)
                        (let [idle-fn (get idle-fns top-el)]
                          (not (and (fn? idle-fn) (idle-fn)))))
               (show-persistent-again! top-el)))))
       (fn []
         (swap! realm
           (fn [r]
             (-> r
                 (update :persistent disj el)
                 (update :on-top disj el)
                 (update :idle-fns dissoc el))))
         (when (and (dom/supports-top-layer?) (.-isConnected el))
           (try
             (when (.matches el ":popover-open")
               (.hidePopover el))
             (catch :default _))))))))

;; ============================================================================
;; 2. Ref-Counted Modal Inert & Scroll Lock
;; ============================================================================

(defonce inert-counts (js/WeakMap.))

(def live-region-selector
  (str "[aria-live]:not([aria-live='off']):not([data-slot='carousel-content']):not([data-slot='calendar-heading']),"
       "[role='status']:not([aria-live='off']),"
       "[role='alert']:not([aria-live='off']),"
       "[role='log']:not([aria-live='off']),"
       "output:not([aria-live='off'])"))

(defn live-region? [^js el]
  (let [al (.getAttribute el "aria-live")
        role (.getAttribute el "role")]
    (and (not= "off" al)
         (or (contains? #{"polite" "assertive"} al)
             (contains? #{"alert" "status" "log"} role)
             (= "output" (.-localName el))))))

(defn parent-of [^js node]
  (when node
    (let [^js p (.-parentNode node)]
      (if (and (exists? js/ShadowRoot) (instance? js/ShadowRoot p))
        (.-host p)
        p))))

(defn inert-outside!
  "Marks every HTMLElement sibling along the ancestor chain outside `keep-els` (and
   persistent layers / live regions) as `inert`, using ref-counting so nested modals
   release cleanly and pre-existing author-owned `inert` attributes are preserved."
  ([keep-els] (inert-outside! keep-els nil))
  ([keep-els target]
   (let [realm (resolve-realm target)
         raw-keep (vec (remove nil? keep-els))
         ^js doc (or (when-let [^js first-el (first raw-keep)]
                       (.-ownerDocument first-el))
                     js/document)
         ^js body (when doc (.-body doc))
         live-els (if doc
                    (let [^js nl (.querySelectorAll doc live-region-selector)
                          n (.-length nl)]
                      (loop [i 0 acc (transient [])]
                        (if (= i n)
                          (persistent! acc)
                          (recur (inc i) (conj! acc (aget nl i))))))
                    [])
         persistent-els (filterv (fn [^js el] (and el (.-isConnected el)))
                          (:persistent @realm))
        all-raw (into [] (distinct) (concat raw-keep live-els persistent-els))
        targets (filterv (fn [^js el]
                           (not (some (fn [^js other]
                                        (and (not (identical? other el))
                                             (dom/composed-contains? other el)))
                                  all-raw)))
                  all-raw)
        keep-set (js/Set.)
        seen (js/Set.)
        marked (volatile! [])
        released? (volatile! false)]
    (doseq [^js el targets]
      (loop [^js node el]
        (when node
          (.add keep-set node)
          (recur (parent-of node)))))
    (when body
      (doseq [^js el targets]
        (loop [^js node el]
          (when (and node (not (identical? node body)))
            (when-let [^js parent (.-parentNode node)]
              (when-let [^js children (.-children parent)]
                (let [n (.-length children)]
                  (loop [i 0]
                    (when (< i n)
                      (let [^js sibling (aget children i)]
                        (when (and (not (.has keep-set sibling))
                                   (not (.has seen sibling))
                                   (instance? js/HTMLElement sibling)
                                   (not (live-region? sibling)))
                          (.add seen sibling)
                          (let [cur (.get inert-counts sibling)]
                            (cond
                              (nil? cur)
                              (when-not (.-inert sibling)
                                (set! (.-inert sibling) true)
                                (.set inert-counts sibling 1)
                                (vswap! marked conj sibling))

                              (pos? cur)
                              (do
                                (.set inert-counts sibling (inc cur))
                                (vswap! marked conj sibling))))))
                      (recur (inc i)))))))
            (recur (parent-of node))))))
    (fn []
      (when-not @released?
        (vreset! released? true)
        (doseq [^js el @marked]
          (let [cur (.get inert-counts el)]
            (when (some? cur)
              (if (<= cur 1)
                (do (.delete inert-counts el)
                    (set! (.-inert el) false))
                (.set inert-counts el (dec cur)))))))))))

(defonce scroll-lock-state (atom {:count 0}))

(defn lock-scroll!
  "Ref-counted body scroll lock compensating for scrollbar width when needed.
   On iOS WebKit, locks `html` and fixes `body` at `-scrollY` so `window.scrollY` cannot scroll
   behind modal overlays when the virtual keyboard opens, restoring `scrollY` on release."
  ([] (lock-scroll! nil))
  ([{:keys [ios?]}]
   (let [body (.-body js/document)
         doc-el (.-documentElement js/document)
         use-ios? (if (some? ios?) (boolean ios?) (dom/is-ios?))]
     (if-not (and body doc-el)
       (fn [])
       (let [released? (volatile! false)]
         (swap! scroll-lock-state
           (fn [{:keys [count] :as st}]
             (if (zero? count)
               (let [bs (.-style body)
                     hs (.-style doc-el)
                     prev-ov (.-overflow bs)
                     prev-pr (.-paddingRight bs)]
                 (if use-ios?
                   (let [scroll-y (.-scrollY js/window)
                         prev {:count 1
                               :ios? true
                               :scroll-y scroll-y
                               :prev-overflow prev-ov
                               :prev-padding-right prev-pr
                               :prev-html-height (.-height hs)
                               :prev-html-overflow (.-overflow hs)
                               :prev-html-overscroll (.-overscrollBehavior hs)
                               :prev-body-position (.-position bs)
                               :prev-body-top (.-top bs)
                               :prev-body-left (.-left bs)
                               :prev-body-right (.-right bs)}]
                     (set! (.-height hs) "100%")
                     (set! (.-overflow hs) "hidden")
                     (set! (.-overscrollBehavior hs) "none")
                     (set! (.-overflow bs) "hidden")
                     (set! (.-position bs) "fixed")
                     (set! (.-top bs) (str (- scroll-y) "px"))
                     (set! (.-left bs) "0")
                     (set! (.-right bs) "0")
                     (js/window.scrollTo 0 0)
                     prev)
                   (let [gutter (.. (js/getComputedStyle doc-el) (getPropertyValue "scrollbar-gutter"))
                         sb-w (- (.-innerWidth js/window) (.-clientWidth doc-el))]
                     (set! (.-overflow bs) "hidden")
                     (when (and (pos? sb-w) (not (re-find #"stable" (or gutter ""))))
                       (set! (.-paddingRight bs) (str sb-w "px")))
                     {:count 1
                      :ios? false
                      :prev-overflow prev-ov
                      :prev-padding-right prev-pr})))
               (update st :count inc))))
         (fn []
           (when-not @released?
             (vreset! released? true)
             (let [restore-y (volatile! nil)]
               (swap! scroll-lock-state
                 (fn [{:keys [count ios? scroll-y prev-overflow prev-padding-right
                              prev-html-height prev-html-overflow prev-html-overscroll
                              prev-body-position prev-body-top prev-body-left prev-body-right] :as st}]
                   (let [next-c (max 0 (dec count))]
                     (when (zero? next-c)
                       (let [bs (.-style body)
                             hs (.-style doc-el)]
                         (set! (.-overflow bs) (or prev-overflow ""))
                         (set! (.-paddingRight bs) (or prev-padding-right ""))
                         (when ios?
                           (set! (.-height hs) (or prev-html-height ""))
                           (set! (.-overflow hs) (or prev-html-overflow ""))
                           (set! (.-overscrollBehavior hs) (or prev-html-overscroll ""))
                           (set! (.-position bs) (or prev-body-position ""))
                           (set! (.-top bs) (or prev-body-top ""))
                           (set! (.-left bs) (or prev-body-left ""))
                           (set! (.-right bs) (or prev-body-right ""))
                           (vreset! restore-y scroll-y))))
                     (assoc st :count next-c))))
               (when-some [y @restore-y]
                 (js/window.scrollTo 0 y))))))))))

;; ============================================================================
;; 3. Live Anchor Positioning
;; ============================================================================

(defn visible-viewport []
  (let [^js vv (.-visualViewport js/window)
        ^js doc-el (.-documentElement js/document)]
    {:x (if vv (.-offsetLeft vv) 0)
     :y (if vv (.-offsetTop vv) 0)
     :width (if vv (.-width vv) (.-clientWidth doc-el))
     :height (if vv (.-height vv) (.-clientHeight doc-el))}))

(defn virtual-anchor-rect
  "Extracts a rect map `{:x :y :width :height}` from a virtual anchor (CLJS map or JS rect/point object).
   Returns nil for DOM Elements and nil."
  [anchor]
  (cond
    (nil? anchor) nil

    (map? anchor)
    {:x (double (or (:x anchor) (:left anchor) 0))
     :y (double (or (:y anchor) (:top anchor) 0))
     :width (double (or (:width anchor) 0))
     :height (double (or (:height anchor) 0))}

    (and (exists? js/Element) (instance? js/Element anchor))
    nil

    (some? (.-nodeType ^js anchor))
    nil

    (fn? (.-getBoundingClientRect ^js anchor))
    (let [^js r (.getBoundingClientRect ^js anchor)]
      {:x (double (.-left r))
       :y (double (.-top r))
       :width (double (.-width r))
       :height (double (.-height r))})

    (and (number? (.-x ^js anchor)) (number? (.-y ^js anchor)))
    {:x (double (.-x ^js anchor))
     :y (double (.-y ^js anchor))
     :width (double (or (.-width ^js anchor) 0))
     :height (double (or (.-height ^js anchor) 0))}

    :else nil))

(defn dom-element?
  "Returns true when `x` is a DOM Element (and not a virtual anchor map/object)."
  [x]
  (boolean
    (and (some? x)
         (not (map? x))
         (if (exists? js/Element)
           (instance? js/Element x)
           (= 1 (.-nodeType ^js x))))))

(defn dom-anchor-hidden?
  "Returns true when a DOM Element anchor is detached or visually hidden (display:none, visibility:hidden, [hidden])."
  [^js anchor]
  (not (dom/el-rendered? anchor)))

(defn sync-arrow!
  "Mirrors computed placement `data-side`, `data-align`, and `--arrow-offset` onto an arrow element."
  [^js arrow-el side align arrow-offset]
  (when (and arrow-el (.-isConnected arrow-el))
    (.setAttribute arrow-el "data-side" (name side))
    (.setAttribute arrow-el "data-align" (name align))
    (.. arrow-el -style (setProperty "--arrow-offset" (str (js/Math.round arrow-offset) "px")))))

(defn position!
  "Keeps floating element `el` positioned relative to `anchor-fn` with flip/clamp collision
   detection. Supports both DOM Element anchors and virtual rect maps `{:x :y :width :height}`.
   Writes fixed left/top, data-side, data-align, and CSS variables
   (--available-width, --available-height, --anchor-width, --anchor-height, --transform-origin, --arrow-offset).
   If `:arrow-el` or `:arrow-fn` is supplied in opts, mirrors `data-side`, `data-align`, and `--arrow-offset` onto it.
   If a DOM anchor becomes hidden or detached, invokes optional `:on-anchor-hidden` instead of positioning at (0, 0).
   Returns a stop cleanup fn."
  [anchor-fn ^js el opts-fn]
  (let [stopped? (volatile! false)
        raf-id (volatile! 0)
        saw-dom-anchor? (volatile! false)
        hidden-notified? (volatile! false)
        observed-anchor (volatile! nil)
        ro-box (volatile! nil)
        read-opts (fn [] (if (fn? opts-fn) (opts-fn) (or opts-fn {})))
        observe-anchor! (fn [anchor]
                          (when-let [^js ro @ro-box]
                            (let [prev @observed-anchor]
                              (when-not (identical? prev anchor)
                                (when prev
                                  (try (.unobserve ro prev) (catch :default _)))
                                (if (dom-element? anchor)
                                  (do
                                    (.observe ro anchor)
                                    (vreset! observed-anchor anchor))
                                  (vreset! observed-anchor nil))))))
        notify-hidden! (fn [opts]
                         (when-not @hidden-notified?
                           (vreset! hidden-notified? true)
                           (let [cb (:on-anchor-hidden opts)]
                             (when (fn? cb)
                               (cb)))))
        compute-plan (fn [anchor-rect opts]
                       (vreset! hidden-notified? false)
                       (let [size {:width (.-offsetWidth el)
                                   :height (.-offsetHeight el)}
                             vp (visible-viewport)
                             placement-opts (assoc opts :rtl? (dom/is-rtl? el))
                             {:keys [x y side align available transform-origin arrow-offset]}
                             (math/compute-placement anchor-rect size vp placement-opts)
                             [ox oy] transform-origin
                             dpr (or (.-devicePixelRatio js/window) 1)
                             snap (fn [n] (/ (js/Math.round (* n dpr)) dpr))
                             arrow-fn (:arrow-fn opts)
                             arrow-el (or (when (fn? arrow-fn) (arrow-fn))
                                          (:arrow-el opts))]
                         {:x (snap x)
                          :y (snap y)
                          :side side
                          :align align
                          :available available
                          :anchor-rect anchor-rect
                          :ox ox
                          :oy oy
                          :arrow-offset arrow-offset
                          :arrow-el arrow-el}))
        apply-plan! (fn [{:keys [x y side align available anchor-rect ox oy arrow-offset arrow-el]}]
                      (when (and (not @stopped?) el (.-isConnected el))
                        (set! (.. el -style -position) "fixed")
                        (set! (.. el -style -margin) "0")
                        (set! (.. el -style -left) (str x "px"))
                        (set! (.. el -style -top) (str y "px"))
                        (.setAttribute el "data-side" (name side))
                        (.setAttribute el "data-align" (name align))
                        (.. el -style (setProperty "--available-width" (str (js/Math.floor (:width available)) "px")))
                        (.. el -style (setProperty "--available-height" (str (js/Math.floor (:height available)) "px")))
                        (.. el -style (setProperty "--anchor-width" (str (.toFixed (:width anchor-rect) 2) "px")))
                        (.. el -style (setProperty "--anchor-height" (str (.toFixed (:height anchor-rect) 2) "px")))
                        (.. el -style (setProperty "--transform-origin" (str (js/Math.round ox) "px " (js/Math.round oy) "px")))
                        (.. el -style (setProperty "--arrow-offset" (str (js/Math.round arrow-offset) "px")))
                        (when arrow-el
                          (sync-arrow! arrow-el side align arrow-offset))))
        read-plan! (fn []
                     (when (and (not @stopped?) el (.-isConnected el))
                       (let [opts (read-opts)
                             anchor (anchor-fn)]
                         (cond
                           (nil? anchor)
                           (do
                             (observe-anchor! nil)
                             (when @saw-dom-anchor?
                               (notify-hidden! opts))
                             nil)

                           (dom-element? anchor)
                           (do
                             (vreset! saw-dom-anchor? true)
                             (observe-anchor! anchor)
                             (if (dom-anchor-hidden? anchor)
                               (do (notify-hidden! opts) nil)
                               (let [^js ar (.getBoundingClientRect ^js anchor)]
                                 (compute-plan {:x (.-left ar)
                                                :y (.-top ar)
                                                :width (.-width ar)
                                                :height (.-height ar)}
                                   opts))))

                           :else
                           (do
                             (observe-anchor! nil)
                             (when-let [vrect (virtual-anchor-rect anchor)]
                               (compute-plan vrect opts)))))))
        update-now! (fn []
                      (when-let [plan (read-plan!)]
                        (apply-plan! plan)))
        pending-ds? (volatile! false)
        run-batched! (fn []
                       (when (and (not @stopped?) (not @pending-ds?))
                         (vreset! pending-ds? true)
                         (ds/read!
                           (vreset! pending-ds? false)
                           (when-let [plan (read-plan!)]
                             (ds/write!
                               (apply-plan! plan))))))
        schedule! (fn []
                    (when (and (not @stopped?) (zero? @raf-id) (not @pending-ds?))
                      (if (.-hidden js/document)
                        (run-batched!)
                        (vreset! raf-id
                          (js/requestAnimationFrame
                            (fn []
                              (vreset! raf-id 0)
                              (run-batched!)))))))
        ^js ro (when (exists? js/ResizeObserver)
                 (js/ResizeObserver. (fn [_] (schedule!))))
        off-scroll (dom/on js/window "scroll" (fn [_] (schedule!)) #js {:capture true :passive true})
        off-resize (dom/on js/window "resize" (fn [_] (schedule!)) #js {:passive true})
        off-vv (when-let [^js vv (.-visualViewport js/window)]
                 (dom/on vv "resize" (fn [_] (schedule!)) #js {:passive true}))]
    (when ro
      (vreset! ro-box ro)
      (.observe ro el))
    (update-now!)
    (schedule!)
    (fn []
      (vreset! stopped? true)
      (when-not (zero? @raf-id)
        (js/cancelAnimationFrame @raf-id))
      (when ro (.disconnect ro))
      (vreset! observed-anchor nil)
      (when off-scroll (off-scroll))
      (when off-resize (off-resize))
      (when off-vv (off-vv)))))

;; ============================================================================
;; 4. Presence Transitions & Collapsible Panel Motion
;; ============================================================================

(defn- animation-on-clock? [^js anim]
  (let [tl (.-timeline anim)]
    (or (nil? tl) (not (js-in "source" tl)))))

(defn- animation-starts-now? [^js anim]
  (and (animation-on-clock? anim)
       (not= "paused" (.-playState anim))
       (or (true? (.-pending anim))
           (not (number? (.-startTime anim)))
           (let [tl (.-timeline anim)
                 ct (when tl (.-currentTime tl))]
             (>= (.-startTime anim) (if (number? ct) ct js/Infinity))))))

(defn when-animations-finished!
  ([^js el done-fn] (when-animations-finished! el done-fn animation-on-clock?))
  ([^js el done-fn holds-pred]
   (let [finished? (volatile! false)
         timer (volatile! nil)
         finish! (fn []
                   (when-not @finished?
                     (vreset! finished? true)
                     (when-let [t @timer] (js/clearTimeout t))
                     (done-fn)))
         raw-anims (if (and el (fn? (.-getAnimations el)))
                     (array-seq (.getAnimations el #js {:subtree true}))
                     [])
         anims (if holds-pred (filterv holds-pred raw-anims) (vec raw-anims))]
     (if (empty? anims)
       (do (finish!) (fn []))
       (do
         (vreset! timer (js/setTimeout finish! 600))
         (-> (js/Promise.allSettled (clj->js (mapv #(.-finished ^js %) anims)))
             (.then (fn [_] (finish!))))
         (fn []
           (vreset! finished? true)
           (when-let [t @timer] (js/clearTimeout t))))))))

(defn animate-in!
  "Sets `data-starting-style` for one animation frame so CSS transitions animate cleanly from entry styles."
  [^js el]
  (if-not el
    (fn [])
    (let [timer (volatile! nil)
          _ (.setAttribute el "data-starting-style" "")
          raf (js/requestAnimationFrame
                (fn []
                  (vreset! timer
                    (js/setTimeout
                      (fn []
                        (.removeAttribute el "data-starting-style"))
                      0))))]
      (fn []
        (js/cancelAnimationFrame raf)
        (when-let [t @timer] (js/clearTimeout t))
        (.removeAttribute el "data-starting-style")))))

(defn animate-out!
  "Sets `data-ending-style` and `inert`, waits for CSS transitions/animations to finish, then calls `on-done`."
  [^js el on-done]
  (if-not el
    (do (on-done) (fn []))
    (let [was-inert? (.-inert el)
          _ (.removeAttribute el "data-starting-style")
          _ (.setAttribute el "data-ending-style" "")
          _ (when-not was-inert? (set! (.-inert el) true))
          cleanup-attrs! (fn []
                           (.removeAttribute el "data-ending-style")
                           (when-not was-inert?
                             (set! (.-inert el) false)))
          stop-wait (when-animations-finished! el
                      (fn []
                        (on-done)
                        (js/requestAnimationFrame cleanup-attrs!))
                      animation-starts-now?)]
      (fn []
        (stop-wait)
        (cleanup-attrs!)))))

(defn animate-out-together!
  "Runs `animate-out!` across multiple elements (e.g. content + backdrop), calling `on-done` once all finish."
  [els on-done]
  (let [valid (filterv some? els)]
    (if (empty? valid)
      (do (on-done) (fn []))
      (let [remaining (volatile! (count valid))
            stops (mapv (fn [el]
                          (animate-out! el
                            (fn []
                              (when (zero? (vswap! remaining dec))
                                (on-done)))))
                    valid)]
        (fn []
          (doseq [s stops] (s)))))))

(defn supports-hidden-until-found?
  "True when the browser supports `hidden=\"until-found\"` and the `beforematch` event."
  []
  (boolean (and (exists? js/document)
                (.-body js/document)
                (js-in "onbeforematch" (.-body js/document)))))

(defn hidden-attrs
  "Returns `{:hidden ...}` visibility attribute map for a collapsible panel.
   When `shown?` is true, `{:hidden nil}`; otherwise `\"until-found\"` when `findable?` or `\"\"`."
  [shown? findable?]
  {:hidden (cond
             shown? nil
             findable? "until-found"
             :else "")})

(defn bind-findable!
  "Keeps `hidden=\"until-found\"` synced on `el` and listens for `beforematch` to reveal it.
   `panel`: {:shown? (fn [] bool) :findable? (fn [] bool) :reveal! (fn [ev])}.
   Returns a cleanup function with a `.check` method (or call `check-findable!`)."
  [^js el {:keys [shown? findable? reveal!]}]
  (let [keep! (fn []
                (let [cur (.getAttribute el "hidden")]
                  (if (shown?)
                    (when (= cur "until-found")
                      (.removeAttribute el "hidden"))
                    (if (findable?)
                      (when (not= cur "until-found")
                        (.setAttribute el "hidden" "until-found"))
                      (when (= cur "until-found")
                        (.setAttribute el "hidden" ""))))))
        ^js obs (when (exists? js/MutationObserver)
                  (let [o (js/MutationObserver. (fn [_] (keep!)))]
                    (.observe o el #js {:attributes true :attributeFilter #js ["hidden"]})
                    o))
        off-match (dom/on el "beforematch" (fn [^js e] (when reveal! (reveal! e))) nil)
        cleanup (fn []
                  (when obs (.disconnect obs))
                  (when off-match (off-match)))]
    (keep!)
    (set! (.-check cleanup) keep!)
    cleanup))

(defn bind-panel!
  "Measures and animates a collapsible panel using `--panel-height` and `--panel-width`
   CSS custom properties plus `data-starting-style` / `data-ending-style`.
   Pass `:animate-initial? false` (or 0-arg predicate fn) to skip entry animation on initial mount."
  [^js el {:keys [open? exiting? subscribe-fn on-exited animate-initial?]}]
  (let [stop-anim (volatile! nil)
        last-open (volatile! (boolean (open?)))
        should-animate-initial? (cond
                                  (nil? animate-initial?) true
                                  (fn? animate-initial?) (boolean (animate-initial?))
                                  :else (boolean animate-initial?))
        measure! (fn []
                   (let [prev-h (.. el -style -height)
                         prev-w (.. el -style -width)]
                     (set! (.. el -style -height) "auto")
                     (set! (.. el -style -width) "auto")
                     (let [h (.-scrollHeight el)
                           w (.-scrollWidth el)]
                       (set! (.. el -style -height) prev-h)
                       (set! (.. el -style -width) prev-w)
                       (.. el -style (setProperty "--panel-height" (str h "px")))
                       (.. el -style (setProperty "--panel-width" (str w "px"))))))
        sync! (fn []
                (let [cur-open (boolean (open?))]
                  (when (not= cur-open @last-open)
                    (vreset! last-open cur-open)
                    (when-let [s @stop-anim] (s) (vreset! stop-anim nil))
                    (measure!)
                    (if cur-open
                      (vreset! stop-anim (animate-in! el))
                      (when (exiting?)
                        (vreset! stop-anim
                          (animate-out! el
                            (fn []
                              (vreset! stop-anim nil)
                              (when on-exited (on-exited))))))))))]
    (when @last-open
      (measure!)
      (when should-animate-initial?
        (vreset! stop-anim (animate-in! el))))
    (let [unsub (subscribe-fn sync!)]
      (fn []
        (when unsub (unsub))
        (when-let [s @stop-anim] (s))))))
