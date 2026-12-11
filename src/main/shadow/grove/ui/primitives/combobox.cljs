(ns shadow.grove.ui.primitives.combobox
  "Accessible Combobox primitive (`role=\"combobox\"` / `role=\"listbox\"` / `role=\"option\"`)
   with single/multi-select, query filtering, inline or anchored Top-Layer popup, and `:create`.

   Exports: `primitive` (`::combobox`), `create-key` (`::combobox/create`).

   Options:
   - Static (`ui/use`): `:id`, `:default-open?` (`false`, or `true` when `:inline?`),
     `:default-value` (`nil` or `[]`), `:default-query`, `:default-payload`, `:initial-focus`,
     `:final-focus` (`:trigger`), `:outside-press`, `:modal?`, `:trap-focus?`, `:positioned?`,
     `:on-open-change`, `:on-value-change`, `:on-value-commit`, `:on-query-change`, `:on-create`,
     `:on-dismiss-attempt`.
   - Synced (`ui/sync!`): `:open?`, `:value`, `:query` (controlled), `:inline?` (`false`),
     `:multiple?` (`false`), `:filter` (`:contains` | `:starts-with` | `:fuzzy` | `:none` | fn),
     `:auto-highlight?` (`false` | `true` | `:always` | `:selected`), `:disabled?`, `:read-only?`,
     `:required?` (`false`), `:loop?` (`true`), `:items`, `:item-to-label`, `:allow-custom-value?`,
     `:allow-create?` (`true`), `:keep-query?`, `:anchor`, `:side` (`:bottom`), `:align` (`:start`),
     `:side-offset`, `:align-offset`, `:collision-padding`, `:arrow-padding`,
     `:close-on-anchor-hidden?` (`true`), `:dismissible?` (`true`).

   Slots & Props:
   - `:root` (`data-open`/`data-closed`, `data-disabled`, `data-inline`), `:label` (`:for` -> `:input`).
   - `:input` (`role=\"combobox\"`, `aria-autocomplete=\"list\"`, `aria-expanded`, `aria-controls`,
     `aria-activedescendant`, `data-open`/`data-closed`, `data-disabled`), `:trigger`.
   - `:content` (`ui/when-present`, props `:keep-mounted?`, `:anchor`, `:side`, `:align`, `:side-offset`,
     `:align-offset`, `:collision-padding`, `:arrow-padding`) — `data-open`/`data-closed`, `data-side`,
     `data-align`, `data-starting-style`/`data-ending-style`; `--available-width`, `--available-height`,
     `--anchor-width`, `--anchor-height`, `--transform-origin`, `--arrow-offset`.
   - `:list` (`role=\"listbox\"`, `aria-multiselectable`), `:item` (keyed `:value`/`:id`/`:index`, props
     `:label`, `:disabled?`; `role=\"option\"`, `aria-selected`, `hidden`, `data-selected`,
     `data-highlighted`, `data-disabled`), `:create` (`ui/when-present`, props `:min-length`,
     `:allow-create?`, `:on-create`, `:keep-mounted?`), `:empty` (`ui/when-present`),
     `:clear` (`ui/when-present`), `:arrow` (`data-side`, `data-align`, `--arrow-offset`).

   Events: `::combobox/value-change`, `::combobox/query-change`, `::combobox/open-change`,
   `::combobox/value-commit` (`{:value :reason :source}`), `::combobox/create`
   (`{:query :value :reason :source}`), `::combobox/dismiss-attempt` (`{:reason}`).

   Example:
   ```clojure
   (defc fruit-picker [value]
     (ref cb (ui/use combobox/primitive {}))
     (hook (ui/sync! cb {:value value}))
     (render
       (<< [:div {:ui/part [cb :root]}
            [:input {:ui/part [cb :input]}]
            (ui/when-present [cb :content]
              (<< [:div {:ui/part [cb :content]}
                   [:ul {:ui/part [cb :list]}
                    [:li {:ui/part [cb :item {:value :apple :label \"Apple\"}]} \"Apple\"]]]))])))
   ```"
  (:require
    [clojure.string :as str]
    [shadow.cljs.modern :as modern]
    [shadow.grove.ui.behavior.listbox :as listbox]
    [shadow.grove.ui.behavior.popup :as popup]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.math :as math]
    [shadow.grove.ui.protocols :as p]
    [shadow.grove.ui.store :as store]))

(def create-key ::create)

(defn key-label [val]
  (cond
    (nil? val) ""
    (string? val) val
    (keyword? val) (name val)
    :else (str val)))

(defn initial-query-for [opts init-val]
  (if (or (nil? init-val) (:multiple? opts))
    ""
    (or (when-let [f (:item-to-label opts)] (f init-val))
        (when-let [items (:items opts)]
          (some (fn [item]
                  (let [v (if (contains? item :value) (:value item) (:key item))]
                    (when (= v init-val)
                      (:label item))))
                items))
        (key-label init-val))))

(defn step-for-combobox [^js e]
  (let [k (.-key e)]
    (cond
      (= k "ArrowDown") 1
      (= k "ArrowUp") -1
      (= k "PageDown") 10
      (= k "PageUp") -10
      :else nil)))

(modern/defclass ComboboxController
  (field env)
  (field inst-id)
  (field store)
  (field options-fn)
  (field change-fn)
  (field commit-fn)
  (field element-fn)
  (field props-fn)
  (field parts-fn)
  (field dispatch-fn)
  (field listbox)
  (field selection)
  (field popup)
  (field labels {})
  (field prev-value nil)
  (field ^boolean committing? false)
  (field ^boolean settle-queued? false)
  (field ^boolean settle-fresh? false)
  (field ^boolean destroyed? false)
  (field exit-query nil)
  (field choice-query nil)

  (constructor [this ctx]
    (let [st (:store ctx)
          opt-fn (:options ctx)
          el-fn (:element ctx)
          on-destroy (:on-destroy ctx)
          lb (listbox/create-listbox ctx
               {:slot :item
                :key :highlighted
                :focus :virtual
                :loop? (fn [] (if (contains? (opt-fn) :loop?)
                                (boolean (:loop? (opt-fn)))
                                true))
                :query (fn [] (.filter-query this))
                :filter (fn [] (:filter (store/store-get st)))})
          sel (listbox/create-selection ctx
                {:key :value
                 :multiple? (fn [] (:multiple? (store/store-get st)))
                 :order (fn [] (mapv :key (p/-enabled-items lb)))})
          pop (popup/create-popup ctx
                {:preset :combobox
                 :trigger-slot :input
                 :modality-keys (fn [] [(el-fn :input)])
                 :contains? (fn [target _]
                              (boolean
                                (or (when-let [t (el-fn :trigger)] (dom/composed-contains? t target))
                                    (when-let [c (el-fn :clear)] (dom/composed-contains? c target)))))
                 :on-open-change (fn [open?]
                                   (let [cur (store/store-get st)]
                                     (when-not (:inline? cur)
                                       (if open?
                                         (.queue-settle! this true)
                                         (do
                                           (p/-highlight! lb nil)
                                           (p/-reset-typeahead! lb)
                                           (.revert-query-on-close! this)
                                           (when-let [^js cel (el-fn :content)]
                                             (when (dom/composed-contains? cel (dom/active-element))
                                               (when-let [^js inp (el-fn :input)]
                                                 (dom/restore-focus! inp)))))))))})]
      (set! env (:env ctx))
      (set! inst-id (:id ctx))
      (set! store st)
      (set! options-fn opt-fn)
      (set! change-fn (:change ctx))
      (set! commit-fn (:commit ctx))
      (set! element-fn el-fn)
      (set! props-fn (:props ctx))
      (set! parts-fn (:parts ctx))
      (set! dispatch-fn (:dispatch ctx))
      (set! listbox lb)
      (set! selection sel)
      (set! popup pop)
      (set! labels {})
      (set! prev-value (:value (store/store-get st)))
      (set! committing? false)
      (set! settle-queued? false)
      (set! settle-fresh? false)
      (set! destroyed? false)
      (set! exit-query nil)
      (set! choice-query nil)
      (let [unsub (store/store-subscribe st
                    (fn [{:keys [changed next]}]
                      (when (contains? changed :value)
                        (let [v (:value next)]
                          (when (not= v prev-value)
                            (set! prev-value v)
                            (when (and (not (:multiple? next))
                                       (not (:dirty? next))
                                       (not committing?)
                                       (not (contains? (opt-fn) :query)))
                              (let [lbl (.label-for-value this v)]
                                (when (not= (:query next) lbl)
                                  (store/store-set! st {:query lbl :dirty? false})))))))
                      (when (or (contains? changed :query)
                                (contains? changed :open?)
                                (contains? changed :auto-highlight?))
                        (if (:open? next)
                          (.queue-settle! this (contains? changed :query))
                          (when (:inline? next)
                            (p/-highlight! lb nil)))))
                    {})]
        (on-destroy
          (fn []
            (set! destroyed? true)
            (unsub))))))

  Object
  (live-filter-query [_]
    (let [st (store/store-get store)]
      (if (or (:multiple? st) (:dirty? st) (:inline? st))
        (or (:query st) "")
        "")))

  (filter-query [this]
    (let [st (store/store-get store)]
      (if (or (:open? st) (not (:mounted? st)) (:inline? st))
        (do
          (set! exit-query nil)
          (.live-filter-query this))
        (or exit-query
            (let [q (if (some? choice-query) choice-query (.live-filter-query this))]
              (set! exit-query q)
              q)))))

  (editable? [_]
    (let [st (store/store-get store)]
      (and (not (:disabled? st)) (not (:read-only? st)))))

  (create-entry [_]
    (when-let [^js el (element-fn :create)]
      (when (.-isConnected el)
        (let [props (or (props-fn :create) {})]
          (when-not (:disabled? props)
            {:key create-key :el el :props props})))))

  (navigable-items [this]
    (let [items (p/-enabled-items listbox)
          c-entry (.create-entry this)]
      (if c-entry
        (conj items c-entry)
        items)))

  (create-visible? [this state props]
    (let [opts (options-fn)
          q (str/trim (or (:query state) ""))
          min-len (max 1 (or (:min-length props) 1))
          allow? (cond
                   (contains? opts :allow-create?) (boolean (:allow-create? opts))
                   (contains? props :allow-create?) (boolean (:allow-create? props))
                   :else true)]
      (if-not (and allow?
                   (not (:disabled? state))
                   (not (:read-only? state))
                   (>= (count q) min-len)
                   (or (:multiple? state) (:dirty? state) (:inline? state)))
        false
        (let [needle (math/fold-text q)
              parts (p/-visible-items listbox)]
          (not (some #(= needle (math/fold-text (listbox/item-label %))) parts))))))

  (label-for-value [_ val]
    (if (nil? val)
      ""
      (or (when-let [f (:item-to-label (options-fn))] (f val))
          (when-let [items (:items (options-fn))]
            (some (fn [item]
                    (let [v (if (contains? item :value) (:value item) (:key item))]
                      (when (= v val) (:label item))))
                  items))
          (some #(when (= (:key %) val) (listbox/item-label %)) (parts-fn :item))
          (get labels val)
          (key-label val))))

  (on-item-mount! [this k part]
    (let [lbl (listbox/item-label part)]
      (set! labels (assoc labels k lbl)))
    (let [st (store/store-get store)
          v (:value st)
          opts (options-fn)]
      (when (and (not (:multiple? st))
                 (not (:dirty? st))
                 (some? v)
                 (= v k)
                 (not (contains? opts :query))
                 (not (contains? opts :default-query)))
        (let [resolved (.label-for-value this v)]
          (when (and (= (:query st) (key-label v))
                     (not= resolved (:query st)))
            (store/store-set! store {:query resolved}))))))

  (revert-query-on-close! [this]
    (let [st (store/store-get store)
          opts (options-fn)]
      (when (and (:dirty? st) (not (:inline? st)))
        (if (:multiple? st)
          (when (and (not (:keep-query? opts)) (not (str/blank? (:query st))))
            (store/store-set! store {:dirty? false})
            (change-fn :query "" {:reason :focus-out}))
          (if (:allow-custom-value? opts)
            (let [q (str/trim (or (:query st) ""))]
              (when (seq q)
                (store/store-set! store {:dirty? false})
                (change-fn :value q {:reason :input-change})))
            (let [lbl (or (.label-for-value this (:value st)) "")]
              (store/store-set! store {:dirty? false})
              (when (not= lbl (:query st))
                (change-fn :query lbl {:reason :focus-out}))))))))

  (auto-target [this]
    (let [st (store/store-get store)
          mode (:auto-highlight? st)
          items (p/-enabled-items listbox)
          c-entry (.create-entry this)
          fq (.filter-query this)]
      (cond
        (not mode) ::none

        (not (str/blank? fq))
        (or (:key (first items)) (:key c-entry))

        (= mode :always)
        (let [sel-item (some #(when (p/-selected? selection st (:key %)) %) items)]
          (or (:key sel-item) (:key (first items)) (:key c-entry)))

        (= mode :selected)
        (let [sel-item (some #(when (p/-selected? selection st (:key %)) %) items)]
          (when sel-item (:key sel-item)))

        :else ::none)))

  (settle-highlight! [this fresh?]
    (let [st (store/store-get store)]
      (when (and (not destroyed?) (:open? st))
        (let [nav (.navigable-items this)
              cur (:highlighted st)
              kept? (and (some? cur) (some #(= (:key %) cur) nav))
              target (.auto-target this)]
          (cond
            (not= target ::none)
            (when (or fresh? (not kept?))
              (p/-highlight! listbox target))

            (not kept?)
            (p/-highlight! listbox nil))))))

  (queue-settle! [this fresh?]
    (when fresh?
      (set! settle-fresh? true))
    (when (and (not destroyed?) (not settle-queued?))
      (set! settle-queued? true)
      (js/queueMicrotask
        (fn []
          (let [f? settle-fresh?]
            (set! settle-queued? false)
            (set! settle-fresh? false)
            (.settle-highlight! this f?))))))

  (move-highlight! [this step]
    (let [items (.navigable-items this)
          n (count items)]
      (if (zero? n)
        (p/-highlight! listbox nil)
        (let [cur (:highlighted (store/store-get store))
              cur-idx (loop [i 0]
                        (cond
                          (= i n) -1
                          (= cur (:key (nth items i))) i
                          :else (recur (inc i))))
              loop? (if (contains? (options-fn) :loop?)
                      (boolean (:loop? (options-fn)))
                      true)
              next-idx (cond
                         (= step :first) 0
                         (= step :last) (dec n)
                         (= cur-idx -1) (if (and (number? step) (neg? step)) (dec n) 0)
                         :else (math/move-index cur-idx step n loop?))
              target (when (some? next-idx) (nth items next-idx nil))]
          (p/-highlight! listbox (:key target))
          (:key target)))))

  (trigger-create! [this {:keys [reason event]}]
    (when (.editable? this)
      (let [st (store/store-get store)
            q (str/trim (or (:query st) ""))
            opts (options-fn)
            c-props (or (props-fn :create) {})
            r (or reason :item-press)
            canceled? (dispatch-fn :on-create q
                        {:reason r :event event :cb (:on-create c-props) :payload {:query q}})]
        (when-not (or canceled? (:inline? st))
          (if (:multiple? st)
            (when (and (not (:keep-query? opts)) (= q (str/trim (or (:query (store/store-get store)) ""))))
              (store/store-set! store {:dirty? false})
              (change-fn :query "" {:reason r :event event}))
            (p/-close! popup {:reason r :event event :focus? true}))))))

  (select-item! [this item-key {:keys [event] :as details}]
    (when (.editable? this)
      (if (= item-key create-key)
        (.trigger-create! this details)
        (let [st (store/store-get store)
              opts (options-fn)]
          (if (:multiple? st)
            (when (p/-toggle-select! selection item-key details)
              (when (and (not (:keep-query? opts)) (not (str/blank? (:query st))))
                (store/store-set! store {:dirty? false})
                (change-fn :query "" details)))
            (let [lbl (.label-for-value this item-key)]
              (set! choice-query (.live-filter-query this))
              (set! committing? true)
              (try
                (when (p/-choose! selection item-key details)
                  (store/store-set! store {:dirty? false})
                  (when (and (not (:inline? st)) (not (:keep-query? opts)) (some? lbl))
                    (change-fn :query lbl details)))
                (when-not (:inline? st)
                  (p/-close! popup {:reason :item-select :event event :focus? true}))
                (finally
                  (set! committing? false)
                  (set! choice-query nil)))))))))

  (set-query! [this q {:keys [event] :as details}]
    (when (.editable? this)
      (let [st (store/store-get store)
            next-q (or q "")
            inp (element-fn :input)
            cel (element-fn :content)
            ;; An input placed inside the popup content searches the list rather than displaying the value
            searches-in-popup? (and inp cel (dom/composed-contains? cel inp))]
        (store/store-set! store {:dirty? true})
        (change-fn :query next-q details)
        (when (and (not (:multiple? st))
                   (not searches-in-popup?)
                   (= "" next-q)
                   (some? (:value st)))
          (change-fn :value nil {:reason :input-change :event event}))
        (when (and (not (:inline? st)) (not (:open? st)))
          (p/-open! popup {:reason :input-change :event event :opener :keyboard}))
        (.queue-settle! this true))))

  (clear-all! [this details]
    (when (.editable? this)
      (let [st (store/store-get store)
            empty-v (if (:multiple? st) [] nil)]
        (when (not= (:value st) empty-v)
          (change-fn :value empty-v details))
        (store/store-set! store {:dirty? false})
        (when (not= "" (:query st))
          (change-fn :query "" details))
        (when-let [^js inp (element-fn :input)]
          (dom/move-focus! inp {:prevent-scroll? true})))))

  (handle-input-keydown! [this ^js e]
    (when-not (or (.-defaultPrevented e) (dom/is-composing? e))
      (let [st (store/store-get store)
            k (.-key e)
            open? (:open? st)
            step (step-for-combobox e)]
        (cond
          (and (.-altKey e) (= k "ArrowDown") (not open?) (not (:inline? st)))
          (do
            (.preventDefault e)
            (p/-open! this {:reason :arrow-key :event e :opener :keyboard}))

          (and (.-altKey e) (= k "ArrowUp") open? (not (:inline? st)))
          (do
            (.preventDefault e)
            (p/-close! this {:reason :escape-key :event e :focus? true}))

          (some? step)
          (do
            (.preventDefault e)
            (if open?
              (.move-highlight! this step)
              (when-not (:inline? st)
                (p/-open! this {:reason :arrow-key :event e :opener :keyboard})
                (js/queueMicrotask #(.move-highlight! this (if (neg? step) :last :first))))))

          (and open? (= k "Home"))
          (do
            (.preventDefault e)
            (.move-highlight! this :first))

          (and open? (= k "End"))
          (do
            (.preventDefault e)
            (.move-highlight! this :last))

          (= k "Enter")
          (let [q (str/trim (or (:query st) ""))
                adds? (and (:multiple? st) (:allow-custom-value? (options-fn)) (seq q))]
            (when (or open? adds?)
              (.preventDefault e)
              (let [h (:highlighted st)]
                (cond
                  (and open? (= h create-key))
                  (.trigger-create! this {:reason :enter-key :event e})

                  (and open? (some? h))
                  (let [^js el (element-fn :item h)]
                    (if (and el (.matches el "a[href]"))
                      (.click el)
                      (.select-item! this h {:reason :enter-key :event e})))

                  :else
                  (let [exact (when (seq q)
                                (let [needle (math/fold-text q)]
                                  (some #(when (= needle (math/fold-text (listbox/item-label %))) %)
                                        (p/-visible-items listbox))))]
                    (cond
                      exact
                      (.select-item! this (:key exact) {:reason :enter-key :event e})

                      (some? (element-fn :create))
                      (.trigger-create! this {:reason :enter-key :event e})

                      (and (:allow-custom-value? (options-fn)) (seq q))
                      (if (:multiple? st)
                        (let [cur (vec (or (:value st) []))]
                          (when-not (some #(= % q) cur)
                            (change-fn :value (conj cur q) {:reason :input-change :event e}))
                          (when-not (:keep-query? (options-fn))
                            (store/store-set! store {:dirty? false})
                            (change-fn :query "" {:reason :enter-key :event e})))
                        (do
                          (change-fn :value q {:reason :input-change :event e})
                          (when-not (:inline? st)
                            (p/-close! this {:reason :item-select :event e :focus? true}))))))))))

          (= k "Escape")
          (when (and open? (not (:inline? st)))
            (.preventDefault e)
            (.stopPropagation e)
            (p/-close! this {:reason :escape-key :event e :focus? true}))

          (= k "Tab")
          (when (and open? (not (:inline? st)))
            (p/-close! this {:reason :focus-out :event e :focus? false}))))))

  p/IOverlay
  (-open? [_]
    (boolean (:open? (store/store-get store))))

  (-open! [this opts]
    (when (.editable? this)
      (if (:inline? (store/store-get store))
        (change-fn :open? true (or opts {:reason :imperative}))
        (p/-open! popup opts))))

  (-close! [_ opts]
    (if (:inline? (store/store-get store))
      (change-fn :open? false (or opts {:reason :imperative}))
      (p/-close! popup opts)))

  (-toggle! [this opts]
    (if (p/-open? this)
      (p/-close! this opts)
      (p/-open! this opts)))

  p/IPopupController
  (-popup-dismiss! [this reason opts]
    (if (:inline? (store/store-get store))
      (p/-close! this (assoc (or opts {}) :reason reason))
      (p/-popup-dismiss! popup reason opts)))
  (-popup-focus-trigger! [_] (p/-popup-focus-trigger! popup))
  (-popup-schedule-hover-open! [_ opts] (p/-popup-schedule-hover-open! popup opts))
  (-popup-schedule-hover-close! [_ event] (p/-popup-schedule-hover-close! popup event))
  (-popup-cancel-hover! [_] (p/-popup-cancel-hover! popup))
  (-popup-bind-content [_ el part]
    (if (:inline? (store/store-get store))
      (fn [])
      (p/-popup-bind-content popup el part)))
  (-popup-bind-backdrop [_ el part] (p/-popup-bind-backdrop popup el part))
  (-popup-bind-title [_ el part] (p/-popup-bind-title popup el part))
  (-popup-bind-description [_ el part] (p/-popup-bind-description popup el part))

  p/IValue
  (-value [_] (:value (store/store-get store)))
  (-set-value! [this next-v details]
    (when (.editable? this)
      (change-fn :value next-v details)))
  (-commit-value! [this details]
    (when (.editable? this)
      (commit-fn :value (:value (store/store-get store)) details)))

  p/IListbox
  (-option-id [_ item-key]
    (if (= item-key create-key)
      (str inst-id "-create")
      (p/-option-id listbox item-key)))
  (-active-id [_ state]
    (when (:open? state)
      (when-let [h (:highlighted state)]
        (if (= h create-key)
          (str inst-id "-create")
          (p/-option-id listbox h)))))
  (-highlighted [_ state] (p/-highlighted listbox state))
  (-highlight! [_ item-key] (p/-highlight! listbox item-key))
  (-move! [this step] (.move-highlight! this step))
  (-visible-items [_] (p/-visible-items listbox))
  (-enabled-items [_] (p/-enabled-items listbox))
  (-matches-part? [_ entry] (p/-matches-part? listbox entry))
  (-listbox-order [_] (p/-listbox-order listbox))
  (-reset-typeahead! [_] (p/-reset-typeahead! listbox))
  (-listbox-keydown [this event _opts] (.handle-input-keydown! this event))

  p/ISelection
  (-selected? [_ state item-key] (p/-selected? selection state item-key))
  (-choose! [_ item-key details] (p/-choose! selection item-key details))
  (-toggle-select! [_ item-key details] (p/-toggle-select! selection item-key details))
  (-extend-select! [_ to-key details] (p/-extend-select! selection to-key details))
  (-toggle-all! [_ details] (p/-toggle-all! selection details))
  (-reset-anchor! [_] (p/-reset-anchor! selection)))

(def primitive
  (store/define-primitive
    {:name ::combobox
     :controlled #{:open? :value :query}
     :live #{:highlighted}
     :state (fn [opts]
              (let [inline? (boolean (:inline? opts))
                    multiple? (boolean (:multiple? opts))
                    open? (cond
                            (contains? opts :open?) (boolean (:open? opts))
                            (contains? opts :default-open?) (boolean (:default-open? opts))
                            inline? true
                            :else false)
                    init-val (if (contains? opts :value)
                               (:value opts)
                               (if (contains? opts :default-value)
                                 (:default-value opts)
                                 (if multiple? [] nil)))
                    init-q (cond
                             (contains? opts :query) (or (:query opts) "")
                             (contains? opts :default-query) (or (:default-query opts) "")
                             :else (initial-query-for opts init-val))]
                (merge (popup/popup-state (assoc opts :open? open?))
                       {:open? open?
                        :mounted? open?
                        :list-mounted? false
                        :inline? inline?
                        :value init-val
                        :multiple? multiple?
                        :highlighted nil
                        :query init-q
                        :dirty? (boolean (or (contains? opts :query) (contains? opts :default-query)))
                        :filter (or (:filter opts) :contains)
                        :auto-highlight? (:auto-highlight? opts false)
                        :disabled? (boolean (:disabled? opts))
                        :read-only? (boolean (:read-only? opts))
                        :required? (boolean (:required? opts))})))
     :sync (fn [state opts]
             (let [inline? (boolean (:inline? opts))]
               (cond-> (merge (popup/popup-sync state opts)
                              {:inline? inline?
                               :multiple? (boolean (:multiple? opts))
                               :filter (or (:filter opts) :contains)
                               :auto-highlight? (:auto-highlight? opts false)
                               :disabled? (boolean (:disabled? opts))
                               :read-only? (boolean (:read-only? opts))
                               :required? (boolean (:required? opts))})
                 (contains? opts :value) (assoc :value (:value opts))
                 (contains? opts :query) (assoc :query (or (:query opts) "")
                                                :dirty? (not= (or (:query opts) "") ""))
                 (and inline? (contains? opts :open?)) (assoc :mounted? (boolean (:open? opts))))))
     :api (fn [ctx]
            (ComboboxController. ctx))
     :slots
     {:root
      {:attrs (fn [state _]
                (merge (store/open-attrs (:open? state))
                       (store/disabled-attrs (:disabled? state))
                       {:data-inline (when (:inline? state) "")}))}

      :label
      {:attrs (fn [_ {:keys [id]}]
                {:id (str id "-label")
                 :for (str id "-input")})
       :press (fn [{:keys [instance]} _]
                (when-let [inp ((get-in instance [:ctx :element]) :input)]
                  (dom/move-focus! inp {})))}

      :input
      {:role "combobox"
       :focus :native
       :keys [:ArrowDown :ArrowUp :Enter :Escape :Tab :Home :End :PageUp :PageDown]
       :attrs (fn [state {:keys [id]}]
                (let [{:keys [open? mounted? inline? disabled? read-only? required?]} state]
                  (merge
                    {:id (str id "-input")
                     :type "text"
                     :autocomplete "off"
                     :autocapitalize "none"
                     :spellcheck "false"
                     :aria-autocomplete "list"
                     :aria-expanded (if open? "true" "false")
                     :aria-controls (when (or mounted? (:list-mounted? state)) (str id "-list"))
                     :aria-required (when required? "true")
                     :readonly (when read-only? true)
                     :disabled (when disabled? true)
                     :value (or (:query state) "")}
                    (store/open-attrs open?)
                    (store/disabled-attrs disabled?))))
       :live (fn [state {:keys [api]}]
               {:aria-activedescendant (p/-active-id api state)})
       :on {:input (fn [^js e {:keys [api]}]
                     (.set-query! ^ComboboxController api (.. e -target -value) {:reason :input-change :event e}))
            :compositionend (fn [^js e {:keys [api]}]
                              (.set-query! ^ComboboxController api (.. e -target -value) {:reason :input-change :event e}))
            :keydown (fn [e {:keys [api]}]
                       (.handle-input-keydown! ^ComboboxController api e))
            :focusout (fn [^js e {:keys [api store instance]}]
                        (let [st (store/store-get store)
                              ^js next-el (.-relatedTarget e)]
                          (when (and (not (:inline? st)) (:open? st))
                            (let [el-fn (get-in instance [:ctx :element])
                                  owns? (and next-el
                                             (or (when-let [inp (el-fn :input)] (dom/composed-contains? inp next-el))
                                                 (when-let [trig (el-fn :trigger)] (dom/composed-contains? trig next-el))
                                                 (when-let [clr (el-fn :clear)] (dom/composed-contains? clr next-el))
                                                 (when-let [cnt (el-fn :content)] (dom/composed-contains? cnt next-el))))]
                              (when (and (not owns?) (or next-el (not (.hasFocus js/document))))
                                (p/-close! api {:reason :focus-out :event e :focus? false}))))))}
       :bind (fn [^js el {:keys [store]}]
               (let [sync-val! (fn []
                                 (let [q (or (:query (store/store-get store)) "")]
                                   (when (not= (.-value el) q)
                                     (set! (.-value el) q))))
                     unsub (store/store-subscribe store
                             (fn [{:keys [changed]}]
                               (when (contains? changed :query)
                                 (sync-val!)))
                             {})]
                 (sync-val!)
                 unsub))}

      :trigger
      {:state (fn [state _]
                {:open? (:open? state)
                 :disabled? (:disabled? state)})
       :attrs (fn [state {:keys [id]}]
                (let [{:keys [open? mounted? inline? disabled?]} state]
                  (merge
                    {:type "button"
                     :tabindex "-1"
                     :aria-expanded (if open? "true" "false")
                     :aria-controls (when (or mounted? (:list-mounted? state)) (str id "-list"))
                     :disabled (when disabled? true)}
                    (store/open-attrs open?)
                    (store/disabled-attrs disabled?))))
       :on {:mousedown (fn [^js e _] (.preventDefault e))}
       :press (fn [{:keys [api instance]} event]
                (when-let [inp ((get-in instance [:ctx :element]) :input)]
                  (dom/move-focus! inp {:prevent-scroll? true}))
                (p/-toggle! api {:reason :trigger-press :event event}))}

      :content
      (store/compose-slot
        (popup/popup-content-slot {:role nil :modal-attr? false})
        {:role nil
         :present (fn [state {:keys [props]}]
                    (if (:inline? state)
                      (boolean (or (:open? state) (:keep-mounted? props)))
                      (boolean (or (:mounted? state) (:keep-mounted? props)))))
         :attrs (fn [state {:keys [id]}]
                  (if (:inline? state)
                    (merge
                      {:id (str id "-content")
                       :tabindex nil
                       :aria-labelledby nil
                       :aria-describedby nil
                       :aria-modal nil
                       :hidden (when-not (:open? state) true)}
                      (store/open-attrs (:open? state)))
                    {:aria-labelledby nil
                     :aria-describedby nil
                     :aria-modal nil}))
         :bind (fn [el {:keys [api store] :as part}]
                 (if (:inline? (store/store-get store))
                   (fn [])
                   (p/-popup-bind-content api el part)))})

      :list
      {:role "listbox"
       :keys {:none "keyboard navigation handled on :input"}
       :attrs (fn [state {:keys [id]}]
                {:id (str id "-list")
                 :tabindex "-1"
                 :aria-multiselectable (when (:multiple? state) "true")})
       :bind (fn [_ {:keys [store]}]
               (store/store-set! store {:list-mounted? true})
               (fn []
                 (store/store-set! store {:list-mounted? false})))}

      :item
      {:role "option"
       :focus :active-descendant
       :selects {:value (fn [{:keys [key]}] [key])
                 :highlighted (fn [{:keys [key]}] [key])}
       :state (fn [state {:keys [key props api]}]
                {:selected? (p/-selected? api state key)
                 :highlighted? (= (:highlighted state) key)
                 :disabled? (boolean (or (:disabled? state) (:disabled? props)))})
       :attrs (fn [state {:keys [key props api el]}]
                (let [selected? (p/-selected? api state key)
                      disabled? (boolean (or (:disabled? state) (:disabled? props)))
                      fq (.filter-query ^ComboboxController api)
                      visible? (if (or (= :none (:filter state)) (str/blank? fq))
                                 true
                                 (p/-matches-part? api {:key key :props props :el el}))]
                  (merge
                    {:id (p/-option-id api key)
                     :tabindex "-1"
                     :aria-selected (if selected? "true" "false")
                     :hidden (when-not visible? true)
                     :data-selected (when selected? "")}
                    (store/disabled-attrs disabled?))))
       :live (fn [state {:keys [key]}]
               {:data-highlighted (when (= (:highlighted state) key) "")})
       :on {:mousedown (fn [^js e _]
                         (.preventDefault e))
            :pointerenter (fn [^js e {:keys [api key props store]}]
                            (when-not (or (= "touch" (.-pointerType e))
                                          (:disabled? (store/store-get store))
                                          (:disabled? props))
                              (listbox/without-scroll #(p/-highlight! api key))))}
       :press (fn [{:keys [api key props store]} event]
                (when-not (or (:disabled? (store/store-get store)) (:disabled? props))
                  (.select-item! ^ComboboxController api key {:reason :item-press :event event})))
       :bind (fn [_ {:keys [api key] :as part}]
               (let [^ComboboxController ctrl api]
                 (.on-item-mount! ctrl key part)
                 (.queue-settle! ctrl false)
                 (fn [] (.queue-settle! ctrl false))))}

      :create
      {:role "option"
       :focus :active-descendant
       :selects {:highlighted (fn [_] [create-key])}
       :present (fn [state {:keys [api props]}]
                  (boolean (or (:keep-mounted? props)
                               (.create-visible? ^ComboboxController api state props))))
       :state (fn [state _]
                {:query (str/trim (or (:query state) ""))
                 :highlighted? (= (:highlighted state) create-key)})
       :attrs (fn [state {:keys [id]}]
                (merge
                  {:id (str id "-create")
                   :tabindex "-1"
                   :aria-selected "false"}
                  (store/disabled-attrs (boolean (or (:disabled? state) (:read-only? state))))))
       :live (fn [state _]
               {:data-highlighted (when (= (:highlighted state) create-key) "")})
       :on {:mousedown (fn [^js e _]
                         (.preventDefault e))
            :pointerenter (fn [^js e {:keys [api store]}]
                            (when-not (or (= "touch" (.-pointerType e))
                                          (:disabled? (store/store-get store)))
                              (listbox/without-scroll #(p/-highlight! api create-key))))}
       :press (fn [{:keys [api]} event]
                (.trigger-create! ^ComboboxController api {:reason :item-press :event event}))
       :bind (fn [_ {:keys [api key] :as part}]
               (let [^ComboboxController ctrl api]
                 (.on-item-mount! ctrl key part)
                 (.queue-settle! ctrl false)
                 (fn [] (.queue-settle! ctrl false))))}

      :empty
      {:present (fn [_ {:keys [api props]}]
                  (boolean (or (:keep-mounted? props)
                               (empty? (p/-visible-items api)))))
       :attrs (fn [_ _] {:data-empty ""})}

      :clear
      {:present (fn [state {:keys [props]}]
                  (let [has-val? (if (:multiple? state)
                                   (boolean (seq (:value state)))
                                   (some? (:value state)))
                        has-q? (not (str/blank? (:query state)))]
                    (boolean (or (:keep-mounted? props)
                                 (and (not (:disabled? state))
                                      (not (:read-only? state))
                                      (or has-val? has-q?))))))
       :attrs (fn [state _]
                (let [disabled? (or (:disabled? state) (:read-only? state))]
                  (merge
                    {:type "button"
                     :tabindex "-1"
                     :aria-label "Clear"
                     :disabled (when disabled? true)}
                    (store/disabled-attrs disabled?))))
       :on {:mousedown (fn [^js e _] (.preventDefault e))}
       :press (fn [{:keys [api]} event]
                (.clear-all! ^ComboboxController api {:reason :clear-press :event event}))}

      :arrow
      (popup/popup-arrow-slot)}}))
