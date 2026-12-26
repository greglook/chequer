(ns chequer.server.router
  "A small router matching request method and path segments."
  (:require
    [clojure.string :as str]))


(defn- split-path
  "Split path into its non-blank segments."
  [path]
  (into [] (remove str/blank?) (str/split path #"/")))


(defn- parse-id
  "Parse s as a non-negative integer id, or nil if it is not one or does not fit."
  [s]
  (when (re-matches #"\d+" s)
    (try (parse-long s) (catch Exception _ nil))))


(defn- match-segments
  "Match pattern segments against path segments. Keyword segments capture numeric ids, and
  [id-key slug-key] segments capture an id with an optional -slug after it, e.g. 5-foo-bar."
  [pattern segments]
  (when (= (count pattern) (count segments))
    (reduce (fn [params [p s]]
              (cond
                (keyword? p) (if-let [id (parse-id s)]
                               (assoc params p id)
                               (reduced nil))
                (vector? p) (let [[_ id-s slug] (re-matches #"(\d+)(?:-(.*))?" s)]
                              (if-let [id (some-> id-s parse-id)]
                                (assoc params (first p) id (second p) slug)
                                (reduced nil)))
                (= p s) params
                :else (reduced nil)))
            {}
            (map vector pattern segments))))


(defn match
  "Find the route for method and path. Routes are [method pattern handler] vectors, e.g.
  [:get [\"plans\" :id] f], or [:get [\"plans\" [:id :slug]] f] to also take a slug. Returns
  {:handler f :params {:id 7}} (with :slug \"foo\" for /plans/7-foo) or nil."
  [routes method path]
  (let [segments (split-path path)]
    (some (fn [[m pattern handler]]
            (when (= m method)
              (when-let [params (match-segments pattern segments)]
                {:handler handler :params params})))
          routes)))


(defn allowed-methods
  "The set of methods that have a route matching path."
  [routes path]
  (let [segments (split-path path)]
    (into #{}
          (keep (fn [[m pattern _]] (when (match-segments pattern segments) m)))
          routes)))


(defn- pattern-path
  "Format a route pattern as a path, e.g. /plans/:id/tasks. An optional slug is left out."
  [pattern]
  (str "/" (str/join "/" (map #(if (vector? %) (first %) %) pattern))))


(defn route-path
  "The pattern of the route for method and path, as a path such as /plans/:id, or nil if
  there is none. A path which only has routes for other methods gives one of those."
  [routes method path]
  (let [segments (split-path path)
        matching (filter (fn [[_ pattern _]] (match-segments pattern segments)) routes)
        [_ pattern] (or (some (fn [[m :as route]] (when (= m method) route)) matching)
                        (first matching))]
    (when pattern
      (pattern-path pattern))))


(defn handler
  "Ring handler dispatching on request method and uri. Matched params are merged
  into the request as :params."
  [routes]
  (fn [{:keys [request-method uri] :as req}]
    (if-let [{route-handler :handler :keys [params]} (match routes request-method uri)]
      (route-handler (assoc req :params params))
      (let [allowed (allowed-methods routes uri)]
        (if (seq allowed)
          {:status 405
           :headers {"Content-Type" "text/plain; charset=utf-8"
                     "Allow" (str/join ", " (map (comp str/upper-case name) (sort allowed)))}
           :body "Method not allowed"}
          {:status 404
           :headers {"Content-Type" "text/plain; charset=utf-8"}
           :body "Not found"})))))
