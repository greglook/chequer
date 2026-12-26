(ns chequer.core-test
  (:require
    [chequer.common.db :as db]
    [chequer.config :as config]
    [chequer.core :as core]
    [chequer.server.live :as live]
    [chequer.server.metrics :as metrics]
    [chequer.test-helpers :as helpers]
    [clojure.string :as str]
    [clojure.test :refer [deftest is]]
    [clojure.tools.logging :as log]
    [clojure.tools.logging.impl :as log-impl]
    [jolt.http-client :as http]))


(defn- with-handler
  "Call f with a ring handler over a migrated temp database. The parsed ini data is added
  to the configuration."
  [f & [ini]]
  (let [path (helpers/temp-db-path)
        d (db/open path)
        cfg (config/normalize (assoc ini "database" {"path" path}))
        l (live/live)]
    (try
      (db/migrate! d)
      (f (core/handler {:db d :cfg cfg :live l :metrics (metrics/metrics)}))
      (finally
        (live/stop! l)
        (db/close! d)
        (helpers/delete-db-files path)))))


(defn- get-uri
  [handler uri]
  (handler {:request-method :get :uri uri :headers {}}))


(deftest index-page-loads-datastar-and-css
  (with-handler
    (fn [h]
      (let [r (get-uri h "/")]
        (is (= 200 (:status r)))
        (is (str/starts-with? (get-in r [:headers "Content-Type"]) "text/html"))
        (is (str/includes? (:body r) "/js/datastar.js"))
        (is (str/includes? (:body r) "/css/app.css"))))))


(deftest healthz-reports-ok
  (with-handler
    (fn [h]
      (let [r (get-uri h "/healthz")]
        (is (= 200 (:status r)))
        (is (= "ok\n" (:body r)))))))


(deftest metrics-page-is-prometheus-text
  (with-handler
    (fn [h]
      (let [r (get-uri h "/metrics")]
        (is (= 200 (:status r)))
        (is (= "text/plain; version=0.0.4; charset=utf-8" (get-in r [:headers "Content-Type"])))
        (is (str/includes? (:body r) "\nchequer_live_streams 0\n"))))))


(deftest metrics-page-checks-a-configured-token
  (with-handler
    (fn [h]
      (let [fetch #(h {:request-method :get :uri "/metrics" :headers %})]
        (doseq [headers [{}
                         {"authorization" "Bearer wrong!"}
                         {"authorization" "Bearer "}
                         {"authorization" "s3cret"}
                         {"authorization" "Basic s3cret"}]
                :let [r (fetch headers)]]
          (is (= 401 (:status r)) headers)
          (is (= "Bearer" (get-in r [:headers "WWW-Authenticate"])))
          (is (not (str/includes? (:body r) "chequer_"))))
        (is (= 200 (:status (fetch {"authorization" "Bearer s3cret"}))))
        (is (= 200 (:status (fetch {"authorization" "bearer s3cret"}))) "the scheme ignores case")
        (is (= 200 (:status (h {:request-method :get :uri "/healthz" :headers {}}))))))
    {"metrics" {"token" "s3cret"}}))


(deftest healthz-rejects-other-methods
  (with-handler
    (fn [h]
      (is (= 405 (:status (h {:request-method :post :uri "/healthz"
                              :headers {"origin" "http://127.0.0.1:3000"}})))))))


(deftest serves-datastar-bundle
  (with-handler
    (fn [h]
      (let [r (get-uri h "/js/datastar.js")]
        (is (= 200 (:status r)))
        (is (str/starts-with? (get-in r [:headers "Content-Type"]) "text/javascript"))
        (is (str/starts-with? (:body r) "// Datastar v1.0.4"))))))


(deftest serves-stylesheet
  (with-handler
    (fn [h]
      (let [r (get-uri h "/css/app.css")]
        (is (= 200 (:status r)))
        (is (str/starts-with? (get-in r [:headers "Content-Type"]) "text/css"))))))


(deftest serves-favicon
  (with-handler
    (fn [h]
      (let [r (get-uri h "/img/favicon.svg")]
        (is (= 200 (:status r)))
        (is (str/starts-with? (get-in r [:headers "Content-Type"]) "image/svg+xml"))))))


(deftest static-files-reject-unknown-types-and-traversal
  (with-handler
    (fn [h]
      (is (= 404 (:status (get-uri h "/js/missing.js"))))
      (is (= 404 (:status (get-uri h "/js/../css/app.css"))))
      (is (= 404 (:status (get-uri h "/img/datastar.js"))))
      (is (= 404 (:status (get-uri h "/js/favicon.svg"))))
      (is (= 404 (:status (get-uri h "/css/../../deps.edn"))))
      (is (= 404 (:status (get-uri h "/js/")))))))


(deftest unknown-path-is-404
  (with-handler
    (fn [h]
      (is (= 404 (:status (get-uri h "/nope")))))))


(deftest wrap-system-puts-db-and-cfg-on-the-request
  (let [sys {:db :the-db :cfg :the-cfg}
        seen (atom nil)
        h (core/wrap-system (fn [req] (reset! seen req) {:status 200}) sys)]
    (h {:request-method :get :uri "/"})
    (is (= :the-db (:chequer/db @seen)))
    (is (= :the-cfg (:chequer/cfg @seen)))))


(defn- logged
  "Call handler wrapped in the request log; return [response-or-exception entries] where
  entries is a vector of [level message] captured from clojure.tools.logging."
  [handler req]
  (let [entries (atom [])
        factory (reify log-impl/LoggerFactory
                  (name [_] "test")

                  (get-logger
                    [_ _]
                    (reify log-impl/Logger
                      (enabled? [_ _] true)

                      (write! [_ level _ message] (swap! entries conj [level message])))))
        result (binding [log/*logger-factory* factory]
                 (try ((core/wrap-request-log handler) req)
                      (catch Exception e e)))]
    [result @entries]))


(deftest request-log-records-each-request
  (let [resp {:status 201 :body "ok"}
        [r [[level message] :as entries]]
        (logged (constantly resp)
                {:request-method :post :uri "/lists" :query-string "a=1" :headers {}})]
    (is (= resp r) "response passes through unchanged")
    (is (= 1 (count entries)))
    (is (= :info level))
    (is (re-matches #"POST /lists\?a=1 201 \d+\.\d ms" message))))


(deftest request-log-omits-empty-query
  (let [[_ [[_ message]]] (logged (constantly {:status 200})
                                  {:request-method :get :uri "/" :headers {}})]
    (is (re-matches #"GET / 200 \d+\.\d ms" message))))


(deftest request-log-records-handler-exceptions
  (let [[r [[level message] :as entries]]
        (logged (fn [_] (throw (ex-info "boom" {})))
                {:request-method :get :uri "/x" :headers {}})]
    (is (= "boom" (ex-message r)) "exception is rethrown")
    (is (= 1 (count entries)))
    (is (= :error level))
    (is (re-matches #"GET /x ERROR \d+\.\d ms boom" message))))


(deftest start-and-stop-run-the-system
  (let [path (helpers/temp-db-path)
        cfg (config/normalize {"database" {"path" path}
                               "server" {"listen" "127.0.0.1:0"}})
        sys (core/start! cfg)]
    (try
      (is (= cfg (:cfg sys)))
      (is (= (count db/migration-files) (:user_version (db/q1 (:db sys) ["PRAGMA user_version"])))
          "migrated on start")
      (finally
        (core/stop! sys)
        (helpers/delete-db-files path)))))


(deftest a-running-server-reports-its-requests
  (let [path (helpers/temp-db-path)
        sys (core/start! (config/normalize {"database" {"path" path}
                                            "server" {"listen" "127.0.0.1:0"}}))
        fetch #(http/get (str "http://127.0.0.1:" (:port (:server sys)) %) {:throw-exceptions false})]
    (try
      (run! fetch ["/plans/123" "/plans/456-foo" "/css/app.css" "/css/nope.css" "/wp-login.php"])
      (let [{:keys [status body]} (fetch "/metrics")]
        (is (= 200 status))
        (doseq [line ["chequer_http_requests_total{method=\"get\",route=\"/plans/:id\",status=\"404\"} 2"
                      "chequer_http_requests_total{method=\"get\",route=\"static\",status=\"200\"} 1"
                      "chequer_http_requests_total{method=\"get\",route=\"static\",status=\"404\"} 1"
                      "chequer_http_requests_total{method=\"get\",route=\"unmatched\",status=\"404\"} 1"
                      "chequer_http_request_duration_seconds_count{method=\"get\",route=\"/plans/:id\"} 2"
                      "chequer_http_requests_active 1"
                      "chequer_http_server_faults_total 0"]]
          (is (str/includes? body (str "\n" line "\n")) line)))
      (finally
        (core/stop! sys)
        (helpers/delete-db-files path)))))


(deftest start-stops-started-components-when-one-fails
  (let [path (helpers/temp-db-path)
        other (helpers/temp-db-path)
        sys (core/start! (config/normalize {"database" {"path" path}
                                            "server" {"listen" "127.0.0.1:0"}}))
        port (:port (:server sys))]
    (try
      (let [e (try
                (core/start! (config/normalize {"database" {"path" other}
                                                "server" {"listen" (str "127.0.0.1:" port)}}))
                nil
                (catch Exception e e))]
        (is (some? e) "a taken port fails the start")
        (is (not= "Failure while executing on system" (ex-message e))
            "the component's own failure is rethrown"))
      (finally
        (core/stop! sys)
        (helpers/delete-db-files path)
        (helpers/delete-db-files other)))))


(deftest index-page-shows-the-current-user-and-empty-state
  (with-handler
    (fn [h]
      (let [r (get-uri h "/")]
        (is (str/includes? (:body r) "Owner"))
        (is (str/includes? (:body r) "No lists yet"))))))


(deftest static-files-need-no-user
  (with-handler
    (fn [h]
      (is (= 200 (:status (get-uri h "/css/app.css")))))))


(deftest static-files-are-cacheable-and-revalidated-by-etag
  (with-handler
    (fn [h]
      (let [r (get-uri h "/css/app.css")
            etag (get-in r [:headers "ETag"])]
        (is (re-matches #"\"[0-9a-f]+\"" etag))
        (is (= "public, no-cache" (get-in r [:headers "Cache-Control"])))
        (let [r2 (h {:request-method :get :uri "/css/app.css"
                     :headers {"if-none-match" etag}})]
          (is (= 304 (:status r2)))
          (is (nil? (:body r2)))
          (is (= etag (get-in r2 [:headers "ETag"]))))
        (is (= 200 (:status (h {:request-method :get :uri "/css/app.css"
                                :headers {"if-none-match" "\"stale\""}})))
            "a different etag gets the full file")
        (is (not= etag (get-in (get-uri h "/js/datastar.js") [:headers "ETag"]))
            "etag depends on the content")))))


(deftest mutating-requests-need-a-matching-origin
  (with-handler
    (fn [h]
      (is (= 403 (:status (h {:request-method :post :uri "/x" :headers {}}))))
      (is (= 404 (:status (h {:request-method :post :uri "/x"
                              :headers {"origin" "http://127.0.0.1:3000"}})))
          "a same-origin POST reaches the router"))))
