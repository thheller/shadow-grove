(ns shadow.grove.ui.behavior.text
  "Locale-aware text matching and fuzzy scoring, caret rectangle measurement, terminal-style
   input history recall, and mobile/autofill input attribute hints.

   Public API:
     Locale: (to-locale tag) (user-locale) (page-locale & [el]) (locale-of state)
     Matching & fuzzy:
       (set-match-locale! locale) (create-folder locale) (fold-text text)
       (starts-word? text idx) (leading-spaces text)
       (match-ranges text query & [mode]) ; mode: :contains (default) | :starts-with | :fuzzy
       (match-segments text ranges) (fuzzy-score text query) (fuzzy-filter item query)
     Caret & history:
       (create-caret-rects field) -> (fn [offset] {:x :y :width :height})
       (at-text-edge? direction event)
       (create-input-history {:keys [entries read write get-entry-key at-edge?]}) -> InputHistory
       (history-keydown! h event) (history-reset! h)
     Hints: (input-hints kind & [{:keys [enter]}])

   Usage (standalone or in `store/define-primitive` `:slots`):
     :slots {:input {:attrs (fn [_ _] (text/input-hints :search))
                     :on {:keydown (fn [ev {:keys [api]}] (text/history-keydown! api ev))}}}"
  (:require
    [clojure.string :as str]
    [shadow.cljs.modern :as modern]
    [shadow.grove :as sg]
    [shadow.grove.runtime :as rt]
    [shadow.grove.ui.dom :as dom]))

;; ============================================================================
;; 1. Locale Helpers
;; ============================================================================

(defn to-locale
  "Canonicalizes a locale tag (e.g. \"en_US.UTF-8\" -> \"en-US\"), returning nil when invalid."
  [tag]
  (when (and (string? tag) (seq tag))
    (try
      (let [cleaned (-> tag (str/split #"[.@]") first (str/replace "_" "-"))]
        (aget (js/Intl.getCanonicalLocales cleaned) 0))
      (catch :default _
        nil))))

(defn user-locale
  "Reads the browser's preferred canonical locale (or nil outside a browser)."
  []
  (when (exists? js/navigator)
    (let [langs (.-languages js/navigator)
          first-lang (when (and langs (pos? (.-length langs))) (aget langs 0))]
      (to-locale (or first-lang (.-language js/navigator))))))

(defn page-locale
  "Reads the nearest `[lang]` attribute from `el` (or `documentElement`), falling back to `user-locale`."
  ([] (page-locale nil))
  ([^js el]
   (when (exists? js/document)
     (let [^js start (or el (.-documentElement js/document))
           ^js found (when (and start (fn? (.-closest start)))
                       (.closest start "[lang]"))
           lang (when found (.getAttribute found "lang"))]
       (or (to-locale lang) (user-locale))))))

(defn locale-of
  "Selects explicit `:locale`, `:page-locale`, or `\"en-US\"` from a state map."
  [state]
  (or (:locale state) (:page-locale state) "en-US"))

;; ============================================================================
;; 2. Search Matching, Fuzzy Ranking & Highlighting
;; ============================================================================

(def ^:private ascii-re #"^[\u0000-\u007f]*$")
(def ^:private special-case-re (js/RegExp. "^(tr|az|lt)\\b" "i"))
(def ^:private diacritics-re (js/RegExp. "\\p{Diacritic}" "gu"))
(def ^:private latin-re (js/RegExp. "\\p{Script=Latin}" "u"))
(def ^:private latin-letters "abcdefghijklmnopqrstuvwxyz")

(def ^:private separator-table
  (let [tbl (js/Uint8Array. 128)]
    (doseq [ch " -_/.:,()[]@#"]
      (aset tbl (.charCodeAt ch 0) 1))
    tbl))

(defn starts-word?
  "True when character at `idx` in `text` begins a word."
  [^string text idx]
  (or (zero? idx)
      (= 1 (aget separator-table (.charCodeAt text (dec idx))))))

(defn leading-spaces [^string text]
  (let [n (.-length text)]
    (loop [i 0]
      (if (and (< i n) (<= (.charCodeAt text i) 32))
        (recur (inc i))
        i))))

(defn create-folder [locale]
  (let [collator (js/Intl.Collator. locale #js {:sensitivity "base" :usage "search"})
        lower (if (.test special-case-re (or locale ""))
                (fn [^string s] (.toLocaleLowerCase s locale))
                (fn [^string s] (.toLowerCase s)))
        chars (js/Map.)
        texts (js/Map.)
        fold-char (fn [^string ch]
                    (let [hit (.get chars ch)]
                      (if (some? hit)
                        hit
                        (let [lowered (lower ch)
                              res (if (< (.charCodeAt ch 0) 128)
                                    lowered
                                    (let [stripped (lower (.replace (.normalize ch "NFD") diacritics-re ""))]
                                      (or (when (and (= (.-length stripped) (.-length ch))
                                                     (not= stripped lowered)
                                                     (zero? (.compare collator ch stripped)))
                                            stripped)
                                          (when (.test latin-re ch)
                                            (some (fn [ltr]
                                                    (when (zero? (.compare collator ch ltr))
                                                      ltr))
                                                  latin-letters))
                                          (if (= (.-length lowered) (.-length ch))
                                            lowered
                                            ch))))]
                          (.set chars ch res)
                          res))))]
    {:locale locale
     :fold (fn [^string text]
             (let [s (str (or text ""))
                   hit (.get texts s)]
               (if (some? hit)
                 hit
                 (let [res (if (.test ascii-re s)
                             (lower s)
                             (let [parts #js []]
                               (doseq [ch (js/Array.from s)]
                                 (.push parts (fold-char ch)))
                               (.join parts "")))]
                   (when (> (.-size texts) 50000)
                     (.clear texts))
                   (.set texts s res)
                   res))))}))

(defonce ^:private folder-state
  (atom {:folder nil :version 0 :watching? false}))

(defn set-match-locale!
  "Sets the locale used by `fold-text`, `match-ranges`, and `fuzzy-score` (pass nil for user locale).
   With 2 args `(set-match-locale! target locale)`, scopes the locale override to `target`'s `rt-ref`."
  ([locale]
   (swap! folder-state
     (fn [st]
       (-> st
           (update :version inc)
           (assoc :folder (create-folder (or locale (user-locale))))))))
  ([target locale]
   (let [rt-ref (or (rt/find-rt-ref target) (sg/get-runtime target))]
     (if (some? locale)
       (swap! rt-ref assoc ::match-folder (create-folder locale))
       (swap! rt-ref dissoc ::match-folder))
     rt-ref)))

(defn- active-folder
  ([]
   (or (:folder @folder-state)
       (do
         (when (and (not (:watching? @folder-state))
                    (exists? js/window)
                    (fn? (.-addEventListener js/window)))
           (swap! folder-state assoc :watching? true)
           (.addEventListener js/window "languagechange"
             (fn []
               (swap! folder-state #(-> % (update :version inc) (assoc :folder nil))))))
         (let [f (create-folder (user-locale))]
           (swap! folder-state #(-> % (update :version inc) (assoc :folder f)))
           f))))
  ([target-or-locale]
   (cond
     (nil? target-or-locale) (active-folder)
     (string? target-or-locale) (create-folder target-or-locale)
     (and (map? target-or-locale) (fn? (:fold target-or-locale))) target-or-locale
     :else (or (when-let [rt-ref (rt/find-rt-ref target-or-locale)]
                 (::match-folder @rt-ref))
               (active-folder)))))

(defn fold-text
  "Locale- and diacritic-aware length-preserving case folding for search & highlighting.
   Optional `target-or-locale` may be a runtime target (`env`, `rt-ref`, keyword), locale string,
   or folder map from `create-folder`."
  ([text]
   ((:fold (active-folder)) (str (or text ""))))
  ([text target-or-locale]
   ((:fold (active-folder target-or-locale)) (str (or text "")))))

(defn- word-start-index [^string haystack ^string needle first-idx]
  (loop [idx first-idx]
    (cond
      (= idx -1) first-idx
      (starts-word? haystack idx) idx
      :else (recur (.indexOf haystack needle (inc idx))))))

(defn- letter-ranges [^string haystack ^string needle]
  (let [chars (js/Array.from needle)
        n (.-length chars)]
    (loop [i 0
           pos 0
           ranges []]
      (if (= i n)
        ranges
        (let [ch (aget chars i)]
          (if (= ch " ")
            (recur (inc i) pos ranges)
            (let [found (.indexOf haystack ch pos)]
              (if (= found -1)
                []
                (let [ch-len (.-length ch)
                      end (+ found ch-len)
                      last-r (peek ranges)
                      next-ranges (if (and last-r (= (:end last-r) found))
                                    (conj (pop ranges) (assoc last-r :end end))
                                    (conj ranges {:start found :end end}))]
                  (recur (inc i) end next-ranges))))))))))

(defn match-ranges
  "Finds character ranges `[{:start i :end j} ...]` where `query` matches `text`.
   `mode`: `:contains` (default), `:starts-with`, or `:fuzzy`."
  ([text query] (match-ranges text query :contains nil))
  ([text query mode] (match-ranges text query mode nil))
  ([text query mode target-or-locale]
   (let [folder (active-folder target-or-locale)
         needle ((:fold folder) (str/trim (str (or query ""))))]
     (if (empty? needle)
       []
       (let [haystack ((:fold folder) (str (or text "")))
             idx (.indexOf haystack needle)]
         (cond
           (or (= mode :starts-with) (= mode "startsWith"))
           (let [st (leading-spaces haystack)]
             (if (.startsWith haystack needle st)
               [{:start st :end (+ st (.-length needle))}]
               []))

           (not= idx -1)
           (let [st (if (or (= mode :fuzzy) (= mode "fuzzy"))
                      (word-start-index haystack needle idx)
                      idx)]
             [{:start st :end (+ st (.-length needle))}])

           (or (= mode :fuzzy) (= mode "fuzzy"))
           (letter-ranges haystack needle)

           :else []))))))

(defn match-segments
  "Splits `text` into `[{:text s :match? bool} ...]` from `ranges` (returned by `match-ranges`)."
  [text ranges]
  (let [s (str (or text ""))]
    (if (empty? ranges)
      [{:text s :match? false}]
      (let [[segs pos]
            (reduce
              (fn [[acc pos] {:keys [start end]}]
                (let [acc1 (if (> start pos)
                             (conj acc {:text (subs s pos start) :match? false})
                             acc)]
                  [(conj acc1 {:text (subs s start end) :match? true}) end]))
              [[] 0]
              ranges)]
        (if (< pos (count s))
          (conj segs {:text (subs s pos) :match? false})
          segs)))))

(defn- subsequence-score [^string haystack ^string needle]
  (let [n (.-length needle)]
    (loop [i 0
           pos 0
           prev -2
           bonus 0.0
           letters 0]
      (if (= i n)
        (if (zero? letters)
          0.0
          (+ 0.1 (/ (* 0.4 bonus) (* 2.0 letters))))
        (let [code (.charCodeAt needle i)]
          (if (= code 32)
            (recur (inc i) pos prev bonus letters)
            (let [surrogate? (and (>= code 55296) (<= code 56319) (< (inc i) n))
                  ch (if surrogate? (.slice needle i (+ i 2)) (.charAt needle i))
                  next-i (if surrogate? (+ i 2) (inc i))
                  found (.indexOf haystack ch pos)]
              (if (= found -1)
                0.0
                (let [b (+ bonus
                           (if (starts-word? haystack found) 1.0 0.0)
                           (if (= found (inc prev)) 1.0 0.0))]
                  (recur next-i (+ found (.-length ch)) found b (inc letters)))))))))))

(defn- score-folded [^string haystack ^string needle]
  (let [coverage (/ (* 0.09 (.-length needle)) (max 1 (.-length haystack)))]
    (cond
      (= haystack needle) 1.0
      :else
      (let [idx (.indexOf haystack needle)]
        (cond
          (= idx 0) (+ 0.9 coverage)
          (> idx 0)
          (let [word-hit? (loop [i idx]
                            (cond
                              (= i -1) false
                              (starts-word? haystack i) true
                              :else (recur (.indexOf haystack needle (inc i)))))]
            (+ (if word-hit? 0.75 0.6) coverage))
          :else (subsequence-score haystack needle))))))

(defn fuzzy-score
  "Scores how well `text` matches `query` in `[0.0 .. 1.0]`.
   1.0 = exact (or empty query), 0.9+ = prefix, 0.75+ = word-start substring, 0.6+ = substring,
   0.1..0.5 = ordered subsequence, 0.0 = no match."
  ([text query] (fuzzy-score text query nil))
  ([text query target-or-locale]
   (let [folder (active-folder target-or-locale)
         needle ((:fold folder) (str/trim (str (or query ""))))]
     (if (empty? needle)
       1.0
       (score-folded ((:fold folder) (str/trim (str (or text "")))) needle)))))

(defn fuzzy-filter
  "Scores `{:label :keywords}` item against `query` in `[0.0 .. 1.0]` (keywords weighted 0.95)."
  ([item query] (fuzzy-filter item query nil))
  ([{:keys [label keywords]} query target-or-locale]
   (let [folder (active-folder target-or-locale)
         needle ((:fold folder) (str/trim (str (or query ""))))]
     (if (empty? needle)
       1.0
       (let [base (score-folded ((:fold folder) (str/trim (str (or label "")))) needle)]
         (reduce
           (fn [best kw]
             (max best (* 0.95 (score-folded ((:fold folder) (str/trim (str (or kw "")))) needle))))
           base
           keywords))))))

;; ============================================================================
;; 3. Caret Measurement & Input History
;; ============================================================================

(def ^:private mirrored-props
  ["direction" "boxSizing" "borderTopWidth" "borderRightWidth" "borderBottomWidth" "borderLeftWidth"
   "paddingTop" "paddingRight" "paddingBottom" "paddingLeft" "fontStyle" "fontVariant" "fontWeight"
   "fontStretch" "fontSize" "fontSizeAdjust" "lineHeight" "fontFamily" "fontFeatureSettings"
   "textAlign" "textTransform" "textIndent" "letterSpacing" "wordSpacing" "tabSize"
   "wordBreak" "overflowWrap"])

(defn- measure-caret-mirror [^js field offset]
  (let [^js doc (.-ownerDocument field)
        ^js cs (js/getComputedStyle field)
        ^js mirror (.createElement doc "div")
        ^js st (.-style mirror)
        multiline? (= "textarea" (.-localName field))]
    (doseq [prop mirrored-props]
      (aset st prop (aget cs prop)))
    (set! (.-position st) "absolute")
    (set! (.-visibility st) "hidden")
    (set! (.-top st) "0")
    (set! (.-left st) "-9999px")
    (set! (.-overflow st) "hidden")
    (set! (.-boxSizing st) "content-box")
    (set! (.-borderStyle st) "solid")
    (set! (.-whiteSpace st) (if multiline? "pre-wrap" "pre"))
    (set! (.-width st) (str (- (.-clientWidth field)
                               (js/parseFloat (.-paddingLeft cs))
                               (js/parseFloat (.-paddingRight cs)))
                            "px"))
    (let [^js marker (.createElement doc "span")
          val (.-value field)]
      (set! (.-textContent marker) "\u200B")
      (.append mirror (.slice val 0 offset) marker (.slice val offset))
      (.append (.-body doc) mirror)
      (let [res {:x (.-offsetLeft marker)
                 :y (.-offsetTop marker)
                 :height (.-offsetHeight marker)}]
        (.remove mirror)
        res))))

(defn create-caret-rects
  "Returns `(fn [offset] {:x :y :width :height})` measuring the viewport coordinates of a
   caret offset inside an `<input>` or `<textarea>`."
  [^js field]
  (let [cache (volatile! nil)]
    (fn [offset]
      (when (and field (.-isConnected field))
        (let [native (when (fn? (.-createValueRange field))
                       (try
                         (let [^js r (.getBoundingClientRect (.createValueRange field offset offset))]
                           (when-not (and (zero? (.-height r)) (zero? (.-width r))
                                          (zero? (.-x r)) (zero? (.-y r)))
                             {:x (.-x r) :y (.-y r) :width 0 :height (.-height r)}))
                         (catch :default _ nil)))]
          (if native
            native
            (let [w (.-clientWidth field)
                  v (.-value field)
                  c @cache
                  measured (if (and c (= (:value c) v) (= (:offset c) offset) (= (:width c) w))
                             (:rect c)
                             (let [m (measure-caret-mirror field offset)]
                               (vreset! cache {:value v :offset offset :width w :rect m})
                               m))
                  ^js box (.getBoundingClientRect field)]
              {:x (+ (.-left box) (:x measured) (- (.-scrollLeft field)))
               :y (+ (.-top box) (:y measured) (- (.-scrollTop field)))
               :width 0
               :height (:height measured)})))))))

(def ^:private recallable-input-types #{"text" "search" "url" "tel"})

(defn- text-field-of [^js event]
  (let [^js t (.-target event)]
    (when (and t (or (= "input" (.-localName t)) (= "textarea" (.-localName t))))
      t)))

(defn at-text-edge?
  "Default edge check for `create-input-history`: true on single-line recallable inputs or when
   a textarea caret is collapsed on the first (`:up`) or last (`:down`) visual line."
  [direction ^js event]
  (let [^js field (text-field-of event)]
    (cond
      (nil? field) true
      (= "input" (.-localName field)) (contains? recallable-input-types (.-type field))
      :else
      (let [val (.-value field)
            caret (or (.-selectionStart field) 0)
            sel-end (or (.-selectionEnd field) 0)]
        (if (not= caret sel-end)
          false
          (let [edge (if (= direction :up) 0 (.-length val))]
            (if (= caret edge)
              true
              (let [between (if (= direction :up) (.slice val 0 caret) (.slice val caret))]
                (if (str/includes? between "\n")
                  false
                  (let [caret-at (create-caret-rects field)]
                    (= (:y (caret-at caret)) (:y (caret-at edge)))))))))))))

(modern/defclass InputHistory
  (field entries-fn)
  (field read-fn)
  (field write-fn)
  (field key-fn)
  (field at-edge-fn)
  (field seen [])
  (field ^number at 0)
  (field edits {})

  (constructor [_ opts]
    (set! entries-fn (:entries opts))
    (set! read-fn (:read opts))
    (set! write-fn (:write opts))
    (set! key-fn (:get-entry-key opts))
    (set! at-edge-fn (or (:at-edge? opts) at-text-edge?))
    (set! seen [])
    (set! at 0)
    (set! edits {}))

  Object
  (reset! [_]
    (let [es (vec (or (entries-fn) []))]
      (set! seen es)
      (set! at (count es))
      (set! edits {})))

  (follow! [_ next-entries]
    (let [n-seen (count seen)
          shown (when (< at n-seen) (key-fn (nth seen at)))
          edited-by-key (reduce-kv
                          (fn [acc idx v]
                            (if (< idx n-seen)
                              (assoc acc (key-fn (nth seen idx)) v)
                              acc))
                          {}
                          edits)
          has-draft? (contains? edits n-seen)
          draft (get edits n-seen)
          next-seen (vec next-entries)
          next-edits (cond-> (reduce-kv
                               (fn [acc idx entry]
                                 (let [ek (key-fn entry)]
                                   (if (contains? edited-by-key ek)
                                     (assoc acc idx (get edited-by-key ek))
                                     acc)))
                               {}
                               next-seen)
                       has-draft? (assoc (count next-seen) draft))
          found-idx (when (some? shown)
                      (loop [i 0]
                        (cond
                          (= i (count next-seen)) -1
                          (= (key-fn (nth next-seen i)) shown) i
                          :else (recur (inc i)))))]
      (set! seen next-seen)
      (set! edits next-edits)
      (set! at (if (and (some? found-idx) (>= found-idx 0)) found-idx (count next-seen)))))

  (step! [this delta ^js event]
    (let [cur-entries (vec (or (entries-fn) []))]
      (when (not= cur-entries seen)
        (if (fn? key-fn)
          (.follow! this cur-entries)
          (.reset! this)))
      (let [next-at (+ at delta)
            n (count seen)]
        (if (or (< next-at 0) (> next-at n))
          false
          (do
            (set! edits (assoc edits at (read-fn)))
            (let [val (if (contains? edits next-at)
                        (get edits next-at)
                        (nth seen next-at nil))]
              (if (false? (write-fn val event))
                false
                (do
                  (set! at next-at)
                  (when-let [^js field (text-field-of event)]
                    (when (fn? (.-setSelectionRange field))
                      (let [len (.-length (.-value field))]
                        (.setSelectionRange field len len))))
                  true))))))))

  (keydown! [this ^js event]
    (let [dir (case (.-key event)
                "ArrowUp" :up
                "ArrowDown" :down
                nil)
          ^js field (.-target event)]
      (if (or (nil? dir)
              (.-defaultPrevented event)
              (.-altKey event)
              (.-ctrlKey event)
              (.-metaKey event)
              (.-shiftKey event)
              (dom/is-composing? event)
              (and field (.-readOnly field))
              (and field (fn? (.-getAttribute field)) (= "true" (.getAttribute field "aria-expanded")))
              (and field (fn? (.-hasAttribute field)) (.hasAttribute field "data-open"))
              (not (at-edge-fn dir event)))
        false
        (if-not (.step! this (if (= dir :up) -1 1) event)
          false
          (do
            (.preventDefault event)
            true))))))

(defn create-input-history
  "Creates terminal/chat-style `InputHistory` recalling earlier entries with ArrowUp/ArrowDown
   while preserving per-entry drafts and the in-progress message.
   Options:
     :entries       - (fn [] seq) oldest-to-newest history entries
     :read          - (fn [] current-value)
     :write         - (fn [val event]) returning false cancels recall
     :get-entry-key - optional (fn [entry] key) to preserve position/drafts when entries update
     :at-edge?      - optional (fn [direction event] bool) overriding caret edge detection"
  [opts]
  (InputHistory. opts))

(defn history-keydown! [^InputHistory h event] (.keydown! h event))
(defn history-reset! [^InputHistory h] (.reset! h))

;; ============================================================================
;; 4. Mobile & Autofill Input Hints
;; ============================================================================

(def ^:private exact-hints
  {:autocapitalize "none"
   :autocorrect "off"
   :spellcheck "false"})

(def ^:private hint-kinds
  {:search {:inputmode "search" :enterkeyhint "search" :autocomplete "off" :autocapitalize "none" :spellcheck "false"}
   :email (merge {:inputmode "email" :autocomplete "email"} exact-hints)
   :tel {:inputmode "tel" :autocomplete "tel"}
   :url (merge {:inputmode "url" :autocomplete "url"} exact-hints)
   :one-time-code (merge {:inputmode "numeric" :autocomplete "one-time-code"} exact-hints)
   :numeric {:inputmode "numeric" :autocomplete "off"}
   :decimal {:inputmode "decimal" :autocomplete "off"}
   :name {:autocomplete "name" :autocapitalize "words" :autocorrect "off" :spellcheck "false"}
   :username (merge {:autocomplete "username"} exact-hints)
   :current-password (merge {:autocomplete "current-password"} exact-hints)
   :new-password (merge {:autocomplete "new-password"} exact-hints)
   :postal-code {:autocomplete "postal-code" :autocapitalize "characters" :autocorrect "off" :spellcheck "false"}
   :message {:enterkeyhint "send" :autocomplete "off" :autocapitalize "sentences" :autocorrect "on" :spellcheck "true"}})

(defn input-hints
  "Returns HTML attribute map (`:inputmode`, `:enterkeyhint`, `:autocomplete`, `:autocapitalize`,
   `:autocorrect`, `:spellcheck`) for a semantic field kind (`:search`, `:email`, `:tel`, `:url`,
   `:one-time-code`, `:numeric`, `:decimal`, `:name`, `:username`, `:current-password`,
   `:new-password`, `:postal-code`, `:message`). Optional `:enter` overrides `:enterkeyhint`."
  ([kind] (input-hints kind nil))
  ([kind {:keys [enter]}]
   (let [k (if (string? kind) (keyword kind) kind)
         base (get hint-kinds k {})]
     (cond-> base
       (some? enter) (assoc :enterkeyhint (if (keyword? enter) (name enter) (str enter)))))))
