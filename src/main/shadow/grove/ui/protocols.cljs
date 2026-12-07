(ns shadow.grove.ui.protocols
  "Core behavioral protocols for `shadow.grove.ui` (see doc/ui-sdk.md).
   Replaces JS-style maps of closures with static protocol dispatch so imperative
   operations (`ui/open!`, `ui/close!`, `ui/toggle!`, `ui/set-value!`, `ui/commit!`)
   work uniformly across primitives, compile cleanly under Closure `:advanced` DCE,
   and remain open to user-defined custom primitives.")

(defprotocol IPrimitiveHandle
  "Implemented by Grove ref handles and store instances to unwrap the underlying primitive instance."
  (-unwrap-instance [this]))

(defprotocol ICancelable
  "Implemented by primitive handles and instances to synchronously cancel an active change event."
  (-cancel! [this])
  (-canceled? [this]))

(defprotocol IOverlay
  "Implemented by overlay primitives and controllers (Dialog, Alert Dialog, Drawer, Popover, Tooltip, Select, Collapsible)."
  (-open? [this])
  (-open! [this opts])
  (-close! [this opts])
  (-toggle! [this opts]))

(defprotocol IToggle
  "Implemented by binary toggle primitives (Switch, Collapsible)."
  (-checked? [this])
  (-set-checked! [this next-v details])
  (-toggle-checked! [this details]))

(defprotocol IValue
  "Implemented by value-bearing primitives (Segmented Control, Tabs, Slider, Number Input, Select, Accordion)."
  (-value [this])
  (-set-value! [this next-v details])
  (-commit-value! [this details]))

(defprotocol IRoving
  "Implemented by roving-tabindex focus controllers (`behavior/roving`)."
  (-roving-items [this])
  (-roving-check! [this])
  (-roving-tab-index [this state part])
  (-roving-focus! [this item-key])
  (-roving-keydown [this event el])
  (-roving-bind [this el part]))

(defprotocol IListbox
  "Implemented by listbox controllers (`behavior/listbox`)."
  (-option-id [this item-key])
  (-active-id [this state])
  (-highlighted [this state])
  (-highlight! [this item-key])
  (-move! [this step])
  (-visible-items [this])
  (-enabled-items [this])
  (-matches-part? [this entry])
  (-listbox-order [this])
  (-reset-typeahead! [this])
  (-listbox-keydown [this event opts]))

(defprotocol ISelection
  "Implemented by single/multi-selection controllers (`behavior/listbox`)."
  (-selected? [this state item-key])
  (-choose! [this item-key details])
  (-toggle-select! [this item-key details])
  (-extend-select! [this to-key details])
  (-toggle-all! [this details])
  (-reset-anchor! [this]))

(defprotocol IPopupController
  "Internal popup host protocol consumed by reusable popup slot builders (`behavior/popup`)."
  (-popup-dismiss! [this reason opts])
  (-popup-focus-trigger! [this])
  (-popup-schedule-hover-open! [this opts])
  (-popup-schedule-hover-close! [this event])
  (-popup-cancel-hover! [this])
  (-popup-bind-content [this el part])
  (-popup-bind-backdrop [this el part])
  (-popup-bind-title [this el part])
  (-popup-bind-description [this el part]))
