(ns shadow.grove.ui.primitives.slider
  "Accessible range slider primitive (`role=\"slider\"`) with live drag/step preview and
   committed value updates on pointerup, keyup, or blur.

   Exports:
   - `primitive` — `define-primitive` spec (`::slider`, controlled `#{:value}`, live
     `#{:dragging? :value-text-fn}`).

   Options:
   - Static (`ui/use`): `:default-value` (defaults to `:min`), `:on-value-change`,
     `:on-value-commit`.
   - Synced (`ui/sync!`): `:value` (controlled), `:min` (`0`), `:max` (`100`), `:step` (`1`),
     `:large-step` (`10 * step`), `:orientation` (`:horizontal`), `:disabled?` (`false`),
     `:read-only?` (`false`), `:value-text` / `:format` (1-arg fn for `aria-valuetext`).

   Slots & Props:
   - `:root` — container (`data-orientation`, `data-readonly`, `data-disabled`, live
     `data-dragging`).
   - `:control` — layout wrapper (`data-orientation`).
   - `:track` — pointer-drag track (`data-orientation`, `data-disabled`, live `data-dragging`).
   - `:indicator` — filled track bar (`aria-hidden=\"true\"`, `data-orientation`, live
     `data-dragging`).
   - `:thumb` — focusable handle (`role=\"slider\"`, `tabindex`, `aria-valuemin`,
     `aria-valuemax`, `aria-valuenow`, `aria-orientation`, `aria-readonly`, live
     `aria-valuetext`, `data-orientation`, `data-disabled`, live `data-dragging`).
   - All slots stay mounted (no `ui/when-present`).
   - CSS custom vars (on `:root`, `:track`, `:indicator`, `:thumb`): `--slider-percent`.

   Events:
   - `::value-change` (`:on-value-change`, continuous during drag/keys, cancelable via
     `(ui/cancel! ctrl)`) and `::value-commit` (`:on-value-commit`, on release/blur when
     changed); payload `{:value :reason :source}`.

   Example:
     (defc volume-slider []
       (ref vol (ui/use slider/primitive {:default-value 50 :min 0 :max 100 :step 1}))
       (bind {:keys [value]} (ui/sync! vol))
       (render
         (<< [:div {:ui/part [vol :root]}
              [:div {:ui/part [vol :track]}
               [:div {:ui/part [vol :indicator]}]
               [:div {:aria-label \"Volume\" :ui/part [vol :thumb]}]]])))"
  (:require
    [shadow.cljs.modern :as modern]
    [shadow.grove.ui.behavior.pointer :as pointer]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.math :as math]
    [shadow.grove.ui.protocols :as p]
    [shadow.grove.ui.store :as store]))

(def slider-nav-keys
  #{"ArrowLeft" "ArrowRight" "ArrowUp" "ArrowDown" "PageUp" "PageDown" "Home" "End"})

(defn resolve-value-text-fn [opts]
  (let [f (or (:value-text opts) (:format opts))]
    (when (fn? f) f)))

(defn sanitize-bounds [opts]
  (let [mn (double (if (number? (:min opts)) (:min opts) 0))
        mx (double (if (number? (:max opts)) (:max opts) 100))
        step (let [s (double (if (number? (:step opts)) (:step opts) 1))]
               (if (pos? s) s 1.0))
        large (let [ls (:large-step opts)]
                (if (and (number? ls) (pos? ls))
                  (double ls)
                  (* 10.0 step)))]
    {:min mn :max (max mn mx) :step step :large-step large}))

(defn pointer-ratio [^js track-el ^js event orientation]
  (let [^js rect (.getBoundingClientRect track-el)]
    (if (= orientation :vertical)
      (let [h (max 1 (.-height rect))]
        (math/clamp (/ (- (.-bottom rect) (.-clientY event)) h) 0.0 1.0))
      (let [w (max 1 (.-width rect))
            raw (/ (- (.-clientX event) (.-left rect)) w)
            r (if (dom/is-rtl? track-el) (- 1.0 raw) raw)]
        (math/clamp r 0.0 1.0)))))

(defn percent-of [state]
  (math/value->percent (:value state) (:min state) (:max state)))

(modern/defclass SliderController
  (field store)
  (field change-fn)
  (field commit-fn)
  (field element-fn)
  (field options-fn)
  (field drag-state nil)
  (field key-state nil)

  (constructor [this ctx]
    (let [on-destroy (:on-destroy ctx)
          on-options (:on-options ctx)]
      (set! store (:store ctx))
      (set! change-fn (:change ctx))
      (set! commit-fn (:commit ctx))
      (set! element-fn (:element ctx))
      (set! options-fn (:options ctx))
      (on-options
        (fn [next-opts _]
          (when (or (:disabled? next-opts) (:read-only? next-opts))
            (when drag-state
              (.cancel-drag! this))
            (when key-state
              (set! key-state nil)))))
      (on-destroy
        (fn []
          (set! key-state nil)
          (.cancel-drag! this)))))

  Object
  (commit-value! [_ val details]
    (let [st (store/store-get store)]
      (when-not (or (:disabled? st) (:read-only? st))
        (commit-fn :value val details))))

  (step-by! [this delta details]
    (let [st (store/store-get store)
          snapped (p/-set-value! this (+ (:value st) delta) details)]
      (when (some? snapped)
        (.commit-value! this snapped details)
        snapped)))

  (key-step-to! [this target-v details]
    (let [st (store/store-get store)]
      (when-not (or (:disabled? st) (:read-only? st))
        (if (nil? key-state)
          (set! key-state {:start-val (:value st)
                           :changed? false
                           :last-val (:value st)
                           :reason (:reason details)})
          (set! key-state (assoc key-state :reason (:reason details))))
        (when-let [snapped (p/-set-value! this target-v details)]
          (when key-state
            (set! key-state (assoc key-state :changed? true :last-val snapped)))
          snapped))))

  (key-step-by! [this delta details]
    (let [st (store/store-get store)
          base (if (some? key-state) (:last-val key-state) (:value st))]
      (.key-step-to! this (+ base delta) details)))

  (flush-key-commit! [this ^js e]
    (when-let [{:keys [start-val changed? last-val reason]} key-state]
      (set! key-state nil)
      (let [st (store/store-get store)
            controlled? (contains? (options-fn) :value)
            final-val (if controlled? last-val (:value st))]
        (when (and changed? (not= final-val start-val))
          (.commit-value! this final-val {:reason reason :event e})))))

  (cancel-drag! [_]
    (when-let [{:keys [pid ^js cap-el cleanups]} drag-state]
      (set! drag-state nil)
      (doseq [c cleanups]
        (when c (c)))
      (when (and cap-el (fn? (.-hasPointerCapture cap-el)) (.hasPointerCapture cap-el pid))
        (try (.releasePointerCapture cap-el pid) (catch :default _)))
      (store/store-set! store {:dragging? false})))

  (abort-drag! [this ^js e]
    (when-let [{:keys [pid ^js cap-el cleanups start-val]} drag-state]
      (set! drag-state nil)
      (doseq [c cleanups]
        (when c (c)))
      (when (and cap-el (fn? (.-hasPointerCapture cap-el)) (.hasPointerCapture cap-el pid))
        (try (.releasePointerCapture cap-el pid) (catch :default _)))
      (when-let [^js doc (or (when cap-el (.-ownerDocument cap-el))
                             (when (exists? js/document) js/document))]
        (pointer/swallow-next-click! doc true pid))
      (store/store-set! store {:dragging? false})
      ;; Restore pre-drag value without committing
      (p/-set-value! this start-val {:reason :drag-cancel :event e})))

  (end-drag! [this ^js e]
    (when-let [{:keys [pid ^js cap-el cleanups start-val changed? last-val]} drag-state]
      (set! drag-state nil)
      (doseq [c cleanups]
        (when c (c)))
      (when (and cap-el (fn? (.-hasPointerCapture cap-el)) (.hasPointerCapture cap-el pid))
        (try (.releasePointerCapture cap-el pid) (catch :default _)))
      (store/store-set! store {:dragging? false})
      (let [st (store/store-get store)
            controlled? (contains? (options-fn) :value)
            final-val (if controlled? last-val (:value st))]
        (when (and changed? (not= final-val start-val))
          (.commit-value! this final-val {:reason :drag-end :event e})))))

  (apply-pointer! [this ^js track-el ^js e reason]
    (let [st (store/store-get store)
          ratio (pointer-ratio track-el e (:orientation st))
          v (math/percent->value (* 100.0 ratio) (:min st) (:max st) (:step st))
          snapped (p/-set-value! this v {:reason reason :event e})]
      (when (and (some? snapped) drag-state)
        (set! drag-state (assoc drag-state :changed? true :last-val snapped)))
      snapped))

  (start-drag! [this ^js el ^js e]
    ;; Single shared drag state across :track and :thumb so bubbling pointerdown
    ;; never fights over duplicate pointer capture, and window-level release
    ;; + mouse buttons guard make stuck hover-drags impossible.
    (let [st (store/store-get store)]
      (when (and (nil? drag-state)
                 (zero? (.-button e))
                 (not (:disabled? st))
                 (not (:read-only? st)))
        (.preventDefault e)
        (.stopPropagation e)
        (when-let [thumb (element-fn :thumb)]
          (dom/move-focus! thumb {:prevent-scroll? true}))
        (let [start-val (if key-state (:start-val key-state) (:value st))
              init-changed? (boolean (and key-state (:changed? key-state)))
              init-last (if key-state (:last-val key-state) (:value st))
              _ (set! key-state nil)
              pid (.-pointerId e)
              track-for (fn [] (or (element-fn :track) el))
              u-move (dom/on js/window "pointermove"
                       (fn [^js me]
                         (when (= pid (.-pointerId me))
                           (if (and (= "mouse" (.-pointerType me))
                                    (zero? (.-buttons me)))
                             (.end-drag! this me)
                             (.apply-pointer! this (track-for) me :drag))))
                       nil)
              u-up (dom/on js/window "pointerup"
                     (fn [^js ue]
                       (when (= pid (.-pointerId ue))
                         (.end-drag! this ue)))
                     nil)
              u-cancel (dom/on js/window "pointercancel"
                         (fn [^js ce]
                           (when (= pid (.-pointerId ce))
                             (.end-drag! this ce)))
                         nil)
              u-blur (dom/on js/window "blur"
                       (fn [^js be]
                         (.end-drag! this be))
                       nil)
              u-lost (dom/on el "lostpointercapture"
                       (fn [^js le]
                         (.end-drag! this le))
                       nil)
              u-esc (dom/on js/document "keydown"
                      (fn [^js ke]
                        (when (and (= "Escape" (.-key ke)) drag-state)
                          (.preventDefault ke)
                          (.stopPropagation ke)
                          (.abort-drag! this ke)))
                      true)]
          (set! drag-state {:pid pid
                            :cap-el el
                            :cleanups [u-move u-up u-cancel u-blur u-lost u-esc]
                            :start-val start-val
                            :changed? init-changed?
                            :last-val init-last})
          (when (fn? (.-setPointerCapture el))
            (try (.setPointerCapture el pid) (catch :default _)))
          (store/store-set! store {:dragging? true})
          (.apply-pointer! this (track-for) e :pointer-down)))))

  (bind-drag! [this ^js el]
    (let [u1 (dom/on el "pointerdown" (fn [^js e] (.start-drag! this el e)) nil)]
      (fn []
        (when u1 (u1))
        (when (identical? (:cap-el drag-state) el)
          (.cancel-drag! this)))))

  p/IValue
  (-value [_]
    (:value (store/store-get store)))

  (-set-value! [_ next-v details]
    (let [{:keys [min max step disabled? read-only?]} (store/store-get store)]
      (when-not (or disabled? read-only?)
        (let [snapped (math/snap-value next-v min max step)]
          (when (change-fn :value snapped details)
            snapped)))))

  (-commit-value! [this details]
    (let [st (store/store-get store)]
      (.commit-value! this (:value st) details))))

(def primitive
  (store/define-primitive
    {:name ::slider
     :controlled #{:value}
     :live #{:dragging? :value-text-fn}
     :state (fn [opts]
              (let [{:keys [min max step large-step]} (sanitize-bounds opts)
                    raw (if (contains? opts :value)
                          (:value opts)
                          (:default-value opts min))
                    val (math/snap-value (or raw min) min max step)]
                {:value val
                 :value-text-fn (resolve-value-text-fn opts)
                 :min min
                 :max max
                 :step step
                 :large-step large-step
                 :orientation (or (:orientation opts) :horizontal)
                 :disabled? (boolean (:disabled? opts))
                 :read-only? (boolean (:read-only? opts))
                 :dragging? false}))
     :sync (fn [state opts]
             (let [{:keys [min max step large-step]} (sanitize-bounds opts)
                   base {:min min
                         :max max
                         :step step
                         :large-step large-step
                         :orientation (or (:orientation opts) :horizontal)
                         :disabled? (boolean (:disabled? opts))
                         :read-only? (boolean (:read-only? opts))
                         :value-text-fn (resolve-value-text-fn opts)}]
               (if (contains? opts :value)
                 (assoc base :value (math/snap-value (or (:value opts) min) min max step))
                 (let [resnapped (math/snap-value (:value state) min max step)]
                   (if (not= resnapped (:value state))
                     (assoc base :value resnapped)
                     base)))))
     :api (fn [ctx]
            (SliderController. ctx))
     :slots
     {:root
      {:attrs (fn [state _]
                (let [pct (percent-of state)]
                  (merge
                    {:data-orientation (name (:orientation state))
                     :data-readonly (when (:read-only? state) "")
                     :style {:--slider-percent (str (.toFixed pct 3) "%")}}
                    (store/disabled-attrs (:disabled? state)))))
       :live (fn [state _]
               {:data-dragging (when (:dragging? state) "")})}

      :control
      {:attrs (fn [state _]
                {:data-orientation (name (:orientation state))})}

      :track
      {:attrs (fn [state _]
                (let [pct (percent-of state)]
                  (merge
                    {:data-orientation (name (:orientation state))
                     :style {:--slider-percent (str (.toFixed pct 3) "%")}}
                    (store/disabled-attrs (:disabled? state)))))
       :live (fn [state _]
               {:data-dragging (when (:dragging? state) "")})
       :bind (fn [el {:keys [api]}]
               (let [^SliderController ctrl api]
                 (.bind-drag! ctrl el)))}

      :indicator
      {:attrs (fn [state _]
                (let [pct (percent-of state)]
                  {:aria-hidden "true"
                   :data-orientation (name (:orientation state))
                   :style {:--slider-percent (str (.toFixed pct 3) "%")}}))
       :live (fn [state _]
               {:data-dragging (when (:dragging? state) "")})}

      :thumb
      {:role "slider"
       :focus :tab-stop
       :keys [:ArrowLeft :ArrowRight :ArrowUp :ArrowDown :PageUp :PageDown :Home :End]
       :attrs (fn [state _]
                (let [pct (percent-of state)
                      {:keys [value min max orientation disabled? read-only?]} state]
                  (merge
                    {:tabindex (if disabled? "-1" "0")
                     :aria-valuemin (str min)
                     :aria-valuemax (str max)
                     :aria-valuenow (str value)
                     :aria-orientation (name orientation)
                     :aria-readonly (when read-only? "true")
                     :data-orientation (name orientation)
                     :style {:--slider-percent (str (.toFixed pct 3) "%")}}
                    (store/disabled-attrs disabled?))))
       :live (fn [state _]
               (let [vt-fn (:value-text-fn state)]
                 {:data-dragging (when (:dragging? state) "")
                  :aria-valuetext (when (fn? vt-fn)
                                    (when-some [txt (vt-fn (:value state))]
                                      (str txt)))}))
       :on {:keydown (fn [^js e {:keys [api store el]}]
                       (let [{:keys [min max step large-step orientation disabled? read-only?]} (store/store-get store)]
                         (when-not (or disabled? read-only?)
                           (let [^SliderController ctrl api
                                 rtl? (and (= orientation :horizontal) (dom/is-rtl? el))
                                 inc-step (if (.-shiftKey e) large-step step)]
                             (case (.-key e)
                               "ArrowRight" (do (.preventDefault e)
                                                (.key-step-by! ctrl (if rtl? (- inc-step) inc-step) {:reason :arrow-key :event e}))
                               "ArrowLeft"  (do (.preventDefault e)
                                                (.key-step-by! ctrl (if rtl? inc-step (- inc-step)) {:reason :arrow-key :event e}))
                               "ArrowUp"    (do (.preventDefault e)
                                                (.key-step-by! ctrl inc-step {:reason :arrow-key :event e}))
                               "ArrowDown"  (do (.preventDefault e)
                                                (.key-step-by! ctrl (- inc-step) {:reason :arrow-key :event e}))
                               "PageUp"     (do (.preventDefault e)
                                                (.key-step-by! ctrl large-step {:reason :page-key :event e}))
                               "PageDown"   (do (.preventDefault e)
                                                (.key-step-by! ctrl (- large-step) {:reason :page-key :event e}))
                               "Home"       (do (.preventDefault e)
                                                (.key-step-to! ctrl min {:reason :home-key :event e}))
                               "End"        (do (.preventDefault e)
                                                (.key-step-to! ctrl max {:reason :end-key :event e}))
                               nil)))))
            :keyup (fn [^js e {:keys [api]}]
                     (when (contains? slider-nav-keys (.-key e))
                       (let [^SliderController ctrl api]
                         (.flush-key-commit! ctrl e))))
            :blur (fn [^js e {:keys [api]}]
                    (let [^SliderController ctrl api]
                      (.flush-key-commit! ctrl e)))}
       :bind (fn [el {:keys [api]}]
               (let [^SliderController ctrl api]
                 (.bind-drag! ctrl el)))}}}))
