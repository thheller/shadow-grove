(ns shadow.grove.ui.behavior.behaviors-test
  "Pure CLJS tests for `shadow.grove.ui.behavior.*` algorithms
   (undo, gesture physics, spatial focus, text matching, shortcuts, tree, cell-range TSV,
   reorder/tree-reorder/transfer, resize, spans, scroll-picker, virtualizer, hidden-attrs, SSR prefs;
   runs in both Node `:node-test` and Chromium `:test`)."
  (:require
    [cljs.test :refer (deftest is testing)]
    [shadow.grove :as sg]
    [shadow.grove.protocols :as gp]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.behavior.focus :as focus]
    [shadow.grove.ui.behavior.gesture :as gesture]
    [shadow.grove.ui.behavior.layers :as layers]
    [shadow.grove.ui.behavior.mobile :as mobile]
    [shadow.grove.ui.behavior.preferences :as prefs]
    [shadow.grove.ui.behavior.reorder :as reorder]
    [shadow.grove.ui.behavior.resize :as resize]
    [shadow.grove.ui.behavior.scroll-picker :as scroll-picker]
    [shadow.grove.ui.behavior.selection :as selection]
    [shadow.grove.ui.behavior.shortcuts :as shortcuts]
    [shadow.grove.ui.behavior.spans :as spans]
    [shadow.grove.ui.behavior.text :as text]
    [shadow.grove.ui.behavior.transfer :as transfer]
    [shadow.grove.ui.behavior.tree :as tree]
    [shadow.grove.ui.behavior.tree-reorder :as tree-reorder]
    [shadow.grove.ui.behavior.undo :as undo]
    [shadow.grove.ui.behavior.virtualizer :as virtualizer]
    [shadow.grove.ui.store :as store]))

(deftest undo-stack-kernel-test
  (testing "create-undo-stack supports grouping, seal, undo/redo, limit, map, and reset"
    (let [u (undo/create-undo-stack "a" {:limit 3 :group-delay 500})]
      (is (false? (undo/can-undo? u)))
      (is (false? (undo/can-redo? u)))
      (undo/record! u "ab" {:group :type :time 100})
      (undo/record! u "abc" {:group :type :time 250})
      (is (= "a" (undo/undo! u)))
      (is (= "abc" (undo/redo! u)))
      (undo/seal! u)
      (undo/record! u "abcd" {:group :type :time 300})
      (undo/record! u "abcde" {:time 350})
      (undo/record! u "abcdef" {:time 400})
      ;; limit 3 keeps 4 total snapshots (initial + 3 edits): ["abc" "abcd" "abcde" "abcdef"]
      (is (= "abcde" (undo/undo! u)))
      (is (= "abcd" (undo/undo! u)))
      (is (= "abc" (undo/undo! u)))
      (is (nil? (undo/undo! u)))
      (undo/map-entries! u #(.toUpperCase %))
      (is (= "ABCD" (undo/redo! u)))
      (undo/reset! u "fresh")
      (is (false? (undo/can-undo? u)))
      (is (false? (undo/can-redo? u)))))

  (testing "UndoStack implements IDeref, IWatchable, and IRefDestroy"
    (let [u (undo/create-undo-stack "a")
          seen (atom [])]
      (is (= {:current "a" :can-undo? false :can-redo? false :index 0 :count 1} @u))
      (add-watch u ::test (fn [_ _ _ nxt] (swap! seen conj [(:current nxt) (:can-undo? nxt) (:can-redo? nxt)])))
      (undo/record! u "b")
      (undo/undo! u)
      (undo/redo! u)
      (undo/reset! u "z")
      (is (= [["b" true false]
              ["a" false true]
              ["b" true false]
              ["z" false false]]
             @seen))
      (gp/-ref-destroy! u)
      (undo/record! u "ignored")
      (is (= 4 (count @seen)) "IRefDestroy cleared watches"))))

(deftest gesture-physics-kernel-test
  (testing "velocity tracker measures steady velocity and respects stale-after / max-speed"
    (let [vt (gesture/create-velocity-tracker {:max-speed 5 :stale-after 40})]
      (gesture/track-sample! vt 0 0)
      (gesture/track-sample! vt 10 20)
      (gesture/track-sample! vt 20 40)
      (gesture/track-sample! vt 30 60)
      (is (< (js/Math.abs (- (gesture/current-velocity vt 35) 2.0)) 1e-6))
      (is (= 0.0 (gesture/current-velocity vt 100)))
      (gesture/reset-tracker! vt)
      (is (= 0.0 (gesture/current-velocity vt 100)))))

  (testing "momentum projection and snap target selection"
    (is (< (js/Math.abs (- (gesture/project-distance 1.0 0.99) 99.0)) 1e-6))
    (is (= 2 (gesture/choose-snap-target {:extent 10 :velocity 2.0 :candidates [0 100 200] :rate 0.99})))
    (is (= 1 (gesture/choose-snap-target {:extent 10 :velocity 2.0 :candidates [0 100 200] :rate 0.99 :skip-snap-points? false}))))

  (testing "analytical damped spring solves underdamped, critically damped, and overdamped cases"
    (doseq [zeta [0.6 1.0 1.4]]
      (let [s (gesture/solve-spring 0.3 zeta 100.0 0.0)
            st (gesture/settle-time s)]
        (is (< (js/Math.abs (- ((:position s) 0) 100.0)) 1e-6))
        (is (< st 3000))
        (is (< (js/Math.abs ((:position s) st)) 0.6))
        (is (re-find #"^linear\(" (gesture/spring-linear-easing s 0 100 st))))))

  (testing "rubber-band is monotonic, bounded, and invertible"
    (is (= 0.0 (gesture/rubber-band -5 200)))
    (let [shown (gesture/rubber-band 100 200)
          recovered (gesture/rubber-band-inverse shown 200)]
      (is (and (pos? shown) (< shown 100)))
      (is (< (js/Math.abs (- recovered 100.0)) 1e-6))
      (is (pos? (gesture/rubber-band-slope 100 200)))))

  (testing "sector-of handles dead zone and clockwise compass sectors"
    (is (= -1 (gesture/sector-of 5 5 4)))
    (is (= 0 (gesture/sector-of 0 -50 4)))   ;; up
    (is (= 1 (gesture/sector-of 50 0 4)))    ;; right
    (is (= 2 (gesture/sector-of 0 50 4)))    ;; down
    (is (= 3 (gesture/sector-of -50 0 4))))) ;; left

(deftest spatial-text-shortcuts-and-hints-kernel-test
  (testing "nearest-in-direction prefers targets inside the directional cone"
    (let [origin {:left 100 :top 100 :right 120 :bottom 120}
          cands [{:key :right-aligned :rect {:left 200 :top 100 :right 220 :bottom 120}}
                 {:key :right-off-axis :rect {:left 130 :top 250 :right 150 :bottom 270}}
                 {:key :left :rect {:left 10 :top 100 :right 30 :bottom 120}}]]
      (is (= :right-aligned (focus/nearest-in-direction origin cands [1 0])))
      (is (= :left (focus/nearest-in-direction origin cands [-1 0])))
      (is (nil? (focus/nearest-in-direction origin cands [0 -1])))))

  (testing "locale normalization, match-ranges, match-segments, fuzzy-score, and input-hints"
    (is (= "en-US" (text/to-locale "en_US.UTF-8")))
    (is (nil? (text/to-locale "en--US")))
    (is (= [{:start 6 :end 10}] (text/match-ranges "Hello café world" "cafe" :contains)))
    (is (= [{:text "Hello " :match? false}
            {:text "café" :match? true}
            {:text " world" :match? false}]
           (text/match-segments "Hello café world" (text/match-ranges "Hello café world" "cafe" :contains))))
    (is (= [{:start 0 :end 1} {:start 6 :end 7}] (text/match-ranges "Hello World" "hw" :fuzzy)))
    (is (= 1.0 (text/fuzzy-score "Alpha" "alpha")))
    (is (> (text/fuzzy-score "Alpha Beta" "alpha") (text/fuzzy-score "My Alpha" "alpha")))
    (is (> (text/fuzzy-filter {:label "Settings" :keywords ["preferences"]} "pref") 0.8))
    (is (= "email" (:inputmode (text/input-hints :email))))
    (is (= "done" (:enterkeyhint (text/input-hints :email {:enter :done})))))

  (testing "shortcut parsing, formatting, ARIA, and matching"
    (is (= "Meta+K" (shortcuts/aria-keyshortcuts "mod+k" true)))
    (is (= "Control+K" (shortcuts/aria-keyshortcuts "mod+k" false)))
    (is (= "\u2066\u2318K\u2069" (shortcuts/format-shortcut "mod+k" true)))
    (is (= "\u2066Ctrl+K\u2069" (shortcuts/format-shortcut "mod+k" false)))
    (is (true? (shortcuts/matches-shortcut? #js {:key "k" :code "KeyK" :metaKey true :ctrlKey false :altKey false :shiftKey false} "mod+k" true)))
    (is (false? (shortcuts/matches-shortcut? #js {:key "k" :code "KeyK" :metaKey true :ctrlKey false :altKey false :shiftKey false} "mod+k" false)))
    (is (true? (shortcuts/has-command-modifier? "mod+b")))
    (is (false? (shortcuts/has-command-modifier? "shift+a")))
    (is (true? (shortcuts/shortcut-allowed? 5 3)))
    (is (false? (shortcuts/shortcut-allowed? 1 3)))))

(deftest shortcuts-init-test
  (testing "shortcuts/init! registers on rt-ref without ::sg/env-init, supports tx-env fx and per-runtime platform"
    (let [rt-a (sg/get-runtime ::shortcuts-unit-test-rt-a)
          rt-b (sg/get-runtime ::shortcuts-unit-test-rt-b)
          _ (is (nil? (shortcuts/get-registry rt-a)))
          _ (is (thrown? js/Error (shortcuts/list-shortcuts rt-a)))
          res (shortcuts/init! rt-a {:platform :apple})
          _ (shortcuts/init! rt-b {:platform :other})
          reg (shortcuts/get-registry rt-a)]
      (is (identical? rt-a res))
      (is (some? reg))
      (is (empty? (::sg/env-init @rt-a)))
      (is (identical? reg (::shortcuts/registry @rt-a)))
      (is (identical? reg (shortcuts/get-registry {::sg/runtime-ref rt-a})))
      (is (identical? reg (shortcuts/get-registry ::shortcuts-unit-test-rt-a)))
      (is (nil? (shortcuts/get-registry {::shortcuts/registry reg})))
      ;; Per-runtime platform isolation
      (is (true? (shortcuts/is-apple? rt-a)))
      (is (false? (shortcuts/is-apple? rt-b)))
      ;; Hot-reload reconfigures in place without replacing registry
      (is (identical? rt-a (shortcuts/init! rt-a {:platform :other})))
      (is (identical? reg (shortcuts/get-registry rt-a)))
      (is (false? (shortcuts/is-apple? rt-a)))
      (shortcuts/set-platform! rt-a :apple)
      (is (true? (shortcuts/is-apple? rt-a)))
      ;; Pure tx-env queues ::shortcuts/fx
      (let [tx-out (shortcuts/set-scope! {::sg/fx []} :nav true)]
        (is (= [[::shortcuts/fx [:set-scope :nav true]]] (::sg/fx tx-out))))
      ;; Direct fx-env executes immediately
      (let [fx-env {::sg/fx [] :transact! (fn [_]) ::sg/runtime-ref rt-a}]
        (shortcuts/set-scope! fx-env :nav true)
        (is (= [] (::sg/fx fx-env)))
        (is (true? (shortcuts/scope-active? rt-a :nav)))
        (is (false? (shortcuts/scope-active? rt-b :nav))))
      (shortcuts/destroy-shortcuts! rt-a)
      (shortcuts/destroy-shortcuts! rt-b)
      (is (nil? (shortcuts/get-registry rt-a))))))

(deftest runtime-scoped-prefs-announcer-layers-text-and-sheet-test
  (testing "preferences/init! stores solely on rt-ref, supports tx-env fx, cycle-pref!, and IRefDestroy"
    (let [rt-ref (sg/get-runtime ::prefs-unit-test-rt)
          _ (is (nil? (prefs/get-pref rt-ref ::density)))
          _ (prefs/init! rt-ref ::density
              #(prefs/create-preference {:attribute "data-density"
                                         :values ["compact" "comfortable" "spacious"]
                                         :default-value "comfortable"}))
          p (prefs/get-pref rt-ref ::density)]
      (is (some? p))
      (is (empty? (::sg/env-init @rt-ref)))
      (is (identical? p (prefs/get-pref {::sg/runtime-ref rt-ref} ::density)))
      (let [tx-out (-> {::sg/fx []}
                       (prefs/set-pref! ::density "compact")
                       (prefs/cycle-pref! ::density))]
        (is (= [[::prefs/fx [:set ::density "compact" nil]]
                [::prefs/fx [:cycle ::density nil]]]
               (::sg/fx tx-out))))
      (is (= "spacious" (prefs/cycle-pref! rt-ref ::density)))
      (is (= "spacious" (:value @p)))
      (is (= "compact" (prefs/cycle-pref! rt-ref ::density)))
      (is (true? (prefs/set-pref! {::sg/runtime-ref rt-ref} ::density "comfortable")))
      (is (= "comfortable" (:value @p)))
      ;; IRefDestroy clears watches on Preference/ColorScheme/PointerKind
      (let [seen (atom [])]
        (add-watch p ::w (fn [_ _ _ nxt] (swap! seen conj (:value nxt))))
        (prefs/set-pref! rt-ref ::density "compact")
        (is (= ["compact"] @seen))
        (gp/-ref-destroy! p)
        (prefs/set-pref! rt-ref ::density "spacious")
        (is (= ["compact"] @seen)))))

  (testing "dom/announce! supports per-runtime isolation and pure tx-env fx queueing"
    (let [rt-a (sg/get-runtime ::announcer-rt-a)
          rt-b (sg/get-runtime ::announcer-rt-b)
          log-a (atom [])
          log-b (atom [])]
      (dom/init-announcer! rt-a {:announcer (fn [txt prio] (swap! log-a conj [txt prio]))})
      (dom/set-announcer! rt-b (fn [txt prio] (swap! log-b conj [txt prio])))
      (let [tx-out (-> {::sg/fx []}
                       (dom/announce! "Saved")
                       (dom/announce! "Alert" {:priority :assertive})
                       (dom/announce! nil))]
        (is (= [[::dom/announce ["Saved" nil]]
                [::dom/announce ["Alert" {:priority :assertive}]]]
               (::sg/fx tx-out))))
      (dom/announce! {::sg/runtime-ref rt-a} "Hello A")
      (dom/announce! rt-b "Hello B" {:priority :assertive})
      (is (= [["Hello A" :polite]] @log-a))
      (is (= [["Hello B" :assertive]] @log-b))
      (dom/set-announcer! rt-a nil)
      (dom/set-announcer! rt-b nil)))

  (testing "layers realms and text match locales are isolated per rt-ref"
    (let [rt-a (sg/get-runtime ::realm-rt-a)
          rt-b (sg/get-runtime ::realm-rt-b)
          pop-a (layers/push-layer! {:active? (constantly true) :modal? true} rt-a)]
      (try
        (is (= 1 (count (layers/active-layers rt-a))))
        (is (= 0 (count (layers/active-layers rt-b))))
        (finally
          (pop-a)))
      (is (= 0 (count (layers/active-layers rt-a)))))
    (let [rt-tr (sg/get-runtime ::locale-rt-tr)
          rt-en (sg/get-runtime ::locale-rt-en)]
      (text/set-match-locale! rt-tr "tr")
      (text/set-match-locale! rt-en "en")
      (is (= "ı" (text/fold-text "I" rt-tr)) "Turkish locale folds I -> dotless ı on rt-tr")
      (is (= "i" (text/fold-text "I" rt-en)) "English locale folds I -> i on rt-en")
      (text/set-match-locale! rt-tr nil)
      (text/set-match-locale! rt-en nil)))

  (testing "mobile/create-sheet-media implements IDeref, IWatchable, and IRefDestroy"
    (let [mql-state (atom {:matches false :listeners []})
          fake-mql #js {:addEventListener (fn [_ cb] (swap! mql-state update :listeners conj cb))
                        :removeEventListener (fn [_ cb] (swap! mql-state update :listeners #(filterv (fn [x] (not (identical? x cb))) %)))}
          _ (js/Object.defineProperty fake-mql "matches"
              #js {:get (fn [] (:matches @mql-state)) :configurable true})
          fake-view #js {:matchMedia (fn [_] fake-mql)}
          sm (mobile/create-sheet-media {:view fake-view})
          seen (atom [])]
      (is (false? @sm))
      (add-watch sm ::w (fn [_ _ _ nxt] (swap! seen conj nxt)))
      (is (= 1 (count (:listeners @mql-state))))
      (swap! mql-state assoc :matches true)
      (doseq [cb (:listeners @mql-state)] (cb))
      (is (true? @sm))
      (is (= [true] @seen))
      (gp/-ref-destroy! sm)
      (is (= 0 (count (:listeners @mql-state))) "IRefDestroy removed matchMedia change listener"))))

(deftest tree-selection-dnd-resize-spans-and-prefs-kernel-test
  (testing "tree collection, tree-from-paths, visible-tree-rows, and hierarchical checked states"
    (let [nested (tree/tree-from-paths ["src/app.cljs" "src/ui/btn.cljs" "README.md" "empty/"])
          nodes (tree/tree-data-nodes nested)
          tc (tree/create-tree-collection nodes)]
      ;; Folders sorted before files
      (is (= ["src" "empty" "README.md"] (tree/tree-children tc nil)))
      (is (true? (tree/tree-branch? tc "empty")))
      (is (= 3 (tree/tree-level tc "src/ui/btn.cljs")))
      (is (= ["src" "src/ui"] (tree/tree-ancestors tc "src/ui/btn.cljs")))
      (is (= ["src" "src/ui" "src/app.cljs" "empty" "README.md"] (tree/tree-visible tc ["src"])))
      (is (= 5 (count (tree/visible-tree-rows nested ["src"]))))
      ;; Hierarchical tri-state checking
      (let [after-one (tree/toggle-tree-checked tc [] "src/ui/btn.cljs" {:strategy :leaf})
            st1 (tree/tree-checked-states tc after-one :leaf)]
        (is (= ["src/ui/btn.cljs"] after-one))
        (is (true? (st1 "src/ui/btn.cljs")))
        (is (true? (st1 "src/ui")))
        (is (= :indeterminate (st1 "src")))
        (is (false? (st1 "README.md"))))
      (let [collapsed (tree/toggle-tree-checked tc [] "src" {:strategy :collapsed})]
        (is (= ["src"] collapsed)))
      (let [indep (tree/toggle-tree-checked tc [] "src" {:strategy :independent})]
        (is (= ["src"] indep)))))

  (testing "TSV cells->text and text->cells round-trip with quoting and CRLF"
    (let [grid [["a" "b\tc"] ["line1\nline2" "say \"hi\""]]
          tsv (selection/cells->text grid)]
      (is (= grid (selection/text->cells tsv)))
      (is (= [["1" "2"] ["3" "4"]] (selection/text->cells "1\t2\r\n3\t4\r\n")))
      (is (= "2 rows by 3 columns selected"
             (selection/cell-range-message {:top 0 :left 0 :bottom 1 :right 2})))))

  (testing "reorder, tree-reorder, and transfer pure operations"
    (is (= [:b :c :a] (reorder/moved-to [:a :b :c] :a 2)))
    (is (= [:a :c :b :d] (reorder/moved-to [:a :b :c :d] [:a :c] 0)))
    (is (= 2 (reorder/drop-index [10 30 50] 35)))
    (is (= 3 (reorder/columns-of [0 0 0 40 40 40])))
    (let [rows [{:key :a :depth 0}
                {:key :a1 :depth 1}
                {:key :b :depth 0}]]
      (is (= 2 (tree-reorder/subtree-end rows 0)))
      (is (= [{:key :b :depth 0} {:key :a :depth 1} {:key :a1 :depth 2}]
             (tree-reorder/placed-rows rows :a nil 1))))
    (let [lists {:todo [:a :b] :done [:c]}]
      (is (= :todo (transfer/list-with lists :b)))
      (is (= {:todo [:a] :done [:b :c]} (transfer/transferred lists :b :done 0)))))

  (testing "resize-box handles corners, bounds, aspect ratio, and move"
    (let [box {:x 10 :y 20 :width 100 :height 50}]
      (is (= {:x 10.0 :y 20.0 :width 120.0 :height 60.0}
             (resize/resize-box box :se 20 10)))
      (is (= {:x 30.0 :y 20.0 :width 80.0 :height 50.0}
             (resize/resize-box box :w 20 0)))
      (is (= {:x 50.0 :y 20.0 :width 100 :height 50}
             (resize/resize-box box :move 100 0 {:bounds {:left 0 :top 0 :right 150 :bottom 200}})))
      (let [locked (resize/resize-box box :e 50 0 {:aspect 2.0})]
        (is (= 150.0 (:width locked)))
        (is (= 75.0 (:height locked))))))

  (testing "spans overlap check & lane stacking"
    (let [sps [{:id :a :track :mon :start 9 :end 11}
               {:id :b :track :mon :start 10 :end 12}
               {:id :c :track :mon :start 11 :end 13}
               {:id :d :track :mon :start 14 :end 15}]
          lanes (spans/stack-spans sps)]
      (is (false? (spans/span-free? sps {:id :x :track :mon :start 10 :end 11})))
      (is (true? (spans/span-free? sps {:id :x :track :mon :start 13 :end 14})))
      (is (= {:lane 0 :lanes 2} (get lanes :a)))
      (is (= {:lane 1 :lanes 2} (get lanes :b)))
      (is (= {:lane 0 :lanes 2} (get lanes :c)))
      (is (= {:lane 0 :lanes 1} (get lanes :d)))))

  (testing "scroll-picker math, headless virtualizer windowing, hidden-attrs, and SSR preferences"
    (is (= 1.5 (scroll-picker/picker-position [0 40 80 120] 60)))
    (is (= 2 (scroll-picker/nearest-enabled 1.2 4 #(= % 1))))
    (let [v (virtualizer/create-virtualizer
              {:count (constantly 100)
               :estimate (constantly 40)
               :overscan 1
               :keep (constantly [50])})]
      (virtualizer/virtual-set-viewport! v 0 120)
      (is (= 4000.0 (virtualizer/virtual-size v)))
      (is (= [0 1 2 3 50] (mapv :index (virtualizer/virtual-items v)))))
    (is (= {:hidden "until-found"} (layers/hidden-attrs false true)))
    (is (= {:hidden nil} (layers/hidden-attrs true true)))
    (let [cookie-stor (prefs/create-cookie-storage "theme" {:cookie "other=1; theme=dark"})
          pref (prefs/create-preference {:attribute "data-theme"
                                         :values ["light" "dark"]
                                         :default-value "light"
                                         :storage cookie-stor})]
      (if (and (exists? js/window) (exists? js/document))
        (is (= "light" (:value (prefs/pref-get pref))))
        (is (= "dark" (:value (prefs/pref-get pref)))))
      (is (re-find #"data-theme" (prefs/preferences-script [pref]))))
    (is (= "dark" (prefs/color-scheme-of "\"dark\"")))
    (is (= {:pointer :coarse :hover :none} (prefs/pointer-kind-of "?1"))))

  (testing "punctuation shortcuts held with Option/Shift match by physical key code"
    (let [opt-comma #js {:key "≤" :code "Comma" :altKey true :metaKey false :ctrlKey false :shiftKey false}
          shift-comma #js {:key "<" :code "Comma" :altKey false :metaKey false :ctrlKey false :shiftKey true}]
      (is (true? (shortcuts/matches-shortcut? opt-comma "alt+," true)))
      (is (true? (shortcuts/matches-shortcut? shift-comma "shift+," false)))))

  (testing "tree-reorder depth-range refuses illegal slots under max-depth without reparenting neighbors"
    (let [rng (tree-reorder/depth-range {:key :a :depth 0} {:key :b :depth 2} 1)]
      (is (> (:min rng) (:max rng))))
    (let [rows [{:key :p :depth 0}
                {:key :c1 :depth 1}
                {:key :c2 :depth 2}
                {:key :m :depth 0}
                {:key :mc :depth 1}]]
      ;; Block [:m :mc] has height 1 so under max-depth 2 its max root depth is 1,
      ;; which cannot sit before :c2 (depth 2) without reparenting :c2.
      (is (= rows (tree-reorder/placed-rows rows :m :c2 1 2)))))

  (testing "resize edge handles support Home, End, PageUp, PageDown"
    (let [prim (store/define-primitive
                 {:name ::resize-edge-keys
                  :state (fn [_] {:boxes {:b {:x 10 :y 20 :width 100 :height 60}} :resize-draft nil})
                  :api (fn [ctx]
                         (resize/create-resize ctx
                           {:key :boxes
                            :step (constantly 5)
                            :large-step (constantly 25)
                            :min (constantly {:width 40 :height 20})
                            :max (constantly {:width 200 :height 150})
                            :set (fn [nxt _] (store/store-set! (:store ctx) {:boxes nxt}) true)}))
                  :slots {:handle {}}})
          inst (store/create-instance prim {} {})
          rz (:api inst)
          mk-ev (fn [k]
                  (let [pd (volatile! false)]
                    #js {:key k :altKey false :metaKey false :ctrlKey false :shiftKey false
                         :target nil :preventDefault #(vreset! pd true)}))]
      ;; PageUp on :e grows width by large-step (25) -> 125
      (is (true? (resize/resize-keydown! rz (mk-ev "PageUp") :b :e)))
      (is (= 125.0 (:width (:b (:boxes (store/store-get (:store inst)))))))
      ;; PageDown on :e shrinks width by large-step (25) -> 100
      (is (true? (resize/resize-keydown! rz (mk-ev "PageDown") :b :e)))
      (is (= 100.0 (:width (:b (:boxes (store/store-get (:store inst)))))))
      ;; Home jumps to min width (40); End jumps to max width (200)
      (is (true? (resize/resize-keydown! rz (mk-ev "Home") :b :e)))
      (is (= 40.0 (:width (:b (:boxes (store/store-get (:store inst)))))))
      (is (true? (resize/resize-keydown! rz (mk-ev "End") :b :e)))
      (is (= 200.0 (:width (:b (:boxes (store/store-get (:store inst)))))))
      ;; Corner handle ignores Home/End/Page keys
      (is (false? (resize/resize-keydown! rz (mk-ev "End") :b :se)))
      (store/destroy-instance! inst)))

  (testing "transfer multi-item group move and :step callback"
    (is (= {:a [:a2] :b [:b1 :a1 :a3]}
           (transfer/transferred-keys {:a [:a1 :a2 :a3] :b [:b1]} [:a1 :a3] :b 1)))
    (let [steps (atom 0)
          commits (atom [])
          prim (store/define-primitive
                 {:name ::transfer-group-test
                  :state (fn [_] {:lists {:todo [:t1 :t2 :t3] :done [:d1]} :transfer-draft nil})
                  :api (fn [ctx]
                         (transfer/create-transfer ctx
                           {:key :lists
                            :group (fn [k] (when (= k :t1) [:t1 :t3]))
                            :step (fn [commit!] (swap! steps inc) (commit!))
                            :set (fn [nxt details]
                                   (swap! commits conj details)
                                   (store/store-set! (:store ctx) {:lists nxt})
                                   true)}))
                  :slots {:item {}}})
          inst (store/create-instance prim {} {})
          tf (:api inst)]
      (is (true? (transfer/transfer-grab! tf :t1)))
      (is (true? (transfer/transfer-moving? tf (store/store-get (:store inst)) :t3))
          "grouped sibling :t3 is marked moving")
      (is (true? (transfer/transfer-move-to! tf :done 1)))
      (transfer/transfer-drop! tf nil)
      (is (= {:todo [:t2] :done [:d1 :t1 :t3]} (:lists (store/store-get (:store inst)))))
      (is (= [{:key :t1 :from :todo} {:key :t3 :from :todo}] (:moved (last @commits))))
      (is (pos? @steps) ":step callback wrapped draft writes")
      (store/destroy-instance! inst))))
