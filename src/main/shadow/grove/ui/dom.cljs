(ns shadow.grove.ui.dom
  "Browser DOM utilities for `shadow.grove.ui` behaviors.
   Static `@layer ui-sdk` reset is included via `:shadow.css/include [\"shadow/grove/ui/base.css\"]`.

   Public helpers:
   - Events & environment: `on`, `is-composing?`, `is-rtl?`, `supports-top-layer?`,
     `active-element`, `composed-contains?`, `el-rendered?`, `el-visible?`, `el-usable?`,
     `tabbables`, `element-label`.
   - Ordering & focus: `is-after?`, `in-document-order`, `elements-in-order`,
     `track-input!`, `source-of`, `focus-from-keyboard?`, `move-focus!`, `restore-focus!`.
   - Attribute patching: `apply-attrs!`, `release-attrs!`, `sync-author-owned-attrs!`.
   - Live announcements: `init-announcer!`, `set-announcer!`, `prepare-announcements!`, `announce!`.
   - Button & form helpers: `button-element`, `button-element-attrs`, `button-keydown!`,
     `button-keyup!`, `opens-elsewhere?`, `fieldset-disabled?`, `watch-form-disabled!`."
  {:shadow.css/include ["shadow/grove/ui/base.css"]}
  (:require
    [clojure.string :as str]
    [shadow.grove :as sg]
    [shadow.grove.runtime :as rt]
    [shadow.grove.ui.store :as store]))

;; ============================================================================
;; 1. Event & Environment Helpers
;; ============================================================================

(defn on
  "Attaches a DOM event listener and returns a zero-arg cleanup fn."
  [^js target ^string ev-type listener opts]
  (when target
    (.addEventListener target ev-type listener opts)
    (fn []
      (.removeEventListener target ev-type listener opts))))

(defn is-composing? [^js e]
  (boolean (and e (or (.-isComposing e) (= 229 (.-keyCode e))))))

(defn is-rtl? [^js el]
  (if (and el (exists? js/getComputedStyle))
    (= "rtl" (.-direction (js/getComputedStyle el)))
    false))

(defn is-android? []
  (boolean
    (and (exists? js/navigator)
         (string? (.-userAgent js/navigator))
         (re-find #"(?i)android" (.-userAgent js/navigator)))))

(defn is-ios? []
  (boolean
    (and (exists? js/navigator)
         (let [ua (or (.-userAgent js/navigator) "")
               plat (or (.-platform js/navigator) "")
               touch-pts (or (.-maxTouchPoints js/navigator) 0)]
           (or (re-find #"iPhone|iPad|iPod" ua)
               (and (= "MacIntel" plat) (> touch-pts 1)))))))

(defn css-supports?
  "Safely checks `CSS.supports(prop, value)` even in environments where `CSS` or `CSS.supports` is absent."
  [prop value]
  (boolean
    (and (exists? js/CSS)
         (fn? (.-supports js/CSS))
         (.supports js/CSS prop value))))

(defn supports-top-layer? []
  (and (exists? js/HTMLElement)
       (fn? (.-showPopover (.-prototype js/HTMLElement)))))

(defn active-element []
  (when (exists? js/document)
    (loop [^js el (.-activeElement js/document)]
      (if (and el (.-shadowRoot el) (.-activeElement (.-shadowRoot el)))
        (recur (.-activeElement (.-shadowRoot el)))
        el))))

(defn composed-contains? [^js container ^js target]
  (when (and container target)
    (loop [^js node target]
      (cond
        (nil? node) false
        (identical? node container) true
        (.-parentNode node) (recur (.-parentNode node))
        (.-host node) (recur (.-host node))
        :else false))))

(defn el-rendered?
  "Returns true when `el` is connected and visually rendered (not `display:none`,
   `visibility:hidden`, or `[hidden]`), regardless of `[inert]`."
  [^js el]
  (boolean
    (and el
         (.-isConnected el)
         (if (fn? (.-checkVisibility el))
           (.checkVisibility el #js {:visibilityProperty true})
           (and (nil? (.closest el "[hidden]"))
                (if (exists? js/getComputedStyle)
                  (let [^js cs (js/getComputedStyle el)]
                    (and (not= "none" (.-display cs))
                         (not= "hidden" (.-visibility cs))
                         (not= "collapse" (.-visibility cs))))
                  true))))))

(defn el-visible? [^js el]
  (boolean
    (and (el-rendered? el)
         (nil? (.closest el "[inert]")))))

(defn el-usable? [^js el]
  (boolean
    (and (el-visible? el)
         (not (.-disabled el))
         (not= "true" (.getAttribute el "aria-disabled")))))

(def tabbable-selector
  (str "a[href],area[href],button:not([disabled]),input:not([disabled]):not([type='hidden']),"
       "select:not([disabled]),textarea:not([disabled]),summary,[contenteditable]:not([contenteditable='false']),"
       "[tabindex]:not([tabindex='-1'])"))

(defn tabbables
  "Returns connected, visible, non-inert tabbable HTMLElements within `root`."
  [^js root]
  (if-not root
    []
    (let [^js nodes (.querySelectorAll root tabbable-selector)
          n (.-length nodes)]
      (loop [i 0
             acc (transient [])]
        (if (= i n)
          (persistent! acc)
          (let [^js el (aget nodes i)]
            (if (and (el-visible? el)
                     (not= "-1" (.getAttribute el "tabindex"))
                     (not= "true" (.getAttribute el "aria-disabled")))
              (recur (inc i) (conj! acc el))
              (recur (inc i) acc))))))))

(defn collect-accessible-text [^js node]
  (let [sb #js []]
    (letfn [(walk [^js n]
              (loop [^js c (.-firstChild n)]
                (when c
                  (case (.-nodeType c)
                    3 (.push sb (.-nodeValue c))
                    1 (when-not (or (.hasAttribute c "hidden")
                                    (= "true" (.getAttribute c "aria-hidden")))
                        (if (.-firstElementChild c)
                          (walk c)
                          (.push sb (or (.-textContent c) ""))))
                    nil)
                  (recur (.-nextSibling c)))))]
      (walk node))
    (.join sb "")))

(defn element-label
  "Extracts accessible text from `el`, skipping hidden and aria-hidden descendants."
  [^js el]
  (when el
    (let [raw (if (= "true" (.getAttribute el "aria-hidden"))
                ""
                (if (.-firstElementChild el)
                  (collect-accessible-text el)
                  (or (.-textContent el) "")))
          cleaned (-> raw (str/replace #"\s+" " ") str/trim)]
      (if (seq cleaned)
        cleaned
        (or (.getAttribute el "aria-label") "")))))

;; ============================================================================
;; 2. DOM Ordering
;; ============================================================================

(defn is-after?
  "True when DOM node `b` follows `a` in document order."
  [^js a ^js b]
  (boolean
    (and a b (not (identical? a b))
         (pos? (bit-and (.compareDocumentPosition a b)
                        js/Node.DOCUMENT_POSITION_FOLLOWING)))))

(defn in-document-order
  "Sorts a collection of entries (each having `:el`) into live DOM document order."
  [entries]
  (let [v (vec entries)]
    (if (<= (count v) 1)
      v
      (vec
        (sort
          (fn [a b]
            (let [^js ea (:el a)
                  ^js eb (:el b)]
              (cond
                (identical? ea eb) 0
                (or (nil? ea) (nil? eb)) 0
                (is-after? ea eb) -1
                :else 1)))
          v)))))

(defn elements-in-order
  "Returns connected bound parts for `slot-kw` from `ctx` in live document order."
  [ctx slot-kw]
  (let [get-parts (:parts ctx)
        connected (into [] (filter (fn [{:keys [^js el]}] (and el (.-isConnected el)))) (get-parts slot-kw))]
    (in-document-order connected)))

;; ============================================================================
;; 3. Global Input Modality Tracker
;; ============================================================================

(defonce modality-state
  (atom {:installed? false
         :last-source :programmatic
         :keyboard? false
         :programmatic-focus? false
         :window-left? false}))

(defonce ^:private modality-cleanups (volatile! nil))

(defn track-input!
  "Lazily installs window-level capture listeners to track input modality."
  []
  (when (and (exists? js/window) (not (:installed? @modality-state)))
    (let [on-key (fn [^js e]
                   (swap! modality-state assoc :window-left? false)
                   (when-not (or (.-metaKey e) (.-ctrlKey e) (.-altKey e))
                     (swap! modality-state assoc :last-source :keyboard :keyboard? true)))
          on-ptr (fn [^js e]
                   (let [pt (case (.-pointerType e)
                              "touch" :touch
                              "pen" :pen
                              :mouse)]
                     (swap! modality-state assoc :last-source pt :keyboard? false :window-left? false)))
          on-touch (fn [_]
                     (swap! modality-state assoc :last-source :touch :keyboard? false :window-left? false))
          on-blur (fn [^js e]
                    (when (identical? js/window (.-target e))
                      (swap! modality-state assoc :window-left? true)))]
      (swap! modality-state assoc :installed? true)
      (.addEventListener js/window "keydown" on-key true)
      (.addEventListener js/window "pointerdown" on-ptr true)
      (.addEventListener js/window "touchstart" on-touch #js {:capture true :passive true})
      (.addEventListener js/window "blur" on-blur)
      (vreset! modality-cleanups
        [#(.removeEventListener js/window "keydown" on-key true)
         #(.removeEventListener js/window "pointerdown" on-ptr true)
         #(.removeEventListener js/window "touchstart" on-touch #js {:capture true :passive true})
         #(.removeEventListener js/window "blur" on-blur)]))))

(defn untrack-input!
  "Removes window-level input modality listeners installed by `track-input!` (useful in tests)."
  []
  (doseq [off @modality-cleanups]
    (off))
  (vreset! modality-cleanups nil)
  (swap! modality-state assoc :installed? false))

(defn synthetic-pointer-event? [^js e]
  (boolean
    (and e
         (or (and (= "click" (.-type e)) (zero? (.-detail e)))
             (and (= "pointerdown" (.-type e))
                  (zero? (.-width e))
                  (zero? (.-height e))
                  (zero? (.-pressure e)))))))

(defonce ^:private source-override (volatile! nil))

(defn with-source
  "Runs `(f)` while forcing `source-of` to return `src` (used when synthesizing clicks from keys)."
  [src f]
  (let [prev @source-override]
    (vreset! source-override src)
    (try
      (f)
      (finally
        (vreset! source-override prev)))))

(defn keyboard-context-menu?
  "True when a `contextmenu` event was triggered from the keyboard (Shift+F10 or ContextMenu key)."
  [^js e]
  (boolean
    (and e
         (= "contextmenu" (.-type e))
         (not= 2 (.-button e))
         (not (.-ctrlKey e))
         (not= "touch" (.-pointerType e))
         (not= "pen" (.-pointerType e)))))

(defn source-of
  "Infers input modality keyword (:keyboard, :mouse, :touch, :pen, :virtual, :programmatic)
   from a DOM event or recent global modality."
  [^js event]
  (track-input!)
  (or @source-override
      (cond
        (nil? event) :programmatic
        (instance? js/KeyboardEvent event) :keyboard
        (keyboard-context-menu? event) :keyboard
        (synthetic-pointer-event? event) (if (:keyboard? @modality-state) :keyboard :virtual)
        (some? (.-pointerType event)) (case (.-pointerType event)
                                        "touch" :touch
                                        "pen" :pen
                                        "mouse" :mouse
                                        (or (:last-source @modality-state) :mouse))
        (instance? js/MouseEvent event) (if (= :touch (:last-source @modality-state)) :touch :mouse)
        :else (or (:last-source @modality-state) :programmatic))))

(defn current-source
  "Returns the current global input modality source (:keyboard, :mouse, :touch, :pen, :programmatic)."
  []
  (track-input!)
  (let [st @modality-state]
    (if (:keyboard? st)
      :keyboard
      (or (:last-source st) :programmatic))))

(defn focus-from-keyboard? []
  (track-input!)
  (let [st @modality-state]
    (boolean (and (:keyboard? st)
                  (not (:programmatic-focus? st))
                  (not (:window-left? st))))))

(defn move-focus!
  "Programmatically moves focus to `el` without scrolling unless requested."
  [^js el {:keys [prevent-scroll?] :or {prevent-scroll? true}}]
  (when (and el (fn? (.-focus el)))
    (swap! modality-state assoc :programmatic-focus? true)
    (try
      (.focus el #js {:preventScroll (boolean prevent-scroll?)})
      (finally
        (swap! modality-state assoc :programmatic-focus? false)))))

(defn modality-of
  "Normalizes an opener/source keyword (:mouse, :touch, :pen, :pointer, :hover -> :pointer; else :keyboard)."
  [opener]
  (if (contains? #{:pointer :touch :hover :mouse :pen} opener)
    :pointer
    :keyboard))

(defn track-modality!
  "Writes `data-modality` (\"keyboard\" or \"pointer\") on `el` starting from `initial`
   (:keyboard or :pointer), updating on non-modifier keydowns on `el` (or elements returned by
   optional `keys-fn`) and pointer presses or >2px pointer moves on `el`. Returns a cleanup fn."
  ([^js el initial] (track-modality! el initial nil))
  ([^js el initial keys-fn]
   (if-not el
     (fn [])
     (let [cur (volatile! nil)
           last-pt (volatile! nil)
           write! (fn [m]
                    (when (not= @cur m)
                      (vreset! cur m)
                      (.setAttribute el "data-modality" (name m))))
           _ (write! (modality-of initial))
           on-key (fn [^js ev]
                    (let [k (.-key ev)]
                      (when-not (or (.-metaKey ev)
                                    (.-ctrlKey ev)
                                    (contains? #{"Meta" "Control" "Alt" "Shift"} k))
                        (let [path (when (fn? (.-composedPath ev)) (array-seq (.composedPath ev)))
                              in-el? (if path (some #(identical? % el) path) (composed-contains? el (.-target ev)))
                              in-keys? (and (fn? keys-fn)
                                            (some (fn [^js own]
                                                    (when own
                                                      (if path
                                                        (some #(identical? % own) path)
                                                        (composed-contains? own (.-target ev)))))
                                              (keys-fn)))]
                          (when (or in-el? in-keys?)
                            (write! :keyboard))))))
           on-down (fn [^js ev]
                     (when (not= :virtual (source-of ev))
                       (write! :pointer)))
           on-move (fn [^js ev]
                     (let [x (.-clientX ev)
                           y (.-clientY ev)
                           prev @last-pt
                           moved? (and prev (> (js/Math.hypot (- x (:x prev)) (- y (:y prev))) 2.0))]
                       (vreset! last-pt {:x x :y y})
                       (when moved?
                         (write! :pointer))))
           roots (if (fn? keys-fn)
                   (into [] (distinct) (remove nil? [(when (fn? (.-getRootNode el)) (.getRootNode el))
                                                     (.-ownerDocument el)]))
                   [el])
           offs (into [(on el "pointerdown" on-down true)
                       (on el "pointermove" on-move true)]
                      (map (fn [^js r] (on r "keydown" on-key true)))
                      roots)]
       (fn []
         (doseq [off offs] (when off (off)))
         (.removeAttribute el "data-modality"))))))

(defn track-inline-modality!
  "Tracks `data-modality` on an inline (always-mounted) list `el` only while focus is inside it."
  [^js el]
  (if-not el
    (fn [])
    (do
      (track-input!)
      (let [stop-ref (volatile! nil)
            end! (fn []
                   (when-let [s @stop-ref]
                     (vreset! stop-ref nil)
                     (s)))
            start! (fn []
                     (end!)
                     (vreset! stop-ref (track-modality! el (modality-of (current-source)))))
            on-in (fn [^js ev]
                    (when-not (composed-contains? el (.-relatedTarget ev))
                      (start!)))
            on-out (fn [^js ev]
                     (when-not (composed-contains? el (.-relatedTarget ev))
                       (end!)))
            u1 (on el "focusin" on-in nil)
            u2 (on el "focusout" on-out nil)]
        (when (composed-contains? el (active-element))
          (start!))
        (fn []
          (when u1 (u1))
          (when u2 (u2))
          (end!))))))

(defn restore-focus! [^js el]
  (move-focus! el {:prevent-scroll? true}))

;; ============================================================================
;; 4. Multi-Channel DOM Attribute & Inline-Style Patcher
;; ============================================================================

(defonce channel-store (js/WeakMap.))

(def empty-el-state
  {:order []
   :channels {}
   :baseline {}
   :style-baseline {}
   :author-owned #{}
   :applied {}
   :applied-style {}})

(defn normalize-el-state [st]
  (if (and (map? st) (contains? st :channels))
    st
    empty-el-state))

(defn get-el-channels [^js el]
  (or (.get channel-store el)
      (let [m (volatile! empty-el-state)]
        (.set channel-store el m)
        m)))

(defn text-field? [^js el]
  (let [tag (.-localName el)]
    (or (= "textarea" tag)
        (and (= "input" tag) (not= "file" (.-type el))))))

(defn attr-value->string [v]
  (cond
    (nil? v) nil
    (false? v) nil
    (true? v) ""
    :else (str v)))

(defn split-id-tokens [s]
  (when (and (string? s) (not (str/blank? s)))
    (remove str/blank? (str/split (str/trim s) #"\s+"))))

(defn merge-idref-values [baseline-val ordered-vals]
  (let [tokens (loop [sources (if (some? baseline-val)
                                (cons baseline-val ordered-vals)
                                ordered-vals)
                      seen #{}
                      acc (transient [])]
                 (if (seq sources)
                   (let [s (first sources)
                         [seen' acc']
                         (reduce
                           (fn [[sn ac] tok]
                             (if (contains? sn tok)
                               [sn ac]
                               [(conj sn tok) (conj! ac tok)]))
                           [seen acc]
                           (split-id-tokens s))]
                     (recur (next sources) seen' acc'))
                   (persistent! acc)))]
    (when (seq tokens)
      (str/join " " tokens))))

(defn normalize-attrs-map [attrs-map]
  (if (seq attrs-map)
    (reduce-kv
      (fn [acc k v]
        (if (= k :style)
          acc
          (let [sval (attr-value->string v)]
            (if (some? sval)
              (assoc acc k sval)
              acc))))
      {}
      attrs-map)
    {}))

(defn normalize-style-map [style-map]
  (if (seq style-map)
    (reduce-kv
      (fn [acc k v]
        (if (some? v)
          (assoc acc (name k) (str v))
          acc))
      {}
      style-map)
    {}))

(defn first-channel-val [k order channels]
  (let [n (count order)]
    (loop [i 0]
      (when (< i n)
        (let [ch (nth order i)
              attrs (:attrs (get channels ch))]
          (if (contains? attrs k)
            (get attrs k)
            (recur (inc i))))))))

(defn last-channel-val [k order channels]
  (loop [i (dec (count order))]
    (when (>= i 0)
      (let [ch (nth order i)
            attrs (:attrs (get channels ch))]
        (if (contains? attrs k)
          (get attrs k)
          (recur (dec i)))))))

(defn last-channel-style-val [prop order channels]
  (loop [i (dec (count order))]
    (when (>= i 0)
      (let [ch (nth order i)
            st-map (:style (get channels ch))]
        (if (contains? st-map prop)
          (get st-map prop)
          (recur (dec i)))))))

(defn compute-effective-attr [k order channels baseline]
  (cond
    ;; IDREF attributes: merge distinct tokens across author baseline + ordered channels
    (contains? store/idref-attrs k)
    (let [ch-vals (keep (fn [ch]
                          (let [attrs (:attrs (get channels ch))]
                            (when (contains? attrs k)
                              (get attrs k))))
                        order)
          has-any-ch? (boolean (seq ch-vals))
          base-val (get baseline k)]
      {:has-channel? has-any-ch?
       :value (merge-idref-values base-val ch-vals)})

    ;; Mutually exclusive :data-open / :data-closed: any open channel wins and suppresses :data-closed
    (or (= k :data-open) (= k :data-closed))
    (let [open-v (first-channel-val :data-open order channels)
          closed-v (first-channel-val :data-closed order channels)
          any-ch? (or (some? open-v) (some? closed-v))]
      (if any-ch?
        (if (= k :data-open)
          {:has-channel? true :value open-v}
          {:has-channel? true :value (when (nil? open-v) closed-v)})
        {:has-channel? false :value (get baseline k)}))

    ;; Deterministic first-channel-wins identity attributes
    (or (= k :data-slot) (= k :id))
    (let [v (first-channel-val k order channels)]
      (if (some? v)
        {:has-channel? true :value v}
        {:has-channel? false :value (get baseline k)}))

    ;; General non-IDREF attributes: last registered channel wins
    :else
    (let [v (last-channel-val k order channels)]
      (if (some? v)
        {:has-channel? true :value v}
        {:has-channel? false :value (get baseline k)}))))

(defn strip-attr-from-channels [channels attr-kw]
  (reduce-kv
    (fn [acc ch entry]
      (let [attrs (:attrs entry)]
        (if (contains? attrs attr-kw)
          (let [attrs' (dissoc attrs attr-kw)]
            (assoc acc ch (if (seq attrs')
                            (assoc entry :attrs attrs')
                            (dissoc entry :attrs))))
          (assoc acc ch entry))))
    {}
    channels))

(defn sync-author-owned-attrs!
  "Reconciles `store/author-owned-attrs` on `el` against live DOM values.
   - If the DOM attribute differs from what channels last applied, drops it from all channels
     and records it in `:author-owned` so future primitive updates never clobber it.
   - If a previously author-owned attribute was removed from the DOM, clears its ownership.
   Returns true when any previously author-owned attribute was cleared (so callers can re-apply defaults)."
  [^js el]
  (boolean
    (when-let [ch-atom (and el (.get channel-store el))]
      (let [st (normalize-el-state @ch-atom)
            applied (:applied st)
            author-owned (:author-owned st)
            newly-owned (reduce-kv
                          (fn [acc k prev-val]
                            (if (contains? store/author-owned-attrs k)
                              (let [cur (.getAttribute el (name k))]
                                (if (and (some? cur) (not= cur prev-val))
                                  (assoc acc k cur)
                                  acc))
                              acc))
                          {}
                          applied)
            cleared (reduce
                      (fn [acc k]
                        (if (and (contains? store/author-owned-attrs k)
                                 (nil? (.getAttribute el (name k))))
                          (conj acc k)
                          acc))
                      #{}
                      author-owned)]
        (when (or (seq newly-owned) (seq cleared))
          (vswap! ch-atom
            (fn [st0]
              (let [s1 (normalize-el-state st0)
                    s2 (reduce-kv
                         (fn [s k cur]
                           (-> s
                               (update :author-owned conj k)
                               (update :applied dissoc k)
                               (update :channels strip-attr-from-channels k)
                               (assoc-in [:baseline k] cur)))
                         s1
                         newly-owned)]
                (reduce
                  (fn [s k]
                    (-> s
                        (update :author-owned disj k)
                        (update :baseline dissoc k)))
                  s2
                  cleared)))))
        (seq cleared)))))

(defn set-dom-attr! [^js el k aname current next-val]
  (when (not= current next-val)
    (when (and (= k :value) (text-field? el) (not= (.-value el) next-val))
      (set! (.-value el) next-val))
    (.setAttribute el aname next-val)))

(defn button-type-value? [v]
  (or (= v "button") (= v "submit") (= v "reset")))

(defn takes-button-type?
  "True when `el` accepts a button `type` attribute (`<button>`, `<input>`, or custom element)."
  [^js el]
  (let [tag (when el (.-localName el))]
    (boolean
      (and (string? tag)
           (or (= "button" tag)
               (= "input" tag)
               (str/includes? tag "-"))))))

(defn authored-attr?
  "True when `el` currently has attribute `attr-kw` set by the author rather than a primitive channel."
  [^js el attr-kw]
  (boolean
    (when el
      (let [cur (.getAttribute el (name attr-kw))]
        (when (some? cur)
          (if-let [ch-atom (.get channel-store el)]
            (let [st (normalize-el-state @ch-atom)]
              (or (contains? (:author-owned st) attr-kw)
                  (not= cur (get (:applied st) attr-kw))))
            true))))))

(defn apply-channel! [^js el attrs-map channel release?]
  (when el
    (let [existing-atom (.get channel-store el)
          raw-next-attrs0 (if release? {} (normalize-attrs-map attrs-map))
          ;; Drop button :type ("button"/"submit"/"reset") from elements that don't take one (e.g. <div>, <a>)
          raw-next-attrs (if (and (contains? raw-next-attrs0 :type)
                                  (button-type-value? (:type raw-next-attrs0))
                                  (not (takes-button-type? el)))
                           (dissoc raw-next-attrs0 :type)
                           raw-next-attrs0)
          raw-next-style (if release? {} (normalize-style-map (:style attrs-map)))]
      (when (or existing-atom (seq raw-next-attrs) (seq raw-next-style))
        (let [ch-atom (or existing-atom (get-el-channels el))
              st (normalize-el-state @ch-atom)
              prev-entry (get-in st [:channels channel])
              prev-attrs (or (:attrs prev-entry) {})
              prev-style (or (:style prev-entry) {})]
          (when (or release? prev-entry (seq raw-next-attrs) (seq raw-next-style))
            (let [base-touched (into (set (keys prev-attrs)) (keys raw-next-attrs))
                  touched-attrs (if (or (contains? base-touched :data-open)
                                        (contains? base-touched :data-closed))
                                  (conj base-touched :data-open :data-closed)
                                  base-touched)
                  touched-style (into (set (keys prev-style)) (keys raw-next-style))

                  ;; 1. Detect author-owned attrs and capture baselines before DOM writes
                  {:keys [channels baseline author-owned applied next-attrs]}
                  (reduce
                    (fn [{:keys [channels baseline author-owned applied next-attrs] :as acc} k]
                      (let [aname (name k)
                            current (.getAttribute el aname)
                            applied-has? (contains? applied k)
                            prev-applied (get applied k)]
                        (if (contains? store/author-owned-attrs k)
                          (cond
                            (contains? author-owned k)
                            (if (some? current)
                              (assoc acc :next-attrs (dissoc next-attrs k))
                              (assoc acc
                                :author-owned (disj author-owned k)
                                :baseline (dissoc baseline k)))

                            (and (not applied-has?) (some? current))
                            (assoc acc
                              :author-owned (conj author-owned k)
                              :baseline (assoc baseline k current)
                              :next-attrs (dissoc next-attrs k))

                            (and applied-has? (some? current) (not= current prev-applied))
                            (assoc acc
                              :author-owned (conj author-owned k)
                              :baseline (assoc baseline k current)
                              :applied (dissoc applied k)
                              :channels (strip-attr-from-channels channels k)
                              :next-attrs (dissoc next-attrs k))

                            :else
                            acc)
                          (cond
                            (and (not applied-has?) (some? current) (not (contains? baseline k)))
                            (assoc acc :baseline (assoc baseline k current))

                            (and applied-has?
                                 (contains? store/idref-attrs k)
                                 (not= current prev-applied))
                            (assoc acc
                              :baseline (if (and (string? current) (not (str/blank? current)))
                                          (assoc baseline k current)
                                          (dissoc baseline k)))

                            :else
                            acc))))
                    {:channels (:channels st)
                     :baseline (:baseline st)
                     :author-owned (:author-owned st)
                     :applied (:applied st)
                     :next-attrs raw-next-attrs}
                    touched-attrs)

                  ;; An authored non-blank aria-label takes precedence over a primitive-generated aria-labelledby
                  author-label (when (contains? next-attrs :aria-labelledby)
                                 (let [cur-al (.getAttribute el "aria-label")]
                                   (when (and (some? cur-al)
                                              (not (str/blank? cur-al))
                                              (or (contains? author-owned :aria-label)
                                                  (not= cur-al (get applied :aria-label))))
                                     cur-al)))
                  next-attrs (if author-label
                               (dissoc next-attrs :aria-labelledby)
                               next-attrs)

                  style-baseline
                  (reduce
                    (fn [sb prop]
                      (if (or (contains? (:applied-style st) prop)
                              (contains? sb prop))
                        sb
                        (let [cur-v (.. el -style (getPropertyValue prop))]
                          (if (not (str/blank? cur-v))
                            (assoc sb prop cur-v)
                            sb))))
                    (:style-baseline st)
                    touched-style)

                  ;; 2. Update channel map and registration order
                  next-entry (cond-> {}
                               (seq next-attrs) (assoc :attrs next-attrs)
                               (seq raw-next-style) (assoc :style raw-next-style))
                  channels' (if release?
                              (dissoc channels channel)
                              (if (or (seq next-entry) (contains? channels channel))
                                (assoc channels channel next-entry)
                                channels))
                  order0 (:order st)
                  order' (if release?
                           (filterv #(not= % channel) order0)
                           (if (and (contains? channels' channel)
                                    (not (some #(= % channel) order0)))
                             (conj order0 channel)
                             order0))

                  ;; 3. Reconcile all touched DOM attributes across ordered channels + baseline
                  [applied' baseline']
                  (reduce
                    (fn [[ap bl] k]
                      (if (contains? author-owned k)
                        [ap bl]
                        (let [{:keys [has-channel? value]} (compute-effective-attr k order' channels' bl)
                              aname (name k)
                              current (.getAttribute el aname)
                              had-applied? (contains? ap k)
                              prev-applied (get ap k)]
                          (if (some? value)
                            (if has-channel?
                              (do
                                (set-dom-attr! el k aname current value)
                                [(assoc ap k value) bl])
                              (do
                                (when (or (not had-applied?) (= current prev-applied))
                                  (set-dom-attr! el k aname current value))
                                [(dissoc ap k) (dissoc bl k)]))
                            (do
                              (when (and (some? current)
                                         (or (not had-applied?) (= current prev-applied)))
                                (.removeAttribute el aname))
                              [(dissoc ap k) (if has-channel? bl (dissoc bl k))])))))
                    [applied baseline]
                    touched-attrs)

                  ;; 4. Reconcile touched inline style properties across ordered channels + baseline
                  [applied-style' style-baseline']
                  (reduce
                    (fn [[ap-st sb] prop]
                      (let [ch-val (last-channel-style-val prop order' channels')
                            current-val (.. el -style (getPropertyValue prop))
                            had-applied? (contains? ap-st prop)
                            prev-applied (get ap-st prop)]
                        (if (some? ch-val)
                          (do
                            (when (not= current-val ch-val)
                              (.. el -style (setProperty prop ch-val)))
                            [(assoc ap-st prop (.. el -style (getPropertyValue prop))) sb])
                          (do
                            (when (or (not had-applied?) (= current-val prev-applied))
                              (if (contains? sb prop)
                                (.. el -style (setProperty prop (get sb prop)))
                                (.. el -style (removeProperty prop))))
                            [(dissoc ap-st prop) (dissoc sb prop)]))))
                    [(:applied-style st) style-baseline]
                    touched-style)

                  next-state {:order order'
                              :channels channels'
                              :baseline baseline'
                              :style-baseline style-baseline'
                              :author-owned author-owned
                              :applied applied'
                              :applied-style applied-style'}]
              (if (and (empty? order')
                       (empty? channels')
                       (empty? applied')
                       (empty? applied-style'))
                (.delete channel-store el)
                (vreset! ch-atom next-state)))))))))

(defn apply-attrs!
  "Patches `attrs-map` onto `el` under `channel`, reconciling across all channels on `el`:
   - Preserves Shadow-CSS `:class`, unrelated author attributes, and pre-existing author baselines.
   - Merges space-separated ID tokens across author baseline + ordered channels for `store/idref-attrs`.
   - Keeps `:data-slot` and `:id` stable (first channel wins) and `:data-open`/`:data-closed` mutually exclusive.
   - Handles `:style` maps via individual `style.setProperty` / `removeProperty` with multi-channel restoration.
   - Preserves author-supplied `store/author-owned-attrs` regardless of attribute order."
  [^js el attrs-map channel]
  (apply-channel! el attrs-map channel false))

(defn release-attrs!
  "Removes `channel` from `el`, restoring attributes and inline styles from remaining channels or author baselines."
  [^js el channel]
  (apply-channel! el {} channel true))

;; ============================================================================
;; 5. ARIA Live Announcements
;; ============================================================================

(defonce announcer-regions (js/WeakMap.))
(defonce ^:private default-announcer (atom {:fn nil :timers {}}))

(defn- announcer-state-of [target]
  (if-let [rt-ref (rt/find-rt-ref target)]
    (or (::announcer @rt-ref)
        (let [st (atom {:fn nil :timers {}})]
          (swap! rt-ref (fn [rt] (if (::announcer rt) rt (assoc rt ::announcer st))))
          (::announcer @rt-ref)))
    default-announcer))

(defn ensure-live-region! [^js doc priority]
  (let [prio-str (if (= priority :assertive) "assertive" "polite")
        found (or (.get announcer-regions doc)
                  (let [m #js {}]
                    (.set announcer-regions doc m)
                    m))
        ^js existing (aget found prio-str)]
    (if (and existing (.-isConnected existing))
      existing
      (let [^js region (.createElement doc "div")]
        (.setAttribute region "role" (if (= prio-str "assertive") "alert" "status"))
        (.setAttribute region "aria-live" prio-str)
        (.setAttribute region "aria-atomic" "true")
        (.setAttribute region "data-ui-sdk-announcer" (if (= prio-str "assertive") "assertive" ""))
        (set! (.. region -style -cssText)
          "position:fixed;inset:0;width:1px;height:1px;margin:-1px;padding:0;border:0;overflow:hidden;clip-path:inset(50%);white-space:nowrap")
        (.append (.-body doc) region)
        (aset found prio-str region)
        region))))

(defn- resolve-announcer-fn [state-atom]
  (or (:fn @state-atom)
      (when-not (identical? state-atom default-announcer)
        (:fn @default-announcer))))

(defonce ^:private announcer-region-timers (js/WeakMap.))

(defn- announce-impl! [target text {:keys [priority doc] :or {priority :polite}}]
  (when (and (string? text) (seq text))
    (let [state-atom (announcer-state-of target)]
      (if-let [f (resolve-announcer-fn state-atom)]
        (f text priority)
        (let [^js d (or doc (when (exists? js/document) js/document))]
          (when (and d (.-body d))
            (let [^js region (ensure-live-region! d priority)
                  timers (or (.get announcer-region-timers region)
                             (let [t #js {:pending nil :clearing nil}]
                               (.set announcer-region-timers region t)
                               t))]
              (set! (.-textContent region) "")
              (when (.-pending timers) (js/clearTimeout (.-pending timers)))
              (when (.-clearing timers) (js/clearTimeout (.-clearing timers)))
              (set! (.-clearing timers) nil)
              (set! (.-pending timers)
                (js/setTimeout
                  (fn []
                    (set! (.-pending timers) nil)
                    (set! (.-textContent region) text)
                    (set! (.-clearing timers)
                      (js/setTimeout
                        (fn []
                          (set! (.-clearing timers) nil)
                          (set! (.-textContent region) ""))
                        7000)))
                  100)))))))))

(defn- announce-fx-handler [{::sg/keys [runtime-ref]} [text opts]]
  (announce-impl! runtime-ref text opts))

(defn init-announcer!
  "Initializes per-runtime ARIA live announcement state on `rt-ref` and registers `::announce` fx
   so `deftx` handlers can thread `(dom/announce! \"Saved\")`.
   Options:
     :announcer - optional `(fn [text priority])` override (useful in tests).
   Safe to call repeatedly across hot-reloads; returns `rt-ref`."
  ([rt-ref] (init-announcer! rt-ref {}))
  ([rt-ref opts]
   (let [rt-ref (sg/get-runtime rt-ref)
         st (announcer-state-of rt-ref)]
     (when (contains? opts :announcer)
       (swap! st assoc :fn (:announcer opts)))
     (sg/reg-fx rt-ref ::announce announce-fx-handler)
     rt-ref)))

(defn set-announcer!
  "Overrides the live-region announcer with `(fn [text priority])` (useful in tests).
   With 2 args `(set-announcer! target f)`, scopes the override to `target`'s `rt-ref`
   (also registering `::announce` fx). With 1 arg, sets the fallback announcer for
   callers without a per-runtime override. Pass `nil` to restore the default DOM live region."
  ([f]
   (swap! default-announcer assoc :fn f)
   nil)
  ([target f]
   (let [rt-ref (or (rt/find-rt-ref target) (sg/get-runtime target))
         st (announcer-state-of rt-ref)]
     (swap! st assoc :fn f)
     (sg/reg-fx rt-ref ::announce announce-fx-handler)
     rt-ref)))

(defn prepare-announcements!
  "Eagerly creates polite and assertive screen-reader live regions in `doc`."
  ([^js doc] (prepare-announcements! doc nil))
  ([^js doc target]
   (when (and (nil? (resolve-announcer-fn (announcer-state-of target))) doc (.-body doc))
     (ensure-live-region! doc :polite)
     (ensure-live-region! doc :assertive))))

(defn announce!
  "Announces `text` to assistive technology via a polite or assertive live region.
   Forms:
     (announce! text)
     (announce! text opts)               ; opts: {:priority :polite|:assertive :doc ...}
     (announce! target text)             ; target: tx-env (queues ::announce fx & returns tx-env),
                                         ;         component env, fx-env, rt-ref, or runtime keyword
     (announce! target text opts)"
  ([text]
   (announce-impl! nil text nil))
  ([a b]
   (if (or (string? a) (map? b))
     (announce-impl! nil a b)
     (announce! a b nil)))
  ([target text opts]
   (if (rt/tx-env? target)
     (if (and (string? text) (seq text))
       (sg/queue-fx target ::announce [text opts])
       target)
     (announce-impl! target text opts))))

;; ============================================================================
;; 6. Button Element & Fieldset-Disabled Helpers
;; ============================================================================

(defn button-element
  "Classifies a bound button element as `:button`, `:link`, or `:other`."
  [^js el]
  (cond
    (nil? el) :unknown
    (= "BUTTON" (.-tagName el)) :button
    (and (fn? (.-matches el)) (.matches el "a[href], [role=link]")) :link
    :else :other))

(defn button-element-attrs
  "Returns native/ARIA attributes for a button primitive or toolbar button given `el-kind`
   (:button, :link, :other, :unknown) and `{:type :disabled? :focusable? :tabindex}`."
  [el-kind {:keys [type disabled? focusable? tabindex] :or {type "button"}}]
  (let [native? (= el-kind :button)
        unknown? (= el-kind :unknown)
        may-be-native? (or native? unknown?)
        unfocusable? (and (boolean disabled?) (not (boolean focusable?)))
        leaves-tab-order? (and unfocusable? (not may-be-native?))
        default-tabindex (cond
                           leaves-tab-order? "-1"
                           (= el-kind :other) "0"
                           :else nil)]
    {:type (when may-be-native? type)
     :disabled (when (and may-be-native? unfocusable?) true)
     :aria-disabled (when (and disabled? (or unknown? (not (and native? unfocusable?)))) "true")
     :tabindex (if (some? tabindex) tabindex default-tabindex)}))

(defn synthesize-key-click! [^js el]
  (when el
    (with-source :keyboard
      (fn []
        (if (fn? (.-click el))
          (.click el)
          (.dispatchEvent el (js/MouseEvent. "click" #js {:bubbles true :cancelable true})))))))

(defn button-keydown!
  "Synthesizes click on Enter and prevents Space scroll for non-native `:other` button elements."
  [^js event ^js el]
  (when (and el (identical? (.-target event) el) (= :other (button-element el)))
    (case (.-key event)
      "Enter"
      (do
        (.preventDefault event)
        (when-not (.-repeat event)
          (synthesize-key-click! el)))

      " "
      (.preventDefault event)

      nil)))

(defn button-keyup!
  "Synthesizes click on Space release for non-native `:other` button elements."
  [^js event ^js el]
  (when (and el
             (identical? (.-target event) el)
             (= " " (.-key event))
             (= :other (button-element el)))
    (synthesize-key-click! el)))

(defn opens-elsewhere?
  "True when a click on an `a[href]` intends to open in a new tab/window or download."
  [^js event ^js el]
  (boolean
    (and event el
         (instance? js/MouseEvent event)
         (fn? (.-matches el))
         (.matches el "a[href]")
         (let [target (.getAttribute el "target")]
           (or (.-metaKey event)
               (.-ctrlKey event)
               (.-shiftKey event)
               (.-altKey event)
               (not= 0 (.-button event))
               (.hasAttribute el "download")
               (and (seq target) (not= target "_self")))))))

(defn fieldset-disabled?
  "True when `el` sits inside a disabled `<fieldset>` (and not inside its direct `<legend>`)."
  [^js el]
  (boolean
    (when (and el (exists? js/HTMLFieldSetElement))
      (loop [^js node (.-parentElement el)]
        (when node
          (if (and (instance? js/HTMLFieldSetElement node)
                   (.-disabled node)
                   (let [^js legend (.querySelector node ":scope > legend")]
                     (not (and legend (.contains legend el)))))
            true
            (recur (.-parentElement node))))))))

(defn watch-form-disabled!
  "Watches ancestor `<fieldset disabled>` elements around `el` and writes `:form-disabled?` to `store`.
   Returns a cleanup function."
  [^js el store]
  (if (or (nil? el) (not (exists? js/HTMLFieldSetElement)))
    (fn [])
    (let [active? (volatile! true)
          prev (volatile! ::unset)
          obs-ref (volatile! nil)
          check! (fn check! []
                   (when @active?
                     (let [[last-fs disabled?]
                           (loop [^js node (.-parentElement el)
                                  last-fs nil
                                  dis? false]
                             (if-not node
                               [last-fs dis?]
                               (if (instance? js/HTMLFieldSetElement node)
                                 (let [next-dis? (or dis?
                                                     (and (boolean (.-disabled node))
                                                          (let [^js legend (.querySelector node ":scope > legend")]
                                                            (not (and legend (.contains legend el))))))]
                                   (recur (.-parentElement node) node next-dis?))
                                 (recur (.-parentElement node) last-fs dis?))))]
                       (if (and last-fs (exists? js/MutationObserver))
                         (let [^js obs (or @obs-ref
                                           (let [o (js/MutationObserver. (fn [_] (check!)))]
                                             (vreset! obs-ref o)
                                             o))]
                           (.disconnect obs)
                           (loop [^js node (.-parentElement el)]
                             (when node
                               (.observe obs node #js {:childList true :attributeFilter #js ["disabled"]})
                               (when-not (identical? node last-fs)
                                 (recur (.-parentElement node))))))
                         (when-let [^js obs @obs-ref]
                           (.disconnect obs)))
                       (when (not= disabled? @prev)
                         (vreset! prev disabled?)
                         (store/store-set! store {:form-disabled? disabled?})))))]
      (if (.-isConnected el)
        (check!)
        (js/queueMicrotask check!))
      (fn []
        (vreset! active? false)
        (when-let [^js obs @obs-ref]
          (.disconnect obs)
          (vreset! obs-ref nil))))))
