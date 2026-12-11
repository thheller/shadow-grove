(ns shadow.grove.ui.primitives.toolbar
  "Accessible toolbar primitive (`role=\"toolbar\"`) with single-tab-stop roving focus across
   buttons, links, caret-aware inputs, nested toggles, and `<fieldset>` disabled inheritance.

   Exports:
   - `focus!` — `(focus! ctrl)` / `(focus! ctrl item-key)` moves focus into the toolbar.
   - `primitive` — `define-primitive` spec (`::toolbar`, live `#{:stop}`).

   Options:
   - Static (`ui/use`): `:loop?` (`true`).
   - Synced (`ui/sync!`): `:orientation` (`:horizontal` | `:vertical`), `:disabled?` (`false`).

   Slots & Props:
   - `:root` — container (`role=\"toolbar\"`, `aria-orientation`, `data-orientation`,
     `data-disabled`).
   - `:button` (`{:id k :disabled? bool :group-disabled? bool :focusable-when-disabled? true}`)
     — native or custom button (`role=\"button\"` if non-native, roving `tabindex`,
     `aria-disabled`/`disabled`, `data-disabled`, `data-orientation`).
   - `:link` (`{:id k :disabled? bool :group-disabled? bool :focusable-when-disabled? true}`)
     — link (`roving tabindex`, `aria-disabled`, `data-disabled`, `data-orientation`).
   - `:input` (`{:id k :disabled? bool :group-disabled? bool :focusable-when-disabled? true}`)
     — caret-aware input/textarea (`roving tabindex`, `disabled` or `readonly`+`aria-disabled`,
     `data-disabled`, `data-orientation`).
   - `:group` (`{:disabled? bool}`) — sub-group (`role=\"group\"`, `data-disabled`,
     `data-orientation`).
   - `:separator` — divider (`role=\"separator\"`, perpendicular `aria-orientation` /
     `data-orientation`).
   - Nested `toggle/primitive` or `toggle/group-primitive` join via `{:toolbar tb}`.
   - No `ui/when-present` slots; no CSS custom vars.

   Events:
   - None emitted directly; native `:on-click` or composed `button`/`toggle` primitives handle
     activation while disabled items block click/pointerdown/Enter/Space in capture phase.

   Example:
     (defc editor-toolbar []
       (ref tb (ui/use toolbar/primitive {:orientation :horizontal}))
       (ref bold (ui/use toggle/primitive {:toolbar tb}))
       (render
         (<< [:div {:aria-label \"Formatting\" :ui/part [tb :root]}
              [:button {:ui/part [tb :button {:id :undo}]} \"Undo\"]
              [:div {:ui/part [tb :separator]}]
              [:button {:ui/part [bold :root]} \"Bold\"]
              [:input {:type \"text\" :ui/part [tb :input {:id :find}]}]])))"
  (:require
    [shadow.cljs.modern :as modern]
    [shadow.grove.ui.behavior.roving :as roving]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.math :as math]
    [shadow.grove.ui.protocols :as p]
    [shadow.grove.ui.store :as store]))

(defn across [orientation]
  (if (= orientation :vertical) :horizontal :vertical))

(defn toolbar-disabled? [state]
  (boolean (or (:disabled? state) (:form-disabled? state))))

(defn item-disabled? [state props]
  (boolean (or (:disabled? props) (:group-disabled? props) (toolbar-disabled? state))))

(defn item-focusable? [state props]
  (or (not (item-disabled? state props))
      (if (contains? props :focusable-when-disabled?)
        (boolean (:focusable-when-disabled? props))
        true)))

(defn element-of [state key]
  (or (get-in state [:elements key])
      (if (:bound? state) :button :unknown)))

(def refused-keys
  #{"Enter" " " "ArrowUp" "ArrowDown" "ArrowLeft" "ArrowRight"})

(defn text-input-el? [^js el]
  (boolean
    (and el
         (or (and (exists? js/HTMLInputElement) (instance? js/HTMLInputElement el))
             (and (exists? js/HTMLTextAreaElement) (instance? js/HTMLTextAreaElement el))))))

(defn place-caret! [^js el forward?]
  (when (and (text-input-el? el) (some? (.-selectionStart el)))
    (let [at (if forward? (.-length (.-value el)) 0)]
      (try (.setSelectionRange el at at) (catch :default _)))))

(defn field-keeps? [^js event ^js el]
  (if-not (text-input-el? el)
    false
    (math/field-keeps-key? (.-key event)
      {:start (.-selectionStart el)
       :end (.-selectionEnd el)
       :length (.-length (.-value el))
       :rtl? (dom/is-rtl? el)
       :uses-up-down? (or (and (exists? js/HTMLTextAreaElement) (instance? js/HTMLTextAreaElement el))
                          (= "number" (.-type el)))})))

(defn roving-key-for [slot part-key]
  [slot part-key])

(modern/defclass ToolbarController
  (field ctx)
  (field store)
  (field options-fn)
  (field props-fn)
  (field roving)
  (field fields)
  (field own-items)
  (field external-els)
  (field external-keys)
  (field ^boolean check-queued? false)
  (field ^boolean destroyed? false)

  (constructor [this init-ctx]
    (let [st (:store init-ctx)
          opt-fn (:options init-ctx)
          on-destroy (:on-destroy init-ctx)]
      (set! ctx init-ctx)
      (set! store st)
      (set! options-fn opt-fn)
      (set! props-fn (:props init-ctx))
      (set! fields (js/WeakMap.))
      (set! own-items (js/WeakMap.))
      (set! external-els (js/Map.))
      (set! external-keys {})
      (set! check-queued? false)
      (set! destroyed? false)
      (set! roving
        (roving/create-roving-focus init-ctx
          {:slot nil
           :key :stop
           :orientation #(or (:orientation (store/store-get st)) :horizontal)
           :loop? #(if (contains? (opt-fn) :loop?) (boolean (:loop? (opt-fn))) true)
           :remember? true
           :disabled? (fn [entry]
                        (boolean (when-let [f (:disabled-fn (:props entry))] (f))))
           :focusable? (fn [entry]
                         (let [f (:focusable-fn (:props entry))]
                           (if (fn? f) (boolean (f)) true)))}))
      (on-destroy
        (fn []
          (set! destroyed? true)))))

  Object
  (orientation [_]
    (or (:orientation (store/store-get store)) :horizontal))

  (disabled? [_]
    (toolbar-disabled? (store/store-get store)))

  (set-element! [_ k ^js el]
    (let [kind (dom/button-element el)
          els (:elements (store/store-get store))]
      (when (not= (or (get els k) :button) kind)
        (store/store-set! store {:elements (assoc els k kind)}))))

  (is-stop? [_ state rk disabled? focusable?]
    (let [effective-rk (get external-keys rk rk)]
      (= "0" (p/-roving-tab-index roving state
               {:key effective-rk
                :props {:disabled-fn (constantly disabled?)
                        :focusable-fn (constantly focusable?)}}))))

  (move! [this ^js event ^js el]
    (let [keeps-fn (when el (.get fields el))]
      (when-not (or (.-shiftKey event) (and (fn? keeps-fn) (keeps-fn event)))
        (when-let [moved (p/-roving-keydown roving event el)]
          (when (and (not= (:key moved) (:from moved)) (:el moved))
            (let [step (math/step-for (.-key event) (.orientation this) (dom/is-rtl? el))
                  forward? (or (= step :last) (and (number? step) (pos? step)))]
              (place-caret! (:el moved) forward?)))
          moved))))

  (join! [this part ^js el keeps-fn]
    (let [slot (:slot part)
          pkey (:key part)
          rk (roving-key-for slot pkey)
          inst (:instance part)
          cur-props (fn [] (or (props-fn slot pkey) {}))
          dis-fn (fn [] (item-disabled? (store/store-get store) (cur-props)))
          foc-fn (fn [] (item-focusable? (store/store-get store) (cur-props)))
          join-fn (fn []
                    (p/-roving-bind roving el {:key rk :props {:disabled-fn dis-fn :focusable-fn foc-fn}}))
          rec (volatile! {:rk rk :join join-fn :leave nil})]
      (if (.has external-els el)
        (set! external-keys (assoc external-keys rk (.get external-els el)))
        (vswap! rec assoc :leave (join-fn)))
      (.set own-items el rec)
      (when (fn? keeps-fn)
        (.set fields el keeps-fn))
      (let [rules (volatile! [(dis-fn) (foc-fn)])
            unwatch (store/on-part-props inst [slot pkey]
                      (fn [_]
                        (let [next-rules [(dis-fn) (foc-fn)]]
                          (when (not= next-rules @rules)
                            (vreset! rules next-rules)
                            (p/-scope-queue-check! this)))))
            refuse! (fn [^js event]
                      (when (dis-fn)
                        (if (instance? js/KeyboardEvent event)
                          (when (contains? refused-keys (.-key event))
                            (.move! this event el)
                            (when-not (and (fn? keeps-fn) (keeps-fn event))
                              (.preventDefault event))
                            (.stopImmediatePropagation event))
                          (do
                            (when (not= "pointerdown" (.-type event))
                              (.preventDefault event))
                            (.stopImmediatePropagation event)))))
            offs [(dom/on el "click" refuse! true)
                  (dom/on el "pointerdown" refuse! true)
                  (dom/on el "keydown" refuse! true)]]
        (fn []
          (when unwatch (unwatch))
          (when-let [leave (:leave @rec)]
            (leave))
          (when (identical? (.get own-items el) rec)
            (.delete own-items el)
            (set! external-keys (dissoc external-keys rk)))
          (when (identical? (.get fields el) keeps-fn)
            (.delete fields el))
          (doseq [off offs] (when off (off)))))))

  p/IRoving
  (-roving-items [_] (p/-roving-items roving))
  (-roving-check! [_] (p/-roving-check! roving))
  (-roving-tab-index [_ state part] (p/-roving-tab-index roving state part))
  (-roving-focus! [_ item-key] (p/-roving-focus! roving item-key))
  (-roving-keydown [this event el] (.move! this event el))
  (-roving-bind [_ el part] (p/-roving-bind roving el part))

  p/IRovingScope
  (-scope-register! [_ ^js el item]
    ;; If a toggle/external primitive shares an element with a toolbar slot,
    ;; suspend the toolbar slot's own roving entry and mirror the toggle's stop key
    ;; so both channels agree on tabindex="0"/"-1".
    (let [ext-key (:key item)]
      (when-let [own (.get own-items el)]
        (when-let [lv (:leave @own)]
          (lv)
          (vswap! own assoc :leave nil))
        (set! external-keys (assoc external-keys (:rk @own) ext-key)))
      (.set external-els el ext-key)
      (let [leave (p/-roving-bind roving el {:key ext-key
                                             :props {:disabled-fn (:disabled-fn item)
                                                     :focusable-fn (or (:focusable-fn item) (constantly true))}})]
        (fn []
          (when leave (leave))
          (.delete external-els el)
          (when-let [own (.get own-items el)]
            (set! external-keys (dissoc external-keys (:rk @own)))
            (when (and (nil? (:leave @own)) (fn? (:join @own)))
              (vswap! own assoc :leave ((:join @own)))))))))

  (-scope-claim! [_ item]
    (= "0" (p/-roving-tab-index roving (store/store-get store)
             {:key (:key item)
              :props {:disabled-fn (:disabled-fn item)
                      :focusable-fn (or (:focusable-fn item) (constantly true))}})))

  (-scope-queue-check! [_]
    (when (and (not destroyed?) (not check-queued?))
      (set! check-queued? true)
      (js/queueMicrotask
        (fn []
          (set! check-queued? false)
          (when-not destroyed?
            (p/-roving-check! roving))))))

  (-scope-keydown [this event el]
    (.move! this event el))

  (-scope-stop [_]
    (:stop (store/store-get store)))

  (-scope-subscribe [_ listener]
    (store/store-subscribe store listener {}))

  (-scope-orientation [this]
    (.orientation this))

  (-scope-disabled? [this]
    (.disabled? this)))

(defn focus!
  "Moves focus to the toolbar's active tab-stop item (last focused or first focusable)."
  ([ctrl] (focus! ctrl nil))
  ([ctrl item-key]
   (when-let [inst (if (satisfies? p/IPrimitiveHandle ctrl) (p/-unwrap-instance ctrl) ctrl)]
     (p/-roving-focus! (:api inst) item-key))))

(defn item-common-attrs [state slot pkey props ^ToolbarController api]
  (let [dis? (item-disabled? state props)
        foc? (item-focusable? state props)
        rk (roving-key-for slot pkey)]
    {:disabled? dis?
     :focusable? foc?
     :tabindex (when foc?
                 (if (.is-stop? api state rk dis? foc?) "0" "-1"))
     :data {:data-disabled (when dis? "")
            :data-orientation (name (:orientation state))}}))

(def primitive
  (store/define-primitive
    {:name ::toolbar
     :live #{:stop}
     :state (fn [opts]
              {:orientation (if (= :vertical (:orientation opts)) :vertical :horizontal)
               :disabled? (boolean (:disabled? opts))
               :form-disabled? false
               :stop nil
               :elements {}
               :bound? false})
     :sync (fn [_state opts]
             {:orientation (if (= :vertical (:orientation opts)) :vertical :horizontal)
              :disabled? (boolean (:disabled? opts))})
     :api (fn [ctx]
            (ToolbarController. ctx))
     :slots
     {:root
      {:role "toolbar"
       :keys (fn [state]
               (if (= :vertical (:orientation state))
                 [:ArrowUp :ArrowDown :Home :End]
                 [:ArrowLeft :ArrowRight :Home :End]))
       :state (fn [state _]
                {:orientation (:orientation state)
                 :disabled? (toolbar-disabled? state)})
       :attrs (fn [state _]
                {:aria-orientation (name (:orientation state))
                 :data-orientation (name (:orientation state))
                 :data-disabled (when (toolbar-disabled? state) "")})
       :on {:keydown (fn [^js event {:keys [api]}]
                       (.move! ^ToolbarController api event (.-target event)))}
       :bind (fn [el {:keys [store]}]
               (store/store-set! store {:bound? true})
               (let [unwatch (dom/watch-form-disabled! el store)]
                 (fn []
                   (when unwatch (unwatch))
                   (store/store-set! store {:bound? false}))))}

      :button
      {:role (fn [state {:keys [key]}]
               (when (= :other (element-of state key))
                 "button"))
       :roles ["button"]
       :focus :roving
       :press {:none "Author click or composed primitive handles activation; Enter/Space on non-native elements synthesize click."}
       :selects {:stop (store/by-value (fn [{:keys [slot key]}] [(roving-key-for slot key) nil]))
                 :elements (fn [{:keys [key]}] [key])}
       :state (fn [state {:keys [props]}]
                {:disabled? (item-disabled? state props)
                 :orientation (:orientation state)})
       :attrs (fn [state {:keys [slot key props api]}]
                (let [{:keys [disabled? focusable? data]} (item-common-attrs state slot key props api)]
                  (merge
                    (dom/button-element-attrs (element-of state key)
                      {:type "button"
                       :disabled? disabled?
                       :focusable? focusable?})
                    data)))
       :live (fn [state {:keys [slot key props api]}]
               (let [{:keys [tabindex]} (item-common-attrs state slot key props api)]
                 {:tabindex tabindex}))
       :on {:keydown (fn [event {:keys [el]}] (dom/button-keydown! event el))
            :keyup (fn [event {:keys [el]}] (dom/button-keyup! event el))}
       :bind (fn [el {:keys [key api] :as part}]
               (.set-element! ^ToolbarController api key el)
               (.join! ^ToolbarController api part el nil))}

      :link
      {:selects {:stop (store/by-value (fn [{:keys [slot key]}] [(roving-key-for slot key) nil]))
                 :elements []
                 :bound? []}
       :state (fn [state {:keys [props]}]
                {:disabled? (item-disabled? state props)
                 :orientation (:orientation state)})
       :attrs (fn [state {:keys [slot key props api]}]
                (let [{:keys [disabled? data]} (item-common-attrs state slot key props api)]
                  (merge
                    {:aria-disabled (when disabled? "true")}
                    data)))
       :live (fn [state {:keys [slot key props api]}]
               (let [{:keys [tabindex]} (item-common-attrs state slot key props api)]
                 {:tabindex tabindex}))
       :bind (fn [el {:keys [api] :as part}]
               (.join! ^ToolbarController api part el nil))}

      :input
      {:selects {:stop (store/by-value (fn [{:keys [slot key]}] [(roving-key-for slot key) nil]))
                 :elements []
                 :bound? []}
       :state (fn [state {:keys [props]}]
                {:disabled? (item-disabled? state props)
                 :orientation (:orientation state)})
       :attrs (fn [state {:keys [slot key props api]}]
                (let [{:keys [disabled? focusable? data]} (item-common-attrs state slot key props api)
                      native-dis? (and disabled? (not focusable?))]
                  (merge
                    {:disabled (when native-dis? true)
                     :readonly (when (and disabled? (not native-dis?)) true)
                     :aria-disabled (when (and disabled? (not native-dis?)) "true")}
                    data)))
       :live (fn [state {:keys [slot key props api]}]
               (let [{:keys [tabindex]} (item-common-attrs state slot key props api)]
                 {:tabindex tabindex}))
       :bind (fn [el {:keys [api] :as part}]
               (.join! ^ToolbarController api part el #(field-keeps? % el)))}

      :group
      {:role "group"
       :state (fn [state {:keys [props]}]
                {:disabled? (boolean (or (:disabled? props) (toolbar-disabled? state)))
                 :orientation (:orientation state)})
       :attrs (fn [state {:keys [props]}]
                {:data-disabled (when (or (:disabled? props) (toolbar-disabled? state)) "")
                 :data-orientation (name (:orientation state))})}

      :separator
      {:role "separator"
       :state (fn [state _]
                {:orientation (across (:orientation state))})
       :attrs (fn [state _]
                (let [o (name (across (:orientation state)))]
                  {:aria-orientation o
                   :data-orientation o}))}}}))
