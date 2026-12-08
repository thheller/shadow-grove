(ns shadow.grove.ui.primitives.number-input
  "Accessible Number Input / Stepper primitive (`role=\"spinbutton\"`) with hold-to-repeat
   increment/decrement, exact decimal snapping, keyboard stepping, and live-vs-commit updates.

   Exports: `primitive` (`::number-input`), `parse-number`, `sanitize-num-opts`,
   `clamp-and-snap`, `format-display`, `number-nav-keys`.

   Options:
   - Static (`ui/use`): `:id`, `:default-value` (`(or min 0)`), `:on-value-change`, `:on-value-commit`.
   - Synced (`ui/sync!`): `:value` (controlled), `:min`, `:max`, `:step` (`1`),
     `:large-step` (`(* 5 step)`), `:disabled?` (`false`), `:read-only?` (`false`).

   Slots & Props (no `ui/when-present` slots or CSS custom vars):
   - `:root` — `data-readonly`, `data-disabled`.
   - `:group` — `role=\"group\"`, `data-disabled`.
   - `:input` — `role=\"spinbutton\"`, `inputmode=\"decimal\"`, `aria-valuemin`, `aria-valuemax`,
     `aria-valuenow`, `aria-readonly`, `disabled`, `readonly`, `data-disabled`.
   - `:decrement` — `type=\"button\"`, `tabindex=\"-1\"`, `aria-label=\"Decrement\"`,
     `disabled`/`data-disabled` when disabled, read-only, or at `:min`; hold-to-repeat.
   - `:increment` — `type=\"button\"`, `tabindex=\"-1\"`, `aria-label=\"Increment\"`,
     `disabled`/`data-disabled` when disabled, read-only, or at `:max`; hold-to-repeat.

   Events: `::number-input/value-change` (live step/blur/enter/escape),
   `::number-input/value-commit` (release/blur/enter/keyup), both `{:value :reason :source}`.

   Example:
   ```clojure
   (defc qty-input [qty]
     (ref ni (ui/use number-input/primitive {:min 0 :max 99 :step 1}))
     (hook (ui/sync! ni {:value qty}))
     (render
       (<< [:div {:ui/part [ni :root]}
            [:div {:ui/part [ni :group]}
             [:button {:ui/part [ni :decrement]} \"-\"]
             [:input {:ui/part [ni :input]}]
             [:button {:ui/part [ni :increment]} \"+\"]]])))
   ```"
  (:require
    [clojure.string :as str]
    [shadow.cljs.modern :as modern]
    [shadow.grove.ui.behavior.repeat :as repeat]
    [shadow.grove.ui.math :as math]
    [shadow.grove.ui.protocols :as p]
    [shadow.grove.ui.store :as store]))

(def number-nav-keys
  #{"ArrowUp" "ArrowDown" "PageUp" "PageDown" "Home" "End"})

(defn parse-number [s]
  (when (string? s)
    (let [cleaned (-> s str/trim (str/replace "," "."))]
      (when (seq cleaned)
        (let [n (js/Number cleaned)]
          (when (js/Number.isFinite n)
            n))))))

(defn sanitize-num-opts [opts]
  (let [mn (when (number? (:min opts)) (double (:min opts)))
        mx (when (number? (:max opts)) (double (:max opts)))
        step (let [s (double (if (number? (:step opts)) (:step opts) 1))]
               (if (pos? s) s 1.0))
        large (if (and (number? (:large-step opts)) (pos? (:large-step opts)))
                (double (:large-step opts))
                (* 5.0 step))]
    {:min mn :max mx :step step :large-step large}))

(defn clamp-and-snap [v mn mx step]
  (let [places (math/decimal-places step)
        clamped (cond-> (double v)
                  (some? mn) (max mn)
                  (some? mx) (min mx))]
    (if (some? mn)
      (math/snap-value clamped mn (or mx js/Number.POSITIVE_INFINITY) step)
      (math/round-to clamped places))))

(defn format-display [{:keys [value step]}]
  (math/format-number value (math/decimal-places step)))

(modern/defclass NumberInputController
  (field store)
  (field change-fn)
  (field commit-fn)
  (field options-fn)
  (field edit-start-val nil)
  (field ^boolean dirty? false)
  (field key-state nil)
  (field repeat-state nil)

  (constructor [this ctx]
    (let [on-destroy (:on-destroy ctx)
          on-options (:on-options ctx)
          st (:store ctx)]
      (set! store st)
      (set! change-fn (:change ctx))
      (set! commit-fn (:commit ctx))
      (set! options-fn (:options ctx))
      (set! edit-start-val (:value (store/store-get st)))
      (on-options
        (fn [next-opts _]
          (when (or (:disabled? next-opts) (:read-only? next-opts))
            (set! key-state nil)
            (set! repeat-state nil))))
      (on-destroy
        (fn []
          (set! key-state nil)
          (set! repeat-state nil)))))

  Object
  (commit-value! [_ val details]
    (let [st (store/store-get store)]
      (when-not (or (:disabled? st) (:read-only? st))
        (commit-fn :value val details))))

  (on-focus! [_]
    (let [st (store/store-get store)]
      (when-not dirty?
        (set! edit-start-val (:value st)))
      (store/store-set! store {:editing? true})))

  (on-input! [_ next-draft]
    (let [st (store/store-get store)]
      (when-not dirty?
        (set! edit-start-val (if key-state (:start-val key-state) (:value st)))
        (set! dirty? true))
      (set! key-state nil)
      (store/store-set! store {:editing? true :draft next-draft})))

  (on-escape! [this ^js e]
    (let [st (store/store-get store)
          formatted (format-display st)
          draft-differs? (not= (:draft st) formatted)
          active-key-step? (some? key-state)]
      (when (or dirty? draft-differs? active-key-step?)
        (.preventDefault e)
        (.stopPropagation e)
        (let [restore-v (cond
                          active-key-step? (:start-val key-state)
                          (some? edit-start-val) edit-start-val
                          :else (:value st))
              cur-v (if active-key-step? (:last-val key-state) (:value st))
              needs-restore? (not= cur-v restore-v)]
          (set! dirty? false)
          (set! key-state nil)
          (when needs-restore?
            (p/-set-value! this restore-v {:reason :escape-key :event e}))
          (let [after (store/store-get store)
                display-v (if (contains? (options-fn) :value) restore-v (:value after))]
            (store/store-set! store {:editing? false
                                     :draft (format-display (assoc after :value display-v))}))))))

  (step-by! [this delta details]
    (let [{:keys [value min]} (store/store-get store)
          base (or value min 0)]
      (p/-set-value! this (+ base delta) details)))

  (key-step-to! [this target-v details]
    (let [st (store/store-get store)]
      (when-not (or (:disabled? st) (:read-only? st))
        (set! dirty? false)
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
          base (or (when key-state (:last-val key-state))
                   (when repeat-state (:last-val repeat-state))
                   (:value st)
                   (:min st)
                   0)]
      (.key-step-to! this (+ base delta) details)))

  (flush-key-commit! [this ^js e]
    (when-let [{:keys [start-val changed? last-val reason]} key-state]
      (set! key-state nil)
      (let [st (store/store-get store)
            controlled? (contains? (options-fn) :value)
            final-val (if controlled? last-val (:value st))]
        (when (and changed? (not= final-val start-val))
          (set! edit-start-val final-val)
          (store/store-set! store {:editing? false})
          (.commit-value! this final-val {:reason reason :event e})))))

  (repeat-step! [this delta details]
    (let [st (store/store-get store)]
      (when-not (or (:disabled? st) (:read-only? st))
        (set! dirty? false)
        (when (nil? repeat-state)
          (set! repeat-state {:start-val (:value st)
                              :changed? false
                              :last-val (:value st)}))
        (let [base (or (when repeat-state (:last-val repeat-state))
                       (when key-state (:last-val key-state))
                       (:value st)
                       (:min st)
                       0)]
          (when-let [snapped (p/-set-value! this (+ base delta) details)]
            (when repeat-state
              (set! repeat-state (assoc repeat-state :changed? true :last-val snapped)))
            snapped)))))

  (repeat-done! [this details]
    (when-let [{:keys [start-val changed? last-val]} repeat-state]
      (set! repeat-state nil)
      (let [st (store/store-get store)
            controlled? (contains? (options-fn) :value)
            final-val (if controlled? last-val (:value st))]
        (when (and changed? (not= final-val start-val))
          (set! edit-start-val final-val)
          (.commit-value! this final-val details)))))

  (commit-draft! [this details]
    (let [st (store/store-get store)]
      (cond
        (some? key-state)
        (let [controlled? (contains? (options-fn) :value)
              last-v (:last-val key-state)
              changed? (:changed? key-state)]
          (.flush-key-commit! this (:event details))
          (let [after (store/store-get store)
                display-v (if (and controlled? changed?) last-v (:value after))]
            (store/store-set! store {:editing? false
                                     :draft (format-display (assoc after :value display-v))})))

        (not dirty?)
        (store/store-set! store {:editing? false
                                 :draft (format-display st)})

        :else
        (let [start-v edit-start-val
              parsed (parse-number (:draft st))]
          (set! dirty? false)
          (store/store-set! store {:editing? false})
          (if (some? parsed)
            (let [snapped (clamp-and-snap parsed (:min st) (:max st) (:step st))]
              (if (not= snapped (:value st))
                (if-let [accepted (p/-set-value! this parsed details)]
                  (do
                    (set! edit-start-val accepted)
                    (when (not= accepted start-v)
                      (.commit-value! this accepted details)))
                  (store/store-set! store {:draft (format-display (store/store-get store))}))
                (do
                  (store/store-set! store {:draft (format-display st)})
                  (when (not= snapped start-v)
                    (set! edit-start-val snapped)
                    (.commit-value! this snapped details)))))
            (store/store-set! store {:draft (format-display st)}))))))

  (can-dec? [_]
    (let [{:keys [value min disabled? read-only?]} (store/store-get store)
          cur (or (when repeat-state (:last-val repeat-state)) value)]
      (and (not disabled?)
           (not read-only?)
           (or (nil? min) (nil? cur) (> cur min)))))

  (can-inc? [_]
    (let [{:keys [value max disabled? read-only?]} (store/store-get store)
          cur (or (when repeat-state (:last-val repeat-state)) value)]
      (and (not disabled?)
           (not read-only?)
           (or (nil? max) (nil? cur) (< cur max)))))

  p/IValue
  (-value [_]
    (:value (store/store-get store)))

  (-set-value! [_ next-v details]
    (let [{:keys [min max step disabled? read-only?]} (store/store-get store)]
      (when-not (or disabled? read-only?)
        (let [snapped (when (number? next-v) (clamp-and-snap next-v min max step))]
          (when (change-fn :value snapped details)
            (let [cur (store/store-get store)
                  display-v (if (contains? (options-fn) :value) snapped (:value cur))]
              (store/store-set! store {:draft (format-display (assoc cur :value display-v))}))
            snapped)))))

  (-commit-value! [this details]
    (let [st (store/store-get store)]
      (.commit-value! this (:value st) details))))

(def primitive
  (store/define-primitive
    {:name ::number-input
     :controlled #{:value}
     :live #{:editing?}
     :state (fn [opts]
              (let [{:keys [min max step large-step]} (sanitize-num-opts opts)
                    raw (if (contains? opts :value)
                          (:value opts)
                          (:default-value opts (or min 0)))
                    val (when (number? raw) (clamp-and-snap raw min max step))]
                {:value val
                 :draft (math/format-number val (math/decimal-places step))
                 :editing? false
                 :min min
                 :max max
                 :step step
                 :large-step large-step
                 :disabled? (boolean (:disabled? opts))
                 :read-only? (boolean (:read-only? opts))}))
     :sync (fn [state opts]
             (let [{:keys [min max step large-step]} (sanitize-num-opts opts)
                   base {:min min
                         :max max
                         :step step
                         :large-step large-step
                         :disabled? (boolean (:disabled? opts))
                         :read-only? (boolean (:read-only? opts))}]
               (if (contains? opts :value)
                 (let [v (when (number? (:value opts)) (clamp-and-snap (:value opts) min max step))
                       formatted (math/format-number v (math/decimal-places step))]
                   (cond-> (assoc base :value v)
                     (not (:editing? state))
                     (assoc :draft formatted)))
                 (let [cur (:value state)
                       resnapped (when (number? cur) (clamp-and-snap cur min max step))]
                   (cond-> base
                     (not= resnapped cur)
                     (assoc :value resnapped)
                     (and (not (:editing? state))
                          (or (not= resnapped cur)
                              (not= step (:step state))))
                     (assoc :draft (math/format-number resnapped (math/decimal-places step))))))))
     :api (fn [ctx]
            (NumberInputController. ctx))
     :slots
     {:root
      {:attrs (fn [state _]
                (merge
                  {:data-readonly (when (:read-only? state) "")}
                  (store/disabled-attrs (:disabled? state))))}

      :group
      {:role "group"
       :attrs (fn [state _]
                (store/disabled-attrs (:disabled? state)))}

      :input
      {:role "spinbutton"
       :focus :native
       :keys [:ArrowUp :ArrowDown :PageUp :PageDown :Home :End :Enter :Escape]
       :attrs (fn [state _]
                (let [{:keys [value draft min max disabled? read-only?]} state]
                  (merge
                    {:type "text"
                     :inputmode "decimal"
                     :autocomplete "off"
                     :autocorrect "off"
                     :spellcheck "false"
                     :value (or draft "")
                     :disabled (when disabled? true)
                     :readonly (when read-only? true)
                     :aria-valuemin (when (some? min) (str min))
                     :aria-valuemax (when (some? max) (str max))
                     :aria-valuenow (when (some? value) (str value))
                     :aria-readonly (when read-only? "true")}
                    (store/disabled-attrs disabled?))))
       :on {:focus (fn [_ {:keys [api]}]
                     (let [^NumberInputController ctrl api]
                       (.on-focus! ctrl)))
            :input (fn [^js e {:keys [api]}]
                     (let [^NumberInputController ctrl api]
                       (.on-input! ctrl (.. e -target -value))))
            :blur (fn [e {:keys [api]}]
                    (let [^NumberInputController ctrl api]
                      (.commit-draft! ctrl {:reason :blur :event e})))
            :keydown (fn [^js e {:keys [api store]}]
                       (let [{:keys [min max step large-step disabled? read-only?]} (store/store-get store)]
                         (when-not (or disabled? read-only?)
                           (let [^NumberInputController ctrl api
                                 delta (if (.-shiftKey e) large-step step)]
                             (case (.-key e)
                               "ArrowUp"   (do (.preventDefault e)
                                               (.key-step-by! ctrl delta {:reason :arrow-key :event e}))
                               "ArrowDown" (do (.preventDefault e)
                                               (.key-step-by! ctrl (- delta) {:reason :arrow-key :event e}))
                               "PageUp"    (do (.preventDefault e)
                                               (.key-step-by! ctrl large-step {:reason :page-key :event e}))
                               "PageDown"  (do (.preventDefault e)
                                               (.key-step-by! ctrl (- large-step) {:reason :page-key :event e}))
                               "Home"      (when (some? min)
                                             (.preventDefault e)
                                             (.key-step-to! ctrl min {:reason :home-key :event e}))
                               "End"       (when (some? max)
                                             (.preventDefault e)
                                             (.key-step-to! ctrl max {:reason :end-key :event e}))
                               "Enter"     (do (.preventDefault e)
                                               (.commit-draft! ctrl {:reason :enter-key :event e}))
                               "Escape"    (.on-escape! ctrl e)
                               nil)))))
            :keyup (fn [^js e {:keys [api]}]
                     (when (contains? number-nav-keys (.-key e))
                       (let [^NumberInputController ctrl api]
                         (.flush-key-commit! ctrl e))))}}

      :decrement
      {:attrs (fn [state _]
                (let [{:keys [value min disabled? read-only?]} state
                      at-min? (and (some? min) (some? value) (<= value min))
                      dis? (boolean (or disabled? read-only? at-min?))]
                  (merge
                    {:type "button"
                     :tabindex "-1"
                     :aria-label "Decrement"
                     :disabled (when dis? true)}
                    (store/disabled-attrs dis?))))
       :bind (fn [el {:keys [api store]}]
               (let [^NumberInputController ctrl api]
                 (repeat/bind-repeat! el
                   {:disabled? #(not (.can-dec? ctrl))
                    :on-step (fn [e]
                               (let [step (:step (store/store-get store))]
                                 (.repeat-step! ctrl (- step) {:reason :decrement :event e})))
                    :on-done (fn [e]
                               (.repeat-done! ctrl {:reason :decrement-commit :event e}))})))}

      :increment
      {:attrs (fn [state _]
                (let [{:keys [value max disabled? read-only?]} state
                      at-max? (and (some? max) (some? value) (>= value max))
                      dis? (boolean (or disabled? read-only? at-max?))]
                  (merge
                    {:type "button"
                     :tabindex "-1"
                     :aria-label "Increment"
                     :disabled (when dis? true)}
                    (store/disabled-attrs dis?))))
       :bind (fn [el {:keys [api store]}]
               (let [^NumberInputController ctrl api]
                 (repeat/bind-repeat! el
                   {:disabled? #(not (.can-inc? ctrl))
                    :on-step (fn [e]
                               (let [step (:step (store/store-get store))]
                                 (.repeat-step! ctrl step {:reason :increment :event e})))
                    :on-done (fn [e]
                               (.repeat-done! ctrl {:reason :increment-commit :event e}))})))}}}))
