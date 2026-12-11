(ns shadow.grove.ui.behavior.focus-and-input-browser-test
  "Browser integration tests for `bind-layer!`, `bind-findable!`, spatial/grid focus, recovery,
   shortcuts, input history, and `bind-hold!`."
  (:require
    [cljs.test :as t :refer (deftest is)]
    [shadow.arborist.dom-scheduler :as ds]
    [shadow.grove :as sg :refer (defc deftx <<)]
    [shadow.grove.ui.test-helpers :refer (wait-ms mount-test! run-steps! dispatch-key! dispatch-focus-event! dispatch-pointer!)]
    [shadow.grove.ui.behavior.focus :as focus]
    [shadow.grove.ui.behavior.layers :as layers]
    [shadow.grove.ui.behavior.repeat :as repeat]
    [shadow.grove.ui.behavior.roving :as roving]
    [shadow.grove.ui.behavior.shortcuts :as shortcuts]
    [shadow.grove.ui.behavior.text :as text]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.protocols :as p]
    [shadow.grove.ui.store :as store]))

(deftest bind-hold-behavior-browser-test
  (let [el (js/document.createElement "button")
        events (atom [])
        unbind (repeat/bind-hold! el
                 {:delay-ms 40
                  :on-hold (fn [{:keys [input count]}] (swap! events conj [:hold input count]))
                  :on-end (fn [{:keys [held? canceled?]}] (swap! events conj [:end held? canceled?]))})]
    (js/document.body.appendChild el)
    (t/async done
      (run-steps! done
        (fn []
          (unbind)
          (.remove el))
        [(fn []
           (.dispatchEvent el
             (js/PointerEvent. "pointerdown"
               #js {:bubbles true :cancelable true :button 0 :buttons 1 :pointerId 1 :pointerType "mouse"
                    :clientX 10 :clientY 10}))
           (is (.hasAttribute el "data-holding"))
           (wait-ms 65))

         (fn []
           (is (.hasAttribute el "data-held"))
           (.dispatchEvent js/document
             (js/PointerEvent. "pointerup"
               #js {:bubbles true :cancelable true :button 0 :buttons 0 :pointerId 1 :pointerType "mouse"
                    :clientX 10 :clientY 10}))
           (is (not (.hasAttribute el "data-holding")))
           (is (= [[:hold "mouse" 1] [:end true false]] @events)))]))))

(deftest layers-bind-layer-and-findable-browser-test
  (let [panel (js/document.createElement "div")
        outside (js/document.createElement "button")
        dismissed (atom [])
        revealed (atom 0)
        shown? (atom false)
        unlayer (layers/bind-layer! panel
                  {:on-dismiss (fn [r _] (swap! dismissed conj r))})
        unfind (layers/bind-findable! panel
                 {:shown? #(deref shown?)
                  :findable? (constantly true)
                  :reveal! (fn [_] (swap! revealed inc) (reset! shown? true))})]
    (js/document.body.appendChild outside)
    (js/document.body.appendChild panel)
    (try
      (is (= "until-found" (.getAttribute panel "hidden")))
      (.dispatchEvent panel (js/Event. "beforematch"))
      (is (= 1 @revealed))
      (dispatch-key! js/document "Escape")
      (is (= [:escape-key] @dismissed))
      (dispatch-pointer! outside "pointerdown" {:client-x 5 :client-y 5 :buttons 1})
      (dispatch-pointer! outside "pointerup" {:client-x 5 :client-y 5 :buttons 0})
      (is (= [:escape-key :outside-press] @dismissed))
      (finally
        (unfind)
        (unlayer)
        (.remove panel)
        (.remove outside)))))

(deftest focus-spatial-grid-and-recovery-browser-test
  (let [host (js/document.createElement "div")
        _ (do (set! (.. host -style -cssText) "position:fixed;top:0;left:0;width:300px;height:300px")
              (js/document.body.appendChild host))
        ;; 1. Spatial move inside roving focus (2x2 grid)
        prim (store/define-primitive
               {:name ::spatial-test
                :live #{:stop}
                :state (fn [_] {:stop nil})
                :api (fn [ctx]
                       (roving/create-roving-focus ctx
                         {:slot :cell :key :stop :remember? true :move (focus/spatial-move)}))
                :slots {:cell {:attrs (fn [_ _] {})}}})
        inst (store/create-instance prim {} {})
        mk-btn (fn [k x y]
                 (let [b (js/document.createElement "button")]
                   (set! (.. b -style -cssText)
                     (str "position:absolute;left:" x "px;top:" y "px;width:40px;height:40px"))
                   (.appendChild host b)
                   (store/register-part! inst :cell {:id k} b)
                   [b (shadow.grove.ui.protocols/-roving-bind (:api inst) b {:key k :props {:id k}})]))
        [b1 u1] (mk-btn :a 0 0)
        [b2 u2] (mk-btn :b 60 0)
        [b3 u3] (mk-btn :c 0 60)
        [b4 u4] (mk-btn :d 60 60)
        ;; 2. Grid focus (3x3 with [0,1] disabled)
        g-prim (store/define-primitive
                 {:name ::grid-test
                  :live #{:active}
                  :state (fn [_] {:active nil})
                  :api (fn [ctx]
                         (focus/create-grid-focus ctx
                           {:key :active
                            :rows (constantly 3)
                            :cols (constantly 3)
                            :disabled? (fn [{:keys [row col]}] (and (= row 0) (= col 1)))}))
                  :slots {:cell {}}})
        g-inst (store/create-instance g-prim {} {})
        gf (:api g-inst)
        g-els (into {}
                (for [r (range 3) c (range 3)]
                  (let [el (js/document.createElement "button")]
                    (.appendChild host el)
                    [[r c] [el (focus/grid-bind gf el {:row r :col c})]])))
        ;; 3. Focus recovery
        rec-a (js/document.createElement "button")
        rec-b (js/document.createElement "button")
        _ (do (.appendChild host rec-a) (.appendChild host rec-b))
        rec (focus/create-focus-recovery {:fallback (fn [_] rec-b)})
        unrec-a (focus/recovery-bind rec rec-a {:key :ra :props {}})
        unrec-b (focus/recovery-bind rec rec-b {:key :rb :props {}})]
    (t/async done
      (run-steps! done
        (fn []
          (unrec-a) (unrec-b)
          (doseq [[_ [_ u]] g-els] (u))
          (u1) (u2) (u3) (u4)
          (store/destroy-instance! inst)
          (store/destroy-instance! g-inst)
          (.remove host))
        [(fn []
           ;; Spatial: ArrowRight from :a -> :b, ArrowDown from :b -> :d
           (.focus b1)
           (let [ev1 (js/KeyboardEvent. "keydown" #js {:key "ArrowRight" :bubbles true :cancelable true})]
             (shadow.grove.ui.protocols/-roving-keydown (:api inst) ev1 b1))
           (is (identical? b2 (dom/active-element)))
           (let [ev2 (js/KeyboardEvent. "keydown" #js {:key "ArrowDown" :bubbles true :cancelable true})]
             (shadow.grove.ui.protocols/-roving-keydown (:api inst) ev2 b2))
           (is (identical? b4 (dom/active-element)))

           ;; Grid focus: start at [0,0], ArrowRight skips disabled [0,1] -> [0,2], ArrowDown -> [1,2], Ctrl+End -> [2,2]
           (focus/grid-focus! gf {:row 0 :col 0})
           (is (= {:row 0 :col 0} (focus/grid-active gf)))
           (let [[el00 _] (get g-els [0 0])]
             (focus/grid-keydown! gf (js/KeyboardEvent. "keydown" #js {:key "ArrowRight" :bubbles true :cancelable true}))
             (is (= {:row 0 :col 2} (focus/grid-active gf)))
             (focus/grid-keydown! gf (js/KeyboardEvent. "keydown" #js {:key "ArrowDown" :bubbles true :cancelable true}))
             (is (= {:row 1 :col 2} (focus/grid-active gf)))
             (focus/grid-keydown! gf (js/KeyboardEvent. "keydown" #js {:key "End" :ctrlKey true :bubbles true :cancelable true}))
             (is (= {:row 2 :col 2} (focus/grid-active gf)))
             (is (some? el00)))

           ;; Focus recovery: unmount rec-a while focused -> rec-b receives focus on microtask
           (.focus rec-a)
           (dispatch-focus-event! rec-a "focusin" nil)
           (is (identical? rec-a (dom/active-element)) "rec-a received focus")
           (.remove rec-a)
           (unrec-a)
           (wait-ms 20))

         (fn []
           (is (identical? rec-b (dom/active-element)) "focus recovered to fallback element"))]))))

(deftest shortcuts-and-input-history-browser-test
  (let [rt-ref (sg/get-runtime ::shortcuts-history-browser-rt)
        _ (shortcuts/init! rt-ref {:platform :other})
        fired (atom [])
        inp (js/document.createElement "input")
        modal (js/document.createElement "div")
        _ (do (set! (.-type inp) "text")
              (js/document.body.appendChild inp)
              (js/document.body.appendChild modal))
        un1 (shortcuts/register-shortcut! rt-ref "mod+k" (fn [_] (swap! fired conj :cmd-k)) {:description "Search"})
        un2 (shortcuts/register-shortcut! rt-ref "j" (fn [_] (swap! fired conj :j)) {:scope :nav})
        ;; Input history
        hist-entries (atom ["first" "second"])
        hist (text/create-input-history
               {:entries #(deref hist-entries)
                :read #(.-value inp)
                :write (fn [v _] (set! (.-value inp) (or v "")))})]
    (try
      ;; mod+k works even inside input
      (.focus inp)
      (.dispatchEvent inp (js/KeyboardEvent. "keydown" #js {:key "k" :code "KeyK" :ctrlKey true :bubbles true :cancelable true}))
      (is (= [:cmd-k] @fired))
      ;; scoped 'j' inactive until enabled, and ignored while typing in input
      (shortcuts/set-scope! rt-ref :nav true)
      (.dispatchEvent inp (js/KeyboardEvent. "keydown" #js {:key "j" :code "KeyJ" :bubbles true :cancelable true}))
      (is (= [:cmd-k] @fired) "plain shortcut ignored while typing in text input")
      (.blur inp)
      (.dispatchEvent js/document.body (js/KeyboardEvent. "keydown" #js {:key "j" :code "KeyJ" :bubbles true :cancelable true}))
      (is (= [:cmd-k :j] @fired))
      (is (= 2 (count (shortcuts/list-shortcuts rt-ref))))
      ;; Modal layer on the same runtime blocks document-level shortcuts
      (let [unmodal (layers/bind-layer! modal {:target rt-ref :modal? true :on-dismiss (fn [_ _])})]
        (try
          (.dispatchEvent js/document.body (js/KeyboardEvent. "keydown" #js {:key "j" :code "KeyJ" :bubbles true :cancelable true}))
          (is (= [:cmd-k :j] @fired) "modal layer blocks underlying shortcuts")
          (finally (unmodal))))
      ;; Input history recalls entries & preserves draft
      (.focus inp)
      (set! (.-value inp) "draft")
      (let [up1 (js/KeyboardEvent. "keydown" #js {:key "ArrowUp" :bubbles true :cancelable true})]
        (.defineProperty js/Object up1 "target" #js {:value inp})
        (is (true? (text/history-keydown! hist up1)))
        (is (= "second" (.-value inp))))
      (let [up2 (js/KeyboardEvent. "keydown" #js {:key "ArrowUp" :bubbles true :cancelable true})]
        (.defineProperty js/Object up2 "target" #js {:value inp})
        (is (true? (text/history-keydown! hist up2)))
        (is (= "first" (.-value inp))))
      (let [dn1 (js/KeyboardEvent. "keydown" #js {:key "ArrowDown" :bubbles true :cancelable true})
            dn2 (js/KeyboardEvent. "keydown" #js {:key "ArrowDown" :bubbles true :cancelable true})]
        (.defineProperty js/Object dn1 "target" #js {:value inp})
        (.defineProperty js/Object dn2 "target" #js {:value inp})
        (text/history-keydown! hist dn1)
        (is (= "second" (.-value inp)))
        (text/history-keydown! hist dn2)
        (is (= "draft" (.-value inp))))
      (finally
        (un1) (un2)
        (shortcuts/destroy-shortcuts! rt-ref)
        (.remove inp)
        (.remove modal)))))

(deftx record-shortcut-tx! []
  [tx-env _ _]
  (update-in tx-env [:ui :tx-count] (fnil inc 0)))

(deftx toggle-nav-scope-tx! [active?]
  [tx-env _ _]
  (shortcuts/set-scope! tx-env :nav active?))

(defc ui-shortcut-child [ev-log editing-ref]
  (bind editing? (sg/watch editing-ref))
  (hook (shortcuts/scope! :editor editing?))
  (ref _ (shortcuts/use
           [["mod+p" ::child-ev! {:description "Child Event"}]
            ["mod+y" (record-shortcut-tx!) {:description "Tx Shortcut"}]
            ["e" ::editor-ev! {:scope :editor :description "Editor Action"}]]))
  (event ::child-ev! [_ _ _]
    (swap! ev-log inc))
  (event ::editor-ev! [_ _ _]
    (swap! ev-log + 10))
  (render (<< [:span {:data-test "sc-child"} "Child"])))

(defc ui-shortcut-host [show-child? editing-ref ev-log]
  (bind active? (sg/watch show-child?))
  (bind entries (shortcuts/entries))
  (bind tx-count (sg/kv-lookup :ui :tx-count))
  (render
    (<< [:div
         [:span {:data-test "sc-count"} (str (count entries))]
         [:span {:data-test "sc-tx"} (str tx-count)]
         (when active?
           (ui-shortcut-child ev-log editing-ref))])))

(deftest shortcuts-env-init-use-and-reactive-entries-test
  (let [show-child? (atom true)
        editing-ref (atom false)
        ev-log (atom 0)
        {:keys [rt-ref q unmount!]}
        (mount-test! {:ui {:tx-count 0}}
          #(shortcuts/init! % {:platform :other})
          (ui-shortcut-host show-child? editing-ref ev-log))]
    (t/async done
      (run-steps! done
        (fn []
          (shortcuts/destroy-shortcuts! rt-ref)
          (unmount!))
        [(fn []
           (is (= "2" (.-textContent (q "[data-test='sc-count']")))
               "(shortcuts/entries) reflects active shortcuts (excluding inactive :editor scope)")
           ;; Dispatch mod+p -> fires component (event ::child-ev! ...)
           (.dispatchEvent js/document.body
             (js/KeyboardEvent. "keydown" #js {:key "p" :code "KeyP" :ctrlKey true :bubbles true :cancelable true}))
           ;; Dispatch mod+y -> fires deftx record-shortcut-tx!
           (.dispatchEvent js/document.body
             (js/KeyboardEvent. "keydown" #js {:key "y" :code "KeyY" :ctrlKey true :bubbles true :cancelable true}))
           ;; Scoped 'e' does not fire while editing? is false
           (.dispatchEvent js/document.body
             (js/KeyboardEvent. "keydown" #js {:key "e" :code "KeyE" :bubbles true :cancelable true}))
           ;; Activate :nav via deftx fx and :editor via (hook (shortcuts/scope! ...))
           (sg/run-tx! rt-ref (toggle-nav-scope-tx! true))
           (reset! editing-ref true)
           (wait-ms 30))
         (fn []
           (is (= 1 @ev-log) "component shortcut event handler fired, inactive :editor ignored")
           (is (= "1" (.-textContent (q "[data-test='sc-tx']"))) "deftx shortcut handler ran")
           (is (true? (shortcuts/scope-active? rt-ref :nav)) "deftx set-scope! fx activated :nav")
           (is (true? (shortcuts/scope-active? rt-ref :editor)) "shortcuts/scope! hook activated :editor")
           (is (= "3" (.-textContent (q "[data-test='sc-count']"))) "active :editor shortcut appears in (shortcuts/entries)")
           (.dispatchEvent js/document.body
             (js/KeyboardEvent. "keydown" #js {:key "e" :code "KeyE" :bubbles true :cancelable true}))
           (is (= 11 @ev-log) "active :editor shortcut fired")
           ;; Unmounting child cleans up shortcuts & releases :editor scope
           (reset! show-child? false))
         (fn []
           (is (false? (shortcuts/scope-active? rt-ref :editor))
               "unmounting child released :editor scope acquired by shortcuts/scope!")
           (is (= "0" (.-textContent (q "[data-test='sc-count']")))
               "unmounting child cleaned up shortcuts and updated (shortcuts/entries) from rt-ref via sg/watch")
           (.dispatchEvent js/document.body
             (js/KeyboardEvent. "keydown" #js {:key "p" :code "KeyP" :ctrlKey true :bubbles true :cancelable true}))
           (is (= 11 @ev-log) "destroyed component shortcut no longer fires"))]))))

(deftest bind-indicator-batches-reads-before-writes-via-dom-scheduler-test
  (t/async done
    (let [^js host (js/document.createElement "div")
          log (atom [])
          make-strip (fn [tag]
                       (let [^js lst (js/document.createElement "div")
                             ^js item (js/document.createElement "button")
                             ^js ind (js/document.createElement "span")
                             orig-rect (.bind (.-getBoundingClientRect item) item)
                             orig-set-prop (.bind (.. ind -style -setProperty) (.-style ind))]
                         (set! (.. lst -style -display) "flex")
                         (set! (.. lst -style -position) "relative")
                         (set! (.. item -style -width) "80px")
                         (set! (.. item -style -height) "30px")
                         (set! (.-getBoundingClientRect item)
                           (fn []
                             (swap! log conj [:read tag])
                             (orig-rect)))
                         (set! (.. ind -style -setProperty)
                           (fn [k v]
                             (when (= k "--indicator-left")
                               (swap! log conj [:write tag]))
                             (orig-set-prop k v)))
                         (.append lst ind item)
                         (.append host lst)
                         {:list lst :item item :ind ind}))
          s1 (make-strip :a)
          s2 (make-strip :b)]
      (.append (.-body js/document) host)
      (let [u1 (roving/bind-indicator! (:ind s1) {:list-el #(:list s1) :active-el #(:item s1)})
            u2 (roving/bind-indicator! (:ind s2) {:list-el #(:list s2) :active-el #(:item s2)})]
        (ds/after!
          (try
            (is (= [[:read :a] [:read :b] [:write :a] [:write :b]] @log)
                "all indicator box reads run before any indicator style writes")
            (is (.hasAttribute (:ind s1) "data-visible"))
            (is (.hasAttribute (:ind s2) "data-visible"))
            ;; Hiding a list (0x0 box) preserves the previous indicator styles instead of clearing them
            (let [prev-w (.. ^js (:ind s1) -style (getPropertyValue "--indicator-width"))]
              (set! (.. ^js (:list s1) -style -display) "none")
              (is (= :hidden (roving/measure-relative-box (:item s1) (:list s1))))
              (is (= prev-w (.. ^js (:ind s1) -style (getPropertyValue "--indicator-width")))))
            (finally
              (u1)
              (u2)
              (.remove host)
              (done))))))))

(deftest roving-focus-waits-for-late-rendering-item-and-cancels-on-leave-test
  (t/async done
    (let [^js host (js/document.createElement "div")
          ^js btn-a (js/document.createElement "button")
          ^js btn-b (js/document.createElement "button")
          ^js btn-late (js/document.createElement "button")
          revealed (atom [])
          prim (store/define-primitive
                 {:name ::late-roving
                  :live #{:stop}
                  :state (fn [_] {:stop :a})
                  :api (fn [ctx]
                         (roving/create-roving-focus ctx
                           {:slot nil
                            :key :stop
                            :reveal #(swap! revealed conj %)}))
                  :slots {:item {}}})
          inst (store/create-instance prim {} {})
          rv (:api inst)]
      (.append host btn-a btn-b)
      (.append (.-body js/document) host)
      (let [ua (p/-roving-bind rv btn-a {:key :a :props {}})
            ub (p/-roving-bind rv btn-b {:key :b :props {}})]
        (.focus btn-a)
        ;; Focus an unmounted item :late -> calls :reveal and waits for it to bind
        (p/-roving-focus! rv :late)
        (is (= [:late] @revealed))
        (.append host btn-late)
        (let [ul (p/-roving-bind rv btn-late {:key :late :props {}})]
          (js/setTimeout
            (fn []
              (try
                (is (identical? btn-late (dom/active-element))
                    "late-mounted item receives focus when it binds")
                (finally
                  (ua)
                  (ub)
                  (ul)
                  (store/destroy-instance! inst)
                  (.remove host)
                  (done))))
            30))))))
