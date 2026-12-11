(ns shadow.grove.ui.primitives.autocomplete
  "Accessible Autocomplete primitive (`role=\"combobox\"` / `role=\"listbox\"` / `role=\"option\"`)
   with free-text `:value`, suggestion filtering, optional inline completion, and popup or inline list.

   Exports: `primitive` (`::autocomplete`).

   Options:
   - Static (`ui/use`): `:id`, `:default-open?` (`false`, or `true` when `:inline?`),
     `:default-value` (`\"\"`), `:default-payload`, `:initial-focus`, `:final-focus` (`:trigger`),
     `:outside-press`, `:modal?`, `:trap-focus?`, `:positioned?`, `:on-open-change`,
     `:on-value-change`, `:on-value-commit`, `:on-submit`, `:on-dismiss-attempt`.
   - Synced (`ui/sync!`): `:open?`, `:value` (controlled), `:inline?` (`false`), `:filter`
     (`:contains` | `:starts-with` | `:fuzzy` | `:none` | fn), `:inline-complete?` (`false`),
     `:auto-highlight?` (`false`), `:open-on-focus?` (`false`), `:submit-on-select?` (`false`),
     `:disabled?`, `:read-only?`, `:required?` (`false`), `:name`, `:form`, `:loop?` (`true`),
     `:anchor`, `:side` (`:bottom`), `:align` (`:start`), `:side-offset`, `:align-offset`,
     `:collision-padding`, `:arrow-padding`, `:close-on-anchor-hidden?` (`true`), `:dismissible?` (`true`).

   Slots & Props:
   - `:root` (`data-open`/`data-closed`, `data-disabled`, `data-inline`), `:label` (`:for` -> `:input`).
   - `:input` (`role=\"combobox\"`, `aria-autocomplete`, `aria-expanded`, `aria-controls`,
     `aria-activedescendant`, `data-open`/`data-closed`, `data-disabled`), `:trigger`.
   - `:clear` (`ui/when-present`, `:keep-mounted?`), `:empty` (`ui/when-present`, `:keep-mounted?`, `data-empty`).
   - `:content` (`ui/when-present`, props `:keep-mounted?`, `:anchor`, `:side`, `:align`, `:side-offset`,
     `:align-offset`, `:collision-padding`, `:arrow-padding`) — `data-open`/`data-closed`, `data-side`,
     `data-align`, `data-starting-style`/`data-ending-style`; `--available-width`, `--available-height`,
     `--anchor-width`, `--anchor-height`, `--transform-origin`, `--arrow-offset`.
   - `:list` (`role=\"listbox\"`), `:item` (keyed `:value`/`:id`/`:index`, props `:label`, `:disabled?`;
     `role=\"option\"`, `aria-selected`, `hidden`, `data-highlighted`, `data-disabled`),
     `:arrow` (`aria-hidden=\"true\"`, `data-side`, `data-align`, `--arrow-offset`).

   Events: `::autocomplete/value-change`, `::autocomplete/open-change`,
   `::autocomplete/value-commit`, `::autocomplete/submit` (`{:value :reason :source}`),
   `::autocomplete/dismiss-attempt` (`{:reason}`).

   Example:
   ```clojure
   (defc search-box [q]
     (ref ac (ui/use autocomplete/primitive {:open-on-focus? true}))
     (hook (ui/sync! ac {:value q}))
     (render
       (<< [:div {:ui/part [ac :root]}
            [:input {:ui/part [ac :input]}]
            (ui/when-present [ac :content]
              (<< [:div {:ui/part [ac :content]}
                   [:ul {:ui/part [ac :list]}
                    [:li {:ui/part [ac :item {:value \"clj\"}]} \"Clojure\"]]]))])))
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

(defn step-for-autocomplete [^js e]
  (let [k (.-key e)]
    (cond
      (= k "ArrowDown") 1
      (= k "ArrowUp") -1
      (= k "PageDown") 10
      (= k "PageUp") -10
      :else nil)))

(modern/defclass AutocompleteController
  (field env)
  (field store)
  (field options-fn)
  (field change-fn)
  (field commit-fn)
  (field element-fn)
  (field dispatch-fn)
  (field listbox)
  (field popup)
  (field ^boolean settle-queued? false)
  (field ^boolean settle-fresh? false)
  (field ^boolean destroyed? false)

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
                :query (fn [] (or (:query (store/store-get st)) ""))
                :filter (fn [] (:filter (store/store-get st)))})
          pop (popup/create-popup ctx
                {:preset :combobox
                 :trigger-slot :input
                 :modality-keys (fn [] [(el-fn :input)])
                 :contains? (fn [target _]
                              (boolean
                                (or (when-let [t (el-fn :trigger)] (dom/composed-contains? t target))
                                    (when-let [c (el-fn :clear)] (dom/composed-contains? c target)))))
                 :on-open-change (fn [open?]
                                   (when-not (:inline? (store/store-get st))
                                     (if open?
                                       (.queue-settle! this true)
                                       (do
                                         (p/-highlight! lb nil)
                                         (when-let [^js cel (el-fn :content)]
                                           (when (dom/composed-contains? cel (dom/active-element))
                                             (when-let [^js inp (el-fn :input)]
                                               (dom/restore-focus! inp))))))))})]
      (set! env (:env ctx))
      (set! store st)
      (set! options-fn opt-fn)
      (set! change-fn (:change ctx))
      (set! commit-fn (:commit ctx))
      (set! element-fn el-fn)
      (set! dispatch-fn (:dispatch ctx))
      (set! listbox lb)
      (set! popup pop)
      (set! settle-queued? false)
      (set! settle-fresh? false)
      (set! destroyed? false)
      (let [unsub (store/store-subscribe st
                    (fn [{:keys [changed next]}]
                      (when (or (contains? changed :query)
                                (contains? changed :open?))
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
  (editable? [_]
    (let [st (store/store-get store)]
      (and (not (:disabled? st)) (not (:read-only? st)))))

  (completion-for [_ text]
    (let [needle (math/fold-text text)]
      (when (seq needle)
        (some (fn [entry]
                (let [lbl (listbox/item-label entry)]
                  (when (str/starts-with? (math/fold-text lbl) needle)
                    {:key (:key entry) :label lbl})))
          (p/-enabled-items listbox)))))

  (settle-highlight! [this fresh?]
    (let [st (store/store-get store)]
      (when (and (not destroyed?) (:open? st))
        (let [items (p/-enabled-items listbox)
              cur (:highlighted st)
              kept? (and (some? cur) (some #(= (:key %) cur) items))
              auto? (or (:auto-highlight? st) (:inline-complete? st))
              q (or (:query st) "")
              target (when (and auto? (not (str/blank? q)))
                       (if (:inline-complete? st)
                         (or (:key (.completion-for this q))
                             (:key (first items)))
                         (:key (first items))))]
          (cond
            (some? target)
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

  (fill-in! [_ k ^js event]
    (when-let [entry (some #(when (= (:key %) k) %) (p/-enabled-items listbox))]
      (let [lbl (listbox/item-label entry)
            q (or (:query (store/store-get store)) "")]
        (when (change-fn :value lbl {:reason :list-navigation :event event})
          (when-let [^js inp (element-fn :input)]
            (set! (.-value inp) lbl)
            (let [start (if (str/starts-with? (math/fold-text lbl) (math/fold-text q))
                          (count q)
                          (count lbl))]
              (when (fn? (.-setSelectionRange inp))
                (.setSelectionRange inp start (count lbl)))))))))

  (move-highlight! [this step ^js event]
    (let [k (p/-move! listbox step)]
      (when (and (some? k) (:inline-complete? (store/store-get store)))
        (.fill-in! this k event))
      k))

  (submit! [_ ^js event]
    (let [val (:value (store/store-get store))
          canceled? (dispatch-fn :on-submit val {:reason :submit :event event})]
      (not (or canceled? (and event (.-defaultPrevented event))))))

  (select-item! [this k ^js event]
    (when (.editable? this)
      (when-let [entry (some #(when (= (:key %) k) %) (p/-enabled-items listbox))]
        (let [lbl (listbox/item-label entry)
              st (store/store-get store)]
          (store/store-set! store {:query lbl})
          (change-fn :value lbl {:reason :item-press :event event})
          (when-let [^js inp (element-fn :input)]
            (when (not= (.-value inp) lbl)
              (set! (.-value inp) lbl)))
          (when-not (:inline? st)
            (p/-close! popup {:reason :item-select :event event :focus? true}))
          true))))

  (press-item! [this k ^js event]
    (when (.select-item! this k event)
      (when (:submit-on-select? (options-fn))
        (.submit! this event))))

  (typed! [this ^js inp ^js event]
    (when (.editable? this)
      (let [st (store/store-get store)
            text (.-value inp)
            ins-type (when event (.-inputType event))
            completing? (and (:inline-complete? st)
                             (not (dom/is-composing? event))
                             (string? ins-type)
                             (str/starts-with? ins-type "insert")
                             (not= ins-type "insertReplacementText")
                             (= (.-selectionEnd inp) (count text)))
            match (when completing? (.completion-for this text))
            completed (if match
                        (str text (subs (:label match) (count text)))
                        text)]
        (store/store-set! store {:query text})
        (change-fn :value completed {:reason :input-change :event event})
        (when (and match (not= completed text))
          (set! (.-value inp) completed)
          (when (fn? (.-setSelectionRange inp))
            (.setSelectionRange inp (count text) (count completed))))
        (when (and (not (:inline? st)) (not (:open? st)))
          (p/-open! popup {:reason :input-change :event event :opener :keyboard}))
        (.queue-settle! this true))))

  (clear-all! [this details]
    (when (.editable? this)
      (let [st (store/store-get store)]
        (store/store-set! store {:query ""})
        (when (not= "" (:value st))
          (change-fn :value "" details))
        (when-let [^js inp (element-fn :input)]
          (set! (.-value inp) "")
          (dom/move-focus! inp {:prevent-scroll? true})))))

  (handle-input-keydown! [this ^js e]
    (when-not (or (.-defaultPrevented e) (dom/is-composing? e))
      (let [st (store/store-get store)
            k (.-key e)
            open? (:open? st)
            step (step-for-autocomplete e)]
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
              (.move-highlight! this step e)
              (when-not (:inline? st)
                (p/-open! this {:reason :arrow-key :event e :opener :keyboard})
                (js/queueMicrotask #(.move-highlight! this (if (neg? step) :last :first) e)))))

          (= k "Enter")
          (let [h (:highlighted st)]
            (if (and open? (some? h))
              (let [^js el (element-fn :item h)]
                (if (and el (.matches el "a[href]"))
                  (do
                    (.preventDefault e)
                    (.click el))
                  (if-not (.select-item! this h e)
                    (.preventDefault e)
                    (when (or (not (:submit-on-select? (options-fn)))
                              (not (.submit! this e)))
                      (.preventDefault e)))))
              (do
                (when (and open? (not (:inline? st)))
                  (p/-close! this {:reason :input-commit :event e :focus? true}))
                (when-not (.submit! this e)
                  (.preventDefault e)))))

          (and (or (= k "ArrowRight") (= k "End"))
               (:inline-complete? st)
               (not= (:value st) (:query st))
               (not (.-shiftKey e)))
          (store/store-set! store {:query (:value st)})

          (= k "Escape")
          (do
            (when (and open? (not= (:value st) (:query st)))
              (let [q (or (:query st) "")]
                (change-fn :value q {:reason :escape-key :event e})
                (when-let [^js inp (element-fn :input)]
                  (set! (.-value inp) q))))
            (when (and open? (not (:inline? st)))
              (.preventDefault e)
              (.stopPropagation e)
              (p/-close! this {:reason :escape-key :event e :focus? true})))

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
      (let [v (or next-v "")]
        (store/store-set! store {:query v})
        (change-fn :value v details))))
  (-commit-value! [this details]
    (when (.editable? this)
      (commit-fn :value (:value (store/store-get store)) details)))

  p/IListbox
  (-option-id [_ item-key] (p/-option-id listbox item-key))
  (-active-id [_ state]
    (when (:open? state)
      (p/-active-id listbox state)))
  (-highlighted [_ state] (p/-highlighted listbox state))
  (-highlight! [_ item-key] (p/-highlight! listbox item-key))
  (-move! [this step] (.move-highlight! this step nil))
  (-visible-items [_] (p/-visible-items listbox))
  (-enabled-items [_] (p/-enabled-items listbox))
  (-matches-part? [_ entry] (p/-matches-part? listbox entry))
  (-listbox-order [_] (p/-listbox-order listbox))
  (-reset-typeahead! [_] (p/-reset-typeahead! listbox))
  (-listbox-keydown [this event _opts] (.handle-input-keydown! this event)))

(def primitive
  (store/define-primitive
    {:name ::autocomplete
     :controlled #{:open? :value}
     :live #{:highlighted}
     :state (fn [opts]
              (let [inline? (boolean (:inline? opts))
                    open? (cond
                            (contains? opts :open?) (boolean (:open? opts))
                            (contains? opts :default-open?) (boolean (:default-open? opts))
                            inline? true
                            :else false)
                    init-val (or (if (contains? opts :value)
                                   (:value opts)
                                   (:default-value opts))
                                 "")]
                (merge (popup/popup-state (assoc opts :open? open?))
                       {:open? open?
                        :mounted? open?
                        :list-mounted? false
                        :inline? inline?
                        :value init-val
                        :query init-val
                        :highlighted nil
                        :filter (or (:filter opts) :contains)
                        :inline-complete? (boolean (:inline-complete? opts))
                        :auto-highlight? (boolean (:auto-highlight? opts))
                        :open-on-focus? (boolean (:open-on-focus? opts))
                        :submit-on-select? (boolean (:submit-on-select? opts))
                        :disabled? (boolean (:disabled? opts))
                        :read-only? (boolean (:read-only? opts))
                        :required? (boolean (:required? opts))
                        :name (:name opts)
                        :form (:form opts)})))
     :sync (fn [state opts]
             (let [inline? (boolean (:inline? opts))
                   next-v (when (contains? opts :value) (or (:value opts) ""))]
               (cond-> (merge (popup/popup-sync state opts)
                              {:inline? inline?
                               :filter (or (:filter opts) :contains)
                               :inline-complete? (boolean (:inline-complete? opts))
                               :auto-highlight? (boolean (:auto-highlight? opts))
                               :open-on-focus? (boolean (:open-on-focus? opts))
                               :submit-on-select? (boolean (:submit-on-select? opts))
                               :disabled? (boolean (:disabled? opts))
                               :read-only? (boolean (:read-only? opts))
                               :required? (boolean (:required? opts))
                               :name (:name opts)
                               :form (:form opts)})
                 (contains? opts :value) (assoc :value next-v :query next-v)
                 (and inline? (contains? opts :open?)) (assoc :mounted? (boolean (:open? opts))))))
     :api (fn [ctx]
            (AutocompleteController. ctx))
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
       :keys [:ArrowDown :ArrowUp :Enter :Escape :Tab :Home :End :PageUp :PageDown :ArrowRight]
       :attrs (fn [state {:keys [id]}]
                (let [{:keys [open? mounted? inline-complete? disabled? read-only? required? name form value]} state]
                  (merge
                    {:id (str id "-input")
                     :type "text"
                     :name name
                     :form form
                     :autocomplete "off"
                     :autocapitalize "none"
                     :spellcheck "false"
                     :aria-autocomplete (if inline-complete? "both" "list")
                     :aria-expanded (if open? "true" "false")
                     :aria-controls (when (or mounted? (:list-mounted? state)) (str id "-list"))
                     :aria-required (when required? "true")
                     :required (when required? true)
                     :readonly (when read-only? true)
                     :disabled (when disabled? true)
                     :value (or value "")}
                    (store/open-attrs open?)
                    (store/disabled-attrs disabled?))))
       :live (fn [state {:keys [api]}]
               {:aria-activedescendant (p/-active-id api state)})
       :on {:input (fn [^js e {:keys [api]}]
                     (.typed! ^AutocompleteController api (.-target e) e))
            :compositionend (fn [^js e {:keys [api]}]
                              (.typed! ^AutocompleteController api (.-target e) e))
            :keydown (fn [e {:keys [api]}]
                       (.handle-input-keydown! ^AutocompleteController api e))
            :focusin (fn [^js e {:keys [api store]}]
                       (let [st (store/store-get store)]
                         (when (and (:open-on-focus? st)
                                    (not (:disabled? st))
                                    (not (:read-only? st))
                                    (not (:open? st)))
                           (p/-open! api {:reason :trigger-focus :event e :opener :keyboard}))))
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
       :press (fn [{:keys [api store]} event]
                (let [st (store/store-get store)]
                  (when (and (not (:inline? st))
                             (not (:open? st))
                             (:open-on-focus? st))
                    (p/-open! api {:reason :trigger-press :event event :opener (dom/source-of event)}))))
       :bind (fn [^js el {:keys [store]}]
               (let [sync-val! (fn []
                                 (let [v (or (:value (store/store-get store)) "")]
                                   (when (not= (.-value el) v)
                                     (set! (.-value el) v))))
                     unsub (store/store-subscribe store
                             (fn [{:keys [changed]}]
                               (when (contains? changed :value)
                                 (sync-val!)))
                             {})]
                 (sync-val!)
                 unsub))}

      :trigger
      {:state (fn [state _]
                {:open? (:open? state)
                 :disabled? (:disabled? state)})
       :attrs (fn [state {:keys [id]}]
                (let [{:keys [open? mounted? disabled?]} state]
                  (merge
                    {:type "button"
                     :tabindex "-1"
                     :aria-expanded (if open? "true" "false")
                     :aria-controls (when (or mounted? (:list-mounted? state)) (str id "-list"))
                     :disabled (when disabled? true)}
                    (store/open-attrs open?)
                    (store/disabled-attrs disabled?))))
       :on {:mousedown (fn [^js e _] (.preventDefault e))}
       :press (fn [{:keys [api store instance]} event]
                (let [inp ((get-in instance [:ctx :element]) :input)]
                  (if (:open? (store/store-get store))
                    (do
                      (when inp (dom/move-focus! inp {:prevent-scroll? true}))
                      (p/-close! api {:reason :trigger-press :event event :focus? false}))
                    (do
                      ;; Open before focusing so :open-on-focus? doesn't open on focus then immediately toggle closed
                      (p/-open! api {:reason :trigger-press :event event :opener :pointer})
                      (when inp (dom/move-focus! inp {:prevent-scroll? true}))))))}

      :clear
      {:present (fn [state {:keys [props]}]
                  (boolean (or (:keep-mounted? props)
                               (and (not (:disabled? state))
                                    (not (:read-only? state))
                                    (not= "" (or (:value state) ""))))))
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
                (.clear-all! ^AutocompleteController api {:reason :clear-press :event event}))}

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
       :attrs (fn [_ {:keys [id]}]
                {:id (str id "-list")
                 :tabindex "-1"})
       :bind (fn [_ {:keys [store]}]
               (store/store-set! store {:list-mounted? true})
               (fn []
                 (store/store-set! store {:list-mounted? false})))}

      :item
      {:role "option"
       :focus :active-descendant
       :selects {:highlighted (fn [{:keys [key]}] [key])}
       :state (fn [state {:keys [key props]}]
                {:highlighted? (= (:highlighted state) key)
                 :disabled? (boolean (or (:disabled? state) (:disabled? props)))})
       :attrs (fn [state {:keys [key props api el]}]
                (let [disabled? (boolean (or (:disabled? state) (:disabled? props)))
                      lbl (listbox/item-label {:key key :props props :el el})
                      selected? (= (:value state) lbl)
                      q (or (:query state) "")
                      visible? (if (or (= :none (:filter state)) (str/blank? q))
                                 true
                                 (p/-matches-part? api {:key key :props props :el el}))]
                  (merge
                    {:id (p/-option-id api key)
                     :tabindex "-1"
                     :aria-selected (if selected? "true" "false")
                     :hidden (when-not visible? true)}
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
                  (.press-item! ^AutocompleteController api key event)))
       :bind (fn [_ {:keys [api]}]
               (let [^AutocompleteController ctrl api]
                 (.queue-settle! ctrl false)
                 (fn [] (.queue-settle! ctrl false))))}

      :empty
      {:present (fn [_ {:keys [api props]}]
                  (boolean (or (:keep-mounted? props)
                               (empty? (p/-visible-items api)))))
       :attrs (fn [_ _] {:data-empty ""})}

      :arrow
      (popup/popup-arrow-slot)}}))
