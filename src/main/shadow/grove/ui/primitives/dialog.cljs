(ns shadow.grove.ui.primitives.dialog
  "Accessible modal Dialog (`role=\"dialog\"`), Alert Dialog (`role=\"alertdialog\"`), and
   RTL-aware swipe-to-dismiss Slide-Over Drawer primitives over Top-Layer `behavior/popup`.

   Exports: `primitive` (`::dialog`), `alert-primitive` (`::alert-dialog`),
   `drawer-primitive` (`::drawer`), `resolve-drawer-side`, `compute-swipe-threshold`,
   `bind-drawer-swipe!`.

   Options:
   - Static (`ui/use`): `:id`, `:default-open?` (`false`), `:default-payload`,
     `:outside-press` (`:click` dialog/drawer, `:none` alert-dialog), `:positioned?` (`false`),
     `:on-open-change`, `:on-payload-change`, `:on-dismiss-attempt`.
   - Synced (`ui/sync!`): `:open?`, `:payload` (controlled), `:modal?` (`true`), `:trap-focus?`
     (defaults to `:modal?`), `:dismissible?` (`true`), `:initial-focus` (`:auto` | `:none` |
     `:content` | selector | fn), `:final-focus` (`:trigger` | `:none` | selector | fn),
     `:close-on-anchor-hidden?` (`true`), `:side` / `:align` / `:side-offset` / `:align-offset`
     / `:collision-padding` / `:arrow-padding` (when `:positioned?`).
   - `drawer-primitive` extras: `:side` (`:right`; `:left`/`:right`/`:top`/`:bottom`/`:start`/
     `:end`/`:inline-start`/`:inline-end`), `:swipe?` (`true`), `:swipe-threshold` (`0.35` or px),
     `:swipe-velocity` (`0.5` px/ms).

   Slots & Props:
   - `:trigger` (keyed `:id`/`:value`/`:index`, props `:payload`, `:disabled?`) — `aria-haspopup=\"dialog\"`,
     `aria-expanded`, `aria-controls`, `data-open`/`data-closed`, `data-disabled`.
   - `:backdrop` (`ui/when-present`, `:keep-mounted?`) — `aria-hidden=\"true\"`, `hidden`,
     `data-open`/`data-closed`, `data-starting-style`/`data-ending-style`.
   - `:content` (`ui/when-present`, `:keep-mounted?`) — `role=\"dialog\"`/`\"alertdialog\"`,
     `aria-modal=\"true\"`, `aria-labelledby`, `aria-describedby`, `hidden`, `data-open`/`data-closed`,
     `data-starting-style`/`data-ending-style`; `drawer-primitive` adds `data-side`, `data-swiping`,
     and `--drawer-swipe-progress`.
   - `:title` / `:description` (`aria-labelledby`/`aria-describedby`), `:close` (`type=\"button\"`).

   Events: `::dialog/open-change`, `::dialog/payload-change` (`{:value :reason :source}`),
   `::dialog/dismiss-attempt` (`{:reason}` when `:dismissible? false`).

   Mobile / iOS WebKit note: avoid CSS `opacity`/`transform` enter transitions on `:content`
   for full-screen mobile sheets that auto-focus an `<input>` on open—running a composited
   transition while the iOS virtual keyboard opens and resizes the viewport corrupts WebKit's
   nested `WKChildScrollView` hit-test geometry (scrolling inside inner `overflow-y: auto`
   containers stops working in the upper viewport). Use `transition: none` on small screens.

   Example:
   ```clojure
   (defc confirm-dialog []
     (ref dlg (ui/use dialog/primitive {}))
     (render
       (<< [:button {:ui/part [dlg :trigger]} \"Open\"]
           (ui/when-present [dlg :backdrop]
             (<< [:div {:ui/part [dlg :backdrop]}]))
           (ui/when-present [dlg :content]
             (<< [:div {:ui/part [dlg :content]}
                  [:h2 {:ui/part [dlg :title]} \"Confirm\"]
                  [:button {:ui/part [dlg :close]} \"Close\"]])))))
   ```"
  (:require
    [shadow.grove.ui.behavior.popup :as popup]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.math :as math]
    [shadow.grove.ui.protocols :as p]
    [shadow.grove.ui.store :as store]))

(def swipe-ignore-selector
  "[data-drawer-no-drag], input, textarea, select, [role='slider'], [contenteditable]:not([contenteditable='false'])")

(defn resolve-drawer-side
  "Resolves logical sides (`:start`, `:end`, `:inline-start`, `:inline-end`) against live RTL direction
   into physical `:left`, `:right`, `:top`, or `:bottom`."
  [raw-side ^js el]
  (let [target (cond
                 (and el (.-isConnected el)) el
                 (exists? js/document) (.-documentElement js/document)
                 :else nil)
        rtl? (dom/is-rtl? target)]
    (math/physical-side (or raw-side :right) rtl?)))

(defn swipe-target-ignored? [^js target]
  (boolean
    (and target
         (fn? (.-closest target))
         (some? (.closest target swipe-ignore-selector)))))

(defn scrollable-overflow? [val]
  (or (= "auto" val) (= "scroll" val)))

(defn has-scroll-room?
  "Returns true if `target` or any ancestor up through `root-el` can scroll in the swipe-dismiss direction."
  [^js target ^js root-el side]
  (let [vert? (or (= side :top) (= side :bottom))]
    (loop [^js node target]
      (if (or (nil? node) (not= 1 (.-nodeType node)))
        false
        (let [^js cs (when (exists? js/getComputedStyle) (js/getComputedStyle node))
              can-scroll?
              (when cs
                (if vert?
                  (and (scrollable-overflow? (.-overflowY cs))
                       (> (.-scrollHeight node) (.-clientHeight node))
                       (if (= side :bottom)
                         (> (.-scrollTop node) 0)
                         (< (+ (.-scrollTop node) (.-clientHeight node)) (- (.-scrollHeight node) 1))))
                  (and (scrollable-overflow? (.-overflowX cs))
                       (> (.-scrollWidth node) (.-clientWidth node))
                       (let [rtl? (= "rtl" (.-direction cs))
                             sl (.-scrollLeft node)
                             cw (.-clientWidth node)
                             sw (.-scrollWidth node)]
                         (if rtl?
                           (if (= side :left)
                             (< sl 0)
                             (> sl (- cw sw -1)))
                           (if (= side :right)
                             (> sl 0)
                             (< (+ sl cw) (- sw 1))))))))]
          (cond
            can-scroll? true
            (identical? node root-el) false
            :else (recur (.-parentElement node))))))))

(defn swipe-deltas
  "Projects `(dx, dy)` into `[primary cross]` where positive `primary` moves toward the dismiss edge."
  [side dx dy]
  (case side
    :left [(- dx) dy]
    :right [dx dy]
    :top [(- dy) dx]
    :bottom [dy dx]
    [dx dy]))

(defn swipe-transform [side offset]
  (case side
    :left (str "translate3d(" (- offset) "px, 0, 0)")
    :right (str "translate3d(" offset "px, 0, 0)")
    :top (str "translate3d(0, " (- offset) "px, 0)")
    :bottom (str "translate3d(0, " offset "px, 0)")
    ""))

(defn rubber-band-offset
  "Applies damped rubber-band resistance for non-dismissible drawers."
  [offset]
  (if (<= offset 0)
    0.0
    (/ (* 0.35 offset) (+ 1.0 (/ offset 150.0)))))

(defn compute-swipe-threshold
  "Computes pixel threshold from `:swipe-threshold` (0..1 fraction of drawer size or explicit px >= 1;
   default 0.35 of drawer size or 80px fallback)."
  [opt-threshold dim]
  (cond
    (and (number? opt-threshold) (pos? opt-threshold) (< opt-threshold 1))
    (if (pos? dim) (* (double opt-threshold) dim) 80.0)

    (and (number? opt-threshold) (>= opt-threshold 1))
    (double opt-threshold)

    :else
    (if (pos? dim) (* 0.35 dim) 80.0)))

(defn clear-swipe-styles! [^js el]
  (when el
    (.removeAttribute el "data-swiping")
    (set! (.. el -style -transition) "")
    (set! (.. el -style -transform) "")
    (.. el -style (removeProperty "--drawer-swipe-progress"))))

(defn bind-drawer-swipe!
  "Attaches pointer/touch swipe-to-dismiss gesture tracking on drawer `:content` element `el`.
   Options read live from primitive options:
   - `:swipe?`          (default true)
   - `:swipe-threshold` (default 0.35 fraction of drawer dimension or 80px)
   - `:swipe-velocity`  (default 0.5 px/ms)
   - `:dismissible?`    (default true; when false applies rubber-band resistance and fires dismiss-attempt)"
  [^js el {:keys [api store instance]}]
  (let [gesture (volatile! nil)
        win-cleanups (volatile! nil)
        swallow-cleanup (volatile! nil)
        read-opts (fn []
                    (let [opt-fn (get-in instance [:ctx :options])]
                      (or (when (fn? opt-fn) (opt-fn)) {})))
        stop-swallow! (fn []
                        (when-let [f @swallow-cleanup]
                          (vreset! swallow-cleanup nil)
                          (f)))
        stop-window! (fn []
                       (when-let [f @win-cleanups]
                         (vreset! win-cleanups nil)
                         (f)))
        abort-gesture! (fn []
                         (let [was-locked? (:locked? @gesture)]
                           (vreset! gesture nil)
                           (stop-window!)
                           (when was-locked?
                             (clear-swipe-styles! el))))
        swallow-trailing-click! (fn []
                                  (stop-swallow!)
                                  (let [off (dom/on el "click"
                                              (fn [^js e]
                                                (.preventDefault e)
                                                (.stopPropagation e)
                                                (stop-swallow!))
                                              #js {:capture true})
                                        tid (js/setTimeout (fn [] (stop-swallow!)) 50)]
                                    (vreset! swallow-cleanup
                                      (fn []
                                        (js/clearTimeout tid)
                                        (when off (off))))))
        on-move (fn [^js e]
                  (when-let [g @gesture]
                    (when (= (.-pointerId e) (:pointer-id g))
                      (let [side (:side g)
                            dx (- (.-clientX e) (:start-x g))
                            dy (- (.-clientY e) (:start-y g))
                            [primary cross] (swipe-deltas side dx dy)
                            locked? (:locked? g)]
                        (if-not locked?
                          (when (>= (js/Math.hypot dx dy) 8.0)
                            (if (and (pos? primary) (> (js/Math.abs primary) (js/Math.abs cross)))
                              (do
                                (.setAttribute el "data-swiping" "")
                                (set! (.. el -style -transition) "none")
                                (when (.-cancelable e)
                                  (.preventDefault e))
                                (let [o (read-opts)
                                      dismissible? (if (contains? o :dismissible?) (boolean (:dismissible? o)) true)
                                      raw-off (max 0.0 primary)
                                      vis-off (if dismissible? raw-off (rubber-band-offset raw-off))
                                      dim (if (or (= side :left) (= side :right)) (.-offsetWidth el) (.-offsetHeight el))
                                      denom (if (pos? dim) dim 240.0)
                                      progress (math/clamp (/ vis-off denom) 0.0 1.0)
                                      now (js/performance.now)
                                      dt (- now (:last-t g))
                                      vel (if (pos? dt) (/ primary dt) 0.0)]
                                  (.. el -style (setProperty "--drawer-swipe-progress" (.toFixed progress 3)))
                                  (set! (.. el -style -transform) (swipe-transform side vis-off))
                                  (vreset! gesture
                                    (assoc g
                                      :locked? true
                                      :last-x (.-clientX e)
                                      :last-y (.-clientY e)
                                      :last-t now
                                      :velocity vel
                                      :raw-offset raw-off
                                      :offset vis-off))))
                              (abort-gesture!)))
                          (let [o (read-opts)
                                dismissible? (if (contains? o :dismissible?) (boolean (:dismissible? o)) true)
                                raw-off (max 0.0 primary)
                                vis-off (if dismissible? raw-off (rubber-band-offset raw-off))
                                dim (if (or (= side :left) (= side :right)) (.-offsetWidth el) (.-offsetHeight el))
                                denom (if (pos? dim) dim 240.0)
                                progress (math/clamp (/ vis-off denom) 0.0 1.0)
                                now (js/performance.now)
                                dt (- now (:last-t g))
                                [step-p _] (swipe-deltas side
                                             (- (.-clientX e) (:last-x g))
                                             (- (.-clientY e) (:last-y g)))
                                vel (if (pos? dt)
                                      (+ (* 0.7 (/ step-p dt)) (* 0.3 (:velocity g)))
                                      (:velocity g))]
                            (when (.-cancelable e)
                              (.preventDefault e))
                            (.. el -style (setProperty "--drawer-swipe-progress" (.toFixed progress 3)))
                            (set! (.. el -style -transform) (swipe-transform side vis-off))
                            (vreset! gesture
                              (assoc g
                                :last-x (.-clientX e)
                                :last-y (.-clientY e)
                                :last-t now
                                :velocity vel
                                :raw-offset raw-off
                                :offset vis-off))))))))
        on-end (fn [^js e]
                 (when-let [g @gesture]
                   (when (= (.-pointerId e) (:pointer-id g))
                     (let [was-locked? (:locked? g)
                           canceled? (= "pointercancel" (.-type e))
                           side (:side g)
                           raw-off (:raw-offset g)
                           now (js/performance.now)
                           vel (if (> (- now (:last-t g)) 100.0) 0.0 (:velocity g))]
                       (vreset! gesture nil)
                       (stop-window!)
                       (when was-locked?
                         (clear-swipe-styles! el)
                         (swallow-trailing-click!)
                         (let [o (read-opts)
                               dim (if (or (= side :left) (= side :right)) (.-offsetWidth el) (.-offsetHeight el))
                               threshold-px (compute-swipe-threshold (:swipe-threshold o) dim)
                               vel-threshold (if (number? (:swipe-velocity o)) (double (:swipe-velocity o)) 0.5)
                               should-dismiss? (and (not canceled?)
                                                    (or (>= raw-off threshold-px)
                                                        (>= vel vel-threshold)))]
                           (when should-dismiss?
                             (p/-popup-dismiss! api :swipe {:event e :focus? true}))))))))
        off-down (dom/on el "pointerdown"
                   (fn [^js e]
                     (let [o (read-opts)
                           st (store/store-get store)]
                       (when (and (:open? st)
                                  (not= false (:swipe? o))
                                  (not (and (= "mouse" (.-pointerType e)) (not= 0 (.-button e))))
                                  (not (swipe-target-ignored? (.-target e))))
                         (let [side (resolve-drawer-side (:side st) el)]
                           (when-not (has-scroll-room? (.-target e) el side)
                             (abort-gesture!)
                             (vreset! gesture
                               {:pointer-id (.-pointerId e)
                                :side side
                                :start-x (.-clientX e)
                                :start-y (.-clientY e)
                                :last-x (.-clientX e)
                                :last-y (.-clientY e)
                                :last-t (js/performance.now)
                                :velocity 0.0
                                :locked? false
                                :raw-offset 0.0
                                :offset 0.0})
                             (let [u1 (dom/on js/window "pointermove" on-move nil)
                                   u2 (dom/on js/window "pointerup" on-end nil)
                                   u3 (dom/on js/window "pointercancel" on-end nil)]
                               (vreset! win-cleanups
                                 (fn []
                                   (when u1 (u1))
                                   (when u2 (u2))
                                   (when u3 (u3))))))))))
                   nil)]
    (fn []
      (when off-down (off-down))
      (stop-window!)
      (stop-swallow!)
      (vreset! gesture nil)
      (clear-swipe-styles! el))))

(defn make-dialog-primitive
  [prim-name preset-key role-name extra-content-slot]
  (store/define-primitive
    {:name prim-name
     :controlled #{:open? :payload}
     :state (fn [opts]
              (merge (popup/popup-state opts)
                     (when (= preset-key :drawer)
                       {:side (or (:side opts) :right)})))
     :sync (fn [state opts]
             (merge (popup/popup-sync state opts)
                    (when (= preset-key :drawer)
                      {:side (or (:side opts) :right)})))
     :api (fn [ctx]
            (popup/create-popup ctx {:preset preset-key}))
     :slots
     {:trigger (popup/popup-trigger-slot {:haspopup "dialog"})
      :backdrop (popup/popup-backdrop-slot)
      :viewport (popup/popup-viewport-slot)
      :content (store/compose-slot
                 (popup/popup-content-slot {:role role-name :modal-attr? true})
                 {:attrs (fn [state _]
                           {:data-viewport (when (:viewport? state) "")})}
                 extra-content-slot)
      :title (popup/popup-title-slot)
      :description (popup/popup-description-slot)
      :close (popup/popup-close-slot)}}))

(def primitive
  "Standard modal Dialog (`role=\"dialog\"`, Top Layer, focus trap, inert backdrop, Escape & outside-press)."
  (make-dialog-primitive ::dialog :dialog "dialog" nil))

(def alert-primitive
  "Destructive/Confirmation Alert Dialog (`role=\"alertdialog\"`, outside-press disabled)."
  (make-dialog-primitive ::alert-dialog :alert-dialog "alertdialog" nil))

(def drawer-primitive
  "Slide-over Drawer (`role=\"dialog\"`, exposes physical `data-side` :left|:right|:top|:bottom
   with RTL resolution for `:start`/`:end` and pointer/touch swipe-to-dismiss)."
  (make-dialog-primitive ::drawer :drawer "dialog"
    {:state (fn [state {:keys [el]}]
              {:side (resolve-drawer-side (:side state) el)})
     :attrs (fn [state {:keys [el]}]
              {:data-side (name (resolve-drawer-side (:side state) el))})
     :bind bind-drawer-swipe!}))
