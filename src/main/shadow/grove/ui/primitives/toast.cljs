(ns shadow.grove.ui.primitives.toast
  "Persistent Top-Layer toast notification store and viewport primitive (`role=\"region\"` /
   `role=\"status\"` / `role=\"alert\"`) that stays above modals and pauses timers on hover/focus.

   Exports:
   - `create-toast-manager` — creates a reactive `ToastManager` (`IDeref` + `IWatchable`).
   - `add!`, `dismiss!`, `clear!`, `pause-all!`, `resume-all!`, `remaining-ms` — store ops.
   - `viewport-primitive` — `define-primitive` spec (`::toast`).

   Options:
   - `create-toast-manager`: `{:limit 5 :default-duration 4000}`. `add!` accepts `{:id :title
     :description :tone :duration}` (`:tone` default `:info`; non-finite/`:duration nil` stays).
   - `viewport-primitive` (`ui/use` / `ui/sync!`): `:manager` (`ToastManager` instance).

   Slots & Props:
   - `:viewport` — Top-Layer container (`role=\"region\"`, `aria-label=\"Notifications\"`,
     `aria-live=\"polite\"`, `data-paused`).
   - `:item` (`{:id tid :tone kw}`) — toast item (`role=\"alert\"` + `aria-live=\"assertive\"`
     for `:danger`/`:error`, else `role=\"status\"` + `aria-live=\"polite\"`, `data-tone`).
   - `:close` (`{:id tid :on-dismiss fn-or-ev}`) — dismiss button (`type=\"button\"`,
     `aria-label=\"Dismiss notification\"`).
   - No `ui/when-present` slots; no CSS custom vars.

   Events:
   - Pressing `:close` without `:on-dismiss` emits non-bubbling `::dismiss` with `{:id tid}`.
     If `:on-dismiss` is a keyword/map, emits it with `{:id tid}`; if a fn, calls `(f env)`.

   Example:
     (defc toast-region [^:stable mgr]
       (ref vp (ui/use toast/viewport-primitive {:manager mgr}))
       (bind items (sg/watch mgr))
       (event ::toast/dismiss [_ {:keys [id]} _] (toast/dismiss! mgr id))
       (render
         (<< [:div {:ui/part [vp :viewport]}
              (sg/each items :id [{:keys [id title tone]}]
                (<< [:div {:ui/part [vp :item {:id id :tone tone}]}
                     [:span title]
                     [:button {:ui/part [vp :close {:id id}]} \"×\"]]))])))"
  (:require
    [shadow.cljs.modern :as modern]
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

(defn create-toast-manager
  "Creates a reactive `ToastManager` (implements `IDeref` + `IWatchable` for `sg/watch` directly)."
  [opts]
  (ToastManager. (or opts {})))

(defn add! [^ToastManager mgr toast-map]
  (.add! mgr toast-map))

(defn dismiss! [^ToastManager mgr id]
  (.dismiss! mgr id))

(defn clear! [^ToastManager mgr]
  (.clear! mgr))

(defn pause-all! [^ToastManager mgr]
  (.pause-all! mgr))

(defn resume-all! [^ToastManager mgr]
  (.resume-all! mgr))

(defn remaining-ms [^ToastManager mgr id]
  (.remaining-ms mgr id))

(modern/defclass ToastViewportController
  (field store)
  (field options-fn)
  (field pause-reasons #{})

  (constructor [this ctx]
    (set! store (:store ctx))
    (set! options-fn (:options ctx)))

  Object
  (sync-pause! [_ next-reasons]
    (let [was-paused? (boolean (seq pause-reasons))
          now-paused? (boolean (seq next-reasons))]
      (set! pause-reasons next-reasons)
      (when (not= was-paused? now-paused?)
        (store/store-set! store {:paused? now-paused?})
        (when-let [mgr (:manager (options-fn))]
          (if now-paused?
            (pause-all! mgr)
            (resume-all! mgr))))))

  (add-pause! [this reason]
    (.sync-pause! this (conj pause-reasons reason)))

  (remove-pause! [this reason]
    (.sync-pause! this (disj pause-reasons reason)))

  (pause! [this]
    (.add-pause! this :manual))

  (resume! [this]
    (.sync-pause! this #{})))

(def viewport-primitive
  "Top-layer Toast viewport primitive. Stays promoted above any modal dialog/drawer."
  (store/define-primitive
    {:name ::toast
     :state (fn [_opts] {:paused? false})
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
                       (let [^ToastViewportController ctrl api]
                         (.add-pause! ctrl :focus)))
            :focusout (fn [^js event {:keys [api el]}]
                        (let [next-target (.-relatedTarget event)]
                          (when-not (and el next-target (dom/composed-contains? el next-target))
                            (let [^ToastViewportController ctrl api]
                              (.remove-pause! ctrl :focus)))))}
       :bind (fn [el {:keys [api]}]
               (let [^ToastViewportController ctrl api
                     stop-layer (layers/bind-persistent-layer! el)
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
       :attrs (fn [_ {:keys [props]}]
                (let [tone (or (:tone props) :info)]
                  {:aria-live (if (urgent-tone? tone) "assertive" "polite")
                   :data-tone (name tone)}))}

      :close
      {:attrs (fn [_ _]
                {:type "button"
                 :aria-label "Dismiss notification"})
       :press (fn [{:keys [props instance]} event]
                (let [f (:on-dismiss props)
                      emit (get-in instance [:ctx :emit-event])]
                  (cond
                    (fn? f) (f (get-in instance [:ctx :env]))
                    (and (some? f) (fn? emit)) (emit f {:id (:id props)} event)
                    (fn? emit) (emit {:e ::dismiss :e/bubble? false} {:id (:id props)} event))))}}}))
