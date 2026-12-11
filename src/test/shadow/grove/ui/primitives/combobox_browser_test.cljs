(ns shadow.grove.ui.primitives.combobox-browser-test
  "Browser integration tests for Select, Combobox (popup + inline-in-dialog), and Autocomplete."
  (:require
    [cljs.test :as t :refer (deftest is)]
    [shadow.grove :as sg :refer (defc <<)]
    [shadow.grove.ui.test-helpers :refer (wait-ms mount-test! run-steps! dispatch-key! dispatch-focus-event!)]
    [shadow.grove.ui :as ui]
    [shadow.grove.ui.dom :as dom]
    [shadow.grove.ui.primitives.autocomplete :as autocomplete]
    [shadow.grove.ui.primitives.combobox :as combobox]
    [shadow.grove.ui.primitives.dialog :as dialog]
    [shadow.grove.ui.primitives.select :as select]
    [shadow.grove.ui.store :as store]))

(def closed-select-items
  [{:value :alpha :label "Alpha"}
   {:value :beta :label "Beta"}
   {:value :bravo :label "Bravo"}
   {:value :delta :label "Delta"}
   {:value :zeta :label "Zeta" :disabled? true}])

(defc ui-select-regression-harness [refs-atom]
  (ref sel (ui/use select/primitive {:default-value :beta :items closed-select-items}))
  (ref combo (ui/use select/primitive {:multiple? true :default-value [:i1]}))
  (bind _ (swap! refs-atom assoc :sel sel :combo combo))
  (render
    (<< [:div
         ;; 1. Single Select with :items for closed-trigger typeahead/Home/End + :clear
         [:div {:ui/part [sel :root]}
          [:button {:data-test "sel-trig" :ui/part [sel :trigger]} "Select"]
          [:button {:data-test "sel-clear" :ui/part [sel :clear]} "X"]
          (ui/when-present [sel :content]
            (<< [:div {:data-test "sel-content" :ui/part [sel :content]}
                 [:div {:ui/part [sel :list]}
                  (sg/each closed-select-items :value [{:keys [value label disabled?]}]
                    (<< [:div {:ui/part [sel :item {:value value :label label :disabled? disabled?}]}
                         label]))]]))]

         ;; 2. Searchable Combobox with :input and :clear
         [:div {:ui/part [combo :root]}
          [:button {:data-test "combo-trig" :ui/part [combo :trigger]} "Pick"]
          (ui/when-present [combo :content]
            (<< [:div {:data-test "combo-content" :ui/part [combo :content]}
                 [:input {:data-test "combo-inp" :aria-label "Search" :ui/part [combo :input]}]
                 [:button {:data-test "combo-clear" :ui/part [combo :clear]} "Clear"]
                 [:div {:ui/part [combo :list]}
                  [:div {:data-test "combo-i1" :ui/part [combo :item {:value :i1 :label "Item 1"}]} "Item 1"]
                  [:div {:data-test "combo-i2" :ui/part [combo :item {:value :i2 :label "Item 2"}]} "Item 2"]]]))]])))

(deftest select-closed-typeahead-searchable-combobox-and-clear-focus-test
  (let [refs-atom (atom {})
        {:keys [q unmount!]} (mount-test! (ui-select-regression-harness refs-atom))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           (let [^js trig (q "[data-test='sel-trig']")
                 ^js clear-btn (q "[data-test='sel-clear']")
                 {:keys [sel]} @refs-atom]
             (is (= "combobox" (.getAttribute trig "role"))
                 "non-searchable select trigger has role=combobox")
             (is (false? (ui/open? sel)))
             (.focus trig)
             ;; Closed-trigger End / Home / typeahead via :items selects without opening
             (dispatch-key! trig "End")
             (is (= :delta (ui/value sel)) "closed End selects last enabled item")
             (is (false? (ui/open? sel)))
             (dispatch-key! trig "Home")
             (is (= :alpha (ui/value sel)) "closed Home selects first enabled item")
             (is (false? (ui/open? sel)))
             (dispatch-key! trig "b")
             (is (= :beta (ui/value sel)) "closed typeahead 'b' selects Beta without opening")
             (is (false? (ui/open? sel)))
             (dispatch-key! trig "b")
             (is (= :bravo (ui/value sel)) "repeated closed typeahead 'b' cycles to Bravo")
             (is (false? (ui/open? sel)))

             ;; Clicking :clear moves focus to :trigger (not body)
             (.focus clear-btn)
             (.click clear-btn)
             (is (nil? (ui/value sel)))
             (is (identical? trig (dom/active-element))
                 "clicking :clear moves focus to :trigger, not body")
             (is (not (identical? js/document.body (dom/active-element))))

             ;; Open searchable combobox where :input mounts inside :content
             (.click (q "[data-test='combo-trig']"))
             (wait-ms 60)))

         (fn []
           (let [^js trig (q "[data-test='combo-trig']")
                 ^js inp (q "[data-test='combo-inp']")
                 ^js clear-btn (q "[data-test='combo-clear']")
                 {:keys [combo]} @refs-atom]
             (is (some? inp))
             (is (= "combobox" (.getAttribute inp "role"))
                 "mounted :input has role=combobox")
             (is (some? (.getAttribute inp "aria-activedescendant"))
                 "mounted :input carries aria-activedescendant while open")
             (is (nil? (.getAttribute trig "role"))
                 "when :input is mounted, :trigger omits role=combobox")
             (is (nil? (.getAttribute trig "aria-activedescendant"))
                 "when :input is mounted, :trigger omits aria-activedescendant")

             ;; Clicking :clear inside open searchable combobox moves focus to :input (not body)
             (.focus clear-btn)
             (.click clear-btn)
             (is (= [] (ui/value combo)))
             (is (identical? inp (dom/active-element))
                 "clicking :clear with mounted :input moves focus to :input, not body")
             (is (not (identical? js/document.body (dom/active-element))))
             (ui/close! combo)
             (wait-ms 50)))]))))

;; 6.5 Combobox (Popup + Inline inside Dialog) ------------------------------

(defc ui-combobox-popup-harness [stats-ref log-ref refs-atom]
  (ref cb (ui/use combobox/primitive {:filter :contains :auto-highlight? :always}))
  (event ::combobox/create [_ {:keys [query]} _]
    (swap! log-ref conj [:create query]))
  (event ::combobox/value-change [_ {:keys [value]} _]
    (swap! log-ref conj [:value value]))
  (bind _ (swap! refs-atom assoc :cb cb))
  (render
    (swap! stats-ref update :renders (fnil inc 0))
    (<< [:div {:ui/part [cb :root]}
         [:input {:data-test "cb-inp" :aria-label "Fruit" :ui/part [cb :input]}]
         [:button {:data-test "cb-trig" :ui/part [cb :trigger]} "v"]
         (ui/when-present [cb :clear]
           (<< [:button {:data-test "cb-clear" :ui/part [cb :clear]} "x"]))
         (ui/when-present [cb :content]
           (<< [:div {:data-test "cb-content" :ui/part [cb :content]}
                [:div {:data-test "cb-list" :ui/part [cb :list]}
                 [:div {:data-test "cb-apple" :ui/part [cb :item {:value :apple :label "Apple"}]} "Apple"]
                 [:div {:data-test "cb-apricot" :ui/part [cb :item {:value :apricot :label "Apricot"}]} "Apricot"]
                 [:div {:data-test "cb-banana" :ui/part [cb :item {:value :banana :label "Banana"}]} "Banana"]
                 (ui/when-present [cb :create]
                   (<< [:div {:data-test "cb-create" :ui/part [cb :create]} "Create"]))
                 (ui/when-present [cb :empty]
                   (<< [:div {:data-test "cb-empty" :ui/part [cb :empty]} "Empty"]))]]))])))

(defc ui-inline-combobox-in-dialog-harness [state-ref log-ref refs-atom]
  (ref dlg (ui/use dialog/primitive {:initial-focus "[data-test='in-inp']"}))
  (ref inline-cb (ui/use combobox/primitive {:inline? true :filter :none :auto-highlight? :always}))
  (bind {:keys [query items]} (sg/watch state-ref))
  (hook (ui/sync! inline-cb {:open? true :query query}))
  (event ::combobox/query-change [_ {:keys [value]} _]
    (swap! state-ref assoc :query value))
  (event ::combobox/value-change [_ {:keys [value]} _]
    (swap! log-ref conj [:inline-select value]))
  (bind _ (swap! refs-atom assoc :dlg dlg :inline-cb inline-cb))
  (render
    (<< [:div
         [:button {:data-test "open-dlg" :ui/part [dlg :trigger]} "Open"]
         (ui/when-present [dlg :content]
           (<< [:div {:data-test "dlg-content" :ui/part [dlg :content]}
                [:h2 {:ui/part [dlg :title]} "Add Item"]
                [:div {:data-test "in-root" :ui/part [inline-cb :root]}
                 [:div
                  [:input {:data-test "in-inp" :aria-label "Search" :ui/part [inline-cb :input]}]
                  [:button {:data-test "in-add"} "+"]]
                 [:div {:data-test "in-list" :ui/part [inline-cb :list]}
                  (sg/each items :value [{:keys [value label]}]
                    (<< [:div {:data-test (str "in-item-" (name value))
                               :ui/part [inline-cb :item {:value value :label label}]}
                         label]))]]]))])))

(deftest combobox-popup-and-inline-dialog-test
  (let [stats-ref (atom {:renders 0})
        log-ref (atom [])
        refs-atom (atom {})
        {:keys [q unmount!]} (mount-test! (ui-combobox-popup-harness stats-ref log-ref refs-atom))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           (let [^js inp (q "[data-test='cb-inp']")]
             (is (= "combobox" (.getAttribute inp "role")))
             (is (= "false" (.getAttribute inp "aria-expanded")))
             (is (nil? (q "[data-test='cb-content']")))
             ;; Typing "Ap" opens popup and filters out Banana
             (.focus inp)
             (set! (.-value inp) "Ap")
             (.dispatchEvent inp (js/Event. "input" #js {:bubbles true}))
             (wait-ms 60)))

         (fn []
           (let [^js inp (q "[data-test='cb-inp']")
                 ^js banana (q "[data-test='cb-banana']")
                 ^js create-el (q "[data-test='cb-create']")
                 renders-before (:renders @stats-ref)
                 store-renders-before (store/store-renders (:store (:cb @refs-atom)))]
             (is (true? (ui/open? (:cb @refs-atom))))
             (is (= "true" (.getAttribute inp "aria-expanded")))
             (is (identical? inp (dom/active-element))
                 "opening combobox must keep focus on :input, not steal to :content")
             (is (.hasAttribute banana "hidden") "Banana hidden when query='Ap'")
             (is (some? create-el) ":create option shown when no exact match")
             (is (= :apple (:highlighted @(:cb @refs-atom))) ":auto-highlight? highlighted first match")

             ;; ArrowDown cycles Apple -> Apricot -> Create with 0 component/store re-renders
             (dispatch-key! inp "ArrowDown")
             (is (= :apricot (:highlighted @(:cb @refs-atom))))
             (is (= renders-before (:renders @stats-ref)))
             (is (= store-renders-before (store/store-renders (:store (:cb @refs-atom)))))
             (dispatch-key! inp "ArrowDown")
             (is (= combobox/create-key (:highlighted @(:cb @refs-atom))))
             (dispatch-key! inp "Enter")
             (is (some #(= [:create "Ap"] %) @log-ref) "Enter on :create fires ::combobox/create")
             (wait-ms 60)))

         (fn []
           ;; Reopen, arrow down to Apricot, Enter selects and fills input label + closes
           (.click (q "[data-test='cb-trig']"))
           (wait-ms 50))

         (fn []
           (let [^js inp (q "[data-test='cb-inp']")]
             (dispatch-key! inp "ArrowDown")
             (dispatch-key! inp "Enter")
             (wait-ms 60)))

         (fn []
           (let [^js inp (q "[data-test='cb-inp']")
                 ^js clr (q "[data-test='cb-clear']")]
             (is (= :apricot (ui/value (:cb @refs-atom))))
             (is (= "Apricot" (.-value inp)))
             (is (false? (ui/open? (:cb @refs-atom))))
             ;; Clicking :clear resets value/query and focuses :input
             (is (some? clr))
             (.click clr)
             (is (nil? (ui/value (:cb @refs-atom))))
             (is (= "" (.-value inp)))
             (is (identical? inp (dom/active-element)))

             ;; Open via trigger and close via Escape (restores focus to input)
             (.click (q "[data-test='cb-trig']"))
             (wait-ms 50)))

         (fn []
           (let [^js inp (q "[data-test='cb-inp']")]
             (is (true? (ui/open? (:cb @refs-atom))))
             (dispatch-key! inp "Escape")
             (wait-ms 50)))

         (fn []
           (let [^js inp (q "[data-test='cb-inp']")]
             (is (false? (ui/open? (:cb @refs-atom))))
             (is (identical? inp (dom/active-element)) "Escape restores focus to :input")))]))))

(deftest combobox-inline-dialog-test
  ;; Inline combobox embedded inside Dialog
  (let [state-ref (atom {:query ""
                         :items [{:value :milk :label "Milk"}
                                 {:value :eggs :label "Eggs"}
                                 {:value :bread :label "Bread"}]})
        log-ref (atom [])
        refs-atom (atom {})
        {:keys [q unmount!]} (mount-test! (ui-inline-combobox-in-dialog-harness state-ref log-ref refs-atom))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           (.click (q "[data-test='open-dlg']"))
           (wait-ms 60))

         (fn []
           (let [^js inp (q "[data-test='in-inp']")
                 ^js list-el (q "[data-test='in-list']")
                 ^js add-btn (q "[data-test='in-add']")]
             (is (some? inp))
             (is (not (.hasAttribute list-el "popover")) "inline combobox does not use popover")
             (is (= :milk (:highlighted @(:inline-cb @refs-atom))))
             ;; Focusout to sibling '+' button must NOT close inline combobox
             (.focus add-btn)
             (is (true? (ui/open? (:inline-cb @refs-atom))))
             (.focus inp)
             ;; Simulate external server/kv filtering (:filter :none) changing items
             (swap! state-ref assoc :items [{:value :bread :label "Bread"}])
             (wait-ms 40)))

         (fn []
           (let [^js inp (q "[data-test='in-inp']")]
             (is (= :bread (:highlighted @(:inline-cb @refs-atom)))
                 "microtask re-settles :highlighted onto new filtered item under :filter :none")
             (dispatch-key! inp "Enter")
             (is (= [[:inline-select :bread]] @log-ref))
             (is (true? (ui/open? (:dlg @refs-atom))) "selecting inline item does not prematurely close dialog")
             ;; Escape on inline combobox bubbles to close parent Dialog!
             (dispatch-key! inp "Escape")
             (wait-ms 60)))

         (fn []
           (is (false? (ui/open? (:dlg @refs-atom)))
               "Escape in :inline? true combobox bubbles and closes enclosing Dialog"))]))))

(def combo-regression-items
  [{:value :apple :label "Apple"}
   {:value :banana :label "Banana"}])

(defc ui-combobox-regression-harness [state-ref refs-atom]
  (ref cb-form (ui/use combobox/primitive {:auto-highlight? false :allow-custom-value? true}))
  (ref cb-inline (ui/use combobox/primitive {:inline? true}))
  (ref cb-ctrl (ui/use combobox/primitive {:items combo-regression-items}))
  (bind {:keys [inline-open? ctrl-val submitted?]} (sg/watch state-ref))
  (hook (ui/sync! cb-inline {:open? inline-open?}))
  (hook (ui/sync! cb-ctrl {:value ctrl-val :items combo-regression-items}))
  (event ::combobox/value-change [_ {:keys [value]} ctrl]
    (when (identical? ctrl cb-ctrl)
      (swap! state-ref assoc :ctrl-val value)))
  (bind _ (swap! refs-atom assoc :cb-form cb-form :cb-inline cb-inline :cb-ctrl cb-ctrl))
  (render
    (<< [:div
         ;; 1. Form-wrapped combobox with :highlighted nil on Enter
         [:form {:data-test "cb-form"
                 :on-submit (fn [^js e]
                              (.preventDefault e)
                              (swap! state-ref assoc :submitted? true))}
          [:div {:ui/part [cb-form :root]}
           [:input {:data-test "cbf-inp" :aria-label "Form Combo" :ui/part [cb-form :input]}]
           (ui/when-present [cb-form :content]
             (<< [:div {:ui/part [cb-form :content]}
                  [:div {:ui/part [cb-form :list]}
                   [:div {:ui/part [cb-form :item {:value :apple :label "Apple"}]} "Apple"]
                   [:div {:ui/part [cb-form :item {:value :banana :label "Banana"}]} "Banana"]]]))]]

         ;; 2. Inline combobox toggling :open? false -> true
         [:div {:ui/part [cb-inline :root]}
          [:input {:data-test "cbi-inp" :aria-label "Inline Closed" :ui/part [cb-inline :input]}]
          (ui/when-present [cb-inline :content]
            (<< [:div {:ui/part [cb-inline :content]}
                 [:div {:data-test "cbi-list" :ui/part [cb-inline :list]}
                  [:div {:ui/part [cb-inline :item {:value :one :label "One"}]} "One"]]]))]

         ;; 3. Controlled single-select combobox syncing :query from :value
         [:div {:ui/part [cb-ctrl :root]}
          [:input {:data-test "cbc-inp" :aria-label "Controlled Combo" :ui/part [cb-ctrl :input]}]
          (ui/when-present [cb-ctrl :content]
            (<< [:div {:ui/part [cb-ctrl :content]}
                 [:div {:ui/part [cb-ctrl :list]}
                  [:div {:ui/part [cb-ctrl :item {:value :apple :label "Apple"}]} "Apple"]
                  [:div {:ui/part [cb-ctrl :item {:value :banana :label "Banana"}]} "Banana"]]]))]])))

(deftest combobox-enter-form-inline-ariacontrols-and-value-query-test
  (let [state-ref (atom {:inline-open? false :ctrl-val :banana :submitted? false})
        refs-atom (atom {})
        {:keys [q unmount!]} (mount-test! (ui-combobox-regression-harness state-ref refs-atom))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           (wait-ms 30))

         (fn []
           (let [^js cbf-inp (q "[data-test='cbf-inp']")
                 ^js cbi-inp (q "[data-test='cbi-inp']")
                 ^js cbc-inp (q "[data-test='cbc-inp']")]
             ;; 1. Controlled single-select :value initializes <input>.value to item label
             (is (= "Banana" (.-value cbc-inp)))
             ;; 2. :inline? true + :open? false (list unmounted) omits aria-controls
             (is (nil? (.getAttribute cbi-inp "aria-controls"))
                 "inline combobox with unmounted :list must omit aria-controls")
             (swap! state-ref assoc :inline-open? true :ctrl-val :apple)

             ;; 3. Enter when :open? true and :highlighted nil inside <form> prevents form submit
             (.focus cbf-inp)
             (set! (.-value cbf-inp) "Banana")
             (.dispatchEvent cbf-inp (js/Event. "input" #js {:bubbles true}))
             (wait-ms 40)))

         (fn []
           (let [^js cbf-inp (q "[data-test='cbf-inp']")
                 ^js cbi-inp (q "[data-test='cbi-inp']")
                 ^js cbi-list (q "[data-test='cbi-list']")
                 ^js cbc-inp (q "[data-test='cbc-inp']")]
             (is (= "Apple" (.-value cbc-inp))
                 "controlled :value sync updates <input>.value when not dirty")
             (is (some? cbi-list))
             (is (= (.getAttribute cbi-list "id") (.getAttribute cbi-inp "aria-controls"))
                 "inline combobox sets aria-controls to mounted :list ID")
             (is (true? (ui/open? (:cb-form @refs-atom))))
             (is (nil? (:highlighted @(:cb-form @refs-atom))))
             (let [ev (js/KeyboardEvent. "keydown" #js {:key "Enter" :bubbles true :cancelable true})]
               (.dispatchEvent cbf-inp ev)
               (is (true? (.-defaultPrevented ev))
                   "Enter with :highlighted nil while open calls preventDefault()"))
             (is (false? (:submitted? @state-ref)) "enclosing form must not submit")
             (is (= :banana (ui/value (:cb-form @refs-atom)))
                 "Enter with :highlighted nil resolves exact label match")
             (wait-ms 40)))

         (fn []
           ;; Custom value on Enter when :highlighted nil and no match
           (let [^js cbf-inp (q "[data-test='cbf-inp']")]
             (set! (.-value cbf-inp) "Mango")
             (.dispatchEvent cbf-inp (js/Event. "input" #js {:bubbles true}))
             (wait-ms 40)))

         (fn []
           (let [^js cbf-inp (q "[data-test='cbf-inp']")]
             (let [ev (js/KeyboardEvent. "keydown" #js {:key "Enter" :bubbles true :cancelable true})]
               (.dispatchEvent cbf-inp ev)
               (is (true? (.-defaultPrevented ev))))
             (is (= "Mango" (ui/value (:cb-form @refs-atom)))
                 "Enter with :highlighted nil commits custom value when :allow-custom-value? true")
             (is (false? (:submitted? @state-ref)))))]))))

;; 6.6 Autocomplete -----------------------------------------------------------

(defc ui-autocomplete-harness [log-ref refs-atom]
  (ref ac (ui/use autocomplete/primitive {:open-on-focus? true :inline-complete? true :submit-on-select? true}))
  (event ::autocomplete/submit [_ {:keys [value]} _]
    (swap! log-ref conj [:submit value]))
  (bind _ (swap! refs-atom assoc :ac ac))
  (render
    (<< [:div {:ui/part [ac :root]}
         [:input {:data-test "ac-inp" :aria-label "City" :ui/part [ac :input]}]
         (ui/when-present [ac :clear]
           (<< [:button {:data-test "ac-clear" :ui/part [ac :clear]} "x"]))
         (ui/when-present [ac :content]
           (<< [:div {:data-test "ac-content" :ui/part [ac :content]}
                [:div {:ui/part [ac :list]}
                 [:div {:data-test "ac-ber" :ui/part [ac :item {:value :ber :label "Berlin"}]} "Berlin"]
                 [:div {:data-test "ac-bern" :ui/part [ac :item {:value :bern :label "Bern"}]} "Bern"]
                 [:div {:data-test "ac-par" :ui/part [ac :item {:value :par :label "Paris"}]} "Paris"]]]))])))

(deftest autocomplete-inline-complete-focus-and-submit-test
  (let [log-ref (atom [])
        refs-atom (atom {})
        {:keys [q unmount!]} (mount-test! (ui-autocomplete-harness log-ref refs-atom))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           (let [^js inp (q "[data-test='ac-inp']")]
             (is (= "both" (.getAttribute inp "aria-autocomplete")))
             ;; :open-on-focus? opens popup on focusin
             (.focus inp)
             (dispatch-focus-event! inp "focusin" nil)
             (wait-ms 50)))

         (fn []
           (let [^js inp (q "[data-test='ac-inp']")]
             (is (true? (ui/open? (:ac @refs-atom))))
             (is (identical? inp (dom/active-element))
                 "opening autocomplete must keep focus on :input, not steal to :content")
             ;; Type "Be" via InputEvent -> inline completes to "Berlin"
             (set! (.-value inp) "Be")
             (when (fn? (.-setSelectionRange inp))
               (.setSelectionRange inp 2 2))
             (.dispatchEvent inp (js/InputEvent. "input" #js {:bubbles true :inputType "insertText" :data "e"}))
             (wait-ms 40)))

         (fn []
           (let [^js inp (q "[data-test='ac-inp']")]
             (is (= "Berlin" (.-value inp)) "inline completion fills matching label")
             (is (= "Berlin" (ui/value (:ac @refs-atom))))
             (is (= 2 (.-selectionStart inp)))
             (is (= 6 (.-selectionEnd inp)))
             ;; Escape reverts completed value back to typed query ("Be") and closes popup
             (dispatch-key! inp "Escape")
             (wait-ms 50)))

         (fn []
           (let [^js inp (q "[data-test='ac-inp']")]
             (is (false? (ui/open? (:ac @refs-atom))))
             (is (= "Be" (.-value inp)) "Escape reverted inline completion to typed query")
             (is (= "Be" (ui/value (:ac @refs-atom))))
             ;; ArrowDown opens & moves, clicking Bern selects + emits ::autocomplete/submit
             (dispatch-key! inp "ArrowDown")
             (wait-ms 50)))

         (fn []
           (.click (q "[data-test='ac-bern']"))
           (wait-ms 50))

         (fn []
           (let [^js inp (q "[data-test='ac-inp']")
                 ^js clr (q "[data-test='ac-clear']")]
             (is (= "Bern" (ui/value (:ac @refs-atom))))
             (is (= [[:submit "Bern"]] @log-ref))
             (is (false? (ui/open? (:ac @refs-atom))))
             (.click clr)
             (is (= "" (ui/value (:ac @refs-atom))))
             (is (identical? inp (dom/active-element)))))]))))

(defc ui-ac-open-on-focus-trigger-harness [refs-atom]
  (ref ac (ui/use autocomplete/primitive {:open-on-focus? true}))
  (bind _ (swap! refs-atom assoc :ac ac))
  (render
    (<< [:div
         [:input {:data-test "ac2-inp" :ui/part [ac :input]}]
         [:button {:data-test "ac2-trig" :ui/part [ac :trigger]} "v"]
         (ui/when-present [ac :content]
           (<< [:div {:data-test "ac2-content" :ui/part [ac :content]}
                [:div {:ui/part [ac :list]}
                 [:div {:ui/part [ac :item {:value :a :label "Alpha"}]} "Alpha"]]]))])))

(deftest autocomplete-trigger-first-press-with-open-on-focus-test
  (let [refs-atom (atom {})
        {:keys [q unmount!]} (mount-test! (ui-ac-open-on-focus-trigger-harness refs-atom))]
    (t/async done
      (run-steps! done unmount!
        [(fn []
           (is (false? (ui/open? (:ac @refs-atom))))
           (.click (q "[data-test='ac2-trig']"))
           (wait-ms 40))
         (fn []
           (is (true? (ui/open? (:ac @refs-atom)))
               "trigger press opens popup even when :open-on-focus? is true")
           (is (identical? (q "[data-test='ac2-inp']") (dom/active-element))))]))))
