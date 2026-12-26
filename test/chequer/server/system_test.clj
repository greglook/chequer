(ns chequer.server.system-test
  (:require
    [chequer.server.system :as system]
    [clojure.test :refer [deftest is testing]]))


(defn- recording
  "A system definition whose components log their lifecycle events to the atom events."
  [events]
  {:a {:const 1}
   :b {:start (fn [] (swap! events conj [:start :b]) 2)
       :post-start #(swap! events conj [:post-start :b %])
       :stop #(swap! events conj [:stop :b %])}
   :c {:deps [:a :b]
       :start (fn [deps] (swap! events conj [:start :c deps]) :c-value)
       :stop #(swap! events conj [:stop :c %])}
   :d {:deps [:c]
       :start (fn [{:keys [c]}] [:d c])}})


(deftest start-order-follows-dependencies
  (is (= [:a :b :c :d] (system/start-order (recording (atom [])))))
  (is (= [:z :y :x] (system/start-order {:x {:deps [:y] :const 1}
                                         :y {:deps [:z] :const 2}
                                         :z {:const 3}}))))


(deftest start-and-stop-run-components-in-order
  (let [events (atom [])
        sys (system/start! (recording events))]
    (is (= {:a 1, :b 2, :c :c-value, :d [:d :c-value]} sys))
    (is (= [[:start :b]
            [:post-start :b 2]
            [:start :c {:a 1, :b 2}]]
           @events)
        "start gets only the declared deps, post-start gets the value")
    (reset! events [])
    (is (nil? (system/stop! sys)))
    (is (= [[:stop :c :c-value] [:stop :b 2]] @events)
        "stopped in reverse order; components without :stop are skipped")))


(deftest constant-components-may-be-nil
  (let [sys (system/start! {:x {:const nil}
                            :y {:deps [:x] :start identity}})]
    (is (= {:x nil, :y {:x nil}} sys))))


(deftest failed-start-stops-started-components
  (let [events (atom [])
        boom (ex-info "boom" {})
        e (try
            (system/start! (assoc (recording events)
                                  :e {:deps [:c]
                                      :start (fn [_] (throw boom))}))
            nil
            (catch Exception e e))]
    (is (identical? boom e) "the component's own exception is rethrown")
    (is (= [[:stop :c :c-value] [:stop :b 2]] (take-last 2 @events)))))


(deftest stop-continues-past-failures
  (let [events (atom [])
        sys (system/start! {:a {:const 1 :stop #(swap! events conj [:stop :a %])}
                            :b {:deps [:a]
                                :start :a
                                :stop (fn [_] (throw (ex-info "bad stop" {})))}})
        e (try (system/stop! sys) nil (catch Exception e e))]
    (is (= [[:stop :a 1]] @events))
    (is (= :b (:component (ex-data e))))
    (is (= "bad stop" (ex-message (ex-cause e))))))


(deftest invalid-definitions-are-rejected
  (testing "missing dependency"
    (is (thrown-with-msg? Exception #"unknown components \[:nope\]"
          (system/start! {:a {:deps [:nope] :start identity}}))))
  (testing "cycle"
    (is (thrown-with-msg? Exception #"cycle"
          (system/start! {:a {:deps [:b] :start identity}
                          :b {:deps [:a] :start identity}}))))
  (testing "neither or both of :start and :const"
    (is (thrown-with-msg? Exception #"exactly one"
          (system/start! {:a {}})))
    (is (thrown-with-msg? Exception #"exactly one"
          (system/start! {:a {:const 1 :start (constantly 2)}}))))
  (testing "constant with deps"
    (is (thrown-with-msg? Exception #"cannot have :deps"
          (system/start! {:a {:const 1}
                          :b {:const 2 :deps [:a]}})))))
