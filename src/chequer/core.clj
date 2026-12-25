(ns chequer.core
  "System wiring: the ring handler, middleware, and the system of components which\n  hold the application's state, from the database to the HTTP server."
  (:require
    [chequer.auth :as auth]
    [chequer.crypto :as crypto]
    [chequer.db :as db]
    [chequer.live :as live]
    [chequer.metrics :as metrics]
    [chequer.oidc :as oidc]
    [chequer.router :as router]
    [chequer.sessions :as sessions]
    [chequer.system :as system]
    [chequer.web.emoji :as emoji]
    [chequer.web.history :as history]
    [chequer.web.lists :as lists]
    [chequer.web.plans :as plans]
    [chequer.web.search :as search]
    [clojure.java.io :as io]
    [clojure.string :as str]
    [clojure.tools.logging :as log]
    [ring-chez.adapter :as adapter]
    [ring.middleware.cookies :refer [wrap-cookies]]
    [ring.middleware.not-modified :refer [wrap-not-modified]]
    [ring.middleware.params :refer [wrap-params]]))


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
  [{:chequer/keys [cfg db live metrics server-stats] :as req}]
  (let [token (get-in cfg [:metrics :token])]
    (if (or (nil? token) (crypto/constant-time= token (bearer-token req)))
      {:status 200
       :headers {"Content-Type" metrics/content-type}
       :body (metrics/scrape metrics {:db db
                                      :live live
                                      :server-stats (when server-stats (server-stats))})}
      {:status 401
       :headers {"Content-Type" "text/plain; charset=utf-8"
                 "WWW-Authenticate" "Bearer"}
       :body "Unauthorized"})))


(def ^:private routes
  "Application routes as [method path-pattern handler]."
  (vec (concat [[:get ["healthz"] healthz]
                [:get ["metrics"] metrics-page]]
               emoji/routes
               history/routes
               lists/routes
               oidc/routes
               plans/routes
               search/routes)))


(def ^:private static-dirs
  "Allow-list of static directories, each with the one file extension it serves and that
  extension's Content-Type."
  {"js" ["js" "text/javascript; charset=utf-8"]
   "css" ["css" "text/css; charset=utf-8"]
   "img" ["svg" "image/svg+xml; charset=utf-8"]})


(defn- route-name
  "The name metrics use for the route of a request: its pattern, static for any path under
  the static directories, or unmatched."
  [method uri]
  (or (router/route-path routes method uri)
      (when-let [[_ dir] (re-find #"^/([a-z]+)/" uri)]
        (when (static-dirs dir) "static"))
      "unmatched"))


(defn wrap-static
  "Serve files under /js/, /css/ and /img/ from resources/public with a content-hash ETag,
  for wrap-not-modified to revalidate. Only a flat file name with the directory's
  allow-listed extension is served; anything else falls through to handler. Unlike
  ring.middleware.resource, this works for resources embedded in a built binary, which
  can't be opened as a URL connection."
  [handler]
  (fn [{:keys [request-method uri] :as req}]
    (let [[_ dir file ext] (re-matches #"/(js|css|img)/([A-Za-z0-9_-][A-Za-z0-9._-]*\.(js|css|svg))" uri)
          [dir-ext content-type] (static-dirs dir)
          resource (when (and (= :get request-method) file)
                     (io/resource (str "public/" dir "/" file)))]
      (if (and resource (= dir-ext ext))
        (let [body (slurp resource)]
          {:status 200
           :headers {"Content-Type" content-type
                     "Cache-Control" "public, no-cache"
                     "ETag" (str "\"" (Integer/toHexString (hash body)) "\"")}
           :body body})
        (handler req)))))


(defn wrap-header-vectors
  "Turn sequential response header values, such as the Set-Cookie list wrap-cookies makes,
  into vectors: the adapter writes one header line per element only for a vector."
  [handler]
  (fn [req]
    (let [resp (handler req)]
      (cond-> resp
        (some (comp seq? val) (:headers resp))
        (update :headers update-vals #(if (seq? %) (vec %) %))))))


(defn wrap-system
  "Put the database, config, live state, metrics, OIDC provider (in OIDC mode) and function
  returning the HTTP server's stats on each request as :chequer/db, :chequer/cfg,
  :chequer/live, :chequer/metrics, :chequer/oidc and :chequer/server-stats."
  [handler {:keys [db cfg live metrics oidc server-stats]}]
  (fn [req]
    (handler (assoc req
                    :chequer/db db
                    :chequer/cfg cfg
                    :chequer/live live
                    :chequer/metrics metrics
                    :chequer/oidc oidc
                    :chequer/server-stats server-stats))))


(defn handler
  "The application's ring handler for the running system sys ({:db .. :cfg .. :live ..
  :metrics ..}, plus :oidc in OIDC mode)."
  [{:keys [cfg live] :as sys}]
  (-> (router/handler routes)
      (live/wrap-touch live)
      (auth/wrap-auth (:auth cfg))
      (auth/wrap-origin-check)
      (wrap-cookies)
      (wrap-header-vectors)
      (wrap-params)
      (wrap-static)
      (wrap-not-modified)
      (wrap-system sys)
      (live/wrap-live live)))


(defn wrap-request-log
  "Middleware logging method, uri, status and elapsed time of each request."
  [next-handler]
  (fn [{:keys [request-method uri query-string] :as req}]
    (let [start (System/nanoTime)
          describe (fn [outcome]
                     (str (str/upper-case (name request-method)) " "
                          (cond-> uri query-string (str "?" query-string)) " "
                          outcome))
          elapsed #(format "%.1f ms" (/ (- (System/nanoTime) start) 1e6))]
      (try
        (let [resp (next-handler req)]
          (log/info (describe (str (:status resp) " " (elapsed))))
          resp)
        (catch Exception e
          (log/error (describe (str "ERROR " (elapsed) " " (ex-message e))))
          (throw e))))))


(defn- start-server
  "Start the HTTP server for the components of sys on the configured listen address."
  [{:keys [cfg metrics] :as sys}]
  (let [{:keys [host port]} (get-in cfg [:server :listen])
        ;; The handler reports on the server that runs it, which doesn't exist yet.
        server (atom nil)
        sys (assoc sys :server-stats #(some-> @server adapter/server-stats))]
    (reset! server (adapter/run-server (-> (handler sys)
                                           (metrics/wrap-metrics metrics route-name)
                                           (wrap-request-log))
                                       {:host host :port port :strategy :fibers}))))


(defn- stop-sweeper!
  "Stop the expired-session sweeper, if one was started."
  [sweeper]
  (when sweeper
    (sessions/stop-sweeper! sweeper)))


(defn system-config
  "Construct the component system definition for the config."
  [cfg]
  (cond->
    {:cfg {:const cfg}
     :db {:start #(db/open (get-in cfg [:database :path]))
          :post-start db/migrate!
          :stop db/close!}
     :live {:start live/live
            :stop live/stop!}
     :metrics {:start metrics/metrics}
     ;; TODO: rename this to a more general :auth component?
     :oidc {:const nil}
     :server {:deps [:cfg :db :live :metrics :oidc]
              :start start-server
              :stop adapter/stop-server}}

    (= :oidc (get-in cfg [:auth :mode]))
    (assoc :oidc {:start #(oidc/provider cfg)}
           :sweeper {:deps [:db]
                     :start #(sessions/start-sweeper! (:db %))
                     :stop stop-sweeper!})))


(defn start!
  "Start the system for the config cfg: open and migrate the database, then start the HTTP
  server. Returns the running system {:cfg .. :db .. :live .. :metrics .. :oidc .. :server .. :sweeper ..}.
  If a component fails to start, the ones already started are stopped and the failure is
  rethrown."
  [cfg]
  (system/start! (system-config cfg)))


(defn stop!
  "Stop the components of a system returned by start!, in reverse dependency order."
  [sys]
  (system/stop! sys))
