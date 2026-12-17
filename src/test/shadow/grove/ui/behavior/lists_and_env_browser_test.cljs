(ns shadow.grove.ui.behavior.lists-and-env-browser-test
  "Browser integration tests for virtualizer, stick-to-bottom, scroll-picker, inline-edit,
   async-options, preferences, color-scheme, pointer-kind, and mobile viewport behaviors."
  (:require
    [cljs.test :as t :refer (deftest is)]
    [shadow.grove :as sg :refer (defc deftx <<)]
    [shadow.grove.ui :as ui]
    [shadow.grove.ui.test-helpers :refer (wait-ms mount-test! run-steps! dispatch-key!)]
    [shadow.grove.ui.behavior.async-options :as async-options]
    [shadow.grove.ui.behavior.inline-edit :as inline-edit]
    [shadow.grove.ui.behavior.layers :as layers]
    [shadow.grove.ui.behavior.mobile :as mobile]
    [shadow.grove.ui.behavior.preferences :as prefs]
    [shadow.grove.ui.behavior.scroll-picker :as scroll-picker]
    [shadow.grove.ui.behavior.stick-to-bottom :as stick]
    [shadow.grove.ui.behavior.undo :as undo]
    [shadow.grove.ui.behavior.virtualizer :as virtualizer]
    [shadow.grove.ui.store :as store]))

(deftest lists-async-preferences-and-mobile-browser-test
  (let [host (js/document.createElement "div")
        _ (js/document.body.appendChild host)
        ;; 1. Virtualizer connected to real scroller
        v-scroller (js/document.createElement "div")
        v-inner (js/document.createElement "div")
        _ (do (set! (.. v-scroller -style -cssText) "height:100px;width:200px;overflow:auto")
              (set! (.. v-inner -style -cssText) "height:2000px")
              (.appendChild v-scroller v-inner)
              (.appendChild host v-scroller))
        virt (virtualizer/create-virtualizer {:count (constantly 50) :estimate (constantly 40) :overscan 1})
        un-virt (virtualizer/virtual-connect virt v-scroller)
        ;; 2. Stick-to-bottom
        s-scroller (js/document.createElement "div")
        _ (do (set! (.. s-scroller -style -cssText) "height:100px;width:200px;overflow:auto")
              (dotimes [i 10]
                (let [row (js/document.createElement "div")]
                  (set! (.. row -style -cssText) "height:30px")
                  (set! (.-textContent row) (str "msg-" i))
                  (.appendChild s-scroller row)))
              (.appendChild host s-scroller))
        stb (stick/create-stick-to-bottom {:threshold 20})
        un-stb (stick/stick-connect stb s-scroller)
        ;; 3. Scroll picker
        p-list (js/document.createElement "div")
        _ (do (set! (.. p-list -style -cssText) "height:120px;width:100px;overflow:auto")
              (dotimes [i 6]
                (let [opt (js/document.createElement "div")]
                  (.setAttribute opt "role" "option")
                  (when (= i 0) (.setAttribute opt "aria-selected" "true"))
                  (when (= i 2) (.setAttribute opt "aria-disabled" "true"))
                  (set! (.. opt -style -cssText) "height:40px")
                  (set! (.-textContent opt) (str "opt-" i))
                  (.appendChild p-list opt)))
              (.appendChild host p-list))
        picked (atom [])
        un-picker (scroll-picker/bind-scroll-picker! p-list
                    {:on-select (fn [idx _] (swap! picked conj idx))})
        ;; 4. Inline edit
        committed (atom nil)
        ie-prim (store/define-primitive
                  {:name ::ie-test
                   :state (fn [_] {:editing nil})
                   :api (fn [ctx]
                          (inline-edit/create-inline-edit ctx
                            {:key :editing
                             :value (constantly "old")
                             :commit (fn [id txt _] (reset! committed [id txt]) true)}))
                   :slots {:input {}}})
        ie-inst (store/create-instance ie-prim {} {})
        ie (:api ie-inst)
        ie-inp (js/document.createElement "input")
        _ (.appendChild host ie-inp)
        ;; 5. Async options
        aborted (atom 0)
        ao (async-options/create-async-options
             (fn [q {:keys [signal page]}]
               (js/Promise.
                 (fn [resolve]
                   (.addEventListener signal "abort" (fn [] (swap! aborted inc)))
                   (js/setTimeout
                     (fn []
                       (resolve {:items [(str q "-p" page)] :has-more? (< page 1)}))
                     15))))
             {:debounce 10 :min-length 1})
        ;; 6. Preferences & Storage
        ls (prefs/create-local-storage "sg-ui-test-pref")
        _ (prefs/storage-remove! ls)
        pref (prefs/create-preference {:attribute "data-density"
                                       :values ["compact" "comfortable"]
                                       :default-value "comfortable"
                                       :storage ls})
        cs (prefs/create-color-scheme)
        pk (prefs/create-pointer-kind)
        ;; 7. Mobile viewport & avoid-keyboard
        vp-events (atom [])
        un-vp (mobile/bind-viewport! host {:on-change #(swap! vp-events conj %)})
        bar (js/document.createElement "div")
        _ (.appendChild host bar)
        un-ak (mobile/bind-avoid-keyboard! bar)]
    (t/async done
      (run-steps! done
        (fn []
          (un-virt) (un-stb) (un-picker) (un-vp) (un-ak)
          (prefs/storage-remove! ls)
          (store/destroy-instance! ie-inst)
          (.remove host))
        [(fn []
           ;; Virtualizer
           (is (= 2000.0 (virtualizer/virtual-size virt)))
           (virtualizer/virtual-scroll-to-index! virt 20 {:align :start})
           (is (>= (:index (first (virtualizer/virtual-items virt))) 19))

           ;; Stick-to-bottom starts at bottom and follows
           (is (true? (:following? (stick/stick-state stb))))
           (is (true? (:at-bottom? (stick/stick-state stb))))
           (stick/stick-release! stb)
           (set! (.-scrollTop s-scroller) 0)
           (let [row (js/document.createElement "div")]
             (set! (.. row -style -cssText) "height:40px")
             (.appendChild s-scroller row))

           ;; Scroll picker wrote --picker-offset on options and handles PageDown
           (is (seq (.. ^js (.-firstElementChild p-list) -style (getPropertyValue "--picker-offset"))))
           (dispatch-key! (.-firstElementChild p-list) "PageDown")
           (is (seq @picked))
           (is (not= 2 (last @picked)) "PageDown skips aria-disabled option 2")

           ;; Inline edit: type 'x' starts editing, bindInput sets value, Enter commits
           (is (true? (inline-edit/edit-keydown! ie (js/KeyboardEvent. "keydown" #js {:key "x" :cancelable true}) :row-1)))
           (let [unbind-in (inline-edit/edit-bind-input ie ie-inp)]
             (is (= "x" (.-value ie-inp)))
             (set! (.-value ie-inp) "updated")
             (is (true? (inline-edit/edit-input-keydown! ie (js/KeyboardEvent. "keydown" #js {:key "Enter" :cancelable true}))))
             (is (= [:row-1 "updated"] @committed))
             (is (nil? (inline-edit/edit-id ie (store/store-get (:store ie-inst)))))
             (unbind-in))

           ;; Preferences & Storage
           (is (true? (prefs/storage-available? ls)))
           (is (true? (prefs/pref-set! pref "compact")))
           (is (= "compact" (prefs/storage-get ls)))
           (is (= "compact" (:value (prefs/pref-get pref))))
           (is (contains? #{"light" "dark" "unknown"} (:system (prefs/color-scheme-get cs))))
           (is (keyword? (:pointer (prefs/pointer-kind-get pk))))

           ;; Mobile viewport
           (is (seq @vp-events))
           (is (seq (.. host -style (getPropertyValue "--visual-viewport-width"))))
           (is (boolean? (mobile/matches-sheet?)))

           ;; Async options: rapid query change debounces & loads, then loadMore appends page 1
           (async-options/async-set-query! ao "al")
           (async-options/async-set-query! ao "alp")
           (wait-ms 60))

         (fn []
           (is (= {:query "alp" :items ["alp-p0"] :status :idle :error nil :has-more? true}
                  (async-options/async-state ao)))
           (async-options/async-load-more! ao)
           (wait-ms 50))

         (fn []
           (is (= ["alp-p0" "alp-p1"] (:items (async-options/async-state ao))))
           (is (false? (:has-more? (async-options/async-state ao))))
           (is (true? (:unseen? (stick/stick-state stb))) "appended content while scrolled up marks :unseen?")
           (stick/stick-scroll-to-bottom! stb)
           (is (true? (:following? (stick/stick-state stb)))))]))))

(deftx cycle-density-tx! []
  [tx-env _ _]
  (prefs/cycle-pref! tx-env ::density))

(defc ui-behaviors-grove-harness [^:stable load-fn aborted-ref ao-ref stb-ref virt-ref undo-ref]
  (ref ao (async-options/create-async-options load-fn {:debounce 15}))
  (ref stb (stick/create-stick-to-bottom {:initial? true}))
  (ref virt (virtualizer/create-virtualizer {:count (constantly 10) :estimate (constantly 30)}))
  (ref stack (undo/create-undo-stack "init"))
  (bind density (prefs/watch ::density))
  (bind sheet? (mobile/sheet?))
  (bind ao-state (sg/watch ao))
  (bind stb-state (sg/watch stb))
  (bind virt-state (sg/watch virt))
  (bind undo-state (sg/watch stack))
  (bind _ (do
            (reset! ao-ref ao)
            (reset! stb-ref stb)
            (reset! virt-ref virt)
            (reset! undo-ref stack)))
  (render
    (<< [:div
         [:span {:data-test "pref-val"} (:value density)]
         [:span {:data-test "sheet-val"} (str sheet?)]
         [:span {:data-test "ao-status"} (name (:status ao-state))]
         [:span {:data-test "stb-follow"} (str (:following? stb-state))]
         [:span {:data-test "virt-size"} (str (:size virt-state))]
         [:span {:data-test "undo-flags"} (str (:can-undo? undo-state) ":" (:can-redo? undo-state))]
         [:div {:data-test "bound-virt" :style {:height "60px" :overflow "auto"} :ui/bind virt}
          [:div {:style {:height (str (:size virt-state) "px")}}]]
         [:div {:data-test "bound-stb" :style {:height "60px" :overflow "auto"} :ui/bind stb}]])))

(deftest behaviors-grove-reactive-and-destroy-test
  (let [aborted-ref (atom 0)
        ao-ref (atom nil)
        stb-ref (atom nil)
        virt-ref (atom nil)
        undo-ref (atom nil)
        ls (prefs/create-local-storage "sg-ui-env-pref-test")
        _ (prefs/storage-remove! ls)
        load-fn (fn [q {:keys [signal]}]
                  (js/Promise.
                    (fn [resolve]
                      (.addEventListener signal "abort" #(swap! aborted-ref inc))
                      (js/setTimeout #(resolve [(str q "-res")]) 80))))
        {:keys [rt-ref q unmount!]}
        (mount-test! nil
          #(prefs/init! % ::density
             (fn []
               (prefs/create-preference
                 {:attribute "data-density"
                  :values ["compact" "comfortable"]
                  :default-value "comfortable"
                  :storage ls})))
          (ui-behaviors-grove-harness load-fn aborted-ref ao-ref stb-ref virt-ref undo-ref))]
    (t/async done
      (run-steps! done
        (fn []
          (prefs/storage-remove! ls)
          (unmount!))
        [(fn []
           (is (empty? (::sg/env-init @rt-ref)) "prefs/init! stores on rt-ref without ::sg/env-init")
           (is (= "comfortable" (.-textContent (q "[data-test='pref-val']"))))
           (is (contains? #{"true" "false"} (.-textContent (q "[data-test='sheet-val']"))))
           (is (= "idle" (.-textContent (q "[data-test='ao-status']"))))
           (is (= "true" (.-textContent (q "[data-test='stb-follow']"))))
           (is (= "300" (.-textContent (q "[data-test='virt-size']"))))
           (is (= "false:false" (.-textContent (q "[data-test='undo-flags']"))))
           (is (identical? (q "[data-test='bound-virt']") (.-scroller ^js @virt-ref))
               ":ui/bind connected Virtualizer scroller")
           (is (identical? (q "[data-test='bound-stb']") (.-scroller ^js @stb-ref))
               ":ui/bind connected StickToBottom scroller")
           ;; IDeref & get-pref work directly on rt-ref
           (is (= "comfortable" (:value @(prefs/get-pref rt-ref ::density))))
           ;; Updating pref via deftx cycle-pref! invalidates (prefs/watch ::density)!
           (sg/run-tx! rt-ref (cycle-density-tx!))
           ;; Recording into UndoStack invalidates (sg/watch stack)
           (undo/record! @undo-ref "edit-1")
           ;; Start an async query, then trigger unmount to verify IRefDestroy cancels in-flight fetch
           (async-options/async-set-query! @ao-ref "hello")
           (stick/stick-release! @stb-ref)
           (wait-ms 30))
         (fn []
           (is (= "compact" (.-textContent (q "[data-test='pref-val']"))))
           (is (= "true:false" (.-textContent (q "[data-test='undo-flags']"))))
           (is (= "loading" (.-textContent (q "[data-test='ao-status']"))))
           (is (= "false" (.-textContent (q "[data-test='stb-follow']"))))
           ;; Virtualizer measure + destroy cleans up resizes ResizeObserver
           (let [row (js/document.createElement "div")]
             (virtualizer/virtual-measure @virt-ref 0 row)
             (is (some? (.-resizes ^js @virt-ref))))
           (unmount!)
           (is (= 1 @aborted-ref) "unmount via IRefDestroy canceled in-flight async fetch")
           (is (nil? (.-resizes ^js @virt-ref)) "IRefDestroy disconnected virtualizer ResizeObserver")
           (is (nil? (.-scroller ^js @virt-ref)) "unmount cleaned up :ui/bind on Virtualizer")
           (is (nil? (.-scroller ^js @stb-ref)) "unmount cleaned up :ui/bind on StickToBottom"))]))))

(deftest ios-scroll-lock-test
  (let [doc-el (.-documentElement js/document)
        body (.-body js/document)
        ;; iOS scroll lock fixes body & locks html, ref-counts, and is idempotent on double release
        unlock-1 (layers/lock-scroll! {:ios? true})
        unlock-2 (layers/lock-scroll! {:ios? true})]
    (is (= "hidden" (.. doc-el -style -overflow)))
    (is (= "100%" (.. doc-el -style -height)))
    (is (= "none" (.. doc-el -style -overscrollBehavior)))
    (is (= "fixed" (.. body -style -position)))
    (is (= "hidden" (.. body -style -overflow)))
    (unlock-1)
    (unlock-1) ;; double-call must not underflow ref-count
    (is (= "fixed" (.. body -style -position)) "second lock still active after duplicate release of first")
    (unlock-2)
    (is (= "" (.. doc-el -style -overflow)))
    (is (= "" (.. doc-el -style -height)))
    (is (= "" (.. body -style -position)))
    (is (= "" (.. body -style -overflow)))))
