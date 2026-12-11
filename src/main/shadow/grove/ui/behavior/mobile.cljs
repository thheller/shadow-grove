(ns shadow.grove.ui.behavior.mobile
  "Mobile visual viewport, safe-area inset, on-screen keyboard avoidance, and sheet breakpoint helpers.

   Exports:
   - `(matches-sheet?)`: one-shot check for `(max-width: 640px) and (pointer: coarse)`.
   - `(create-sheet-media & [opts])`: reactive `SheetMedia` (`IDeref` + `IWatchable` + `IRefDestroy`)
     watching `(max-width: 640px) and (pointer: coarse)` (or custom `:query` / `:view`).
   - `(sheet?)`: reactive `defc` bind helper `(bind sheet? (mobile/sheet?))` lazily shared on `rt-ref`.
   - `(bind-viewport! el opts?)` (`:on-change` callback): sets `--keyboard-inset`,
     `--visual-viewport-width`, `--visual-viewport-height`, `--visual-viewport-top`,
     and `data-keyboard` on `el`; returns a zero-arg cleanup fn. Works with `:ui/bind`.
   - `(bind-avoid-keyboard! el)`: lifts a fixed/sticky bottom bar via CSS `translate`
     above the on-screen keyboard and toggles `data-keyboard`; returns cleanup fn. Works with `:ui/bind`.
   - `measure-viewport` [view vv], `keyboard-inset` [view size keyboard].

   Usage:
     ;; In a defc component:
     (bind sheet? (mobile/sheet?))
     ;; [:div {:ui/bind mobile/bind-avoid-keyboard!} ...]
     ;; [:div {:ui/bind [mobile/bind-viewport! {:on-change on-vp}]} ...]"
  (:require
    [clojure.string :as str]
    [shadow.cljs.modern :as modern]
    [shadow.grove :as sg]
    [shadow.grove.protocols :as gp]
    [shadow.grove.runtime :as rt]))

(def ^:const sheet-media-query
  "(max-width: 640px) and (pointer: coarse)")

(defn matches-sheet?
  "True when the viewport matches the responsive mobile sheet breakpoint
   `(max-width: 640px) and (pointer: coarse)`."
  []
  (boolean
    (and (exists? js/window)
         (fn? (.-matchMedia js/window))
         (.-matches (.matchMedia js/window sheet-media-query)))))

(modern/defclass SheetMedia
  (field query-str)
  (field view-opt)
  (field ^boolean state false)
  (field listeners)
  (field watches {})
  (field mql nil)
  (field on-change nil)

  (constructor [this opts]
    (let [o (or opts {})]
      (set! query-str (or (:query o) sheet-media-query))
      (set! view-opt (:view o))
      (set! state (boolean (:initial o)))
      (set! listeners (js/Set.))
      (set! watches {})
      (set! mql nil)
      (set! on-change
        (fn []
          (let [nxt (.read-now this)]
            (when (not= nxt state)
              (set! state nxt)
              (doseq [l (js/Array.from listeners)]
                (l nxt))))))))

  cljs.core/IDeref
  (-deref [this]
    (.get-state this))

  cljs.core/IWatchable
  (-notify-watches [this _oldval _newval]
    this)
  (-add-watch [this k f]
    (when-let [old-unsub (get watches k)]
      (old-unsub))
    (let [prev-ref (volatile! (.get-state this))
          unsub (.subscribe this
                  (fn [next-st]
                    (let [prev @prev-ref]
                      (vreset! prev-ref next-st)
                      (when (not= prev next-st)
                        (f k this prev next-st)))))]
      (set! watches (assoc watches k unsub)))
    this)
  (-remove-watch [this k]
    (when-let [unsub (get watches k)]
      (unsub)
      (set! watches (dissoc watches k)))
    this)

  gp/IRefDestroy
  (-ref-destroy! [_]
    (doseq [[_ unsub] watches]
      (when unsub (unsub)))
    (set! watches {})
    (.clear listeners)
    (when mql
      (.removeEventListener ^js mql "change" on-change)
      (set! mql nil)))

  Object
  (media-query [_]
    (let [^js view (or view-opt (when (exists? js/window) js/window))]
      (when (and view (fn? (.-matchMedia view)))
        (.matchMedia view query-str))))

  (read-now [this]
    (if-let [^js q (or mql (.media-query this))]
      (boolean (.-matches q))
      state))

  (get-state [this]
    (let [nxt (.read-now this)]
      (when (not= nxt state)
        (set! state nxt))
      state))

  (subscribe [this listener]
    (let [entry (fn [st] (listener st))]
      (.add listeners entry)
      (when (= 1 (.-size listeners))
        (when-let [^js q (.media-query this)]
          (set! mql q)
          (set! state (boolean (.-matches q)))
          (.addEventListener q "change" on-change)))
      (fn []
        (when (and (.delete listeners entry) (zero? (.-size listeners)))
          (when mql
            (.removeEventListener ^js mql "change" on-change)
            (set! mql nil)))))))

(defn create-sheet-media
  "Creates a reactive `SheetMedia` watcher (`IDeref` + `IWatchable` + `IRefDestroy`)
   for `(max-width: 640px) and (pointer: coarse)` (or custom `:query`/`:view`/`:initial`)."
  ([] (create-sheet-media nil))
  ([opts] (SheetMedia. opts)))

(defn sheet?
  "Reactive bind helper for `(bind mobile? (mobile/sheet?))` inside a `defc`.
   Lazily caches a shared `SheetMedia` watcher on `rt-ref` and watches it via `sg/watch`."
  []
  (when-not rt/*env*
    (throw (ex-info "mobile/sheet? can only be used in component bind" {})))
  (let [rt-ref (or (rt/find-rt-ref rt/*env*)
                   (throw (ex-info "mobile/sheet? requires ::sg/runtime-ref in env" {:env rt/*env*})))
        media (or (::sheet-media @rt-ref)
                  (let [m (create-sheet-media)]
                    (swap! rt-ref (fn [rt] (if (::sheet-media rt) rt (assoc rt ::sheet-media m))))
                    (::sheet-media @rt-ref)))]
    (sg/watch media)))

;; ============================================================================
;; 1. Visual Viewport & On-Screen Keyboard Measurement
;; ============================================================================

(def ^:private keyboardless-input-types
  #{"button" "checkbox" "color" "file" "hidden" "image" "radio" "range" "reset" "submit"})

(defn- keyboard-field? [^js target]
  (let [^js el (loop [^js n target]
                 (if (and n (.-shadowRoot n) (.-activeElement (.-shadowRoot n)))
                   (recur (.-activeElement (.-shadowRoot n)))
                   n))]
    (boolean
      (when (and el (.-tagName el))
        (or (.-isContentEditable el)
            (= "TEXTAREA" (.-tagName el))
            (= "IFRAME" (.-tagName el))
            (and (= "INPUT" (.-tagName el))
                 (not (contains? keyboardless-input-types (.-type el)))))))))

(defn measure-viewport [^js view ^js vv]
  (if vv
    {:width (.-width vv)
     :layout-height (.-innerHeight view)
     :height (.-height vv)
     :offset-top (.-offsetTop vv)
     :scale (.-scale vv)}
    {:width (.-innerWidth view)
     :layout-height (.-innerHeight view)
     :height (.-innerHeight view)
     :offset-top 0
     :scale 1}))

(defonce ^:private page-zoom (js/WeakMap.))

(defn keyboard-inset
  "Computes bottom keyboard inset in CSS pixels given visual viewport `size` and estimated `keyboard` height."
  [^js view {:keys [layout-height offset-top height scale]} keyboard]
  (let [covered (max 0.0 (- (double layout-height) (double offset-top) (double height)))]
    (when (<= (js/Math.abs (- (double height) (double layout-height))) 1.0)
      (.set page-zoom view (double scale)))
    (if (pos? keyboard)
      (js/Math.round (min (double keyboard) covered))
      (if (> (double scale) (+ (or (.get page-zoom view) 1.0) 0.01))
        0
        (js/Math.round covered)))))

(defn keyboard-open?
  "True when the on-screen keyboard is open: it covers part of the layout viewport or a field has it open."
  [^js view size keyboard]
  (boolean (or (pos? keyboard) (pos? (keyboard-inset view size 0)))))

(defn- make-keyboard-height [^js view]
  (let [before (volatile! {:width 0.0 :height 0.0})
        touch-mql (when (fn? (.-matchMedia view)) (.matchMedia view "(any-pointer: coarse)"))
        fine-mql (when (fn? (.-matchMedia view)) (.matchMedia view "(pointer: fine)"))
        outer-ref (volatile! (.-outerHeight view))]
    (fn [{:keys [width height layout-height scale]} ^js event]
      (let [s (double scale)
            now {:width (* (double width) s)
                 :height (* (double height) s)}
            ev-type (when event (.-type event))
            moving? (and (= ev-type "focusout") (keyboard-field? (.-relatedTarget event)))]
        ;; A touch laptop window resizing vertically isn't an on-screen keyboard
        (when (not= (.-outerHeight view) @outer-ref)
          (vreset! outer-ref (.-outerHeight view))
          (when (and fine-mql (.-matches fine-mql) (<= (js/Math.abs (- (:width now) (:width @before))) 1.0))
            (vreset! before now)))
        (cond
          (and touch-mql (not (.-matches touch-mql)))
          0

          (and (not (keyboard-field? (.-activeElement (.-document view))))
               (not moving?))
          (do
            (when-not (and ev-type (str/starts-with? ev-type "focus"))
              (vreset! before now))
            0)

          :else
          (do
            (when (> (js/Math.abs (- (:width now) (:width @before))) 1.0)
              (vreset! before {:width (:width now) :height (* (double layout-height) s)}))
            (max 0 (js/Math.round (/ (- (:height @before) (:height now)) s)))))))))

(defonce ^:private vv-followers (js/WeakMap.))

(defn- follow-visual-viewport [^js view ^js vv follower]
  (let [shared (or (.get vv-followers vv)
                   (let [fs (js/Set.)
                         on-ev (fn [^js ev]
                                 (let [sz (measure-viewport view vv)]
                                   (doseq [f (js/Array.from fs)] (f sz ev))))
                         _ (.addEventListener vv "resize" on-ev)
                         _ (.addEventListener vv "scroll" on-ev)
                         entry {:followers fs
                                :stop (fn []
                                        (.removeEventListener vv "resize" on-ev)
                                        (.removeEventListener vv "scroll" on-ev)
                                        (.delete vv-followers vv))}]
                     (.set vv-followers vv entry)
                     entry))]
    (.add ^js (:followers shared) follower)
    (fn []
      (when (and (.delete ^js (:followers shared) follower)
                 (zero? (.-size ^js (:followers shared))))
        ((:stop shared))))))

(defonce ^:private kb-by-view (js/WeakMap.))

(defn- follow-keyboard [^js view follower]
  (let [shared (or (.get kb-by-view view)
                   (let [fs (js/Set.)
                         kb-fn (make-keyboard-height view)
                         height-ref (volatile! 0)
                         notify! (fn [sz ev]
                                   (let [h (kb-fn sz ev)]
                                     (vreset! height-ref h)
                                     (doseq [f (js/Array.from fs)] (f sz h ev))))
                         measure! (fn [ev] (notify! (measure-viewport view (.-visualViewport view)) ev))
                         stop-vv (if-let [vv (.-visualViewport view)]
                                   (follow-visual-viewport view vv notify!)
                                   (fn []))]
                     (.addEventListener view "resize" measure!)
                     (.addEventListener (.-document view) "focusin" measure!)
                     (.addEventListener (.-document view) "focusout" measure!)
                     (vreset! height-ref (kb-fn (measure-viewport view (.-visualViewport view)) nil))
                     (let [entry {:followers fs
                                  :height height-ref
                                  :stop (fn []
                                          (stop-vv)
                                          (.removeEventListener view "resize" measure!)
                                          (.removeEventListener (.-document view) "focusin" measure!)
                                          (.removeEventListener (.-document view) "focusout" measure!)
                                          (.delete kb-by-view view))}]
                       (.set kb-by-view view entry)
                       entry)))]
    (.add ^js (:followers shared) follower)
    (follower (measure-viewport view (.-visualViewport view)) @(:height shared) nil)
    (fn []
      (when (and (.delete ^js (:followers shared) follower)
                 (zero? (.-size ^js (:followers shared))))
        ((:stop shared))))))

;; ============================================================================
;; 2. `bind-viewport!` & `bind-avoid-keyboard!`
;; ============================================================================

(def ^:private safe-sides ["top" "right" "bottom" "left"])

(defn- safe-area-probe [^js doc]
  (let [^js probe (.createElement doc "div")]
    (.setAttribute probe "aria-hidden" "true")
    (set! (.. probe -style -cssText)
      (str "position:fixed;top:0;left:0;width:0;height:0;visibility:hidden;pointer-events:none;"
           (str/join ";" (map #(str "padding-" % ":env(safe-area-inset-" % ",0px)") safe-sides))))
    (.append (.-body doc) probe)
    probe))

(defn- safe-area-of [^js view ^js probe]
  (let [^js cs (.getComputedStyle view probe)
        inset (fn [s] (js/Math.round (or (js/Number.parseFloat (.getPropertyValue cs (str "padding-" s))) 0.0)))]
    {:top (inset "top")
     :right (inset "right")
     :bottom (inset "bottom")
     :left (inset "left")}))

(defn bind-viewport!
  "Follows the visual viewport, safe-area insets, and on-screen keyboard on `el`.
   Sets `--keyboard-inset`, `--visual-viewport-width`, `--visual-viewport-height`,
   `--visual-viewport-top`, and `data-keyboard`, and invokes optional `:on-change` with
   `{:keyboard :keyboard-inset :width :height :offset-top :offset-left :scale :safe-area}`.
   Returns a zero-arg cleanup function."
  ([^js el] (bind-viewport! el nil))
  ([^js el {:keys [on-change]}]
   (let [^js doc (.-ownerDocument el)
         ^js view (.-defaultView doc)]
     (if-not view
       (fn [])
       (let [^js probe (safe-area-probe doc)
             sa-ref (volatile! (safe-area-of view probe))
             last-vp (volatile! nil)
             write-px! (fn [prop px]
                         (let [v (str px "px")]
                           (when (not= (.. el -style (getPropertyValue prop)) v)
                             (.. el -style (setProperty prop v)))))
             stop! (follow-keyboard view
                     (fn [sz kb ^js ev]
                       (when (= "resize" (when ev (.-type ev)))
                         (vreset! sa-ref (safe-area-of view probe)))
                       (let [vv (.-visualViewport view)
                             vp {:keyboard kb
                                 :keyboard-inset (keyboard-inset view sz kb)
                                 :width (js/Math.round (:width sz))
                                 :height (js/Math.round (:height sz))
                                 :offset-top (js/Math.round (:offset-top sz))
                                 :offset-left (js/Math.round (or (when vv (.-offsetLeft vv)) 0))
                                 :scale (:scale sz)
                                 :safe-area @sa-ref}]
                         (write-px! "--keyboard-inset" (:keyboard-inset vp))
                         (write-px! "--visual-viewport-width" (:width vp))
                         (write-px! "--visual-viewport-height" (:height vp))
                         (write-px! "--visual-viewport-top" (:offset-top vp))
                         (if (keyboard-open? view sz kb)
                           (.setAttribute el "data-keyboard" "")
                           (.removeAttribute el "data-keyboard"))
                         (when (not= vp @last-vp)
                           (vreset! last-vp vp)
                           (when (fn? on-change) (on-change vp))))))]
         (fn []
           (stop!)
           (.remove probe)
           (doseq [p ["--keyboard-inset" "--visual-viewport-width"
                      "--visual-viewport-height" "--visual-viewport-top"]]
             (.. el -style (removeProperty p)))
           (.removeAttribute el "data-keyboard")))))))

(defn- parse-css-length [v]
  (let [s (str/replace (str (or v "0px")) " " "")
        matches (js/Array.from (.matchAll s (js/RegExp. "([+-]?[\\d.]+(?:e[+-]?\\d+)?)(%|px)?" "gi")))]
    (reduce
      (fn [acc ^js m]
        (let [num (js/Number.parseFloat (or (aget m 1) "0"))
              unit (aget m 2)]
          (if (= unit "%")
            (update acc :percent + num)
            (update acc :px + num))))
      {:percent 0.0 :px 0.0}
      matches)))

(defn- format-css-length [{:keys [percent px]}]
  (if (zero? percent)
    (str px "px")
    (str "calc(" percent "% " (if (neg? px) "- " "+ ") (js/Math.abs px) "px)")))

(defn bind-avoid-keyboard!
  "Lifts a fixed/sticky bottom bar `el` via CSS `translate` so the on-screen keyboard does not cover it,
   and toggles `data-keyboard`. Returns a zero-arg cleanup function."
  [^js el]
  (let [^js doc (.-ownerDocument el)
        ^js view (.-defaultView doc)
        ^js vv (when view (.-visualViewport view))]
    (if-not (and view vv)
      (fn [])
      (let [own-translate (.. el -style -translate)
            read-shown (fn []
                         (let [v (.-translate (.getComputedStyle view el))
                               parts (if (or (nil? v) (= v "none") (str/blank? v))
                                       []
                                       (str/split v #" (?![^(]*\))"))]
                           {:x (or (nth parts 0 nil) "0px")
                            :y (parse-css-length (or (nth parts 1 nil) "0px"))
                            :z (nth parts 2 nil)}))
            rest-t (read-shown)
            ^js origin (.createElement doc "div")
            _ (do
                (.setAttribute origin "aria-hidden" "true")
                (.setAttribute origin "data-viewport-origin" "")
                (set! (.. origin -style -cssText)
                  "position:fixed;top:0;left:0;width:0;height:0;visibility:hidden;pointer-events:none")
                (.append (.-body doc) origin))
            covered (fn []
                      (let [^js box (.getBoundingClientRect el)
                            now-y (:y (read-shown))
                            shift (+ (- (:px now-y) (:px (:y rest-t)))
                                     (/ (* (- (:percent now-y) (:percent (:y rest-t))) (.-height box)) 100.0)
                                     (.-top (.getBoundingClientRect origin)))
                            bottom (min (- (.-bottom box) shift) (.-innerHeight view))
                            below (if (< (- (.-top box) shift) (.-innerHeight view))
                                    (- bottom (.-offsetTop vv) (.-height vv))
                                    0.0)]
                        (js/Math.round (max 0.0 below))))
            kb-ref (volatile! 0)
            lifted-ref (volatile! 0)
            frame-ref (volatile! 0)
            update! (fn []
                      (let [kb @kb-ref
                            nxt (if (pos? kb) (covered) 0)]
                        (when (not= nxt @lifted-ref)
                          (vreset! lifted-ref nxt)
                          (let [y-str (format-css-length {:percent (:percent (:y rest-t))
                                                          :px (- (:px (:y rest-t)) nxt)})]
                            (set! (.. el -style -translate)
                              (if (pos? nxt)
                                (str/join " " (remove nil? [(:x rest-t) y-str (:z rest-t)]))
                                own-translate))))))
            on-scroll (fn []
                        (when (or (pos? @kb-ref) (pos? @lifted-ref))
                          (.cancelAnimationFrame view @frame-ref)
                          (vreset! frame-ref (.requestAnimationFrame view update!))))
            stop-kb! (follow-keyboard view
                       (fn [sz h ^js ev]
                         (vreset! kb-ref h)
                         (if (keyboard-open? view sz h)
                           (.setAttribute el "data-keyboard" "")
                           (.removeAttribute el "data-keyboard"))
                         (if (= "scroll" (when ev (.-type ev)))
                           (on-scroll)
                           (update!))))]
        (.addEventListener view "scroll" on-scroll #js {:capture true :passive true})
        (fn []
          (.cancelAnimationFrame view @frame-ref)
          (stop-kb!)
          (.removeEventListener view "scroll" on-scroll #js {:capture true})
          (.remove origin)
          (set! (.. el -style -translate) own-translate)
          (.removeAttribute el "data-keyboard"))))))
