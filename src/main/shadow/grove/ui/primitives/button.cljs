(ns shadow.grove.ui.primitives.button
  "Accessible Action Button primitive (`role=\"button\"` on non-native elements) supporting native
   `<button>`, `<a href>`, async pending state, and `<fieldset disabled>` inheritance.

   Exports: `primitive` (`::button`), `pending?`, `wait-until!`, `set-pending!`.

   Options:
   - Static (`ui/use`): `:id`, `:pending-announcement` (`\"Loading\"`, `\"\"` to silence; announced
     after 1000ms), `:on-action` (fn `[env {:keys [reason source event wait-until!]}]` returning
     optional Promise, or event spec).
   - Synced (`ui/sync!`): `:disabled?` (`false`), `:focusable-when-disabled?` (`false`),
     `:type` (`\"button\"`), `:pending?` (controlled, `false`).

   Slots & Props:
   - `:root` — single slot; sets `role=\"button\"` and Enter/Space activation on non-native elements,
     `aria-busy=\"true\"` when pending, `aria-disabled=\"true\"` when pending or focusable-disabled,
     `data-disabled`, `data-pending`. Part state: `{:disabled? :pending? :error}`.
     No `ui/when-present` slots or CSS custom vars.

   Events: `::button/action` (`{:reason :action :source}`).

   Example:
   ```clojure
   (defc save-btn [disabled?]
     (ref btn (ui/use button/primitive {}))
     (bind {:keys [pending?]} (ui/sync! btn {:disabled? disabled?}))
     (event ::button/action [_ _ ctrl] (button/wait-until! ctrl (save!)))
     (render
       (<< [:button {:ui/part [btn :root]}
            (if pending? \"Saving...\" \"Save\")])))
   ```"
  (:require
    [shadow.cljs.modern :as modern]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.protocols :as p]
    [shadow.grove.ui.store :as store]))

(def default-pending-announcement "Loading")
(def pending-announce-delay-ms 1000)

(defn button-disabled? [state]
  (boolean (or (:disabled? state) (:form-disabled? state))))

(defn thenable? [x]
  (boolean (and x (fn? (.-then ^js x)))))

(modern/defclass ButtonController
  (field env)
  (field store)
  (field options-fn)
  (field emit-event)
  (field run-seq 0)
  (field announce-timer nil)
  (field ^boolean was-pending? false)
  (field ^boolean destroyed? false)

  (constructor [this ctx]
    (let [st (:store ctx)
          on-destroy (:on-destroy ctx)]
      (set! env (:env ctx))
      (set! store st)
      (set! options-fn (:options ctx))
      (set! emit-event (:emit-event ctx))
      (set! run-seq 0)
      (set! announce-timer nil)
      (set! was-pending? (boolean (:pending? (store/store-get st))))
      (set! destroyed? false)
      (let [unsub (store/store-subscribe st
                    (fn [_]
                      (.sync-pending-announcement! this))
                    {})]
        (when was-pending?
          (.schedule-announcement! this))
        (on-destroy
          (fn []
            (set! destroyed? true)
            (set! was-pending? false)
            (.clear-announcement! this)
            (unsub))))))

  Object
  (clear-announcement! [_]
    (when announce-timer
      (js/clearTimeout announce-timer)
      (set! announce-timer nil)))

  (schedule-announcement! [this]
    (.clear-announcement! this)
    (set! announce-timer
      (js/setTimeout
        (fn []
          (set! announce-timer nil)
          (when (and (not destroyed?) (:pending? (store/store-get store)))
            (let [opts (options-fn)
                  msg (if (contains? opts :pending-announcement)
                        (:pending-announcement opts)
                        default-pending-announcement)]
              (when (and (string? msg) (seq msg))
                (dom/announce! msg)))))
        pending-announce-delay-ms)))

  (sync-pending-announcement! [this]
    (let [now? (boolean (:pending? (store/store-get store)))]
      (when (not= now? was-pending?)
        (set! was-pending? now?)
        (if now?
          (.schedule-announcement! this)
          (.clear-announcement! this)))))

  (press! [this ^js event]
    (let [st (store/store-get store)]
      (if (or (button-disabled? st) (:pending? st))
        (do
          (when event (.preventDefault event))
          false)
        (let [opts (options-fn)
              src (dom/source-of event)
              on-act (:on-action opts)]
          (store/store-set! store {:error nil})
          (try
            (cond
              (fn? on-act)
              (let [res (on-act env {:reason :action
                                     :source src
                                     :event event
                                     :wait-until! #(p/-action-wait-until! this %)})]
                (when (thenable? res)
                  (p/-action-wait-until! this res)))

              (and (some? on-act) (fn? emit-event))
              (emit-event on-act {:reason :action :source src} event)

              (fn? emit-event)
              (emit-event {:e ::action :e/bubble? false}
                {:reason :action :source src}
                event))
            true
            (catch :default err
              (store/store-set! store {:error err :pending? false})
              false))))))

  p/IAsyncAction
  (-action-pending? [_]
    (boolean (:pending? (store/store-get store))))

  (-action-set-pending! [_ pending?]
    (store/store-set! store {:pending? (boolean pending?)}))

  (-action-wait-until! [_ promise]
    (when (thenable? promise)
      (let [id (inc run-seq)]
        (set! run-seq id)
        (store/store-set! store {:pending? true :error nil})
        (.then ^js promise
          (fn [_]
            (when (and (not destroyed?) (= id run-seq))
              (store/store-set! store {:pending? false})))
          (fn [err]
            (when (and (not destroyed?) (= id run-seq))
              (store/store-set! store {:pending? false :error err}))))
        true))))

(defn unwrap-button ^ButtonController [ctrl]
  (when ctrl
    (let [inst (if (satisfies? p/IPrimitiveHandle ctrl)
                 (p/-unwrap-instance ctrl)
                 ctrl)
          api (if (or (instance? store/Instance inst) (map? inst))
                (:api inst)
                inst)]
      (when (satisfies? p/IAsyncAction api)
        api))))

(defn pending?
  "Returns true while a button primitive handle is awaiting an async action."
  [ctrl]
  (boolean (when-let [api (unwrap-button ctrl)] (p/-action-pending? api))))

(defn wait-until!
  "Tracks `promise` on a button primitive handle, keeping it pending (`data-pending`,
   `aria-busy=\"true\"`, `aria-disabled=\"true\"`) until `promise` settles."
  [ctrl promise]
  (when-let [api (unwrap-button ctrl)]
    (p/-action-wait-until! api promise)))

(defn set-pending!
  "Imperatively sets pending state on a button primitive handle."
  [ctrl v]
  (when-let [api (unwrap-button ctrl)]
    (p/-action-set-pending! api v)))

(def primitive
  (store/define-primitive
    {:name ::button
     :controlled #{:pending?}
     :state (fn [opts]
              {:disabled? (boolean (:disabled? opts))
               :form-disabled? false
               :focusable-when-disabled? (boolean (:focusable-when-disabled? opts))
               :type (or (:type opts) "button")
               :element :unknown
               :pending? (boolean (:pending? opts))
               :error nil})
     :sync (fn [_state opts]
             (cond-> {:disabled? (boolean (:disabled? opts))
                      :focusable-when-disabled? (boolean (:focusable-when-disabled? opts))
                      :type (or (:type opts) "button")}
               (contains? opts :pending?) (assoc :pending? (boolean (:pending? opts)))))
     :api (fn [ctx]
            (ButtonController. ctx))
     :slots
     {:root
      {:role (fn [state _]
               (when (= :other (:element state))
                 "button"))
       :roles ["button"]
       :focus :tab-stop
       :state (fn [state _]
                {:disabled? (button-disabled? state)
                 :pending? (boolean (:pending? state))
                 :error (:error state)})
       :attrs (fn [state _]
                (let [dis? (button-disabled? state)
                      pend? (boolean (:pending? state))]
                  (cond-> (merge
                            (dom/button-element-attrs (:element state)
                              {:type (:type state)
                               :disabled? dis?
                               :focusable? (:focusable-when-disabled? state)})
                            {:aria-busy (when pend? "true")
                             :data-disabled (when dis? "")
                             :data-pending (when pend? "")})
                    (and pend? (not dis?))
                    (assoc :aria-disabled "true"))))
       :press (fn [{:keys [api]} event]
                (.press! ^ButtonController api event))
       :on {:click (fn [^js event {:keys [store]}]
                     (let [st (store/store-get store)]
                       (when (or (button-disabled? st) (:pending? st))
                         (.preventDefault event))))
            :keydown (fn [^js event {:keys [el store]}]
                       (let [st (store/store-get store)]
                         (if (or (button-disabled? st) (:pending? st))
                           (when (or (= "Enter" (.-key event)) (= " " (.-key event)))
                             (.preventDefault event))
                           (dom/button-keydown! event el))))
            :keyup (fn [event {:keys [el store]}]
                     (let [st (store/store-get store)]
                       (when-not (or (button-disabled? st) (:pending? st))
                         (dom/button-keyup! event el))))}
       :bind (fn [el {:keys [store]}]
               (store/store-set! store {:element (dom/button-element el)})
               (dom/watch-form-disabled! el store))}}}))
