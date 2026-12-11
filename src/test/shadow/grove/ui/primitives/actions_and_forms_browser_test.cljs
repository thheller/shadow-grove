(ns shadow.grove.ui.primitives.actions-and-forms-browser-test
  "Browser integration tests for Field, Fieldset, Button, and Toolbar composition."
  (:require
    [cljs.test :as t :refer (deftest is)]
    [shadow.grove :as sg :refer (defc <<)]
    [shadow.grove.ui.test-helpers :refer (wait-ms mount-test! run-steps! dispatch-key! dispatch-focus-event!)]
    [shadow.grove.ui :as ui]
    [shadow.grove.ui.behavior.focus :as focus]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.primitives.button :as button]
    [shadow.grove.ui.primitives.field :as field]
    [shadow.grove.ui.primitives.segmented-control :as segmented]
    [shadow.grove.ui.primitives.select :as select]
    [shadow.grove.ui.primitives.toggle :as toggle]
    [shadow.grove.ui.primitives.toolbar :as toolbar]))

;; 6.7 Field & Fieldset -------------------------------------------------------

(defc ui-field-harness [state-ref refs-atom]
  (ref f-explicit (ui/use field/primitive {:required? true}))
  (ref sel (ui/use select/primitive {:default-value :a}))
  (ref f-found (ui/use field/primitive))
  (ref f-native (ui/use field/primitive))
  (ref fs (ui/use field/fieldset-primitive))

  (bind {:keys [invalid? disabled?]} (sg/watch state-ref))
  (hook (ui/sync! f-explicit {:invalid? invalid? :disabled? disabled? :required? true}))
  (hook (ui/sync! f-found {:invalid? invalid?}))
  (hook (ui/sync! f-native {:invalid? invalid?}))
  (hook (ui/sync! fs {:disabled? disabled?}))
  (bind _ (swap! refs-atom assoc :f-explicit f-explicit :f-found f-found :f-native f-native :sel sel :fs fs))
  (render
    (<< [:div
         ;; 1. Explicit :control composed with select/primitive :trigger
         [:div {:data-test "fe-root" :ui/part [f-explicit :root]}
          [:span {:data-test "fe-label" :ui/part [f-explicit :label]} "Department"]
          [:button {:data-test "fe-trig" :ui/parts [[f-explicit :control] [sel :trigger]]} "Select"]
          [:span {:data-test "fe-desc" :ui/part [f-explicit :description]} "Pick one"]
          (ui/when-present [f-explicit :error]
            (<< [:div {:data-test "fe-err" :ui/part [f-explicit :error]} "Required!"]))]

         ;; 2. Auto-discovered bindFoundControl (no explicit :control part!)
         [:div {:data-test "ff-root" :ui/part [f-found :root]}
          [:label {:data-test "ff-label" :ui/part [f-found :label]} "Title"]
          [:input {:data-test "ff-inp" :type "text"}]
          (ui/when-present [f-found :error]
            (<< [:div {:data-test "ff-err" :ui/part [f-found :error]} "Invalid title"]))]

         ;; 3. Native <input required> inside field without :required? option
         [:div {:data-test "fn-root" :ui/part [f-native :root]}
          [:input {:data-test "fn-inp" :type "text" :required true :ui/part [f-native :control]}]]

         ;; 4. Fieldset
         [:fieldset {:data-test "fs-set" :ui/part [fs :set]}
          [:legend {:data-test "fs-leg" :ui/part [fs :legend]} "Group"]
          [:div {:data-test "fs-desc" :ui/part [fs :description]} "Help"]]])))

(deftest field-and-fieldset-wiring-test
  (let [state-ref (atom {:invalid? false :disabled? false})
        refs-atom (atom {})
        {:keys [q unmount!]} (mount-test! (ui-field-harness state-ref refs-atom))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           (wait-ms 35))

         (fn []
           (let [^js fe-label (q "[data-test='fe-label']")
                 ^js fe-trig (q "[data-test='fe-trig']")
                 ^js fe-desc (q "[data-test='fe-desc']")
                 ^js ff-label (q "[data-test='ff-label']")
                 ^js ff-inp (q "[data-test='ff-inp']")
                 ^js fs-set (q "[data-test='fs-set']")
                 ^js fs-leg (q "[data-test='fs-leg']")
                 ^js fs-desc (q "[data-test='fs-desc']")
                 ^js fn-inp (q "[data-test='fn-inp']")]
             ;; 1. Explicit :control + select/primitive :trigger
             (is (= (.getAttribute fe-label "id") (.getAttribute fe-trig "aria-labelledby")))
             (is (= (.getAttribute fe-desc "id") (.getAttribute fe-trig "aria-describedby")))
             (is (nil? (q "[data-test='fe-err']")))
             ;; Clicking non-native label activates/focuses the composed select trigger
             (.click fe-label)
             (is (identical? fe-trig (dom/active-element))
                 "clicking :label focuses composed [sel :trigger] control")

             ;; 2. Auto-discovered bindFoundControl + focus/invalid/recovery
             (is (= (.getAttribute ff-label "id") (.getAttribute ff-inp "aria-labelledby")))
             (is (= (.getAttribute ff-inp "id") (.getAttribute ff-label "for")))
             (dispatch-focus-event! ff-inp "focusin" nil)
             (is (.hasAttribute (q "[data-test='ff-root']") "data-focused")
                 "focusin sets data-focused on field :root")
             (dispatch-focus-event! ff-inp "focusout" js/document.body)
             (is (not (.hasAttribute (q "[data-test='ff-root']") "data-focused"))
                 "focusout clears data-focused on field :root")

             ;; 3. Native <input required> preserved across ui/sync! {:invalid? false}
             (is (= "true" (.getAttribute fn-inp "aria-required"))
                 "native required attribute on control preserved across ui/sync!")

             ;; 4. Fieldset wiring
             (is (= (.getAttribute fs-leg "id") (.getAttribute fs-set "aria-labelledby")))
             (is (= (.getAttribute fs-desc "id") (.getAttribute fs-set "aria-describedby")))

             ;; Flip invalid? and disabled? true
             (swap! state-ref assoc :invalid? true :disabled? true)
             (wait-ms 35)))

         (fn []
           (let [^js fe-trig (q "[data-test='fe-trig']")
                 ^js fe-desc (q "[data-test='fe-desc']")
                 ^js fe-err (q "[data-test='fe-err']")
                 ^js ff-inp (q "[data-test='ff-inp']")
                 ^js ff-err (q "[data-test='ff-err']")
                 ^js fs-set (q "[data-test='fs-set']")]
             (is (some? fe-err))
             (is (= "alert" (.getAttribute fe-err "role")))
             (is (= "true" (.getAttribute fe-trig "aria-invalid")))
             (is (= (str (.getAttribute fe-desc "id") " " (.getAttribute fe-err "id"))
                    (.getAttribute fe-trig "aria-describedby")))
             (is (true? (.-disabled fe-trig)))
             (is (some? ff-err))
             (is (= "true" (.getAttribute ff-inp "aria-invalid")))
             (is (= (.getAttribute ff-err "id") (.getAttribute ff-inp "aria-describedby")))
             (is (true? (.-disabled fs-set)))
             (is (.hasAttribute fs-set "data-disabled"))

             ;; Native <input required> survives post-mount ui/sync! and updates when required is removed
             (let [^js fn-inp (q "[data-test='fn-inp']")]
               (is (= "true" (.getAttribute fn-inp "aria-required"))
                   "native required attribute on control survives post-mount ui/sync!")
               (.removeAttribute fn-inp "required")
               (wait-ms 35))))

         (fn []
           (is (nil? (.getAttribute (q "[data-test='fn-inp']") "aria-required"))
               "removing native required attribute clears aria-required"))]))))

(defc ui-button-harness [state-ref log-atom deferred-ref]
  (ref save-btn (ui/use button/primitive {:pending-announcement "Saving"}))
  (ref foc-dis-btn (ui/use button/primitive {:focusable-when-disabled? true}))
  (ref span-btn (ui/use button/primitive {}))
  (ref fs-btn (ui/use button/primitive {}))

  (bind {:keys [disabled? fs-disabled?]} (sg/watch state-ref))
  (bind {:keys [pending?]} (ui/sync! save-btn {:disabled? disabled?}))
  (hook (ui/sync! foc-dis-btn {:disabled? true}))

  (event ::button/action [_ _ ctrl]
    (cond
      (identical? ctrl save-btn)
      (do
        (swap! log-atom conj :save)
        (let [p (js/Promise. (fn [resolve reject]
                               (vreset! deferred-ref {:resolve resolve :reject reject})))]
          (button/wait-until! ctrl p)))

      (identical? ctrl foc-dis-btn)
      (swap! log-atom conj :foc-dis)

      (identical? ctrl span-btn)
      (swap! log-atom conj :span)

      (identical? ctrl fs-btn)
      (swap! log-atom conj :fs)))

  (render
    (<< [:div
         [:button {:data-test "save-btn" :ui/part [save-btn :root]}
          (if pending? "Saving…" "Save")]
         [:button {:data-test "foc-dis-btn" :ui/part [foc-dis-btn :root]} "Publish"]
         [:span {:data-test "span-btn" :ui/part [span-btn :root]} "Custom"]
         [:fieldset {:data-test "btn-fs" :disabled fs-disabled?}
          [:button {:data-test "fs-btn" :ui/part [fs-btn :root]} "In Fieldset"]]])))

(deftest button-primitive-browser-test
  (let [state-ref (atom {:disabled? false :fs-disabled? true})
        log-atom (atom [])
        deferred-ref (volatile! nil)
        {:keys [q unmount!]} (mount-test! (ui-button-harness state-ref log-atom deferred-ref))]
    (t/async done
      (run-steps! done unmount!
        [(fn [] (wait-ms 35))

         (fn []
           (let [^js save-el (q "[data-test='save-btn']")
                 ^js foc-el (q "[data-test='foc-dis-btn']")
                 ^js span-el (q "[data-test='span-btn']")
                 ^js fs-el (q "[data-test='fs-btn']")]
             ;; Focusable-when-disabled keeps focus, uses aria-disabled, refuses presses
             (is (false? (.-disabled foc-el)))
             (is (= "true" (.getAttribute foc-el "aria-disabled")))
             (.focus foc-el)
             (is (identical? foc-el (dom/active-element)))
             (.click foc-el)
             (is (empty? @log-atom))

             ;; Non-native span gets role="button", tabindex="0", and Enter/Space activation
             (is (= "button" (.getAttribute span-el "role")))
             (is (= "0" (.getAttribute span-el "tabindex")))
             (.focus span-el)
             (dispatch-key! span-el "Enter")
             (is (= [:span] @log-atom))

             ;; Ancestor <fieldset disabled> disables fs-btn
             (is (true? (.-disabled fs-el)))
             (is (.hasAttribute fs-el "data-disabled"))
             (.click fs-el)
             (is (= [:span] @log-atom))

             ;; Clicking save-btn enters pending state, keeps focus, suppresses 2nd click
             (.focus save-el)
             (.click save-el)))

         (fn []
           (let [^js save-el (q "[data-test='save-btn']")]
             (is (= [:span :save] @log-atom))
             (is (= "true" (.getAttribute save-el "aria-busy")))
             (is (= "true" (.getAttribute save-el "aria-disabled")))
             (is (.hasAttribute save-el "data-pending"))
             (is (false? (.-disabled save-el)) "pending button keeps focus (no native disabled)")
             (is (identical? save-el (dom/active-element)))
             (.click save-el)
             (is (= [:span :save] @log-atom) "second click while pending is ignored")
             ;; Settle promise
             ((:resolve @deferred-ref) :ok)))

         (fn []
           (let [^js save-el (q "[data-test='save-btn']")]
             (is (nil? (.getAttribute save-el "aria-busy")))
             (is (not (.hasAttribute save-el "data-pending")))
             ;; Enable fieldset and confirm fs-btn becomes active
             (swap! state-ref assoc :fs-disabled? false)))

         (fn []
           (let [^js fs-el (q "[data-test='fs-btn']")]
             (is (false? (.-disabled fs-el)))
             (.click fs-el)
             (is (= [:span :save :fs] @log-atom))))]))))

(defc ui-toolbar-harness [state-ref log-atom]
  (ref tb (ui/use toolbar/primitive {:orientation :horizontal}))
  (ref pkg-tog (ui/use toggle/primitive {:toolbar tb}))
  (ref mute-tog (ui/use toggle/primitive {:toolbar tb}))
  (ref refresh-btn (ui/use button/primitive {}))

  (bind {:keys [disabled? zoom-disabled? pkg? muted?]} (sg/watch state-ref))
  (hook (ui/sync! tb {:disabled? disabled?}))
  (hook (ui/sync! pkg-tog {:pressed? pkg?}))
  (hook (ui/sync! mute-tog {:pressed? muted?}))

  (event ::toggle/pressed-change [_ {:keys [value]} ctrl]
    (cond
      (identical? ctrl pkg-tog) (swap! state-ref assoc :pkg? value)
      (identical? ctrl mute-tog) (swap! state-ref assoc :muted? value)))

  (event ::button/action [_ _ ctrl]
    (when (identical? ctrl refresh-btn)
      (swap! log-atom conj :refresh)
      (button/wait-until! ctrl (wait-ms 60))))

  (event ::zoom-out! [_ _ _] (swap! log-atom conj :zoom-out))
  (event ::zoom-in! [_ _ _] (swap! log-atom conj :zoom-in))

  (render
    (<< [:div {:data-test "tb-root" :aria-label "Camera controls" :ui/part [tb :root]}
         [:div {:data-test "tb-grp" :aria-label "Zoom" :ui/part [tb :group]}
          [:button {:data-test "tb-zout"
                    :ui/part [tb :button {:id :zoom-out :disabled? zoom-disabled?}]
                    :on-click ::zoom-out!} "−"]
          [:button {:data-test "tb-zin"
                    :ui/part [tb :button {:id :zoom-in}]
                    :on-click ::zoom-in!} "+"]]
         [:div {:data-test "tb-sep" :ui/part [tb :separator]}]
         [:button {:data-test "tb-pkg" :ui/part [pkg-tog :root]} "Package"]
         [:button {:data-test "tb-mute" :ui/part [mute-tog :root]} "Audio"]
         [:button {:data-test "tb-refresh"
                   :ui/parts [[refresh-btn :root] [tb :button {:id :refresh}]]} "Refresh"]
         [:input {:data-test "tb-input" :type "text" :value "ab" :ui/part [tb :input {:id :find}]}]])))

(deftest toolbar-and-toggle-composition-browser-test
  (let [state-ref (atom {:disabled? false :zoom-disabled? true :pkg? false :muted? true})
        log-atom (atom [])
        {:keys [q unmount!]} (mount-test! (ui-toolbar-harness state-ref log-atom))]
    (t/async done
      (run-steps! done unmount!
        [(fn [] (wait-ms 40))

         (fn []
           (let [^js root (q "[data-test='tb-root']")
                 ^js sep (q "[data-test='tb-sep']")
                 ^js zout (q "[data-test='tb-zout']")
                 ^js zin (q "[data-test='tb-zin']")
                 ^js pkg (q "[data-test='tb-pkg']")
                 ^js mute (q "[data-test='tb-mute']")
                 ^js refresh (q "[data-test='tb-refresh']")
                 ^js inp (q "[data-test='tb-input']")]
             (is (= "toolbar" (.getAttribute root "role")))
             (is (= "horizontal" (.getAttribute root "aria-orientation")))
             (is (= "separator" (.getAttribute sep "role")))
             (is (= "vertical" (.getAttribute sep "aria-orientation")))

             ;; Disabled zout is focusable (aria-disabled), first enabled zin gets tabindex="0"
             (is (= "true" (.getAttribute zout "aria-disabled")))
             (is (= "0" (.getAttribute zin "tabindex")))
             (is (= "-1" (.getAttribute zout "tabindex")))
             (is (= "-1" (.getAttribute pkg "tabindex")))
             (is (= "-1" (.getAttribute mute "tabindex")))
             (is (= "-1" (.getAttribute refresh "tabindex")))

             ;; Clicking disabled zout is refused by toolbar capture guard
             (.click zout)
             (is (empty? @log-atom))

             ;; ArrowLeft from zin reaches disabled zout, ArrowRight moves through toggles & refresh
             (.focus zin)
             (dispatch-key! zin "ArrowLeft")
             (is (identical? zout (dom/active-element)) "disabled toolbar button remains reachable via arrows")
             (is (= "0" (.getAttribute zout "tabindex")) "roving tabindex updates to zout across two :button items")
             (is (= "-1" (.getAttribute zin "tabindex")) "roving tabindex leaves zin across two :button items")
             (dispatch-key! zout "ArrowRight")
             (is (identical? zin (dom/active-element)))
             (is (= "0" (.getAttribute zin "tabindex")) "roving tabindex updates back to zin")
             (is (= "-1" (.getAttribute zout "tabindex")) "roving tabindex leaves zout")
             (dispatch-key! zin "ArrowRight")
             (is (identical? pkg (dom/active-element)) "arrows move into toolbar-scoped toggle")
             (is (= "false" (.getAttribute pkg "aria-pressed")) "arrowing never presses toggle")
             (is (= "0" (.getAttribute pkg "tabindex")))
             (is (= "-1" (.getAttribute zin "tabindex")))

             ;; Pressing toggle works and keeps focus in toolbar
             (.click pkg)
             (dispatch-key! pkg "ArrowRight")
             (is (identical? mute (dom/active-element)))
             (dispatch-key! mute "ArrowRight")
             (is (identical? refresh (dom/active-element)) "arrows reach composed button/toolbar item")

             ;; Moving forward into text input places caret at end (2), internal arrows stay inside
             (dispatch-key! refresh "ArrowRight")
             (is (identical? inp (dom/active-element)))
             (is (= 2 (.-selectionStart inp)) "entering input forward places caret at far end")
             (.setSelectionRange inp 1 1)
             (dispatch-key! inp "ArrowRight")
             (is (identical? inp (dom/active-element)))
             ;; At end of input, ArrowRight wraps back to zout
             (.setSelectionRange inp 2 2)
             (dispatch-key! inp "ArrowRight")
             (is (identical? zout (dom/active-element)))

             ;; Clicking composed refresh button runs async pending action
             (.click refresh)))

         (fn []
           (let [^js pkg (q "[data-test='tb-pkg']")
                 ^js refresh (q "[data-test='tb-refresh']")]
             (is (= "true" (.getAttribute pkg "aria-pressed")))
             (is (= [:refresh] @log-atom))
             (is (= "true" (.getAttribute refresh "aria-busy")))
             (is (.hasAttribute refresh "data-pending"))
             (wait-ms 80)))

         (fn []
           (let [^js refresh (q "[data-test='tb-refresh']")]
             (is (not (.hasAttribute refresh "data-pending")))
             ;; Disabling toolbar disables nested toggles too
             (swap! state-ref assoc :disabled? true)))

         (fn []
           (let [^js pkg (q "[data-test='tb-pkg']")]
             (is (= "true" (.getAttribute pkg "aria-disabled")))
             (is (.hasAttribute pkg "data-disabled"))))]))))

(defc ui-toolbar-segmented-harness [state-ref refs-atom]
  (ref tb (ui/use toolbar/primitive {:orientation :horizontal}))
  (ref seg (ui/use segmented/primitive {:default-value :list :toolbar tb}))
  (bind {:keys [disabled?]} (sg/watch state-ref))
  (hook (ui/sync! tb {:disabled? disabled?}))
  (bind _ (swap! refs-atom assoc :tb tb :seg seg))
  (render
    (<< [:div {:data-test "ts-tb" :aria-label "View" :ui/part [tb :root]}
         [:button {:data-test "ts-btn" :ui/part [tb :button {:id :new}]} "New"]
         [:div {:data-test "ts-seg" :aria-label "Layout" :ui/part [seg :root]}
          [:button {:data-test "ts-list" :ui/part [seg :item {:value :list}]} "List"]
          [:button {:data-test "ts-grid" :ui/part [seg :item {:value :grid}]} "Grid"]]])))

(deftest segmented-control-inside-toolbar-test
  (let [state-ref (atom {:disabled? false})
        refs-atom (atom {})
        {:keys [q unmount!]} (mount-test! (ui-toolbar-segmented-harness state-ref refs-atom))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           (let [^js btn (q "[data-test='ts-btn']")
                 ^js seg-list (q "[data-test='ts-list']")
                 ^js seg-grid (q "[data-test='ts-grid']")]
             ;; Shared roving tab stop across toolbar button + segmented items
             (is (= "0" (.getAttribute btn "tabindex")))
             (is (= "-1" (.getAttribute seg-list "tabindex")))
             (is (= "-1" (.getAttribute seg-grid "tabindex")))
             ;; ArrowRight moves focus into segmented control WITHOUT changing its value
             (.focus btn)
             (dispatch-key! btn "ArrowRight")
             (is (identical? seg-list (dom/active-element)))
             (dispatch-key! seg-list "ArrowRight")
             (is (identical? seg-grid (dom/active-element)))
             (is (= :list (ui/value (:seg @refs-atom))) "arrowing inside toolbar does not auto-select segment")
             ;; Pressing Enter selects the focused segment
             (dispatch-key! seg-grid "Enter")
             (is (= :grid (ui/value (:seg @refs-atom))))
             ;; Disabling toolbar disables nested segmented control
             (swap! state-ref assoc :disabled? true)))
         (fn []
           (let [^js seg-root (q "[data-test='ts-seg']")
                 ^js seg-grid (q "[data-test='ts-grid']")]
             (is (= "true" (.getAttribute seg-root "aria-disabled")))
             (is (= "true" (.getAttribute seg-grid "aria-disabled")))))]))))
