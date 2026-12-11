(ns shadow.grove.ui.behavior.shortcuts
  "Platform-aware keyboard shortcut parsing, formatting, ARIA attributes, and layer- and
   scope-aware runtime shortcut registry.

   Public API:
     Formatting & matching:
       (is-apple?) (is-apple? target) (set-platform! target plat) ; plat: :apple | :other | nil
       (aria-keyshortcuts shortcut & [apple?]) (format-shortcut shortcut & [apple?])
       (matched-shortcut ev shortcut & [apple?]) (matches-shortcut? ev shortcut & [apple?])
       (has-command-modifier? keys) (is-typing-in? target)
       (shortcut-order layer find-layer-fn persistent-fn) (shortcut-allowed? order blocking)
     Runtime & `rt-ref` integration:
       (init! rt-ref & [opts]) (get-registry target) (destroy-shortcuts! target)
       (entries) ; reactive defc bind helper
       (scope! scope-name active?) ; reactive defc hook helper (ref-counted per component)
       (use [specs]) / (use keys handler & [opts]) ; component-scoped ref initializer
     Registry ops (`target`: `tx-env` for `set-scope!`, component `env`, `fx-env`, `rt-ref`, or keyword):
       (register-shortcut! target keys handler & [opts])
         handler: (fn [dom-ev]), event keyword, event map, or deftx
         opts: :scope, :when, :layer, :allow-in-input (:modifier | true | false), :repeat?, :description
       (list-shortcuts target) (set-scope! target scope active?) (scope-active? target scope)

   Usage:
     ;; App init
     (shortcuts/init! app)

     ;; Inside a deftx transaction
     (-> tx-env
         (assoc-in [:ui :mode] :editor)
         (shortcuts/set-scope! :editor true))

     ;; Inside a defc component (dispatches component/tx events and cleans up on unmount)
     (ref _ (shortcuts/use \"mod+k\" ::open-palette! {:description \"Open command palette\"}))
     (hook (shortcuts/scope! :editor editing?))
     (bind active-shortcuts (shortcuts/entries))"
  (:refer-clojure :exclude [use])
  (:require
    [clojure.string :as str]
    [shadow.cljs.modern :as modern]
    [shadow.grove :as sg]
    [shadow.grove.components :as comp]
    [shadow.grove.protocols :as gp]
    [shadow.grove.runtime :as rt]
    [shadow.grove.ui.behavior.layers :as layers]
    [shadow.grove.ui.dom :as dom]))

;; ============================================================================
;; 1. Platform Detection & Shortcut Matching / Formatting (Pure CLJS)
;; ============================================================================

(defonce ^:private cached-apple (atom nil))

(declare get-registry)

(defn- detect-apple? []
  (let [c @cached-apple]
    (if (some? c)
      c
      (let [detected (boolean
                       (and (exists? js/navigator)
                            (re-find #"Mac|iPhone|iPad|iPod"
                              (or (.-platform js/navigator) (.-userAgent js/navigator) ""))))]
        (reset! cached-apple detected)
        detected))))

(defn is-apple?
  "True on macOS/iOS/iPadOS. When given a runtime `target` (`env`, `rt-ref`, or runtime keyword),
   respects any per-runtime `:platform` override configured via `init!` or `set-platform!`."
  ([] (detect-apple?))
  ([target]
   (if-let [reg (get-registry target)]
     (.apple? ^js reg)
     (detect-apple?))))

(def ^:private key-names
  {"alt" "Alt"
   "option" "Alt"
   "opt" "Alt"
   "shift" "Shift"
   "ctrl" "Control"
   "control" "Control"
   "cmd" "Meta"
   "command" "Meta"
   "meta" "Meta"
   "backspace" "Backspace"
   "delete" "Delete"
   "del" "Delete"
   "enter" "Enter"
   "return" "Enter"
   "escape" "Escape"
   "esc" "Escape"
   "tab" "Tab"
   "space" "Space"
   "up" "ArrowUp"
   "down" "ArrowDown"
   "left" "ArrowLeft"
   "right" "ArrowRight"
   "arrowup" "ArrowUp"
   "arrowdown" "ArrowDown"
   "arrowleft" "ArrowLeft"
   "arrowright" "ArrowRight"
   "home" "Home"
   "end" "End"
   "pageup" "PageUp"
   "pagedown" "PageDown"})

(def ^:private apple-glyphs
  {"Meta" "\u2318"
   "Control" "\u2303"
   "Alt" "\u2325"
   "Shift" "\u21E7"
   "Backspace" "\u232B"
   "Delete" "\u2326"
   "Enter" "\u21A9"
   "Escape" "\u238B"
   "Tab" "\u21E5"
   "Space" "\u2423"
   "ArrowUp" "\u2191"
   "ArrowDown" "\u2193"
   "ArrowLeft" "\u2190"
   "ArrowRight" "\u2192"
   "PageUp" "\u21DE"
   "PageDown" "\u21DF"
   "Home" "\u2196"
   "End" "\u2198"})

(def ^:private apple-mod-rank
  {"Control" 0 "Alt" 1 "Shift" 2 "Meta" 3})

(def ^:private non-apple-names
  {"Control" "Ctrl"
   "Delete" "Del"
   "Escape" "Esc"
   "ArrowUp" "Up"
   "ArrowDown" "Down"
   "ArrowLeft" "Left"
   "ArrowRight" "Right"})

(defn- each-shortcut [shortcut]
  (if (and (string? shortcut) (not (str/blank? shortcut)))
    (into [] (remove str/blank?) (str/split (str/trim shortcut) #"\s+"))
    []))

(defn- aria-keys-one [shortcut apple?]
  (->> (str/split shortcut #"\+")
       (map (fn [k]
              (let [lower (str/lower-case k)]
                (cond
                  (= lower "mod") (if apple? "Meta" "Control")
                  (contains? key-names lower) (get key-names lower)
                  (> (count k) 1) (str (str/upper-case (subs k 0 1)) (subs k 1))
                  :else (str/upper-case k)))))
       (str/join "+")))

(defn aria-keyshortcuts
  "Converts a shortcut string (e.g. `\"mod+k\"` or `\"mod+z ctrl+z\"`) to a WAI-ARIA `aria-keyshortcuts` value."
  ([shortcut] (aria-keyshortcuts shortcut (is-apple?)))
  ([shortcut apple?]
   (->> (each-shortcut shortcut)
        (map #(aria-keys-one % apple?))
        (str/join " "))))

(defn format-shortcut
  "Formats the first alternative of `shortcut` for display on Apple (`⌘K`) or non-Apple (`Ctrl+K`)
   platforms, wrapped in bidi isolate marks (`U+2066`..`U+2069`)."
  ([shortcut] (format-shortcut shortcut (is-apple?)))
  ([shortcut apple?]
   (if-let [first-s (first (each-shortcut shortcut))]
     (let [aria (aria-keys-one first-s apple?)
           ks (str/split aria #"\+")
           text (if apple?
                  (->> ks
                       (sort-by #(get apple-mod-rank % 4))
                       (map #(get apple-glyphs % %))
                       (str/join ""))
                  (->> ks
                       (map #(get non-apple-names % %))
                       (str/join "+")))]
       (str "\u2066" text "\u2069"))
     "")))

(defn- matches-single-key? [^js event k]
  (let [ev-key (.-key event)
        typed (if (= 1 (count ev-key)) (str/lower-case ev-key) ev-key)]
    (cond
      (= k "Space") (= typed " ")
      (not (re-matches #"^[A-Z0-9]$" k)) (= (str/lower-case typed) (str/lower-case k))
      (= typed (str/lower-case k)) true
      (re-matches #"^[a-z0-9]$" typed) false
      :else (= (.-code event) (if (re-matches #"\d" k) (str "Digit" k) (str "Key" k))))))

(def ^:private punctuation-codes
  {","  ["Comma" "<"]
   "."  ["Period" ">"]
   "/"  ["Slash" "?"]
   ";"  ["Semicolon" ":"]
   "'"  ["Quote" "\""]
   "["  ["BracketLeft" "{"]
   "]"  ["BracketRight" "}"]
   "-"  ["Minus" "_"]
   "="  ["Equal" "+"]
   "`"  ["Backquote" "~"]
   "\\" ["Backslash" "|"]})

(defn- matches-punctuation? [^js event k]
  (when-let [[code shifted] (get punctuation-codes k)]
    (and (= (.-code event) code)
         (let [ev-key (.-key event)]
           (or (= ev-key shifted)
               (not (re-matches #"^[!-~]$" ev-key)))))))

(defn- matches-one? [^js event shortcut apple?]
  (let [ks (str/split (aria-keys-one shortcut apple?) #"\+")
        key-part (peek ks)
        kset (set ks)
        shift? (contains? kset "Shift")
        alt? (contains? kset "Alt")
        symbol? (and (not shift?)
                     (= 1 (count key-part))
                     (not (re-matches #"\d" key-part))
                     (= (str/lower-case key-part) (str/upper-case key-part)))
        typed? (matches-single-key? event key-part)]
    (and (or typed?
             (and (or shift? alt?) (matches-punctuation? event key-part)))
         (= (boolean (.-metaKey event)) (contains? kset "Meta"))
         (= (boolean (.-ctrlKey event)) (contains? kset "Control"))
         (= (boolean (.-altKey event)) alt?)
         (or (and typed? symbol?) (= (boolean (.-shiftKey event)) shift?)))))

(defn matched-shortcut
  "Returns the first alternative shortcut string in `shortcut` matching `event`, or nil."
  ([event shortcut] (matched-shortcut event shortcut (is-apple?)))
  ([^js event shortcut apple?]
   (when (and event (string? (.-key event)))
     (some (fn [one] (when (matches-one? event one apple?) one))
       (each-shortcut shortcut)))))

(defn matches-shortcut?
  "True when keyboard `event` matches any space-separated shortcut in `shortcut` (e.g. `\"mod+k\"`)."
  ([event shortcut] (matches-shortcut? event shortcut (is-apple?)))
  ([event shortcut apple?]
   (some? (matched-shortcut event shortcut apple?))))

(defn has-command-modifier?
  "True when `keys` includes Meta, Control, Alt, or mod."
  [keys]
  (boolean (re-find #"(^|\+)(Meta|Control|Alt)(\+|$)" (aria-keys-one (str keys) true))))

;; ============================================================================
;; 2. Typing Context & Layer Ordering
;; ============================================================================

(def ^:private non-text-input-re #"^(button|checkbox|radio|submit|reset|range|color|file|image)$")

(defn is-typing-in?
  "True when `target` is an editable text input, textarea, select, or contenteditable element."
  [^js target]
  (boolean
    (when (and target (.-tagName target))
      (or (.-isContentEditable target)
          (= "TEXTAREA" (.-tagName target))
          (= "SELECT" (.-tagName target))
          (and (= "INPUT" (.-tagName target))
               (not (re-matches non-text-input-re (or (.-type target) ""))))))))

(defn shortcut-order
  "Computes the stacking order of a shortcut's `:layer` (0 = document, `js/Infinity` = persistent
   layer, layer `:order` = active layer, nil = disconnected/hidden)."
  [layer find-layer-fn persistent-fn]
  (if-not layer
    0
    (let [^js el (if (fn? layer) (layer) layer)]
      (cond
        (or (nil? el) (not (.-isConnected el))) nil
        (and persistent-fn (persistent-fn el)) js/Infinity
        :else (if-let [open (when find-layer-fn (find-layer-fn el))]
                (or (:order open) 0)
                0)))))

(defn shortcut-allowed?
  "True when a shortcut at `order` is not blocked by an open modal layer at `blocking-order`."
  [order blocking-order]
  (and (some? order)
       (or (nil? blocking-order) (>= order blocking-order))))

;; ============================================================================
;; 3. Layer- & Scope-Aware Shortcuts Registry
;; ============================================================================

(defn- entry-keys [entry]
  (let [ks (:keys entry)
        v (if (fn? ks) (ks) ks)]
    (when (and (string? v) (not (str/blank? v))) v)))

(defn- top-blocking-order [rt-ref]
  (let [blocking (filterv :modal? (layers/active-layers rt-ref))]
    (when (seq blocking)
      (:order (peek blocking)))))

(defn- escapes-layer-above? [rt-ref order]
  (layers/escapes-layer-above? order rt-ref))

(modern/defclass ShortcutsRegistry
  (field rt-ref)
  (field platform nil)
  (field entries [])
  (field scopes #{})
  (field hook-scopes {})
  (field ^number next-id 0)
  (field off-keydown nil)
  (field watches {})

  (constructor [_ runtime-ref opts]
    (set! rt-ref runtime-ref)
    (set! platform (:platform opts))
    (set! entries [])
    (set! scopes #{})
    (set! hook-scopes {})
    (set! next-id 0)
    (set! off-keydown nil)
    (set! watches {}))

  cljs.core/IDeref
  (-deref [this]
    (.list-shortcuts this))

  cljs.core/IWatchable
  (-notify-watches [this oldval newval]
    (doseq [[k f] watches]
      (f k this oldval newval))
    this)
  (-add-watch [this k f]
    (set! watches (assoc watches k f))
    this)
  (-remove-watch [this k]
    (set! watches (dissoc watches k))
    this)

  gp/IRefDestroy
  (-ref-destroy! [this]
    (.destroy! this))

  Object
  (apple? [_]
    (if (some? platform)
      (= platform :apple)
      (detect-apple?)))

  (configure! [this opts]
    (when (contains? opts :platform)
      (.set-platform! this (:platform opts))))

  (set-platform! [this plat]
    (when (not= platform plat)
      (.with-watch-notify this
        (fn []
          (set! platform plat)))))

  (with-watch-notify [this f]
    (if (seq watches)
      (let [prev (.list-shortcuts this)
            res (f)
            nxt (.list-shortcuts this)]
        (when (not= prev nxt)
          (-notify-watches this prev nxt))
        res)
      (f)))

  (runnable-order [this entry blocking]
    (let [{:keys [scope layer] when-fn :when} (:options entry)]
      (cond
        (and (some? scope) (not (.scope-active? this scope))) nil
        (and (fn? when-fn) (not (when-fn))) nil
        :else
        (let [ord (shortcut-order layer
                    #(layers/find-layer % rt-ref)
                    #(layers/in-persistent-layer? % rt-ref))]
          (when (shortcut-allowed? ord blocking)
            ord)))))

  (on-keydown [this ^js event]
    (when-not (or (.-defaultPrevented event) (dom/is-composing? event))
      (let [apple? (.apple? this)
            ctx-ref (volatile! nil)
            get-ctx (fn []
                      (or @ctx-ref
                          (let [target (if (fn? (.-composedPath event))
                                         (aget (.composedPath event) 0)
                                         (.-target event))
                                c {:typing? (is-typing-in? target)
                                   :blocking (top-blocking-order rt-ref)}]
                            (vreset! ctx-ref c)
                            c)))
            best (reduce
                   (fn [cur entry]
                     (let [ks (entry-keys entry)
                           matched (when ks (matched-shortcut event ks apple?))]
                       (if-not matched
                         cur
                         (let [{:keys [typing? blocking]} (get-ctx)
                               allow (let [a (:allow-in-input (:options entry))]
                                       (if (nil? a) :modifier a))
                               ok-in-input? (or (not typing?)
                                                (if (= allow :modifier)
                                                  (has-command-modifier? matched)
                                                  (boolean allow)))]
                           (if-not ok-in-input?
                             cur
                             (let [ord (.runnable-order this entry blocking)]
                               (if (nil? ord)
                                 cur
                                 (if (or (nil? cur)
                                         (> ord (:order cur))
                                         (and (= ord (:order cur))
                                              (> (:id entry) (:id (:entry cur)))))
                                   {:entry entry :order ord}
                                   cur))))))))
                   nil
                   entries)]
        (when (and best
                   (or (not (.-repeat event)) (:repeat? (:options (:entry best))))
                   (not (and (= "Escape" (.-key event))
                             (escapes-layer-above? rt-ref (:order best)))))
          (.preventDefault event)
          ((:handler (:entry best)) event)))))

  (ensure-listening! [this]
    (when (and (nil? off-keydown) (exists? js/document))
      (set! off-keydown (dom/on js/document "keydown" (fn [e] (.on-keydown this e)) nil))))

  (register! [this keys handler opts]
    (let [id (inc next-id)
          entry {:id id :keys keys :handler handler :options (or opts {})}]
      (set! next-id id)
      (.with-watch-notify this
        (fn []
          (set! entries (conj entries entry))))
      (.ensure-listening! this)
      (fn []
        (.with-watch-notify this
          (fn []
            (set! entries (filterv #(not= (:id %) id) entries))
            (when (and (empty? entries) off-keydown)
              (off-keydown)
              (set! off-keydown nil)))))))

  (list-shortcuts [this]
    (let [blocking (when (exists? js/document) (top-blocking-order rt-ref))
          apple? (.apple? this)]
      (into []
        (keep (fn [entry]
                (when-let [ks (entry-keys entry)]
                  (when (some? (.runnable-order this entry blocking))
                    {:keys ks
                     :hint (format-shortcut ks apple?)
                     :aria-keyshortcuts (aria-keyshortcuts ks apple?)
                     :description (:description (:options entry))
                     :scope (:scope (:options entry))}))))
        entries)))

  (set-scope! [this scope-name active?]
    (.with-watch-notify this
      (fn []
        (set! scopes (if active? (conj scopes scope-name) (disj scopes scope-name))))))

  (acquire-scope! [this scope-name]
    (.with-watch-notify this
      (fn []
        (set! hook-scopes (update hook-scopes scope-name (fnil inc 0))))))

  (release-scope! [this scope-name]
    (.with-watch-notify this
      (fn []
        (let [n (dec (get hook-scopes scope-name 0))]
          (set! hook-scopes
            (if (pos? n)
              (assoc hook-scopes scope-name n)
              (dissoc hook-scopes scope-name)))))))

  (scope-active? [_ scope-name]
    (or (contains? scopes scope-name)
        (pos? (get hook-scopes scope-name 0))))

  (destroy! [this]
    (.with-watch-notify this
      (fn []
        (set! entries [])
        (set! scopes #{})
        (set! hook-scopes {})))
    (set! watches {})
    (when off-keydown
      (off-keydown)
      (set! off-keydown nil))))

(defn get-registry
  "Returns the `ShortcutsRegistry` from component `env`, `fx-env`, `rt-ref`, or runtime keyword
   — or `nil` if `shortcuts/init!` has not been called."
  [target]
  (if (instance? ShortcutsRegistry target)
    target
    (when-let [rt-ref (rt/find-rt-ref target)]
      (::registry @rt-ref))))

(defn- resolve-registry! ^ShortcutsRegistry [target]
  (or (get-registry target)
      (throw (ex-info "shortcuts registry not found; call (shortcuts/init! rt-ref) during app init"
               {:target target}))))

(defn- fx-handler [{::sg/keys [runtime-ref]} [action arg1 arg2]]
  (when-let [^ShortcutsRegistry reg (get-registry runtime-ref)]
    (case action
      :set-scope (.set-scope! reg arg1 (boolean arg2)))))

(defn init!
  "Initializes a `ShortcutsRegistry` on `rt-ref` and registers `::fx` so `deftx` handlers can
   thread `(shortcuts/set-scope! ...)`.
   Options:
     :platform - optional `:apple` | `:other` | `nil` (auto-detect).
   Safe to call repeatedly across hot-reloads without replacing the existing registry."
  ([rt-ref] (init! rt-ref {}))
  ([rt-ref opts]
   (let [rt-ref (sg/get-runtime rt-ref)
         opts (or opts {})]
     (if-let [^ShortcutsRegistry existing (::registry @rt-ref)]
       (.configure! existing opts)
       (let [reg (ShortcutsRegistry. rt-ref opts)]
         (swap! rt-ref
           (fn [rt]
             (if (::registry rt)
               rt
               (assoc rt ::registry reg))))))
     (sg/reg-fx rt-ref ::fx fx-handler)
     rt-ref)))

(defn set-platform!
  "Overrides platform detection (`:apple`, `:other`, or `nil` to auto-detect) on the runtime's
   `ShortcutsRegistry`."
  [target plat]
  (let [^ShortcutsRegistry reg (resolve-registry! target)]
    (.set-platform! reg plat)))

(defn entries
  "Reactive bind helper for `(bind xs (shortcuts/entries))` inside a `defc`.
   Resolves the `ShortcutsRegistry` from `rt-ref` in component `env` (installed by
   `shortcuts/init!`) and watches it via `sg/watch`."
  []
  (when-not rt/*env*
    (throw (ex-info "shortcuts/entries can only be used in component bind" {})))
  (sg/watch (resolve-registry! rt/*env*)))

(defn scope!
  "Reactive hook helper for `(hook (shortcuts/scope! :editor editing?))` inside a `defc`.
   Activates `scope-name` on the runtime's `ShortcutsRegistry` while `active?` is truthy
   (ref-counted across mounted components) and releases it when `active?` turns falsy or
   the component unmounts."
  [scope-name active?]
  (let [ref (rt/claim-slot! ::scope)
        ^ShortcutsRegistry reg (resolve-registry! rt/*env*)
        next-scope (when active? scope-name)
        prev @ref]
    (comp/set-cleanup! ref
      (fn [{:keys [^ShortcutsRegistry reg scope]}]
        (when (and reg (some? scope))
          (.release-scope! reg scope))))
    (when (or (not (identical? (:reg prev) reg))
              (not= (:scope prev) next-scope))
      (when (and (:reg prev) (some? (:scope prev)))
        (.release-scope! ^ShortcutsRegistry (:reg prev) (:scope prev)))
      (when (some? next-scope)
        (.acquire-scope! reg next-scope))
      (reset! ref {:reg reg :scope next-scope}))
    (boolean active?)))

(defn- make-handler [target handler]
  (cond
    (fn? handler)
    handler

    (or (keyword? handler) (map? handler))
    (let [ev-map (if (keyword? handler) {:e handler} handler)]
      (cond
        (and (map? target) (::comp/event-target target))
        (let [ev-target (::comp/event-target target)]
          (fn [dom-ev]
            (gp/handle-event! ev-target ev-map dom-ev target)))

        (rt/find-rt-ref target)
        (let [rt-ref (rt/find-rt-ref target)]
          (fn [_dom-ev]
            (sg/run-tx! rt-ref ev-map)))

        :else
        (throw (ex-info "keyword/map shortcut handler requires component env or rt-ref target"
                 {:target target :handler handler}))))

    :else
    (throw (ex-info "shortcut handler must be a fn, event keyword, or event map"
             {:handler handler}))))

(defn register-shortcut!
  "Registers a shortcut on `target` (`env`, `fx-env`, `rt-ref`, or runtime keyword).
   `handler` may be `(fn [dom-ev])`, an event keyword, an event map, or a `deftx`.
   Options:
     :scope          - named scope keyword/string (runs only while active via `set-scope!` / `scope!`)
     :when           - optional (fn [] bool) predicate
     :layer          - optional element or (fn [] el) tying the shortcut to an overlay layer
     :allow-in-input - :modifier (default), true, or false
     :repeat?        - allow key-repeat firing (default false)
     :description    - optional human description for help/palette lists"
  ([target keys handler] (register-shortcut! target keys handler nil))
  ([target keys handler opts]
   (let [^ShortcutsRegistry reg (resolve-registry! target)]
     (.register! reg keys (make-handler target handler) opts))))

(deftype ShortcutRefHandle [unsubs]
  gp/IRefDestroy
  (-ref-destroy! [_]
    (doseq [unsub unsubs]
      (when unsub (unsub)))))

(deftype ShortcutRefInit [specs]
  gp/IRefInit
  (-ref-init [_ env]
    (let [^ShortcutsRegistry reg (resolve-registry! env)
          unsubs (mapv (fn [[ks handler opts]]
                         (.register! reg ks (make-handler env handler) opts))
                       specs)]
      (ShortcutRefHandle. unsubs))))

(defn use
  "Returns a Shadow-Grove ref initializer for component-scoped shortcuts cleaned up on unmount.
   Resolves the registry from `rt-ref` via `env` (installed by `shortcuts/init!`).
   Handlers may be fns `(fn [dom-ev])`, event keywords, event maps, or `deftx` calls.
   Forms:
     (ref _ (shortcuts/use \"mod+k\" ::open-palette! {:description \"Open palette\"}))
     (ref _ (shortcuts/use [[\"mod+k\" ::open-palette!] [\"esc\" ::close!]]))"
  ([specs]
   (ShortcutRefInit. specs))
  ([keys handler]
   (ShortcutRefInit. [[keys handler nil]]))
  ([keys handler opts]
   (ShortcutRefInit. [[keys handler opts]])))

(defn list-shortcuts
  [target]
  (let [^ShortcutsRegistry reg (resolve-registry! target)]
    (.list-shortcuts reg)))

(defn set-scope!
  "Activates or deactivates `scope-name` on the resolved registry, or queues `::fx` and returns
   `tx-env` when given a `tx-env`."
  [target scope-name active?]
  (if (rt/tx-env? target)
    (sg/queue-fx target ::fx [:set-scope scope-name (boolean active?)])
    (let [^ShortcutsRegistry reg (resolve-registry! target)]
      (.set-scope! reg scope-name active?))))

(defn scope-active?
  [target scope-name]
  (let [^ShortcutsRegistry reg (resolve-registry! target)]
    (.scope-active? reg scope-name)))

(defn destroy-shortcuts! [target]
  (let [^ShortcutsRegistry reg (resolve-registry! target)]
    (.destroy! reg)
    (when-let [rt-ref (rt/find-rt-ref target)]
      (swap! rt-ref dissoc ::registry))))
