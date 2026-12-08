(ns shadow.grove.ui.roles
  "WAI-ARIA role ontology and dev-time invariant checking for UI primitives.
   Validates static slot contracts via `check-slot-definition` (role names, `:focus`,
   `:press`, `:keys`) and rendered static + live attributes via `check-slot-attrs`
   (required ARIA states and role-restricted attribute support)."
  (:require
    [clojure.set :as set]))

(def valid-roles
  #{"alert" "alertdialog" "application" "article" "banner" "button" "cell"
    "checkbox" "columnheader" "combobox" "complementary" "contentinfo"
    "definition" "dialog" "directory" "document" "feed" "figure" "form"
    "grid" "gridcell" "group" "heading" "img" "link" "list" "listbox"
    "listitem" "log" "main" "marquee" "math" "menu" "menubar" "menuitem"
    "menuitemcheckbox" "menuitemradio" "meter" "navigation" "none" "note"
    "option" "presentation" "progressbar" "radio" "radiogroup" "region"
    "row" "rowgroup" "rowheader" "scrollbar" "search" "searchbox" "separator"
    "slider" "spinbutton" "status" "switch" "tab" "table" "tablist" "tabpanel"
    "term" "textbox" "timer" "toolbar" "tooltip" "tree" "treegrid" "treeitem"})

(def focusable-roles
  #{"button" "checkbox" "combobox" "gridcell" "menuitem" "menuitemcheckbox"
    "menuitemradio" "option" "radio" "searchbox" "slider" "spinbutton"
    "switch" "tab" "textbox" "treeitem"})

(def pressable-roles
  #{"button" "checkbox" "menuitem" "menuitemcheckbox" "menuitemradio"
    "option" "radio" "switch" "tab"})

(def keyed-roles
  #{"combobox" "listbox" "menu" "menubar" "radiogroup" "slider"
    "spinbutton" "tablist" "toolbar" "tree"})

(def required-states
  {"checkbox" #{:aria-checked}
   "switch" #{:aria-checked}
   "radio" #{:aria-checked}
   "menuitemcheckbox" #{:aria-checked}
   "menuitemradio" #{:aria-checked}
   "option" #{:aria-selected}
   "tab" #{:aria-selected}
   "combobox" #{:aria-expanded}
   "slider" #{:aria-valuenow}
   "scrollbar" #{:aria-controls :aria-valuenow}})

(def aria-support
  "Maps role-restricted ARIA attributes to the set of roles that permit them."
  {:aria-checked #{"checkbox" "menuitemcheckbox" "menuitemradio" "option" "radio" "switch" "treeitem"}
   :aria-selected #{"gridcell" "option" "row" "tab" "columnheader" "rowheader" "treeitem"}
   :aria-pressed #{"button"}
   :aria-orientation #{"listbox" "menu" "menubar" "radiogroup" "scrollbar" "separator"
                       "slider" "tablist" "toolbar" "tree" "treegrid"}
   :aria-multiselectable #{"grid" "listbox" "tablist" "tree" "treegrid"}
   :aria-modal #{"dialog" "alertdialog"}
   :aria-activedescendant #{"application" "combobox" "composite" "group" "textbox"
                            "grid" "listbox" "menu" "menubar" "radiogroup" "row"
                            "searchbox" "tablist" "toolbar" "tree" "treegrid"}
   :aria-valuenow #{"meter" "progressbar" "scrollbar" "separator" "slider" "spinbutton"}
   :aria-valuemin #{"meter" "progressbar" "scrollbar" "separator" "slider" "spinbutton"}
   :aria-valuemax #{"meter" "progressbar" "scrollbar" "separator" "slider" "spinbutton"}
   :aria-valuetext #{"meter" "progressbar" "scrollbar" "separator" "slider" "spinbutton"}
   :aria-expanded #{"application" "button" "checkbox" "combobox" "gridcell" "link"
                    "listbox" "menuitem" "menuitemcheckbox" "menuitemradio" "row"
                    "rowheader" "switch" "tab" "treeitem"}})

(def valid-focus-modes
  #{:roving :tab-stop :active-descendant :native})

(defn exempt? [x]
  (and (map? x) (string? (:none x))))

(defn declared-roles
  "Returns the vector of roles declared by a slot definition."
  [{:keys [role roles]}]
  (cond
    (string? role) [role]
    (fn? role) (vec roles)
    :else []))

(defn check-slot-definition
  "Validates static WAI-ARIA role contracts on a slot definition.
   Returns a vector of warning maps (empty when valid)."
  [prim-name slot-kw {:keys [role roles focus press keys on] :as slot-def}]
  (let [role-list (declared-roles slot-def)
        warnings (volatile! [])]
    (when (and (fn? role) (empty? roles))
      (vswap! warnings conj
        {:type :missing-roles
         :primitive prim-name
         :slot slot-kw
         :message "Dynamic :role function must also declare exhaustive :roles vector."}))
    (doseq [r role-list]
      (when-not (contains? valid-roles r)
        (vswap! warnings conj
          {:type :unknown-role
           :primitive prim-name
           :slot slot-kw
           :role r
           :message (str "Unknown WAI-ARIA role: " (pr-str r))}))
      (when (and (contains? focusable-roles r)
                 (nil? focus))
        (vswap! warnings conj
          {:type :missing-focus
           :primitive prim-name
           :slot slot-kw
           :role r
           :message (str "Role " (pr-str r) " takes focus; declare :focus (:roving, :tab-stop, :active-descendant, :native, or {:none \"why\"}).")}))
      (when (and (contains? pressable-roles r)
                 (nil? press))
        (vswap! warnings conj
          {:type :missing-press
           :primitive prim-name
           :slot slot-kw
           :role r
           :message (str "Role " (pr-str r) " activates; declare :press or {:none \"why\"}.")}))
      (when (and (contains? keyed-roles r)
                 (nil? keys))
        (vswap! warnings conj
          {:type :missing-keys
           :primitive prim-name
           :slot slot-kw
           :role r
           :message (str "Role " (pr-str r) " has keyboard interactions; declare :keys or {:none \"why\"}.")})))
    (when (and (some? focus)
               (not (fn? focus))
               (not (exempt? focus))
               (not (contains? valid-focus-modes focus)))
      (vswap! warnings conj
        {:type :invalid-focus
         :primitive prim-name
         :slot slot-kw
         :focus focus
         :message (str "Invalid :focus mode " (pr-str focus))}))
    (when (and (some? keys)
               (not (exempt? keys))
               (not (fn? (:keydown on))))
      (vswap! warnings conj
        {:type :keys-without-keydown
         :primitive prim-name
         :slot slot-kw
         :message "Slot declares :keys without an :on {:keydown ...} handler."}))
    @warnings))

(defn check-slot-attrs
  "Validates rendered attributes (combined static + live) against a slot's resolved WAI-ARIA role.
   Returns a vector of warning maps."
  [prim-name slot-kw role attrs-map live-attrs-map]
  (if-not (string? role)
    []
    (let [combined (merge attrs-map live-attrs-map)
          warnings (volatile! [])
          req (get required-states role)]
      (when (seq req)
        (let [base-missing (set/difference req (into #{} (keep (fn [[k v]] (when (some? v) k))) combined))
              ;; Native <input type="range"> provides slider value natively without aria-valuenow
              missing (if (and (= role "slider") (= "range" (:type combined)))
                        (disj base-missing :aria-valuenow)
                        base-missing)]
          (doseq [attr missing]
            (vswap! warnings conj
              {:type :missing-required-aria
               :primitive prim-name
               :slot slot-kw
               :role role
               :attr attr
               :message (str "Role " (pr-str role) " requires " attr ".")}))))
      (doseq [[k v] combined
              :when (some? v)
              :let [allowed (get aria-support k)]
              :when (and allowed (not (contains? allowed role)))]
        (vswap! warnings conj
          {:type :disallowed-aria
           :primitive prim-name
           :slot slot-kw
           :role role
           :attr k
           :message (str k " is not allowed on role " (pr-str role) ".")}))
      @warnings)))
