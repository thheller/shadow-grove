(ns examples.ui-select
  "Headless single-select dropdowns and searchable multi-select comboboxes built with
   `shadow.grove.ui.primitives.select`. Options hold native ClojureScript keyword values,
   popups render in the browser Top Layer (`popover=\"manual\"`) anchored to their trigger,
   and `:highlighted` updates bypass component re-renders completely via `:live` keys and
   O(1) `:selects`."
  (:require
    [examples.common :as c]
    [shadow.grove :as sg :refer (defc << css)]
    [shadow.grove.ui :as ui]
    [shadow.grove.ui.primitives.select :as select]))

(defonce app (sg/get-runtime :app))

;; ## single select with keyword values
;;
;; `select/primitive` stores ClojureScript keywords (`:us-east`, `:eu-central`, ...)
;; directly as `:value`. Passing `:items` at initialization enables closed-trigger
;; typeahead before the listbox has ever mounted.
;;
;; The dropdown mounts lazily inside `ui/when-present` and opens in the Top Layer
;; positioned with `{:side :bottom :align :start}`. Option highlight and checkmark
;; states come purely from `[data-highlighted]` and `[data-selected]::after` in CSS,
;; so `sg/each` option items never close over the current selection.

(def $select-trigger
  (css :inline-flex :items-center :justify-between :gap-2 :px-3 :py-1 :border :border-gray-300 :rounded :bg-white :text-sm :cursor-pointer
    {:min-width "15rem"}
    ["&:hover:not(:disabled)" {:background "#f9fafb"}]
    ["&[data-open]" {:border-color "#2563eb"}]))

(def $select-content
  (css :bg-white :border :border-gray-300 :rounded-lg :shadow-lg :flex :flex-col
    {:min-width "max(var(--anchor-width, 15rem), 16rem)"
     :max-width "min(26rem, calc(100vw - 1.5rem))"
     :padding "0.35rem"
     :gap "0.3rem"
     :transform-origin "var(--transform-origin, center top)"
     :opacity "1"
     :transform "scale(1)"
     :transition "opacity 120ms ease, transform 140ms ease"}
    ["&[data-starting-style]" {:opacity "0" :transform "scale(0.97)"}]
    ["&[data-ending-style]" {:opacity "0" :transform "scale(0.97)"}]))

(def $select-list
  (css :overflow-y-auto :flex :flex-col
    {:max-height "min(16rem, calc(var(--available-height, 260px) - 3.5rem))"
     :gap "0.1rem"
     :outline "none"}))

(def $select-option
  (css :flex :items-center :justify-between :gap-2 :px-2 :py-1 :rounded :text-sm :cursor-pointer :select-none
    ["&[data-highlighted]" {:background "#eff6ff" :color "#2563eb"}]
    ["&[data-selected]" {:font-weight "600"}]
    ["&[data-selected]::after" {:content "\"✓\""
                                :font-family "ui-monospace, SFMono-Regular, Menlo, Consolas, monospace"
                                :font-size "0.8rem"
                                :color "#2563eb"}]
    ["&[data-disabled]" {:opacity "0.45" :cursor "not-allowed"}]))

(def regions
  [{:value :us-east      :label "US East (Virginia)"     :keywords ["iad" "virginia" "na"]}
   {:value :us-west      :label "US West (Oregon)"       :keywords ["pdx" "oregon" "na"]}
   {:value :eu-central   :label "EU Central (Frankfurt)" :keywords ["fra" "frankfurt" "germany"]}
   {:value :eu-west      :label "EU West (Dublin)"       :keywords ["dub" "dublin" "ireland"]}
   {:value :ap-south     :label "AP South (Mumbai)"      :keywords ["bom" "mumbai" "india"]}
   {:value :ap-northeast :label "AP Northeast (Tokyo)"   :keywords ["nrt" "tokyo" "japan"]}])

(def region-by-key
  (into {} (map (juxt :value identity)) regions))

(defc ui-region-select []
  (ref sel (ui/use select/primitive {:items regions :default-value :us-east}))
  (bind {:keys [value]} (ui/sync! sel))

  (event ::select/value-change [_ {:keys [value reason source]} _]
    (c/log! "region select" value reason source))

  (render
    (<< [:div {:class c/$row :ui/part [sel :root]}
         [:button {:class $select-trigger
                   :data-test "region-select-trigger"
                   :aria-label "Deployment region"
                   :ui/part [sel :trigger]}
          [:span (or (:label (get region-by-key value)) "Choose region…")]
          [:span {:class (css :text-gray-400)} "▾"]]

         [:span {:class c/$badge :data-test "region-select-value"} (pr-str value)]

         (ui/when-present [sel :content]
           (<< [:div {:class $select-content
                      :data-test "region-select-content"
                      :ui/part [sel :content {:side :bottom :align :start}]}
                [:div {:class $select-list
                       :data-test "region-select-list"
                       :ui/part [sel :list]}
                 (sg/each regions :value [{:keys [value label keywords]}]
                   (<< [:div {:class $select-option
                              :data-test (str "region-opt-" (name value))
                              :ui/part [sel :item {:value value :label label :keywords keywords}]}
                        [:span label]]))]]))])))

;; ## searchable multi-select combobox (200 items)
;;
;; Passing `{:multiple? true :filter :fuzzy :searchable? true}` turns the same
;; primitive into a searchable multi-select combobox over 200 modules.
;;
;; - **Single combobox role**: because `:searchable? true` is set, the search
;;   `:input` holds `role="combobox"` and `aria-activedescendant`, while the
;;   `:trigger` button does not duplicate `role="combobox"`.
;; - **Zero re-renders on highlight**: `:highlighted` is declared `:live` and
;;   indexed via O(1) `:selects`. Arrowing through all 200 options patches only
;;   the outgoing and incoming `[data-highlighted]` nodes and the input's
;;   `aria-activedescendant` — watch the `× n` host render badge stay flat.
;; - **Controlled selection + chips + `:clear` slot**: selected keywords render
;;   as removable chips, and the `:clear` slot empties the selection and disables
;;   itself automatically when empty.

(def $select-search
  (css :w-full :px-2 :py-1 :border :border-gray-300 :rounded :bg-gray-50 :text-sm
    [:focus :outline-none :border-blue-500 :bg-white]))

(def $chip-wrap
  (css :flex :flex-wrap :gap-1 :mt-3))

(def $chip
  (css :inline-flex :items-center :gap-1 :px-2 :rounded-full :text-xs :font-medium
    {:background "#eff6ff"
     :border "1px solid #bfdbfe"
     :color "#2563eb"
     :line-height "1.6"}))

(def $chip-x
  (css :cursor-pointer :font-semibold
    {:border "0"
     :background "transparent"
     :padding "0 0.1rem"
     :line-height "1"
     :color "#2563eb"}))

(def core-modules
  [{:value :core/router   :label "Core Router"         :keywords ["core" "router" "routing"]}
   {:value :core/cache    :label "Core Cache"          :keywords ["core" "cache" "memory"]}
   {:value :ui/layout     :label "UI Layout"           :keywords ["ui" "layout" "grid"]}
   {:value :net/http      :label "HTTP Client"         :keywords ["net" "http" "fetch"]}
   {:value :net/ws        :label "WebSocket Client"    :keywords ["net" "ws" "socket"]}
   {:value :data/store    :label "Data Store"          :keywords ["data" "store" "kv"]}
   {:value :data/query    :label "Query Engine"        :keywords ["data" "query" "index"]}
   {:value :auth/oauth    :label "OAuth Provider"      :keywords ["auth" "oauth" "token"]}
   {:value :auth/session  :label "Session Manager"     :keywords ["auth" "session" "cookie"]}
   {:value :obs/metrics   :label "Metrics Collector"   :keywords ["obs" "metrics" "stats"]}
   {:value :obs/tracing   :label "Distributed Tracing" :keywords ["obs" "tracing" "spans"]}
   {:value :build/bundler :label "Asset Bundler"       :keywords ["build" "bundler" "esm"]}])

(def generated-modules
  (mapv (fn [i]
          {:value (keyword (str "pkg-" i) (str "mod-" i))
           :label (str "pkg-" i " / mod-" i)
           :keywords [(str "m" i) (str "p" i)]})
        (range 1 189)))

(def modules
  (into core-modules generated-modules))

(def module-by-key
  (into {} (map (juxt :value identity)) modules))

(defn module-label [k]
  (or (:label (get module-by-key k)) (str k)))

(defc ui-module-combobox []
  (ref selected-ref (atom [:core/cache :net/http]))
  (ref combo (ui/use select/primitive {:multiple? true
                                       :filter :fuzzy
                                       :searchable? true}))

  (bind selected (sg/watch selected-ref))
  (hook (ui/sync! combo {:value selected}))

  (event ::select/value-change [_ {:keys [value reason source]} _]
    (c/log! "combobox value-change" (count value) reason source)
    (reset! selected-ref value))

  (event ::remove-module! [_ {:keys [id]} _]
    (c/log! "remove chip" id)
    (swap! selected-ref (fn [xs] (filterv #(not= % id) xs))))

  (render
    (<< [:div {:data-test "module-combo-root"
               :ui/part [combo :root]}
         [:div {:class c/$row}
          [:button {:class $select-trigger
                    :data-test "module-combo-trigger"
                    :aria-label "Select modules"
                    :ui/part [combo :trigger]}
           [:span (str (count selected) " of " (count modules) " modules selected")]
           [:span {:class (css :text-gray-400)} "▾"]]

          [:button {:class c/$btn
                    :data-test "module-combo-clear"
                    :ui/part [combo :clear]}
           "Clear all"]

          [:span {:class c/$muted} "host renders " (c/render-count ::combobox)]]

         [:div {:class $chip-wrap :data-test "module-chips"}
          (if (seq selected)
            (sg/each selected identity [mod-key]
              (<< [:span {:class $chip :data-test "module-chip"}
                   (module-label mod-key)
                   [:button {:class $chip-x
                             :type "button"
                             :aria-label (str "Remove " (module-label mod-key))
                             :on-click {:e ::remove-module! :id mod-key}}
                    "×"]]))
            (<< [:span {:class c/$muted} "No modules selected."]))]

         (ui/when-present [combo :content]
           (<< [:div {:class $select-content
                      :data-test "module-combo-content"
                      :ui/part [combo :content {:side :bottom :align :start}]}
                [:input {:class $select-search
                         :data-test "module-combo-input"
                         :placeholder "Fuzzy search 200 modules (e.g. router, m42)…"
                         :aria-label "Filter modules"
                         :ui/part [combo :input]}]
                [:div {:class $select-list
                       :data-test "module-combo-list"
                       :ui/part [combo :list]}
                 (sg/each modules :value [{:keys [value label keywords]}]
                   (<< [:div {:class $select-option
                              :ui/part [combo :item {:value value :label label :keywords keywords}]}
                        [:span label]]))]]))])))

;; # page

(defc ui-root []
  (render
    (c/page "ui select"
      {"single select with keyword values" (ui-region-select)
       "searchable multi-select combobox (200 items)" (ui-module-combobox)})))

(defn init []
  (c/render! app (ui-root)))

(defn ^:dev/after-load reload! []
  (c/render! app (ui-root)))
