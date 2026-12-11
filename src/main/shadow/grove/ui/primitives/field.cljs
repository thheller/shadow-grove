(ns shadow.grove.ui.primitives.field
  "Accessible Form Field and Fieldset primitives wiring `:label`, `:control`, `:description`,
   and `:error` (`role=\"alert\"`) via automatic `id`, `for`, `aria-*`, and validation attrs.

   Exports: `primitive` (`::field`), `fieldset-primitive` (`::fieldset`), `control-attrs`,
   `field-public-state`, `field-data-attrs`, `field-disabled?`, `field-invalid?`, `field-valid?`,
   `find-control`, `check-native-validity`.

   Options:
   - `primitive` static (`ui/use`): `:id`.
   - `primitive` synced (`ui/sync!`): `:name`, `:disabled?` (`false`), `:invalid?` (nil = native
     Constraint Validation API, boolean overrides), `:required?` (`false`).
   - `fieldset-primitive` static (`ui/use`): `:id`.
   - `fieldset-primitive` synced (`ui/sync!`): `:disabled?` (`false`).

   Slots & Props:
   - `primitive` (all slots expose `data-disabled`, `data-required`, `data-focused`,
     `data-invalid`, `data-valid`; no CSS custom vars):
     - `:root` — tracks focus and auto-discovers native/ARIA controls when `:control` is absent.
     - `:label` — sets `id` and `for` (when labelable); activates custom controls on press.
     - `:control` (part props `:id`, `:described-by`) — sets `aria-labelledby`,
       `aria-describedby`, `aria-invalid`, `aria-required`, `disabled`.
     - `:description` (keyed `:value`/`:id`/`:index`, default `:default`) — registers for `aria-describedby`.
     - `:error` (`ui/when-present`, keyed `:value`/`:id`/`:index`) — `role=\"alert\"`, registers
       for `aria-describedby` when invalid.
   - `fieldset-primitive`: `:set` (`disabled`, `aria-labelledby`, `aria-describedby`, `data-disabled`),
     `:legend` (`data-disabled`), `:description` (keyed `:value`/`:id`/`:index`, `data-disabled`).

   Events: none (`:controlled #{}`); native DOM `input` / `change` / `invalid` drive validity.

   Example:
   ```clojure
   (defc email-field [invalid?]
     (ref fld (ui/use field/primitive {}))
     (hook (ui/sync! fld {:invalid? invalid? :required? true}))
     (render
       (<< [:div {:ui/part [fld :root]}
            [:label {:ui/part [fld :label]} \"Email\"]
            [:input {:ui/part [fld :control] :type \"email\"}]
            (ui/when-present [fld :error]
              (<< [:span {:ui/part [fld :error]} \"Invalid email\"]))])))
   ```"
  (:require
    [clojure.string :as str]
    [shadow.cljs.modern :as modern]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.protocols :as p]
    [shadow.grove.ui.store :as store]))

;; ============================================================================
;; 1. Field State & Attribute Helpers
;; ============================================================================

(def control-selector
  (str "[data-slot='slider'],[data-slot='checkbox-group'],"
       "input:not([type='hidden']):not([aria-hidden='true']),"
       "select:not([aria-hidden='true']),textarea:not([aria-hidden='true']),"
       "[role='checkbox'],[role='switch'],[role='radiogroup'],[role='radio'],"
       "[role='combobox'],[role='slider'],[role='spinbutton'],[role='textbox'],[role='listbox'],"
       "[data-slot='combobox-trigger']"))

(def toggle-control-selector
  "[data-slot='toggle-group'],[data-slot='toggle']")

(defn field-disabled? [state]
  (boolean (or (:disabled? state) (:form-disabled? state))))

(defn field-invalid? [state]
  (if (some? (:external-invalid state))
    (boolean (:external-invalid state))
    (boolean (and (:revealed? state) (not (:native-valid? state))))))

(defn field-valid? [state]
  (boolean (and (nil? (:external-invalid state))
                (:revealed? state)
                (:native-valid? state))))

(defn field-public-state [state]
  {:disabled? (field-disabled? state)
   :required? (boolean (:required? state))
   :focused? (boolean (:focused? state))
   :invalid? (field-invalid? state)
   :valid? (field-valid? state)})

(defn field-data-attrs [state]
  (let [{:keys [disabled? required? focused? invalid? valid?]} (field-public-state state)]
    {:data-disabled (when disabled? "")
     :data-required (when required? "")
     :data-focused (when focused? "")
     :data-invalid (when invalid? "")
     :data-valid (when valid? "")}))

(defn field-references [state inst-id]
  (if (:bound? state)
    {:labels (:labels state)
     :descriptions (:descriptions state)
     :errors (if (field-invalid? state) (:errors state) [])}
    {:labels [(str inst-id "-label")]
     :descriptions [(str inst-id "-description")]
     :errors (if (field-invalid? state) [(str inst-id "-error")] [])}))

(defn control-attrs [state inst-id props fallback-id]
  (let [invalid? (field-invalid? state)
        disabled? (field-disabled? state)
        {:keys [labels descriptions errors]} (field-references state inst-id)
        extra-db (:described-by props)
        described (into [] (comp (remove str/blank?) (distinct))
                    (concat (when extra-db [extra-db]) descriptions errors))
        ctrl-id (or (:id props) fallback-id)
        own-label (:label props)
        named (cond
                (and (string? own-label) (not (str/blank? own-label))) []
                (and (:named-by-content? state) (seq labels)) (conj (vec labels) ctrl-id)
                :else labels)]
    (merge
      {:id ctrl-id
       :aria-labelledby (when (seq named) (str/join " " named))
       :aria-describedby (when (seq described) (str/join " " described))
       :aria-invalid (when invalid? "true")
       :aria-required (when (:required? state) "true")
       :disabled (when disabled? true)}
      (field-data-attrs state))))

(defn own-field-control? [^js root ^js el]
  (let [^js closest (.closest el "[data-slot='field']")
        ;; Don't reach into a combobox popup's search input from a surrounding field
        ^js in-combo-popup (.closest el "[data-slot='combobox-content']")]
    (and (or (nil? closest) (identical? closest root))
         (or (nil? in-combo-popup) (dom/composed-contains? in-combo-popup root)))))

(defn find-control [^js root]
  (when root
    (let [scan (fn [sel]
                 (let [^js nodes (.querySelectorAll root sel)
                       n (.-length nodes)]
                   (loop [i 0]
                     (when (< i n)
                       (let [^js el (aget nodes i)]
                         (if (own-field-control? root el)
                           el
                           (recur (inc i))))))))]
      (or (scan control-selector)
          (scan toggle-control-selector)))))

(defn activate-control! [^js control]
  (when control
    (let [role (.getAttribute control "role")
          tag (.-localName control)
          checkable? (or (= role "checkbox")
                         (= role "switch")
                         (= role "radio")
                         (and (= "input" tag)
                              (or (= "checkbox" (.-type control))
                                  (= "radio" (.-type control)))))
          plain-button? (and (or (and (= "button" tag) (nil? role))
                                 (= role "button"))
                             (not (.hasAttribute control "aria-expanded")))]
      (cond
        (or checkable? plain-button? (= role "radiogroup"))
        (do
          (when (and checkable? (dom/el-usable? control))
            (dom/move-focus! control {:prevent-scroll? false}))
          (.click control))

        (= role "group")
        (when-let [^js target (or (.querySelector control "input:not([type='hidden'])")
                                  (.querySelector control "[tabindex='0']"))]
          (dom/move-focus! target {:prevent-scroll? false}))

        :else
        (dom/move-focus! control {:prevent-scroll? false})))))

(defn native-validatable? [^js el]
  (let [tag (.-localName el)]
    (and (or (= "input" tag) (= "select" tag) (= "textarea" tag))
         (not= "hidden" (.-type el))
         (not= "true" (.getAttribute el "aria-hidden")))))

(defn external-aria-required? [^js el inst-id]
  (when (= "true" (.getAttribute el "aria-required"))
    (if-let [ch-atom (.get dom/channel-store el)]
      (let [st @ch-atom
            baseline-req? (= "true" (get-in st [:baseline :aria-required]))
            applied-req? (= "true" (get-in st [:applied :aria-required]))
            other-ch-req? (boolean
                            (some (fn [[ch entry]]
                                    (and (not= ch [:field-control inst-id])
                                         (not (and (vector? ch)
                                                   (= :part (first ch))
                                                   (= inst-id (second ch))))
                                         (= "true" (get-in entry [:attrs :aria-required]))))
                                  (:channels st)))]
        (or baseline-req? other-ch-req? (not applied-req?)))
      true)))

(defn check-native-validity [^js root inst-id]
  (when root
    (let [^js nodes (.querySelectorAll root "input, select, textarea")
          n (.-length nodes)]
      (loop [i 0
             req? false
             valid? true]
        (if (= i n)
          {:required? req? :native-valid? valid?}
          (let [^js el (aget nodes i)]
            (if (and (native-validatable? el) (own-field-control? root el))
              (let [r? (or req?
                           (.hasAttribute el "required")
                           (external-aria-required? el inst-id))
                    v? (if (and (.-willValidate el) (.-validity el))
                         (.-valid (.-validity el))
                         true)]
                (recur (inc i) r? (and valid? v?)))
              (recur (inc i) req? valid?))))))))

;; ============================================================================
;; 2. Field Controller (`field/primitive`)
;; ============================================================================

(modern/defclass FieldController
  (field inst-id)
  (field store)
  (field element-fn)
  (field root-el nil)
  (field ^boolean destroyed? false)

  (constructor [this ctx]
    (let [st (:store ctx)
          on-destroy (:on-destroy ctx)]
      (set! inst-id (:id ctx))
      (set! store st)
      (set! element-fn (:element ctx))
      (set! root-el nil)
      (set! destroyed? false)
      (on-destroy (fn [] (set! destroyed? true)))))

  Object
  (control-el [_]
    (or (element-fn :control)
        (find-control root-el)))

  (activate! [this ^js event]
    (when-not (field-disabled? (store/store-get store))
      (when-let [^js ctrl (.control-el this)]
        (activate-control! ctrl)
        (when event
          (.preventDefault event)))))

  (register-part-id! [_ list-key part-id]
    (when (and (not destroyed?) (string? part-id) (not (str/blank? part-id)))
      (let [cur (vec (get (store/store-get store) list-key))]
        (when-not (some #(= % part-id) cur)
          (store/store-set! store {list-key (conj cur part-id)}))))
    (fn []
      (when (and (not destroyed?) (string? part-id))
        (let [cur (vec (get (store/store-get store) list-key))
              next-v (filterv #(not= % part-id) cur)]
          (when (not= cur next-v)
            (store/store-set! store {list-key next-v}))))))

  (adopt-control! [_ ^js el]
    (when el
      (let [tag (.-localName el)
            named-by-content? (and (= "button" tag) (not (.hasAttribute el "role")))
            labelable? (and (contains? #{"input" "select" "textarea" "button" "meter" "output" "progress"} tag)
                            (not named-by-content?))
            cid (let [existing (.getAttribute el "id")]
                  (when (and (string? existing) (not (str/blank? existing)))
                    existing))]
        (store/store-set! store
          {:control-id cid
           :labelable? labelable?
           :named-by-content? named-by-content?}))))

  (sync-validity! [_ ^js root]
    (when (and root (not destroyed?))
      (let [{:keys [required? native-valid?]} (check-native-validity root inst-id)
            st (store/store-get store)
            combined-req? (boolean (or (:opt-required? st) required?))
            patch (cond-> {}
                    (not= required? (:native-required? st)) (assoc :native-required? required?)
                    (not= combined-req? (:required? st)) (assoc :required? combined-req?)
                    (not= native-valid? (:native-valid? st)) (assoc :native-valid? native-valid?))]
        (when (seq patch)
          (store/store-set! store patch)))))

  (bind-root! [this ^js el]
    (set! root-el el)
    (.sync-validity! this el)
    (js/queueMicrotask
      (fn []
        (when-not destroyed?
          (store/store-set! store {:bound? true}))))
    (when (dom/composed-contains? el (dom/active-element))
      (store/store-set! store {:focused? true}))
    (let [ch [:field-control inst-id]
          current-ctrl (volatile! nil)
          given-id? (volatile! false)
          release-ctrl! (fn [^js c]
                          (when c
                            (dom/release-attrs! c ch)
                            (when @given-id?
                              (vreset! given-id? false)
                              (when (= (.getAttribute c "id") (str inst-id "-control"))
                                (.removeAttribute c "id")))))
          write-found! (fn []
                         (let [^js c @current-ctrl]
                           (when (and c (.-isConnected c) (nil? (element-fn :control)))
                             (let [st (store/store-get store)
                                   cid (or (.getAttribute c "id") (str inst-id "-control"))
                                   own-lbl (when (dom/authored-attr? c :aria-label)
                                             (.getAttribute c "aria-label"))
                                   attrs (dissoc (control-attrs st inst-id {:label own-lbl} cid) :id :disabled)]
                               (when (nil? (.getAttribute c "id"))
                                 (vreset! given-id? true)
                                 (.setAttribute c "id" cid))
                               (dom/apply-attrs! c attrs ch)))))
          find-and-bind! (fn []
                           (if (some? (element-fn :control))
                             (when-let [prev @current-ctrl]
                               (vreset! current-ctrl nil)
                               (release-ctrl! prev))
                             (let [^js next-c (find-control el)]
                               (when-not (identical? next-c @current-ctrl)
                                 (release-ctrl! @current-ctrl)
                                 (vreset! current-ctrl next-c)
                                 (if next-c
                                   (do
                                     (when (nil? (.getAttribute next-c "id"))
                                       (vreset! given-id? true)
                                       (.setAttribute next-c "id" (str inst-id "-control")))
                                     (.adopt-control! this next-c)
                                     (write-found!))
                                   (store/store-set! store {:control-id nil :labelable? true :named-by-content? false}))))))
          unsub (store/store-subscribe store
                  (fn [_]
                    (find-and-bind!)
                    (write-found!))
                  {})
          ^js mo (when (exists? js/MutationObserver)
                   (let [obs (js/MutationObserver.
                               (fn [_]
                                 (find-and-bind!)
                                 (write-found!)
                                 (.sync-validity! this el)))]
                     (.observe obs el #js {:childList true :subtree true :attributeFilter #js ["role" "data-slot" "required" "aria-required" "disabled"]})
                     obs))
          off-invalid (dom/on el "invalid"
                        (fn [^js e]
                          (.preventDefault e)
                          (store/store-set! store {:revealed? true})
                          (.sync-validity! this el))
                        #js {:capture true})
          off-input (dom/on el "input" (fn [_] (.sync-validity! this el)) nil)
          off-change (dom/on el "change" (fn [_] (.sync-validity! this el)) nil)]
      (js/queueMicrotask
        (fn []
          (when (and (not destroyed?) (identical? root-el el))
            (find-and-bind!))))
      (fn []
        (when off-invalid (off-invalid))
        (when off-input (off-input))
        (when off-change (off-change))
        (when mo (.disconnect mo))
        (unsub)
        (release-ctrl! @current-ctrl)
        (when (identical? root-el el)
          (set! root-el nil))))))

(defn bind-id-registration [^js el register-fn]
  (let [cur-id (volatile! (.getAttribute el "id"))
        unreg (volatile! (register-fn @cur-id))
        ^js mo (when (exists? js/MutationObserver)
                 (let [obs (js/MutationObserver.
                             (fn [_]
                               (let [next-id (.getAttribute el "id")]
                                 (when (not= next-id @cur-id)
                                   (vreset! cur-id next-id)
                                   (when-let [f @unreg] (f))
                                   (vreset! unreg (register-fn next-id))))))]
                   (.observe obs el #js {:attributeFilter #js ["id"]})
                   obs))]
    (fn []
      (when mo (.disconnect mo))
      (when-let [f @unreg] (f)))))

(def primitive
  (store/define-primitive
    {:name ::field
     :controlled #{}
     :state (fn [opts]
              {:name (:name opts)
               :disabled? (boolean (:disabled? opts))
               :external-invalid (:invalid? opts)
               :opt-required? (boolean (:required? opts))
               :native-required? false
               :required? (boolean (:required? opts))
               :focused? false
               :form-disabled? false
               :revealed? false
               :native-valid? true
               :bound? false
               :control-id nil
               :labelable? true
               :named-by-content? false
               :labels []
               :descriptions []
               :errors []})
     :sync (fn [state opts]
             (let [ext (:invalid? opts)
                   prev-ext (:external-invalid state)
                   opt-req? (boolean (:required? opts))
                   nat-req? (boolean (:native-required? state))]
               (cond-> {:name (:name opts)
                        :disabled? (boolean (:disabled? opts))
                        :external-invalid ext
                        :opt-required? opt-req?
                        :required? (boolean (or opt-req? nat-req?))}
                 (not= (some? ext) (some? prev-ext)) (assoc :revealed? false))))
     :api (fn [ctx]
            (FieldController. ctx))
     :slots
     {:root
      {:state (fn [state _] (field-public-state state))
       :attrs (fn [state _] (field-data-attrs state))
       :on {:focusin (fn [_ {:keys [store]}]
                       (store/store-set! store {:focused? true}))
            :focusout (fn [^js e {:keys [el store]}]
                        (when-not (dom/composed-contains? el (.-relatedTarget e))
                          (store/store-set! store {:focused? false})))}
       :bind (fn [el {:keys [api]}]
               (.bind-root! ^FieldController api el))}

      :label
      {:state (fn [state _] (field-public-state state))
       :attrs (fn [state {:keys [id]}]
                (merge
                  {:id (str id "-label")
                   :for (when (:labelable? state)
                          (or (:control-id state) (str id "-control")))}
                  (field-data-attrs state)))
       :press (fn [{:keys [api el]} event]
                (let [^js lbl (when (and el (= "label" (.-localName el))) el)
                      ^js ctrl (when lbl (.-control lbl))
                      unfocusable? (and ctrl
                                        (< (.-tabIndex ctrl) 0)
                                        (not (.hasAttribute ctrl "tabindex")))]
                  (when (or (nil? ctrl) unfocusable?)
                    (.activate! ^FieldController api event))))
       :bind (fn [el {:keys [api]}]
               (bind-id-registration el
                 (fn [eid] (.register-part-id! ^FieldController api :labels eid))))}

      :control
      {:state (fn [state _] (field-public-state state))
       :attrs (fn [state {:keys [id props]}]
                (control-attrs state id props (str id "-control")))
       :bind (fn [el {:keys [api]}]
               (.adopt-control! ^FieldController api el)
               (fn []))}

      :description
      {:state (fn [state _] (field-public-state state))
       :attrs (fn [state {:keys [id key]}]
                (merge
                  {:id (if (= key :default)
                         (str id "-description")
                         (str id "-description-" (store/id-part key)))}
                  (field-data-attrs state)))
       :bind (fn [el {:keys [api]}]
               (bind-id-registration el
                 (fn [eid] (.register-part-id! ^FieldController api :descriptions eid))))}

      :error
      {:role "alert"
       :present (fn [state _]
                  (field-invalid? state))
       :state (fn [state _]
                (field-public-state state))
       :attrs (fn [state {:keys [id key]}]
                (merge
                  {:id (if (= key :default)
                         (str id "-error")
                         (str id "-error-" (store/id-part key)))}
                  (field-data-attrs state)))
       :bind (fn [el {:keys [api]}]
               (bind-id-registration el
                 (fn [eid] (.register-part-id! ^FieldController api :errors eid))))}}}))

;; ============================================================================
;; 3. Fieldset (`field/fieldset-primitive`)
;; ============================================================================

(modern/defclass FieldsetController
  (field store)
  (field ^boolean destroyed? false)

  (constructor [this ctx]
    (let [on-destroy (:on-destroy ctx)]
      (set! store (:store ctx))
      (set! destroyed? false)
      (on-destroy (fn [] (set! destroyed? true)))))

  Object
  (register-part-id! [_ list-key part-id]
    (when (and (not destroyed?) (string? part-id) (not (str/blank? part-id)))
      (let [cur (vec (get (store/store-get store) list-key))]
        (when-not (some #(= % part-id) cur)
          (store/store-set! store {list-key (conj cur part-id)}))))
    (fn []
      (when (and (not destroyed?) (string? part-id))
        (let [cur (vec (get (store/store-get store) list-key))
              next-v (filterv #(not= % part-id) cur)]
          (when (not= cur next-v)
            (store/store-set! store {list-key next-v})))))))

(def fieldset-primitive
  (store/define-primitive
    {:name ::fieldset
     :controlled #{}
     :state (fn [opts]
              {:disabled? (boolean (:disabled? opts))
               :legends []
               :descriptions []})
     :sync (fn [_state opts]
             {:disabled? (boolean (:disabled? opts))})
     :api (fn [ctx]
            (FieldsetController. ctx))
     :slots
     {:set
      {:state (fn [state _]
                {:disabled? (boolean (:disabled? state))})
       :attrs (fn [state _]
                (let [{:keys [disabled? legends descriptions]} state]
                  {:disabled (when disabled? true)
                   :aria-labelledby (when (seq legends) (str/join " " legends))
                   :aria-describedby (when (seq descriptions) (str/join " " descriptions))
                   :data-disabled (when disabled? "")}))}

      :legend
      {:state (fn [state _]
                {:disabled? (boolean (:disabled? state))})
       :attrs (fn [state {:keys [id]}]
                {:id (str id "-legend")
                 :data-disabled (when (:disabled? state) "")})
       :bind (fn [el {:keys [api]}]
               (bind-id-registration el
                 (fn [eid] (.register-part-id! ^FieldsetController api :legends eid))))}

      :description
      {:state (fn [state _]
                {:disabled? (boolean (:disabled? state))})
       :attrs (fn [state {:keys [id key]}]
                {:id (if (= key :default)
                       (str id "-description")
                       (str id "-description-" (store/id-part key)))
                 :data-disabled (when (:disabled? state) "")})
       :bind (fn [el {:keys [api]}]
               (bind-id-registration el
                 (fn [eid] (.register-part-id! ^FieldsetController api :descriptions eid))))}}}))
