(ns chequer.server.metrics-test
  (:require
    [chequer.auth.sessions :as sessions]
    [chequer.server.live :as live]
    [chequer.server.metrics :as metrics]
    [chequer.test-helpers :as helpers]
    [clojure.string :as str]
    [clojure.test :refer [deftest is]]))


(defn- scrape-lines
  "The set of lines in a scrape of the metrics state m over the database d."
  [m d]
  (let [l (live/live)]
    (try
      (set (str/split-lines (metrics/scrape m {:db d :live l})))
      (finally (live/stop! l)))))


(deftest formats-families
  (is (= (str "# HELP a_total Some a.\n# TYPE a_total counter\na_total 3\n"
              "# HELP b Some b.\n# TYPE b gauge\nb{x=\"1\",y=\"q\\\"\\\\\\n\"} 0.5\n")
         (metrics/format-metrics
           [["a_total" :counter "Some a." [[[] 3]]]
            ["b" :gauge "Some b." [[[[:x 1] [:y "q\"\\\n"]] 0.5]]]
            ["c" :gauge "Without a value." [[[] nil]]]]))))


(deftest request-durations-are-a-cumulative-histogram
  (helpers/with-test-db
    (fn [d]
      (let [m (metrics/metrics)
            series #(str "chequer_http_request_duration_seconds" %1 "{method=\"get\",route=\"/x\"" %2 "} " %3)]
        (doseq [seconds [0.001 0.03125 4.0]]
          (metrics/record-request! m {:method :get :route "/x" :status 200 :seconds seconds}))
        (let [lines (scrape-lines m d)]
          (is (contains? lines "chequer_http_requests_total{method=\"get\",route=\"/x\",status=\"200\"} 3"))
          (is (contains? lines (series "_bucket" ",le=\"0.001\"" 1)) "bounds are inclusive")
          (is (contains? lines (series "_bucket" ",le=\"0.025\"" 1)))
          (is (contains? lines (series "_bucket" ",le=\"0.05\"" 2)))
          (is (contains? lines (series "_bucket" ",le=\"2.5\"" 2)))
          (is (contains? lines (series "_bucket" ",le=\"+Inf\"" 3)))
          (is (contains? lines (series "_sum" "" 4.03225)))
          (is (contains? lines (series "_count" "" 3))))))))


(deftest middleware-records-failures-and-unknown-methods
  (helpers/with-test-db
    (fn [d]
      (let [m (metrics/metrics)
            route-name (constantly "/x")
            failing (metrics/wrap-metrics (fn [_] (throw (ex-info "boom" {}))) m route-name)
            working (metrics/wrap-metrics (constantly {:status 405}) m route-name)]
        (is (= "boom" (try (failing {:request-method :post :uri "/x"})
                           (catch Exception e (ex-message e))))
            "the exception is rethrown")
        (is (= {:status 405} (working {:request-method :brew :uri "/x"})))
        (let [lines (scrape-lines m d)]
          (is (contains? lines "chequer_http_requests_total{method=\"post\",route=\"/x\",status=\"500\"} 1"))
          (is (contains? lines "chequer_http_requests_total{method=\"other\",route=\"/x\",status=\"405\"} 1")))))))


(deftest reads-cpu-time-from-proc-stat
  (is (= 1.5 (#'metrics/proc-stat-cpu-seconds
              "42 (a (b) c) S 1 42 42 0 -1 4194304 57582 0 0 0 120 30 7 8 20 0 2 0 456 789"))))


(deftest scrape-counts-the-data
  (helpers/with-test-db
    (fn [d]
      (let [user (helpers/create-user! d "alice")
            user-id (or (:user/id user) (:id user))]
        (sessions/create-session! d user-id 60000)
        (sessions/create-session! d user-id -1)
        (let [lines (scrape-lines (metrics/metrics) d)]
          (is (contains? lines "chequer_info{version=\"dev\"} 1"))
          (is (contains? lines "chequer_users 1"))
          (is (contains? lines "chequer_sessions 1") "expired sessions don't count")
          (is (contains? lines "chequer_plans 0"))
          (is (contains? lines "chequer_lists{state=\"archived\"} 0"))
          (is (contains? lines "chequer_list_tasks{state=\"pending\"} 0"))
          (is (some #(re-matches #"chequer_database_size_bytes [1-9]\d+" %) lines)))))))
