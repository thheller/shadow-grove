(ns shadow.grove.components-test
  (:require
    ["jsdom" :refer (JSDOM)]
    [cljs.test :as ct :refer (deftest is async)]
    [shadow.grove :as sg :refer (defc <<)]
    [shadow.grove.components :as comp]
    [shadow.grove.protocols :as gp]
    [shadow.grove.runtime :as rt]))

(defn make-env [rt-id]
  (let [dom (JSDOM. "<!DOCTYPE html>")
        doc (-> dom .-window .-document)]

    ;; same hack as grove-test, document is used directly in a few places
    (set! js/global -document doc)

    {:root (.-body doc)
     :rt-ref (sg/get-runtime rt-id)}))

(defn wait []
  (js/Promise. (fn [resolve] (js/setTimeout resolve 10))))

(defn run-steps
  "runs each step fn, waiting for scheduled updates to finish in between"
  [done steps]
  (-> (reduce
        (fn [p step]
          (.then p (fn [] (step) (wait))))
        (js/Promise.resolve nil)
        steps)
      (.catch (fn [e]
                (js/console.error e)
                (is (nil? e) "step failed")))
      (.then done)))

(defn take-log! [log-ref]
  (let [log @log-ref]
    (reset! log-ref [])
    log))

(defc ui-bind-as [state-ref log-ref]
  (bind {:keys [a b] :as all}
    (sg/watch state-ref))
  (bind a-out
    (swap! log-ref conj :a)
    (str "a=" a))
  (bind b-out
    (swap! log-ref conj :b)
    (str "b=" b))
  (bind all-out
    (swap! log-ref conj :all)
    (count all))
  (render
    (swap! log-ref conj :render)
    (str a-out " " b-out " " all-out)))

(deftest test-bind-destructure-as
  (let [{:keys [root rt-ref]} (make-env ::bind-as)
        state-ref (atom {:a 1 :b 2})
        log-ref (atom [])]

    (async done
      (run-steps done
        [(fn []
           (sg/render rt-ref root (ui-bind-as state-ref log-ref))
           (is (= [:a :b :all :render] (take-log! log-ref)))
           (is (= "a=1 b=2 2" (.-textContent root))))

         ;; unrelated key changes, only things using the :as value run
         (fn [] (swap! state-ref assoc :c 3))
         (fn []
           (is (= [:all :render] (take-log! log-ref)))
           (is (= "a=1 b=2 3" (.-textContent root))))

         ;; a changes, b must not run. all is marked changed without comparing
         (fn [] (swap! state-ref assoc :a 10))
         (fn []
           (is (= [:a :all :render] (take-log! log-ref)))
           (is (= "a=10 b=2 3" (.-textContent root))))

         ;; b changes, a must not run
         (fn [] (swap! state-ref assoc :b 20))
         (fn []
           (is (= [:b :all :render] (take-log! log-ref)))
           (is (= "a=10 b=20 3" (.-textContent root))))]))))

(defc ui-bind-no-as [state-ref log-ref]
  (bind {:keys [a]}
    (sg/watch state-ref))
  (bind a-out
    (swap! log-ref conj :a)
    (str "a=" a))
  (render
    (swap! log-ref conj :render)
    a-out))

(deftest test-bind-destructure-no-as
  (let [{:keys [root rt-ref]} (make-env ::bind-no-as)
        state-ref (atom {:a 1})
        log-ref (atom [])]

    (async done
      (run-steps done
        [(fn []
           (sg/render rt-ref root (ui-bind-no-as state-ref log-ref))
           (is (= [:a :render] (take-log! log-ref)))
           (is (= "a=1" (.-textContent root))))

         ;; nothing uses the full value, so an unrelated change stops right there
         (fn [] (swap! state-ref assoc :c 3))
         (fn []
           (is (= [] (take-log! log-ref)))
           (is (= "a=1" (.-textContent root))))

         (fn [] (swap! state-ref assoc :a 2))
         (fn []
           (is (= [:a :render] (take-log! log-ref)))
           (is (= "a=2" (.-textContent root))))]))))

(defc ui-arg-destructure [{:keys [x y] :as m} log-ref]
  (bind x-out
    (swap! log-ref conj :x)
    (str "x=" x))
  (bind y-out
    (swap! log-ref conj :y)
    (str "y=" y))
  (render
    (str x-out " " y-out " " (count m))))

(deftest test-arg-destructure
  (let [{:keys [root rt-ref]} (make-env ::arg-destructure)
        log-ref (atom [])]

    (async done
      (run-steps done
        [(fn []
           (sg/render rt-ref root (ui-arg-destructure {:x 1 :y 2} log-ref))
           (is (= [:x :y] (take-log! log-ref)))
           (is (= "x=1 y=2 2" (.-textContent root))))

         (fn []
           (sg/render rt-ref root (ui-arg-destructure {:x 1 :y 3} log-ref))
           (is (= [:y] (take-log! log-ref)))
           (is (= "x=1 y=3 2" (.-textContent root))))

         (fn []
           (sg/render rt-ref root (ui-arg-destructure {:x 1 :y 3 :z 4} log-ref))
           (is (= [] (take-log! log-ref)))
           (is (= "x=1 y=3 3" (.-textContent root))))]))))

(defc ui-misc-destructure [state-ref fallback]
  ;; vector, nested map, :or using an arg, & rest
  (bind [first-item {:keys [deep] :or {deep fallback}} & more]
    (sg/watch state-ref))
  (render
    (str first-item "/" deep "/" (pr-str more))))

(deftest test-misc-destructure
  (let [{:keys [root rt-ref]} (make-env ::misc-destructure)
        state-ref (atom [1 {} 3 4])]

    (async done
      (run-steps done
        [(fn []
           (sg/render rt-ref root (ui-misc-destructure state-ref "fb"))
           (is (= "1/fb/(3 4)" (.-textContent root))))

         ;; :or default uses the arg, so arg change must re-run the destructure
         (fn []
           (sg/render rt-ref root (ui-misc-destructure state-ref "fb2"))
           (is (= "1/fb2/(3 4)" (.-textContent root))))

         (fn [] (reset! state-ref [1 {:deep "d"} 3]))
         (fn []
           (is (= "1/d/(3)" (.-textContent root))))

         (fn [] (reset! state-ref [1 {:deep "d"}]))
         (fn []
           (is (= "1/d/nil" (.-textContent root))))]))))

(defn seed-args [^clj seed]
  (.-args seed))

(defc ui-arg-keys [{:keys [foo]}]
  (render (str foo)))

(defc ui-arg-keys-as [{:keys [foo] :as m}]
  (render (str foo (count m))))

(deftest test-arg-destructure-on-call
  ;; destructured when called, the seed only holds what the component binds
  (is (= [1] (seed-args (ui-arg-keys {:foo 1}))))
  ;; so keys it doesn't bind don't make seeds differ
  (is (= (ui-arg-keys {:foo 1}) (ui-arg-keys {:foo 1 :bar 2})))
  (is (not= (ui-arg-keys {:foo 1}) (ui-arg-keys {:foo 2})))

  ;; :as keeps the map
  (is (= #{1 {:foo 1}} (set (seed-args (ui-arg-keys-as {:foo 1})))))
  (is (not= (ui-arg-keys-as {:foo 1}) (ui-arg-keys-as {:foo 1 :bar 2}))))

;; stand-in for :keys! until the compiler supports it
;; a vector destructure of something not sequential throws too
(defc ui-arg-throws [[a b]]
  (render (str a b)))

(deftest test-arg-destructure-throws-on-call
  (is (= [1 2] (seed-args (ui-arg-throws [1 2]))))
  ;; throws in the caller, without anything mounting
  (is (thrown? js/Error (ui-arg-throws 1))))

(defc ui-arg-rest [a & more]
  (render (str a (pr-str more))))

(deftest test-arg-rest
  (is (= [1 [2 3]] (seed-args (ui-arg-rest 1 2 3))))
  (is (= [1 nil] (seed-args (ui-arg-rest 1))))
  ;; arity check is an assert, elided in release builds
  (when ^boolean js/goog.DEBUG
    (is (thrown? js/Error (ui-arg-rest)))))

(defc ui-arg-stable [{:keys [^:stable id label]} log-ref]
  (effect :mount [env]
    (swap! log-ref conj [:mount id]))
  (render (str id ":" label)))

(deftest test-arg-destructure-stable
  (let [{:keys [root rt-ref]} (make-env ::arg-stable)
        log-ref (atom [])]

    (async done
      (run-steps done
        [(fn []
           (sg/render rt-ref root (ui-arg-stable {:id 1 :label "a"} log-ref))
           (is (= "1:a" (.-textContent root))))

         (fn []
           (is (= [[:mount 1]] (take-log! log-ref)))
           ;; label is not stable, updates in place
           (sg/render rt-ref root (ui-arg-stable {:id 1 :label "b"} log-ref))
           (is (= "1:b" (.-textContent root))))

         (fn []
           (is (= [] (take-log! log-ref)))
           ;; id is, remounts
           (sg/render rt-ref root (ui-arg-stable {:id 2 :label "b"} log-ref))
           (is (= "2:b" (.-textContent root))))

         (fn []
           (is (= [[:mount 2]] (take-log! log-ref))))]))))

;; ref

(defn ref-probe [log-ref label]
  ;; init value, constructed once with the component env
  (reify
    gp/IRefInit
    (-ref-init [_ env]
      (swap! log-ref conj [:init label (some? (::comp/component env))])
      (reify
        gp/IRefRender
        (-ref-before-render! [_ env]
          (swap! log-ref conj [:before label]))
        (-ref-after-render! [_ env]
          (swap! log-ref conj [:after label]))
        gp/IRefDestroy
        (-ref-destroy! [_]
          (swap! log-ref conj [:destroy label]))))))

(defc ui-ref [^:stable id ^:stable log-ref ^:stable holder label]
  (ref counter
    (doto (atom 0) (->> (vreset! holder))))
  (ref probe
    (ref-probe log-ref id))
  ;; later refs may use earlier ones
  (ref prefix
    (str "#" id "/" @counter))
  (bind n
    (sg/watch counter))
  (bind big?
    (> n 5))
  (bind same
    ;; only uses refs, so never runs again
    (swap! log-ref conj :same)
    counter)
  (render
    (str prefix ":" label ":" big?)))

(deftest test-ref-lifecycle
  (let [{:keys [root rt-ref]} (make-env ::ref-lifecycle)
        log-ref (atom [])
        holder (volatile! nil)]

    (async done
      (run-steps done
        [(fn []
           (sg/render rt-ref root (ui-ref 1 log-ref holder "a"))
           (is (= [[:init 1 true] :same [:before 1] [:after 1]] (take-log! log-ref)))
           (is (= "#1/0:a:false" (.-textContent root))))

         ;; non-stable arg changes, refs stay
         (fn []
           (sg/render rt-ref root (ui-ref 1 log-ref holder "b"))
           (is (= [[:before 1] [:after 1]] (take-log! log-ref)))
           (is (= "#1/0:b:false" (.-textContent root))))

         ;; big? stays false, render skipped, so no notification
         (fn [] (swap! @holder inc))
         (fn []
           (is (= [] (take-log! log-ref)))
           (is (= "#1/0:b:false" (.-textContent root))))

         (fn [] (swap! @holder + 10))
         (fn []
           (is (= [[:before 1] [:after 1]] (take-log! log-ref)))
           (is (= "#1/0:b:true" (.-textContent root))))

         ;; stable arg changes, remounts with new refs, old ones destroyed after
         (fn []
           (sg/render rt-ref root (ui-ref 2 log-ref holder "b"))
           (is (= [[:init 2 true] :same [:before 2] [:after 2] [:destroy 1]] (take-log! log-ref)))
           (is (= "#2/0:b:false" (.-textContent root))))

         (fn []
           (sg/render rt-ref root "done")
           (is (= [[:destroy 2]] (take-log! log-ref)))
           (is (= "done" (.-textContent root))))]))))

(defc ui-ref-field [edits field log-ref]
  (bind value
    (sg/watch edits #(get % field)))
  (render
    (swap! log-ref conj [:field field])
    (str (name field) "=" value ";")))

(defc ui-ref-form [^:stable holder log-ref]
  (ref edits
    (doto (atom {}) (->> (vreset! holder))))
  (render
    (swap! log-ref conj :form)
    (<< (ui-ref-field edits :a log-ref)
        (ui-ref-field edits :b log-ref))))

(deftest test-ref-passed-to-children
  ;; ref never changes, so children only update from their own reads
  (let [{:keys [root rt-ref]} (make-env ::ref-children)
        log-ref (atom [])
        holder (volatile! nil)]

    (async done
      (run-steps done
        [(fn []
           (sg/render rt-ref root (ui-ref-form holder log-ref))
           (is (= [:form [:field :a] [:field :b]] (take-log! log-ref)))
           (is (= "a=;b=;" (.-textContent root))))

         (fn [] (swap! @holder assoc :a 1))
         (fn []
           (is (= [[:field :a]] (take-log! log-ref)))
           (is (= "a=1;b=;" (.-textContent root))))

         (fn [] (swap! @holder assoc :b 2))
         (fn []
           (is (= [[:field :b]] (take-log! log-ref)))
           (is (= "a=1;b=2;" (.-textContent root))))]))))

;; opts must survive without any ^:stable args
(defc ui-custom-supports
  {:supports? (fn [old new] (= (quot (first old) 10) (quot (first new) 10)))}
  [id log-ref]
  (effect :mount [env]
    (swap! log-ref conj [:mount id]))
  (render (str id)))

(deftest test-custom-supports-without-stable
  (let [{:keys [root rt-ref]} (make-env ::custom-supports)
        log-ref (atom [])]

    (async done
      (run-steps done
        [(fn []
           (sg/render rt-ref root (ui-custom-supports 1 log-ref))
           (is (= "1" (.-textContent root))))

         (fn []
           (is (= [[:mount 1]] (take-log! log-ref)))
           ;; supports? true, updates in place
           (sg/render rt-ref root (ui-custom-supports 2 log-ref))
           (is (= "2" (.-textContent root))))

         (fn []
           (is (= [] (take-log! log-ref)))
           ;; supports? false, remounts
           (sg/render rt-ref root (ui-custom-supports 12 log-ref))
           (is (= "12" (.-textContent root))))

         (fn []
           (is (= [[:mount 12]] (take-log! log-ref))))]))))

(defc ui-ref-dom [log-ref]
  ;; same as (bind el (sg/ref)), filled by :dom/ref
  (ref el)
  (effect :mount [env]
    (swap! log-ref conj [:mounted (.-tagName @el)]))
  (render
    (<< [:span {:dom/ref el} "x"])))

(deftest test-ref-default-dom-ref
  (let [{:keys [root rt-ref]} (make-env ::ref-dom)
        log-ref (atom [])]

    (async done
      (run-steps done
        [(fn []
           (sg/render rt-ref root (ui-ref-dom log-ref)))

         (fn []
           (is (= [[:mounted "SPAN"]] (take-log! log-ref))))]))))

;; effects running after an update render may invalidate their own component
(defc ui-effect-invalidates [^:stable state-ref label]
  (bind n (sg/watch state-ref))
  (effect :auto [env]
    ;; label changes after mount, effect runs from the update render this time
    (when (= label "b")
      (swap! state-ref inc)))
  (render (str label n)))

(deftest test-effect-invalidates-own-component
  (let [{:keys [root rt-ref]} (make-env ::effect-invalidates)
        state-ref (atom 0)]

    (async done
      (run-steps done
        [(fn []
           (sg/render rt-ref root (ui-effect-invalidates state-ref "a"))
           (is (= "a0" (.-textContent root))))

         (fn []
           (sg/render rt-ref root (ui-effect-invalidates state-ref "b")))

         (fn []
           (is (= 1 @state-ref))
           (is (= "b1" (.-textContent root))))]))))

;; multi-arity fn and let/loop shadowing in defc

(defc ui-multi-arity-and-shadow [a b log-ref]
  (bind f
    (fn
      ([a] (str "one:" a))
      ([a b] (str "two:" a ":" b))))
  (bind g
    (fn named
      ([x] (named x 0))
      ([x y] (+ x y))))
  (bind only-uses-b
    (swap! log-ref conj :only-uses-b)
    (let [a 100]
      (+ a b)))
  (bind loop-shadow
    (swap! log-ref conj :loop-shadow)
    (loop [a 0 acc 0]
      (if (< a 3)
        (recur (inc a) (+ acc a))
        (+ acc b))))
  (render
    (str (f 1) "," (f 1 2) "," (g 5) "," only-uses-b "," loop-shadow "," a)))

(deftest test-defc-multi-arity-fn-and-shadowing
  (let [{:keys [root rt-ref]} (make-env ::multi-arity-shadow)
        log-ref (atom [])]

    (async done
      (run-steps done
        [(fn []
           (sg/render rt-ref root (ui-multi-arity-and-shadow 1 2 log-ref))
           (is (= "one:1,two:1:2,5,102,5,1" (.-textContent root)))
           (is (= [:only-uses-b :loop-shadow] (take-log! log-ref))))

         ;; changing a must NOT re-run binds that shadowed a in let/loop
         (fn []
           (sg/render rt-ref root (ui-multi-arity-and-shadow 99 2 log-ref))
           (is (= "one:1,two:1:2,5,102,5,99" (.-textContent root)))
           (is (= [] (take-log! log-ref))))

         ;; changing b re-runs binds that use b
         (fn []
           (sg/render rt-ref root (ui-multi-arity-and-shadow 99 10 log-ref))
           (is (= "one:1,two:1:2,5,110,13,99" (.-textContent root)))
           (is (= [:only-uses-b :loop-shadow] (take-log! log-ref))))]))))

;; dispatch-up! from a root component must reach RootEventTarget

(sg/deftx root-inc! []
  [tx-env ev e]
  (update-in tx-env [::root-dispatch :n] inc))

(defc ui-root-dispatch []
  (bind n (sg/kv-lookup ::root-dispatch :n))
  (event ::root-inc! [env ev e]
    (sg/dispatch-up! env ev))
  (render
    (<< [:button {:on-click (root-inc!)} (str "n=" n)])))

(deftest test-dispatch-up-from-root
  (let [{:keys [root rt-ref]} (make-env ::root-dispatch-rt)]
    (sg/add-kv-table rt-ref ::root-dispatch {} {:n 0})

    (async done
      (run-steps done
        [(fn []
           (sg/render rt-ref root (ui-root-dispatch))
           (is (= "n=0" (.-textContent root))))

         (fn []
           (.click (.querySelector root "button")))

         (fn []
           (is (= "n=1" (.-textContent root))))]))))

;; suspended component receiving new non-stable args must wake and re-evaluate

(defc ui-suspend-on-arg [id]
  (bind item (sg/kv-lookup ::susp-arg id))
  (hook (when-not item (sg/suspend!)))
  (render
    (<< [:span (str "item:" item)])))

(deftest test-suspended-component-updates-on-new-args
  (let [{:keys [root rt-ref]} (make-env ::susp-arg-rt)]
    (sg/add-kv-table rt-ref ::susp-arg {} {:ready "ok"})

    (async done
      (run-steps done
        [(fn []
           (sg/render rt-ref root (ui-suspend-on-arg :missing))
           ;; suspended, nothing rendered
           (is (= "" (.-textContent root))))

         ;; parent passes a new arg whose data IS present -> must wake and render
         (fn []
           (sg/render rt-ref root (ui-suspend-on-arg :ready))
           (is (= "item:ok" (.-textContent root))))]))))

;; SlotRef -reset! from another component running at the same slot idx (0) must still invalidate

(defn slot-0-trigger [holder]
  (let [ref (rt/claim-slot! ::slot-0-trigger)]
    (when (nil? @ref)
      (reset! ref 0)
      (vreset! holder ref))
    @ref))

(defc ui-slot-0-target [holder]
  (bind v (slot-0-trigger holder))
  (render (str "target=" v)))

(defc ui-slot-0-writer [holder trigger]
  ;; also slot 0, writes to target's slot-0 ref while running its own slot 0
  (bind _
    (when (and trigger @holder)
      (reset! @holder trigger))
    trigger)
  (render (str "writer=" trigger)))

(deftest test-slot-ref-reset-from-other-component-same-idx
  (let [{:keys [root rt-ref]} (make-env ::slot-ref-same-idx)
        holder (volatile! nil)]

    (async done
      (run-steps done
        [(fn []
           (sg/render rt-ref root
             (<< (ui-slot-0-target holder)
                 (ui-slot-0-writer holder nil)))
           (is (= "target=0writer=" (.-textContent root))))

         (fn []
           (sg/render rt-ref root
             (<< (ui-slot-0-target holder)
                 (ui-slot-0-writer holder 42))))

         (fn []
           (is (= "target=42writer=42" (.-textContent root))))]))))

;; dynamic :on-* event map starting as nil still applies :e/prevent-default when armed,
;; and does NOT preventDefault when disarmed

(defc ui-dynamic-ev-opts [armed? log-ref]
  (event ::go! [env ev e]
    (swap! log-ref conj [:fired (.-defaultPrevented e)]))
  (render
    (<< [:a {:href "#x"
             :on-click (when armed? {:e ::go! :e/prevent-default true})}
         "go"])))

(deftest test-dynamic-event-options-from-nil
  (let [{:keys [root rt-ref]} (make-env ::dyn-ev-opts)
        log-ref (atom [])
        dispatch-click (fn []
                         (let [a (.querySelector root "a")
                               win (.-defaultView (.-ownerDocument root))
                               ev (new (.-Event win) "click" #js {:bubbles true :cancelable true})]
                           (.dispatchEvent a ev)
                           (.-defaultPrevented ev)))]

    (async done
      (run-steps done
        [(fn []
           ;; starts disarmed (nil)
           (sg/render rt-ref root (ui-dynamic-ev-opts false log-ref))
           (is (false? (dispatch-click)))
           (is (= [] (take-log! log-ref))))

         (fn []
           ;; now armed -> :e/prevent-default must take effect
           (sg/render rt-ref root (ui-dynamic-ev-opts true log-ref))
           (is (true? (dispatch-click)))
           (is (= [[:fired true]] (take-log! log-ref))))

         (fn []
           ;; disarmed again -> must NOT call preventDefault
           (sg/render rt-ref root (ui-dynamic-ev-opts false log-ref))
           (is (false? (dispatch-click)))
           (is (= [] (take-log! log-ref))))]))))

;; destructured value cells do not count against the 30-slot limit

(defc ui-many-destructured [state-a state-b log-ref]
  ;; 20 keys + :as = 21 values, 1 runnable slot
  (bind {:keys [k1 k2 k3 k4 k5 k6 k7 k8 k9 k10
                k11 k12 k13 k14 k15 k16 k17 k18 k19 k20]
         :as ma}
    (sg/watch state-a))
  ;; 20 keys (no :as) = 21 values, 1 runnable slot
  (bind {:keys [m1 m2 m3 m4 m5 m6 m7 m8 m9 m10
                m11 m12 m13 m14 m15 m16 m17 m18 m19 m20]}
    (sg/watch state-b))
  ;; total values so far: 42 (> 30), runnable slots: 2
  (bind derived-k1
    (swap! log-ref conj :k1)
    (str "k1=" k1))
  (bind derived-m20
    (swap! log-ref conj :m20)
    (str "m20=" m20))
  (bind derived-count
    (swap! log-ref conj :count)
    (count ma))
  ;; events should still read destructured values that nothing else depends on
  (event ::read-unused! [env ev e]
    (swap! log-ref conj [:ev k15 m15]))
  (render
    (swap! log-ref conj :render)
    (<< [:button {:on-click {:e ::read-unused!}}
         (str derived-k1 " " derived-m20 " " derived-count " " k20)])))

(deftest test-many-destructured-values-past-30
  (let [{:keys [root rt-ref]} (make-env ::many-destructured)
        state-a (atom {:k1 "a1" :k15 "a15" :k20 "a20"})
        state-b (atom {:m15 "b15" :m20 "b20"})
        log-ref (atom [])]

    ;; only 5 runnable slots, 45 total value entries
    (is (= 5 (alength (.-slots ui-many-destructured))))
    (is (= 45 (.-value-count ui-many-destructured)))

    (async done
      (run-steps done
        [(fn []
           (sg/render rt-ref root (ui-many-destructured state-a state-b log-ref))
           (is (= [:k1 :m20 :count :render] (take-log! log-ref)))
           (is (= "k1=a1 m20=b20 3 a20" (.-textContent root))))

         ;; changing an unused key on state-b (no :as) must not run anything or render
         (fn [] (swap! state-b assoc :m15 "b15-new"))
         (fn []
           (is (= [] (take-log! log-ref)))
           (is (= "k1=a1 m20=b20 3 a20" (.-textContent root))))

         ;; event handler still sees the updated destructured cell past index 30
         (fn [] (.click (.querySelector root "button")))
         (fn []
           (is (= [[:ev "a15" "b15-new"]] (take-log! log-ref))))

         ;; changing m20 only re-runs derived-m20 and render
         (fn [] (swap! state-b assoc :m20 "b20-new"))
         (fn []
           (is (= [:m20 :render] (take-log! log-ref)))
           (is (= "k1=a1 m20=b20-new 3 a20" (.-textContent root))))

         ;; changing k20 (used directly in render, plus :as ma) skips derived-k1 and derived-m20
         (fn [] (swap! state-a assoc :k20 "a20-new"))
         (fn []
           (is (= [:count :render] (take-log! log-ref)))
           (is (= "k1=a1 m20=b20-new 3 a20-new" (.-textContent root))))]))))

;; exactly 30 runnable slots (indices 0..29) + destructured cells works cleanly

(defc ui-max-30-slots [arg-x state-ref log-ref]
  (bind {:keys [a b c d]} (sg/watch state-ref)) ;; slot 0 (+ 4 cells)
  (bind s1 (+ a 1))    ;; 1
  (bind s2 (+ s1 1))   ;; 2
  (bind s3 (+ s2 1))   ;; 3
  (bind s4 (+ s3 1))   ;; 4
  (bind s5 (+ s4 1))   ;; 5
  (bind s6 (+ s5 1))   ;; 6
  (bind s7 (+ s6 1))   ;; 7
  (bind s8 (+ s7 1))   ;; 8
  (bind s9 (+ s8 1))   ;; 9
  (bind s10 (+ s9 1))  ;; 10
  (bind s11 (+ s10 1)) ;; 11
  (bind s12 (+ s11 1)) ;; 12
  (bind s13 (+ s12 1)) ;; 13
  (bind s14 (+ s13 1)) ;; 14
  (bind s15 (+ s14 1)) ;; 15
  (bind s16 (+ s15 1)) ;; 16
  (bind s17 (+ s16 1)) ;; 17
  (bind s18 (+ s17 1)) ;; 18
  (bind s19 (+ s18 1)) ;; 19
  (bind s20 (+ s19 1)) ;; 20
  (bind s21 (+ s20 1)) ;; 21
  (bind s22 (+ s21 1)) ;; 22
  (bind s23 (+ s22 1)) ;; 23
  (bind s24 (+ s23 1)) ;; 24
  (bind s25 (+ s24 1)) ;; 25
  (bind s26 (+ s25 1)) ;; 26
  (bind s27 (+ s26 1)) ;; 27
  (bind s28 (+ s27 1)) ;; 28
  (bind s29 (do (swap! log-ref conj :s29) (+ s28 arg-x))) ;; 29 (bit 29)
  (render (str s29 ":" b)))

(deftest test-max-30-runnable-slots
  (let [{:keys [root rt-ref]} (make-env ::max-30-slots)
        state-ref (atom {:a 1 :b "x"})
        log-ref (atom [])]

    (is (= 30 (alength (.-slots ui-max-30-slots))))
    (is (= 34 (.-value-count ui-max-30-slots)))

    (async done
      (run-steps done
        [(fn []
           (sg/render rt-ref root (ui-max-30-slots 100 state-ref log-ref))
           (is (= [:s29] (take-log! log-ref)))
           (is (= "129:x" (.-textContent root))))

         ;; arg-x only affects slot 29 (bit 29)
         (fn []
           (sg/render rt-ref root (ui-max-30-slots 200 state-ref log-ref))
           (is (= [:s29] (take-log! log-ref)))
           (is (= "229:x" (.-textContent root))))

         ;; changing b only triggers render, not s29
         (fn [] (swap! state-ref assoc :b "y"))
         (fn []
           (is (= [] (take-log! log-ref)))
           (is (= "229:y" (.-textContent root))))

         ;; changing a cascades through all 30 slots to s29
         (fn [] (swap! state-ref assoc :a 2))
         (fn []
           (is (= [:s29] (take-log! log-ref)))
           (is (= "230:y" (.-textContent root))))]))))

;; 0-slot component (slot-values nil, dirty-slots 0)

(defc ui-no-slots [x]
  (render (str "val=" x)))

(deftest test-zero-slots-component
  (let [{:keys [root rt-ref]} (make-env ::zero-slots)]
    (is (= 0 (alength (.-slots ui-no-slots))))
    (is (= 0 (.-value-count ui-no-slots)))
    (sg/render rt-ref root (ui-no-slots 1))
    (is (= "val=1" (.-textContent root)))
    (sg/render rt-ref root (ui-no-slots 2))
    (is (= "val=2" (.-textContent root)))))

;; child mount effect and unmount cleanup invalidating a parent slot during parent render

(defc ui-child-invalidates-parent [^:stable state-ref]
  (effect :mount [_]
    (swap! state-ref assoc :tick 1 :extra "mounted")
    (fn []
      (swap! state-ref assoc :tick nil :extra "unmounted")))
  (render "child"))

(defc ui-parent-with-child-effect [^:stable state-ref]
  (bind {:keys [page extra]} (sg/watch state-ref))
  (bind title (str "page=" page))
  (render
    (<< [:div title ":" extra ":"
         (sg/suspense {:fallback "loading" :timeout 0}
           (if (= :child page)
             (ui-child-invalidates-parent state-ref)
             "other"))])))

(deftest test-child-effect-and-cleanup-invalidate-parent-during-render
  (let [{:keys [root rt-ref]} (make-env ::child-effect-parent)
        state-ref (atom {:page :other :tick nil :extra "init"})]

    (async done
      (run-steps done
        [(fn []
           (sg/render rt-ref root (ui-parent-with-child-effect state-ref))
           (is (= "page=:other:init:other" (.-textContent root))))

         ;; mounting child invalidates parent's slot 0 during parent's ap/update!
         (fn [] (swap! state-ref assoc :page :child))
         (fn []
           (is (= 1 (:tick @state-ref)))
           (is (= "page=:child:mounted:child" (.-textContent root))))

         ;; unmounting child runs cleanup which invalidates parent's slot 0 during parent's ap/update!
         (fn [] (swap! state-ref assoc :page :other))
         (fn []
           (is (nil? (:tick @state-ref)))
           (is (= "page=:other:unmounted:other" (.-textContent root))))

         ;; mount and unmount again to make sure parent scheduling stayed intact
         (fn [] (swap! state-ref assoc :page :child))
         (fn []
           (is (= 1 (:tick @state-ref)))
           (is (= "page=:child:mounted:child" (.-textContent root))))]))))

;; failing component must clear dirty state and unschedule instead of spinning

(defc ui-failing-comp [^:stable state-ref]
  (bind {:keys [boom? label]} (sg/watch state-ref))
  (render
    (when boom?
      (throw (js/Error. "boom")))
    (str "ok:" label)))

(deftest test-failing-component-unschedules
  (let [{:keys [root rt-ref]} (make-env ::failing-comp)
        state-ref (atom {:boom? false :label "a"})
        errors (atom [])
        orig-handler comp/handle-error-state!]

    (set! comp/handle-error-state!
      (fn [c ex]
        (swap! errors conj (.-message ex))))

    (async done
      (-> (js/Promise.resolve nil)
          (.then (fn []
                   (sg/render rt-ref root (ui-failing-comp state-ref))
                   (is (= "ok:a" (.-textContent root)))
                   (wait)))
          (.then (fn []
                   (swap! state-ref assoc :boom? true)
                   (wait)))
          (.then (fn []
                   (is (= ["boom"] @errors))
                   ;; scheduler work-set must be empty after the error
                   (let [^sg/RootScheduler sched (::sg/scheduler @rt-ref)]
                     (is (= 0 (.-size (.-work-set sched)))))
                   ;; recovering on a later valid update works cleanly
                   (swap! state-ref assoc :boom? false :label "b")
                   (wait)))
          (.then (fn []
                   (is (= ["boom"] @errors))
                   (is (= "ok:b" (.-textContent root)))))
          (.finally (fn []
                      (set! comp/handle-error-state! orig-handler)
                      (done)))))))
