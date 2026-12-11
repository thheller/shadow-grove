(ns shadow.grove.ui.primitives.listbox
  "Accessible standalone Listbox primitive (`role=\"listbox\"` / `role=\"option\"`) supporting
   virtual (`aria-activedescendant`) or roving focus, single/multi-select, and typeahead.

   Exports: `primitive` (`::listbox`).

   Options:
   - Static (`ui/use`): `:id`, `:default-value` (`nil`, or `[]` when `:multiple?`),
     `:on-value-change`, `:on-value-commit`.
   - Synced (`ui/sync!`): `:value` (controlled), `:multiple?` (`false`), `:activation` (`:manual`
     | `:automatic`), `:deselectable?` (`false`), `:orientation` (`:vertical` | `:horizontal`),
     `:virtual-focus?` (`true`), `:disabled?` (`false`), `:read-only?` (`false`),
     `:required?` (`false`), plus dynamic `:loop?` (`true`).

   Slots & Props (no CSS custom vars):
   - `:root` — `role=\"listbox\"`, `aria-multiselectable`, `aria-orientation`, `aria-readonly`,
     `aria-required`, `aria-activedescendant` (when `:virtual-focus?`), `data-orientation`,
     `data-readonly`, `data-required`, `data-disabled`.
   - `:item` (keyed `:value`/`:id`/`:index`, part props `:label`, `:disabled?`) — `role=\"option\"`,
     `aria-selected`, `data-selected`, `data-highlighted`, `data-disabled`, `tabindex`.
   - `:item-indicator` (`ui/when-present`, keyed `:value`/`:id`/`:index`, part prop `:keep-mounted?`)
     — `aria-hidden=\"true\"`, `data-selected`.
   - `:group` (keyed `:value`/`:id`/`:index`) — `role=\"group\"`, `aria-labelledby`.
   - `:group-label` (keyed `:value`/`:id`/`:index`) — `id` referenced by matching `:group`.
   - `:separator` — `role=\"none\"`, `aria-hidden=\"true\"`.

   Events: `::listbox/value-change`, `::listbox/value-commit` (`{:value :reason :source}`).

   Example:
   ```clojure
   (defc tag-list [value]
     (ref lb (ui/use listbox/primitive {:multiple? true}))
     (hook (ui/sync! lb {:value value}))
     (render
       (<< [:ul {:ui/part [lb :root]}
            [:li {:ui/part [lb :item {:value :a}]} \"Alpha\"
             (ui/when-present [lb :item-indicator {:value :a}]
               (<< [:span {:ui/part [lb :item-indicator {:value :a}]} \"✓\"]))]
            [:li {:ui/part [lb :item {:value :b}]} \"Beta\"]])))
   ```"
  (:require
    [shadow.cljs.modern :as modern]
    [shadow.grove.ui.behavior.listbox :as listbox]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.math :as math]
    [shadow.grove.ui.protocols :as p]
    [shadow.grove.ui.store :as store]))

(modern/defclass ListboxRootController
  (field store)
  (field options-fn)
  (field change-fn)
  (field commit-fn)
  (field element-fn)
  (field listbox)
  (field selection)
  (field typeahead)
  (field ^boolean focus-inside? false)
  (field remembered nil)
  (field ^boolean check-queued? false)
  (field ^boolean destroyed? false)

  (constructor [this ctx]
    (let [st (:store ctx)
          opt-fn (:options ctx)
          el-fn (:element ctx)
          on-destroy (:on-destroy ctx)
          lb (listbox/create-listbox ctx
               {:slot :item
                :key :highlighted
                :focus (fn [] (if (:virtual-focus? (store/store-get st)) :virtual :real))
                :loop? (fn [] (if (contains? (opt-fn) :loop?)
                                (boolean (:loop? (opt-fn)))
                                true))
                :query (constantly "")
                :filter (constantly :none)})
          sel (listbox/create-selection ctx
                {:key :value
                 :multiple? (fn [] (:multiple? (store/store-get st)))
                 :order (fn [] (p/-listbox-order lb))
                 :selectable? (fn [k]
                                (if (:disabled? (store/store-get st))
                                  false
                                  (let [all-items (dom/elements-in-order ctx :item)]
                                    (if (empty? all-items)
                                      true
                                      (boolean
                                        (some (fn [entry]
                                                (when (= (:key entry) k)
                                                  (not (get-in entry [:props :disabled?]))))
                                              all-items))))))})
          ta (listbox/create-typeahead 500)]
      (set! store st)
      (set! options-fn opt-fn)
      (set! change-fn (:change ctx))
      (set! commit-fn (:commit ctx))
      (set! element-fn el-fn)
      (set! listbox lb)
      (set! selection sel)
      (set! typeahead ta)
      (set! focus-inside? false)
      (set! remembered nil)
      (set! check-queued? false)
      (set! destroyed? false)
      (let [unsub (store/store-subscribe st
                    (fn [{:keys [changed next]}]
                      (when (contains? changed :highlighted)
                        (let [h (:highlighted next)]
                          (when (some? h)
                            (set! remembered h)
                            (when (not= h (:stop next))
                              (store/store-set! st {:stop h})))))
                      (when (contains? changed :value)
                        (when-not focus-inside?
                          (set! remembered nil))
                        (.queue-check! this)))
                    {})]
        (on-destroy
          (fn []
            (set! destroyed? true)
            (.reset-buf! ta)
            (unsub))))))

  Object
  (compute-stop [this]
    (let [all (p/-visible-items listbox)
          enabled (p/-enabled-items listbox)
          st (store/store-get store)]
      (or (when (and (some? remembered) (some #(= (:key %) remembered) enabled))
            remembered)
          (some #(when (p/-selected? selection st (:key %)) (:key %)) enabled)
          (:key (first enabled))
          (:key (first all)))))

  (check-stop! [this]
    (set! check-queued? false)
    (when-not destroyed?
      (let [next-stop (.compute-stop this)]
        (when (not= next-stop (:stop (store/store-get store)))
          (store/store-set! store {:stop next-stop})))))

  (queue-check! [this]
    (when (and (not destroyed?) (not check-queued?))
      (set! check-queued? true)
      (js/queueMicrotask #(.check-stop! this))))

  (can-edit? [_]
    (let [st (store/store-get store)]
      (and (not (:disabled? st)) (not (:read-only? st)))))

  (focus-stop! [this]
    (set! focus-inside? true)
    (let [st (store/store-get store)
          k (or (:stop st) (.compute-stop this))]
      (if (:virtual-focus? st)
        (do
          (when-let [^js root (element-fn :root)]
            (when-not (identical? (dom/active-element) root)
              (dom/move-focus! root {:prevent-scroll? true})))
          (when (and (some? k) (nil? (:highlighted st)))
            (set! remembered k)
            (store/store-set! store {:stop k})
            (p/-highlight! listbox k)))
        (when (some? k)
          (when-let [^js el (element-fn :item k)]
            (dom/move-focus! el {:prevent-scroll? true}))))))

  (on-item-focusin! [_ k]
    (set! focus-inside? true)
    (set! remembered k)
    (store/store-set! store {:highlighted k :stop k}))

  (on-root-focusout! [_]
    (let [^js root (element-fn :root)]
      (js/queueMicrotask
        (fn []
          (when (and (not destroyed?) root (.-isConnected root))
            (when-not (dom/composed-contains? root (dom/active-element))
              (set! focus-inside? false)
              (p/-highlight! listbox nil)))))))

  (choose-item! [this k details]
    (when (.can-edit? this)
      (let [st (store/store-get store)]
        (if (and (not (:multiple? st))
                 (:deselectable? st)
                 (p/-selected? selection st k)
                 (= :item-press (:reason details)))
          (p/-toggle-select! selection k details)
          (p/-choose! selection k details)))))

  (press-item! [this k ^js event]
    (let [st (store/store-get store)]
      (when-not (:disabled? st)
        (if (:virtual-focus? st)
          (do
            (.focus-stop! this)
            (p/-highlight! listbox k))
          (when-let [^js el (element-fn :item k)]
            (when-not (identical? (dom/active-element) el)
              (dom/move-focus! el {:prevent-scroll? true}))))
        (when (.can-edit? this)
          (let [details {:reason :item-press :event event}
                shift? (boolean (and event (.-shiftKey event)))
                mod? (boolean (and event (or (.-ctrlKey event) (.-metaKey event))))]
            (cond
              (not (:multiple? st))
              (.choose-item! this k details)

              shift?
              (p/-extend-select! selection k (assoc details :additive? (or (= :manual (:activation st)) mod?)))

              (or (= :manual (:activation st)) mod?)
              (p/-toggle-select! selection k details)

              :else
              (p/-choose! selection k details)))))))

  (step-key [this step loop-override?]
    (let [items (p/-enabled-items listbox)
          n (count items)]
      (when (pos? n)
        (let [st (store/store-get store)
              cur (or (:highlighted st) (:stop st))
              cur-idx (loop [i 0]
                        (cond
                          (= i n) -1
                          (= cur (:key (nth items i))) i
                          :else (recur (inc i))))
              loop? (if (some? loop-override?)
                      loop-override?
                      (if (contains? (options-fn) :loop?)
                        (boolean (:loop? (options-fn)))
                        true))
              next-idx (cond
                         (= step :first) 0
                         (= step :last) (dec n)
                         (= cur-idx -1) (if (and (number? step) (neg? step)) (dec n) 0)
                         :else (math/move-index cur-idx step n loop?))]
          (when (some? next-idx)
            (:key (nth items next-idx)))))))

  (navigate! [this ^js event step cur]
    (let [st (store/store-get store)
          extending? (and (.-shiftKey event) (:multiple? st))
          next-k (.step-key this step (when extending? false))]
      (when (some? next-k)
        (.preventDefault event)
        (when (not= next-k cur)
          (p/-highlight! listbox next-k))
        (when (.can-edit? this)
          (let [mod? (or (.-ctrlKey event) (.-metaKey event))
                why {:reason :list-navigation :event event}]
            (cond
              extending?
              (p/-extend-select! selection next-k
                (assoc why
                  :from cur
                  :additive? (or (= :manual (:activation st)) mod?)))

              (and (= :automatic (:activation st)) (not mod?))
              (p/-choose! selection next-k why)))))))

  (activate-key! [this ^js event cur]
    (when (some? cur)
      (.preventDefault event)
      (let [^js el (element-fn :item cur)]
        (if (and (= "Enter" (.-key event)) el (.matches el "a[href]"))
          (.click el)
          (when (.can-edit? this)
            (let [st (store/store-get store)
                  why {:reason :item-press :event event}
                  mod? (or (.-ctrlKey event) (.-metaKey event))]
              (cond
                (not (:multiple? st))
                (.choose-item! this cur why)

                (.-shiftKey event)
                (p/-extend-select! selection cur
                  (assoc why :additive? (or (= :manual (:activation st)) mod?)))

                (or (= :manual (:activation st)) mod?)
                (p/-toggle-select! selection cur why)

                :else
                (p/-choose! selection cur why))))))))

  (handle-typeahead! [this ^js event cur]
    (let [items (p/-enabled-items listbox)
          labels (mapv listbox/item-label items)
          cur-idx (or (some (fn [[i item]] (when (= cur (:key item)) i))
                        (map-indexed vector items))
                      -1)
          hit (.search typeahead (.-key event) labels cur-idx)]
      (when (>= hit 0)
        (.preventDefault event)
        (let [hit-k (:key (nth items hit))
              st (store/store-get store)]
          (p/-highlight! listbox hit-k)
          (when (and (= :automatic (:activation st)) (.can-edit? this))
            (p/-choose! selection hit-k {:reason :list-navigation :event event})))
        true)))

  (handle-keydown! [this ^js event ^js root]
    (let [st (store/store-get store)]
      (when-not (or (:disabled? st)
                    (.-defaultPrevented event)
                    (.-altKey event)
                    (dom/is-composing? event))
        (let [k (.-key event)
              mod? (or (.-ctrlKey event) (.-metaKey event))
              cur (or (:highlighted st) (:stop st))
              step (math/step-for k (:orientation st) (dom/is-rtl? root))]
          (cond
            (and mod? (= "a" (.toLowerCase k)) (not (.-shiftKey event)))
            (when (:multiple? st)
              (.preventDefault event)
              (when (.can-edit? this)
                (p/-toggle-all! selection {:reason :list-navigation :event event})))

            (some? step)
            (.navigate! this event step cur)

            (= "PageDown" k)
            (.navigate! this event 10 cur)

            (= "PageUp" k)
            (.navigate! this event -10 cur)

            (and (= " " k) (.active? ^listbox/Typeahead typeahead))
            (when-not (.handle-typeahead! this event cur)
              (.reset-buf! ^listbox/Typeahead typeahead)
              (.activate-key! this event cur))

            (or (= " " k) (= "Enter" k))
            (.activate-key! this event cur)

            (and (listbox/typeahead-key? event) (not mod?))
            (.handle-typeahead! this event cur))))))

  p/IValue
  (-value [_]
    (:value (store/store-get store)))

  (-set-value! [this next-v details]
    (when (.can-edit? this)
      (change-fn :value next-v details)))

  (-commit-value! [this details]
    (when (.can-edit? this)
      (commit-fn :value (:value (store/store-get store)) details)))

  p/IListbox
  (-option-id [_ item-key] (p/-option-id listbox item-key))
  (-active-id [_ state]
    (when (:virtual-focus? state)
      (p/-active-id listbox state)))
  (-highlighted [_ state] (p/-highlighted listbox state))
  (-highlight! [_ item-key] (p/-highlight! listbox item-key))
  (-move! [_ step] (p/-move! listbox step))
  (-visible-items [_] (p/-visible-items listbox))
  (-enabled-items [_] (p/-enabled-items listbox))
  (-matches-part? [_ entry] (p/-matches-part? listbox entry))
  (-listbox-order [_] (p/-listbox-order listbox))
  (-reset-typeahead! [_] (.reset-buf! ^listbox/Typeahead typeahead))
  (-listbox-keydown [this event _opts] (.handle-keydown! this event (element-fn :root)))

  p/ISelection
  (-selected? [_ state item-key] (p/-selected? selection state item-key))
  (-choose! [_ item-key details] (p/-choose! selection item-key details))
  (-toggle-select! [_ item-key details] (p/-toggle-select! selection item-key details))
  (-extend-select! [_ to-key details] (p/-extend-select! selection to-key details))
  (-toggle-all! [_ details] (p/-toggle-all! selection details))
  (-reset-anchor! [_] (p/-reset-anchor! selection)))

(def primitive
  (store/define-primitive
    {:name ::listbox
     :controlled #{:value}
     :live #{:highlighted :stop}
     :state (fn [opts]
              (let [multiple? (boolean (:multiple? opts))
                    init-val (if (contains? opts :value)
                               (:value opts)
                               (if (contains? opts :default-value)
                                 (:default-value opts)
                                 (if multiple? [] nil)))]
                {:value init-val
                 :highlighted nil
                 :stop nil
                 :multiple? multiple?
                 :activation (or (:activation opts) :manual)
                 :deselectable? (boolean (:deselectable? opts))
                 :orientation (or (:orientation opts) :vertical)
                 :virtual-focus? (if (contains? opts :virtual-focus?)
                                   (boolean (:virtual-focus? opts))
                                   true)
                 :disabled? (boolean (:disabled? opts))
                 :read-only? (boolean (:read-only? opts))
                 :required? (boolean (:required? opts))}))
     :sync (fn [_state opts]
             (cond-> {:multiple? (boolean (:multiple? opts))
                      :activation (or (:activation opts) :manual)
                      :deselectable? (boolean (:deselectable? opts))
                      :orientation (or (:orientation opts) :vertical)
                      :virtual-focus? (if (contains? opts :virtual-focus?)
                                        (boolean (:virtual-focus? opts))
                                        true)
                      :disabled? (boolean (:disabled? opts))
                      :read-only? (boolean (:read-only? opts))
                      :required? (boolean (:required? opts))}
               (contains? opts :value) (assoc :value (:value opts))))
     :api (fn [ctx]
            (ListboxRootController. ctx))
     :slots
     {:root
      {:role "listbox"
       :keys [:ArrowDown :ArrowUp :ArrowLeft :ArrowRight :Home :End :PageUp :PageDown :Enter :Space]
       :state (fn [state _]
                {:value (:value state)
                 :multiple? (:multiple? state)
                 :orientation (:orientation state)
                 :disabled? (:disabled? state)
                 :read-only? (:read-only? state)
                 :required? (:required? state)})
       :attrs (fn [state {:keys [id]}]
                (let [{:keys [multiple? orientation disabled? read-only? required? virtual-focus?]} state]
                  (merge
                    {:id (str id "-listbox")
                     :tabindex (if (and virtual-focus? (not disabled?)) "0" "-1")
                     :aria-multiselectable (when multiple? "true")
                     :aria-orientation (name orientation)
                     :aria-readonly (when read-only? "true")
                     :aria-required (when required? "true")
                     :data-orientation (name orientation)
                     :data-readonly (when read-only? "")
                     :data-required (when required? "")}
                    (store/disabled-attrs disabled?))))
       :live (fn [state {:keys [api]}]
               {:aria-activedescendant (p/-active-id api state)})
       :on {:keydown (fn [e {:keys [api el]}]
                       (.handle-keydown! ^ListboxRootController api e el))
            :focusin (fn [^js e {:keys [api el]}]
                       (when (identical? (.-target e) el)
                         (.focus-stop! ^ListboxRootController api)))
            :focusout (fn [^js e {:keys [api el]}]
                        (when-not (dom/composed-contains? el (.-relatedTarget e))
                          (.on-root-focusout! ^ListboxRootController api)))}
       :bind (fn [el _]
               (dom/track-inline-modality! el))}

      :item
      {:role "option"
       :focus (fn [state _] (if (:virtual-focus? state) :active-descendant :roving))
       :selects {:value (fn [{:keys [key]}] [key])
                 :highlighted (fn [{:keys [key]}] [key])
                 :stop (fn [{:keys [key]}] [key nil])}
       :state (fn [state {:keys [key props api]}]
                {:selected? (p/-selected? api state key)
                 :highlighted? (= (:highlighted state) key)
                 :disabled? (boolean (or (:disabled? state) (:disabled? props)))})
       :attrs (fn [state {:keys [key props api]}]
                (let [selected? (p/-selected? api state key)
                      disabled? (boolean (or (:disabled? state) (:disabled? props)))]
                  (merge
                    {:id (p/-option-id api key)
                     :aria-selected (if selected? "true" "false")
                     :data-selected (when selected? "")}
                    (store/disabled-attrs disabled?))))
       :live (fn [state {:keys [key props api]}]
               (let [disabled? (boolean (or (:disabled? state) (:disabled? props)))
                     vf? (:virtual-focus? state)
                     stop (or (:stop state)
                              (when-not vf?
                                (.compute-stop ^ListboxRootController api)))]
                 {:tabindex (cond
                              vf? "-1"
                              (:disabled? state) nil
                              (= stop key) "0"
                              :else "-1")
                  :data-highlighted (when (= (:highlighted state) key) "")}))
       :on {:focusin (fn [_ {:keys [api key]}]
                       (.on-item-focusin! ^ListboxRootController api key))
            :pointermove (fn [^js e {:keys [api key props store]}]
                           (let [st (store/store-get store)]
                             (when (and (:virtual-focus? st)
                                        (not= "touch" (.-pointerType e))
                                        (not (:disabled? st))
                                        (not (:disabled? props))
                                        (some? (:highlighted st))
                                        (not= (:highlighted st) key))
                               (listbox/without-scroll #(p/-highlight! api key)))))
            :mousedown (fn [^js e {:keys [store]}]
                         (let [st (store/store-get store)]
                           (when (or (:virtual-focus? st)
                                     (and (.-shiftKey e) (:multiple? st)))
                             (.preventDefault e))))}
       :press (fn [{:keys [api key props store]} event]
                (when-not (or (:disabled? (store/store-get store)) (:disabled? props))
                  (.press-item! ^ListboxRootController api key event)))
       :bind (fn [_ {:keys [api]}]
               (let [^ListboxRootController ctrl api]
                 (.queue-check! ctrl)
                 (fn [] (.queue-check! ctrl))))}

      :item-indicator
      {:selects {:value (fn [{:keys [key]}] [key])}
       :present (fn [state {:keys [key props api]}]
                  (boolean (or (:keep-mounted? props)
                               (p/-selected? api state key))))
       :attrs (fn [state {:keys [key api]}]
                {:aria-hidden "true"
                 :data-selected (when (p/-selected? api state key) "")})}

      :group
      {:role "group"
       :attrs (fn [_ {:keys [id key]}]
                {:aria-labelledby (str id "-group-label-" (store/id-part key))})}

      :group-label
      {:attrs (fn [_ {:keys [id key]}]
                {:id (str id "-group-label-" (store/id-part key))})}

      :separator
      {:role "none"
       :attrs (fn [_ _]
                {:aria-hidden "true"})}}}))
