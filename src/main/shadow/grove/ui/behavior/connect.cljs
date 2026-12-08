(ns shadow.grove.ui.behavior.connect
  "Node-graph port-to-port connection behavior supporting pointer drag snapping and
   spatial keyboard navigation between ports with ARIA live announcements.

   Factory & helpers (`ConnectBehavior`):
   - `(create-connect ctx opts)`:
       :slot         - port slot keyword (default :port)
       :draft        - live state key for `{:from :to :x :y :keyboard?}` (default :connect-draft)
       :connect      - (fn [from to details] bool) commits the edge
       :can-connect? - optional (fn [from to] bool)
       :point        - optional (fn [client-x client-y] {:x :y})
       :radius       - optional (fn [] px) snap radius (default 28)
       :label        - optional (fn [port-key] string)
       :message      - optional (fn [{:keys [type from to]} label-fn] string)
   - `connect-active?` [c], `connect-start!` [c from], `connect-target!` [c to],
     `connect-commit!` ([c] / [c details]), `connect-cancel!` [c],
     `connect-keydown!` [c event], `connect-pointerdown!` [c event from el],
     `connect-role` [c state k] -> `:source` | `:target` | `:candidate` | nil.

   Usage:
     (store/define-primitive
       {:name :graph :live #{:connect-draft} :state (fn [_] {:connect-draft nil})
        :api (fn [ctx] (connect/create-connect ctx {:connect (fn [a b _] (add-edge! a b))}))
        :slots {:port {:attrs (fn [st {:keys [api key]}] {:data-connect-role (some-> (connect/connect-role api st key) name)})
                       :on {:pointerdown (fn [e {:keys [api key el]}] (connect/connect-pointerdown! api e key el))
                            :keydown (fn [e {:keys [api]}] (connect/connect-keydown! api e))}}}})"
  (:require
    [shadow.cljs.modern :as modern]
    [shadow.grove.ui.behavior.focus :as focus]
    [shadow.grove.ui.behavior.pointer :as pointer]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.store :as store]))

(defn connect-message
  "Default screen-reader announcement for connection steps (`:start`, `:target`, `:connect`, `:cancel`)."
  [{:keys [type from to]} label-fn]
  (case type
    :start (str "Connecting from " (label-fn from) ". Arrows choose a port, Enter connects, Escape cancels.")
    :target (str "To " (label-fn to) ".")
    :connect (str "Connected " (label-fn from) " to " (label-fn to) ".")
    "Canceled."))

(def ^:private arrow-dirs
  {"ArrowUp" [0 -1]
   "ArrowDown" [0 1]
   "ArrowLeft" [-1 0]
   "ArrowRight" [1 0]})

(defn- el-center [^js el]
  (let [^js b (.getBoundingClientRect el)]
    {:x (+ (.-left b) (/ (.-width b) 2.0))
     :y (+ (.-top b) (/ (.-height b) 2.0))}))

(modern/defclass ConnectBehavior
  (field ctx)
  (field store)
  (field slot)
  (field draft-key)
  (field connect-fn)
  (field can-connect-fn)
  (field point-fn)
  (field radius-fn)
  (field label-fn)
  (field message-fn)
  (field ^pointer/DragSession drags)

  (constructor [_ init-ctx opts]
    (set! ctx init-ctx)
    (set! store (:store init-ctx))
    (set! slot (or (:slot opts) :port))
    (set! draft-key (or (:draft opts) :connect-draft))
    (set! connect-fn (:connect opts))
    (set! can-connect-fn (:can-connect? opts))
    (set! point-fn (:point opts))
    (set! radius-fn (:radius opts))
    (set! label-fn (:label opts))
    (set! message-fn (:message opts))
    (set! drags (pointer/create-drag-session (:on-destroy init-ctx))))

  Object
  (draft [_] (get (store/store-get store) draft-key))
  (set-draft! [_ v] (store/store-set! store {draft-key v}))
  (to-point [_ x y] (if (fn? point-fn) (point-fn x y) {:x x :y y}))
  (label-of [_ k] (or (when (fn? label-fn) (label-fn k)) (if (keyword? k) (name k) (str k))))
  (say! [this msg]
    (dom/announce! (:env ctx) ((or message-fn connect-message) msg #(.label-of this %)) {:priority :assertive}))
  (can? [_ from to]
    (and (not= from to)
         (if (fn? can-connect-fn) (boolean (can-connect-fn from to)) true)))
  (ports [_] (dom/elements-in-order ctx slot))

  (active? [this] (some? (.draft this)))

  (start! [this from]
    (let [ps (.ports this)
          ^js el (some #(when (= (:key %) from) (:el %)) ps)]
      (if (or (nil? el) (not (some #(.can? this from (:key %)) ps)))
        false
        (let [{:keys [x y]} (el-center el)]
          (.set-draft! this (merge {:from from :to nil :keyboard? true} (.to-point this x y)))
          (.say! this {:type :start :from from})
          true))))

  (target! [this to]
    (let [cur (.draft this)]
      (if (or (nil? cur) (and (some? to) (not (.can? this (:from cur) to))))
        false
        (let [^js el (when (some? to) (some #(when (= (:key %) to) (:el %)) (.ports this)))
              pt (when el (let [{:keys [x y]} (el-center el)] (.to-point this x y)))]
          (.set-draft! this (merge cur {:to to} pt))
          (when (some? to)
            (.say! this {:type :target :from (:from cur) :to to}))
          true))))

  (commit! [this details]
    (let [cur (.draft this)]
      (.set-draft! this nil)
      (if-not (some? (:to cur))
        false
        (let [done? (boolean (connect-fn (:from cur) (:to cur) (or details {:reason :connect-key})))]
          (when done?
            (.say! this {:type :connect :from (:from cur) :to (:to cur)}))
          done?))))

  (cancel! [this]
    (let [cur (.draft this)]
      (.cancel! drags)
      (.set-draft! this nil)
      (when (:keyboard? cur)
        (.say! this {:type :cancel :from (:from cur)}))))

  (keydown! [this ^js event]
    (if-let [cur (.draft this)]
      (let [ev-key (.-key event)]
        (if-let [dir (get arrow-dirs ev-key)]
          (do
            (.preventDefault event)
            (let [ps (.ports this)
                  from-k (or (:to cur) (:from cur))
                  ^js from-el (some #(when (= (:key %) from-k) (:el %)) ps)]
              (when from-el
                (let [cands (into []
                              (keep (fn [{:keys [key ^js el]}]
                                      (when (and (not= key (:to cur)) (.can? this (:from cur) key))
                                        {:key key :rect (.getBoundingClientRect el)})))
                              ps)
                      nxt (focus/nearest-in-direction (.getBoundingClientRect from-el) cands dir)]
                  (when (some? nxt)
                    (.target! this nxt)))))
            true)
          (cond
            (or (= ev-key "Enter") (= ev-key " "))
            (do
              (.preventDefault event)
              (when (some? (:to cur))
                (.commit! this {:reason :connect-key :event event}))
              true)

            (or (= ev-key "Escape") (= ev-key "Tab"))
            (do
              (when (= ev-key "Escape") (.preventDefault event))
              (.cancel! this)
              true)

            :else false)))
      false))

  (pointerdown! [this ^js event from ^js el]
    (when (and el (.accepts? drags event))
      (.preventDefault event)
      (.stopPropagation event)
      (let [radius (double (if (fn? radius-fn) (radius-fn) 28.0))
            targets (into []
                      (keep (fn [{:keys [key] ^js pel :el}]
                              (when (.can? this from key)
                                {:key key :at (el-center pel)})))
                      (.ports this))
            nearest (fn [x y]
                      (reduce
                        (fn [best t]
                          (let [d (js/Math.hypot (- (:x (:at t)) x) (- (:y (:at t)) y))]
                            (if (and (<= d radius) (or (nil? best) (< d (:dist best))))
                              (assoc t :dist d)
                              best)))
                        nil
                        targets))]
        (.set-draft! this (merge {:from from :to nil :keyboard? false}
                                 (.to-point this (.-clientX event) (.-clientY event))))
        (.start! drags el event
          {:cancel-on-escape? true
           :on-move (fn [{:keys [x y]}]
                      (let [near (nearest x y)
                            pt (if near
                                 (.to-point this (:x (:at near)) (:y (:at near)))
                                 (.to-point this x y))]
                        (.set-draft! this (merge {:from from :to (:key near) :keyboard? false} pt))))
           :on-end (fn [end-ev canceled?]
                     (if canceled?
                       (.cancel! this)
                       (.commit! this {:reason :drag :event end-ev})))}))))

  (role [this state k]
    (when-let [cur (get state draft-key)]
      (cond
        (= (:from cur) k) :source
        (= (:to cur) k) :target
        (.can? this (:from cur) k) :candidate
        :else nil))))

(defn create-connect
  "Creates a `ConnectBehavior` for drawing connections between ports on a canvas/graph.
   Options:
     :slot         - port slot keyword (default :port)
     :draft        - live state key holding `{:from :to :x :y :keyboard?}` (default :connect-draft)
     :connect      - (fn [from to details] bool) commits the edge
     :can-connect? - optional (fn [from to] bool)
     :point        - optional (fn [client-x client-y] {:x :y}) e.g. `viewport/to-canvas`
     :radius       - optional (fn [] px) snap radius (default 28)
     :label        - optional (fn [port-key] string)
     :message      - optional (fn [{:keys [type from to]} label-fn] string)"
  [ctx opts]
  (ConnectBehavior. ctx opts))

(defn connect-active? [^ConnectBehavior c] (.active? c))
(defn connect-start! [^ConnectBehavior c from] (.start! c from))
(defn connect-target! [^ConnectBehavior c to] (.target! c to))
(defn connect-commit!
  ([^ConnectBehavior c] (.commit! c nil))
  ([^ConnectBehavior c details] (.commit! c details)))
(defn connect-cancel! [^ConnectBehavior c] (.cancel! c))
(defn connect-keydown! [^ConnectBehavior c event] (.keydown! c event))
(defn connect-pointerdown! [^ConnectBehavior c event from el] (.pointerdown! c event from el))
(defn connect-role [^ConnectBehavior c state k] (.role c state k))
