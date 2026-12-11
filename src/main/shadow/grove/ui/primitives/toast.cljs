(ns shadow.grove.ui.primitives.toast
  "Persistent Top-Layer toast notification store and viewport primitive (`role=\"region\"` /
   `role=\"status\"` / `role=\"alert\"`) that stays above modals and pauses timers on hover/focus.

   Exports:
   - `init!` — initializes a runtime-scoped `ToastManager` on `rt-ref` and registers the
     `::fx` effect handler for `deftx` transactions.
   - `get-manager` — resolves the `ToastManager` from `env` (via `::sg/runtime-ref`), `rt-ref`,
     or runtime keyword.
   - `items` — reactive bind helper (`(bind toasts (toast/items))`) resolving the `ToastManager`
     from `rt-ref` in component `env` via `sg/watch`.
   - `add!`, `dismiss!`, `clear!`, `pause-all!`, `resume-all!`, `remaining-ms` — polymorphic ops
     taking a `tx-env` (queues fx and returns `tx-env` for threading), component `env`, `fx-env`,
     or `rt-ref`.
   - `viewport-primitive` — `define-primitive` spec (`::toast`).

   Options:
   - `init!`: `{:limit 5 :default-duration 4000}`. `add!` accepts
     `{:id :title :description :tone :duration}` (`:tone` default `:info`; non-finite/`:duration nil` stays).
   - `viewport-primitive` (`ui/use` / `ui/sync!`): optional `:on-dismiss`.

   Slots & Props:
   - `:viewport` — Top-Layer container (`role=\"region\"`, `aria-label=\"Notifications\"`,
     `aria-live=\"polite\"`, `data-paused`).
   - `:item` (`{:id tid :tone kw}`) — toast item (`role=\"alert\"` + `aria-live=\"assertive\"`
     for `:danger`/`:error`, else `role=\"status\"` + `aria-live=\"polite\"`, `data-tone`).
   - `:close` (`{:id tid :on-dismiss fn-or-ev}`) — dismiss button (`type=\"button\"`,
     `aria-label=\"Dismiss notification\"`).
   - No `ui/when-present` slots; no CSS custom vars.

   Events:
   - Pressing `:close` dispatches cancelable non-bubbling `::dismiss` with `{:id tid :reason :press
     :source ...}` (or emits/invokes `:on-dismiss` if provided) and auto-dismisses the toast from the
     resolved manager unless canceled via `(ui/cancel! ctrl)` or `(:cancel! details)`.

   Example:
     ;; App init
     (toast/init! rt-ref {:limit 4 :default-duration 4500})

     ;; In a deftx transaction
     (deftx save! [data]
       [tx-env _ _]
       (-> tx-env
           (assoc-in [:ui :saved] data)
           (toast/add! {:title \"Saved\" :tone :success})))

     ;; Viewport component (zero boilerplate)
     (defc toast-region []
       (ref vp (ui/use toast/viewport-primitive))
       (bind {:keys [items]} (ui/sync! vp))
       (render
         (<< [:div {:ui/part [vp :viewport]}
              (sg/each items :id [{:keys [id title tone]}]
                (<< [:div {:ui/part [vp :item {:id id :tone tone}]}
                     [:span title]
                     [:button {:ui/part [vp :close {:id id}]} \"×\"]]))])))"
  (:require
    [shadow.cljs.modern :as modern]
    [shadow.grove :as sg]
    [shadow.grove.runtime :as rt]
    [shadow.grove.ui.behavior.layers :as layers]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.store :as store]))

(defn finite-positive-ms? [ms]
  (and (number? ms) (js/isFinite ms) (pos? ms)))

(defn urgent-tone? [tone]
  (contains? #{:danger :error} tone))

(modern/defclass ToastManager
  (field items-atom)
  (field timers {})
  (field timer-meta {})
  (field ^boolean paused? false)
  (field ^number seq-num 0)
  (field ^number limit 5)
  (field ^number default-duration 4000)

  (constructor [this opts]
    (set! items-atom (atom []))
    (set! limit (or (:limit opts) 5))
    (set! default-duration (or (:default-duration opts) 4000)))

  cljs.core/IDeref
  (-deref [_] @items-atom)

  cljs.core/IWatchable
  (-notify-watches [this oldval newval]
    (-notify-watches items-atom oldval newval)
    this)
  (-add-watch [this k f]
    (add-watch items-atom k (fn [wk _ oldv newv] (f wk this oldv newv)))
    this)
  (-remove-watch [this k]
    (remove-watch items-atom k)
    this)

  Object
  (configure! [_ opts]
    (when (contains? opts :limit)
      (set! limit (or (:limit opts) 5)))
    (when (contains? opts :default-duration)
      (set! default-duration (or (:default-duration opts) 4000))))

  (clear-timer! [_ id]
    (when-let [t (get timers id)]
      (js/clearTimeout t)
      (set! timers (dissoc timers id))))

  (dismiss! [this id]
    (.clear-timer! this id)
    (set! timer-meta (dissoc timer-meta id))
    (swap! items-atom (fn [xs] (into [] (remove #(= (:id %) id)) xs))))

  (start-timer! [this id ms]
    (.clear-timer! this id)
    (when (finite-positive-ms? ms)
      (let [now (js/Date.now)
            t (js/setTimeout #(.dismiss! this id) ms)]
        (set! timers (assoc timers id t))
        (set! timer-meta (assoc timer-meta id {:remaining ms :started-at now})))))

  (schedule! [this id ms]
    (.clear-timer! this id)
    (if (finite-positive-ms? ms)
      (if paused?
        (set! timer-meta (assoc timer-meta id {:remaining ms :started-at nil}))
        (.start-timer! this id ms))
      (set! timer-meta (dissoc timer-meta id))))

  (add! [this {:keys [id title description tone duration] :as toast}]
    (let [n (inc seq-num)
          _ (set! seq-num n)
          tid (or id (str "toast-" n))
          dur (if (contains? toast :duration) duration default-duration)
          entry {:id tid
                 :title title
                 :description description
                 :tone (or tone :info)
                 :duration dur
                 :created-at (js/Date.now)}
          evicted (volatile! nil)]
      (swap! items-atom
        (fn [xs]
          (let [next-xs (conj (into [] (remove #(= (:id %) tid)) xs) entry)
                excess (- (count next-xs) limit)]
            (if (pos? excess)
              (do
                (vreset! evicted (subvec next-xs 0 excess))
                (subvec next-xs excess))
              (do
                (vreset! evicted nil)
                next-xs)))))
      (doseq [{ev-id :id} @evicted]
        (.clear-timer! this ev-id)
        (set! timer-meta (dissoc timer-meta ev-id)))
      (.schedule! this tid dur)
      tid))

  (pause-all! [this]
    (set! paused? true)
    (let [now (js/Date.now)]
      (doseq [id (keys timers)]
        (.clear-timer! this id))
      (set! timer-meta
        (reduce-kv
          (fn [acc id {:keys [remaining started-at] :as m}]
            (if (some? started-at)
              (let [elapsed (max 0 (- now started-at))
                    rem-ms (max 0 (- remaining elapsed))]
                (assoc acc id {:remaining rem-ms :started-at nil}))
              (assoc acc id m)))
          {}
          timer-meta))))

  (resume-all! [this]
    (set! paused? false)
    (doseq [{:keys [id duration]} @items-atom]
      (when (finite-positive-ms? duration)
        (let [tmeta (get timer-meta id)
              raw-rem (if tmeta (:remaining tmeta) duration)
              min-ms (min 250 duration)
              rem-ms (max min-ms raw-rem)]
          (.start-timer! this id rem-ms)))))

  (find-item [_ id]
    (some #(when (= (:id %) id) %) @items-atom))

  (remaining-ms [_ id]
    (when-let [{:keys [remaining started-at]} (get timer-meta id)]
      (if (some? started-at)
        (max 0 (- remaining (max 0 (- (js/Date.now) started-at))))
        remaining)))

  (clear! [this]
    (doseq [id (keys timers)]
      (.clear-timer! this id))
    (set! timer-meta {})
    (reset! items-atom [])))

(defn get-manager
  "Returns the `ToastManager` from component `env`, `fx-env`, `rt-ref`, or runtime keyword
   — or `nil` if `toast/init!` has not been called."
  [target]
  (if (instance? ToastManager target)
    target
    (when-let [rt-ref (rt/find-rt-ref target)]
      (::manager @rt-ref))))

(defn- resolve-manager! ^ToastManager [target]
  (or (get-manager target)
      (throw (ex-info "toast manager not found; call (toast/init! rt-ref) during app init"
               {:target target}))))

(defn- fx-handler [{::sg/keys [runtime-ref]} [action arg]]
  (when-let [^ToastManager mgr (get-manager runtime-ref)]
    (case action
      :add (.add! mgr arg)
      :dismiss (.dismiss! mgr arg)
      :clear (.clear! mgr)
      :pause-all (.pause-all! mgr)
      :resume-all (.resume-all! mgr))))

(defn init!
  "Initializes a `ToastManager` on `rt-ref` and registers `::fx` so `deftx` handlers can thread
   `(toast/add! ...)`, `(toast/dismiss! ...)`, `(toast/clear! ...)`, `(toast/pause-all! ...)`,
   and `(toast/resume-all! ...)`.
   Safe to call repeatedly across hot-reloads without replacing the existing manager."
  ([rt-ref] (init! rt-ref {}))
  ([rt-ref opts]
   (let [rt-ref (sg/get-runtime rt-ref)
         opts (or opts {})]
     (if-let [^ToastManager existing (::manager @rt-ref)]
       (.configure! existing opts)
       (let [mgr (ToastManager. opts)]
         (swap! rt-ref
           (fn [rt]
             (if (::manager rt)
               rt
               (assoc rt ::manager mgr))))))
     (sg/reg-fx rt-ref ::fx fx-handler)
     rt-ref)))

(defn items
  "Reactive bind helper for `(bind toasts (toast/items))` inside a `defc`.
   Resolves the `ToastManager` from `rt-ref` in component `env` (installed by `toast/init!`)
   and watches it via `sg/watch`."
  []
  (when-not rt/*env*
    (throw (ex-info "toast/items can only be used in component bind" {})))
  (sg/watch (resolve-manager! rt/*env*)))

(defn add!
  "Adds a toast to the resolved manager, or queues `::fx` and returns `tx-env` when given a `tx-env`."
  [target toast-map]
  (if (rt/tx-env? target)
    (sg/queue-fx target ::fx [:add toast-map])
    (let [^ToastManager mgr (resolve-manager! target)]
      (.add! mgr toast-map))))

(defn dismiss!
  "Dismisses toast `id` from the resolved manager, or queues `::fx` and returns `tx-env` when given a `tx-env`."
  [target id]
  (if (rt/tx-env? target)
    (sg/queue-fx target ::fx [:dismiss id])
    (let [^ToastManager mgr (resolve-manager! target)]
      (.dismiss! mgr id))))

(defn clear!
  "Clears all toasts from the resolved manager, or queues `::fx` and returns `tx-env` when given a `tx-env`."
  [target]
  (if (rt/tx-env? target)
    (sg/queue-fx target ::fx [:clear])
    (let [^ToastManager mgr (resolve-manager! target)]
      (.clear! mgr))))

(defn pause-all!
  "Pauses active timers on the resolved manager, or queues `::fx` and returns `tx-env` when given a `tx-env`."
  [target]
  (if (rt/tx-env? target)
    (sg/queue-fx target ::fx [:pause-all])
    (let [^ToastManager mgr (resolve-manager! target)]
      (.pause-all! mgr))))

(defn resume-all!
  "Resumes paused timers on the resolved manager, or queues `::fx` and returns `tx-env` when given a `tx-env`."
  [target]
  (if (rt/tx-env? target)
    (sg/queue-fx target ::fx [:resume-all])
    (let [^ToastManager mgr (resolve-manager! target)]
      (.resume-all! mgr))))

(defn remaining-ms [target id]
  (let [^ToastManager mgr (resolve-manager! target)]
    (.remaining-ms mgr id)))

(modern/defclass ToastViewportController
  (field env)
  (field store)
  (field dispatch-fn)
  (field destroying?)
  (field watch-key)
  (field watched-mgr nil)
  (field pause-reasons #{})

  (constructor [this ctx]
    (set! env (:env ctx))
    (set! store (:store ctx))
    (set! dispatch-fn (:dispatch ctx))
    (set! destroying? (:destroying? ctx))
    (set! watch-key (:id ctx))
    (when-let [^ToastManager mgr (get-manager env)]
      (set! watched-mgr mgr)
      (let [cur-items (vec @mgr)]
        (when (seq cur-items)
          (store/store-set! store {:items cur-items})))
      (add-watch mgr watch-key
        (fn [_ _ _ next-items]
          (store/store-set! store {:items next-items}))))
    (when-let [on-destroy (:on-destroy ctx)]
      (on-destroy
        (fn []
          (.sync-pause! this #{})
          (when watched-mgr
            (remove-watch watched-mgr watch-key)
            (set! watched-mgr nil))))))

  Object
  (manager [_]
    (get-manager env))

  (sync-pause! [this next-reasons]
    (let [was-paused? (boolean (seq pause-reasons))
          now-paused? (boolean (seq next-reasons))]
      (set! pause-reasons next-reasons)
      (when (not= was-paused? now-paused?)
        (when-not (and destroying? (destroying?))
          (store/store-set! store {:paused? now-paused?}))
        (when-let [^ToastManager mgr (.manager this)]
          (if now-paused?
            (.pause-all! mgr)
            (.resume-all! mgr))))))

  (add-pause! [this reason]
    (.sync-pause! this (conj pause-reasons reason)))

  (remove-pause! [this reason]
    (.sync-pause! this (disj pause-reasons reason)))

  (pause! [this]
    (.add-pause! this :manual))

  (resume! [this]
    (.sync-pause! this #{}))

  (duration-of [this id props]
    (let [raw (or (:duration props)
                  (when-let [^ToastManager mgr (.manager this)]
                    (:duration (.find-item mgr id))))]
      (when (finite-positive-ms? raw)
        raw)))

  (place-progress! [this ^js el id props]
    (when-let [dur (.duration-of this id props)]
      (.. el -style (setProperty "--toast-duration" (str dur "ms")))
      (when-let [^ToastManager mgr (.manager this)]
        (let [rem-ms (.remaining-ms mgr id)
              gone (if (number? rem-ms) (max 0 (- dur rem-ms)) 0)]
          (when (fn? (.-getAnimations el))
            (doseq [^js anim (array-seq (.getAnimations el #js {:subtree true}))]
              (when (js-in "animationName" anim)
                (try (set! (.-currentTime anim) gone) (catch :default _)))))))))

  (dismiss! [this id props event]
    (let [canceled? (dispatch-fn :on-dismiss id
                      {:reason :press
                       :event event
                       :cb (:on-dismiss props)
                       :omit-value? true
                       :payload {:id id}})]
      (when (and (not canceled?) (some? id))
        (when-let [^ToastManager mgr (.manager this)]
          (.dismiss! mgr id)))
      (not canceled?))))

(def viewport-primitive
  "Top-layer Toast viewport primitive. Stays promoted above any modal dialog/drawer."
  (store/define-primitive
    {:name ::toast
     :state (fn [_opts]
              {:paused? false
               :items []})
     :api (fn [ctx]
            (ToastViewportController. ctx))
     :slots
     {:viewport
      {:role "region"
       :attrs (fn [state _]
                {:aria-label "Notifications"
                 :aria-live "polite"
                 :data-paused (when (:paused? state) "")})
       :on {:pointerenter (fn [_ {:keys [api]}]
                            (let [^ToastViewportController ctrl api]
                              (.add-pause! ctrl :hover)))
            :pointerleave (fn [_ {:keys [api]}]
                            (let [^ToastViewportController ctrl api]
                              (.remove-pause! ctrl :hover)))
            :focusin (fn [_ {:keys [api]}]
                       ;; Only pause timers on keyboard/virtual focus; pointer clicks on toast buttons
                       ;; shouldn't leave timers frozen after the pointer moves away.
                       (let [src (dom/current-source)]
                         (when (or (dom/focus-from-keyboard?)
                                   (= src :keyboard)
                                   (= src :virtual))
                           (let [^ToastViewportController ctrl api]
                             (.add-pause! ctrl :focus)))))
            :focusout (fn [^js event {:keys [api el]}]
                        (let [next-target (.-relatedTarget event)]
                          (when-not (and el next-target (dom/composed-contains? el next-target))
                            (let [^ToastViewportController ctrl api]
                              (.remove-pause! ctrl :focus)))))}
       :bind (fn [el {:keys [api]}]
               (let [^ToastViewportController ctrl api
                     stop-layer (layers/bind-persistent-layer! el (.-env ctrl)
                                  {:keep-on-top? true
                                   :idle? (fn []
                                            (let [^ToastManager mgr (.manager ctrl)]
                                              (or (nil? mgr) (empty? (.-items mgr)))))})
                     sync-vis! (fn []
                                 (if (.-hidden js/document)
                                   (.add-pause! ctrl :hidden)
                                   (.remove-pause! ctrl :hidden)))
                     off-vis (dom/on js/document "visibilitychange" (fn [_] (sync-vis!)) nil)]
                 (when (.-hidden js/document)
                   (.add-pause! ctrl :hidden))
                 (fn []
                   (when off-vis (off-vis))
                   (.remove-pause! ctrl :hidden)
                   (.remove-pause! ctrl :hover)
                   (.remove-pause! ctrl :focus)
                   (when stop-layer (stop-layer)))))}

      :item
      {:role (fn [_ {:keys [props]}]
               (if (urgent-tone? (:tone props)) "alert" "status"))
       :roles ["alert" "status"]
       :attrs (fn [state {:keys [props api]}]
                (let [tone (or (:tone props) :info)
                      dur (.duration-of ^ToastViewportController api (:id props) props)]
                  (cond-> {:aria-live (if (urgent-tone? tone) "assertive" "polite")
                           :data-tone (name tone)
                           :data-paused (when (and dur (:paused? state)) "")}
                    dur (assoc :style {:--toast-duration (str dur "ms")}))))}

      :progress
      {:present (fn [_ {:keys [props api]}]
                  (some? (.duration-of ^ToastViewportController api (:id props) props)))
       :state (fn [state {:keys [props api]}]
                (let [dur (.duration-of ^ToastViewportController api (:id props) props)]
                  {:paused? (boolean (and dur (:paused? state)))
                   :duration dur}))
       :attrs (fn [state {:keys [props api]}]
                (let [dur (.duration-of ^ToastViewportController api (:id props) props)]
                  (cond-> {:aria-hidden "true"
                           :data-paused (when (and dur (:paused? state)) "")}
                    dur (assoc :style {:--toast-duration (str dur "ms")}))))
       :bind (fn [el {:keys [props api]}]
               (.place-progress! ^ToastViewportController api el (:id props) props)
               (fn []))}

      :close
      {:attrs (fn [_ _]
                {:type "button"
                 :aria-label "Dismiss notification"})
       :press (fn [{:keys [props api]} event]
                (let [^ToastViewportController ctrl api]
                  (.dismiss! ctrl (:id props) props event)))}}}))
