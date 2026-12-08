(ns shadow.grove.ui.behavior.preferences
  "Persistent value storage (localStorage, sessionStorage, cookies), typed preferences,
   pre-paint preference scripts, color-scheme tracking, and pointer/hover capability detection.

   Exports:
   - Storage (`ValueStorage`): `create-local-storage` [id], `create-session-storage` [id],
     `create-cookie-storage` ([id] / [id opts]), `storage-available?`, `storage-get`,
     `storage-set!`, `storage-remove!`, `storage-subscribe`, `storage-script`.
   - Typed preference (`Preference`): `(create-preference opts)` (`:attribute :values
     :default-value :global? :storage :on-value-change`), `pref-get`, `pref-set!`,
     `pref-subscribe`, `pref-follow` [p st key], `preferences-script` [prefs].
   - Color scheme (`ColorScheme`): `(create-color-scheme opts?)` (`:initial :default-value
     :global? :storage :view :on-value-change :on-system-value-change`), `color-scheme-of`,
     `color-scheme-get`, `color-scheme-set!`, `color-scheme-subscribe`, `color-scheme-follow`.
   - Pointer kind (`PointerKind`): `(create-pointer-kind opts?)` (`:initial :view`),
     `pointer-kind-of`, `pointer-kind-get`, `pointer-kind-subscribe`, `pointer-kind-follow`.
   - Runtime wiring (`rt-ref`):
     `(init! rt-ref pref-key pref-or-fn)` registers a `Preference`, `ColorScheme`, or `PointerKind`
     solely on `rt-ref` and registers `::fx` for `deftx` transactions.
     `(get-pref target pref-key)` resolves the registered instance from `env`, `fx-env`, `rt-ref`,
     or runtime keyword.
     `(watch pref-key)` / `(watch pref-key path-or-fn)` is a reactive `defc` bind helper.
     `(set-pref! target pref-key v & [details])` and `(cycle-pref! target pref-key & [details])`
     queue `::fx` and return `tx-env` when given a `tx-env`, or update immediately otherwise.
   - `Preference`, `ColorScheme`, and `PointerKind` implement `IDeref` + `IWatchable` + `IRefDestroy`.
   - Store helper: `follow-in-store!` [get-fn subscribe-fn st state-key].

   Usage:
     ;; App init
     (prefs/init! app ::theme #(prefs/create-color-scheme {:storage (prefs/create-local-storage \"theme\") :global? true}))

     ;; Inside a deftx transaction
     (-> tx-env (prefs/set-pref! ::theme \"dark\"))
     (-> tx-env (prefs/cycle-pref! ::theme))

     ;; Inside a defc component
     (bind {:keys [resolved]} (prefs/watch ::theme))"
  (:require
    [clojure.string :as str]
    [shadow.cljs.modern :as modern]
    [shadow.grove :as sg]
    [shadow.grove.protocols :as gp]
    [shadow.grove.runtime :as rt]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.store :as store]))

(defn- browser? []
  (boolean (and (exists? js/window) (exists? js/document))))

;; ============================================================================
;; 1. Storage Adapters
;; ============================================================================

(def ^:private read-saved-js
  "function(k,i){var c=window.__uiSdkStorage||(window.__uiSdkStorage={}),n=k+\":\"+i;if(!(n in c)){var s=null;try{if(k===\"cookie\"){var m=(\"; \"+document.cookie).split(\"; \"+encodeURIComponent(i)+\"=\");if(m.length>1)s=decodeURIComponent(m[1].split(\";\")[0])}else s=(k===\"local\"?localStorage:sessionStorage).getItem(i)}catch(e){}c[n]=s}return c[n]}")

(def ^:private seed-js
  (str "function(k,i,a,v){try{var s=(" read-saved-js ")(k,i),t=document.currentScript,r=t&&t.previousElementSibling;if(r&&s!==null&&v.indexOf(s)>-1)r.setAttribute(a,s)}catch(e){}}"))

(defn- js-literal [v]
  (str/replace (js/JSON.stringify (clj->js v)) "<" "\\u003c"))

(defonce ^:private storage-listeners (atom {}))
(defonce ^:private writable-areas (js/WeakSet.))

(defn- area-of [kind]
  (when (browser?)
    (try
      (if (= kind :local) (.-localStorage js/window) (.-sessionStorage js/window))
      (catch :default _ nil))))

(defn- can-write-area? [^js area]
  (cond
    (nil? area) false
    (.has writable-areas area) true
    :else
    (try
      (let [probe "__ui-sdk-storage__"]
        (.setItem area probe probe)
        (.removeItem area probe)
        (.add writable-areas area)
        true)
      (catch :default _ false))))

(defn- check-storage-id! [id]
  (when-not (and (string? id) (seq id))
    (throw (js/Error. "A storage needs a non-empty string ID, like (create-local-storage \"color-scheme\")."))))

(defn- check-data-attr! [attr]
  (when-not (and (string? attr) (re-matches #"^data-[a-z0-9-]+$" attr))
    (throw (js/Error. (str "Preference/storage scripts only set data-* attributes, not \"" attr "\".")))))

(defn- parse-cookie-value [header encoded-name]
  (when (and (string? header) (seq header))
    (some (fn [pair]
            (let [at (str/index-of pair "=")]
              (when (and (some? at) (= (str/trim (subs pair 0 at)) encoded-name))
                (try
                  (js/decodeURIComponent (str/trim (subs pair (inc at))))
                  (catch :default _ nil)))))
          (str/split header #";"))))

(defn- cookies-enabled? []
  (try
    (boolean (and (browser?)
                  (not (false? (.-cookieEnabled js/navigator)))
                  (string? (.-cookie js/document))))
    (catch :default _ false)))

(modern/defclass ValueStorage
  (field id)
  (field kind)
  (field ^boolean reads-on-server? false)
  (field script-fn)
  (field available-fn)
  (field read-fn)
  (field write-fn)
  (field watch-fn)

  (constructor [_ storage-kind storage-id area]
    (check-storage-id! storage-id)
    (set! id storage-id)
    (set! kind storage-kind)
    (set! reads-on-server? (boolean (:reads-on-server? area)))
    (set! script-fn (:script area))
    (set! available-fn (:available? area))
    (set! read-fn (:read area))
    (set! write-fn (:write area))
    (set! watch-fn (:watch area)))

  Object
  (registry-key [_]
    (str (name kind) ":" id))

  (available? [_] (boolean (available-fn)))
  (get-val [_] (read-fn))
  (script [_ opts] (when (fn? script-fn) (script-fn opts)))

  (save! [this v]
    (if-not (write-fn v)
      false
      (let [rk (.registry-key this)
            ls (get @storage-listeners rk)]
        (doseq [l ls] (l v))
        true)))

  (set-val! [this v] (.save! this v))
  (remove! [this] (.save! this nil))

  (subscribe [this listener]
    (let [rk (.registry-key this)
          entry (fn [v] (listener v))
          _ (swap! storage-listeners update rk (fnil conj #{}) entry)
          unwatch (watch-fn (fn [] (listener (read-fn))))]
      (fn []
        (swap! storage-listeners
          (fn [m]
            (let [s (disj (get m rk #{}) entry)]
              (if (seq s) (assoc m rk s) (dissoc m rk)))))
        (when unwatch (unwatch))))))

(defn- create-area-storage [kind id]
  (let [kind-str (name kind)]
    (ValueStorage. kind id
      {:reads-on-server? false
       :script (fn [{:keys [attribute values]}]
                 (check-data-attr! attribute)
                 (str "(" seed-js ")("
                      (str/join "," (map js-literal [kind-str id attribute (vec values)]))
                      ")"))
       :available? (fn [] (can-write-area? (area-of kind)))
       :read (fn []
               (try
                 (when-let [^js a (area-of kind)]
                   (.getItem a id))
                 (catch :default _ nil)))
       :write (fn [v]
                (if-let [^js a (area-of kind)]
                  (try
                    (if (nil? v)
                      (.removeItem a id)
                      (.setItem a id (str v)))
                    true
                    (catch :default _ false))
                  false))
       :watch (fn [heard!]
                (if-not (browser?)
                  (fn [])
                  (dom/on js/window "storage"
                    (fn [^js ev]
                      (when (and (or (= (.-key ev) id) (nil? (.-key ev)))
                                 (identical? (.-storageArea ev) (area-of kind)))
                        (heard!)))
                    nil)))})))

(defn create-local-storage
  "Creates a cross-tab `ValueStorage` backed by `window.localStorage` under string `id`."
  [id]
  (create-area-storage :local id))

(defn create-session-storage
  "Creates a per-tab `ValueStorage` backed by `window.sessionStorage` under string `id`."
  [id]
  (create-area-storage :session id))

(defn create-cookie-storage
  "Creates a `ValueStorage` backed by browser cookies (or a server request `:cookie` header string).
   Options: `:cookie`, `:path` (default \"/\"), `:max-age` (default 31536000),
            `:same-site` (default \"lax\"), `:domain`, `:secure?`."
  ([id] (create-cookie-storage id nil))
  ([id {:keys [cookie path max-age same-site domain secure?] :as opts}]
   (let [encoded (js/encodeURIComponent id)]
     (ValueStorage. :cookie id
       {:reads-on-server? true
        :available? (fn [] (if (browser?) (cookies-enabled?) (some? cookie)))
        :read (fn []
                (if-not (browser?)
                  (parse-cookie-value cookie encoded)
                  (try
                    (parse-cookie-value (.-cookie js/document) encoded)
                    (catch :default _ nil))))
        :write (fn [v]
                 (if-not (cookies-enabled?)
                   false
                   (let [sec? (if (contains? (or opts {}) :secure?)
                                (boolean secure?)
                                (= "https:" (.-protocol js/location)))
                         parts (cond-> [(str encoded "=" (if (nil? v) "" (js/encodeURIComponent (str v))))
                                        (str "path=" (or path "/"))
                                        (str "max-age=" (if (nil? v) 0 (or max-age 31536000)))
                                        (str "samesite=" (or same-site "lax"))]
                                 (seq domain) (conj (str "domain=" domain))
                                 sec? (conj "secure"))]
                     (try
                       (set! (.-cookie js/document) (str/join "; " parts))
                       true
                       (catch :default _ false)))))
        :watch (fn [heard!]
                 (let [^js cs (when (browser?) (.-cookieStore js/window))]
                   (if-not cs
                     (fn [])
                     (dom/on cs "change"
                       (fn [^js ev]
                         (let [all (concat (js/Array.from (or (.-changed ev) #js []))
                                           (js/Array.from (or (.-deleted ev) #js [])))]
                           (when (some #(= (.-name ^js %) encoded) all)
                             (heard!))))
                       nil))))}))))

(defn storage-available? [^ValueStorage s] (.available? s))
(defn storage-get [^ValueStorage s] (.get-val s))
(defn storage-set! [^ValueStorage s v] (.set-val! s v))
(defn storage-remove! [^ValueStorage s] (.remove! s))
(defn storage-subscribe [^ValueStorage s listener] (.subscribe s listener))
(defn storage-script [^ValueStorage s opts] (.script s opts))

;; ============================================================================
;; 2. Typed Preference
;; ============================================================================

(defn follow-in-store!
  "Syncs a preference/scheme/pointer-kind source into `store` under `state-key` starting on a
   microtask (hydration-safe). Returns cleanup fn for slot `:bind`."
  [get-fn subscribe-fn st state-key]
  (let [stopped? (volatile! false)
        unsub-ref (volatile! nil)
        write! (fn []
                 (let [nxt (get-fn)]
                   (when (not= (get (store/store-get st) state-key) nxt)
                     (store/store-set! st {state-key nxt}))))]
    (js/queueMicrotask
      (fn []
        (when-not @stopped?
          (vreset! unsub-ref (subscribe-fn (fn [_] (write!))))
          (write!))))
    (fn []
      (vreset! stopped? true)
      (when-let [u @unsub-ref] (u)))))

(defprotocol IPreferenceMeta
  (-pref-meta [this]))

(defprotocol IPreferenceSet
  (-pref-set! [this v details]))

(modern/defclass Preference
  (field attribute)
  (field ^boolean global? false)
  (field values)
  (field default-value)
  (field storage)
  (field on-value-change-fn)
  (field initial-state)
  (field state)
  (field cur-value)
  (field synced ::unset)
  (field peeked ::unset)
  (field ^boolean changed? false)
  (field listeners)
  (field unwatch nil)
  (field watches {})

  (constructor [_ opts]
    (let [attr (:attribute opts)
          vals-vec (vec (:values opts))
          def-v (:default-value opts)
          stor (:storage opts)]
      (check-data-attr! attr)
      (when-not (some #(= % def-v) vals-vec)
        (throw (js/Error. (str "\"" def-v "\" isn't one of the preference's values."))))
      (let [init-synced (if (and stor (.-reads-on-server? ^ValueStorage stor))
                          (storage-get stor)
                          ::unset)
            start-v (if (and (not= init-synced ::unset)
                             (some? init-synced)
                             (some #(= % init-synced) vals-vec))
                      init-synced
                      def-v)
            init-st {:value start-v}]
        (set! attribute attr)
        (set! global? (boolean (:global? opts)))
        (set! values vals-vec)
        (set! default-value def-v)
        (set! storage stor)
        (set! on-value-change-fn (:on-value-change opts))
        (set! initial-state init-st)
        (set! state init-st)
        (set! cur-value start-v)
        (set! synced init-synced)
        (set! peeked ::unset)
        (set! changed? false)
        (set! listeners (js/Set.))
        (set! unwatch nil)
        (set! watches {}))))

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
    (doseq [[_ unsub-w] watches]
      (when unsub-w (unsub-w)))
    (set! watches {})
    (.clear listeners)
    (when unwatch
      (unwatch)
      (set! unwatch nil)))

  IPreferenceSet
  (-pref-set! [this v details]
    (.set-val! this v details))

  Object
  (valid? [_ v]
    (boolean (and (some? v) (some #(= % v) values))))

  (shown [this]
    (if (or (not= synced ::unset)
            changed?
            (nil? storage)
            (.-reads-on-server? ^ValueStorage storage))
      cur-value
      (do
        (when (= peeked ::unset)
          (set! peeked (storage-get storage)))
        (if (.valid? this peeked) peeked cur-value))))

  (get-state [this]
    (let [v (.shown this)]
      (when (not= (:value state) v)
        (set! state {:value v}))
      state))

  (set-val! [this next-v {:keys [reason event]}]
    (if (or (= next-v (.shown this)) (not (.valid? this next-v)))
      false
      (let [r (or reason :imperative)
            canceled? (volatile! false)
            src (store/resolve-source r (when event #(dom/source-of event)))
            details {:reason r
                     :event event
                     :source src
                     :cancel! #(vreset! canceled? true)
                     :canceled? #(deref canceled?)}]
        (when (fn? on-value-change-fn)
          (on-value-change-fn next-v details))
        (if @canceled?
          false
          (do
            (set! cur-value next-v)
            (set! changed? true)
            (when (and (not= r :restore)
                       (not= r :storage-sync)
                       storage
                       (storage-set! storage next-v))
              (set! synced next-v))
            (let [cur (.get-state this)]
              (doseq [l (js/Array.from listeners)]
                (l cur)))
            true)))))

  (subscribe [this listener]
    (let [entry (fn [st] (listener st))]
      (.add listeners entry)
      (when (and (= 1 (.-size listeners)) storage)
        (let [cur-stored (storage-get storage)]
          (when (not= cur-stored synced)
            (let [first? (= synced ::unset)]
              (set! synced cur-stored)
              (cond
                (.valid? this cur-stored)
                (.set-val! this cur-stored {:reason :restore})

                (not first?)
                (.set-val! this default-value {:reason :restore})))))
        (set! unwatch
          (storage-subscribe storage
            (fn [nxt]
              (set! synced nxt)
              (.set-val! this (if (.valid? this nxt) nxt default-value)
                {:reason :storage-sync})))))
      (fn []
        (when (and (.delete listeners entry) (zero? (.-size listeners)))
          (when unwatch
            (unwatch)
            (set! unwatch nil))))))

  (follow [this st state-key]
    (follow-in-store! #(.get-state this) #(.subscribe this %) st state-key))

  IPreferenceMeta
  (-pref-meta [_]
    {:attribute attribute
     :storage storage
     :global? global?
     :values values
     :default-value default-value}))

(defn create-preference
  "Creates a validated `Preference` store backed by optional `ValueStorage`.
   Options:
     :attribute       - `data-*` attribute name (e.g. \"data-density\")
     :values          - vector of allowed string values
     :default-value   - default value (must be in `:values`)
     :global?         - whether attribute applies to `<html>` (default false)
     :storage         - optional `ValueStorage`
     :on-value-change - optional cancelable `(fn [next-val details])`"
  [opts]
  (Preference. opts))

(defn pref-get [^Preference p] (.get-state p))
(defn pref-set!
  ([^Preference p v] (.set-val! p v nil))
  ([^Preference p v details] (.set-val! p v details)))
(defn pref-subscribe [^Preference p listener] (.subscribe p listener))
(defn pref-follow [^Preference p st state-key] (.follow p st state-key))

(defn preferences-script
  "Builds an inline `<script>` body that restores saved preference `data-*` attributes
   onto `<html>` or its parent element before first paint."
  [prefs]
  (let [rows (mapv (fn [p]
                     (let [{:keys [attribute storage global? values default-value]} (-pref-meta p)
                           ^ValueStorage stor storage]
                       (check-data-attr! attribute)
                       [(when stor (name (.-kind stor)))
                        (when stor (.-id stor))
                        attribute
                        (boolean global?)
                        values
                        default-value]))
                   prefs)]
    (str "(function(r,p){var t=document.currentScript,e=t&&t.parentElement;for(var j=0;j<p.length;j++){try{var x=p[j],s=x[0]?r(x[0],x[1]):null;if(x[4].indexOf(s)<0)s=x[5];var o=x[3]?document.documentElement:e;if(o)o.setAttribute(x[2],s)}catch(n){}}})("
         read-saved-js "," (js-literal rows) ")")))

;; ============================================================================
;; 3. Color Scheme
;; ============================================================================

(defonce ^:private color-scheme-media (js/WeakMap.))

(defn- shared-color-media [^js view]
  (when (and view (fn? (.-matchMedia view)))
    (or (.get color-scheme-media view)
        (let [^js q (.matchMedia view "(prefers-color-scheme: dark)")
              ls (js/Set.)
              entry {:query q
                     :supported? (not= "not all" (.-media q))
                     :listeners ls
                     :notify (fn [] (doseq [l (js/Array.from ls)] (l)))}]
          (.set color-scheme-media view entry)
          entry))))

(defn color-scheme-of
  "Parses a `Sec-CH-Prefers-Color-Scheme` header value into `\"light\"`, `\"dark\"`, or `\"unknown\"`."
  [hint]
  (let [cleaned (when (string? hint)
                  (-> hint str/trim (str/replace #"^\"(.*)\"$" "$1")))]
    (if (or (= cleaned "light") (= cleaned "dark"))
      cleaned
      "unknown")))

(modern/defclass ColorScheme
  (field ^Preference choice)
  (field attribute)
  (field ^boolean global? false)
  (field values)
  (field default-value)
  (field storage)
  (field initial-system)
  (field view-opt)
  (field on-system-change-fn)
  (field initial-state)
  (field state)
  (field listeners)
  (field last-system nil)
  (field unwatch-choice nil)
  (field on-system-cb nil)
  (field watches {})

  (constructor [this opts]
    (let [o (or opts {})
          init-sys (or (:initial o) "unknown")
          ^Preference ch (create-preference
                           {:values ["system" "light" "dark"]
                            :default-value (or (:default-value o) "system")
                            :attribute "data-color-scheme"
                            :global? (:global? o)
                            :storage (:storage o)
                            :on-value-change (:on-value-change o)})
          init-v (:value (.-initial-state ch))
          init-st {:value init-v
                   :system init-sys
                   :resolved (if (= init-v "system") init-sys init-v)}]
      (set! choice ch)
      (set! attribute (.-attribute ch))
      (set! global? (.-global? ch))
      (set! values (.-values ch))
      (set! default-value (.-default-value ch))
      (set! storage (.-storage ch))
      (set! initial-system init-sys)
      (set! view-opt (:view o))
      (set! on-system-change-fn (:on-system-value-change o))
      (set! initial-state init-st)
      (set! state init-st)
      (set! listeners (js/Set.))
      (set! last-system nil)
      (set! unwatch-choice nil)
      (set! watches {})
      (set! on-system-cb
        (fn []
          (let [sys (.system-now this)]
            (when (not= sys last-system)
              (set! last-system sys)
              (when (and (not= sys "unknown") (fn? on-system-change-fn))
                (on-system-change-fn sys))
              (.notify! this)))))))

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
  (-ref-destroy! [this]
    (doseq [[_ unsub-w] watches]
      (when unsub-w (unsub-w)))
    (set! watches {})
    (.clear listeners)
    (when unwatch-choice
      (unwatch-choice)
      (set! unwatch-choice nil))
    (when-let [sh (.shared this)]
      (when (and (.delete ^js (:listeners sh) on-system-cb)
                 (zero? (.-size ^js (:listeners sh))))
        (.removeEventListener ^js (:query sh) "change" (:notify sh))))
    (gp/-ref-destroy! choice))

  IPreferenceSet
  (-pref-set! [this v details]
    (.set-val! this v details))

  Object
  (shared [_]
    (shared-color-media (or view-opt (when (browser?) js/window))))

  (system-now [this]
    (let [sh (.shared this)]
      (if (and sh (:supported? sh))
        (if (.-matches ^js (:query sh)) "dark" "light")
        initial-system)))

  (get-state [this]
    (let [v (:value (pref-get choice))
          sys (.system-now this)]
      (when (or (not= (:value state) v) (not= (:system state) sys))
        (set! state {:value v
                     :system sys
                     :resolved (if (= v "system") sys v)}))
      state))

  (notify! [this]
    (let [nxt (.get-state this)]
      (doseq [l (js/Array.from listeners)]
        (l nxt))))

  (set-val! [_ v details]
    (pref-set! choice v details))

  (subscribe [this listener]
    (let [entry (fn [st] (listener st))
          sh (.shared this)]
      (.add listeners entry)
      (when (= 1 (.-size listeners))
        (when (and sh (:supported? sh))
          (set! last-system (.system-now this))
          (when (zero? (.-size ^js (:listeners sh)))
            (.addEventListener ^js (:query sh) "change" (:notify sh)))
          (.add ^js (:listeners sh) on-system-cb))
        (set! unwatch-choice (pref-subscribe choice (fn [_] (.notify! this)))))
      (fn []
        (when (and (.delete listeners entry) (zero? (.-size listeners)))
          (when unwatch-choice
            (unwatch-choice)
            (set! unwatch-choice nil))
          (when (and sh (.delete ^js (:listeners sh) on-system-cb)
                     (zero? (.-size ^js (:listeners sh))))
            (.removeEventListener ^js (:query sh) "change" (:notify sh)))))))

  (follow [this st state-key]
    (follow-in-store! #(.get-state this) #(.subscribe this %) st state-key))

  IPreferenceMeta
  (-pref-meta [_]
    {:attribute attribute
     :storage storage
     :global? global?
     :values values
     :default-value default-value}))

(defn create-color-scheme
  "Creates a `ColorScheme` preference managing `\"system\"` | `\"light\"` | `\"dark\"` alongside
   live `(prefers-color-scheme: dark)` media queries.
   State map: `{:value \"system\"|\"light\"|\"dark\" :system \"light\"|\"dark\"|\"unknown\" :resolved ...}`."
  ([] (create-color-scheme nil))
  ([opts] (ColorScheme. opts)))

(defn color-scheme-get [^ColorScheme cs] (.get-state cs))
(defn color-scheme-set!
  ([^ColorScheme cs v] (.set-val! cs v nil))
  ([^ColorScheme cs v details] (.set-val! cs v details)))
(defn color-scheme-subscribe [^ColorScheme cs listener] (.subscribe cs listener))
(defn color-scheme-follow [^ColorScheme cs st state-key] (.follow cs st state-key))

;; ============================================================================
;; 4. Pointer Kind
;; ============================================================================

(def ^:private pointer-features
  {:pointer-fine "(pointer: fine)"
   :pointer-coarse "(pointer: coarse)"
   :pointer-none "(pointer: none)"
   :hover "(hover: hover)"
   :hover-none "(hover: none)"
   :any-fine "(any-pointer: fine)"
   :any-coarse "(any-pointer: coarse)"
   :any-none "(any-pointer: none)"
   :any-hover "(any-hover: hover)"
   :any-hover-none "(any-hover: none)"})

(defonce ^:private pointer-media (js/WeakMap.))

(defn- shared-pointer-media [^js view]
  (when (and view (fn? (.-matchMedia view)))
    (or (.get pointer-media view)
        (let [qs (reduce-kv (fn [acc k mq] (assoc acc k (.matchMedia view mq))) {} pointer-features)
              ls (js/Set.)
              entry {:queries qs
                     :listeners ls
                     :notify (fn [] (doseq [l (js/Array.from ls)] (l)))}]
          (.set pointer-media view entry)
          entry))))

(defn- read-pointer-state [{:keys [queries]}]
  (let [prec (fn [f c n]
               (cond
                 (.-matches ^js f) :fine
                 (.-matches ^js c) :coarse
                 (.-matches ^js n) :none
                 :else :unknown))
        hov (fn [h n]
              (cond
                (.-matches ^js h) :hover
                (.-matches ^js n) :none
                :else :unknown))]
    {:pointer (prec (:pointer-fine queries) (:pointer-coarse queries) (:pointer-none queries))
     :hover (hov (:hover queries) (:hover-none queries))
     :any-pointer (prec (:any-fine queries) (:any-coarse queries) (:any-none queries))
     :any-hover (hov (:any-hover queries) (:any-hover-none queries))}))

(defn pointer-kind-of
  "Guesses `{:pointer :hover}` from a `Sec-CH-UA-Mobile` header (`\"?1\"` or `\"?0\"`)."
  [mobile-hint]
  (case (when (string? mobile-hint) (str/trim mobile-hint))
    "?1" {:pointer :coarse :hover :none}
    "?0" {:pointer :fine :hover :hover}
    {}))

(modern/defclass PointerKind
  (field initial-state)
  (field state)
  (field view-opt)
  (field listeners)
  (field notify-cb nil)
  (field watches {})

  (constructor [this opts]
    (let [o (or opts {})
          init-st (merge {:pointer :unknown
                          :hover :unknown
                          :any-pointer :unknown
                          :any-hover :unknown}
                         (:initial o))]
      (set! initial-state init-st)
      (set! state init-st)
      (set! view-opt (:view o))
      (set! listeners (js/Set.))
      (set! watches {})
      (set! notify-cb
        (fn []
          (let [nxt (.get-state this)]
            (doseq [l (js/Array.from listeners)]
              (l nxt)))))))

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
  (-ref-destroy! [this]
    (doseq [[_ unsub-w] watches]
      (when unsub-w (unsub-w)))
    (set! watches {})
    (.clear listeners)
    (when-let [sh (.shared this)]
      (when (and (.delete ^js (:listeners sh) notify-cb)
                 (zero? (.-size ^js (:listeners sh))))
        (doseq [^js q (vals (:queries sh))]
          (.removeEventListener q "change" (:notify sh))))))

  Object
  (shared [_]
    (shared-pointer-media (or view-opt (when (browser?) js/window))))

  (get-state [this]
    (if-let [sh (.shared this)]
      (let [nxt (read-pointer-state sh)]
        (when (not= nxt state)
          (set! state nxt))
        state)
      state))

  (subscribe [this listener]
    (let [entry (fn [st] (listener st))
          sh (.shared this)]
      (.add listeners entry)
      (when (and (= 1 (.-size listeners)) sh)
        (when (zero? (.-size ^js (:listeners sh)))
          (doseq [^js q (vals (:queries sh))]
            (.addEventListener q "change" (:notify sh))))
        (.add ^js (:listeners sh) notify-cb))
      (fn []
        (when (and (.delete listeners entry) (zero? (.-size listeners)))
          (when (and sh (.delete ^js (:listeners sh) notify-cb)
                     (zero? (.-size ^js (:listeners sh))))
            (doseq [^js q (vals (:queries sh))]
              (.removeEventListener q "change" (:notify sh))))))))

  (follow [this st state-key]
    (follow-in-store! #(.get-state this) #(.subscribe this %) st state-key)))

(defn create-pointer-kind
  "Creates a `PointerKind` watcher reporting `{:pointer :hover :any-pointer :any-hover}`."
  ([] (create-pointer-kind nil))
  ([opts] (PointerKind. opts)))

(defn pointer-kind-get [^PointerKind pk] (.get-state pk))
(defn pointer-kind-subscribe [^PointerKind pk listener] (.subscribe pk listener))
(defn pointer-kind-follow [^PointerKind pk st state-key] (.follow pk st state-key))

(defn get-pref
  "Returns the preference (`Preference`, `ColorScheme`, or `PointerKind`) registered under
   `pref-key` on `target` (`env`, `fx-env`, `rt-ref`, or runtime keyword), or `nil` if not found."
  [target pref-key]
  (when-let [rt-ref (rt/find-rt-ref target)]
    (get-in @rt-ref [::prefs pref-key])))

(defn- resolve-pref! [target pref-key]
  (or (get-pref target pref-key)
      (throw (ex-info (str "preference " pref-key " not found; call (prefs/init! rt-ref " pref-key " ...) during app init")
               {:target target :pref-key pref-key}))))

(defn- set-instance-val! [pref v details]
  (when-not (satisfies? IPreferenceSet pref)
    (throw (ex-info "preference does not support setting values" {:pref pref :value v})))
  (-pref-set! pref v details))

(defn- cycle-instance-val! [pref details]
  (when-not (and (satisfies? IPreferenceMeta pref) (satisfies? IPreferenceSet pref))
    (throw (ex-info "preference does not support cycling values" {:pref pref})))
  (let [{:keys [values]} (-pref-meta pref)]
    (when (seq values)
      (let [cur (:value @pref)
            idx (or (first (keep-indexed (fn [i v] (when (= v cur) i)) values)) -1)
            next-v (nth values (mod (inc idx) (count values)))]
        (when (-pref-set! pref next-v details)
          next-v)))))

(defn- fx-handler [{::sg/keys [runtime-ref]} [action pref-key arg1 arg2]]
  (when-let [pref (get-pref runtime-ref pref-key)]
    (case action
      :set (set-instance-val! pref arg1 arg2)
      :cycle (cycle-instance-val! pref arg1))))

(defn init!
  "Registers a `Preference`, `ColorScheme`, or `PointerKind` (or 0-arg factory fn) on `rt-ref`
   under `pref-key` and registers `::fx` so `deftx` handlers can thread `(prefs/set-pref! ...)`
   and `(prefs/cycle-pref! ...)`.
   Idempotent on hot-reload: preserves an existing instance for `pref-key`. Returns `rt-ref`."
  [rt-ref pref-key pref-or-fn]
  {:pre [(keyword? pref-key)]}
  (let [rt-ref (sg/get-runtime rt-ref)]
    (when-not (get-in @rt-ref [::prefs pref-key])
      (let [pref (if (fn? pref-or-fn) (pref-or-fn) pref-or-fn)]
        (swap! rt-ref
          (fn [rt]
            (if (get-in rt [::prefs pref-key])
              rt
              (assoc-in rt [::prefs pref-key] pref))))))
    (sg/reg-fx rt-ref ::fx fx-handler)
    rt-ref))

(defn watch
  "Reactive bind helper for `(bind theme (prefs/watch ::theme))` or
   `(bind resolved (prefs/watch ::theme [:resolved]))` inside a `defc`.
   Resolves `pref-key` from `rt-ref` in component `env` (installed by `prefs/init!`)
   and watches it via `sg/watch`."
  ([pref-key]
   (watch pref-key identity))
  ([pref-key path-or-fn]
   (when-not rt/*env*
     (throw (ex-info "prefs/watch can only be used in component bind" {:pref-key pref-key})))
   (sg/watch (resolve-pref! rt/*env* pref-key) path-or-fn)))

(defn set-pref!
  "Sets preference `pref-key` to `v` on the resolved runtime, or queues `::fx` and returns
   `tx-env` when given a `tx-env`."
  ([target pref-key v] (set-pref! target pref-key v nil))
  ([target pref-key v details]
   (if (rt/tx-env? target)
     (sg/queue-fx target ::fx [:set pref-key v details])
     (set-instance-val! (resolve-pref! target pref-key) v details))))

(defn cycle-pref!
  "Cycles preference `pref-key` to its next allowed value on the resolved runtime, or queues
   `::fx` and returns `tx-env` when given a `tx-env`."
  ([target pref-key] (cycle-pref! target pref-key nil))
  ([target pref-key details]
   (if (rt/tx-env? target)
     (sg/queue-fx target ::fx [:cycle pref-key details])
     (cycle-instance-val! (resolve-pref! target pref-key) details))))
