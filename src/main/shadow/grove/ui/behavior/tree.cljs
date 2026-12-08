(ns shadow.grove.ui.behavior.tree
  "Pure hierarchical tree collection queries, path/row flatteners, and tri-state branch/leaf
   checked math. Pure CLJS — runs in both Node and browser environments.

   Public API:
     Collection: (create-tree-collection nodes) -> TreeCollection ; nodes: {:key :parent :branch?}
       (tree-size tc) (tree-has? tc k) (tree-parent tc k) (tree-children tc k)
       (tree-branch? tc k) (tree-level tc k) (tree-position tc k) (tree-ancestors tc k)
       (tree-descendants tc k) (tree-keys tc) (tree-visible tc expanded)
     Data helpers:
       (tree-data-nodes items) (tree-from-paths paths) (visible-tree-rows items expanded)
     Checked states (strategy: :leaf | :branch | :collapsed | :independent):
       (tree-checked-states tc checked-keys & [strategy]) -> (fn [k] true | false | :indeterminate)
       (toggle-tree-checked tc checked-keys k & [{:keys [strategy checkable?]}])

   Usage (standalone or inside `store/define-primitive` `:state` / `:derive`):
     (let [tc (tree/create-tree-collection (tree/tree-data-nodes items))
           checked-fn (tree/tree-checked-states tc checked :leaf)]
       {:rows (tree/tree-visible tc expanded)
        :checked-state checked-fn})"
  (:require
    [clojure.string :as str]
    [shadow.cljs.modern :as modern]))

;; ============================================================================
;; 1. Tree Collection
;; ============================================================================

(modern/defclass TreeCollection
  (field entries)
  (field roots)
  (field ^number size 0)
  (field last-expanded nil)
  (field last-visible [])

  (constructor [_ nodes]
    (let [raw (reduce
                (fn [{:keys [order by-key] :as acc} {:keys [key parent branch?]}]
                  (if (contains? by-key key)
                    acc
                    {:order (conj order key)
                     :by-key (assoc by-key key {:parent parent
                                                :children []
                                                :branch? (boolean branch?)
                                                :index 0})}))
                {:order [] :by-key {}}
                nodes)
          built (reduce
                  (fn [{:keys [by-key rts]} k]
                    (let [entry (get by-key k)
                          p (:parent entry)
                          has-parent? (and (some? p) (contains? by-key p))]
                      (if has-parent?
                        (let [siblings (conj (:children (get by-key p)) k)]
                          {:by-key (-> by-key
                                       (assoc-in [p :children] siblings)
                                       (assoc-in [k :index] (count siblings)))
                           :rts rts})
                        (let [rts' (conj rts k)]
                          {:by-key (-> by-key
                                       (assoc-in [k :parent] nil)
                                       (assoc-in [k :index] (count rts')))
                           :rts rts'}))))
                  {:by-key (:by-key raw) :rts []}
                  (:order raw))]
      (set! entries (:by-key built))
      (set! roots (:rts built))
      (set! size (count (:by-key built)))
      (set! last-expanded nil)
      (set! last-visible [])))

  Object
  (has? [_ k] (contains? entries k))
  (parent [_ k] (:parent (get entries k)))
  (children [_ k] (if (nil? k) roots (or (:children (get entries k)) [])))
  (branch? [_ k]
    (when-let [e (get entries k)]
      (boolean (or (:branch? e) (seq (:children e))))))

  (ancestors [this k]
    (loop [up (.parent this k)
           acc '()]
      (if (nil? up)
        (vec acc)
        (recur (.parent this up) (conj acc up)))))

  (level [this k]
    (inc (count (.ancestors this k))))

  (position [this k]
    (if-let [e (get entries k)]
      {:index (:index e)
       :size (count (.children this (:parent e)))}
      {:index 0 :size 0}))

  (walk [this k enter-fn]
    (let [acc (transient [])]
      (letfn [(go [node-k]
                (doseq [ch (.children this node-k)]
                  (conj! acc ch)
                  (when (enter-fn ch)
                    (go ch))))]
        (go k))
      (persistent! acc)))

  (descendants [this k]
    (.walk this k (constantly true)))

  (keys-in-order [this]
    (.walk this nil (constantly true)))

  (visible [this expanded]
    (let [exp-vec (vec (or expanded []))]
      (if (and (some? last-expanded) (= last-expanded exp-vec))
        last-visible
        (let [open-set (set exp-vec)
              vis (.walk this nil #(contains? open-set %))]
          (set! last-expanded exp-vec)
          (set! last-visible vis)
          vis)))))

(defn create-tree-collection
  "Builds an indexed `TreeCollection` from flat node maps `{:key :parent :branch?}`."
  [nodes]
  (TreeCollection. nodes))

(defn tree-size [^TreeCollection tc] (.-size tc))
(defn tree-has? [^TreeCollection tc k] (.has? tc k))
(defn tree-parent [^TreeCollection tc k] (.parent tc k))
(defn tree-children [^TreeCollection tc k] (.children tc k))
(defn tree-branch? [^TreeCollection tc k] (.branch? tc k))
(defn tree-level [^TreeCollection tc k] (.level tc k))
(defn tree-position [^TreeCollection tc k] (.position tc k))
(defn tree-ancestors [^TreeCollection tc k] (.ancestors tc k))
(defn tree-descendants [^TreeCollection tc k] (.descendants tc k))
(defn tree-keys [^TreeCollection tc] (.keys-in-order tc))
(defn tree-visible [^TreeCollection tc expanded] (.visible tc expanded))

(defn tree-data-nodes
  "Flattens nested `{:value k :label ... :children [...]}` items into `{:key :parent :branch? :item}` nodes."
  [items]
  (let [acc (transient [])]
    (letfn [(add! [lst parent-k]
              (doseq [item lst]
                (let [v (:value item)
                      ch (:children item)]
                  (conj! acc {:key v :parent parent-k :branch? (some? ch) :item item})
                  (when (seq ch)
                    (add! ch v)))))]
      (add! items nil))
    (persistent! acc)))

(defn tree-from-paths
  "Builds nested `{:value :label :children}` tree data from slash-separated file paths
   (folders sorted before files at every level; trailing slash creates an empty folder)."
  [paths]
  (let [root (atom {:children [] :folders {}})
        ensure-folder!
        (fn [folder-map-path path-str seg parent-node]
          (if-let [existing (get @folder-map-path path-str)]
            existing
            (let [node (atom {:value path-str :label seg :children []})]
              (swap! folder-map-path assoc path-str node)
              (swap! parent-node update :children conj node)
              node)))
        folders (atom {})]
    (doseq [p paths]
      (let [raw-segs (str/split (str p) #"/" -1)
            folder? (= "" (peek raw-segs))
            segs (if folder? (pop raw-segs) raw-segs)]
        (loop [i 0
               parent-node root
               prefix ""]
          (when (< i (count segs))
            (let [seg (nth segs i)
                  next-prefix (if (seq prefix) (str prefix "/" seg) seg)
                  is-dir? (or (< i (dec (count segs))) folder?)]
              (if is-dir?
                (let [dir-node (ensure-folder! folders next-prefix seg parent-node)]
                  (recur (inc i) dir-node next-prefix))
                (do
                  (when-not (some #(= next-prefix (:value (if (instance? Atom %) @% %)))
                              (:children @parent-node))
                    (swap! parent-node update :children conj {:value next-prefix :label seg}))
                  (recur (inc i) parent-node next-prefix))))))))
    (letfn [(finalize [children]
              (let [resolved (mapv (fn [entry]
                                     (if (instance? Atom entry)
                                       (let [m @entry]
                                         (assoc m :children (finalize (:children m))))
                                       entry))
                                   children)]
                (into (filterv #(contains? % :children) resolved)
                      (remove #(contains? % :children) resolved))))]
      (finalize (:children @root)))))

(defn visible-tree-rows
  "Flattens open branches of nested `{:value :children}` items into row maps
   `{:item :parent :level :index}` (1-based `:level`, 0-based `:index`)."
  [items expanded]
  (let [open-set (set expanded)
        acc (transient [])]
    (letfn [(add! [lst parent-k level]
              (doseq [item lst]
                (conj! acc {:item item :parent parent-k :level level :index (count acc)})
                (when (and (seq (:children item)) (contains? open-set (:value item)))
                  (add! (:children item) (:value item) (inc level)))))]
      (add! items nil 1))
    (persistent! acc)))

;; ============================================================================
;; 2. Hierarchical Checked States
;; ============================================================================

(defn- leaf? [^TreeCollection tree k]
  (empty? (.children tree k)))

(defn- checked-leaves [^TreeCollection tree checked-keys]
  (reduce
    (fn [acc k]
      (cond
        (not (.has? tree k)) acc
        (leaf? tree k) (conj acc k)
        :else (into acc (filter #(leaf? tree %)) (.descendants tree k))))
    #{}
    checked-keys))

(defn tree-checked-states
  "Returns `(fn [key] true | false | :indeterminate)` for every node in `tree` given `checked-keys`.
   `strategy`: `:leaf` (default), `:branch`, `:collapsed`, or `:independent`."
  ([^TreeCollection tree checked-keys] (tree-checked-states tree checked-keys :leaf))
  ([^TreeCollection tree checked-keys strategy]
   (if (= strategy :independent)
     (let [s (set checked-keys)]
       (fn [k] (contains? s k)))
     (let [leaves (checked-leaves tree checked-keys)
           states (volatile! {})]
       (letfn [(count-node [k]
                 (if (leaf? tree k)
                   (let [ch? (contains? leaves k)]
                     (when ch?
                       (vswap! states assoc k true))
                     [1 (if ch? 1 0)])
                   (let [[total checked]
                         (reduce
                           (fn [[t c] child]
                             (let [[ct cc] (count-node child)]
                               [(+ t ct) (+ c cc)]))
                           [0 0]
                           (.children tree k))]
                     (when (pos? checked)
                       (vswap! states assoc k (if (= checked total) true :indeterminate)))
                     [total checked])))]
         (doseq [rt (.children tree nil)]
           (count-node rt)))
       (let [final-map @states]
         (fn [k] (get final-map k false)))))))

(defn- report-checked [^TreeCollection tree leaves strategy]
  (let [state-fn (tree-checked-states tree leaves :leaf)
        all-keys (.keys-in-order tree)]
    (case strategy
      :leaf (filterv #(contains? leaves %) all-keys)
      :branch (filterv #(true? (state-fn %)) all-keys)
      ;; :collapsed (minimal covering set: checked nodes whose parent isn't fully checked)
      (filterv (fn [k]
                 (and (true? (state-fn k))
                      (let [p (.parent tree k)]
                        (or (nil? p) (not (true? (state-fn p)))))))
               all-keys))))

(defn toggle-tree-checked
  "Computes the next vector of checked keys after toggling `k` in `tree`.
   Options:
     :strategy   - :leaf (default) | :branch | :collapsed | :independent
     :checkable? - optional (fn [key] bool) (default always true)"
  ([^TreeCollection tree checked-keys k]
   (toggle-tree-checked tree checked-keys k nil))
  ([^TreeCollection tree checked-keys k {:keys [strategy checkable?]
                                         :or {strategy :leaf checkable? (constantly true)}}]
   (let [cur (vec checked-keys)]
     (cond
       (not (checkable? k))
       cur

       (= strategy :independent)
       (if (some #(= % k) cur)
         (filterv #(not= % k) cur)
         (conj cur k))

       :else
       (let [leaves (checked-leaves tree cur)
             below (if (leaf? tree k)
                     [k]
                     (filterv #(leaf? tree %) (.descendants tree k)))
             depth (inc (count (.ancestors tree k)))
             affected (filterv
                        (fn [leaf-k]
                          (let [anc (.ancestors tree leaf-k)]
                            (and (checkable? leaf-k)
                                 (every? checkable? (subvec anc (min depth (count anc)))))))
                        below)
             check? (not (every? #(contains? leaves %) affected))
             next-leaves (if check?
                           (into leaves affected)
                           (reduce disj leaves affected))]
         (report-checked tree next-leaves strategy))))))
