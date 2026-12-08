(ns shadow.grove.ui.primitives.collapsible
  "Accessible Collapsible disclosure and single/multi-panel Accordion (`role=\"region\"`)
   primitives with `aria-expanded` / `aria-controls` wiring and WAAPI panel transitions.

   Exports: `primitive` (`::collapsible`), `accordion-primitive` (`::accordion`).

   Options:
   - `primitive` static (`ui/use`): `:id`, `:default-open?` (`false`), `:on-open-change`.
   - `primitive` synced (`ui/sync!`): `:open?` (controlled), `:disabled?` (`false`).
   - `accordion-primitive` static (`ui/use`): `:id`, `:default-value` (`#{}`),
     `:on-value-change`, `:on-value-commit`.
   - `accordion-primitive` synced (`ui/sync!`): `:value` (controlled set/coll/scalar),
     `:multiple?` (`false`), `:collapsible?` (`true`), `:disabled?` (`false`).

   Slots & Props:
   - `primitive`:
     - `:root` — `data-open`/`data-closed`, `data-disabled`.
     - `:trigger` — `aria-expanded`, `aria-controls`, `data-open`/`data-closed`, `data-disabled`.
     - `:panel` (`ui/when-present`, part prop `:keep-mounted?`) — `hidden`, `data-open`/`data-closed`,
       `data-starting-style`/`data-ending-style`, CSS vars `--panel-height`, `--panel-width`.
   - `accordion-primitive`:
     - `:root` — `data-disabled`.
     - `:item` (keyed `:value`/`:id`/`:index`, part prop `:disabled?`) — `data-open`/`data-closed`, `data-disabled`.
     - `:trigger` (keyed `:value`/`:id`/`:index`, part prop `:disabled?`) — `aria-expanded`,
       `aria-controls`, `aria-disabled`, `data-open`/`data-closed`, `data-disabled`.
     - `:panel` (`ui/when-present`, keyed `:value`/`:id`/`:index`, part prop `:keep-mounted?`) —
       `role=\"region\"`, `aria-labelledby`, `hidden`, `data-open`/`data-closed`,
       `data-starting-style`/`data-ending-style`, CSS vars `--panel-height`, `--panel-width`.

   Events: `::collapsible/open-change` (`primitive`), `::collapsible/value-change` and
   `::collapsible/value-commit` (`accordion-primitive`), all with `{:value :reason :source}`.

   Example:
   ```clojure
   (defc faq-item [title body]
     (ref c (ui/use collapsible/primitive {:default-open? false}))
     (render
       (<< [:div {:ui/part [c :root]}
            [:button {:ui/part [c :trigger]} title]
            (ui/when-present [c :panel]
              (<< [:div {:ui/part [c :panel]} body]))])))
   ```"
  (:require
    [shadow.cljs.modern :as modern]
    [shadow.grove.ui.behavior.layers :as layers]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.protocols :as p]
    [shadow.grove.ui.store :as store]))

;; ============================================================================
;; 1. Single Collapsible / Disclosure
;; ============================================================================

(modern/defclass CollapsibleController
  (field store)
  (field change-fn)
  (field element-fn)
  (field ^boolean was-open? false)
  (field ^boolean had-transition? false)
  (field last-trigger-key nil)
  (field last-trigger-el nil)

  (constructor [this ctx]
    (let [st (:store ctx)
          el-fn (:element ctx)
          on-destroy (:on-destroy ctx)]
      (set! store st)
      (set! change-fn (:change ctx))
      (set! element-fn el-fn)
      (set! was-open? (boolean (:open? (store/store-get st))))
      (set! had-transition? false)
      (let [unsub (store/store-subscribe st
                    (fn [{:keys [next]}]
                      (let [open? (boolean (:open? next))]
                        (when (not= open? was-open?)
                          (set! was-open? open?)
                          (set! had-transition? true)
                          (if open?
                            (store/store-set! st {:mounted? true})
                            (.return-focus-if-inside! this)))))
                    {})]
        (on-destroy unsub))))

  Object
  (record-trigger! [_ trig-key ^js trig-el]
    (set! last-trigger-key trig-key)
    (set! last-trigger-el trig-el))

  (should-animate-initial? [_]
    had-transition?)

  (trigger-el [_]
    (let [candidates [(when (some? last-trigger-key)
                        (element-fn :trigger last-trigger-key))
                      last-trigger-el
                      (element-fn :trigger)]]
      (some #(when (dom/el-usable? %) %) candidates)))

  (return-focus-if-inside! [this]
    (when-let [^js panel-el (element-fn :panel)]
      (when (dom/composed-contains? panel-el (dom/active-element))
        (when-let [^js trig (.trigger-el this)]
          (dom/restore-focus! trig)))))

  (set-open! [_ next-v details]
    (when-not (:disabled? (store/store-get store))
      (change-fn :open? (boolean next-v) details)))

  (mark-exited! [_]
    (when-not (:open? (store/store-get store))
      (store/store-set! store {:mounted? false})))

  p/IOverlay
  (-open? [_]
    (boolean (:open? (store/store-get store))))
  (-open! [this opts]
    (.set-open! this true (or opts {:reason :imperative})))
  (-close! [this opts]
    (.set-open! this false (or opts {:reason :imperative})))
  (-toggle! [this opts]
    (.set-open! this (not (:open? (store/store-get store))) (or opts {:reason :imperative})))

  p/IToggle
  (-checked? [_]
    (boolean (:open? (store/store-get store))))
  (-set-checked! [this next-v details]
    (.set-open! this next-v details))
  (-toggle-checked! [this details]
    (.set-open! this (not (:open? (store/store-get store))) details)))

(def primitive
  (store/define-primitive
    {:name ::collapsible
     :controlled #{:open?}
     :state (fn [opts]
              (let [open? (boolean (if (contains? opts :open?)
                                     (:open? opts)
                                     (:default-open? opts false)))]
                {:open? open?
                 :mounted? open?
                 :disabled? (boolean (:disabled? opts))}))
     :sync (fn [state opts]
             (let [next-open? (if (contains? opts :open?)
                                (boolean (:open? opts))
                                (:open? state))]
               (cond-> {:disabled? (boolean (:disabled? opts))}
                 (contains? opts :open?) (assoc :open? next-open?)
                 (and next-open? (not (:mounted? state))) (assoc :mounted? true))))
     :api (fn [ctx]
            (CollapsibleController. ctx))
     :slots
     {:root
      {:attrs (fn [state _]
                (merge
                  (store/open-attrs (:open? state))
                  (store/disabled-attrs (:disabled? state))))}

      :trigger
      {:state (fn [state _]
                {:open? (:open? state)
                 :disabled? (:disabled? state)})
       :attrs (fn [state {:keys [id]}]
                (let [{:keys [open? mounted? disabled?]} state]
                  (merge
                    {:type "button"
                     :aria-expanded (if open? "true" "false")
                     :aria-controls (when mounted? (str id "-panel"))
                     :disabled (when disabled? true)}
                    (store/open-attrs open?)
                    (store/disabled-attrs disabled?))))
       :press (fn [{:keys [api key el]} event]
                (let [^CollapsibleController ctrl api]
                  (.record-trigger! ctrl key el)
                  (p/-toggle! api {:reason :trigger-press :event event})))}

      :panel
      {:present (fn [state {:keys [props]}]
                  (boolean (or (:mounted? state) (:keep-mounted? props))))
       :state (fn [state _]
                {:open? (:open? state)
                 :mounted? (:mounted? state)})
       :attrs (fn [state {:keys [id]}]
                (merge
                  {:id (str id "-panel")
                   :hidden (when-not (:mounted? state) true)}
                  (store/open-attrs (:open? state))))
       :bind (fn [el {:keys [api store]}]
               (let [^CollapsibleController ctrl api]
                 (layers/bind-panel! el
                   {:open? (fn [] (:open? (store/store-get store)))
                    :exiting? (fn [] (and (not (:open? (store/store-get store)))
                                          (:mounted? (store/store-get store))))
                    :animate-initial? (fn [] (.should-animate-initial? ctrl))
                    :subscribe-fn (fn [cb]
                                    (store/store-subscribe store
                                      (fn [{:keys [live-only?]}]
                                        (when-not live-only? (cb)))
                                      {}))
                    :on-exited #(.mark-exited! ctrl)})))}}}))

;; ============================================================================
;; 2. Keyed Accordion (Single or Multiple Open Panels)
;; ============================================================================

(defn normalize-open-set [v]
  (cond
    (nil? v) #{}
    (set? v) v
    (coll? v) (set v)
    :else #{v}))

(modern/defclass AccordionController
  (field store)
  (field change-fn)
  (field commit-fn)
  (field element-fn)
  (field prev-open #{})
  (field initial-open #{})

  (constructor [this ctx]
    (let [st (:store ctx)
          init-open (:value (store/store-get st))
          on-destroy (:on-destroy ctx)]
      (set! store st)
      (set! change-fn (:change ctx))
      (set! commit-fn (:commit ctx))
      (set! element-fn (:element ctx))
      (set! prev-open init-open)
      (set! initial-open init-open)
      (let [unsub (store/store-subscribe st
                    (fn [{:keys [next]}]
                      (let [next-open (:value next)
                            missing (remove (:mounted next) next-open)]
                        (when (not= next-open prev-open)
                          (let [closed (into [] (remove next-open) prev-open)]
                            (set! prev-open next-open)
                            (when (seq closed)
                              (set! initial-open (reduce disj initial-open closed))
                              (doseq [k closed]
                                (.return-focus-if-inside! this k)))))
                        (when (seq missing)
                          (store/store-set! st {:mounted (into (:mounted next) missing)}))))
                    {})]
        (on-destroy unsub))))

  Object
  (should-animate-initial? [_ k]
    (not (contains? initial-open k)))

  (return-focus-if-inside! [_ k]
    (when-let [^js panel-el (element-fn :panel k)]
      (when (dom/composed-contains? panel-el (dom/active-element))
        (when-let [^js trig-el (element-fn :trigger k)]
          (when (dom/el-usable? trig-el)
            (dom/restore-focus! trig-el))))))

  (toggle-item! [_ k details]
    (let [{:keys [value multiple? collapsible? disabled?]} (store/store-get store)]
      (when-not disabled?
        (let [is-open? (contains? value k)
              next-set (cond
                         (and is-open? (or multiple? collapsible? (> (count value) 1)))
                         (disj value k)

                         is-open?
                         value

                         multiple?
                         (conj value k)

                         :else
                         #{k})]
          (change-fn :value next-set details)))))

  (mark-exited! [_ k]
    (let [{:keys [value mounted]} (store/store-get store)]
      (when (and (not (contains? value k)) (contains? mounted k))
        (store/store-set! store {:mounted (disj mounted k)}))))

  p/IValue
  (-value [_]
    (:value (store/store-get store)))

  (-set-value! [_ next-v details]
    (when-not (:disabled? (store/store-get store))
      (change-fn :value (normalize-open-set next-v) details)))

  (-commit-value! [_ details]
    (let [st (store/store-get store)]
      (when-not (:disabled? st)
        (commit-fn :value (:value st) details)))))

(def accordion-primitive
  (store/define-primitive
    {:name ::accordion
     :controlled #{:value}
     :state (fn [opts]
              (let [open-set (normalize-open-set
                               (if (contains? opts :value)
                                 (:value opts)
                                 (:default-value opts)))]
                {:value open-set
                 :mounted open-set
                 :multiple? (boolean (:multiple? opts))
                 :collapsible? (if (contains? opts :collapsible?) (boolean (:collapsible? opts)) true)
                 :disabled? (boolean (:disabled? opts))}))
     :sync (fn [state opts]
             (let [next-open (if (contains? opts :value)
                               (normalize-open-set (:value opts))
                               (:value state))]
               (cond-> {:multiple? (boolean (:multiple? opts))
                        :collapsible? (if (contains? opts :collapsible?) (boolean (:collapsible? opts)) true)
                        :disabled? (boolean (:disabled? opts))}
                 (contains? opts :value)
                 (assoc :value next-open :mounted (into (:mounted state) next-open)))))
     :api (fn [ctx]
            (AccordionController. ctx))
     :slots
     {:root
      {:attrs (fn [state _]
                (store/disabled-attrs (:disabled? state)))}

      :item
      {:selects {:value (fn [{:keys [key]}] [key])}
       :attrs (fn [state {:keys [key props]}]
                (let [open? (contains? (:value state) key)
                      disabled? (boolean (or (:disabled? state) (:disabled? props)))]
                  (merge (store/open-attrs open?) (store/disabled-attrs disabled?))))}

      :trigger
      {:selects {:value (fn [{:keys [key]}] [key])
                 :mounted (fn [{:keys [key]}] [key])}
       :state (fn [state {:keys [key props]}]
                {:open? (contains? (:value state) key)
                 :disabled? (boolean (or (:disabled? state) (:disabled? props)))})
       :attrs (fn [state {:keys [id key props]}]
                (let [open? (contains? (:value state) key)
                      mounted? (contains? (:mounted state) key)
                      disabled? (boolean (or (:disabled? state) (:disabled? props)))
                      locked-open? (and open?
                                        (not (:multiple? state))
                                        (not (:collapsible? state))
                                        (<= (count (:value state)) 1))]
                  (merge
                    (store/open-attrs open?)
                    (store/disabled-attrs disabled?)
                    {:type "button"
                     :id (str id "-trig-" (store/id-part key))
                     :aria-expanded (if open? "true" "false")
                     :aria-controls (when mounted? (str id "-panel-" (store/id-part key)))
                     :aria-disabled (when (or disabled? locked-open?) "true")
                     :disabled (when disabled? true)})))
       :press (fn [{:keys [api key props store]} event]
                (when-not (or (:disabled? (store/store-get store)) (:disabled? props))
                  (let [^AccordionController ctrl api]
                    (.toggle-item! ctrl key {:reason :trigger-press :event event}))))}

      :panel
      {:role "region"
       :selects {:value (fn [{:keys [key]}] [key])
                 :mounted (fn [{:keys [key]}] [key])}
       :present (fn [state {:keys [key props]}]
                  (boolean (or (contains? (:mounted state) key) (:keep-mounted? props))))
       :attrs (fn [state {:keys [id key]}]
                (let [open? (contains? (:value state) key)
                      mounted? (contains? (:mounted state) key)]
                  (merge
                    {:id (str id "-panel-" (store/id-part key))
                     :aria-labelledby (str id "-trig-" (store/id-part key))
                     :hidden (when-not mounted? true)}
                    (store/open-attrs open?))))
       :bind (fn [el {:keys [api key store]}]
               (let [^AccordionController ctrl api]
                 (layers/bind-panel! el
                   {:open? (fn [] (contains? (:value (store/store-get store)) key))
                    :exiting? (fn []
                                (let [st (store/store-get store)]
                                  (and (not (contains? (:value st) key))
                                       (contains? (:mounted st) key))))
                    :animate-initial? (fn [] (.should-animate-initial? ctrl key))
                    :subscribe-fn (fn [cb]
                                    (store/store-subscribe store
                                      (fn [{:keys [live-only?]}]
                                        (when-not live-only? (cb)))
                                      {:value [key] :mounted [key]}))
                    :on-exited #(.mark-exited! ctrl key)})))}}}))
