(ns examples.ui-disclosure
  "Headless disclosure and tabbed navigation primitives from `shadow.grove.ui`:
   `collapsible/primitive`, `collapsible/accordion-primitive`, and `tabs/primitive`.
   Each primitive owns its ARIA wiring, keyboard navigation, and transition timing
   while leaving markup and styling to your component. See [ui-sdk](/ui-sdk/) for
   the core `ui/use`, `ui/sync!`, and `:ui/part` adapter mechanics."
  (:require
    [examples.common :as c]
    [shadow.grove :as sg :refer (defc << css)]
    [shadow.grove.ui :as ui]
    [shadow.grove.ui.primitives.collapsible :as collapsible]
    [shadow.grove.ui.primitives.segmented-control :as segmented]
    [shadow.grove.ui.primitives.tabs :as tabs]))

(defonce app (sg/get-runtime :app))

;; ## collapsible
;;
;; `collapsible/primitive` manages a single disclosure (`:root`, `:trigger`, `:panel`)
;; with automatic `aria-expanded` and `aria-controls` wiring.
;;
;; `ui/when-present` mounts the panel only while it is open or animating out. Before
;; entry and exit, the `:panel` slot measures `--panel-height` and toggles
;; `data-starting-style` and `data-ending-style` so CSS can transition height smoothly
;; from `0px` to `var(--panel-height)` and unmount the DOM node once the exit
;; transition finishes.

(def $disclosure-box
  (css :border :border-gray-200 :rounded-lg :bg-gray-50 :p-3))

(def $panel-anim
  (css :overflow-hidden
    {:height "var(--panel-height, auto)"
     :opacity "1"
     :transition "height 180ms cubic-bezier(0.2, 0.8, 0.2, 1), opacity 140ms ease"}
    ["&[data-starting-style]" {:height "0px" :opacity "0"}]
    ["&[data-ending-style]" {:height "0px" :opacity "0"}]))

(def $panel-inner
  (css :mt-3 :pt-3 :border-t :border-gray-200 :text-sm :text-gray-700))

(defc ui-collapsible-demo []
  (ref panel (ui/use collapsible/primitive {:default-open? false}))
  (bind {:keys [open?]} (ui/sync! panel))

  (event ::collapsible/open-change [_ {:keys [value reason source]} _]
    (c/log! "collapsible open-change" value reason source))

  (render
    (<< [:div {:class $disclosure-box
               :ui/part [panel :root]}
         [:div {:class (css :flex :items-center :justify-between :gap-2 :flex-wrap)}
          [:div
           [:div {:class (css :text-sm :font-semibold :text-gray-900)}
            "Build Configuration Details"]
           [:div {:class c/$muted}
            "Click the trigger to animate height with --panel-height and unmount on exit."]]
          [:div {:class c/$row}
           [:span {:class c/$badge} (if open? "open" "closed")]
           [:button {:class c/$btn
                     :data-test "collapsible-trigger"
                     :ui/part [panel :trigger]}
            (if open? "Hide details" "Show details")]]]

         (ui/when-present [panel :panel]
           (<< [:div {:class $panel-anim
                      :data-test "collapsible-panel"
                      :ui/part [panel :panel]}
                [:div {:class $panel-inner}
                 [:p {:class (css :mb-2)}
                  "Target: " [:code {:class c/$code} ":esm"]
                  " · Output: " [:code {:class c/$code} "dist/js"]
                  " · Source maps: enabled"]
                 [:p {:class c/$muted}
                  "Notice that the panel stays in the DOM during the 180ms collapse animation and unmounts cleanly once finished."]]]))])))

;; ## accordion
;;
;; `collapsible/accordion-primitive` coordinates keyed disclosure items (`:root`,
;; `:item`, `:trigger`, `:panel`) with O(1) `:selects` per key so toggling one
;; section only updates that section's DOM nodes.
;;
;; - **Multi-open** (`{:default-value #{:build} :multiple? true}`): any number of
;;   sections can be open at the same time.
;; - **Single non-collapsible** (`{:default-value :summary :multiple? false :collapsible? false}`):
;;   exactly one section stays open. The sole open trigger receives
;;   `aria-disabled="true"` and ignores clicks until another section is opened.

(def $accordion-grid
  (css {:display "grid"
        :grid-template-columns "1fr"
        :gap "1rem"}
    ["@media (min-width: 720px)" {:grid-template-columns "repeat(2, minmax(0, 1fr))"}]))

(def $accordion-list
  (css :flex :flex-col :gap-2))

(def $accordion-item
  (css :border :border-gray-200 :rounded-lg :bg-gray-50 :overflow-hidden))

(def $accordion-trigger
  (css :w-full :flex :items-center :justify-between :px-3 :py-2 :text-sm :font-semibold :text-gray-900 :cursor-pointer
    {:border "0" :background "transparent" :text-align "left"}
    ["&:hover:not([aria-disabled='true'])" {:background "#f3f4f6"}]
    ["&[data-open]" {:color "#2563eb"}]
    ["&[aria-disabled='true']" {:cursor "default"}]))

(def $accordion-body
  (css :px-3 :pb-3 :text-sm :text-gray-600))

(def doc-sections
  [{:id :build
    :title "Build Pipeline"
    :body "Incremental compilation splits modules cleanly and caches analysis output across restarts."}
   {:id :cache
    :title "Caching Strategy"
    :body "Content-hashed asset filenames enable immutable long-lived HTTP caching at the edge."}
   {:id :deploy
    :title "Deployment Hooks"
    :body "Pre-flight verification runs linting, unit tests, and bundle checks before publishing."}])

(def release-sections
  [{:id :summary
    :title "Release Summary"
    :body "Non-collapsible single mode guarantees one section stays visible so surrounding layout stays stable."}
   {:id :checklist
    :title "Verification Checklist"
    :body "Opening another item closes the previous one and moves aria-disabled=\"true\" to the new sole open trigger."}
   {:id :rollback
    :title "Rollback Procedure"
    :body "Previous immutable build artifacts remain pinned so traffic can revert without recompiling."}])

(defc ui-accordion-demo []
  (ref multi (ui/use collapsible/accordion-primitive
               {:default-value #{:build}
                :multiple? true}))
  (ref single (ui/use collapsible/accordion-primitive
                {:default-value :summary
                 :multiple? false
                 :collapsible? false}))

  (bind {multi-open :value} (ui/sync! multi))
  (bind {single-open :value} (ui/sync! single))

  (event ::collapsible/value-change [_ {:keys [value reason]} ctrl]
    (c/log! (if (identical? ctrl multi) "multi accordion" "single accordion") value reason))

  (render
    (<< [:div {:class $accordion-grid}
         [:div
          [:div {:class (css :flex :items-center :justify-between :mb-2)}
           [:span {:class (css :text-sm :font-semibold :text-gray-900)} "Multi-open"]
           [:span {:class c/$badge} (pr-str multi-open)]]
          [:div {:class $accordion-list :ui/part [multi :root]}
           (sg/each doc-sections :id [{:keys [id title body]}]
             (<< [:div {:class $accordion-item :ui/part [multi :item {:id id}]}
                  [:button {:class $accordion-trigger
                            :data-test (str "multi-trigger-" (name id))
                            :ui/part [multi :trigger {:id id}]}
                   [:span title]
                   [:span {:class (css :text-gray-400)} "▾"]]
                  (ui/when-present [multi :panel {:id id}]
                    (<< [:div {:class $panel-anim
                               :data-test (str "multi-panel-" (name id))
                               :ui/part [multi :panel {:id id}]}
                         [:div {:class $accordion-body} body]]))]))]]

         [:div
          [:div {:class (css :flex :items-center :justify-between :mb-2)}
           [:span {:class (css :text-sm :font-semibold :text-gray-900)} "Single (non-collapsible)"]
           [:span {:class c/$badge} (pr-str single-open)]]
          [:div {:class $accordion-list :ui/part [single :root]}
           (sg/each release-sections :id [{:keys [id title body]}]
             (<< [:div {:class $accordion-item :ui/part [single :item {:id id}]}
                  [:button {:class $accordion-trigger
                            :data-test (str "single-trigger-" (name id))
                            :ui/part [single :trigger {:id id}]}
                   [:span title]
                   [:span {:class (css :text-gray-400)} "▾"]]
                  (ui/when-present [single :panel {:id id}]
                    (<< [:div {:class $panel-anim
                               :data-test (str "single-panel-" (name id))
                               :ui/part [single :panel {:id id}]}
                         [:div {:class $accordion-body} body]]))]))]]])))

;; ## tabs
;;
;; `tabs/primitive` implements WAI-ARIA `tablist` / `tab` / `tabpanel` with roving
;; `tabindex`, a sliding active indicator (`--indicator-left` and
;; `--indicator-width`), and lazy panel mounting via `ui/when-present`.
;;
;; - **Activation mode**: `:automatic` activates a tab as soon as arrow keys move
;;   focus; `:manual` moves roving focus without changing the active panel until
;;   `Enter` or `Space` is pressed. A `segmented/primitive` toggles `:activation`
;;   live via `ui/sync!`.
;; - **Explicit `:dom-id` aliasing**: never place a DOM `:id` attribute on an
;;   element that also carries `:ui/part`. Instead pass `{:dom-id "custom-overview-tab"}`
;;   in the `:ui/part` props map; the primitive applies that ID to the tab and
;;   automatically rewrites the matching panel's `aria-labelledby` to match.

(def $seg-root
  (css :relative :inline-flex :items-center :border :border-gray-200 :rounded-lg :bg-gray-100
    {:padding "0.2rem" :gap "0.15rem"}))

(def $seg-indicator
  (css :absolute :bg-white :rounded-md :shadow-sm :pointer-events-none
    {:top "var(--indicator-top, 0px)"
     :left "var(--indicator-left, 0px)"
     :width "var(--indicator-width, 0px)"
     :height "var(--indicator-height, 0px)"
     :opacity "0"
     :transition "left 160ms cubic-bezier(0.2, 0.8, 0.2, 1), width 160ms cubic-bezier(0.2, 0.8, 0.2, 1), opacity 120ms ease"}
    ["&[data-visible]" {:opacity "1"}]))

(def $seg-item
  (css :relative :text-xs :font-medium :text-gray-600 :cursor-pointer :rounded-md
    {:z-index "1" :padding "0.25rem 0.65rem" :border "0" :background "transparent"}
    ["&:hover:not(:disabled)" {:color "#111827"}]
    ["&[data-selected]" {:color "#111827" :font-weight "600"}]))

(def $tabs-list
  (css :relative :flex :items-center :gap-1 :border-b :border-gray-200))

(def $tabs-indicator
  (css :absolute :pointer-events-none
    {:bottom "-1px"
     :left "var(--indicator-left, 0px)"
     :width "var(--indicator-width, 0px)"
     :height "2px"
     :background "#2563eb"
     :opacity "0"
     :transition "left 160ms cubic-bezier(0.2, 0.8, 0.2, 1), width 160ms cubic-bezier(0.2, 0.8, 0.2, 1), opacity 120ms ease"}
    ["&[data-visible]" {:opacity "1"}]))

(def $tab-btn
  (css :px-3 :py-2 :text-sm :font-medium :text-gray-500 :cursor-pointer
    {:border "0" :background "transparent"}
    ["&:hover" {:color "#111827"}]
    ["&[data-selected]" {:color "#2563eb" :font-weight "600"}]))

(def $tab-panel
  (css :mt-3 :p-4 :rounded-lg :border :border-gray-200 :bg-gray-50 :text-sm :text-gray-700))

(defc ui-tabs-demo []
  (ref state (atom {:tab :overview :activation :automatic}))
  (ref tab-ctrl (ui/use tabs/primitive))
  (ref act-seg (ui/use segmented/primitive))

  (bind {:keys [tab activation]} (sg/watch state))
  (hook (ui/sync! tab-ctrl {:value tab :activation activation}))
  (hook (ui/sync! act-seg {:value activation}))

  (event ::tabs/value-change [_ {:keys [value reason source]} _]
    (c/log! "tab change" value reason source)
    (swap! state assoc :tab value))

  (event ::segmented/value-change [_ {:keys [value]} _]
    (c/log! "activation mode" value)
    (swap! state assoc :activation value))

  (render
    (<< [:div
         [:div {:class (css :flex :items-center :justify-between :gap-2 :flex-wrap :mb-3)}
          [:span {:class c/$muted}
           "Active tab: " [:code {:class c/$code} (pr-str tab)]]
          [:div {:class c/$row}
           [:span {:class c/$muted} "Activation:"]
           [:div {:class $seg-root
                  :aria-label "Tab activation mode"
                  :ui/part [act-seg :root]}
            [:span {:class $seg-indicator :ui/part [act-seg :indicator]}]
            [:button {:class $seg-item
                      :data-test "mode-automatic"
                      :ui/part [act-seg :item {:value :automatic}]}
             "Automatic"]
            [:button {:class $seg-item
                      :data-test "mode-manual"
                      :ui/part [act-seg :item {:value :manual}]}
             "Manual"]]]]

         [:div {:ui/part [tab-ctrl :root]}
          [:div {:class $tabs-list
                 :aria-label "Release views"
                 :ui/part [tab-ctrl :list]}
           [:span {:class $tabs-indicator
                   :data-test "tabs-indicator"
                   :ui/part [tab-ctrl :indicator]}]
           [:button {:class $tab-btn
                     :data-test "tab-overview"
                     :ui/part [tab-ctrl :tab {:value :overview :dom-id "custom-overview-tab"}]}
            "Overview"]
           [:button {:class $tab-btn
                     :data-test "tab-metrics"
                     :ui/part [tab-ctrl :tab {:value :metrics}]}
            "Metrics"]
           [:button {:class $tab-btn
                     :data-test "tab-logs"
                     :ui/part [tab-ctrl :tab {:value :logs}]}
            "Logs"]]

          (ui/when-present [tab-ctrl :panel {:value :overview}]
            (<< [:div {:class $tab-panel
                       :data-test "panel-overview"
                       :ui/part [tab-ctrl :panel {:value :overview}]}
                 [:div {:class (css :font-semibold :text-gray-900 :mb-1)} "Overview"]
                 [:p "The first tab passed "
                  [:code {:class c/$code} "{:dom-id \"custom-overview-tab\"}"]
                  " in its " [:code {:class c/$code} ":ui/part"]
                  " props, so this panel's " [:code {:class c/$code} "aria-labelledby"]
                  " aliases automatically to " [:code {:class c/$code} "\"custom-overview-tab\""] "."]]))

          (ui/when-present [tab-ctrl :panel {:value :metrics}]
            (<< [:div {:class $tab-panel
                       :data-test "panel-metrics"
                       :ui/part [tab-ctrl :panel {:value :metrics}]}
                 [:div {:class (css :font-semibold :text-gray-900 :mb-1)} "Metrics"]
                 [:p "p50 latency: 14 ms · p99 latency: 48 ms · throughput: 1,240 req/s. "
                  "Mounted lazily via " [:code {:class c/$code} "ui/when-present"]
                  " and unmounted when another tab is selected."]]))

          (ui/when-present [tab-ctrl :panel {:value :logs}]
            (<< [:div {:class $tab-panel
                       :data-test "panel-logs"
                       :ui/part [tab-ctrl :panel {:value :logs}]}
                 [:div {:class (css :font-semibold :text-gray-900 :mb-1)} "Logs"]
                 [:p "Switch activation to Manual above, focus a tab, and press ArrowRight: "
                  "roving focus moves across tabs without mounting a new panel until you press Enter."]]))]])))

;; # page

(defc ui-root []
  (render
    (c/page "ui disclosure"
      {"collapsible" (ui-collapsible-demo)
       "accordion"   (ui-accordion-demo)
       "tabs"        (ui-tabs-demo)})))

(defn init []
  (c/render! app (ui-root)))

(defn ^:dev/after-load reload! []
  (c/render! app (ui-root)))
