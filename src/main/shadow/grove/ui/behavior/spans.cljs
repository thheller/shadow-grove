(ns shadow.grove.ui.behavior.spans
  "Calendar/timeline/Gantt span drawing, moving, edge resizing, overlap lane stacking,
   and cross-track keyboard/pointer editing.

   Public API:
     Pure math: (stack-spans spans) (span-free? spans span) (spans-message ctx)
     Controller: (create-spans ctx opts) -> SpansBehavior
       opts: :key (:spans), :draft (:spans-draft), :set, :create, :min (0), :max (100),
             :step (1), :min-size (step), :max-size, :size, :axis (:y | :x), :tracks,
             :overlap? (true), :disabled?, :label, :message, :auto-scroll
     (spans-bind-track s el tk) (spans-bind-span s el id)
     (spans-all s st) (spans-on s st tk) (spans-action s st id)
     (spans-style s sp & [lane-info]) (spans-attrs s st id) (spans-value-at s tk x y)
     (spans-track-pointerdown! s ev tk) (spans-span-pointerdown! s ev id) (spans-keydown! s ev id)
     (spans-update! s id patch) (spans-remove! s id) (spans-cancel! s)

   Usage in `store/define-primitive`:
     :live #{:spans-draft}
     :api (fn [ctx] (spans/create-spans ctx {:key :spans :set #(...)}))
     :slots {:track {:bind (fn [el {:keys [api key]}] (spans/spans-bind-track api el key))
                     :on {:pointerdown (fn [ev {:keys [api key]}] (spans/spans-track-pointerdown! api ev key))}}
             :span  {:attrs (fn [st {:keys [api key]}] (spans/spans-attrs api st key))
                     :bind (fn [el {:keys [api key]}] (spans/spans-bind-span api el key))}}"
  (:require
    [shadow.cljs.modern :as modern]
    [shadow.grove.ui.behavior.dnd :as dnd]
    [shadow.grove.ui.behavior.focus :as focus]
    [shadow.grove.ui.behavior.pointer :as pointer]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.math :as math]
    [shadow.grove.ui.store :as store]))

;; ============================================================================
;; 1. Pure Span Stacking & Overlap Math (Node- & Browser-Testable)
;; ============================================================================

(defn spans-message
  "Default screen-reader announcement for span events (`:draw`, `:delete`, `:cancel`, `:move`, `:resize`)."
  [{:keys [type label]}]
  (case type
    :draw (str "Added " label ".")
    :delete (str "Deleted " label ".")
    :cancel (str "Put back " label ".")
    (str label ".")))

(defn span-free?
  "True when `span` (`{:id :track :start :end}`) does not overlap any other span on the same `:track`."
  [spans span]
  (every?
    (fn [other]
      (or (= (:id other) (:id span))
          (not= (:track other) (:track span))
          (<= (:end other) (:start span))
          (>= (:start other) (:end span))))
    spans))

(defn stack-spans
  "Assigns non-overlapping parallel lanes to spans on each `:track`.
   Returns a map `{span-id -> {:lane 0-based-idx :lanes total-in-overlap-cluster}}`."
  [spans]
  (let [by-track (group-by :track spans)]
    (reduce-kv
      (fn [result _ track-spans]
        (let [sorted (sort (fn [a b]
                             (let [c (compare (:start a) (:start b))]
                               (if (zero? c) (compare (:end b) (:end a)) c)))
                           track-spans)
              close-cluster (fn [res grp lane-cnt]
                              (reduce (fn [r sp] (assoc-in r [(:id sp) :lanes] lane-cnt))
                                      res grp))
              {:keys [res grp lanes]}
              (reduce
                (fn [{:keys [res grp lanes grp-end]} sp]
                  (let [[res1 grp1 lanes1] (if (>= (:start sp) grp-end)
                                             [(close-cluster res grp (count lanes)) [] []]
                                             [res grp lanes])
                        lane-idx (loop [i 0]
                                   (cond
                                     (= i (count lanes1)) -1
                                     (<= (nth lanes1 i) (:start sp)) i
                                     :else (recur (inc i))))
                        [lane lanes2] (if (= lane-idx -1)
                                        [(count lanes1) (conj lanes1 (:end sp))]
                                        [lane-idx (assoc lanes1 lane-idx (:end sp))])
                        next-end (if (= grp-end (- js/Infinity))
                                   (:end sp)
                                   (max grp-end (:end sp)))]
                    {:res (assoc res1 (:id sp) {:lane lane :lanes 0})
                     :grp (conj grp1 sp)
                     :lanes lanes2
                     :grp-end next-end}))
                {:res result :grp [] :lanes [] :grp-end (- js/Infinity)}
                sorted)]
          (close-cluster res grp (count lanes))))
      {}
      by-track)))

;; ============================================================================
;; 2. Spans Controller
;; ============================================================================

(defn- replace-span [spans sp]
  (let [id (:id sp)]
    (if (some #(= (:id %) id) spans)
      (mapv #(if (= (:id %) id) sp %) spans)
      (conj (vec spans) sp))))

(defn- find-span [spans id]
  (some #(when (= (:id %) id) %) spans))

(modern/defclass SpansBehavior
  (field store)
  (field value-key)
  (field draft-key)
  (field set-fn)
  (field create-fn)
  (field min-fn)
  (field max-fn)
  (field step-fn)
  (field env)
  (field min-size-fn)
  (field max-size-fn)
  (field size-fn)
  (field axis)
  (field tracks-fn)
  (field overlap?)
  (field disabled-fn)
  (field label-fn)
  (field message-fn)
  (field auto-scroll-opt)
  (field track-els)
  (field span-els)
  (field ^boolean held? false)
  (field ^boolean moved? false)
  (field ^pointer/DragSession drags)

  (constructor [this ctx opts]
    (let [st (:store ctx)
          vk (or (:key opts) :spans)
          dk (or (:draft opts) :spans-draft)]
      (set! env (:env ctx))
      (set! store st)
      (set! value-key vk)
      (set! draft-key dk)
      (set! set-fn (:set opts))
      (set! create-fn (:create opts))
      (set! min-fn (:min opts))
      (set! max-fn (:max opts))
      (set! step-fn (:step opts))
      (set! min-size-fn (:min-size opts))
      (set! max-size-fn (:max-size opts))
      (set! size-fn (:size opts))
      (set! axis (or (:axis opts) :y))
      (set! tracks-fn (:tracks opts))
      (set! overlap? (if (contains? opts :overlap?) (boolean (:overlap? opts)) true))
      (set! disabled-fn (:disabled? opts))
      (set! label-fn (:label opts))
      (set! message-fn (:message opts))
      (set! auto-scroll-opt (:auto-scroll opts))
      (set! track-els {})
      (set! span-els {})
      (set! held? false)
      (set! moved? false)
      (set! drags (pointer/create-drag-session (:on-destroy ctx)))
      (let [unsub (store/derive-state! st
                    (fn [s]
                      (let [cur (get s dk)
                            now (get s vk)]
                        (when (and cur held?)
                          (cond
                            (and (not= (:action cur) :draw)
                                 (not (find-span now (:id cur))))
                            {dk nil}

                            :else
                            (let [sp (when moved? (find-span (:spans cur) (:id cur)))
                                  sps (if sp (replace-span now sp) now)]
                              (cond
                                (and sp (not (.allowed? this sps sp))) {dk nil}
                                (= sps (:spans cur)) nil
                                :else {dk (assoc cur :spans sps)})))))))]
        (when-let [on-destroy (:on-destroy ctx)]
          (on-destroy unsub)))))

  Object
  (value [_] (or (get (store/store-get store) value-key) []))
  (draft [_] (get (store/store-get store) draft-key))
  (set-draft! [_ d] (store/store-set! store {draft-key d}))
  (min-val [_] (double (if (fn? min-fn) (min-fn) 0.0)))
  (max-val [_] (double (if (fn? max-fn) (max-fn) 100.0)))
  (step-val [_] (double (if (fn? step-fn) (step-fn) 1.0)))
  (min-size [this]
    (let [s (.step-val this)]
      (max (double (if (fn? min-size-fn) (min-size-fn) s)) s)))

  (snap-val [this n round-fn]
    (math/on-grid n (.min-val this) (.step-val this) (or round-fn js/Math.round)))

  (fit-span [this sp keep]
    (let [lo (.min-val this)
          hi (.max-val this)
          longest (double (if (fn? max-size-fn) (max-size-fn) (- hi lo)))
          ms (.min-size this)
          s0 (double (:start sp))
          e0 (double (:end sp))]
      (case keep
        :size (let [sz (- e0 s0)
                    s1 (min (max s0 lo) (- hi sz))]
                (assoc sp :start s1 :end (+ s1 sz)))
        :start (assoc sp :end (min hi (+ s0 longest) (max e0 (+ s0 ms))))
        (assoc sp :start (max lo (- e0 longest) (min s0 (- e0 ms)))))))

  (label-of [_ sp]
    (if (fn? label-fn)
      (label-fn sp)
      (str (if (keyword? (:track sp)) (name (:track sp)) (:track sp))
           ", " (:start sp) " to " (:end sp))))

  (say! [this type sp]
    (dom/announce! env ((or message-fn spans-message) {:type type :span sp :label (.label-of this sp)})))

  (track-order [_]
    (if (fn? tracks-fn)
      (vec (tracks-fn))
      (let [entries (reduce-kv
                      (fn [acc tk ^js el]
                        (if (and el (.-isConnected el))
                          (conj acc {:track tk :el el})
                          acc))
                      []
                      track-els)]
        (mapv :track (dom/in-document-order entries)))))

  (raw-value-at [this tk x y]
    (if-let [^js el (get track-els tk)]
      (let [^js r (.getBoundingClientRect el)
            f0 (if (= axis :y)
                 (if (pos? (.-height r)) (/ (- (double y) (.-top r)) (.-height r)) 0.0)
                 (if (pos? (.-width r)) (/ (- (double x) (.-left r)) (.-width r)) 0.0))
            f (if (and (= axis :x) (dom/is-rtl? el)) (- 1.0 f0) f0)
            lo (.min-val this)
            hi (.max-val this)]
        (+ lo (* (math/clamp f 0.0 1.0) (- hi lo))))
      (.min-val this)))

  (track-at [_ x y]
    (:track
      (reduce-kv
        (fn [best tk ^js el]
          (if (and el (.-isConnected el))
            (let [^js r (.getBoundingClientRect el)
                  [at from to] (if (= axis :y)
                                 [(double x) (.-left r) (.-right r)]
                                 [(double y) (.-top r) (.-bottom r)])
                  dist (cond (< at from) (- from at) (> at to) (- at to) :else 0.0)]
              (if (or (nil? best) (< dist (:dist best)))
                {:track tk :dist dist}
                best))
            best))
        nil
        track-els)))

  (allowed? [_ sps sp]
    (or overlap? (span-free? sps sp)))

  (commit-spans! [this next-spans details]
    (let [sp (or (find-span next-spans (:id details))
                 (find-span (.value this) (:id details)))]
      (if-not (set-fn next-spans details)
        false
        (do
          (when sp (.say! this (:action details) sp))
          true))))

  (start-drag! [this ^js el ^js event id action next-fn on-click]
    (let [before (.value this)
          dragging? (volatile! false)
          last-ev (volatile! nil)
          pt (volatile! {:x (.-clientX event) :y (.-clientY event)})
          update! (fn []
                    (let [{:keys [x y]} @pt
                          sp (next-fn x y)
                          cur (.draft this)]
                      (when (and sp cur)
                        (let [sps (replace-span (:spans cur) sp)]
                          (when (.allowed? this sps sp)
                            (set! moved? true)
                            (.set-draft! this {:id id :action action :spans sps}))))))
          scroller (when (not= auto-scroll-opt false)
                     (dnd/create-auto-scroll
                       (merge (when (map? auto-scroll-opt) auto-scroll-opt)
                              {:ignore #(get span-els id)
                               :on-scroll update!})))]
      (.start! drags el event
        {:threshold pointer/drag-threshold
         :cancel-on-escape? true
         :on-start (fn [_]
                     (if (.draft this)
                       false
                       (do
                         (vreset! dragging? true)
                         (set! held? true)
                         (set! moved? false)
                         (.set-draft! this {:id id :action action :spans (.value this)})
                         true)))
         :on-move (fn [{:keys [x y ^js event]}]
                    (.preventDefault event)
                    (vreset! last-ev event)
                    (vreset! pt {:x x :y y})
                    (when scroller (dnd/auto-scroll-update! scroller x y))
                    (update!))
         :on-end (fn [end-ev canceled?]
                   (let [was-drag? @dragging?]
                     (when scroller (dnd/auto-scroll-stop! scroller))
                     (vreset! dragging? false)
                     (set! held? false)
                     (if-not was-drag?
                       (when (and (not canceled?) (fn? on-click)) (on-click))
                       (let [cur (.draft this)]
                         (when (and canceled? (not= action :draw))
                           (when-let [sp (find-span before id)]
                             (.say! this :cancel sp)))
                         (if (or (nil? cur) canceled? (not moved?))
                           (.set-draft! this nil)
                           (let [base (.value this)]
                             (if-not (.commit-spans! this (:spans cur)
                                       {:reason :drag :event (or @last-ev end-ev) :id id :action action})
                               (.set-draft! this nil)
                               (store/settle-draft store #(.value this) base
                                 (fn []
                                   (when (= (.draft this) cur)
                                     (.set-draft! this nil)))))))))))})))

  (bind-track [_ ^js el tk]
    (set! track-els (assoc track-els tk el))
    (fn []
      (when (identical? (get track-els tk) el)
        (set! track-els (dissoc track-els tk)))))

  (bind-span [_ ^js el id]
    (set! span-els (assoc span-els id el))
    (fn []
      (when (identical? (get span-els id) el)
        (set! span-els (dissoc span-els id)))))

  (spans [_ state]
    (or (:spans (get state draft-key))
        (get state value-key)
        []))

  (spans-on [this state tk]
    (filterv #(= (:track %) tk) (.spans this state)))

  (action [_ state id]
    (let [cur (get state draft-key)]
      (when (and cur (= (:id cur) id))
        (:action cur))))

  (span-style [this sp lane-info]
    (let [lo (.min-val this)
          hi (.max-val this)
          rng (let [d (- hi lo)] (if (zero? d) 1.0 d))
          from (/ (- (double (:start sp)) lo) rng)
          sz (/ (- (double (:end sp)) (double (:start sp))) rng)
          pct (fn [n] (str (/ (js/Math.round (* n 10000.0)) 100.0) "%"))
          [along length across breadth] (if (= axis :y)
                                          [:top :height :inset-inline-start :width]
                                          [:inset-inline-start :width :top :height])]
      (cond-> {:position "absolute"
               along (pct from)
               length (pct sz)
               :--span-start (str from)
               :--span-size (str sz)}
        lane-info (assoc across (pct (/ (:lane lane-info) (:lanes lane-info)))
                         breadth (pct (/ 1.0 (:lanes lane-info)))))))

  (span-attrs [this state id]
    (let [act (.action this state id)]
      {:data-span-id (if (keyword? id) (name id) (str id))
       :data-dragging (when (= act :move) "")
       :data-resizing (when (= act :resize) "")
       :data-drawing (when (= act :draw) "")}))

  (value-at [this tk x y]
    (.snap-val this (.raw-value-at this tk x y) js/Math.round))

  (track-pointerdown! [this ^js event tk]
    (let [^js el (get track-els tk)
          ^js target (.-target event)]
      (when (and el (.accepts? drags event) (fn? create-fn)
                 (not (and target (fn? (.-closest target)) (.closest target "[data-span-id]"))))
        (let [at (.snap-val this (.raw-value-at this tk (.-clientX event) (.-clientY event)) js/Math.floor)
              st (.step-val this)
              base (create-fn {:id "" :track tk :start at :end (+ at st)})]
          (when base
            (.start-drag! this el event (:id base) :draw
              (fn [x y]
                (let [v (.raw-value-at this tk x y)]
                  (if (>= v at)
                    (.fit-span this (assoc base :track tk :start at :end (.snap-val this v js/Math.ceil)) :start)
                    (.fit-span this (assoc base :track tk :start (.snap-val this v js/Math.floor) :end (+ at st)) :end))))
              (fn []
                (when (fn? size-fn)
                  (when-let [sz (size-fn)]
                    (let [sp (.fit-span this (assoc base :start at :end (+ at sz)) :size)
                          nxt (replace-span (.value this) sp)]
                      (when (.allowed? this nxt sp)
                        (.commit-spans! this nxt {:reason :drag :event event :id (:id sp) :action :draw})))))))
            (.preventDefault event))))))

  (span-pointerdown! [this ^js event id]
    (let [^js el (get span-els id)
          sp (find-span (.value this) id)]
      (when (and el sp (.accepts? drags event) (not (and (fn? disabled-fn) (disabled-fn sp))))
        (let [^js target (.-target event)
              ^js edge-el (when (and target (fn? (.-closest target))) (.closest target "[data-span-edge]"))
              edge (when edge-el (.getAttribute edge-el "data-span-edge"))
              grabbed (- (.raw-value-at this (:track sp) (.-clientX event) (.-clientY event)) (double (:start sp)))]
          (if (or (= edge "start") (= edge "end"))
            (.start-drag! this el event id :resize
              (fn [x y]
                (let [v (.snap-val this (.raw-value-at this (:track sp) x y) js/Math.round)]
                  (if (= edge "start")
                    (.fit-span this (assoc sp :start v) :end)
                    (.fit-span this (assoc sp :end v) :start))))
              nil)
            (.start-drag! this el event id :move
              (fn [x y]
                (let [tk (or (.track-at this x y) (:track sp))
                      st (.snap-val this (- (.raw-value-at this tk x y) grabbed) js/Math.round)
                      dur (- (double (:end sp)) (double (:start sp)))]
                  (.fit-span this (assoc sp :track tk :start st :end (+ st dur)) :size)))
              nil))))))

  (keydown! [this ^js event id]
    (let [sp (find-span (.value this) id)
          ^js target (.-target event)]
      (if (or (nil? sp)
              (.-defaultPrevented event)
              (some? (.draft this))
              (.-altKey event)
              (.-ctrlKey event)
              (.-metaKey event)
              (and (fn? disabled-fn) (disabled-fn sp))
              (and target (.-isContentEditable target))
              (and target (re-matches #"^(INPUT|TEXTAREA|SELECT)$" (or (.-tagName target) ""))))
        false
        (let [rtl? (boolean (and target (instance? js/Element target) (dom/is-rtl? target)))
              k (.-key event)
              [k-back k-fwd k-before k-after]
              (if (= axis :y)
                ["ArrowUp" "ArrowDown" (if rtl? "ArrowRight" "ArrowLeft") (if rtl? "ArrowLeft" "ArrowRight")]
                [(if rtl? "ArrowRight" "ArrowLeft") (if rtl? "ArrowLeft" "ArrowRight") "ArrowUp" "ArrowDown"])]
          (cond
            (or (= k "Delete") (= k "Backspace"))
            (do
              (.preventDefault event)
              (.commit-spans! this (filterv #(not= (:id %) id) (.value this))
                {:reason :remove-press :event event :id id :action :delete}))

            (or (= k k-back) (= k k-fwd))
            (let [by (if (= k k-fwd) (.step-val this) (- (.step-val this)))
                  [act nxt] (if (.-shiftKey event)
                              [:resize (.fit-span this (assoc sp :end (+ (:end sp) by)) :start)]
                              [:move (.fit-span this (assoc sp :start (+ (:start sp) by) :end (+ (:end sp) by)) :size)])]
              (.preventDefault event)
              (when (or (not= (:start nxt) (:start sp)) (not= (:end nxt) (:end sp)))
                (let [res (replace-span (.value this) nxt)]
                  (when (.allowed? this res nxt)
                    (.commit-spans! this res {:reason :move-key :event event :id id :action act}))))
              true)

            (and (or (= k k-before) (= k k-after)) (not (.-shiftKey event)))
            (let [names (.track-order this)
                  cur-i (loop [i 0]
                          (cond
                            (= i (count names)) -1
                            (= (nth names i) (:track sp)) i
                            :else (recur (inc i))))
                  next-i (+ cur-i (if (= k k-after) 1 -1))]
              (if (and (>= next-i 0) (< next-i (count names)))
                (let [nxt (assoc sp :track (nth names next-i))
                      res (replace-span (.value this) nxt)]
                  (.preventDefault event)
                  (when (and (.allowed? this res nxt)
                             (.commit-spans! this res {:reason :move-key :event event :id id :action :move}))
                    (focus/keep-focus! #(get span-els id)))
                  true)
                false))

            :else false)))))

  (update! [this id patch]
    (if-let [sp (find-span (.value this) id)]
      (let [keep (cond
                   (nil? (:start patch)) :start
                   (nil? (:end patch)) :end
                   :else :size)
            nxt (.fit-span this (merge sp patch) keep)
            res (replace-span (.value this) nxt)]
        (boolean (and (.allowed? this res nxt)
                      (.commit-spans! this res {:reason :imperative :id id :action :move}))))
      false))

  (remove! [this id]
    (if-not (find-span (.value this) id)
      false
      (.commit-spans! this (filterv #(not= (:id %) id) (.value this))
        {:reason :imperative :id id :action :delete})))

  (cancel! [this]
    (.cancel! drags)
    (.set-draft! this nil)))

(defn create-spans
  "Creates a `SpansBehavior` for drawing, moving, and resizing spans (`{:id :track :start :end}`) on tracks.
   Options:
     :key         - state key holding vector of spans (default :spans)
     :draft       - state key holding active drag draft (default :spans-draft)
     :set         - (fn [next-spans {:keys [reason event id action]}] bool)
     :create      - optional (fn [{:keys [id track start end]}] span-with-id) for drawing on tracks
     :min / :max  - optional (fn [] num) track value bounds (default 0..100)
     :step        - optional (fn [] num) snapping step (default 1)
     :min-size    - optional (fn [] num) minimum span duration (default step)
     :max-size    - optional (fn [] num) maximum span duration
     :size        - optional (fn [] num) default span length on track click
     :axis        - :y (default, vertical calendar) or :x (horizontal Gantt/timeline)
     :tracks      - optional (fn [] [track-keys ...])
     :overlap?    - allow overlapping spans on a track (default true)
     :disabled?   - optional (fn [span] bool)
     :auto-scroll - false or options map for `dnd/create-auto-scroll`
     :label       - optional (fn [span] string)
     :message     - optional (fn [{:keys [type span label]}] string)"
  [ctx opts]
  (SpansBehavior. ctx opts))

(defn spans-bind-track [^SpansBehavior s el tk] (.bind-track s el tk))
(defn spans-bind-span [^SpansBehavior s el id] (.bind-span s el id))
(defn spans-all [^SpansBehavior s state] (.spans s state))
(defn spans-on [^SpansBehavior s state tk] (.spans-on s state tk))
(defn spans-action [^SpansBehavior s state id] (.action s state id))
(defn spans-style
  ([^SpansBehavior s sp] (.span-style s sp nil))
  ([^SpansBehavior s sp lane-info] (.span-style s sp lane-info)))
(defn spans-attrs [^SpansBehavior s state id] (.span-attrs s state id))
(defn spans-value-at [^SpansBehavior s tk x y] (.value-at s tk x y))
(defn spans-track-pointerdown! [^SpansBehavior s event tk] (.track-pointerdown! s event tk))
(defn spans-span-pointerdown! [^SpansBehavior s event id] (.span-pointerdown! s event id))
(defn spans-keydown! [^SpansBehavior s event id] (.keydown! s event id))
(defn spans-update! [^SpansBehavior s id patch] (.update! s id patch))
(defn spans-remove! [^SpansBehavior s id] (.remove! s id))
(defn spans-cancel! [^SpansBehavior s] (.cancel! s))
