(ns shadow.grove.ui.behavior.popup
  "Composable popup behavior stitching Top Layer (`popover=\"manual\"`), layer stack,
   modal `inert` & scroll lock, anchor positioning, enter/exit transitions, focus trap,
   return focus chain, and multi-trigger payload handoff.

   Factory, State & Slot Builders (`p/IOverlay`, `p/IPopupController`):
   - `popup-state` [opts], `popup-sync` [state opts], `popup-presets`
     (`:popover :dialog :alert-dialog :drawer :select :combobox :tooltip`).
   - `(create-popup ctx opts)` -> `PopupController` (`p/IOverlay` `-open?`, `-open!`,
     `-close!`, `-toggle!`; `p/IPopupController`):
       :preset, :trigger-slot (:trigger), :content-slot (:content),
       :backdrop-slot (:backdrop), :arrow-slot (:arrow), :contains?, :on-open-change,
       :on-show, plus `placement-option-keys` (`:side :align :side-offset ...`).
   - Slots: `popup-trigger-slot`, `popup-content-slot`, `popup-arrow-slot`,
     `popup-backdrop-slot`, `popup-title-slot`, `popup-description-slot`, `popup-close-slot`.

   Usage:
     (store/define-primitive
       {:name :popover :controlled #{:open? :payload}
        :state popup/popup-state :sync popup/popup-sync
        :api (fn [ctx] (popup/create-popup ctx {:preset :popover}))
        :slots {:trigger (popup/popup-trigger-slot {:haspopup \"dialog\"})
                :content (popup/popup-content-slot {:role \"dialog\" :modal-attr? false})
                :arrow (popup/popup-arrow-slot)
                :close (popup/popup-close-slot)}})"
  (:require
    [shadow.cljs.modern :as modern]
    [shadow.grove.ui.behavior.focus :as focus]
    [shadow.grove.ui.behavior.layers :as layers]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.protocols :as p]
    [shadow.grove.ui.store :as store]))

(def placement-option-keys
  [:side :align :side-offset :align-offset :collision-padding :arrow-padding])

(defn pick-defined
  "Selects keys in `ks` from `m` whose values are non-nil."
  [m ks]
  (reduce
    (fn [acc k]
      (let [v (get m k)]
        (if (some? v) (assoc acc k v) acc)))
    {}
    ks))

(defn resolve-anchor
  "Resolves an explicit `:anchor` option/prop (Element, virtual rect map, CSS selector, or 0-arg fn)
   falling back to `trigger-el`."
  [anchor-prop trigger-el]
  (let [raw (if (fn? anchor-prop) (anchor-prop) anchor-prop)]
    (cond
      (nil? raw) trigger-el
      (string? raw) (.querySelector js/document raw)
      :else raw)))

(def popup-presets
  {:popover {:role "dialog"
             :haspopup "dialog"
             :modal? false
             :positioned? true
             :side :bottom
             :align :start
             :outside-press :pointerdown
             :moves-focus? true
             :trap-focus? false
             :shield? false
             :close-watcher? true
             :close-on-focus-out? true}
   :dialog {:role "dialog"
            :haspopup "dialog"
            :modal? true
            :positioned? false
            :outside-press :click
            :moves-focus? true
            :trap-focus? true
            :shield? true
            :close-watcher? true
            :close-on-focus-out? false}
   :alert-dialog {:role "alertdialog"
                  :haspopup "dialog"
                  :modal? true
                  :positioned? false
                  :outside-press :none
                  :moves-focus? true
                  :trap-focus? true
                  :shield? true
                  :close-watcher? true
                  :close-on-focus-out? false}
   :drawer {:role "dialog"
            :haspopup "dialog"
            :modal? true
            :positioned? false
            :outside-press :click
            :moves-focus? true
            :trap-focus? true
            :shield? true
            :close-watcher? true
            :close-on-focus-out? false}
   :select {:role "listbox"
            :haspopup "listbox"
            :modal? false
            :positioned? true
            :side :bottom
            :align :start
            :outside-press :pointerdown
            :moves-focus? true
            :trap-focus? false
            :shield? false
            :close-watcher? true
            :modality? true
            :close-on-focus-out? false}
   :combobox {:role "listbox"
              :haspopup "listbox"
              :modal? false
              :positioned? true
              :side :bottom
              :align :start
              :outside-press :pointerdown
              :moves-focus? false
              :trap-focus? false
              :shield? false
              :close-watcher? true
              :modality? true
              :close-on-focus-out? false}
   :tooltip {:role "tooltip"
             :haspopup nil
             :modal? false
             :positioned? true
             :side :top
             :align :center
             :outside-press :pointerdown
             :moves-focus? false
             :trap-focus? false
             :shield? false
             :hover? true
             :close-watcher? false
             :close-on-focus-out? false}})

(defonce ^:private close-watcher-answering (volatile! nil))

(defn watch-close!
  "Listens for Android Back via `CloseWatcher` (when available on Android).
   `on-close!` receives the cancel event and returns truthy if the popup stayed open
   (preventing navigation back). Returns a cleanup fn or nil."
  [env on-close!]
  (let [Watcher (when (exists? js/CloseWatcher) js/CloseWatcher)]
    (when (and Watcher (dom/is-android?))
      (let [stopped? (volatile! false)
            watcher-ref (volatile! nil)
            watch! (fn watch! []
                     (when-not @stopped?
                       (when-let [^js w (try (Watcher.) (catch :default _ nil))]
                         (vreset! watcher-ref w)
                         (let [answered? (volatile! false)]
                           (.addEventListener w "cancel"
                             (fn [^js ev]
                               (let [first? (nil? @close-watcher-answering)]
                                 (when first?
                                   (let [rewatch (volatile! [])]
                                     (vreset! close-watcher-answering rewatch)
                                     (js/setTimeout
                                       (fn []
                                         (vreset! close-watcher-answering nil)
                                         (doseq [rw (rseq @rewatch)] (rw)))
                                       0)))
                                 (if (and first?
                                          (>= (- (.now js/performance) (layers/last-escape-at env)) 100.0))
                                   (do
                                     (vreset! answered? true)
                                     (when (on-close! ev)
                                       (.preventDefault ev)))
                                   (.preventDefault ev)))))
                           (.addEventListener w "close"
                             (fn [_]
                               (when-not @answered?
                                 (when-let [rw @close-watcher-answering]
                                   (vswap! rw conj watch!)))))))))]
        (watch!)
        (fn []
          (vreset! stopped? true)
          (when-let [^js w @watcher-ref]
            (vreset! watcher-ref nil)
            (try (.destroy w) (catch :default _))))))))

(defn popup-state
  "Returns initial persistent state map for any popup-backed primitive."
  [opts]
  (let [open? (boolean (if (contains? opts :open?)
                         (:open? opts)
                         (or (:default-open? opts) false)))]
    {:open? open?
     :mounted? open?
     :trigger nil
     :payload (:default-payload opts)
     :titled? false
     :described? false}))

(defn popup-sync
  "Projects controlled `:open?` onto popup state."
  [_state opts]
  (cond-> {}
    (contains? opts :open?) (assoc :open? (boolean (:open? opts)))))

(defn show-top-layer! [^js el]
  (when (and el (dom/supports-top-layer?))
    (.setAttribute el "popover" "manual")
    (when-not (.matches el ":popover-open")
      (try
        (.showPopover el)
        (catch :default _)))))

(defn hide-top-layer! [^js el]
  (when (and el (dom/supports-top-layer?))
    (when (.matches el ":popover-open")
      (try
        (.hidePopover el)
        (catch :default _)))))

(defn resolve-initial-focus-target [^js content-el opts opener]
  (let [setting (:initial-focus opts :auto)]
    (cond
      (= setting :none) nil
      (= opener :hover) nil
      (= setting :content) content-el
      (fn? setting) (or (setting content-el) content-el)
      (string? setting) (or (.querySelector content-el setting) content-el)
      (= opener :touch) content-el
      :else
      (or (.querySelector content-el "[autofocus]:not([disabled])")
          (first (dom/tabbables content-el))
          content-el))))

(defn trap-tab-keydown! [^js content-el ^js e]
  (when (= "Tab" (.-key e))
    (let [items (dom/tabbables content-el)]
      (if (empty? items)
        (do
          (.preventDefault e)
          (dom/move-focus! content-el {}))
        (let [first-el (first items)
              last-el (peek items)
              active (dom/active-element)]
          (cond
            (and (.-shiftKey e)
                 (or (identical? active first-el)
                     (identical? active content-el)
                     (not (dom/composed-contains? content-el active))))
            (do (.preventDefault e)
                (dom/move-focus! last-el {:prevent-scroll? false}))

            (and (not (.-shiftKey e))
                 (or (identical? active last-el)
                     (not (dom/composed-contains? content-el active))))
            (do (.preventDefault e)
                (dom/move-focus! first-el {:prevent-scroll? false}))))))))

(modern/defclass PopupController
  (field ctx)
  (field store)
  (field options-fn)
  (field change-fn)
  (field element-fn)
  (field props-fn)
  (field cfg)
  (field trigger-slot)
  (field content-slot)
  (field backdrop-slot)
  (field arrow-slot)
  (field on-open-change-fn nil)
  (field on-show-fn nil)
  (field contains-fn nil)
  (field modality-keys-fn nil)
  (field content-el nil)
  (field viewport-el nil)
  (field backdrop-el nil)
  (field arrow-el nil)
  (field ^boolean backdrop-open? false)
  (field before-focus nil)
  (field opener :programmatic)
  (field ^boolean return-focus? true)
  (field active-cleanups [])
  (field stop-exit nil)
  (field hover-open-timer nil)
  (field hover-close-timer nil)
  (field ^boolean was-open? false)

  (constructor [this init-ctx opts]
    (let [{:keys [preset on-open-change on-show]
           :or {preset :popover}} opts
          t-slot (or (:trigger-slot opts) :trigger)
          c-slot (or (:content-slot opts) :content)
          b-slot (or (:backdrop-slot opts) :backdrop)
          a-slot (or (:arrow-slot opts) :arrow)
          st (:store init-ctx)
          opt-fn (:options init-ctx)
          on-destroy (:on-destroy init-ctx)
          resolved-cfg (merge (get popup-presets preset (:popover popup-presets))
                         (pick-defined opts placement-option-keys)
                         (select-keys (opt-fn) [:modal? :positioned? :outside-press :trap-focus?]))]
      (set! ctx init-ctx)
      (set! store st)
      (set! options-fn opt-fn)
      (set! change-fn (:change init-ctx))
      (set! element-fn (:element init-ctx))
      (set! props-fn (:props init-ctx))
      (set! cfg resolved-cfg)
      (set! trigger-slot t-slot)
      (set! content-slot c-slot)
      (set! backdrop-slot b-slot)
      (set! arrow-slot a-slot)
      (set! on-open-change-fn on-open-change)
      (set! on-show-fn on-show)
      (set! contains-fn (:contains? opts))
      (set! modality-keys-fn (:modality-keys opts))
      (set! was-open? (boolean (:open? (store/store-get st))))
      (let [unsub-open
            (store/store-subscribe st
              (fn [{:keys [next]}]
                (let [open? (boolean (:open? next))]
                  (when (not= open? was-open?)
                    (set! was-open? open?)
                    (.clear-hover-timers! this)
                    (when on-open-change-fn (on-open-change-fn open?))
                    (if open?
                      (do
                        (when stop-exit
                          (stop-exit)
                          (set! stop-exit nil))
                        (let [act (dom/active-element)]
                          (when (and act (not (identical? act (.-body js/document))))
                            (set! before-focus act)))
                        (let [had-el? (some? content-el)]
                          (store/store-set! st {:mounted? true})
                          (when (and had-el? content-el)
                            (.attach-open! this content-el backdrop-el (props-fn content-slot)))))
                      (.close-visuals! this)))))
              {})]
        (on-destroy
          (fn []
            (.clear-hover-timers! this)
            (unsub-open)
            (when stop-exit (stop-exit))
            (.run-cleanups! this)
            (hide-top-layer! (or viewport-el content-el))
            (hide-top-layer! backdrop-el))))))

  Object
  (clear-hover-timers! [_]
    (when hover-open-timer
      (js/clearTimeout hover-open-timer)
      (set! hover-open-timer nil))
    (when hover-close-timer
      (js/clearTimeout hover-close-timer)
      (set! hover-close-timer nil)))

  (effective-modal? [_]
    (let [o (options-fn)]
      (if (contains? o :modal?) (boolean (:modal? o)) (boolean (:modal? cfg)))))

  (effective-trap? [_]
    (let [o (options-fn)]
      (cond
        (contains? o :trap-focus?) (boolean (:trap-focus? o))
        (contains? o :modal?) (boolean (:modal? o))
        :else (boolean (:trap-focus? cfg)))))

  (trigger-el [_]
    (let [tk (:trigger (store/store-get store))]
      (or (when (some? tk) (element-fn trigger-slot tk))
          (element-fn trigger-slot))))

  (host-el [_ ^js el]
    (if (and viewport-el el (dom/composed-contains? viewport-el el))
      viewport-el
      el))

  (bind-viewport! [this ^js el]
    (set! viewport-el el)
    (store/store-set! store {:viewport? true})
    (when (and (:open? (store/store-get store)) content-el)
      (.attach-open! this content-el backdrop-el (props-fn content-slot)))
    (fn []
      (when (identical? viewport-el el)
        (set! viewport-el nil)
        (store/store-set! store {:viewport? false})
        (hide-top-layer! el))))

  (arrow-el-now [_]
    (or arrow-el (element-fn arrow-slot)))

  (bind-arrow! [_ ^js el]
    (set! arrow-el el)
    (when (and el content-el (:open? (store/store-get store)))
      (let [^js cel content-el
            s (.getAttribute cel "data-side")
            a (.getAttribute cel "data-align")
            off (.. cel -style (getPropertyValue "--arrow-offset"))]
        (when (and s a)
          (.setAttribute el "data-side" s)
          (.setAttribute el "data-align" a)
          (when (seq off)
            (.. el -style (setProperty "--arrow-offset" off)))))))

  (unbind-arrow! [_ ^js el]
    (when (identical? arrow-el el)
      (set! arrow-el nil)))

  (run-cleanups! [_]
    (let [cs active-cleanups]
      (set! active-cleanups [])
      (doseq [c (reverse cs)]
        (when c (c)))))

  (return-focus! [this ^js closed-el]
    (let [o (options-fn)
          setting (:final-focus o :trigger)]
      (when (and (:moves-focus? cfg) return-focus? (not= setting :none))
        (let [active (dom/active-element)
              had-focus? (or (nil? active)
                             (identical? active (.-body js/document))
                             (dom/composed-contains? closed-el active))]
          (when had-focus?
            (let [explicit (cond
                             (fn? setting) (setting)
                             (string? setting) (.querySelector js/document setting)
                             :else nil)
                  candidates (remove nil? [explicit (.trigger-el this) before-focus])]
              (when-let [target (some #(when (and (dom/el-usable? %)
                                                  (not (dom/composed-contains? closed-el %)))
                                         %)
                                  candidates)]
                (dom/restore-focus! target))))))))

  (attach-open! [this ^js el ^js bd-el content-props]
    (.run-cleanups! this)
    (let [cs (volatile! [])
          add-cleanup! (fn [f] (when f (vswap! cs conj f)))
          modal? (.effective-modal? this)
          trap? (.effective-trap? this)
          trig (.trigger-el this)
          env (:env ctx)
          ^js host (.host-el this el)
          parent-layer (if trig
                         (layers/find-layer trig env)
                         ;; Triggerless dialog/drawer nests under the topmost open layer containing it
                         (some (fn [layer]
                                 (when-let [^js lel (:el layer)]
                                   (when (and (not (identical? lel el))
                                              (not (identical? lel host))
                                              (dom/composed-contains? lel host))
                                     layer)))
                           (rseq (layers/active-layers env))))]
      (when (and bd-el (not backdrop-open?))
        (set! backdrop-open? true)
        (.removeAttribute bd-el "hidden")
        (show-top-layer! bd-el)
        (add-cleanup! (layers/animate-in! bd-el)))
      (when (and host (not (identical? host el)))
        (.removeAttribute host "hidden"))
      (.removeAttribute el "hidden")
      (show-top-layer! host)
      (layers/raise-persistent-layers! env)
      (when (and (:positioned? cfg) (not (:inline? content-props)))
        (add-cleanup!
          (layers/position!
            (fn []
              (let [cp (merge content-props (props-fn content-slot))
                    o (options-fn)]
                (resolve-anchor (or (:anchor cp) (:anchor o)) (.trigger-el this))))
            el
            (fn []
              (let [cp (merge content-props (props-fn content-slot))
                    o (options-fn)
                    close-on-hidden? (not= false (:close-on-anchor-hidden? o))
                    base-opts (merge
                                (pick-defined cfg placement-option-keys)
                                (pick-defined o placement-option-keys)
                                (pick-defined cp placement-option-keys))]
                (cond-> (assoc base-opts :arrow-fn (fn [] (.arrow-el-now this)))
                  close-on-hidden?
                  (assoc :on-anchor-hidden
                    (fn []
                      (js/queueMicrotask
                        (fn []
                          (when (:open? (store/store-get store))
                            (p/-popup-dismiss! this :anchor-hidden {:focus? false}))))))))))))
      (add-cleanup! (layers/animate-in! el))
      (when trap?
        (add-cleanup! (dom/on el "keydown" (fn [e] (trap-tab-keydown! el e)) nil)))
      (when (and (:close-on-focus-out? cfg) (not modal?))
        (add-cleanup!
          (dom/on el "focusout"
            (fn [^js e]
              (let [next-focus (.-relatedTarget e)
                    t (.trigger-el this)]
                (when (and next-focus
                           (not (dom/composed-contains? el next-focus))
                           (not (and t (dom/composed-contains? t next-focus))))
                  (p/-popup-dismiss! this :focus-out {:event e :focus? false}))))
            nil)))
      (when (:moves-focus? cfg)
        ;; Recover focus back to the popup content when the focused child inside it is removed/disabled/hidden/inert
        (let [focused-ref (volatile! nil)
              recover-timer (volatile! nil)
              recover! (fn [^js from]
                         (when-let [t @recover-timer] (js/clearTimeout t))
                         (vreset! recover-timer
                           (js/setTimeout
                             (fn []
                               (vreset! recover-timer nil)
                               (let [active (dom/active-element)]
                                 (when (and (:open? (store/store-get store))
                                            (.-isConnected el)
                                            (focus/focus-lost? from el)
                                            (or (nil? active) (focus/focus-lost? active el)))
                                   (dom/move-focus! el {:prevent-scroll? true}))))
                             0)))
              ^js lost-obs (when (exists? js/MutationObserver)
                             (let [o (js/MutationObserver.
                                       (fn [^js records]
                                         (when-let [^js target @focused-ref]
                                           (let [around? (some (fn [^js r]
                                                                 (and (= "attributes" (.-type r))
                                                                      (not (identical? (.-target r) el))
                                                                      (dom/composed-contains? (.-target r) target)))
                                                           (array-seq records))]
                                             (when (or (not (.-isConnected target))
                                                       (and around? (focus/focus-lost? target el)))
                                               (vreset! focused-ref nil)
                                               (recover! target))))))]
                               (.observe o el #js {:childList true :subtree true :attributes true})
                               o))]
          (let [cur (dom/active-element)]
            (when (and cur (not (identical? cur el)) (dom/composed-contains? el cur))
              (vreset! focused-ref cur)))
          (add-cleanup!
            (dom/on el "focusin"
              (fn [^js e]
                (let [path (when (fn? (.-composedPath e)) (.composedPath e))
                      t (or (when (and path (pos? (.-length path))) (aget path 0)) (.-target e))]
                  (when (and t (not (identical? t el)))
                    (vreset! focused-ref t))))
              nil))
          (add-cleanup!
            (dom/on el "focusout"
              (fn [^js e]
                (let [prev @focused-ref]
                  (vreset! focused-ref nil)
                  (when (and prev (nil? (.-relatedTarget e)))
                    (recover! prev))))
              nil))
          (add-cleanup!
            (fn []
              (when lost-obs (.disconnect lost-obs))
              (when-let [t @recover-timer]
                (js/clearTimeout t)
                (vreset! recover-timer nil))))))
      (when (:modality? cfg)
        (add-cleanup!
          (dom/track-modality! el (dom/modality-of opener)
            (fn []
              (if (fn? modality-keys-fn)
                (modality-keys-fn)
                [(.trigger-el this)])))))
      (when (:close-watcher? cfg)
        (add-cleanup!
          (watch-close! env
            (fn [ev]
              (p/-popup-dismiss! this :back {:event ev :focus? true})
              (boolean (:open? (store/store-get store)))))))
      (when modal?
        (add-cleanup! (layers/lock-scroll!))
        (add-cleanup! (layers/inert-outside! [host el bd-el] env)))
      (add-cleanup!
        (layers/push-layer!
          {:parent parent-layer
           :el el
           :env env
           :modal? modal?
           :shield? (boolean (:shield? cfg))
           :outside-press (if (= :none (:outside-press cfg)) :none (:outside-press cfg))
           :active? (fn [] (:open? (store/store-get store)))
           :contains? (fn [target ev]
                        (let [t (.trigger-el this)]
                          (or (dom/composed-contains? el target)
                              (and t (dom/composed-contains? t target))
                              (boolean (and contains-fn (contains-fn target ev))))))
           :on-escape (fn [^js e]
                        (.preventDefault e)
                        (p/-popup-dismiss! this :escape-key {:event e :focus? true}))
           :on-outside-press (fn [^js e]
                               (when-not (= :none (:outside-press cfg))
                                 (let [target (.-target e)
                                       focusable-out? (and target
                                                           (fn? (.-closest target))
                                                           (some? (.closest target "a[href],button,input,select,textarea,[tabindex]")))
                                       ret-focus? (or modal? (not focusable-out?))]
                                   (p/-popup-dismiss! this :outside-press {:event e :focus? ret-focus?}))))}))
      (set! active-cleanups @cs)
      (when on-show-fn (on-show-fn el))
      (when (:moves-focus? cfg)
        (let [target (resolve-initial-focus-target el (options-fn) opener)]
          (when target
            (js/requestAnimationFrame
              (fn []
                (when (and (:open? (store/store-get store))
                           (.-isConnected el)
                           (not (dom/composed-contains? el (dom/active-element))))
                  (dom/move-focus! target {:prevent-scroll? true})))))))))

  (close-visuals! [this]
    (set! backdrop-open? false)
    (let [^js el content-el
          ^js vp viewport-el
          ^js bd backdrop-el
          ^js host (.host-el this el)]
      (if-not el
        (do
          (.run-cleanups! this)
          (store/store-set! store {:mounted? false}))
        (do
          (.run-cleanups! this)
          (.return-focus! this el)
          (set! stop-exit
            (layers/animate-out-together! [el bd]
              (fn []
                (set! stop-exit nil)
                ;; Hide before leaving Top Layer so elements with CSS display don't flash out of layer
                (.setAttribute el "hidden" "")
                (when (and vp (not (identical? vp el)))
                  (.setAttribute vp "hidden" ""))
                (hide-top-layer! host)
                (when bd
                  (.setAttribute bd "hidden" "")
                  (hide-top-layer! bd))
                (store/store-set! store {:mounted? false}))))))))

  p/IOverlay
  (-open? [_]
    (boolean (:open? (store/store-get store))))

  (-open! [_ opts]
    (let [{:keys [reason event trigger payload]
           :or {reason :imperative}} opts
          req-opener (:opener opts)
          cur (store/store-get store)
          prev-trigger (:trigger cur)
          prev-payload (:payload cur)
          had-payload? (some? payload)]
      (set! opener (or req-opener (if event (dom/source-of event) :programmatic)))
      (when (some? trigger)
        (store/store-set! store {:trigger trigger}))
      (when had-payload?
        (change-fn :payload payload {:reason reason :event event}))
      (let [opened? (change-fn :open? true {:reason reason :event event})]
        (when-not opened?
          (when (some? trigger)
            (store/store-set! store {:trigger prev-trigger}))
          (when (and had-payload? (not= (:payload (store/store-get store)) prev-payload))
            (when-not (change-fn :payload prev-payload {:reason reason :event event})
              (store/store-set! store {:payload prev-payload}))))
        opened?)))

  (-close! [_ opts]
    (let [{:keys [reason event focus?]
           :or {reason :imperative focus? true}} opts]
      (set! return-focus? (boolean focus?))
      (change-fn :open? false {:reason reason :event event})))

  (-toggle! [this opts]
    (let [cur (store/store-get store)
          req-trig (:trigger opts)
          same-trig? (or (nil? req-trig)
                         (nil? (:trigger cur))
                         (= (:trigger cur) req-trig))]
      (if (and (:open? cur) same-trig?)
        (p/-close! this opts)
        (if (and (:open? cur) (not same-trig?))
          (do
            (store/store-set! store {:trigger req-trig})
            (when (contains? opts :payload)
              (change-fn :payload (:payload opts) {:reason (:reason opts :trigger-press) :event (:event opts)}))
            (when content-el
              (.attach-open! this content-el backdrop-el (props-fn content-slot)))
            true)
          (p/-open! this opts)))))

  p/IPopupController
  (-popup-dismiss! [_ reason opts]
    (let [{:keys [event focus?] :or {focus? true}} opts
          o (options-fn)
          dismissible? (if (contains? o :dismissible?) (boolean (:dismissible? o)) true)]
      (if-not dismissible?
        ((:dispatch ctx) :on-dismiss-attempt {:reason reason :event event})
        (do
          (set! return-focus? (boolean focus?))
          (change-fn :open? false {:reason reason :event event})))))

  (-popup-focus-trigger! [this]
    (dom/move-focus! (.trigger-el this) {}))

  (-popup-schedule-hover-open! [this opts]
    (let [{:keys [trigger payload event]} opts
          delay-ms (or (:delay (options-fn)) 250)]
      (.clear-hover-timers! this)
      (set! hover-open-timer
        (js/setTimeout
          (fn []
            (set! hover-open-timer nil)
            (p/-open! this {:reason :hover :event event :trigger trigger :payload payload :opener :hover}))
          delay-ms))))

  (-popup-schedule-hover-close! [this event]
    (let [delay-ms (or (:close-delay (options-fn)) 120)]
      (.clear-hover-timers! this)
      (set! hover-close-timer
        (js/setTimeout
          (fn []
            (set! hover-close-timer nil)
            (p/-close! this {:reason :hover :event event :focus? false}))
          delay-ms))))

  (-popup-cancel-hover! [this]
    (.clear-hover-timers! this))

  (-popup-bind-content [this ^js el part]
    (set! content-el el)
    (when (:open? (store/store-get store))
      (.attach-open! this el backdrop-el (:props part)))
    (fn []
      (when (identical? content-el el)
        (let [^js host (.host-el this el)]
          (set! content-el nil)
          (.run-cleanups! this)
          (hide-top-layer! host)))))

  (-popup-bind-backdrop [_ ^js el _part]
    (set! backdrop-el el)
    (let [stop-anim (volatile! nil)]
      (when (and (:open? (store/store-get store)) (not backdrop-open?))
        (set! backdrop-open? true)
        (.removeAttribute el "hidden")
        (show-top-layer! el)
        (vreset! stop-anim (layers/animate-in! el)))
      (fn []
        (when-let [s @stop-anim] (s))
        (when (identical? backdrop-el el)
          (set! backdrop-el nil)
          (set! backdrop-open? false)
          (hide-top-layer! el)))))

  (-popup-bind-title [_ _el _part]
    (store/store-set! store {:titled? true})
    (fn [] (store/store-set! store {:titled? false})))

  (-popup-bind-description [_ _el _part]
    (store/store-set! store {:described? true})
    (fn [] (store/store-set! store {:described? false}))))

(defn create-popup
  "Creates a `PopupController` implementing `p/IOverlay` and `p/IPopupController` on `ctx`.
   Config:
     :preset          - keyword in `popup-presets` (default :popover)
     :trigger-slot    - slot keyword for triggers (default :trigger)
     :content-slot    - slot keyword for popup content (default :content)
     :backdrop-slot   - slot keyword for backdrop (default :backdrop)
     :on-open-change  - optional internal hook (fn [open?])
     :on-show         - optional internal hook (fn [content-el])"
  [ctx opts]
  (PopupController. ctx (or opts {})))

;; ============================================================================
;; Reusable Slot Definitions for Popup Primitives
;; ============================================================================

(defn popup-trigger-slot [{:keys [haspopup hover? close-on-press?]}]
  {:attrs (fn [state {:keys [id key props]}]
            (let [active? (or (nil? (:trigger state)) (= (:trigger state) key))
                  open? (and (:open? state) active?)
                  disabled? (boolean (:disabled? props))]
              (merge
                {:type "button"
                 :aria-haspopup haspopup
                 :aria-expanded (when haspopup (if open? "true" "false"))
                 :aria-controls (when (and active? (:mounted? state)) (str id "-content"))
                 :disabled (when disabled? true)}
                (store/open-attrs open?)
                (store/disabled-attrs disabled?))))
   :state (fn [state {:keys [key]}]
            {:open? (and (:open? state) (or (nil? (:trigger state)) (= (:trigger state) key)))})
   :press (if hover?
            (when (not= false close-on-press?)
              (fn [{:keys [api props instance]} event]
                (when-not (:disabled? props)
                  (let [opt-fn (get-in instance [:ctx :options])
                        o (when (fn? opt-fn) (opt-fn))]
                    (when (not= false (:close-on-press? o))
                      (p/-popup-cancel-hover! api)
                      (when (p/-open? api)
                        (p/-close! api {:reason :trigger-press
                                        :event event
                                        :focus? false})))))))
            (fn [{:keys [api key props]} event]
              (when-not (:disabled? props)
                (p/-toggle! api {:reason :trigger-press
                                 :event event
                                 :trigger key
                                 :payload (:payload props)}))))
   :on (when hover?
         {:pointerenter (fn [^js event {:keys [api key props]}]
                          (when (and (not (:disabled? props))
                                     (not= "touch" (.-pointerType event)))
                            (p/-popup-schedule-hover-open! api {:event event :trigger key :payload (:payload props)})))
          :pointerleave (fn [^js event {:keys [api]}]
                          (when (not= "touch" (.-pointerType event))
                            (p/-popup-schedule-hover-close! api event)))
          :focus (fn [^js event {:keys [api key props]}]
                   (when (and (not (:disabled? props))
                              (dom/focus-from-keyboard?))
                     (p/-open! api {:reason :focus :event event :trigger key :payload (:payload props) :opener :hover})))
          :blur (fn [^js event {:keys [api]}]
                  (p/-popup-cancel-hover! api)
                  (p/-close! api {:reason :focus-out :event event :focus? false}))})})

(defn popup-content-slot [{:keys [role modal-attr? hover?]}]
  {:role (or role "dialog")
   :present (fn [state {:keys [props]}]
              (boolean (or (:mounted? state) (:keep-mounted? props))))
   :state (fn [state _]
            {:open? (:open? state)
             :mounted? (:mounted? state)
             :payload (:payload state)})
   :attrs (fn [state {:keys [id]}]
            (merge
              {:id (str id "-content")
               :tabindex "-1"
               :hidden (when-not (:mounted? state) true)
               :aria-modal (when modal-attr? "true")
               :aria-labelledby (when (:titled? state) (str id "-title"))
               :aria-describedby (when (:described? state) (str id "-description"))}
              (store/open-attrs (:open? state))))
   :on (when hover?
         {:pointerenter (fn [^js event {:keys [api]}]
                          (when (not= "touch" (.-pointerType event))
                            (p/-popup-cancel-hover! api)))
          :pointerleave (fn [^js event {:keys [api]}]
                          (when (not= "touch" (.-pointerType event))
                            (p/-popup-schedule-hover-close! api event)))})
   :bind (fn [el part]
           (p/-popup-bind-content (:api part) el part))})

(defn popup-arrow-slot
  "Arrow slot for positioned popups (Popover, Tooltip).
   Sets `aria-hidden=\"true\"` and tracks the arrow element so `layers/position!`
   mirrors `data-side`, `data-align`, and `--arrow-offset` onto it."
  []
  {:attrs (fn [state _]
            (merge
              {:aria-hidden "true"}
              (store/open-attrs (:open? state))))
   :bind (fn [^js el {:keys [api instance]}]
           (if (instance? PopupController api)
             (.bind-arrow! ^PopupController api el)
             (let [el-fn (get-in instance [:ctx :element])]
               (when (fn? el-fn)
                 (when-let [^js cel (el-fn :content)]
                   (let [s (.getAttribute cel "data-side")
                         a (.getAttribute cel "data-align")
                         off (.. cel -style (getPropertyValue "--arrow-offset"))]
                     (when (and s a)
                       (.setAttribute el "data-side" s)
                       (.setAttribute el "data-align" a)
                       (when (seq off)
                         (.. el -style (setProperty "--arrow-offset" off)))))))))
           (fn []
             (when (instance? PopupController api)
               (.unbind-arrow! ^PopupController api el))))})

(defn popup-viewport-slot
  "Scrolling viewport wrapper slot for Dialogs. When bound around `:content`, enters the Top Layer
   as the popover host so tall dialogs scroll cleanly over the page."
  []
  {:present (fn [state {:keys [props]}]
              (boolean (or (:mounted? state) (:keep-mounted? props))))
   :state (fn [state _]
            {:open? (:open? state)
             :mounted? (:mounted? state)})
   :attrs (fn [state _]
            (merge
              {:hidden (when-not (:mounted? state) true)}
              (store/open-attrs (:open? state))))
   :bind (fn [^js el {:keys [api]}]
           (if (instance? PopupController api)
             (.bind-viewport! ^PopupController api el)
             (fn [])))})

(defn popup-backdrop-slot []
  {:present (fn [state {:keys [props]}]
              (boolean (or (:mounted? state) (:keep-mounted? props))))
   :attrs (fn [state _]
            (merge
              {:aria-hidden "true"
               :hidden (when-not (:mounted? state) true)}
              (store/open-attrs (:open? state))))
   :bind (fn [el part]
           (p/-popup-bind-backdrop (:api part) el part))})

(defn popup-title-slot []
  {:attrs (fn [_ {:keys [id]}] {:id (str id "-title")})
   :bind (fn [el part]
           (p/-popup-bind-title (:api part) el part))})

(defn popup-description-slot []
  {:attrs (fn [_ {:keys [id]}] {:id (str id "-description")})
   :bind (fn [el part]
           (p/-popup-bind-description (:api part) el part))})

(defn popup-close-slot []
  {:attrs (fn [_ _] {:type "button"})
   :press (fn [{:keys [api]} event]
            (p/-close! api {:reason :close-press :event event :focus? true}))})
