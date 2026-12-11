(ns shadow.grove.ui.behavior.dnd-browser-test
  "Browser integration tests for lasso, cell-range, reorder, tree-reorder, and transfer behaviors."
  (:require
    [cljs.test :refer (deftest is)]
    [shadow.grove.ui.behavior.focus :as focus]
    [shadow.grove.ui.behavior.reorder :as reorder]
    [shadow.grove.ui.behavior.selection :as selection]
    [shadow.grove.ui.behavior.transfer :as transfer]
    [shadow.grove.ui.behavior.tree-reorder :as tree-reorder]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.store :as store]))

(deftest lasso-and-cell-range-browser-test
  (let [host (js/document.createElement "div")
        _ (do (set! (.. host -style -cssText) "position:fixed;top:0;left:0;width:300px;height:300px")
              (js/document.body.appendChild host))
        ;; Lasso test
        sel-atom (atom [])
        l-prim (store/define-primitive
                 {:name ::lasso-test
                  :live #{:lasso}
                  :state (fn [_] {:lasso nil})
                  :api (fn [ctx]
                         (selection/create-lasso ctx
                           {:slot :item
                            :draft :lasso
                            :selected #(deref sel-atom)
                            :set (fn [ks _] (reset! sel-atom ks) true)}))
                  :slots {:item {}}})
        l-inst (store/create-instance l-prim {} {})
        lasso (:api l-inst)
        mk-item (fn [k x y]
                  (let [el (js/document.createElement "div")]
                    (set! (.. el -style -cssText)
                      (str "position:absolute;left:" x "px;top:" y "px;width:40px;height:40px"))
                    (.appendChild host el)
                    (store/register-part! l-inst :item {:id k} el)
                    el))
        _ (mk-item :i1 20 20)
        _ (mk-item :i2 80 20)
        _ (mk-item :i3 200 200)
        ;; CellRange test
        c-prim (store/define-primitive
                 {:name ::range-test
                  :live #{:active :range}
                  :state (fn [_] {:active {:row 0 :col 0} :range nil})
                  :api (fn [ctx]
                         (let [gf (focus/create-grid-focus ctx {:key :active :rows (constantly 3) :cols (constantly 3)})
                               cr (selection/create-cell-range ctx {:key :range :grid gf :rows (constantly 3) :cols (constantly 3)})]
                           {:grid gf :range cr}))
                  :slots {:cell {}}})
        c-inst (store/create-instance c-prim {} {})
        {:keys [range]} (:api c-inst)]
    (dom/set-announcer! (fn [_ _]))
    (try
      ;; Draw lasso covering :i1 and :i2, skipping :i3
      (let [down (js/PointerEvent. "pointerdown" #js {:bubbles true :cancelable true :button 0 :buttons 1 :pointerId 1 :clientX 10 :clientY 10})]
        (selection/lasso-pointerdown! lasso down host))
      (.dispatchEvent js/document
        (js/PointerEvent. "pointermove" #js {:bubbles true :cancelable true :button 0 :buttons 1 :pointerId 1 :clientX 100 :clientY 50}))
      (.dispatchEvent js/document
        (js/PointerEvent. "pointerup" #js {:bubbles true :cancelable true :button 0 :buttons 0 :pointerId 1 :clientX 100 :clientY 50}))
      (is (= [:i1 :i2] @sel-atom))

      ;; Cell range keyboard selection + edge attrs + TSV text
      (selection/range-keydown! range (js/KeyboardEvent. "keydown" #js {:key "ArrowRight" :shiftKey true :bubbles true :cancelable true}))
      (selection/range-keydown! range (js/KeyboardEvent. "keydown" #js {:key "ArrowDown" :shiftKey true :bubbles true :cancelable true}))
      (let [st (store/store-get (:store c-inst))]
        (is (= {:top 0 :left 0 :bottom 1 :right 1} (selection/range-bounds-of range st)))
        (is (= "top left" (:data-range-edge (selection/range-cell-attrs range st {:row 0 :col 0}))))
        (is (= "right bottom" (:data-range-edge (selection/range-cell-attrs range st {:row 1 :col 1}))))
        (is (= "0,0\t0,1\n1,0\t1,1"
               (selection/range-text range st (fn [{:keys [row col]}] (str row "," col))))))
      (selection/range-keydown! range (js/KeyboardEvent. "keydown" #js {:key "Escape" :bubbles true :cancelable true}))
      (is (nil? (:range (store/store-get (:store c-inst)))))
      (finally
        (dom/set-announcer! nil)
        (store/destroy-instance! l-inst)
        (store/destroy-instance! c-inst)
        (.remove host)))))

(deftest reorder-tree-reorder-and-transfer-browser-test
  (let [host (js/document.createElement "div")
        _ (js/document.body.appendChild host)
        announced (atom [])
        ;; 1. Reorder
        r-prim (store/define-primitive
                 {:name ::ro-test
                  :state (fn [_] {:order [:a :b :c] :draft nil})
                  :api (fn [ctx]
                         (reorder/create-reorder ctx
                           {:key :order
                            :draft :draft
                            :set (fn [nxt _] (store/store-set! (:store ctx) {:order nxt}) true)}))
                  :slots {:item {}}})
        r-inst (store/create-instance r-prim {} {})
        ro (:api r-inst)
        r-els (mapv (fn [k]
                      (let [el (js/document.createElement "div")]
                        (set! (.-textContent el) (name k))
                        (.appendChild host el)
                        [el (reorder/reorder-bind ro el {:key k :props {}})]))
                    [:a :b :c])
        ;; 2. Tree Reorder
        tr-commits (atom [])
        tr-prim (store/define-primitive
                  {:name ::tro-test
                   :state (fn [_] {:rows [{:key :x :depth 0} {:key :y :depth 0}] :draft nil})
                   :api (fn [ctx]
                          (tree-reorder/create-tree-reorder ctx
                            {:key :rows
                             :draft :draft
                             :set (fn [nxt details]
                                    (swap! tr-commits conj details)
                                    (store/store-set! (:store ctx) {:rows nxt})
                                    true)}))
                   :slots {:row {}}})
        tr-inst (store/create-instance tr-prim {} {})
        tro (:api tr-inst)
        tr-els (mapv (fn [k]
                       (let [el (js/document.createElement "div")]
                         (set! (.-textContent el) (name k))
                         (.appendChild host el)
                         [el (tree-reorder/tree-reorder-bind tro el k)]))
                     [:x :y])
        ;; 3. Transfer
        t-prim (store/define-primitive
                 {:name ::tr-test
                  :state (fn [_] {:lists {:todo [:t1 :t2] :done [:t3]} :draft nil})
                  :api (fn [ctx]
                         (transfer/create-transfer ctx
                           {:key :lists
                            :draft :draft
                            :order (constantly [:todo :done])
                            :set (fn [nxt _] (store/store-set! (:store ctx) {:lists nxt}) true)}))
                  :slots {:item {}}})
        t-inst (store/create-instance t-prim {} {})
        tf (:api t-inst)]
    (dom/set-announcer! (fn [m _] (swap! announced conj m)))
    (try
      ;; Keyboard reorder: Space grab :a, ArrowDown, Space drop -> [:b :a :c]
      (is (true? (reorder/reorder-keydown! ro (js/KeyboardEvent. "keydown" #js {:key " " :cancelable true}) :a)))
      (is (true? (reorder/reorder-moving? ro (store/store-get (:store r-inst)) :a)))
      (reorder/reorder-keydown! ro (js/KeyboardEvent. "keydown" #js {:key "ArrowDown" :cancelable true}) :a)
      (is (= [:b :a :c] (reorder/reorder-order ro (store/store-get (:store r-inst)))))
      (reorder/reorder-keydown! ro (js/KeyboardEvent. "keydown" #js {:key " " :cancelable true}) :a)
      (is (= [:b :a :c] (:order (store/store-get (:store r-inst)))))

      ;; Tree reorder: grab :y, ArrowRight indents under :x, Enter drops
      (tree-reorder/tree-reorder-keydown! tro (js/KeyboardEvent. "keydown" #js {:key " " :cancelable true}) :y)
      (tree-reorder/tree-reorder-keydown! tro (js/KeyboardEvent. "keydown" #js {:key "ArrowRight" :cancelable true}) :y)
      (tree-reorder/tree-reorder-keydown! tro (js/KeyboardEvent. "keydown" #js {:key "Enter" :cancelable true}) :y)
      (is (= [{:key :x :depth 0} {:key :y :depth 1}] (:rows (store/store-get (:store tr-inst)))))
      (is (= :x (:parent (last @tr-commits))))

      ;; Transfer: grab :t1, ArrowRight moves to :done, Space drops
      (transfer/transfer-keydown! tf (js/KeyboardEvent. "keydown" #js {:key " " :cancelable true}) :t1)
      (transfer/transfer-keydown! tf (js/KeyboardEvent. "keydown" #js {:key "ArrowRight" :cancelable true}) :t1)
      (transfer/transfer-keydown! tf (js/KeyboardEvent. "keydown" #js {:key " " :cancelable true}) :t1)
      (is (= {:todo [:t2] :done [:t1 :t3]} (:lists (store/store-get (:store t-inst)))))
      (is (seq @announced))

      ;; Keyboard reorder cancels when focus moves outside the picked-up item
      (let [^js outside (js/document.createElement "button")]
        (.append host outside)
        (reorder/reorder-keydown! ro (js/KeyboardEvent. "keydown" #js {:key " " :cancelable true}) :a)
        (is (true? (reorder/reorder-moving? ro (store/store-get (:store r-inst)) :a)))
        (.dispatchEvent outside (js/FocusEvent. "focusin" #js {:bubbles true}))
        (is (false? (reorder/reorder-moving? ro (store/store-get (:store r-inst)) :a))
            "focusing outside cancels keyboard reorder"))

      ;; Tree reorder stops propagation of swallowed keys while a row is picked up
      (let [bubbled? (atom false)
            off-doc (dom/on js/document "keydown" (fn [_] (reset! bubbled? true)) nil)]
        (try
          (tree-reorder/tree-reorder-keydown! tro (js/KeyboardEvent. "keydown" #js {:key " " :cancelable true}) :y)
          (let [^js ev (js/KeyboardEvent. "keydown" #js {:key "z" :metaKey true :bubbles true :cancelable true})]
            (tree-reorder/tree-reorder-keydown! tro ev :y)
            (is (true? (.-cancelBubble ev)) "swallowed key while picked up calls stopPropagation"))
          (tree-reorder/tree-reorder-cancel! tro)
          (finally
            (when off-doc (off-doc)))))
      (finally
        (dom/set-announcer! nil)
        (doseq [[_ u] r-els] (u))
        (doseq [[_ u] tr-els] (u))
        (store/destroy-instance! r-inst)
        (store/destroy-instance! tr-inst)
        (store/destroy-instance! t-inst)
        (.remove host)))))
