(ns chequer.server.metrics
  "Metrics in the Prometheus text exposition format, and the health check.

  Requests are counted as they are served. Everything else is read when the metrics are
  scraped: the HTTP server's own counters, the live-update state, the runtime, and row
  counts from the database."
  (:require
    [chequer.common.crypto :as crypto]
    [chequer.common.db :as db]
    [chequer.common.time :as time]
    [chequer.common.version :as version]
    [chequer.server.live :as live]
    [clojure.string :as str]
    [jolt.fs :as fs]
    [jolt.host :as host]))


;; ## Text Format

(def content-type
  "The Content-Type of the text exposition format."
  "text/plain; version=0.0.4; charset=utf-8")


(defn- escape-label
  "Escape a label value."
  [s]
  (-> (str s)
      (str/replace "\\" "\\\\")
      (str/replace "\"" "\\\"")
      (str/replace "\n" "\\n")))


(defn- format-sample
  "Format one sample line. Labels are [name value] pairs."
  [metric-name labels value]
  (str metric-name
       (when (seq labels)
         (str "{"
              (str/join "," (map (fn [[k v]] (str (name k) "=\"" (escape-label v) "\"")) labels))
              "}"))
       " " value "\n"))


(defn format-metrics
  "Format metric families as text. Each family is [name type help samples], where samples
  are [labels value] or, for the series of a histogram, [labels value suffix]. A sample
  with a nil value is left out, as is a family with no samples."
  [families]
  (str/join
    (for [[metric-name metric-type help samples] families
          :let [samples (filter (comp some? second) samples)]
          :when (seq samples)]
      (str "# HELP " metric-name " " help "\n"
           "# TYPE " metric-name " " (name metric-type) "\n"
           (str/join (map (fn [[labels value suffix]]
                            (format-sample (str metric-name suffix) labels value))
                          samples))))))


;; ## Request Metrics

(def ^:private duration-buckets
  "Upper bounds of the request duration histogram's buckets, in seconds."
  [0.001 0.0025 0.005 0.01 0.025 0.05 0.1 0.25 0.5 1.0 2.5])


(def ^:private known-methods
  "Request methods reported by name. Clients can send any other, so those are lumped
  together to bound the number of series."
  #{:get :head :post :put :patch :delete :options})


(defn metrics
  "A new metrics state, with no requests recorded."
  []
  {:started-ms (time/now-ms)
   :requests (atom {:counts {}, :durations {}})})


(defn- bucket-index
  "The index of the first bucket which holds a duration of seconds, or the number of
  buckets if it is longer than them all."
  [seconds]
  (count (take-while #(< % seconds) duration-buckets)))


(defn record-request!
  "Record a request served in the given number of seconds. The route must come from a
  bounded set, so never the raw uri."
  [m {:keys [method route status seconds]}]
  (let [method (if (known-methods method) (name method) "other")
        bucket (bucket-index seconds)]
    (swap! (:requests m)
           (fn record
             [requests]
             (-> requests
                 (update-in [:counts [method route status]] (fnil inc 0))
                 (update-in [:durations [method route]]
                            (fn observe
                              [histogram]
                              (-> (or histogram {:buckets {}, :sum 0.0})
                                  (update-in [:buckets bucket] (fnil inc 0))
                                  (update :sum + seconds)))))))
    nil))


(defn wrap-metrics
  "Middleware recording each request in m. The function route-name gives the route label for
  a method and uri. The duration of a live-update stream only covers opening it. A handler
  that throws is recorded as the 500 the server answers with."
  [handler m route-name]
  (fn [{:keys [request-method uri] :as req}]
    (let [start (System/nanoTime)
          record! (fn [status]
                    (record-request! m {:method request-method
                                        :route (route-name request-method uri)
                                        :status status
                                        :seconds (/ (- (System/nanoTime) start) 1e9)}))]
      (try
        (let [resp (handler req)]
          (record! (:status resp 500))
          resp)
        (catch Throwable t
          (record! 500)
          (throw t))))))


(defn- histogram-samples
  "The cumulative bucket, sum and count samples of a histogram."
  [labels {:keys [buckets sum]}]
  (let [totals (reductions + (map #(get buckets % 0) (range (inc (count duration-buckets)))))]
    (concat
      (map (fn [bound total] [(conj labels [:le bound]) total "_bucket"])
           (conj duration-buckets "+Inf")
           totals)
      [[labels sum "_sum"]
       [labels (last totals) "_count"]])))


(defn- request-families
  "Metrics of the requests recorded in m."
  [m]
  (let [{:keys [counts durations]} @(:requests m)]
    [["chequer_http_requests_total" :counter "HTTP requests served."
      (for [[[method route status] n] (sort counts)]
        [[[:method method] [:route route] [:status status]] n])]
     ["chequer_http_request_duration_seconds" :histogram
      "Time to handle HTTP requests, not counting the time to send the response."
      (mapcat (fn [[[method route] histogram]]
                (histogram-samples [[:method method] [:route route]] histogram))
              (sort-by key durations))]]))


;; ## Collected Metrics

(defn- version-families
  "Metrics of the running version of Chequer."
  []
  (let [{:keys [version commit date]} (version/info)]
    [["chequer_info" :gauge "Version of Chequer."
      [[(cond-> [[:version version]]
          commit (conj [:commit commit])
          date (conj [:build_date date]))
        1]]]]))


(defn- server-families
  "Metrics of the HTTP server, from its stats, which are nil until it has started."
  [{:keys [connections active faults]}]
  [["chequer_http_connections" :gauge "Open HTTP connections."
    [[[] connections]]]
   ["chequer_http_requests_active" :gauge "HTTP requests in flight, including open live-update streams."
    [[[] active]]]
   ["chequer_http_server_faults_total" :counter "Internal faults the HTTP server recovered from."
    [[[] faults]]]])


(defn- live-families
  "Metrics of the live-update state l."
  [l]
  (let [{:keys [streams cache]} (live/stats l)]
    [["chequer_live_streams" :gauge "Open live-update streams."
      [[[] streams]]]
     ["chequer_render_cache_lookups_total" :counter "Render cache lookups by result."
      [[[[:result "hit"]] (:hits cache)]
       [[[:result "miss"]] (:misses cache)]
       [[[:result "stale"]] (:stale cache)]]]
     ["chequer_render_cache_admitted_total" :counter "Entries stored in the render cache."
      [[[] (:admitted cache)]]]
     ["chequer_render_cache_entries" :gauge "Entries held in the render cache."
      [[[] (:entries cache)]]]]))


(defn- proc-status-bytes
  "The field of /proc/self/status text with the given name, in bytes, or nil."
  [status field]
  (when-let [[_ kb] (re-find (re-pattern (str field ":\\s+(\\d+) kB")) status)]
    (* 1024 (parse-long kb))))


(def ^:private ticks-per-second
  "The unit of the CPU times in /proc, which Linux fixes at 100 on all common platforms."
  100)


(defn- proc-stat-cpu-seconds
  "The user and system CPU time in /proc/self/stat text, in seconds. The jolt.host/cpu-nanos
  clock only covers the calling thread. Fields are counted from after the command name,
  which is in parentheses and may itself hold spaces."
  [stat]
  (let [fields (str/split (subs stat (+ 2 (str/last-index-of stat ")"))) #" ")
        utime (parse-long (nth fields 11))
        stime (parse-long (nth fields 12))]
    (/ (double (+ utime stime)) ticks-per-second)))


(defmacro ^:private build-jolt-version
  "The version of Jolt compiling this code. A macro since a built binary reports dev."
  []
  (host/jolt-version))


(defn- process-families
  "Metrics of the process and the Jolt runtime. Those read from /proc are only there on Linux."
  [m]
  (let [linux? (fs/exists? "/proc/self/status")
        status (if linux? (slurp "/proc/self/status") "")]
    [["process_start_time_seconds" :gauge "Start time of the server since the unix epoch in seconds."
      [[[] (quot (:started-ms m) 1000)]]]
     ["process_cpu_seconds_total" :counter "Total user and system CPU time spent in seconds."
      [[[] (when linux? (proc-stat-cpu-seconds (slurp "/proc/self/stat")))]]]
     ["process_resident_memory_bytes" :gauge "Resident memory size in bytes."
      [[[] (proc-status-bytes status "VmRSS")]]]
     ["process_virtual_memory_bytes" :gauge "Virtual memory size in bytes."
      [[[] (proc-status-bytes status "VmSize")]]]
     ["process_open_fds" :gauge "Number of open file descriptors."
      [[[] (when linux? (count (fs/list-dir "/proc/self/fd")))]]]
     ["jolt_info" :gauge "Version of the Jolt runtime."
      [[[[:version (build-jolt-version)]] 1]]]
     ["jolt_heap_size_bytes" :gauge "Memory the heap holds from the operating system."
      [[[] (host/current-memory-bytes)]]]
     ["jolt_heap_allocated_bytes" :gauge "Memory allocated to objects in the heap, including garbage."
      [[[] (host/bytes-allocated)]]]
     ["jolt_gc_collections_total" :counter "Garbage collections run."
      [[[] (host/gc-count)]]]
     ["jolt_gc_seconds_total" :counter "Time spent in garbage collection in seconds."
      [[[] (/ (host/gc-real-nanos) 1e9)]]]]))


(defn- data-families
  "Metrics of what the database db holds."
  [db]
  (let [totals (db/q1 db [(str "SELECT (SELECT count(*) FROM user) AS users,"
                               " (SELECT count(*) FROM plan) AS plans,"
                               " (SELECT count(*) FROM plan_task) AS plan_tasks,"
                               " (SELECT count(*) FROM list WHERE archived_at IS NULL) AS active_lists,"
                               " (SELECT count(*) FROM list WHERE archived_at IS NOT NULL) AS archived_lists,"
                               " (SELECT count(*) FROM session WHERE expires_at > ?) AS sessions")
                          (time/now-ms)])
        tasks (into {} (map (juxt :state :n)) (db/q db ["SELECT state, count(*) AS n FROM task GROUP BY state"]))
        pages (:page_count (db/q1 db ["PRAGMA page_count"]))
        page-size (:page_size (db/q1 db ["PRAGMA page_size"]))]
    [["chequer_users" :gauge "Users."
      [[[] (:users totals)]]]
     ["chequer_sessions" :gauge "Unexpired login sessions."
      [[[] (:sessions totals)]]]
     ["chequer_plans" :gauge "Plans."
      [[[] (:plans totals)]]]
     ["chequer_plan_tasks" :gauge "Tasks in plans."
      [[[] (:plan_tasks totals)]]]
     ["chequer_lists" :gauge "Lists by state."
      [[[[:state "active"]] (:active_lists totals)]
       [[[:state "archived"]] (:archived_lists totals)]]]
     ["chequer_list_tasks" :gauge "Tasks in lists by state."
      (for [state ["pending" "completed" "skipped"]]
        [[[:state state]] (get tasks state 0)])]
     ["chequer_database_size_bytes" :gauge "Size of the database, not counting its write-ahead log."
      [[[] (* pages page-size)]]]]))


(defn scrape
  "The current metrics as text, for the metrics state m, database db, live state l and HTTP
  server stats."
  [m {:keys [db live server-stats]}]
  (format-metrics
    (concat (version-families)
            (request-families m)
            (server-families server-stats)
            (live-families live)
            (process-families m)
            (data-families db))))


;; ## Handlers

(defn- healthz
  "GET /healthz handler: 200 ok once the database answers SELECT 1."
  [{:chequer/keys [db]}]
  (db/q1 db ["SELECT 1"])
  {:status 200
   :headers {"Content-Type" "text/plain; charset=utf-8"}
   :body "ok\n"})


(defn- bearer-token
  "The bearer token in the request's Authorization header, or nil."
  [req]
  (some->> (get-in req [:headers "authorization"])
           (re-matches #"(?i:bearer) +(\S+) *")
           (second)))


(defn- metrics-page
  "GET /metrics handler: the server's metrics in the Prometheus text format. If a metrics
  token is configured, the request must carry it as a bearer token."
  [{:chequer/keys [cfg db live server-stats] m :chequer/metrics :as req}]
  (let [token (get-in cfg [:metrics :token])]
    (if (or (nil? token) (crypto/constant-time= token (bearer-token req)))
      {:status 200
       :headers {"Content-Type" content-type}
       :body (scrape m {:db db
                        :live live
                        :server-stats (when server-stats (server-stats))})}
      {:status 401
       :headers {"Content-Type" "text/plain; charset=utf-8"
                 "WWW-Authenticate" "Bearer"}
       :body "Unauthorized"})))


(def routes
  "Health check and metrics routes as [method pattern handler]."
  [[:get ["healthz"] healthz]
   [:get ["metrics"] metrics-page]])
