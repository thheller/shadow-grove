(ns examples.ui-controls
  "Value and selection primitives from `shadow.grove.ui`:
   `switch`, `slider`, `number-input`, and `segmented-control`.

   Each control is headless: the primitive manages roles, ARIA state, keyboard stepping,
   pointer drag/repeat lifecycles, and CSS custom properties (`--slider-percent`,
   `--indicator-left`, `--indicator-width`), while components provide markup and styles
   through `css` and `data-*` selectors.

   See [ui-sdk](/ui-sdk/) for the core adapter mechanics (`ui/use`, `ui/sync!`,
   cancellation, `:ui/parts`, `:dom-id`)."
  (:require
    [examples.common :as c]
    [shadow.grove :as sg :refer (defc deftx << css)]
    [shadow.grove.ui :as ui]
    [shadow.grove.ui.primitives.number-input :as number-input]
    [shadow.grove.ui.primitives.segmented-control :as segmented]
    [shadow.grove.ui.primitives.slider :as slider]
    [shadow.grove.ui.primitives.switch :as switch]))

(defonce app (sg/get-runtime :app))

;; ## switch
;;
;; `switch/primitive` implements a binary toggle (`role="switch"`, `aria-checked`,
;; `data-checked` / `data-unchecked`, `data-disabled`) that activates on click, Space,
;; and Enter. Pass `:checked?` and `:disabled?` through `(hook (ui/sync! sw {...}))` for
;; KV-controlled state.

(def $switch
  (css :relative :inline-flex :items-center :rounded-full :border :cursor-pointer
    {:width "2.5rem"
     :height "1.4rem"
     :padding "0.15rem"
     :border-color "#d1d5db"
     :background "#e5e7eb"
     :transition "background-color 140ms ease, border-color 140ms ease"}
    ["&[data-checked]" {:background "#2563eb"
                        :border-color "#2563eb"}]
    ["&[data-disabled]" {:opacity "0.5"
                         :cursor "not-allowed"}]
    ["&:focus-visible" {:outline "2px solid #2563eb"
                        :outline-offset "2px"}]))

(def $switch-thumb
  (css :rounded-full :bg-white
    {:display "block"
     :width "1rem"
     :height "1rem"
     :box-shadow "0 1px 2px rgba(0,0,0,0.2)"
     :transform "translateX(0)"
     :transition "transform 140ms cubic-bezier(0.2, 0.8, 0.2, 1)"}
    ["&[data-checked]" {:transform "translateX(1.1rem)"}]))

(deftx set-monitoring! [{:keys [value reason source]}]
  [tx-env _ _]
  (c/log! "switch" {:monitoring? value :reason reason :source source})
  (assoc-in tx-env [:controls :monitoring?] value))

(deftx toggle-switch-disabled! []
  [tx-env _ _]
  (update-in tx-env [:controls :switch-disabled?] not))

(defc ui-switch-demo []
  (ref sw (ui/use switch/primitive))

  (event ::switch/checked-change [env ev _]
    (sg/run-tx env (set-monitoring! ev)))

  (bind {:keys [monitoring? switch-disabled?]} (sg/kv-lookup :controls))
  (hook (ui/sync! sw {:checked? monitoring? :disabled? switch-disabled?}))

  (render
    (<< [:div {:class c/$row}
         [:button {:class $switch
                   :data-test "monitor-switch"
                   :aria-label "Audio monitoring"
                   :ui/part [sw :root]}
          [:span {:class $switch-thumb :ui/part [sw :thumb]}]]
         [:span (css :text-sm) "Audio monitoring"]
         [:span {:class c/$badge :data-test "monitor-status"}
          (if monitoring? "on" "off")]
         [:label (css :inline-flex :items-center :gap-2 :text-sm :cursor-pointer {:margin-left "0.75rem"})
          [:input {:type "checkbox"
                   :data-test "monitor-disabled"
                   :checked switch-disabled?
                   :on-change (toggle-switch-disabled!)}]
          "Disabled"]])))

;; ## slider
;;
;; `slider/primitive` separates live preview from final commit:
;;
;; - `::slider/value-change` fires continuously while dragging or stepping with the
;;   keyboard so the UI updates smoothly.
;; - `::slider/value-commit` fires once on `pointerup`, `keyup`, or `blur` when the
;;   value actually changed — ideal for network requests or expensive side effects.
;; - `:value-text` writes live `aria-valuetext` on the `role="slider"` thumb, while
;;   `--slider-percent` drives the track indicator and thumb position in CSS.
;; - Drag tracking uses a single shared capture state with a mouse-buttons guard so
;;   hovering never moves the slider before a drag or after release.
;;
;; Focus **Volume** and press `Shift+ArrowRight`: live volume jumps by `+10` immediately
;; while the commit counter waits until `keyup`. Press `Home` to jump to `0%`.

(def $slider-stack
  (css :flex :gap-4 {:flex-direction "column"}))

(def $slider-root
  (css :flex :gap-1 {:flex-direction "column" :width "100%"}))

(def $slider-header
  (css :flex :items-center :justify-between :gap-2 :flex-wrap))

(def $slider-track
  (css :relative :rounded-full :border :cursor-pointer
    {:height "0.45rem"
     :border-color "#d1d5db"
     :background "#e5e7eb"
     :touch-action "none"
     :margin "0.5rem 0"}))

(def $slider-indicator
  (css :absolute :rounded-full
    {:top "-1px"
     :bottom "-1px"
     :left "-1px"
     :width "calc(var(--slider-percent, 0%) + 1px)"
     :background "#2563eb"
     :pointer-events "none"}))

(def $slider-indicator-amber
  (css :absolute :rounded-full
    {:top "-1px"
     :bottom "-1px"
     :left "-1px"
     :width "calc(var(--slider-percent, 0%) + 1px)"
     :background "#d97706"
     :pointer-events "none"}))

(def $slider-thumb
  (css :absolute :rounded-full :bg-white
    {:top "50%"
     :left "var(--slider-percent, 0%)"
     :width "1.15rem"
     :height "1.15rem"
     :border "2px solid #2563eb"
     :box-shadow "0 1px 3px rgba(0,0,0,0.2)"
     :transform "translate(-50%, -50%)"
     :cursor "grab"
     :touch-action "none"
     :transition "transform 100ms ease, box-shadow 120ms ease"}
    ["&[data-dragging]" {:transform "translate(-50%, -50%) scale(1.15)"
                         :cursor "grabbing"
                         :box-shadow "0 2px 6px rgba(37, 99, 235, 0.35)"}]
    ["&:focus-visible" {:outline "2px solid #2563eb"
                        :outline-offset "2px"}]))

(def $slider-thumb-amber
  (css :absolute :rounded-full :bg-white
    {:top "50%"
     :left "var(--slider-percent, 0%)"
     :width "1.15rem"
     :height "1.15rem"
     :border "2px solid #d97706"
     :box-shadow "0 1px 3px rgba(0,0,0,0.2)"
     :transform "translate(-50%, -50%)"
     :cursor "grab"
     :touch-action "none"
     :transition "transform 100ms ease, box-shadow 120ms ease"}
    ["&[data-dragging]" {:transform "translate(-50%, -50%) scale(1.15)"
                         :cursor "grabbing"
                         :box-shadow "0 2px 6px rgba(217, 119, 6, 0.35)"}]
    ["&:focus-visible" {:outline "2px solid #d97706"
                        :outline-offset "2px"}]))

(defn format-tone [v]
  (str (when (pos? v) "+") v " dB"))

(deftx set-volume! [{:keys [value]}]
  [tx-env _ _]
  (assoc-in tx-env [:controls :volume] value))

(deftx commit-volume! [{:keys [value reason source]}]
  [tx-env _ _]
  (c/log! "volume commit" {:value value :reason reason :source source})
  (-> tx-env
      (assoc-in [:controls :volume-committed] value)
      (update-in [:controls :volume-commits] inc)))

(deftx set-tone! [{:keys [value]}]
  [tx-env _ _]
  (assoc-in tx-env [:controls :tone] value))

(deftx commit-tone! [{:keys [value reason source]}]
  [tx-env _ _]
  (c/log! "tone commit" {:value value :reason reason :source source})
  (assoc-in tx-env [:controls :tone-committed] value))

(defc ui-slider-demo []
  (ref vol-slider (ui/use slider/primitive
                    {:min 0
                     :max 100
                     :step 1
                     :large-step 10
                     :value-text #(str % "%")}))
  (ref tone-slider (ui/use slider/primitive
                     {:min -50
                      :max 50
                      :step 5
                      :large-step 15
                      :value-text format-tone}))

  (event ::slider/value-change [env ev ctrl]
    (if (identical? ctrl vol-slider)
      (sg/run-tx env (set-volume! ev))
      (sg/run-tx env (set-tone! ev))))

  (event ::slider/value-commit [env ev ctrl]
    (if (identical? ctrl vol-slider)
      (sg/run-tx env (commit-volume! ev))
      (sg/run-tx env (commit-tone! ev))))

  (bind {:keys [volume volume-committed volume-commits tone tone-committed]}
    (sg/kv-lookup :controls))

  (hook (ui/sync! vol-slider {:value volume}))
  (hook (ui/sync! tone-slider {:value tone}))

  (render
    (<< [:div {:class $slider-stack}
         [:div {:class $slider-root :ui/part [vol-slider :root]}
          [:div {:class $slider-header}
           [:span (css :text-sm :font-semibold) "Volume"]
           [:div {:class c/$row}
            [:span {:class c/$muted} "live " [:b {:data-test "volume-live"} (str volume "%")]]
            [:span {:class c/$muted} "committed " [:b {:data-test "volume-committed"} (str volume-committed "%")]]
            [:span {:class c/$badge} "commits " [:span {:data-test "volume-commits"} volume-commits]]]]
          [:div {:class $slider-track
                 :data-test "volume-track"
                 :ui/part [vol-slider :track]}
           [:div {:class $slider-indicator :ui/part [vol-slider :indicator]}]
           [:div {:class $slider-thumb
                  :data-test "volume-thumb"
                  :aria-label "Volume"
                  :ui/part [vol-slider :thumb]}]]]

         [:div {:class $slider-root :ui/part [tone-slider :root]}
          [:div {:class $slider-header}
           [:span (css :text-sm :font-semibold) "Tone Balance"]
           [:div {:class c/$row}
            [:span {:class c/$muted} "live " [:b {:data-test "tone-live"} (format-tone tone)]]
            [:span {:class c/$muted} "committed " [:b {:data-test "tone-committed"} (format-tone tone-committed)]]]]
          [:div {:class $slider-track
                 :data-test "tone-track"
                 :ui/part [tone-slider :track]}
           [:div {:class $slider-indicator-amber :ui/part [tone-slider :indicator]}]
           [:div {:class $slider-thumb-amber
                  :data-test "tone-thumb"
                  :aria-label "Tone balance"
                  :ui/part [tone-slider :thumb]}]]]])))

;; ## number input
;;
;; `number-input/primitive` exposes a decimal `role="spinbutton"` input paired with
;; hold-to-repeat `:decrement` and `:increment` buttons (`shadow.grove.ui.behavior.repeat`).
;; Values snap cleanly to exact decimal steps (`0.5`), clamp to `[:min :max]`, and split
;; `::number-input/value-change` from `::number-input/value-commit` (fired once on
;; `keyup`, button release, `Enter`, or `blur`). Pressing `Escape` restores the draft to
;; the value before editing started.

(def $stepper-group
  (css :inline-flex :border :border-gray-300 :rounded :overflow-hidden :bg-white
    {:align-items "stretch"}))

(def $stepper-btn
  (css :inline-flex :items-center :justify-center :bg-gray-50 :text-gray-900 :font-semibold :cursor-pointer
    {:width "2.25rem"
     :height "2.1rem"
     :font-size "1rem"
     :user-select "none"
     :touch-action "manipulation"}
    ["&:hover:not(:disabled)" {:background "#e5e7eb"}]
    ["&:disabled" {:opacity "0.45" :cursor "not-allowed"}]))

(def $stepper-input
  (css :font-mono :text-sm :font-semibold :bg-white :text-gray-900
    {:width "4.5rem"
     :text-align "center"
     :border-left "1px solid #d1d5db"
     :border-right "1px solid #d1d5db"
     :padding "0 0.4rem"}
    ["&:focus" {:outline "none" :background "#eff6ff"}]))

(defn format-gain [v]
  (str (.toFixed (double v) 1) " dB"))

(deftx set-gain! [{:keys [value]}]
  [tx-env _ _]
  (assoc-in tx-env [:controls :gain] value))

(deftx commit-gain! [{:keys [value reason source]}]
  [tx-env _ _]
  (c/log! "gain commit" {:value value :reason reason :source source})
  (-> tx-env
      (assoc-in [:controls :gain-committed] value)
      (update-in [:controls :gain-commits] inc)))

(defc ui-number-input-demo []
  (ref stepper (ui/use number-input/primitive
                 {:min 10.0
                  :max 30.0
                  :step 0.5
                  :large-step 2.0}))

  (event ::number-input/value-change [env ev _]
    (sg/run-tx env (set-gain! ev)))

  (event ::number-input/value-commit [env ev _]
    (sg/run-tx env (commit-gain! ev)))

  (bind {:keys [gain gain-committed gain-commits]} (sg/kv-lookup :controls))
  (hook (ui/sync! stepper {:value gain}))

  (render
    (<< [:div {:class c/$row}
         [:div {:ui/part [stepper :root]}
          [:div {:class $stepper-group :ui/part [stepper :group]}
           [:button {:class $stepper-btn
                     :data-test "gain-dec"
                     :ui/part [stepper :decrement]}
            "−"]
           [:input {:class $stepper-input
                    :data-test "gain-input"
                    :aria-label "Output gain"
                    :ui/part [stepper :input]}]
           [:button {:class $stepper-btn
                     :data-test "gain-inc"
                     :ui/part [stepper :increment]}
            "+"]]]
         [:span (css :text-sm :font-semibold) "Output gain (10.0–30.0)"]
         [:span {:class c/$muted} "live " [:b {:data-test "gain-live"} (format-gain gain)]]
         [:span {:class c/$muted} "committed " [:b {:data-test "gain-committed"} (format-gain gain-committed)]]
         [:span {:class c/$badge} "commits " [:span {:data-test "gain-commits"} gain-commits]]])))

;; ## segmented control
;;
;; `segmented/primitive` renders a `role="radiogroup"` strip of `role="radio"` buttons
;; backed by native ClojureScript keyword values. Only the active item holds
;; `tabindex="0"` (roving tabindex); `ArrowLeft` and `ArrowRight` move focus and
;; selection together, wrapping around at the ends (`:loop? true` by default).
;;
;; The `:indicator` slot measures the selected button and writes `--indicator-left`,
;; `--indicator-width`, `--indicator-top`, `--indicator-height`, and `data-visible` so
;; the highlight pill glides smoothly in CSS.

(def layout-modes
  [{:value :auto :label "Auto"}
   {:value :compact :label "Compact"}
   {:value :standard :label "Standard"}
   {:value :expanded :label "Expanded"}])

(def $seg-root
  (css :relative :inline-flex :items-center :border :border-gray-200 :rounded-lg :bg-gray-100
    {:padding "0.2rem"
     :gap "0.15rem"}))

(def $seg-indicator
  (css :absolute :bg-white :rounded :shadow-sm
    {:top "var(--indicator-top, 0px)"
     :left "var(--indicator-left, 0px)"
     :width "var(--indicator-width, 0px)"
     :height "var(--indicator-height, 0px)"
     :pointer-events "none"
     :opacity "0"
     :transition "left 160ms cubic-bezier(0.2, 0.8, 0.2, 1), width 160ms cubic-bezier(0.2, 0.8, 0.2, 1), opacity 100ms ease"}
    ["&[data-visible]" {:opacity "1"}]))

(def $seg-item
  (css :relative :text-sm :cursor-pointer :rounded :text-gray-600
    {:z-index "1"
     :padding "0.3rem 0.75rem"
     :background "transparent"
     :font-weight "500"
     :transition "color 120ms ease"}
    ["&:hover:not(:disabled)" {:color "#111827"}]
    ["&[data-selected]" {:color "#111827"
                         :font-weight "600"}]
    ["&:focus-visible" {:outline "2px solid #2563eb"
                        :outline-offset "1px"}]))

(deftx set-layout-mode! [{:keys [value reason source]}]
  [tx-env _ _]
  (c/log! "segmented" {:layout-mode value :reason reason :source source})
  (assoc-in tx-env [:controls :layout-mode] value))

(defc ui-segmented-demo []
  (ref seg (ui/use segmented/primitive))

  (event ::segmented/value-change [env ev _]
    (sg/run-tx env (set-layout-mode! ev)))

  (bind layout-mode (sg/kv-lookup :controls :layout-mode))
  (hook (ui/sync! seg {:value layout-mode}))

  (render
    (<< [:div {:class c/$row}
         [:div {:class $seg-root
                :data-test "layout-seg"
                :aria-label "Workspace layout mode"
                :ui/part [seg :root]}
          [:span {:class $seg-indicator :ui/part [seg :indicator]}]
          (sg/each layout-modes :value [{:keys [value label]}]
            (<< [:button {:class $seg-item
                          :ui/part [seg :item {:value value}]}
                 label]))]
         [:span {:class c/$badge :data-test "layout-value"} (name layout-mode)]])))

;; # page

(defc ui-root []
  (render
    (c/page "ui controls"
      {"switch" (ui-switch-demo)
       "slider" (ui-slider-demo)
       "number input" (ui-number-input-demo)
       "segmented control" (ui-segmented-demo)})))

(defn init []
  (sg/add-kv-table app :controls {}
    {:monitoring? true
     :switch-disabled? false
     :volume 60
     :volume-committed 60
     :volume-commits 0
     :tone 0
     :tone-committed 0
     :gain 20.0
     :gain-committed 20.0
     :gain-commits 0
     :layout-mode :standard})
  (c/render! app (ui-root)))

(defn ^:dev/after-load reload! []
  (c/render! app (ui-root)))
