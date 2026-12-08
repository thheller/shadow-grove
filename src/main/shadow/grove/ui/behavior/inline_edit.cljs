(ns shadow.grove.ui.behavior.inline-edit
  "In-place text editing behavior for tables, grids, and renameable items (Enter/F2/type/
   double-click to edit, Enter/Tab to commit, Escape to cancel, automatic focus restoration).

   Factory & helpers (`InlineEdit`):
   - `(create-inline-edit ctx opts)`:
       :key       - state key storing currently edited id or nil (default :editing)
       :value     - (fn [id] string) current committed text for id
       :commit    - (fn [id text {:keys [reason event]}] bool) returning false keeps open
       :disabled? - optional (fn [id] bool)
   - `edit-id` [ie state], `edit-start!` ([ie id] / [ie id details]),
     `edit-keydown!` [ie event id], `edit-dblclick!` [ie event id],
     `edit-bind-input` [ie el], `edit-input-keydown!` [ie event],
     `edit-end!` ([ie] / [ie reason] / [ie reason event]), `edit-cancel!` [ie].

   Usage:
     (store/define-primitive
       {:name :editable :state (fn [_] {:editing nil})
        :api (fn [ctx] (inline-edit/create-inline-edit ctx {:value get-name :commit save-name!}))
        :slots {:item {:on {:keydown (fn [e {:keys [api key]}] (inline-edit/edit-keydown! api e key))
                            :dblclick (fn [e {:keys [api key]}] (inline-edit/edit-dblclick! api e key))}}
                :input {:bind (fn [el {:keys [api]}] (inline-edit/edit-bind-input api el))
                        :on {:keydown (fn [e {:keys [api]}] (inline-edit/edit-input-keydown! api e))
                             :blur (fn [e {:keys [api]}] (inline-edit/edit-end! api :focus-out e))}}}})"
  (:require
    [shadow.cljs.modern :as modern]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.store :as store]))

(modern/defclass InlineEdit
  (field store)
  (field state-key)
  (field value-fn)
  (field commit-fn)
  (field disabled-fn)
  (field input-el nil)
  (field origin-el nil)
  (field input-holder nil)
  (field start-info {:text "" :typed? false})

  (constructor [_ ctx opts]
    (set! store (:store ctx))
    (set! state-key (or (:key opts) :editing))
    (set! value-fn (:value opts))
    (set! commit-fn (:commit opts))
    (set! disabled-fn (:disabled? opts))
    (set! input-el nil)
    (set! origin-el nil)
    (set! input-holder nil)
    (set! start-info {:text "" :typed? false}))

  Object
  (current [_]
    (get (store/store-get store) state-key))

  (finish! [_ refocus?]
    (store/store-set! store {state-key nil})
    (let [targets [origin-el input-holder]]
      (set! origin-el nil)
      (set! input-holder nil)
      (set! input-el nil)
      (when refocus?
        (js/queueMicrotask
          (fn []
            (when-let [^js back (some #(when (and % (.-isConnected ^js %)) %) targets)]
              (let [^js doc (.-ownerDocument back)
                    ^js active (when doc (.-activeElement doc))]
                (when (or (nil? active)
                          (identical? active (.-body doc))
                          (not (.-isConnected active)))
                  (.focus back)))))))))

  (editing [_ state]
    (get state state-key))

  (start! [this id details]
    (if (or (and (fn? disabled-fn) (disabled-fn id))
            (= (.current this) id))
      false
      (let [^js act (dom/active-element)
            has-text? (contains? (or details {}) :text)]
        (set! origin-el (when (and act (instance? js/HTMLElement act)) act))
        (set! start-info (if has-text?
                           {:text (str (:text details)) :typed? true}
                           {:text (str (or (value-fn id) "")) :typed? false}))
        (store/store-set! store {state-key id})
        true)))

  (keydown! [this ^js event id]
    (if (or (.-defaultPrevented event)
            (some? (.current this))
            (.-ctrlKey event)
            (.-metaKey event)
            (.-altKey event))
      false
      (let [k (.-key event)]
        (cond
          (or (= k "Enter") (= k "F2"))
          (do
            (.preventDefault event)
            (.start! this id {:reason :edit-key :event event}))

          (and (= 1 (count k)) (not= k " "))
          (do
            (.preventDefault event)
            (.start! this id {:reason :type :event event :text k}))

          :else false))))

  (dblclick! [this ^js event id]
    (.start! this id {:reason :double-click :event event}))

  (bind-input [_ ^js el]
    (set! input-el el)
    (set! input-holder (when-let [^js pe (.-parentElement el)]
                         (.closest pe dom/tabbable-selector)))
    (set! (.-value el) (:text start-info))
    (.focus el)
    (if (:typed? start-info)
      (when (fn? (.-setSelectionRange el))
        (let [len (.-length (.-value el))]
          (.setSelectionRange el len len)))
      (when (fn? (.-select el))
        (.select el)))
    (fn []
      (when (identical? input-el el)
        (set! input-el nil))))

  (input-keydown! [this ^js event]
    (if (dom/is-composing? event)
      false
      (let [k (.-key event)]
        (cond
          (and (= k "Enter")
               (not (and (instance? js/HTMLTextAreaElement (.-target event))
                         (.-shiftKey event))))
          (do
            (.preventDefault event)
            (.end! this :enter-key event))

          (= k "Escape")
          (do
            (.preventDefault event)
            (.stopPropagation event)
            (.cancel! this)
            true)

          (= k "Tab")
          (do
            (.preventDefault event)
            (.end! this :tab-key event))

          :else false))))

  (end! [this reason event]
    (if-let [id (.current this)]
      (let [r (or reason :imperative)
            txt (if input-el (.-value ^js input-el) (:text start-info))
            saved? (or (= txt (value-fn id))
                       (boolean (commit-fn id txt {:reason r :event event})))]
        (if-not saved?
          (do
            (when (and (not= r :focus-out) input-el)
              (.focus ^js input-el))
            false)
          (do
            (.finish! this (not= r :focus-out))
            true)))
      false))

  (cancel! [this]
    (when (some? (.current this))
      (.finish! this true))))

(defn create-inline-edit
  "Creates an `InlineEdit` controller managing in-place editing, commit, cancel, and focus return.
   Options:
     :key       - state key storing currently edited id or nil (default :editing)
     :value     - (fn [id] string) current committed text for `id`
     :commit    - (fn [id text {:keys [reason event]}] bool) returning false keeps editor open
     :disabled? - optional (fn [id] bool)"
  [ctx opts]
  (InlineEdit. ctx opts))

(defn edit-id [^InlineEdit ie state] (.editing ie state))
(defn edit-start!
  ([^InlineEdit ie id] (.start! ie id nil))
  ([^InlineEdit ie id details] (.start! ie id details)))
(defn edit-keydown! [^InlineEdit ie event id] (.keydown! ie event id))
(defn edit-dblclick! [^InlineEdit ie event id] (.dblclick! ie event id))
(defn edit-bind-input [^InlineEdit ie el] (.bind-input ie el))
(defn edit-input-keydown! [^InlineEdit ie event] (.input-keydown! ie event))
(defn edit-end!
  ([^InlineEdit ie] (.end! ie :imperative nil))
  ([^InlineEdit ie reason] (.end! ie reason nil))
  ([^InlineEdit ie reason event] (.end! ie reason event)))
(defn edit-cancel! [^InlineEdit ie] (.cancel! ie))
