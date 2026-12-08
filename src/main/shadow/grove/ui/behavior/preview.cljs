(ns shadow.grove.ui.behavior.preview
  "Hover and press-slide live preview behavior for trying an option before committing it
   (e.g. fonts, themes, color swatches).

   Factory & helpers (`PreviewBehavior`):
   - `(create-preview ctx opts)`:
       :key       - state key holding previewed key or nil (default :preview)
       :slot      - option slot keyword (default :item)
       :value     - optional (fn [] committed-key)
       :choose    - (fn [key {:keys [reason event]}] bool) commits chosen key
       :set       - optional (fn [preview-key details] bool)
       :disabled? - optional (fn [key] bool)
       :label     - optional (fn [key] string)
       :message   - optional (fn [label] string)
   - `preview-show!` ([p k] / [p k details]), `preview-clear!` ([p] / [p details]),
     `preview-choose!` ([p k] / [p k details]), `preview-dragging?` [p],
     `preview-pointerdown!` [p event k surface], `preview-keydown!` [p event k].

   Usage:
     (store/define-primitive
       {:name :swatch-picker :live #{:preview} :state (fn [_] {:value :blue :preview nil})
        :api (fn [ctx] (preview/create-preview ctx {:value #(:value (store/store-get (:store ctx)))
                                                    :choose (fn [k d] ((:change ctx) :value k d))}))
        :slots {:item {:on {:pointerenter (fn [_ {:keys [api key]}] (preview/preview-show! api key))
                            :pointerleave (fn [_ {:keys [api]}] (preview/preview-clear! api))
                            :keydown (fn [e {:keys [api key]}] (preview/preview-keydown! api e key))}}}})"
  (:require
    [shadow.cljs.modern :as modern]
    [shadow.grove.ui.behavior.pointer :as pointer]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.store :as store]))

(modern/defclass PreviewBehavior
  (field ctx)
  (field store)
  (field state-key)
  (field slot)
  (field value-fn)
  (field choose-fn)
  (field set-fn)
  (field disabled-fn)
  (field label-fn)
  (field message-fn)
  (field ^boolean sliding? false)
  (field ^pointer/DragSession drags)

  (constructor [_ init-ctx opts]
    (set! ctx init-ctx)
    (set! store (:store init-ctx))
    (set! state-key (or (:key opts) :preview))
    (set! slot (or (:slot opts) :item))
    (set! value-fn (:value opts))
    (set! choose-fn (:choose opts))
    (set! set-fn (:set opts))
    (set! disabled-fn (:disabled? opts))
    (set! label-fn (:label opts))
    (set! message-fn (:message opts))
    (set! sliding? false)
    (set! drags (pointer/create-drag-session (:on-destroy init-ctx))))

  Object
  (current [_]
    (get (store/store-get store) state-key))

  (write-val! [_ v details]
    (if (fn? set-fn)
      (boolean (set-fn v details))
      (do
        (store/store-set! store {state-key v})
        true)))

  (label-of [_ k]
    (or (when (fn? label-fn) (label-fn k))
        (if (keyword? k) (name k) (str k))))

  (show! [this k details]
    (let [d (or details {:reason :imperative})
          nxt (when (and (some? k)
                         (not (and (fn? disabled-fn) (disabled-fn k)))
                         (not= k (when (fn? value-fn) (value-fn))))
                k)]
      (if (= nxt (.current this))
        false
        (let [done? (.write-val! this nxt d)]
          (when (and done? (some? nxt) (= (:reason d) :list-navigation))
            (let [lbl (.label-of this nxt)]
              (dom/announce! (:env ctx)
                (if (fn? message-fn)
                  (message-fn lbl)
                  (str "Previewing " lbl ". Enter to keep it.")))))
          done?))))

  (clear! [this details]
    (if (some? (.current this))
      (.write-val! this nil (or details {:reason :imperative}))
      false))

  (choose! [this k details]
    (let [target (if (some? k) k (.current this))]
      (if (or (nil? target) (and (fn? disabled-fn) (disabled-fn target)))
        false
        (let [ev (:event details)
              done? (boolean (choose-fn target {:reason :item-press :event ev}))]
          (.clear! this {:reason :item-press :event ev})
          done?))))

  (dragging? [_] sliding?)

  (pointerdown! [this ^js event k ^js surface]
    (when (and surface (.accepts? drags event))
      (.preventDefault event)
      (let [boxes (mapv (fn [{:keys [key ^js el]}]
                          {:key key :box (.getBoundingClientRect el)})
                        (dom/elements-in-order ctx slot))
            under (fn [x y]
                    (some (fn [{:keys [key ^js box]}]
                            (when (and (>= x (.-left box)) (<= x (.-right box))
                                       (>= y (.-top box)) (<= y (.-bottom box)))
                              key))
                          boxes))]
        (set! sliding? true)
        (.show! this k {:reason :item-hover :event event})
        (.start! drags surface event
          {:cancel-on-escape? true
           :on-move (fn [{:keys [x y event]}]
                      (let [nxt (under x y)]
                        (when (not= nxt (.current this))
                          (.show! this nxt {:reason :item-hover :event event}))))
           :on-end (fn [^js end-ev canceled?]
                     (set! sliding? false)
                     (let [landed (when-not canceled? (under (.-clientX end-ev) (.-clientY end-ev)))]
                       (if (and (some? landed) (not= landed (when (fn? value-fn) (value-fn))))
                         (.choose! this landed {:event end-ev})
                         (.clear! this {:reason (if (some? landed) :item-press :focus-out)
                                        :event end-ev}))))}))))

  (keydown! [this ^js event k]
    (let [ev-key (.-key event)]
      (cond
        (or (= ev-key "Enter") (= ev-key " "))
        (do
          (.preventDefault event)
          (.choose! this (or (.current this) k) {:event event})
          true)

        (and (= ev-key "Escape") (some? (.current this)))
        (do
          (.preventDefault event)
          (.clear! this {:reason :escape-key :event event})
          true)

        :else false))))

(defn create-preview
  "Creates a `PreviewBehavior` tracking an option being previewed before commitment.
   Options:
     :key       - state key holding previewed key or nil (default :preview)
     :slot      - option slot keyword (default :item)
     :value     - optional (fn [] committed-key)
     :choose    - (fn [key {:keys [reason event]}] bool) commits chosen key
     :set       - optional (fn [preview-key details] bool)
     :disabled? - optional (fn [key] bool)
     :label     - optional (fn [key] string)
     :message   - optional (fn [label] string)"
  [ctx opts]
  (PreviewBehavior. ctx opts))

(defn preview-show!
  ([^PreviewBehavior p k] (.show! p k nil))
  ([^PreviewBehavior p k details] (.show! p k details)))
(defn preview-clear!
  ([^PreviewBehavior p] (.clear! p nil))
  ([^PreviewBehavior p details] (.clear! p details)))
(defn preview-choose!
  ([^PreviewBehavior p k] (.choose! p k nil))
  ([^PreviewBehavior p k details] (.choose! p k details)))
(defn preview-dragging? [^PreviewBehavior p] (.dragging? p))
(defn preview-pointerdown! [^PreviewBehavior p event k surface] (.pointerdown! p event k surface))
(defn preview-keydown! [^PreviewBehavior p event k] (.keydown! p event k))
