(ns shadow.grove.ui.behavior.roving
  "Roving-tabindex focus management and sliding active indicator tracking for composite widgets
   (Tabs, Segmented Control, Radio Group, Toolbar).

   Public API:
     (create-roving-focus ctx opts) -> RovingFocus (implements `p/IRoving`)
       opts: :slot, :key (:stop), :orientation (constantly :horizontal), :loop? (constantly true),
             :remember? (false), :disabled?, :focusable?, :preferred?, :move
     Protocol methods (`shadow.grove.ui.protocols`):
       (p/-roving-items r) (p/-roving-check! r) (p/-roving-tab-index r state part)
       (p/-roving-focus! r item-key) (p/-roving-keydown r event el) (p/-roving-bind r el part)
     (bind-indicator! el {:keys [list-el active-el subscribe-fn prefix]}) ; prefix \"--indicator-\"
     (direction-between from-rect to-rect orientation) (measure-relative-box item-el list-el)

   Usage in `store/define-primitive`:
     :live #{:stop}
     :api (fn [ctx] (roving/create-roving-focus ctx {:slot :item :key :stop}))
     :slots
     {:item {:live (fn [st {:keys [api] :as part}] {:tabindex (p/-roving-tab-index api st part)})
             :on {:keydown (fn [ev {:keys [api el]}] (p/-roving-keydown api ev el))}
             :bind (fn [el {:keys [api] :as part}] (p/-roving-bind api el part))}}"
  (:require
    [shadow.arborist.dom-scheduler :as ds]
    [shadow.cljs.modern :as modern]
    [shadow.grove.ui.behavior.focus :as focus]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.math :as math]
    [shadow.grove.ui.protocols :as p]
    [shadow.grove.ui.store :as store]))

;; ============================================================================
;; 1. Roving Focus Behavior
;; ============================================================================

(modern/defclass RovingFocus
  (field ctx)
  (field store)
  (field slot)
  (field stop-key)
  (field orientation-fn)
  (field loop-fn)
  (field ^boolean remember? false)
  (field disabled-fn)
  (field focusable-fn)
  (field preferred-fn)
  (field move-fn)
  (field reveal-fn)
  (field registered {})
  (field remembered nil)
  (field holder nil)
  (field pending nil)
  (field unwatch-move nil)
  (field cancel-move nil)
  (field ^boolean moving? false)

  (constructor [this init-ctx opts]
    (let [{:keys [key orientation loop? disabled? focusable? preferred? move reveal]
           :or {key :stop
                orientation (constantly :horizontal)
                loop? (constantly true)
                disabled? (fn [part] (boolean (get-in part [:props :disabled?])))
                preferred? (constantly false)}} opts
          st (:store init-ctx)
          on-destroy (:on-destroy init-ctx)]
      (set! ctx init-ctx)
      (set! store st)
      (set! slot (:slot opts))
      (set! stop-key key)
      (set! orientation-fn orientation)
      (set! loop-fn loop?)
      (set! remember? (boolean (:remember? opts false)))
      (set! disabled-fn disabled?)
      (set! focusable-fn focusable?)
      (set! preferred-fn preferred?)
      (set! move-fn move)
      (set! reveal-fn reveal)
      (set! registered {})
      (set! pending nil)
      (set! unwatch-move nil)
      (set! cancel-move nil)
      (let [unsub (store/store-subscribe st
                    (fn [{:keys [changed]}]
                      (when (and (not moving?) (not (contains? changed stop-key)))
                        (p/-roving-check! this)))
                    {})]
        (on-destroy
          (fn []
            (.clear-move-wait! this)
            (set! pending nil)
            (unsub))))))

  Object
  (clear-move-wait! [_]
    (when unwatch-move
      (let [u unwatch-move]
        (set! unwatch-move nil)
        (set! cancel-move nil)
        (u))))

  (focus-on! [_ ^js el]
    (when el
      (dom/move-focus! el {:prevent-scroll? false})
      (identical? (dom/active-element) el)))

  (focus-pending! [this]
    (when-let [{:keys [key ^js from]} pending]
      (when-let [item (some #(when (and (= (:key %) key) (.entry-focusable? this %)) %)
                        (p/-roving-items this))]
        (let [^js active (dom/active-element)
              ^js doc (when (:el item) (.-ownerDocument (:el item)))
              still-waiting? (or (nil? active)
                                 (identical? active from)
                                 (and doc (identical? active (.-body doc)))
                                 (identical? active (:el item)))]
          (.clear-move-wait! this)
          (set! pending nil)
          (when still-waiting?
            (.set-stop! this key)
            (dom/move-focus! (:el item) {:prevent-scroll? false}))))))

  (move-to! [this item-key ^js from]
    (let [mv {:key item-key :from from :late? false}
          before remembered]
      (.clear-move-wait! this)
      (set! pending mv)
      (when remember?
        (set! remembered item-key))
      (.set-stop! this item-key)
      (when (fn? reveal-fn)
        (reveal-fn item-key))
      (js/setTimeout
        (fn []
          (.focus-pending! this)
          (when (identical? pending mv)
            (set! pending (assoc mv :late? true))
            (when (= remembered item-key)
              (set! remembered before))
            (p/-roving-check! this)))
        0)
      (let [give-up! (fn [target _]
                       (.clear-move-wait! this)
                       (when (and pending (= (:key pending) item-key))
                         (set! pending nil)
                         (let [in-group? (some #(identical? (:el %) target) (p/-roving-items this))]
                           (when (and (not in-group?) (= remembered item-key))
                             (set! remembered before)))
                         (p/-roving-check! this)))]
        (set! unwatch-move (focus/watch-move-wait! from give-up!))
        (set! cancel-move #(give-up! nil nil)))))

  (set-stop! [_ k]
    (set! moving? true)
    (try
      (store/store-set! store {stop-key k})
      (finally
        (set! moving? false))))

  (entry-focusable? [_ entry]
    (let [^js el (:el entry)]
      (and el
           (dom/el-visible? el)
           (if (fn? focusable-fn)
             (boolean (focusable-fn entry))
             (not (disabled-fn entry))))))

  (compute-stop [this]
    (let [items (p/-roving-items this)]
      (when (seq items)
        (let [cands (mapv (fn [entry]
                            {:key (:key entry)
                             :disabled? (boolean (disabled-fn entry))
                             :focusable? (.entry-focusable? this entry)
                             :preferred? (boolean (preferred-fn entry))})
                      items)
              held (if remember?
                     remembered
                     (some #(when (identical? (:el %) holder) (:key %)) items))]
          (or (when (and (fn? focusable-fn) (some? held))
                (some #(when (and (= held (:key %)) (:focusable? %)) held) cands))
              (math/roving-stop cands held))))))

  p/IRoving
  (-roving-items [_]
    (if (seq registered)
      (dom/in-document-order
        (into []
          (keep (fn [[_ entry]]
                  (let [^js el (:el entry)]
                    (when (and el (.-isConnected el))
                      entry))))
          registered))
      (dom/elements-in-order ctx slot)))

  (-roving-check! [this]
    ;; If waiting for an unrendered item from the current tick (not yet late), preserve its stop
    (when-not (and pending
                   (not (:late? pending))
                   (not (some #(and (= (:key %) (:key pending)) (.entry-focusable? this %))
                          (p/-roving-items this))))
      (let [next-stop (.compute-stop this)]
        (when (some? next-stop)
          (.set-stop! this next-stop)))))

  (-roving-tab-index [this state part]
    (let [cur-stop (get state stop-key)]
      (if (some? cur-stop)
        (if (= cur-stop (:key part)) "0" "-1")
        (let [items (p/-roving-items this)
              cands (if (seq items)
                      (mapv (fn [e]
                              {:key (:key e)
                               :disabled? (boolean (disabled-fn e))
                               :focusable? (if (fn? focusable-fn) (boolean (focusable-fn e)) true)
                               :preferred? (boolean (preferred-fn e))})
                        items)
                      [{:key (:key part)
                        :disabled? (boolean (disabled-fn part))
                        :focusable? (if (fn? focusable-fn) (boolean (focusable-fn part)) true)
                        :preferred? (boolean (preferred-fn part))}])
              chosen (math/roving-stop cands remembered)]
          (if (= chosen (:key part)) "0" "-1")))))

  (-roving-focus! [this item-key]
    (when cancel-move (cancel-move))
    (let [items (p/-roving-items this)]
      (if (nil? item-key)
        (let [stop-k (or (get (store/store-get store) stop-key) (.compute-stop this))
              target (or (some #(when (= (:key %) stop-k) (:el %)) items)
                         (:el (first (filter #(.entry-focusable? this %) items))))]
          (dom/move-focus! target {:prevent-scroll? false}))
        (let [entry (some #(when (= (:key %) item-key) %) items)]
          (if (and entry (.entry-focusable? this entry) (.focus-on! this (:el entry)))
            (.set-stop! this item-key)
            (.move-to! this item-key (dom/active-element)))))))

  (-roving-keydown [this ^js event ^js el]
    (when-not (or (.-defaultPrevented event)
                  (.-altKey event))
      (if (fn? move-fn)
        (let [all (filterv #(.entry-focusable? this %) (p/-roving-items this))
              from (some #(when (identical? (:el %) el) %) all)]
          (when from
            (let [to-key (move-fn event {:from from :items all :rtl? (dom/is-rtl? el)})]
              (when (some? to-key)
                (.preventDefault event)
                (when cancel-move (cancel-move))
                (let [to (some #(when (= (:key %) to-key) %) all)]
                  (if (and to (or (identical? (:el to) (:el from)) (.focus-on! this (:el to))))
                    (do
                      (when remember?
                        (set! remembered to-key))
                      (.set-stop! this to-key))
                    (.move-to! this to-key el))
                  {:key to-key
                   :from (:key from)
                   :el (:el to)
                   :shift? (boolean (.-shiftKey event))})))))
        (when-not (or (.-ctrlKey event) (.-metaKey event))
          (let [orient (orientation-fn)
                step (math/step-for (.-key event) orient (dom/is-rtl? el))]
            (when (some? step)
              (let [all (filterv #(.entry-focusable? this %)
                          (p/-roving-items this))
                    idx (loop [i 0]
                          (cond
                            (= i (count all)) -1
                            (identical? (:el (nth all i)) el) i
                            :else (recur (inc i))))]
                (when (>= idx 0)
                  (let [from (nth all idx)
                        next-idx (math/move-index idx step (count all) (boolean (loop-fn)))
                        to (when (some? next-idx) (nth all next-idx))]
                    (when to
                      (.preventDefault event)
                      (when cancel-move (cancel-move))
                      (when remember?
                        (set! remembered (:key to)))
                      (.set-stop! this (:key to))
                      (when-not (identical? (:el to) (:el from))
                        (when-not (.focus-on! this (:el to))
                          (.move-to! this (:key to) el)))
                      {:key (:key to)
                       :from (:key from)
                       :el (:el to)
                       :shift? (boolean (.-shiftKey event))}))))))))))

  (-roving-bind [this ^js el part]
    (let [k (:key part)
          explicit? (nil? slot)
          entry {:key k :el el :props (:props part)}
          _ (when explicit?
              (set! registered (assoc registered k entry)))
          off-focus (dom/on el "focus"
                      (fn [_]
                        (set! holder el)
                        (when remember?
                          (set! remembered k))
                        (.set-stop! this k))
                      nil)
          off-blur (dom/on el "blur"
                     (fn [_]
                       (when (identical? holder el)
                         (set! holder nil)
                         (when-not remember?
                           (p/-roving-check! this))))
                     nil)]
      (when (and pending (= (:key pending) k))
        (js/queueMicrotask #(.focus-pending! this)))
      (js/queueMicrotask #(p/-roving-check! this))
      (fn []
        (when off-focus (off-focus))
        (when off-blur (off-blur))
        (when (and explicit? (identical? (:el (get registered k)) el))
          (set! registered (dissoc registered k)))
        (let [had-focus? (or (identical? (dom/active-element) el)
                             (identical? holder el))]
          (when (identical? holder el)
            (set! holder nil))
          (js/queueMicrotask
            (fn []
              (p/-roving-check! this)
              (when had-focus?
                (let [next-k (get (store/store-get store) stop-key)
                      next-el (some #(when (= (:key %) next-k) (:el %)) (p/-roving-items this))]
                  (when next-el
                    (dom/move-focus! next-el {:prevent-scroll? true})))))))))))

(defn create-roving-focus
  "Creates a `RovingFocus` controller implementing `p/IRoving` on `ctx`.
   Options:
     :slot         - slot keyword of items (e.g. :item, :tab)
     :key          - state key storing the active tab-stop key (default :stop)
     :orientation  - fn returning :horizontal | :vertical | :both
     :loop?        - fn returning boolean (default true)
     :remember?    - whether to remember last focused item on blur (default false)
     :disabled?    - (fn [part-entry] bool)
     :preferred?   - (fn [part-entry] bool) e.g. currently selected item"
  [ctx opts]
  (RovingFocus. ctx (or opts {})))

;; ============================================================================
;; 2. Sliding Active Indicator Behavior
;; ============================================================================

(defn direction-between
  "Computes activation direction (:left, :right, :up, :down, :none) between two DOMRects."
  [^js from-rect ^js to-rect orientation]
  (if (or (nil? from-rect) (nil? to-rect))
    :none
    (if (= orientation :vertical)
      (cond
        (> (.-top to-rect) (.-top from-rect)) :down
        (< (.-top to-rect) (.-top from-rect)) :up
        :else :none)
      (cond
        (> (.-left to-rect) (.-left from-rect)) :right
        (< (.-left to-rect) (.-left from-rect)) :left
        :else :none))))

(defn measure-relative-box
  "Measures `item-el` relative to `list-el` (accounting for scroll offset and border).
   Returns `:hidden` when `list-el` is hidden (0x0 box), `nil` when `item-el`/`list-el` is missing,
   or `{:left :top :width :height}`."
  [^js item-el ^js list-el]
  (when (and list-el (.-isConnected list-el))
    (let [^js lr (.getBoundingClientRect list-el)]
      (if (and (zero? (.-width lr)) (zero? (.-height lr)))
        :hidden
        (when (and item-el (.-isConnected item-el))
          (let [^js ir (.getBoundingClientRect item-el)
                left (+ (- (.-left ir) (.-left lr)) (.-scrollLeft list-el) (- (.-clientLeft list-el)))
                top (+ (- (.-top ir) (.-top lr)) (.-scrollTop list-el) (- (.-clientTop list-el)))]
            {:left left
             :top top
             :width (.-width ir)
             :height (.-height ir)}))))))

(defn bind-indicator!
  "Tracks an active element inside a list container and writes CSS custom properties
   (--indicator-left, --indicator-top, --indicator-width, --indicator-height) plus data-visible.
   Batches layout reads ahead of style writes via `shadow.arborist.dom-scheduler`."
  [^js el {:keys [list-el active-el subscribe-fn prefix]
           :or {prefix "--indicator-"}}]
  (let [active? (volatile! true)
        pending? (volatile! false)
        observed-list (volatile! nil)
        observed-active (volatile! nil)
        ro-ref (volatile! nil)
        sync-observers! (fn [^js cur-list ^js cur-active]
                          (when-let [^js ro @ro-ref]
                            (let [^js prev-list @observed-list
                                  ^js prev-active @observed-active]
                              (when-not (identical? cur-list prev-list)
                                (when (and prev-list (not (identical? prev-list cur-active)))
                                  (.unobserve ro prev-list))
                                (vreset! observed-list cur-list)
                                (when cur-list
                                  (.observe ro cur-list)))
                              (when-not (identical? cur-active prev-active)
                                (when (and prev-active (not (identical? prev-active cur-list)))
                                  (.unobserve ro prev-active))
                                (vreset! observed-active cur-active)
                                (when (and cur-active (not (identical? cur-active cur-list)))
                                  (.observe ro cur-active))))))
        apply-box! (fn [box]
                     (when (and @active? (not= box :hidden))
                       (if box
                         (do
                           (.. el -style (setProperty (str prefix "left") (str (.toFixed (:left box) 2) "px")))
                           (.. el -style (setProperty (str prefix "top") (str (.toFixed (:top box) 2) "px")))
                           (.. el -style (setProperty (str prefix "width") (str (.toFixed (:width box) 2) "px")))
                           (.. el -style (setProperty (str prefix "height") (str (.toFixed (:height box) 2) "px")))
                           (.setAttribute el "data-visible" ""))
                         (.removeAttribute el "data-visible"))))
        schedule! (fn []
                    (when (and @active? (not @pending?))
                      (vreset! pending? true)
                      (ds/read!
                        (vreset! pending? false)
                        (when @active?
                          (let [^js cur-active (active-el)
                                ^js cur-list (list-el)
                                box (measure-relative-box cur-active cur-list)]
                            (sync-observers! cur-list cur-active)
                            (when (not= box :hidden)
                              (ds/write!
                                (apply-box! box))))))))
        ^js ro (when (exists? js/ResizeObserver)
                 (js/ResizeObserver. (fn [_] (schedule!))))
        _ (vreset! ro-ref ro)
        unsub (when subscribe-fn (subscribe-fn schedule!))]
    (sync-observers! (list-el) (active-el))
    (schedule!)
    (fn []
      (vreset! active? false)
      (when unsub (unsub))
      (vreset! observed-list nil)
      (vreset! observed-active nil)
      (vreset! ro-ref nil)
      (when ro (.disconnect ro)))))
