(ns shadow.grove.ui.protocols
  "Core behavioral protocols for `shadow.grove.ui`.
   Provides static protocol dispatch across primitives and controllers so imperative
   operations compile cleanly under Closure `:advanced` DCE and remain extensible:
   - Handles & cancellation: `IPrimitiveHandle`, `ICancelable`, `IElementBind`
   - High-level primitive controls: `IOverlay`, `IToggle`, `IValue`
   - Behavior controllers: `IRoving`, `IRovingScope`, `IViewport`, `IArea`,
     `IAsyncAction`, `IUndoStack`, `IListbox`, `ISelection`, `IPopupController`.")

(defprotocol IPrimitiveHandle
  "Implemented by Grove ref handles and store instances to unwrap the underlying primitive instance."
  (-unwrap-instance [this]))

(defprotocol ICancelable
  "Implemented by primitive handles and instances to synchronously cancel an active change event."
  (-cancel! [this])
  (-canceled? [this]))

(defprotocol IElementBind
  "Implemented by standalone behavior controllers (e.g. `Virtualizer`, `StickToBottom`) so they
   can be attached directly to DOM elements via `:ui/bind` / `:ui/binds`."
  (-bind-element! [this el env]))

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

(defprotocol IRovingScope
  "Shared roving-tabindex scope implemented by Toolbar and Toggle Group controllers
   so nested Toggle / Toggle Group primitives share their host's single tab stop."
  (-scope-register! [this el item])
  (-scope-claim! [this item])
  (-scope-queue-check! [this])
  (-scope-keydown [this event el])
  (-scope-stop [this])
  (-scope-subscribe [this listener])
  (-scope-orientation [this])
  (-scope-disabled? [this]))

(defprotocol IViewport
  "Implemented by pan/zoom viewport controllers (`behavior/viewport`)."
  (-viewport-get [this])
  (-viewport-set! [this next-vp details])
  (-viewport-pan-by! [this dx dy details])
  (-viewport-zoom-to! [this zoom at details])
  (-viewport-zoom-by! [this factor at details])
  (-viewport-fit! [this rect fit-opts details])
  (-viewport-reveal! [this rect reveal-opts details])
  (-viewport-to-canvas [this client-x client-y])
  (-viewport-to-screen [this point])
  (-viewport-visible [this])
  (-viewport-style [this state]))

(defprotocol IArea
  "Implemented by 2D direct-manipulation area controllers (`behavior/area`)."
  (-area-set! [this next-val details])
  (-area-fractions [this state])
  (-area-thumb-style [this state])
  (-area-thumb-attrs [this state])
  (-area-pointerdown! [this event el])
  (-area-keydown! [this event]))

(defprotocol IAsyncAction
  "Implemented by async action controllers (e.g. `primitives/button`) supporting pending/wait-until."
  (-action-pending? [this])
  (-action-wait-until! [this promise])
  (-action-set-pending! [this pending?]))

(defprotocol IUndoStack
  "Implemented by snapshot undo/redo stack controllers (`behavior/undo`)."
  (-undo-record! [this state opts])
  (-undo-seal! [this])
  (-undo! [this])
  (-redo! [this])
  (-can-undo? [this])
  (-can-redo? [this])
  (-undo-map! [this f])
  (-undo-reset! [this state]))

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
