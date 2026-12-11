(ns shadow.grove.ui
  "Shadow-Grove adapter for `shadow.grove.ui` behavioral primitives.

   Lifecycle & State:
   - `(ref ctrl (ui/use prim static-opts))` creates/destroys the primitive instance and
     flushes queued `:ui/part` bindings on component updates.
   - `ui/sync!` supports three forms:
       `(hook (ui/sync! ctrl {:value v}))`                 ; push-only (no subscription)
       `(bind {:keys [open?]} (ui/sync! ctrl))`            ; watch-only (skips :live keys)
       `(bind {:keys [open?]} (ui/sync! ctrl {:open? x}))` ; sync + watch in one slot

   DOM Binding, Presence & IDs:
   - `:ui/part [ctrl :slot props?]` and `:ui/parts [[a :slot] [b :slot]]` bind native
     elements with automatic ARIA/data attributes, `:on`/`:press` listeners, and `:bind`.
   - `:ui/bind spec` and `:ui/binds [spec ...]` attach standalone element behaviors
     (`p/IElementBind` controllers like `Virtualizer`/`StickToBottom`, `(fn [el] cleanup)`,
     or `[bind-fn & args]` called as `(apply bind-fn el args)`) in Phase 2 with automatic
     cleanup on update and unmount.
   - `(ui/when-present [ctrl :slot props?] body-or-fn)` keeps exit animations mounted.
   - ID rule: pass `:dom-id \"my-id\"` in `:ui/part` props to customize the DOM id (which
     aliases generated IDREFs); never put a raw `:id` attribute on `:ui/part` elements
     (`:id` in part props is reserved as a composite part key).

   Events & Imperative Controls:
   - Default events dispatch non-bubbling as `(event ::prim/ev [env ev ctrl] ...)`.
   - Imperative API: `ui/open?`, `ui/open!`, `ui/close!`, `ui/toggle!`, `ui/checked?`,
     `ui/set-checked!`, `ui/value`, `ui/set-value!`, `ui/commit!`, `ui/cancel!`, `ui/canceled?`.

   Example:
   ```clojure
   (defc my-dialog [open?]
     (ref ctrl (ui/use dialog/primitive {:modal? true}))
     (bind {:keys [open?]} (ui/sync! ctrl {:open? open?}))
     (event ::dialog/open-change [env {:keys [value]} c] ...)
     (render
       (<< [:button {:ui/part [ctrl :trigger]} \"Open\"]
           (ui/when-present [ctrl :content]
             (<< [:div {:ui/part [ctrl :content {:dom-id \"dlg\"}]}
                  [:h2 {:ui/part [ctrl :title]} \"Title\"]])))))
   ```"
  (:refer-clojure :exclude [use])
  (:require
    [shadow.arborist.attributes :as attr]
    [shadow.arborist.common :as common]
    [shadow.arborist.protocols :as ap]
    [shadow.cljs.modern :as modern]
    [shadow.grove.components :as comp]
    [shadow.grove.devtools.protocols :as devp]
    [shadow.grove.protocols :as gp]
    [shadow.grove.runtime :as rt]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.protocols :as p]
    [shadow.grove.ui.roles :as roles]
    [shadow.grove.ui.store :as store]))

;; ============================================================================
;; 1. Pending Phase-2 Binding Queue (Scoped to Component / WhenPresentNode)
;; ============================================================================

(defprotocol IPhase2Queue
  (-queue-phase2! [this binding]))

(declare PartBinding WhenPresentNode)

(defonce ^:private comp-pending (js/WeakMap.)) ;; ManagedComponent -> #js [PartBinding ...]
(defonce ^:private standalone-pending (volatile! []))
(defonce ^:private standalone-scheduled (volatile! false))

(defn- flush-component! [comp]
  (when comp
    (loop []
      (when-let [^js arr (.get comp-pending comp)]
        (.delete comp-pending comp)
        (dotimes [i (.-length arr)]
          (let [^PartBinding b (aget arr i)]
            (.run-phase2! b)))
        (recur)))))

(defn flush!
  "Flushes any queued standalone (non-component) part bindings immediately.
   Component-owned bindings flush synchronously on `dom-entered!` and component updates."
  []
  (loop []
    (let [all @standalone-pending]
      (when (seq all)
        (vreset! standalone-pending [])
        (doseq [^PartBinding b all]
          (.run-phase2! b))
        (recur)))))

(defn- queue-component-bind! [^comp/ManagedComponent comp binding]
  (let [^js arr (or (.get comp-pending comp)
                    (let [a #js []]
                      (.set comp-pending comp a)
                      a))]
    (.push arr binding))
  (.add-after-render-effect-once comp ::flush-binds
    (fn [_]
      (flush-component! comp))))

(defn- queue-standalone-bind! [binding]
  (vswap! standalone-pending conj binding)
  (when-not @standalone-scheduled
    (vreset! standalone-scheduled true)
    (rt/microtask
      (fn []
        (vreset! standalone-scheduled false)
        (flush!)))))

(defn- queue-part-bind! [env binding]
  (let [pnode (::present-node env)
        comp (::comp/component env)]
    (cond
      (and pnode (identical? comp (.-owner-comp ^WhenPresentNode pnode)))
      (-queue-phase2! pnode binding)

      comp
      (queue-component-bind! comp binding)

      :else
      (queue-standalone-bind! binding))))

;; ============================================================================
;; 2. Grove Event Dispatch & Runtime Hooks
;; ============================================================================

(defn dispatch-grove-event!
  "Dispatches a Shadow-Grove event map or keyword from a primitive change/commit/dismiss.
   Passes pure EDN data in `ev-map` and the `PrimitiveHandle` (`ctrl`) as the 3rd event arg
   instead of the raw DOM event (which the primitive already handled)."
  [env ev-spec payload ctrl]
  (when-let [target (::comp/event-target env)]
    (let [ev-map (cond
                   (keyword? ev-spec) (assoc payload :e ev-spec)
                   (map? ev-spec) (merge ev-spec payload)
                   :else nil)]
      (when ev-map
        (gp/handle-event! target ev-map ctrl env)))))

(defn make-runtime-hooks [env handle-box]
  {:env env
   :source-resolver dom/source-of
   :emit-event (fn [ev-spec payload _dom-event]
                 (dispatch-grove-event! env ev-spec payload @handle-box))
   :warn (fn [msg]
           (when ^boolean js/goog.DEBUG
             (js/console.warn (str "[shadow.grove.ui] " msg))))})

;; ============================================================================
;; 3. Lifecycle Ref Handle (`ui/use`), Unified `ui/sync!`, & Imperative Helpers
;; ============================================================================

(modern/defclass PrimitiveHandle
  (field inst)
  (field watches {})

  (constructor [this init-inst]
    (set! inst init-inst))

  gp/IRefDidUpdate
  (-ref-did-update! [_ env _did-render?]
    (flush-component! (::comp/component env)))

  gp/IRefDestroy
  (-ref-destroy! [_]
    (doseq [[_ unsub] watches]
      (unsub))
    (set! watches {})
    (store/destroy-instance! inst))

  cljs.core/IDeref
  (-deref [_]
    (store/store-get (:store inst)))

  cljs.core/IWatchable
  (-notify-watches [this _oldval _newval]
    this)
  (-add-watch [this k f]
    (when-let [old-unsub (get watches k)]
      (old-unsub))
    (let [unsub (store/store-subscribe (:store inst)
                  (fn [{:keys [prev next live-only?]}]
                    ;; Live-only updates (e.g. :highlighted, :dragging?, :stop) NEVER
                    ;; wake component watchers, keeping high-frequency interaction 0-rerender!
                    (when-not live-only?
                      (f k this prev next)))
                  {})]
      (set! watches (assoc watches k unsub)))
    this)
  (-remove-watch [this k]
    (when-let [unsub (get watches k)]
      (unsub)
      (set! watches (dissoc watches k)))
    this)

  cljs.core/ILookup
  (-lookup
    ([_ k]
     (get inst k))
    ([_ k not-found]
     (get inst k not-found)))

  p/IPrimitiveHandle
  (-unwrap-instance [_]
    inst)

  p/ICancelable
  (-cancel! [_] (p/-cancel! inst))
  (-canceled? [_] (p/-canceled? inst))

  p/IOverlay
  (-open? [_] (p/-open? (:api inst)))
  (-open! [_ opts] (p/-open! (:api inst) opts))
  (-close! [_ opts] (p/-close! (:api inst) opts))
  (-toggle! [_ opts] (p/-toggle! (:api inst) opts))

  p/IToggle
  (-checked? [_] (p/-checked? (:api inst)))
  (-set-checked! [_ next-v details] (p/-set-checked! (:api inst) next-v details))
  (-toggle-checked! [_ details] (p/-toggle-checked! (:api inst) details))

  p/IValue
  (-value [_] (p/-value (:api inst)))
  (-set-value! [_ next-v details] (p/-set-value! (:api inst) next-v details))
  (-commit-value! [_ details] (p/-commit-value! (:api inst) details)))

(defn unwrap-inst
  "Returns the underlying store instance from a `PrimitiveHandle` or `Instance`."
  [x]
  (when (satisfies? p/IPrimitiveHandle x)
    (p/-unwrap-instance x)))

(deftype PrimitiveInit [prim opts]
  gp/IRefInit
  (-ref-init [_ env]
    (dom/track-input!)
    (let [handle-box (volatile! nil)
          inst (store/create-instance prim opts (make-runtime-hooks env handle-box))
          handle (PrimitiveHandle. inst)]
      (vreset! handle-box handle)
      handle)))

(defn use
  "Returns a Shadow-Grove ref initializer for `(ref ctrl (ui/use prim static-opts))`.
   - Constructed once on component creation and destroyed automatically on unmount (`IRefDestroy`).
   - Flushes queued `:ui/part` bindings automatically on every component update (`IRefDidUpdate`).
   - Implements `IDeref` + `IWatchable` (skipping `:live`-only keys) and delegates
     `IOverlay` / `IToggle` / `IValue` protocols to the underlying primitive controller."
  ([prim] (use prim {}))
  ([prim static-opts]
   (PrimitiveInit. prim (or static-opts {}))))

(defn sync!
  "Unified `defc` slot helper combining dynamic option syncing and reactive state watching
   in a single slot with self-invalidation suppression (preventing double slot execution when
   syncing options updates derived state):
   - `(hook (ui/sync! ctrl {:value v}))`                 -> push-only (no subscription attached)
   - `(bind {:keys [open?]} (ui/sync! ctrl))`            -> watch-only (skips `:live`-only keys)
   - `(bind {:keys [open?]} (ui/sync! ctrl {:open? x}))` -> sync + watch atomically in one slot.
   Returns the current primitive state map."
  ([handle] (sync! handle nil))
  ([handle dynamic-opts]
   (let [inst (unwrap-inst handle)]
     (when-not inst
       (throw (ex-info "ui/sync! expected a primitive handle from (ref ... (ui/use ...))"
                {:handle handle})))
     (when rt/*slot-provider*
       (let [^rt/SlotRef ref (rt/claim-slot! ::sync)]
         (when (rt/slot-observed? ref)
           (let [cur @ref]
             (when-not (and cur (identical? inst (:inst cur)))
               (when-let [old-unsub (:unsub cur)]
                 (old-unsub))
               (let [unsub (store/store-subscribe (:store inst)
                             (fn [{:keys [live-only?]}]
                               (when (and (not live-only?)
                                          (not (and (identical? rt/*slot-provider* (.-provider ref))
                                                    (identical? rt/*slot-idx* (.-idx ref)))))
                                 (gp/invalidate! ref)))
                             {})]
                 (reset! ref {:inst inst :unsub unsub})
                 (comp/set-cleanup! ref
                   (fn [{:keys [unsub]}]
                     (when unsub (unsub))))))))))
     (when (some? dynamic-opts)
       (store/sync-dynamic-options! inst dynamic-opts))
     (store/store-get (:store inst)))))

;; Imperative protocol helpers ------------------------------------------------

(defn open?
  "Returns true if an overlay primitive handle is currently open."
  [ctrl]
  (p/-open? ctrl))

(defn open!
  "Imperatively opens an overlay primitive (Dialog, Alert Dialog, Drawer, Popover, Tooltip, Select, Collapsible)."
  ([ctrl] (p/-open! ctrl {:reason :imperative}))
  ([ctrl opts] (p/-open! ctrl (merge {:reason :imperative} opts))))

(defn close!
  "Imperatively closes an overlay primitive."
  ([ctrl] (p/-close! ctrl {:reason :imperative :focus? true}))
  ([ctrl opts] (p/-close! ctrl (merge {:reason :imperative :focus? true} opts))))

(defn checked?
  "Returns current checked state of a toggle primitive (Switch, Collapsible)."
  [ctrl]
  (p/-checked? ctrl))

(defn set-checked!
  "Imperatively sets checked state on a toggle primitive."
  ([ctrl next-v] (p/-set-checked! ctrl next-v {:reason :imperative}))
  ([ctrl next-v details] (p/-set-checked! ctrl next-v (or details {:reason :imperative}))))

(defn toggle!
  "Imperatively toggles either an overlay primitive (`IOverlay`) or a binary toggle (`IToggle`)."
  ([ctrl] (toggle! ctrl {:reason :imperative}))
  ([ctrl opts]
   (let [inst (unwrap-inst ctrl)
         target (if inst (:api inst) ctrl)]
     (cond
       (satisfies? p/IOverlay target)
       (p/-toggle! target (merge {:reason :imperative} opts))

       (satisfies? p/IToggle target)
       (p/-toggle-checked! target (merge {:reason :imperative} opts))

       :else
       (throw (ex-info "ui/toggle! expects an overlay or toggle primitive handle" {:ctrl ctrl}))))))

(defn value
  "Returns the current value of a value-bearing primitive."
  [ctrl]
  (p/-value ctrl))

(defn set-value!
  "Imperatively updates the value of a value-bearing primitive (Slider, Number Input, Segmented, Tabs, Select, Accordion)."
  ([ctrl next-v] (p/-set-value! ctrl next-v {:reason :imperative}))
  ([ctrl next-v details] (p/-set-value! ctrl next-v (or details {:reason :imperative}))))

(defn commit!
  "Imperatively commits the current value of a value-bearing primitive (firing `value-commit`)."
  ([ctrl] (p/-commit-value! ctrl {:reason :imperative}))
  ([ctrl details] (p/-commit-value! ctrl (or details {:reason :imperative}))))

(defn cancel!
  "Synchronously cancels the currently firing change event on `ctrl` (e.g. inside an `(event ...)`
   handler), preventing uncontrolled state updates. Returns true if an active change was canceled."
  [ctrl]
  (p/-cancel! ctrl))

(defn canceled?
  "Returns true if the currently firing change event on `ctrl` has been canceled."
  [ctrl]
  (p/-canceled? ctrl))

;; ============================================================================
;; 4. Part Attachment (`:ui/part` & `:ui/parts`)
;; ============================================================================

(defn resolve-part-spec
  "Resolves an explicit part spec `[handle :slot]` or `[handle :slot props]` into
   `{:inst inst :slot slot :props props}` (or nil if spec is nil)."
  [spec]
  (when (some? spec)
    (when-not (vector? spec)
      (throw (ex-info ":ui/part expects [handle :slot] or [handle :slot props]"
               {:spec spec})))
    (let [[handle slot props] spec
          inst (unwrap-inst handle)]
      (when-not (and inst (keyword? slot))
        (throw (ex-info ":ui/part expects [handle :slot] or [handle :slot props]"
                 {:spec spec :handle handle :slot slot})))
      {:inst inst :slot slot :props (or props {})})))

(defn form-field-element? [^js el]
  (let [tag (.-localName el)]
    (or (= "input" tag)
        (= "textarea" tag)
        (= "select" tag)
        (true? (.-isContentEditable el)))))

(defn native-press-element?
  "True when `el` natively handles keyboard activation for `key` (or all keys when 1-arg)."
  ([^js el]
   (let [tag (.-localName el)]
     (or (= "button" tag)
         (= "summary" tag)
         (form-field-element? el))))
  ([^js el key]
   (or (native-press-element? el)
       (and (= "a" (.-localName el))
            (.hasAttribute el "href")
            (or (= key "Enter")
                (not= "button" (.getAttribute el "role")))))))

(defn element-disabled? [^js el]
  (or (true? (.-disabled el))
      (= "true" (.getAttribute el "aria-disabled"))
      (.hasAttribute el "data-disabled")))

(defn attach-press-listeners!
  "Attaches WAI-ARIA press semantics (click + Enter/Space on non-native buttons) after author handlers."
  [^js el handler-fn]
  (let [space-down? (volatile! false)
        u1 (dom/on el "click"
             (fn [^js e]
               (when-not (or (.-defaultPrevented e) (element-disabled? el))
                 (handler-fn e)))
             nil)
        u2 (when-not (native-press-element? el)
             (dom/on el "keydown"
               (fn [^js e]
                 (let [k (.-key e)]
                   (when (and (identical? (.-target e) el)
                              (not (.-defaultPrevented e))
                              (not (dom/is-composing? e))
                              (not (element-disabled? el))
                              (not (native-press-element? el k)))
                     (case k
                       "Enter"
                       (do
                         (.preventDefault e)
                         (when-not (.-repeat e)
                           (dom/synthesize-key-click! el)))

                       " "
                       (do
                         (.preventDefault e)
                         (vreset! space-down? true))

                       nil))))
               nil))
        u3 (when-not (native-press-element? el)
             (dom/on el "keyup"
               (fn [^js e]
                 (when (and @space-down? (= " " (.-key e)))
                   (vreset! space-down? false)
                   (when (and (identical? (.-target e) el)
                              (not (.-defaultPrevented e))
                              (not (element-disabled? el))
                              (not (native-press-element? el " ")))
                     (dom/synthesize-key-click! el))))
               nil))
        u4 (when-not (native-press-element? el)
             (dom/on el "blur"
               (fn [_]
                 (vreset! space-down? false))
               nil))]
    (fn []
      (when u1 (u1))
      (when u2 (u2))
      (when u3 (u3))
      (when u4 (u4)))))

(modern/defclass PartBinding
  (field ^js el)
  (field inst)
  (field slot)
  (field part-key)
  (field pk)
  (field props)
  (field attrs-ch)
  (field live-ch)
  (field ^boolean mounted? true)
  (field ^boolean phase2-done? false)
  (field cleanups [])

  (constructor [this env target-el resolved]
    (let [r-inst (:inst resolved)
          r-slot (:slot resolved)
          r-props (or (:props resolved) {})
          reg-pk (store/register-part! r-inst r-slot r-props target-el)
          [_ p-key] reg-pk
          a-ch [:part (:id r-inst) r-slot p-key]
          l-ch [:live (:id r-inst) r-slot p-key]
          init-attrs (store/part-attrs r-inst r-slot r-props nil)
          init-live (store/part-live-attrs r-inst r-slot r-props)]
      (set! el target-el)
      (set! inst r-inst)
      (set! slot r-slot)
      (set! part-key p-key)
      (set! pk reg-pk)
      (set! props r-props)
      (set! attrs-ch a-ch)
      (set! live-ch l-ch)
      (dom/apply-attrs! target-el init-attrs a-ch)
      (dom/apply-attrs! target-el init-live l-ch)
      (queue-part-bind! env this)))

  Object
  (matches? [_ resolved]
    (and (some? resolved)
         (identical? inst (:inst resolved))
         (= slot (:slot resolved))
         (= part-key (store/default-part-key (:props resolved)))))

  (update-props! [_ next-props]
    (let [next-props (or next-props {})]
      (when (not= props next-props)
        (set! props next-props)
        (store/register-part! inst slot next-props el)
        (dom/apply-attrs! el (store/part-attrs inst slot next-props nil) attrs-ch)
        (dom/apply-attrs! el (store/part-live-attrs inst slot next-props) live-ch))))

  (run-phase2! [_]
    (when (and mounted? (not phase2-done?))
      (set! phase2-done? true)
      (let [sdef (store/slot-def inst slot)
            make-pctx (fn [] (store/make-part-ctx inst slot props el))
            cs (volatile! [])
            add-cleanup! (fn [f] (when (fn? f) (vswap! cs conj f)))]

        ;; 1. Yield part-first author-owned ARIA attributes (e.g. :aria-label, :title)
        (dom/sync-author-owned-attrs! el)

        ;; 2. Dev-mode WAI-ARIA role/tag validation
        (when ^boolean js/goog.DEBUG
          (let [st (store/store-get (:store inst))
                role (store/part-role inst slot props st)
                attrs (store/part-attrs inst slot props nil)
                live-attrs (store/part-live-attrs inst slot props)
                warns (roles/check-slot-attrs (:name-str (:primitive inst)) slot role attrs live-attrs)]
            (when (seq warns)
              (doseq [w warns]
                (js/console.warn (str "[shadow.grove.ui] " (:message w)) (clj->js w))))))

        ;; 3. Attach :on listeners (after author Shadow-Grove :on-* handlers)
        (when-let [on-map (:on sdef)]
          (doseq [[ev-kw handler] on-map
                  :when (fn? handler)]
            (let [ev-name (name ev-kw)]
              (add-cleanup!
                (dom/on el ev-name
                  (fn [^js e]
                    (when-not (or (.-defaultPrevented e)
                                  (and (= ev-name "keydown") (dom/is-composing? e)))
                      (handler e (make-pctx))))
                  nil)))))

        ;; 4. Attach :press handler
        (when-let [press-fn (:press sdef)]
          (when (fn? press-fn)
            (add-cleanup!
              (attach-press-listeners! el
                (fn [^js e]
                  (press-fn (make-pctx) e))))))

        ;; 5. Subscribe via O(1) :selects inverted index
        (add-cleanup!
          (store/part-subscribe inst slot props
            (fn [{:keys [live-only?]}]
              (when mounted?
                (dom/apply-attrs! el (store/part-live-attrs inst slot props) live-ch)
                (when-not live-only?
                  (dom/apply-attrs! el (store/part-attrs inst slot props nil) attrs-ch))))))

        ;; 6. Run slot :bind effect
        (when-let [bind-fn (:bind sdef)]
          (when (fn? bind-fn)
            (add-cleanup! (bind-fn el (make-pctx)))))

        ;; Re-sync attrs once in case :bind updated store state (e.g., :titled? / :described?)
        (when mounted?
          (dom/apply-attrs! el (store/part-attrs inst slot props nil) attrs-ch)
          (dom/apply-attrs! el (store/part-live-attrs inst slot props) live-ch))

        (set! cleanups @cs))))

  (unmount! [_]
    (when mounted?
      (set! mounted? false)
      (let [cs cleanups]
        (set! cleanups [])
        (doseq [c (reverse cs)]
          (when (fn? c) (c))))
      (dom/release-attrs! el live-ch)
      (dom/release-attrs! el attrs-ch)
      (store/unregister-part! inst pk el))))

(defonce el-single-part (js/WeakMap.))
(defonce el-multi-parts (js/WeakMap.))

(defn handle-ui-part-attr [env ^js node _oval nval]
  (let [^PartBinding prev-rec (.get el-single-part node)
        resolved (resolve-part-spec nval)]
    (cond
      (nil? resolved)
      (when prev-rec
        (.delete el-single-part node)
        (.unmount! prev-rec))

      (and prev-rec (.matches? prev-rec resolved))
      (.update-props! prev-rec (:props resolved))

      :else
      (do
        (when prev-rec
          (.unmount! prev-rec))
        (.set el-single-part node (PartBinding. env node resolved))))))

(defn handle-ui-parts-attr [env ^js node _oval nval]
  (let [prev-map (or (.get el-multi-parts node) {})
        resolved-list (if (sequential? nval)
                        (into [] (keep resolve-part-spec) nval)
                        [])
        next-entries (mapv (fn [r]
                             [[(:id (:inst r)) (:slot r) (store/default-part-key (:props r))] r])
                           resolved-list)
        next-by-id (into {} next-entries)]
    (doseq [[k ^PartBinding rec] prev-map]
      (when-not (contains? next-by-id k)
        (.unmount! rec)))
    (if (empty? next-by-id)
      (.delete el-multi-parts node)
      (let [next-map (reduce
                       (fn [acc [k _]]
                         (if (contains? acc k)
                           acc
                           (let [r (get next-by-id k)]
                             (if-let [^PartBinding existing (get prev-map k)]
                               (do
                                 (.update-props! existing (:props r))
                                 (assoc acc k existing))
                               (assoc acc k (PartBinding. env node r))))))
                       {}
                       next-entries)]
        (.set el-multi-parts node next-map)))))

(defn- invoke-element-bind! [spec el env]
  (cond
    (satisfies? p/IElementBind spec)
    (p/-bind-element! spec el env)

    (fn? spec)
    (spec el)

    (and (vector? spec) (fn? (first spec)))
    (apply (first spec) el (rest spec))

    :else nil))

(modern/defclass ElementBinding
  (field env)
  (field ^js el)
  (field spec)
  (field ^boolean mounted? true)
  (field ^boolean phase2-done? false)
  (field cleanup nil)

  (constructor [this bind-env target-el bind-spec]
    (set! env bind-env)
    (set! el target-el)
    (set! spec bind-spec)
    (queue-part-bind! bind-env this))

  Object
  (matches? [_ next-spec]
    (= spec next-spec))

  (run-phase2! [_]
    (when (and mounted? (not phase2-done?))
      (set! phase2-done? true)
      (let [c (invoke-element-bind! spec el env)]
        (when (fn? c)
          (if mounted?
            (set! cleanup c)
            (c))))))

  (unmount! [_]
    (when mounted?
      (set! mounted? false)
      (when-let [c cleanup]
        (set! cleanup nil)
        (c)))))

(defonce el-single-bind (js/WeakMap.))
(defonce el-multi-binds (js/WeakMap.))

(defn handle-ui-bind-attr [env ^js node _oval nval]
  (let [^ElementBinding prev-rec (.get el-single-bind node)]
    (cond
      (nil? nval)
      (when prev-rec
        (.delete el-single-bind node)
        (.unmount! prev-rec))

      (and prev-rec (.matches? prev-rec nval))
      nil

      :else
      (do
        (when prev-rec
          (.unmount! prev-rec))
        (.set el-single-bind node (ElementBinding. env node nval))))))

(defn handle-ui-binds-attr [env ^js node _oval nval]
  (let [prev-map (or (.get el-multi-binds node) {})
        next-specs (if (sequential? nval)
                     (into [] (remove nil?) nval)
                     [])
        next-set (set next-specs)]
    (doseq [[spec ^ElementBinding rec] prev-map]
      (when-not (contains? next-set spec)
        (.unmount! rec)))
    (if (empty? next-specs)
      (.delete el-multi-binds node)
      (let [next-map (reduce
                       (fn [acc spec]
                         (if (contains? acc spec)
                           acc
                           (if-let [existing (get prev-map spec)]
                             (assoc acc spec existing)
                             (assoc acc spec (ElementBinding. env node spec)))))
                       {}
                       next-specs)]
        (.set el-multi-binds node next-map)))))

(defonce register-attrs-once
  (do
    (attr/add-attr :ui/part handle-ui-part-attr)
    (attr/add-attr :ui/parts handle-ui-parts-attr)
    (attr/add-attr :ui/bind handle-ui-bind-attr)
    (attr/add-attr :ui/binds handle-ui-binds-attr)
    true))

;; ============================================================================
;; 5. Presence Node (`ui/when-present`)
;; ============================================================================

(declare WhenPresentSeed)

(defn render-present-body [inst slot props body-or-fn]
  (if (fn? body-or-fn)
    (body-or-fn (store/part-state inst slot props))
    body-or-fn))

(modern/defclass WhenPresentNode
  (field owner-comp)
  (field inst)
  (field slot)
  (field props)
  (field body-or-fn)
  (field ^not-native root)
  (field ^boolean present? false)
  (field last-state nil)
  (field ^boolean entered? false)
  (field ^boolean deferred-reconcile? false)
  (field ^boolean destroyed? false)
  (field pending-binds nil)
  (field unsub nil)

  (constructor [this env slot-spec init-body]
    (let [{:keys [inst slot props]} (resolve-part-spec slot-spec)
          comp (::comp/component env)
          r (common/managed-root (assoc env ::present-node this))
          init-present? (store/part-present? inst slot props)
          init-state (when (and init-present? (fn? init-body))
                       (store/part-state inst slot props))]
      (set! owner-comp comp)
      (set! this -inst inst)
      (set! this -slot slot)
      (set! this -props props)
      (set! body-or-fn init-body)
      (set! root r)
      (set! present? init-present?)
      (set! last-state init-state)
      (set! unsub
        (store/part-subscribe inst slot props
          (fn [{:keys [live-only?]}]
            (when (and (not live-only?) (not destroyed?))
              (if (and comp (identical? rt/*slot-provider* comp))
                (do
                  (set! deferred-reconcile? true)
                  (.add-after-render-effect-once ^comp/ManagedComponent comp this
                    (fn [_]
                      (when (and deferred-reconcile? (not destroyed?))
                        (set! deferred-reconcile? false)
                        (.reconcile! this)))))
                (.reconcile! this))))))
      (when init-present?
        (ap/update! r (if (fn? init-body) (init-body init-state) init-body)))))

  IPhase2Queue
  (-queue-phase2! [_ binding]
    (when-not pending-binds
      (set! pending-binds #js []))
    (.push ^js pending-binds binding))

  Object
  (flush-pending! [_]
    (loop []
      (when-let [^js arr pending-binds]
        (set! pending-binds nil)
        (dotimes [i (.-length arr)]
          (let [^PartBinding b (aget arr i)]
            (.run-phase2! b)))
        (recur))))

  (reconcile! [this]
    (when-not destroyed?
      (let [now-present? (store/part-present? inst slot props)]
        (cond
          (and now-present? (not present?))
          (let [st (when (fn? body-or-fn) (store/part-state inst slot props))]
            (set! present? true)
            (set! last-state st)
            (ap/update! root (if (fn? body-or-fn) (body-or-fn st) body-or-fn))
            (when entered?
              (.flush-pending! this)))

          (and (not now-present?) present?)
          (do
            (set! present? false)
            (set! pending-binds nil)
            (set! last-state nil)
            (ap/update! root nil))

          (and now-present? (fn? body-or-fn))
          (let [st (store/part-state inst slot props)]
            (when (not= st last-state)
              (set! last-state st)
              (ap/update! root (body-or-fn st))
              (when entered?
                (.flush-pending! this))))))))

  ap/IManaged
  (dom-first [_]
    (ap/dom-first root))

  (dom-insert [_ parent anchor]
    (ap/dom-insert root parent anchor))

  (dom-entered! [this]
    (set! entered? true)
    (ap/dom-entered! root)
    (when present?
      (.flush-pending! this)))

  (supports? [_ next]
    (and (instance? WhenPresentSeed next)
         (let [resolved (resolve-part-spec (.-slot-spec ^WhenPresentSeed next))]
           (and resolved
                (identical? inst (:inst resolved))
                (= slot (:slot resolved))
                (= props (:props resolved))))))

  (dom-sync! [this ^WhenPresentSeed next]
    (set! deferred-reconcile? false)
    (set! body-or-fn (.-body-or-fn next))
    (let [now-present? (store/part-present? inst slot props)]
      (set! present? now-present?)
      (if now-present?
        (do
          (set! last-state (when (fn? body-or-fn) (store/part-state inst slot props)))
          (ap/update! root (render-present-body inst slot props body-or-fn))
          (when entered?
            (.flush-pending! this)))
        (do
          (set! pending-binds nil)
          (set! last-state nil)
          (ap/update! root nil)))))

  (destroy! [_ dom-remove?]
    (set! destroyed? true)
    (set! deferred-reconcile? false)
    (set! pending-binds nil)
    (when unsub
      (unsub)
      (set! unsub nil))
    (ap/destroy! root dom-remove?)))

(when ^boolean js/goog.DEBUG
  (extend-protocol devp/ISnapshot
    WhenPresentNode
    (snapshot [this ctx]
      {:type `WhenPresentNode
       :slot (.-slot this)
       :present? (.-present? this)
       :children (if-some [node (.-node ^not-native (.-root this))]
                   [(devp/snapshot node ctx)]
                   [])})))

(deftype WhenPresentSeed [slot-spec body-or-fn]
  ap/IConstruct
  (as-managed [_ env]
    (WhenPresentNode. env slot-spec body-or-fn)))

(defn when-present
  "Mounts `body-or-fn` only while the slot's `:present` predicate is true (staying mounted during
   WAAPI exit animations until `:mounted?` flips false).
   `slot-spec` is `[handle :slot]` or `[handle :slot props]`.
   When `body-or-fn` is a 1-arg fn, it receives `(store/part-state inst slot props)`."
  [slot-spec body-or-fn]
  (WhenPresentSeed. slot-spec body-or-fn))
