(ns shadow.grove.ui.primitives.select
  "Accessible single and searchable multi-select listbox/combobox (`role=\"combobox\"` /
   `role=\"listbox\"` / `role=\"option\"`) with Top Layer positioning and live highlight updates.

   Exports:
   - `primitive` — `define-primitive` spec (`::select`, controlled `#{:open? :value :query}`,
     live `#{:highlighted}`).

   Options:
   - Static (`ui/use`): `:default-open?` (`false`), `:default-value` (nil, or `[]` if `:multiple?`),
     `:default-payload`, `:items` (for closed typeahead), `:loop?` (`true`), `:outside-press`
     (`:pointerdown`), `:initial-focus` (`:auto`), `:final-focus` (`:trigger`),
     `:on-open-change`, `:on-value-change`, `:on-value-commit`, `:on-query-change`, `:on-dismiss-attempt`.
   - Synced (`ui/sync!`): `:open?`, `:value`, `:query` (`\"\"`), `:multiple?` (`false`), `:filter`
     (`:contains`/`:starts-with`/`:fuzzy`/`:none`/fn), `:searchable?` (`false`), `:disabled?` (`false`),
     `:modal?`, `:trap-focus?`, `:dismissible?` (`true`), `:anchor`, `:side` (`:bottom`), `:align`
     (`:start`), `:side-offset`, `:align-offset`, `:collision-padding`, `:arrow-padding`, `:close-on-anchor-hidden?`.

   Slots & Props:
   - `:root` — wrapper (`data-open`/`data-closed`, `data-disabled`).
   - `:trigger` (`{:disabled? bool :payload any}`) — `role=\"combobox\"` (unless `:input`), `aria-haspopup=\"listbox\"`,
     `aria-expanded`, `aria-controls`, live `aria-activedescendant`, `data-open`/`data-closed`, `data-disabled`.
   - `:content` (`{:keep-mounted? bool :inline? bool :anchor :side :align ...}`, use `ui/when-present`) —
     Top Layer (`popover=\"manual\"`, `data-open`/`data-closed`, `data-side`, `data-align`, `data-starting-style`/`data-ending-style`).
   - `:input` — search `<input>` (`role=\"combobox\"`, `aria-autocomplete=\"list\"`, live `aria-activedescendant`).
   - `:list` — `role=\"listbox\"`, `aria-multiselectable`, live `aria-activedescendant`.
   - `:item` (`{:value k :label str :keywords [...] :disabled? bool}`) — `role=\"option\"`, `aria-selected`,
     `hidden` when filtered, `data-selected`, live `data-highlighted`, `data-disabled`.
   - `:clear` — reset button (`aria-label=\"Clear selection\"`, `data-disabled`).
   - CSS vars (on `:content`): `--available-width`, `--available-height`, `--anchor-width`,
     `--anchor-height`, `--transform-origin`, `--arrow-offset`.

   Events:
   - `::value-change`, `::value-commit`, `::open-change`, `::query-change` (`{:value :reason :source}`,
     change cancelable via `(ui/cancel! ctrl)`); `::dismiss-attempt` (`{:reason}`).

   Example:
     (defc region-select []
       (ref sel (ui/use select/primitive {:default-value :us-east}))
       (bind {:keys [value]} (ui/sync! sel))
       (render
         (<< [:div {:ui/part [sel :root]}
              [:button {:ui/part [sel :trigger]} (name (or value :none))]
              (ui/when-present [sel :content]
                (<< [:div {:ui/part [sel :content]}
                     [:div {:ui/part [sel :list]}
                      (sg/each [:us-east :eu-west] identity [k]
                        (<< [:div {:ui/part [sel :item {:value k}]} (name k)]))]]))])))"
  (:require
    [clojure.string :as str]
    [shadow.cljs.modern :as modern]
    [shadow.grove.ui.behavior.listbox :as listbox]
    [shadow.grove.ui.behavior.popup :as popup]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.math :as math]
    [shadow.grove.ui.protocols :as p]
    [shadow.grove.ui.store :as store]))

(defn normalize-closed-item [item]
  (when (and (map? item) (not (:disabled? item)))
    (let [v (if (contains? item :value) (:value item) (:key item))
          lbl (or (:label item)
                  (if (keyword? v) (name v) (str v)))]
      {:value v
       :label lbl
       :keywords (:keywords item)})))

(defn item-matches-prefix? [item folded-prefix]
  (or (str/starts-with? (math/fold-text (:label item)) folded-prefix)
      (boolean
        (some #(str/starts-with? (math/fold-text %) folded-prefix)
          (:keywords item)))))

(defn typeahead-scan-items [items prefix start-idx]
  (let [labels (mapv :label items)
        direct (math/typeahead-scan labels prefix start-idx)]
    (if (>= direct 0)
      direct
      (let [n (count items)
            p (math/fold-text prefix)]
        (if (or (zero? n) (str/blank? p))
          -1
          (loop [step 0]
            (if (= step n)
              -1
              (let [idx (mod (+ start-idx step) n)]
                (if (item-matches-prefix? (nth items idx) p)
                  idx
                  (recur (inc step)))))))))))

(modern/defclass SelectController
  (field store)
  (field options-fn)
  (field change-fn)
  (field commit-fn)
  (field element-fn)
  (field listbox)
  (field selection)
  (field popup)
  (field ^number input-count 0)
  (field closed-ta-buf "")
  (field closed-ta-last "")
  (field ^boolean closed-ta-stepping? false)
  (field closed-ta-timer nil)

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
                :query (fn [] (:query (store/store-get st)))
                :filter (fn [] (:filter (store/store-get st)))})
          sel (listbox/create-selection ctx
                {:key :value
                 :multiple? (fn [] (:multiple? (store/store-get st)))
                 :order (fn [] (mapv :key (p/-enabled-items lb)))})
          pop (popup/create-popup ctx
                {:preset :select
                 :modality-keys (fn [] [(el-fn :input) (el-fn :trigger)])
                 :on-show (fn [^js content-el]
                            (js/queueMicrotask
                              (fn []
                                (let [state (store/store-get st)
                                      v (:value state)
                                      enabled-keys (set (map :key (p/-enabled-items lb)))
                                      first-sel (cond
                                                  (and (:multiple? state) (coll? v))
                                                  (some #(when (contains? enabled-keys %) %) v)

                                                  (contains? enabled-keys v)
                                                  v

                                                  :else nil)]
                                  (if (some? first-sel)
                                    (p/-highlight! lb first-sel)
                                    (p/-move! lb :first))
                                  (if-let [inp (el-fn :input)]
                                    (dom/move-focus! inp {:prevent-scroll? true})
                                    (when-let [lst (el-fn :list)]
                                      (dom/move-focus! lst {:prevent-scroll? true})
                                      (when-not (identical? (dom/active-element) lst)
                                        (dom/move-focus! content-el {:prevent-scroll? true}))))))))
                 :on-open-change (fn [open?]
                                   (if open?
                                     (.reset-closed-typeahead! this)
                                     (do
                                       (p/-highlight! lb nil)
                                       (p/-reset-typeahead! lb)
                                       (when (and (not (contains? (opt-fn) :query))
                                                  (seq (:query (store/store-get st))))
                                         (store/store-set! st {:query ""})))))})]
      (set! store st)
      (set! options-fn opt-fn)
      (set! change-fn (:change ctx))
      (set! commit-fn (:commit ctx))
      (set! element-fn el-fn)
      (set! listbox lb)
      (set! selection sel)
      (set! popup pop)
      (set! input-count 0)
      (on-destroy #(.reset-closed-typeahead! this))))

  Object
  (bind-input! [_]
    (set! input-count (inc input-count))
    (store/store-set! store {:input-mounted? true :has-input? true})
    (fn []
      (set! input-count (max 0 (dec input-count)))
      (when (zero? input-count)
        (store/store-set! store {:input-mounted? false
                                 :has-input? (boolean (:searchable? (options-fn)))}))))

  (reset-closed-typeahead! [_]
    (set! closed-ta-buf "")
    (set! closed-ta-last "")
    (set! closed-ta-stepping? false)
    (when closed-ta-timer
      (js/clearTimeout closed-ta-timer)
      (set! closed-ta-timer nil)))

  (closed-enabled-items [_]
    (let [opt-items (:items (options-fn))]
      (if (some? opt-items)
        (into [] (keep normalize-closed-item) opt-items)
        (mapv (fn [entry]
                {:value (:key entry)
                 :label (listbox/item-label entry)
                 :keywords (get-in entry [:props :keywords])})
          (p/-enabled-items listbox)))))

  (handle-closed-trigger-key! [this ^js e]
    (let [st (store/store-get store)]
      (when (and (not (:disabled? st))
                 (not (:open? st))
                 (not (:multiple? st))
                 (not (.-defaultPrevented e))
                 (not (dom/is-composing? e)))
        (let [k (.-key e)
              items (.closed-enabled-items this)]
          (when (seq items)
            (cond
              (= k "Home")
              (do
                (.preventDefault e)
                (.reset-closed-typeahead! this)
                (p/-choose! selection (:value (first items)) {:reason :home-key :event e}))

              (= k "End")
              (do
                (.preventDefault e)
                (.reset-closed-typeahead! this)
                (p/-choose! selection (:value (peek items)) {:reason :end-key :event e}))

              (and (listbox/typeahead-key? e)
                   (or (not= k " ") (pos? (count closed-ta-buf))))
              (do
                (when closed-ta-timer
                  (js/clearTimeout closed-ta-timer))
                (set! closed-ta-timer (js/setTimeout #(.reset-closed-typeahead! this) 500))
                (when (= k " ")
                  (.preventDefault e))
                (let [ch (let [f (math/fold-text k)] (if (seq f) f k))
                      step? (and (= ch closed-ta-last)
                                 (or closed-ta-stepping? (= 1 (count closed-ta-buf))))
                      next-buf (str closed-ta-buf ch)
                      cur-val (:value st)
                      cur-idx (or (some (fn [[i item]]
                                          (when (= cur-val (:value item)) i))
                                    (map-indexed vector items))
                                  -1)
                      hit (do
                            (set! closed-ta-stepping? step?)
                            (set! closed-ta-last ch)
                            (set! closed-ta-buf next-buf)
                            (if step?
                              (let [whole (typeahead-scan-items items next-buf (max 0 cur-idx))]
                                (if (>= whole 0)
                                  whole
                                  (typeahead-scan-items items ch (inc cur-idx))))
                              (typeahead-scan-items items next-buf
                                (if (= 1 (count next-buf)) (inc cur-idx) (max 0 cur-idx)))))]
                  (when (>= hit 0)
                    (.preventDefault e)
                    (p/-choose! selection (:value (nth items hit)) {:reason :typeahead :event e}))))))))))

  (ensure-valid-highlight! [_]
    (let [en (p/-enabled-items listbox)
          cur (:highlighted (store/store-get store))]
      (cond
        (empty? en) (p/-highlight! listbox nil)
        (not (some #(= cur (:key %)) en)) (p/-highlight! listbox (:key (first en))))))

  (set-query! [this q details]
    (change-fn :query (or q "") details)
    (js/queueMicrotask #(.ensure-valid-highlight! this)))

  (select-item! [_ item-key {:keys [event shift?] :as details}]
    (let [st (store/store-get store)]
      (when-not (:disabled? st)
        (cond
          (and (:multiple? st) shift?)
          (p/-extend-select! selection item-key details)

          (:multiple? st)
          (p/-toggle-select! selection item-key details)

          :else
          (do
            (p/-choose! selection item-key details)
            (p/-close! popup {:reason :item-select :event event :focus? true}))))))

  (remove-value! [_ item-key details]
    (let [st (store/store-get store)]
      (when-not (:disabled? st)
        (if (:multiple? st)
          (let [cur (vec (or (:value st) []))
                next-v (into [] (remove #(= % item-key)) cur)]
            (change-fn :value next-v details))
          (when (= (:value st) item-key)
            (change-fn :value nil details))))))

  (clear-all! [_ details]
    (let [st (store/store-get store)]
      (when-not (:disabled? st)
        (let [^js clear-el (or (:clear-el details) (element-fn :clear))
              ^js act-before (dom/active-element)
              had-clear-focus? (or (and clear-el (dom/composed-contains? clear-el act-before))
                                   (nil? act-before)
                                   (identical? act-before (.-body js/document)))]
          (when (change-fn :value (if (:multiple? st) [] nil) (dissoc details :clear-el))
            (let [^js act-after (dom/active-element)
                  should-focus? (or had-clear-focus?
                                    (nil? act-after)
                                    (identical? act-after (.-body js/document))
                                    (and clear-el (dom/composed-contains? clear-el act-after)))]
              (when should-focus?
                (let [candidates [(when (p/-open? popup) (element-fn :input))
                                  (element-fn :input)
                                  (element-fn :trigger)]
                      target (or (some #(when (dom/el-visible? %) %) candidates)
                                 (some #(when (dom/el-usable? %) %) candidates))]
                  (when target
                    (dom/move-focus! target {}))))))))))

  (handle-nav-key! [this ^js e allow-typeahead?]
    (let [k (.-key e)]
      (case k
        "Enter"
        (when-let [h (:highlighted (store/store-get store))]
          (.preventDefault e)
          (.select-item! this h {:reason :enter-key :event e :shift? (.-shiftKey e)}))

        "Escape"
        (do (.preventDefault e)
            (.stopPropagation e)
            (p/-close! popup {:reason :escape-key :event e :focus? true}))

        "Tab"
        (p/-close! popup {:reason :focus-out :event e :focus? false})

        (or (p/-listbox-keydown listbox e {:allow-typeahead? allow-typeahead?})
            (when (and allow-typeahead? (= " " k))
              (when-let [h (:highlighted (store/store-get store))]
                (.preventDefault e)
                (.select-item! this h {:reason :space-key :event e :shift? (.-shiftKey e)})))))))

  p/IOverlay
  (-open? [_] (p/-open? popup))
  (-open! [_ opts]
    (when-not (:disabled? (store/store-get store))
      (p/-open! popup opts)))
  (-close! [_ opts] (p/-close! popup opts))
  (-toggle! [_ opts]
    (when-not (:disabled? (store/store-get store))
      (p/-toggle! popup opts)))

  p/IPopupController
  (-popup-dismiss! [_ reason opts] (p/-popup-dismiss! popup reason opts))
  (-popup-focus-trigger! [_] (p/-popup-focus-trigger! popup))
  (-popup-schedule-hover-open! [_ opts] (p/-popup-schedule-hover-open! popup opts))
  (-popup-schedule-hover-close! [_ event] (p/-popup-schedule-hover-close! popup event))
  (-popup-cancel-hover! [_] (p/-popup-cancel-hover! popup))
  (-popup-bind-content [_ el part] (p/-popup-bind-content popup el part))
  (-popup-bind-backdrop [_ el part] (p/-popup-bind-backdrop popup el part))
  (-popup-bind-title [_ el part] (p/-popup-bind-title popup el part))
  (-popup-bind-description [_ el part] (p/-popup-bind-description popup el part))

  p/IValue
  (-value [_] (:value (store/store-get store)))
  (-set-value! [_ next-v details]
    (when-not (:disabled? (store/store-get store))
      (change-fn :value next-v details)))
  (-commit-value! [_ details]
    (let [st (store/store-get store)]
      (when-not (:disabled? st)
        (commit-fn :value (:value st) details))))

  p/IListbox
  (-option-id [_ item-key] (p/-option-id listbox item-key))
  (-active-id [_ state] (p/-active-id listbox state))
  (-highlighted [_ state] (p/-highlighted listbox state))
  (-highlight! [_ item-key] (p/-highlight! listbox item-key))
  (-move! [_ step] (p/-move! listbox step))
  (-visible-items [_] (p/-visible-items listbox))
  (-enabled-items [_] (p/-enabled-items listbox))
  (-matches-part? [_ entry] (p/-matches-part? listbox entry))
  (-listbox-order [_] (p/-listbox-order listbox))
  (-reset-typeahead! [_] (p/-reset-typeahead! listbox))
  (-listbox-keydown [_ event opts] (p/-listbox-keydown listbox event opts))

  p/ISelection
  (-selected? [_ state item-key] (p/-selected? selection state item-key))
  (-choose! [_ item-key details] (p/-choose! selection item-key details))
  (-toggle-select! [_ item-key details] (p/-toggle-select! selection item-key details))
  (-extend-select! [_ to-key details] (p/-extend-select! selection to-key details))
  (-toggle-all! [_ details] (p/-toggle-all! selection details))
  (-reset-anchor! [_] (p/-reset-anchor! selection)))

(def primitive
  (store/define-primitive
    {:name ::select
     :controlled #{:open? :value :query}
     :live #{:highlighted}
     :state (fn [opts]
              (let [multiple? (boolean (:multiple? opts))
                    init-val (if (contains? opts :value)
                               (:value opts)
                               (if (contains? opts :default-value)
                                 (:default-value opts)
                                 (if multiple? [] nil)))]
                (merge (popup/popup-state opts)
                       {:value init-val
                        :multiple? multiple?
                        :highlighted nil
                        :query (if (contains? opts :query) (or (:query opts) "") "")
                        :filter (or (:filter opts) :contains)
                        :has-input? (boolean (:searchable? opts))
                        :input-mounted? false
                        :disabled? (boolean (:disabled? opts))})))
     :sync (fn [state opts]
             (cond-> (merge (popup/popup-sync state opts)
                            {:multiple? (boolean (:multiple? opts))
                             :filter (or (:filter opts) :contains)
                             :disabled? (boolean (:disabled? opts))})
               (contains? opts :searchable?)
               (assoc :has-input? (boolean (or (:searchable? opts) (:input-mounted? state))))
               (contains? opts :value) (assoc :value (:value opts))
               (contains? opts :query) (assoc :query (or (:query opts) ""))))
     :api (fn [ctx]
            (SelectController. ctx))
     :slots
     {:root
      {:attrs (fn [state _]
                (merge (store/open-attrs (:open? state))
                       (store/disabled-attrs (:disabled? state))))}

      :trigger
      (store/compose-slot
        (popup/popup-trigger-slot {:haspopup "listbox"})
        {:role (fn [state _] (when-not (:has-input? state) "combobox"))
         :roles ["combobox"]
         :focus :tab-stop
         :keys [:ArrowDown :ArrowUp :Home :End]
         :attrs (fn [state {:keys [id props]}]
                  (let [disabled? (boolean (or (:disabled? state) (:disabled? props)))
                        combobox? (not (:has-input? state))]
                    (merge
                      {:aria-controls (when (:mounted? state) (str id "-list"))
                       :aria-autocomplete (when combobox? "none")
                       :disabled (when disabled? true)}
                      (store/disabled-attrs disabled?))))
         :live (fn [state {:keys [api]}]
                 {:aria-activedescendant (when (and (not (:has-input? state)) (:open? state))
                                           (p/-active-id api state))})
         :on {:keydown (fn [^js e {:keys [api store]}]
                         (let [st (store/store-get store)]
                           (when-not (:disabled? st)
                             (let [^SelectController ctrl api]
                               (case (.-key e)
                                 ("ArrowDown" "ArrowUp")
                                 (do
                                   (.preventDefault e)
                                   (if (:open? st)
                                     (.handle-nav-key! ctrl e true)
                                     (p/-open! ctrl {:reason :arrow-key :event e :opener :keyboard})))

                                 (when-not (:open? st)
                                   (.handle-closed-trigger-key! ctrl e)))))))}})

      :content
      (store/compose-slot
        (popup/popup-content-slot {:role nil :modal-attr? false})
        {:role nil
         :attrs (fn [_ _]
                  {:aria-labelledby nil
                   :aria-describedby nil
                   :aria-modal nil})})

      :input
      {:role "combobox"
       :focus :native
       :keys [:ArrowDown :ArrowUp :Enter :Escape :Tab]
       :attrs (fn [state {:keys [id]}]
                {:type "text"
                 :autocomplete "off"
                 :autocorrect "off"
                 :spellcheck "false"
                 :aria-autocomplete "list"
                 :aria-expanded (if (:open? state) "true" "false")
                 :aria-controls (str id "-list")
                 :value (or (:query state) "")})
       :live (fn [state {:keys [api]}]
               {:aria-activedescendant (when (:open? state) (p/-active-id api state))})
       :on {:input (fn [^js e {:keys [api]}]
                     (let [^SelectController ctrl api]
                       (.set-query! ctrl (.. e -target -value) {:reason :input :event e})))
            :keydown (fn [e {:keys [api]}]
                       (let [^SelectController ctrl api]
                         (.handle-nav-key! ctrl e false)))}
       :bind (fn [_el {:keys [api]}]
               (let [^SelectController ctrl api]
                 (.bind-input! ctrl)))}

      :list
      {:role "listbox"
       :keys [:ArrowDown :ArrowUp :Home :End :Enter :Space :Escape :Tab]
       :attrs (fn [state {:keys [id]}]
                {:id (str id "-list")
                 :tabindex "-1"
                 :aria-multiselectable (when (:multiple? state) "true")})
       :live (fn [state {:keys [api]}]
               {:aria-activedescendant (when (:open? state) (p/-active-id api state))})
       :on {:keydown (fn [e {:keys [api]}]
                       (let [^SelectController ctrl api]
                         (.handle-nav-key! ctrl e true)))}}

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
                      visible? (if (str/blank? (:query state))
                                 true
                                 (p/-matches-part? api {:key key :props props :el el}))]
                  (merge
                    {:id (p/-option-id api key)
                     :aria-selected (if selected? "true" "false")
                     :hidden (when-not visible? true)
                     :data-selected (when selected? "")}
                    (store/disabled-attrs disabled?))))
       :live (fn [state {:keys [key]}]
               {:data-highlighted (when (= (:highlighted state) key) "")})
       :on {:mousedown (fn [^js e _]
                         ;; Prevent stealing focus from search :input or :list on click
                         (.preventDefault e))
            :pointerenter (fn [^js e {:keys [api key props store]}]
                            (when-not (or (= "touch" (.-pointerType e))
                                          (:disabled? (store/store-get store))
                                          (:disabled? props))
                              (listbox/without-scroll #(p/-highlight! api key))))}
       :press (fn [{:keys [api key props store]} ^js event]
                (when-not (or (:disabled? (store/store-get store)) (:disabled? props))
                  (let [^SelectController ctrl api]
                    (.select-item! ctrl key {:reason :item-press
                                             :event event
                                             :shift? (boolean (and event (.-shiftKey event)))}))))}

      :clear
      {:attrs (fn [state _]
                (let [empty? (if (:multiple? state)
                               (empty? (:value state))
                               (nil? (:value state)))]
                  (merge
                    {:type "button"
                     :aria-label "Clear selection"
                     :disabled (when (or (:disabled? state) empty?) true)}
                    (store/disabled-attrs (or (:disabled? state) empty?)))))
       :press (fn [{:keys [api el]} event]
                (let [^SelectController ctrl api]
                  (.clear-all! ctrl {:reason :clear-press :event event :clear-el el})))}}}))
