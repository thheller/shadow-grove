(ns shadow.grove.ui.behavior.listbox
  "Composable listbox, typeahead, and single/multi-selection behaviors supporting live
   `:highlighted` updates, filtering, keyboard navigation, and virtual or real focus.

   Factories & Protocols (`p/IListbox`, `p/ISelection`):
   - `(create-listbox ctx opts)` -> `Listbox` (`p/IListbox`: `-option-id`, `-active-id`,
     `-highlighted`, `-highlight!`, `-move!`, `-matches-part?`, `-visible-items`,
     `-enabled-items`, `-listbox-order`, `-reset-typeahead!`, `-listbox-keydown`):
       :slot :item, :key :highlighted (put in `:live`), :focus :virtual|:real,
       :loop? fn, :query fn, :filter fn (:contains|:starts-with|:fuzzy|:none|fn).
   - `(create-selection ctx opts)` -> `SelectionModel` (`p/ISelection`: `-selected?`,
     `-choose!`, `-toggle-select!`, `-extend-select!`, `-toggle-all!`, `-reset-anchor!`):
       :key, :multiple? fn, :order fn, :selectable? fn, :set-val! fn.
   - `(create-typeahead timeout-ms?)`, `typeahead-key?`, `option-id`, `item-label`.

   Usage:
     (store/define-primitive
       {:name :list :live #{:highlighted} :selects {:item :highlighted}
        :state (fn [_] {:highlighted nil :value nil})
        :api (fn [ctx] (listbox/create-listbox ctx {:slot :item :key :highlighted}))
        :slots {:root {:on {:keydown (fn [e {:keys [api]}] (p/-listbox-keydown api e nil))}}
                :item {:attrs (fn [st {:keys [api key]}] {:data-highlighted (when (= (p/-highlighted api st) key) \"\")})}}})"
  (:require
    [clojure.string :as str]
    [shadow.cljs.modern :as modern]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.math :as math]
    [shadow.grove.ui.protocols :as p]
    [shadow.grove.ui.store :as store]))

;; ============================================================================
;; 1. Typeahead Behavior
;; ============================================================================

(defn typeahead-key? [^js e]
  (boolean
    (and e
         (= 1 (count (or (.-key e) "")))
         (not (.-ctrlKey e))
         (not (.-metaKey e))
         (not (.-altKey e)))))

(modern/defclass Typeahead
  (field ^number timeout-ms 500)
  (field buf "")
  (field last-key "")
  (field ^boolean stepping? false)
  (field timer nil)

  (constructor [this ms]
    (set! timeout-ms (or ms 500)))

  Object
  (reset-buf! [_]
    (set! buf "")
    (set! last-key "")
    (set! stepping? false)
    (when timer
      (js/clearTimeout timer)
      (set! timer nil)))

  (active? [_]
    (pos? (count buf)))

  (search [this k labels current-idx]
    (if (or (not= 1 (count k)) (and (= " " k) (str/blank? buf)))
      -1
      (do
        (when timer
          (js/clearTimeout timer))
        (set! timer (js/setTimeout #(.reset-buf! this) timeout-ms))
        (let [ch (let [f (math/fold-text k)] (if (seq f) f k))
              step? (and (= ch last-key) (or stepping? (= 1 (count buf))))
              next-buf (str buf ch)]
          (set! stepping? step?)
          (set! last-key ch)
          (set! buf next-buf)
          (if step?
            (let [whole (math/typeahead-scan labels next-buf (max 0 current-idx))]
              (if (>= whole 0)
                whole
                (math/typeahead-scan labels ch (inc current-idx))))
            (math/typeahead-scan labels next-buf
              (if (= 1 (count next-buf)) (inc current-idx) (max 0 current-idx)))))))))

(defn create-typeahead
  "Creates a stateful `Typeahead` matcher (defaults to 500ms buffer when `timeout-ms` is nil)."
  [timeout-ms]
  (Typeahead. (or timeout-ms 500)))

;; ============================================================================
;; 2. Selection Model Behavior
;; ============================================================================

(modern/defclass SelectionModel
  (field store)
  (field sel-key)
  (field multiple-fn)
  (field order-fn)
  (field selectable-fn)
  (field write-val-fn)
  (field anchor nil)
  (field requested ::none)
  (field prev-vec nil)

  (constructor [this ctx opts]
    (let [{:keys [key multiple? order selectable? set-val!]
           :or {multiple? (constantly false)
                selectable? (constantly true)}} opts
          st (:store ctx)
          on-destroy (:on-destroy ctx)
          change (:change ctx)]
      (set! store st)
      (set! sel-key key)
      (set! multiple-fn multiple?)
      (set! order-fn order)
      (set! selectable-fn selectable?)
      (set! write-val-fn (or set-val! (fn [next-v details] (change key next-v details))))
      (set! prev-vec (.current-vec this))
      (let [unsub (store/store-subscribe st
                    (fn [{:keys [changed]}]
                      (when (contains? changed sel-key)
                        (let [cur (.current-vec this)]
                          (when (not= cur prev-vec)
                            (let [kept? (and (= (count cur) (count prev-vec))
                                             (= (set cur) (set prev-vec)))
                                  req requested]
                              (set! prev-vec cur)
                              (set! requested ::none)
                              (when-not kept?
                                (let [own? (and (not= req ::none)
                                                (let [req-v (cond
                                                              (multiple-fn) (vec (or req []))
                                                              (some? req) [req]
                                                              :else [])]
                                                  (and (= (count req-v) (count cur))
                                                       (= (set req-v) (set cur)))))]
                                  (when (or (not own?) (empty? cur))
                                    (set! anchor nil)))))))))
                    {})]
        (when on-destroy (on-destroy unsub)))))

  Object
  (current-vec [_]
    (let [v (get (store/store-get store) sel-key)]
      (cond
        (multiple-fn) (vec (or v []))
        (some? v) [v]
        :else [])))

  p/ISelection
  (-selected? [_ state item-key]
    (let [v (get state sel-key)]
      (if (multiple-fn)
        (boolean (some #(= % item-key) v))
        (= v item-key))))

  (-choose! [_ item-key details]
    (when (selectable-fn item-key)
      (let [next-v (if (multiple-fn) [item-key] item-key)]
        (set! requested next-v)
        (if (write-val-fn next-v details)
          (do
            (set! anchor {:key item-key :base [item-key]})
            true)
          (do
            (set! requested ::none)
            false)))))

  (-toggle-select! [this item-key details]
    (when (selectable-fn item-key)
      (if (multiple-fn)
        (let [next-v (math/toggle-key (.current-vec this) item-key)]
          (set! requested next-v)
          (if (write-val-fn next-v details)
            (do
              (set! anchor {:key item-key :base next-v})
              true)
            (do
              (set! requested ::none)
              false)))
        (let [cur (get (store/store-get store) sel-key)
              next-v (if (= cur item-key) nil item-key)]
          (set! requested next-v)
          (if (write-val-fn next-v details)
            (do
              (set! anchor (when (some? next-v) {:key item-key :base [item-key]}))
              true)
            (do
              (set! requested ::none)
              false))))))

  (-extend-select! [this to-key details]
    (let [{:keys [from additive?] :or {additive? true}} details]
      (if-not (multiple-fn)
        (when (selectable-fn to-key)
          (set! requested to-key)
          (if (write-val-fn to-key details)
            true
            (do (set! requested ::none) false)))
        (let [ordered (vec (order-fn))
              anc (or anchor {:key (or from to-key) :base (.current-vec this)})
              next-v (math/range-selection ordered (:key anc) (:base anc) to-key
                       {:additive? additive? :selectable? selectable-fn})]
          (set! anchor anc)
          (set! requested next-v)
          (if (write-val-fn next-v details)
            true
            (do (set! requested ::none) false))))))

  (-toggle-all! [this details]
    (when (multiple-fn)
      (let [avail (filterv selectable-fn (order-fn))
            next-v (math/toggle-all (.current-vec this) avail)]
        (set! requested next-v)
        (if (write-val-fn next-v details)
          true
          (do (set! requested ::none) false)))))

  (-reset-anchor! [_]
    (set! anchor nil)))

(defn create-selection
  "Creates a `SelectionModel` implementing `p/ISelection` on `ctx`.
   Options:
     :key         - state key holding selected vector (multi) or scalar/nil (single)
     :multiple?   - fn returning boolean
     :order       - fn returning vector of item keys in order
     :selectable? - (fn [k] bool)
     :set-val!    - (fn [next-val details] bool)"
  [ctx opts]
  (SelectionModel. ctx (or opts {})))

;; ============================================================================
;; 3. Listbox Behavior
;; ============================================================================

(defn option-id [inst-id item-key]
  (str inst-id "-opt-" (store/id-part item-key)))

(defn item-label [{:keys [props el key]}]
  (or (:label props)
      (when el (dom/element-label el))
      (if (keyword? key) (name key) (str key))))

(defonce ^:private suppress-scroll? (volatile! false))

(defn without-scroll
  "Runs `(f)` with listbox `scrollIntoView` suppressed (used for pointer hover highlights so
   hovering never fights mouse-wheel scrolling)."
  [f]
  (let [prev @suppress-scroll?]
    (vreset! suppress-scroll? true)
    (try
      (f)
      (finally
        (vreset! suppress-scroll? prev)))))

(modern/defclass Listbox
  (field ctx)
  (field inst-id)
  (field store)
  (field element-fn)
  (field slot)
  (field hi-key)
  (field focus-mode)
  (field loop-fn)
  (field query-fn)
  (field filter-fn)
  (field ^Typeahead typeahead)
  (field listed-query nil)
  (field ^number scroll-raf 0)

  (constructor [this init-ctx opts]
    (let [{:keys [slot key focus loop? query filter]
           :or {slot :item
                key :highlighted
                focus :virtual
                loop? (constantly true)
                query (constantly "")
                filter (constantly :contains)}} opts
          ta (Typeahead. 500)
          on-destroy (:on-destroy init-ctx)]
      (set! ctx init-ctx)
      (set! inst-id (:id init-ctx))
      (set! store (:store init-ctx))
      (set! element-fn (:element init-ctx))
      (set! this -slot slot)
      (set! hi-key key)
      (set! focus-mode focus)
      (set! loop-fn loop?)
      (set! query-fn query)
      (set! filter-fn filter)
      (set! typeahead ta)
      (set! listed-query ::unset)
      (set! scroll-raf 0)
      (on-destroy
        (fn []
          (.reset-buf! ta)
          (when (and (pos? scroll-raf) (exists? js/cancelAnimationFrame))
            (js/cancelAnimationFrame scroll-raf)
            (set! scroll-raf 0))))))

  Object
  (scroll-to! [this item-key]
    (when (and (some? item-key) (not @suppress-scroll?))
      (let [cur-q (query-fn)
            rerendering? (and (not= listed-query ::unset)
                              (not= cur-q listed-query))]
        (set! listed-query cur-q)
        (if (and rerendering? (exists? js/requestAnimationFrame))
          (when (zero? scroll-raf)
            (set! scroll-raf
              (js/requestAnimationFrame
                (fn []
                  (set! scroll-raf 0)
                  (when-let [hi (get (store/store-get store) hi-key)]
                    (when-let [^js el (element-fn slot hi)]
                      (when (and (.-isConnected el) (fn? (.-scrollIntoView el)))
                        (.scrollIntoView el #js {:block "nearest"}))))))))
          (when-let [^js el (element-fn slot item-key)]
            (when (fn? (.-scrollIntoView el))
              (.scrollIntoView el #js {:block "nearest"})))))))

  p/IListbox
  (-option-id [_ item-key]
    (option-id inst-id item-key))

  (-active-id [_ state]
    (when-let [h (get state hi-key)]
      (option-id inst-id h)))

  (-highlighted [_ state]
    (get state hi-key))

  (-highlight! [this item-key]
    (store/store-set! store {hi-key item-key})
    (when (some? item-key)
      (.scroll-to! this item-key)
      (let [fm (if (fn? focus-mode) (focus-mode) focus-mode)]
        (when (= fm :real)
          (when-let [el (element-fn slot item-key)]
            (dom/move-focus! el {:prevent-scroll? true}))))))

  (-move! [this step]
    (let [items (p/-enabled-items this)
          n (count items)]
      (if (zero? n)
        (p/-highlight! this nil)
        (let [cur (get (store/store-get store) hi-key)
              cur-idx (loop [i 0]
                        (cond
                          (= i n) -1
                          (= cur (:key (nth items i))) i
                          :else (recur (inc i))))
              next-idx (cond
                         (= step :first) 0
                         (= step :last) (dec n)
                         (= cur-idx -1) (if (and (number? step) (neg? step)) (dec n) 0)
                         :else (math/move-index cur-idx step n (boolean (loop-fn))))
              target (when (some? next-idx) (nth items next-idx nil))]
          (p/-highlight! this (:key target))
          (:key target)))))

  (-matches-part? [_ entry]
    (let [mode (filter-fn)]
      (if (= mode :none)
        true
        (let [q (query-fn)]
          (if (str/blank? q)
            true
            (math/match-query mode q (item-label entry) (get-in entry [:props :keywords])))))))

  (-visible-items [this]
    (filterv #(p/-matches-part? this %) (dom/elements-in-order ctx slot)))

  (-enabled-items [this]
    (filterv #(not (get-in % [:props :disabled?])) (p/-visible-items this)))

  (-listbox-order [this]
    (mapv :key (p/-visible-items this)))

  (-reset-typeahead! [_]
    (.reset-buf! typeahead))

  (-listbox-keydown [this ^js event opts]
    (let [{:keys [allow-typeahead?] :or {allow-typeahead? true}} opts]
      (when-not (or (.-defaultPrevented event) (dom/is-composing? event))
        (let [k (.-key event)]
          (cond
            (= k "ArrowDown")
            (do (.preventDefault event) (p/-move! this 1))

            (= k "ArrowUp")
            (do (.preventDefault event) (p/-move! this -1))

            (= k "PageDown")
            (do (.preventDefault event) (p/-move! this 10))

            (= k "PageUp")
            (do (.preventDefault event) (p/-move! this -10))

            (and allow-typeahead? (= k "Home"))
            (do (.preventDefault event) (p/-move! this :first))

            (and allow-typeahead? (= k "End"))
            (do (.preventDefault event) (p/-move! this :last))

            (and allow-typeahead? (typeahead-key? event) (or (not= k " ") (.active? typeahead)))
            (let [items (p/-enabled-items this)
                  labels (mapv item-label items)
                  cur (get (store/store-get store) hi-key)
                  cur-idx (or (some (fn [[i item]] (when (= cur (:key item)) i))
                                (map-indexed vector items))
                              -1)
                  hit (.search typeahead k labels cur-idx)]
              (when (>= hit 0)
                (.preventDefault event)
                (let [hit-k (:key (nth items hit))]
                  (p/-highlight! this hit-k)
                  hit-k)))

            :else nil))))))

(defn create-listbox
  "Creates a `Listbox` controller implementing `p/IListbox` on `ctx`.
   Options:
     :slot        - option slot keyword (default :item)
     :key         - state key for highlighted item key (default :highlighted — put in `:live`!)
     :focus       - :virtual (aria-activedescendant, default) or :real (DOM focus)
     :loop?       - fn returning boolean (default true)
     :query       - fn returning current filter string (default \"\")
     :filter      - fn returning filter mode (:contains | :starts-with | :fuzzy | fn)"
  [ctx opts]
  (Listbox. ctx (or opts {})))
