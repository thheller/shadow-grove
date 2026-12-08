(ns shadow.grove.ui.roles-test
  "Pure CLJS tests for `shadow.grove.ui.roles` and WAI-ARIA role contracts across all primitives
   (runs in both Node `:node-test` and Chromium `:test`)."
  (:require
    [cljs.test :refer (deftest is testing)]
    [shadow.grove.ui.primitives.autocomplete :as autocomplete]
    [shadow.grove.ui.primitives.button :as button]
    [shadow.grove.ui.primitives.checkbox :as checkbox]
    [shadow.grove.ui.primitives.collapsible :as collapsible]
    [shadow.grove.ui.primitives.combobox :as combobox]
    [shadow.grove.ui.primitives.dialog :as dialog]
    [shadow.grove.ui.primitives.field :as field]
    [shadow.grove.ui.primitives.listbox :as listbox]
    [shadow.grove.ui.primitives.number-input :as number-input]
    [shadow.grove.ui.primitives.popover :as popover]
    [shadow.grove.ui.primitives.radio :as radio]
    [shadow.grove.ui.primitives.segmented-control :as segmented]
    [shadow.grove.ui.primitives.select :as select]
    [shadow.grove.ui.primitives.slider :as slider]
    [shadow.grove.ui.primitives.switch :as switch]
    [shadow.grove.ui.primitives.tabs :as tabs]
    [shadow.grove.ui.primitives.toast :as toast]
    [shadow.grove.ui.primitives.toggle :as toggle]
    [shadow.grove.ui.primitives.toolbar :as toolbar]
    [shadow.grove.ui.roles :as roles]))

(deftest roles-slot-definition-checks-test
  (testing "valid switch slot emits zero warnings"
    (is (empty?
          (roles/check-slot-definition "switch" :root
            {:role "switch"
             :focus :tab-stop
             :press (fn [_ _])}))))

  (testing "unknown role emits :unknown-role warning"
    (let [warns (roles/check-slot-definition "foo" :root {:role "not-a-role"})]
      (is (some #(= :unknown-role (:type %)) warns))))

  (testing "focusable, pressable, and keyed roles flag missing declarations"
    (let [warns (roles/check-slot-definition "bad-slider" :thumb {:role "slider"})]
      (is (some #(= :missing-focus (:type %)) warns))
      (is (some #(= :missing-keys (:type %)) warns)))
    (let [warns (roles/check-slot-definition "bad-tab" :tab {:role "tab" :focus :roving})]
      (is (some #(= :missing-press (:type %)) warns))))

  (testing "exemptions {:none \"why\"} satisfy role requirements cleanly"
    (is (empty?
          (roles/check-slot-definition "tablist" :list
            {:role "tablist"
             :keys {:none "handled by roving focus on :tab"}}))))

  (testing ":keys without :on {:keydown ...} warns"
    (let [warns (roles/check-slot-definition "spin" :input
                  {:role "spinbutton" :focus :native :keys [:ArrowUp]})]
      (is (some #(= :keys-without-keydown (:type %)) warns))))

  (testing "dynamic :role fn requires exhaustive :roles vector"
    (let [warns (roles/check-slot-definition "dyn" :item {:role (fn [_ _] "status")})]
      (is (some #(= :missing-roles (:type %)) warns)))
    (is (empty?
          (roles/check-slot-definition "dyn" :item
            {:role (fn [_ _] "status") :roles ["status" "alert"]})))))

(deftest roles-slot-attrs-checks-test
  (testing "required ARIA state attributes are checked across merged attrs + live"
    (is (empty? (roles/check-slot-attrs "switch" :root "switch" {:aria-checked "false"} {})))
    (let [warns (roles/check-slot-attrs "switch" :root "switch" {} {})]
      (is (some #(and (= :missing-required-aria (:type %)) (= :aria-checked (:attr %))) warns))))

  (testing "disallowed role-restricted ARIA attributes warn"
    (let [warns (roles/check-slot-attrs "panel" :panel "tabpanel" {:aria-checked "true"} {})]
      (is (some #(and (= :disallowed-aria (:type %)) (= :aria-checked (:attr %))) warns))))

  (testing "native range input exempts aria-valuenow on slider"
    (is (empty? (roles/check-slot-attrs "slider" :input "slider" {:type "range"} {})))))

(deftest all-primitives-role-contracts-test
  (let [prims [switch/primitive
               segmented/primitive
               tabs/primitive
               collapsible/primitive
               collapsible/accordion-primitive
               slider/primitive
               number-input/primitive
               dialog/primitive
               dialog/alert-primitive
               dialog/drawer-primitive
               popover/primitive
               popover/tooltip-primitive
               select/primitive
               toast/viewport-primitive
               checkbox/primitive
               checkbox/group-primitive
               toggle/primitive
               toggle/group-primitive
               radio/primitive
               listbox/primitive
               combobox/primitive
               autocomplete/primitive
               field/primitive
               field/fieldset-primitive
               button/primitive
               toolbar/primitive]]
    (is (= 26 (count prims)))
    (doseq [pr prims]
      (is (empty? (:role-warnings pr))
          (str "Expected 0 ARIA warnings on " (:name pr) ", got: " (pr-str (:role-warnings pr)))))))
