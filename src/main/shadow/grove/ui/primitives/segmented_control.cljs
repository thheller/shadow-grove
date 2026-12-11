(ns shadow.grove.ui.primitives.segmented-control
  "Accessible segmented control primitive (`role=\"radiogroup\"` / `role=\"radio\"`) with roving
   tabindex, 4-way arrow selection, activation-direction tracking, and sliding indicator.

   Exports:
   - `primitive` — `define-primitive` spec (`::segmented-control`, controlled `#{:value}`,
     live `#{:stop}`).

   Options:
   - Static (`ui/use`): `:default-value` (nil), `:loop?` (`true`), `:on-value-change`,
     `:on-value-commit`.
   - Synced (`ui/sync!`): `:value` (controlled), `:orientation` (`:horizontal`),
     `:disabled?` (`false`), `:read-only?` (`false`).

   Slots & Props:
   - `:root` — container (`role=\"radiogroup\"`, `aria-orientation`, `aria-readonly`,
     `data-orientation`, `data-activation-direction`, `data-readonly`, `data-disabled`).
   - `:item` (`{:value k :disabled? bool}`) — option button (`role=\"radio\"`, roving
     `tabindex`, `aria-checked`, `data-selected`, `data-checked`/`data-unchecked`,
     `data-disabled`).
   - `:indicator` — sliding active indicator (`aria-hidden=\"true\"`, `data-orientation`,
     `data-activation-direction`, `data-visible`; always mounted, no `ui/when-present`).
   - CSS custom vars (on `:indicator`): `--indicator-left`, `--indicator-top`,
     `--indicator-width`, `--indicator-height`.

   Events:
   - `::value-change` (`:on-value-change`) and `::value-commit` (`:on-value-commit`), payload
     `{:value :reason :source}` (change cancelable via `(ui/cancel! ctrl)`).

   Example:
     (defc layout-strip []
       (ref seg (ui/use segmented/primitive {:default-value :auto}))
       (bind {:keys [value]} (ui/sync! seg))
       (render
         (<< [:div {:ui/part [seg :root]}
              [:span {:ui/part [seg :indicator]}]
              (sg/each [:auto :eco :boost] identity [k]
                (<< [:button {:ui/part [seg :item {:value k}]} (name k)]))])"
  (:require
    [shadow.cljs.modern :as modern]
    [shadow.grove.ui.behavior.roving :as roving]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.protocols :as p]
    [shadow.grove.ui.store :as store]))

(defn- unwrap-roving-scope [x]
  (when x
    (let [inst (if (satisfies? p/IPrimitiveHandle x)
                 (p/-unwrap-instance x)
                 x)
          api (if (or (instance? store/Instance inst) (map? inst))
                (:api inst)
                inst)]
      (when (satisfies? p/IRovingScope api)
        api))))

(defn- seg-disabled? [state]
  (boolean (or (:disabled? state) (:scope-disabled? state))))

(defn- member-key [inst-id k]
  [::seg inst-id k])

(modern/defclass SegmentedController
  (field inst-id)
  (field store)
  (field options-fn)
  (field change-fn)
  (field commit-fn)
  (field element-fn)
  (field roving)
  (field toolbar-scope nil)
  (field toolbar-unsub nil)
  (field joined-scopes)

  (constructor [this ctx]
    (let [st (:store ctx)
          options (:options ctx)
          el-fn (:element ctx)
          on-options (:on-options ctx)
          on-destroy (:on-destroy ctx)]
      (set! inst-id (:id ctx))
      (set! store st)
      (set! options-fn options)
      (set! change-fn (:change ctx))
      (set! commit-fn (:commit ctx))
      (set! element-fn el-fn)
      (set! toolbar-scope nil)
      (set! toolbar-unsub nil)
      (set! joined-scopes {})
      (set! roving
        (roving/create-roving-focus ctx
          {:slot :item
           :key :stop
           :orientation (constantly :both)
           :loop? (fn [] (if (contains? (options) :loop?)
                           (boolean (:loop? (options)))
                           true))
           :disabled? (fn [entry]
                        (or (seg-disabled? (store/store-get st))
                            (boolean (get-in entry [:props :disabled?]))))
           :preferred? (fn [entry]
                         (= (:key entry) (:value (store/store-get st))))}))
      (.attach-toolbar! this (unwrap-roving-scope (:toolbar (options))))
      (on-options
        (fn [next-opts _]
          (.attach-toolbar! this (unwrap-roving-scope (:toolbar next-opts)))))
      (let [unsub (store/store-subscribe st
                    (fn [{:keys [changed prev next]}]
                      (when (contains? changed :value)
                        (let [prev-v (:value prev)
                              next-v (:value next)
                              ^js prev-el (when (some? prev-v) (el-fn :item prev-v))
                              ^js next-el (when (some? next-v) (el-fn :item next-v))
                              dir (if (and prev-el next-el)
                                    (roving/direction-between
                                      (.getBoundingClientRect prev-el)
                                      (.getBoundingClientRect next-el)
                                      (:orientation next))
                                    :none)]
                          (store/store-set! st {:direction dir}))))
                    {})]
        (on-destroy
          (fn []
            (.detach-toolbar! this)
            (unsub))))))

  Object
  (detach-toolbar! [_]
    (when toolbar-unsub
      (toolbar-unsub)
      (set! toolbar-unsub nil))
    (set! toolbar-scope nil))

  (attach-toolbar! [this tb]
    (when-not (identical? tb toolbar-scope)
      (.detach-toolbar! this)
      (when tb
        (set! toolbar-scope tb)
        (let [sync! #(store/store-set! store {:scope-disabled? (p/-scope-disabled? tb)
                                              :stop (p/-scope-stop tb)})]
          (set! toolbar-unsub (p/-scope-subscribe tb (fn [_] (sync!))))
          (sync!)))))

  (scope-of [_ k]
    (if (contains? joined-scopes k)
      (get joined-scopes k)
      toolbar-scope))

  (root-el [_]
    (element-fn :root))

  (active-el [_]
    (let [v (:value (store/store-get store))]
      (when (some? v)
        (element-fn :item v))))

  (handle-keydown! [this ^js event ^js el k]
    (let [scope (.scope-of this k)
          ev-key (.-key event)]
      (if-not scope
        (when-let [moved (p/-roving-keydown roving event el)]
          (p/-set-value! this (:key moved) {:reason :arrow-key :event event}))
        (when-not (or (.-altKey event) (.-ctrlKey event) (.-metaKey event))
          (cond
            (or (= ev-key "Enter") (= ev-key " "))
            (do
              (.preventDefault event)
              (p/-set-value! this k {:reason :item-press :event event}))

            :else
            (p/-scope-keydown scope event el))))))

  p/IValue
  (-value [_]
    (:value (store/store-get store)))

  (-set-value! [_ next-v details]
    (let [st (store/store-get store)]
      (when-not (or (seg-disabled? st) (:read-only? st))
        (change-fn :value next-v details))))

  (-commit-value! [_ details]
    (let [st (store/store-get store)]
      (when-not (or (seg-disabled? st) (:read-only? st))
        (commit-fn :value (:value st) details))))

  p/IRoving
  (-roving-items [_] (p/-roving-items roving))
  (-roving-check! [_]
    (if toolbar-scope
      (p/-scope-queue-check! toolbar-scope)
      (p/-roving-check! roving)))
  (-roving-tab-index [this state part]
    (let [k (:key part)
          scope (.scope-of this k)]
      (if-not scope
        (p/-roving-tab-index roving state part)
        (let [mk (member-key inst-id k)
              cur-stop (:stop state)]
          (if (nil? cur-stop)
            (if (p/-scope-claim! scope {:key mk
                                        :disabled-fn #(or (seg-disabled? state) (boolean (get-in part [:props :disabled?])))
                                        :focusable-fn #(not (or (:disabled? state) (boolean (get-in part [:props :disabled?]))))})
              "0" "-1")
            (if (= cur-stop mk) "0" "-1"))))))
  (-roving-focus! [this item-key]
    (if-not toolbar-scope
      (p/-roving-focus! roving item-key)
      (let [target (or (when (some? item-key) (element-fn :item item-key))
                       (.active-el this))]
        (dom/move-focus! target {:prevent-scroll? false}))))
  (-roving-keydown [_ event el] (p/-roving-keydown roving event el))
  (-roving-bind [this ^js el part]
    (let [k (:key part)
          scope toolbar-scope]
      (set! joined-scopes (assoc joined-scopes k scope))
      (if-not scope
        (let [leave (p/-roving-bind roving el part)]
          (fn []
            (when leave (leave))
            (set! joined-scopes (dissoc joined-scopes k))))
        (let [mk (member-key inst-id k)
              dis-fn #(or (seg-disabled? (store/store-get store))
                          (boolean (get-in part [:props :disabled?])))
              foc-fn #(not (or (:disabled? (store/store-get store))
                               (boolean (get-in part [:props :disabled?]))))
              leave (p/-scope-register! scope el {:key mk :disabled-fn dis-fn :focusable-fn foc-fn})
              prev-rules (volatile! [(dis-fn) (foc-fn)])
              unsub (store/store-subscribe store
                      (fn [_]
                        (let [r [(dis-fn) (foc-fn)]]
                          (when (not= r @prev-rules)
                            (vreset! prev-rules r)
                            (p/-scope-queue-check! scope))))
                      {})]
          (fn []
            (when unsub (unsub))
            (when leave (leave))
            (set! joined-scopes (dissoc joined-scopes k))))))))

(def primitive
  (store/define-primitive
    {:name ::segmented-control
     :controlled #{:value}
     :live #{:stop}
     :state (fn [opts]
              (let [tb (unwrap-roving-scope (:toolbar opts))]
                {:value (if (contains? opts :value)
                          (:value opts)
                          (:default-value opts))
                 :stop (when tb (p/-scope-stop tb))
                 :direction :none
                 :orientation (or (:orientation opts) :horizontal)
                 :disabled? (boolean (:disabled? opts))
                 :scope-disabled? (boolean (when tb (p/-scope-disabled? tb)))
                 :read-only? (boolean (:read-only? opts))}))
     :sync (fn [_state opts]
             (let [tb (unwrap-roving-scope (:toolbar opts))]
               (cond-> {:orientation (or (:orientation opts) :horizontal)
                        :disabled? (boolean (:disabled? opts))
                        :scope-disabled? (boolean (when tb (p/-scope-disabled? tb)))
                        :read-only? (boolean (:read-only? opts))}
                 (contains? opts :value) (assoc :value (:value opts)))))
     :api (fn [ctx]
            (SegmentedController. ctx))
     :slots
     {:root
      {:role "radiogroup"
       :keys {:none "arrow keys handled on focused :item via roving focus"}
       :attrs (fn [state _]
                (merge
                  {:aria-orientation (name (:orientation state))
                   :aria-readonly (when (:read-only? state) "true")
                   :data-orientation (name (:orientation state))
                   :data-activation-direction (name (or (:direction state) :none))
                   :data-readonly (when (:read-only? state) "")}
                  (store/disabled-attrs (seg-disabled? state))))}

      :item
      {:role "radio"
       :focus :roving
       :selects {:value (store/by-value (fn [{:keys [key]}] [key]))
                 :stop (store/by-value (fn [{:keys [id key]}] [key (member-key id key) nil]))}
       :state (fn [state {:keys [key props]}]
                {:selected? (= (:value state) key)
                 :disabled? (boolean (or (seg-disabled? state) (:disabled? props)))})
       :attrs (fn [state {:keys [key props]}]
                (let [selected? (= (:value state) key)
                      disabled? (boolean (or (seg-disabled? state) (:disabled? props)))]
                  (merge
                    {:type "button"
                     :aria-checked (if selected? "true" "false")
                     :disabled (when (or (:disabled? state) (:disabled? props)) true)
                     :data-selected (when selected? "")}
                    (store/checked-attrs selected?)
                    (store/disabled-attrs disabled?))))
       :live (fn [state {:keys [api props] :as part}]
               (let [own-dis? (boolean (or (:disabled? state) (:disabled? props)))]
                 {:tabindex (if own-dis? "-1" (p/-roving-tab-index api state part))}))
       :press (fn [{:keys [api key props store]} event]
                (when-not (or (seg-disabled? (store/store-get store)) (:disabled? props))
                  (p/-set-value! api key {:reason :press :event event})))
       :on {:keydown (fn [event {:keys [api el key]}]
                       (.handle-keydown! ^SegmentedController api event el key))}
       :bind (fn [el part]
               (p/-roving-bind (:api part) el part))}

      :indicator
      {:attrs (fn [state _]
                {:aria-hidden "true"
                 :data-orientation (name (:orientation state))
                 :data-activation-direction (name (or (:direction state) :none))})
       :bind (fn [el {:keys [api store]}]
               (let [^SegmentedController ctrl api]
                 (roving/bind-indicator! el
                   {:list-el #(.root-el ctrl)
                    :active-el #(.active-el ctrl)
                    :subscribe-fn (fn [cb]
                                    (store/store-subscribe store
                                      (fn [{:keys [live-only?]}]
                                        (when-not live-only? (cb)))
                                      {}))})))}}}))
