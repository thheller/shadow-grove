(ns shadow.grove.ui.behavior.undo
  "Snapshot undo/redo stack with optional time-windowed edit grouping.
   Pure CLJS — runs in both Node and browser environments.

   Public API:
     (create-undo-stack initial & [opts]) -> UndoStack (implements `p/IUndoStack`)
       opts: map `{:limit 100 :group-delay 500}` or zero-arg fn returning that map
     Protocol methods (`shadow.grove.ui.protocols`):
       (p/-undo-record! s state {:keys [group time]}) (p/-undo-seal! s)
       (p/-undo! s) (p/-redo! s) (p/-can-undo? s) (p/-can-redo? s)
       (p/-undo-map! s f) (p/-undo-reset! s state)
     Wrapper fns:
       (record! s state & [opts]) (seal! s) (undo! s) (redo! s)
       (can-undo? s) (can-redo? s) (map-entries! s f) (reset! s state)

   Usage (standalone or inside `store/define-primitive`):
     :api (fn [ctx] (undo/create-undo-stack (:value (store/store-get (:store ctx)))))
     :slots {:undo-btn {:press (fn [{:keys [api store]} _]
                                 (when-let [prev (p/-undo! api)]
                                   (store/store-set! store {:value prev})))}}"
  (:refer-clojure :exclude [reset!])
  (:require
    [shadow.cljs.modern :as modern]
    [shadow.grove.ui.protocols :as p]))

(modern/defclass UndoStack
  (field entries)
  (field ^number index 0)
  (field open-group nil)
  (field opts-source)

  (constructor [_ initial opts]
    (set! entries [initial])
    (set! index 0)
    (set! open-group nil)
    (set! opts-source opts))

  Object
  (settings [_]
    (or (if (fn? opts-source) (opts-source) opts-source) {}))

  p/IUndoStack
  (-undo-record! [this state {:keys [group time]}]
    (let [{:keys [limit group-delay]
           :or {limit 100 group-delay 500}} (.settings this)
          now (if (number? time) time (js/Date.now))
          trimmed (subvec entries 0 (inc index))
          joins? (and (some? group)
                      (some? open-group)
                      (= (:group open-group) group)
                      (< (- now (:time open-group)) group-delay))]
      (if joins?
        (set! entries (assoc trimmed index state))
        (let [pushed (conj trimmed state)
              capped (if (> (count pushed) (inc limit))
                       (subvec pushed (- (count pushed) (inc limit)))
                       pushed)]
          (set! entries capped)
          (set! index (dec (count capped)))))
      (set! open-group (when (some? group) {:group group :time now}))))

  (-undo-seal! [_]
    (set! open-group nil))

  (-undo! [_]
    (set! open-group nil)
    (when (pos? index)
      (set! index (dec index))
      (nth entries index)))

  (-redo! [_]
    (set! open-group nil)
    (when (< index (dec (count entries)))
      (set! index (inc index))
      (nth entries index)))

  (-can-undo? [_]
    (pos? index))

  (-can-redo? [_]
    (< index (dec (count entries))))

  (-undo-map! [_ f]
    (set! entries (mapv f entries)))

  (-undo-reset! [_ state]
    (set! entries [state])
    (set! index 0)
    (set! open-group nil)))

(defn create-undo-stack
  "Creates an `UndoStack` implementing `p/IUndoStack`.
   `opts` may be a map `{:limit 100 :group-delay 500}` or a zero-arg fn returning that map."
  ([initial] (create-undo-stack initial nil))
  ([initial opts] (UndoStack. initial opts)))

(defn record!
  "Records `state` after an edit. Edits with the same `:group` within `:group-delay` ms
   coalesce into the current entry."
  ([stack state] (p/-undo-record! stack state nil))
  ([stack state opts] (p/-undo-record! stack state opts)))

(defn seal!
  "Closes the active edit group so the next `record!` starts a fresh entry."
  [stack]
  (p/-undo-seal! stack))

(defn undo!
  "Steps back one entry and returns it, or `nil` when already at the initial entry."
  [stack]
  (p/-undo! stack))

(defn redo!
  "Steps forward one entry and returns it, or `nil` when already at the latest entry."
  [stack]
  (p/-redo! stack))

(defn can-undo? [stack] (p/-can-undo? stack))
(defn can-redo? [stack] (p/-can-redo? stack))
(defn map-entries! [stack f] (p/-undo-map! stack f))
(defn reset! [stack state] (p/-undo-reset! stack state))
