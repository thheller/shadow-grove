(ns shadow.grove.ui.primitives.tabs
  "Accessible tabs primitive (`role=\"tablist\"` / `role=\"tab\"` / `role=\"tabpanel\"`) with
   automatic/manual activation, roving focus, activation direction, and sliding indicator.

   Exports:
   - `primitive` — `define-primitive` spec (`::tabs`, controlled `#{:value}`, live `#{:stop}`).

   Options:
   - Static (`ui/use`): `:default-value` (auto-selects first enabled tab when omitted),
     `:loop?` (`true`), `:on-value-change`, `:on-value-commit`.
   - Synced (`ui/sync!`): `:value` (controlled), `:orientation` (`:horizontal`),
     `:activation` (`:automatic` | `:manual`), `:disabled?` (`false`).

   Slots & Props:
   - `:root` — wrapper (`data-orientation`, `data-activation-direction`).
   - `:list` — tab strip (`role=\"tablist\"`, `aria-orientation`, `data-orientation`).
   - `:tab` (`{:value k :disabled? bool :dom-id str}`) — tab button (`role=\"tab\"`, roving
     `tabindex`, `aria-selected`, `aria-controls`, `data-selected`, `data-active`,
     `data-orientation`, `data-disabled`).
   - `:indicator` — sliding active indicator (`aria-hidden=\"true\"`, `data-orientation`,
     `data-visible`).
   - `:panel` (`{:value k :keep-mounted? bool}`, mount via `ui/when-present`) — panel
     (`role=\"tabpanel\"`, `aria-labelledby`, `hidden` when inactive, auto `tabindex=\"0\"`
     when empty of tabbables, `data-selected`, `data-orientation`, `data-activation-direction`).
   - CSS custom vars (on `:indicator`): `--indicator-left`, `--indicator-top`,
     `--indicator-width`, `--indicator-height`.

   Events:
   - `::value-change` (`:on-value-change`) and `::value-commit` (`:on-value-commit`), payload
     `{:value :reason :source}` (change cancelable via `(ui/cancel! ctrl)`).

   Example:
     (defc settings-tabs []
       (ref tabs (ui/use tabs/primitive {:default-value :general}))
       (render
         (<< [:div {:ui/part [tabs :root]}
              [:div {:ui/part [tabs :list]}
               [:span {:ui/part [tabs :indicator]}]
               [:button {:ui/part [tabs :tab {:value :general}]} \"General\"]
               [:button {:ui/part [tabs :tab {:value :security}]} \"Security\"]]
              (ui/when-present [tabs :panel {:value :general}]
                (<< [:div {:ui/part [tabs :panel {:value :general}]} \"General\"]))
              (ui/when-present [tabs :panel {:value :security}]
                (<< [:div {:ui/part [tabs :panel {:value :security}]} \"Security\"]))])))"
  (:require
    [shadow.cljs.modern :as modern]
    [shadow.grove.ui.behavior.roving :as roving]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.protocols :as p]
    [shadow.grove.ui.store :as store]))

(defn tab-id [inst-id k]
  (str inst-id "-tab-" (store/id-part k)))

(defn panel-id [inst-id k]
  (str inst-id "-panel-" (store/id-part k)))

(modern/defclass TabsController
  (field store)
  (field options-fn)
  (field change-fn)
  (field commit-fn)
  (field element-fn)
  (field roving)
  (field ^boolean destroyed? false)
  (field ^boolean default-settled? false)
  (field ^boolean default-queued? false)

  (constructor [this ctx]
    (let [st (:store ctx)
          options (:options ctx)
          on-destroy (:on-destroy ctx)
          init-opts (options)]
      (set! store st)
      (set! options-fn options)
      (set! change-fn (:change ctx))
      (set! commit-fn (:commit ctx))
      (set! element-fn (:element ctx))
      (set! destroyed? false)
      (set! default-settled?
        (or (contains? init-opts :value)
            (contains? init-opts :default-value)
            (some? (:value (store/store-get st)))))
      (set! default-queued? false)
      (set! roving
        (roving/create-roving-focus ctx
          {:slot :tab
           :key :stop
           :orientation (fn [] (:orientation (store/store-get st)))
           :loop? (fn [] (if (contains? (options) :loop?)
                           (boolean (:loop? (options)))
                           true))
           :disabled? (fn [entry]
                        (or (:disabled? (store/store-get st))
                            (boolean (get-in entry [:props :disabled?]))))
           :preferred? (fn [entry]
                         (= (:key entry) (:value (store/store-get st))))}))
      (on-destroy (fn [] (set! destroyed? true)))))

  Object
  (list-el [_]
    (element-fn :list))

  (active-tab-el [_]
    (let [v (:value (store/store-get store))]
      (when (some? v)
        (element-fn :tab v))))

  (maybe-select-default! [_]
    (when (and (not destroyed?)
               (not default-settled?)
               (not default-queued?))
      (let [o (options-fn)
            st (store/store-get store)]
        (if (or (contains? o :value)
                (contains? o :default-value)
                (some? (:value st)))
          (set! default-settled? true)
          (do
            (set! default-queued? true)
            (js/queueMicrotask
              (fn []
                (set! default-queued? false)
                (when (and (not destroyed?) (not default-settled?))
                  (let [o2 (options-fn)
                        st2 (store/store-get store)]
                    (if (or (contains? o2 :value)
                            (contains? o2 :default-value)
                            (some? (:value st2)))
                      (set! default-settled? true)
                      (when-let [first-tab (first
                                             (remove (fn [entry]
                                                       (or (:disabled? st2)
                                                           (boolean (get-in entry [:props :disabled?]))))
                                               (p/-roving-items roving)))]
                        (set! default-settled? true)
                        (store/store-set! store {:value (:key first-tab)}))))))))))))

  p/IValue
  (-value [_]
    (:value (store/store-get store)))

  (-set-value! [_ next-v details]
    (let [st (store/store-get store)]
      (when-not (:disabled? st)
        (set! default-settled? true)
        (let [^js prev-el (when (some? (:value st)) (element-fn :tab (:value st)))
              ^js next-el (when (some? next-v) (element-fn :tab next-v))
              dir (if (and prev-el next-el)
                    (roving/direction-between
                      (.getBoundingClientRect prev-el)
                      (.getBoundingClientRect next-el)
                      (:orientation st))
                    :none)]
          (store/store-set! store {:direction dir})
          (change-fn :value next-v details)))))

  (-commit-value! [_ details]
    (let [st (store/store-get store)]
      (when-not (:disabled? st)
        (commit-fn :value (:value st) details))))

  p/IRoving
  (-roving-items [_] (p/-roving-items roving))
  (-roving-check! [_] (p/-roving-check! roving))
  (-roving-tab-index [_ state part] (p/-roving-tab-index roving state part))
  (-roving-focus! [_ item-key] (p/-roving-focus! roving item-key))
  (-roving-keydown [_ event el] (p/-roving-keydown roving event el))
  (-roving-bind [_ el part] (p/-roving-bind roving el part)))

(def primitive
  (store/define-primitive
    {:name ::tabs
     :controlled #{:value}
     :live #{:stop}
     :state (fn [opts]
              {:value (if (contains? opts :value)
                        (:value opts)
                        (:default-value opts))
               :stop nil
               :direction :none
               :orientation (or (:orientation opts) :horizontal)
               :activation (or (:activation opts) :automatic)
               :disabled? (boolean (:disabled? opts))})
     :sync (fn [_state opts]
             (cond-> {:orientation (or (:orientation opts) :horizontal)
                      :activation (or (:activation opts) :automatic)
                      :disabled? (boolean (:disabled? opts))}
               (contains? opts :value) (assoc :value (:value opts))))
     :api (fn [ctx]
            (TabsController. ctx))
     :slots
     {:root
      {:attrs (fn [state _]
                {:data-orientation (name (:orientation state))
                 :data-activation-direction (name (:direction state))})}

      :list
      {:role "tablist"
       :keys {:none "arrow keys handled on focused :tab via roving focus"}
       :attrs (fn [state _]
                {:aria-orientation (name (:orientation state))
                 :data-orientation (name (:orientation state))})}

      :tab
      {:role "tab"
       :focus :roving
       :selects {:value (store/by-value (fn [{:keys [key]}] [key]))
                 :stop (store/by-value (fn [{:keys [key]}] [key]))}
       :state (fn [state {:keys [key props]}]
                {:selected? (= (:value state) key)
                 :disabled? (boolean (or (:disabled? state) (:disabled? props)))})
       :attrs (fn [state {:keys [id key props]}]
                (let [selected? (= (:value state) key)
                      disabled? (boolean (or (:disabled? state) (:disabled? props)))]
                  (merge
                    {:type "button"
                     :id (tab-id id key)
                     :aria-selected (if selected? "true" "false")
                     :aria-controls (panel-id id key)
                     :disabled (when disabled? true)
                     :data-selected (when selected? "")
                     :data-active (when selected? "")
                     :data-orientation (name (:orientation state))}
                    (store/disabled-attrs disabled?))))
       :live (fn [state {:keys [api props] :as part}]
               (let [disabled? (boolean (or (:disabled? state) (:disabled? props)))]
                 {:tabindex (if disabled? "-1" (p/-roving-tab-index api state part))}))
       :press (fn [{:keys [api key props store]} event]
                (when-not (or (:disabled? (store/store-get store)) (:disabled? props))
                  (p/-set-value! api key {:reason :press :event event})))
       :on {:keydown (fn [event {:keys [api el store]}]
                       (when-let [moved (p/-roving-keydown api event el)]
                         (when (= :automatic (:activation (store/store-get store)))
                           (p/-set-value! api (:key moved) {:reason :arrow-key :event event}))))}
       :bind (fn [el part]
               (let [^TabsController ctrl (:api part)
                     cleanup (p/-roving-bind ctrl el part)]
                 (.maybe-select-default! ctrl)
                 cleanup))}

      :indicator
      {:attrs (fn [state _]
                {:aria-hidden "true"
                 :data-orientation (name (:orientation state))})
       :bind (fn [el {:keys [api store]}]
               (let [^TabsController ctrl api]
                 (roving/bind-indicator! el
                   {:list-el #(.list-el ctrl)
                    :active-el #(.active-tab-el ctrl)
                    :subscribe-fn (fn [cb]
                                    (store/store-subscribe store
                                      (fn [{:keys [live-only?]}]
                                        (when-not live-only? (cb)))
                                      {}))})))}

      :panel
      {:role "tabpanel"
       :selects {:value (store/by-value (fn [{:keys [key]}] [key]))}
       :present (fn [state {:keys [key props]}]
                  (boolean (or (= (:value state) key) (:keep-mounted? props))))
       :state (fn [state {:keys [key]}]
                {:selected? (= (:value state) key)
                 :value key})
       :attrs (fn [state {:keys [id key]}]
                (let [selected? (= (:value state) key)]
                  {:id (panel-id id key)
                   :aria-labelledby (tab-id id key)
                   :hidden (when-not selected? true)
                   :data-selected (when selected? "")
                   :data-orientation (name (:orientation state))
                   :data-activation-direction (name (:direction state))}))
       :bind (fn [^js el {:keys [id key store]}]
               (let [ch [:panel-tabindex id key]
                     mounted? (volatile! true)
                     update-tabindex!
                     (fn []
                       (when @mounted?
                         (let [selected? (= (:value (store/store-get store)) key)
                               ti (when (and selected? (empty? (dom/tabbables el)))
                                    "0")]
                           (dom/apply-attrs! el {:tabindex ti} ch))))
                     unsub (store/store-subscribe store
                             (fn [{:keys [live-only?]}]
                               (when-not live-only?
                                 (update-tabindex!)))
                             {:value [key]})
                     ^js mo (when (exists? js/MutationObserver)
                              (let [obs (js/MutationObserver.
                                          (fn [^js records]
                                            (let [relevant?
                                                  (loop [i 0
                                                         n (.-length records)]
                                                    (if (= i n)
                                                      false
                                                      (let [^js r (aget records i)]
                                                        (if (and (= "attributes" (.-type r))
                                                                 (identical? (.-target r) el)
                                                                 (= "tabindex" (.-attributeName r)))
                                                          (recur (inc i) n)
                                                          true))))]
                                              (when relevant?
                                                (update-tabindex!)))))]
                                (.observe obs el
                                  #js {:childList true
                                       :subtree true
                                       :attributes true
                                       :attributeFilter #js ["disabled" "tabindex" "hidden" "href" "aria-disabled" "inert"]})
                                obs))]
                 (update-tabindex!)
                 (when-not (.-isConnected el)
                   (js/queueMicrotask update-tabindex!))
                 (fn []
                   (vreset! mounted? false)
                   (when unsub (unsub))
                   (when mo (.disconnect mo))
                   (dom/release-attrs! el ch))))}}}))
