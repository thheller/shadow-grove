(ns shadow.grove.ui.behavior.behaviors-test
  "Pure CLJS tests for `shadow.grove.ui.behavior.*` algorithms
   (undo, gesture physics, spatial focus, text matching, shortcuts, tree, cell-range TSV,
   reorder/tree-reorder/transfer, resize, spans, scroll-picker, virtualizer, hidden-attrs, SSR prefs;
   runs in both Node `:node-test` and Chromium `:test`)."
  (:require
    [cljs.test :refer (deftest is testing)]
    [shadow.grove :as sg]
    [shadow.grove.ui.behavior.focus :as focus]
    [shadow.grove.ui.behavior.gesture :as gesture]
    [shadow.grove.ui.behavior.layers :as layers]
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
    [shadow.grove.ui.behavior.virtualizer :as virtualizer]))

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
      (is (false? (undo/can-redo? u))))))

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
  (testing "shortcuts/init! registers on rt-ref without ::sg/env-init and resolves via ::sg/runtime-ref"
    (let [rt-ref (sg/get-runtime ::shortcuts-unit-test-rt)
          _ (is (nil? (shortcuts/get-registry rt-ref)))
          res (shortcuts/init! rt-ref)
          reg (shortcuts/get-registry rt-ref)]
      (is (identical? rt-ref res))
      (is (some? reg))
      (is (empty? (::sg/env-init @rt-ref)))
      (is (identical? reg (::shortcuts/registry @rt-ref)))
      (is (identical? reg (shortcuts/get-registry {::sg/runtime-ref rt-ref})))
      (is (identical? reg (shortcuts/get-registry ::shortcuts-unit-test-rt)))
      (is (nil? (shortcuts/get-registry {::shortcuts/registry reg})))
      (is (identical? rt-ref (shortcuts/init! rt-ref)))
      (is (identical? reg (shortcuts/get-registry rt-ref)))
      (is (empty? (::sg/env-init @rt-ref)))
      (shortcuts/destroy-shortcuts! rt-ref))))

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
    (is (= {:pointer :coarse :hover :none} (prefs/pointer-kind-of "?1")))))
