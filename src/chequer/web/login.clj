(ns chequer.web.login
  "The OpenID Connect login, callback, logout and signed-out pages.

  The state, nonce, PKCE verifier and return path of a login in progress travel in a
  short-lived cookie signed with the configured session-key. chequer.auth.oidc talks to
  the provider."
  (:require
    [chequer.auth.oidc :as oidc]
    [chequer.auth.sessions :as sessions]
    [chequer.auth.users :as users]
    [chequer.common.crypto :as crypto]
    [chequer.common.time :as time]
    [chequer.web.common :as web]
    [chequer.web.layout :as layout]
    [clojure.edn :as edn]
    [clojure.string :as str]
    [clojure.tools.logging :as log]))


;; ## Login Cookie

(def ^:private login-cookie
  "The name of the cookie holding a login in progress."
  "chequer-login")


(def ^:private login-ttl-ms
  "How long a login may take, from leaving for the provider to coming back."
  (* 10 60 1000))


(defn sign
  "Encode the map m as a cookie value signed with the key k."
  [k m]
  (let [payload (crypto/base64url (pr-str m))]
    (str payload "." (crypto/base64url (crypto/hmac-sha256 k payload)))))


(defn unsign
  "The map signed into the cookie value s with the key k, or nil if s isn't one, its
  signature doesn't match, or its :expires-at is past at now."
  [k s now]
  (when-let [[_ payload sig] (and (string? s) (re-matches #"([A-Za-z0-9_-]+)\.([A-Za-z0-9_-]+)" s))]
    (when (crypto/constant-time= sig (crypto/base64url (crypto/hmac-sha256 k payload)))
      (let [m (try (edn/read-string (String. (crypto/unbase64url payload) "UTF-8"))
                   (catch Exception _ nil))]
        (when (and (map? m) (int? (:expires-at m)) (< now (:expires-at m)))
          m)))))


(defn- cookie
  "A cookie readable only over HTTPS by the server, sent on top-level navigations from
  other sites, as a return from the provider is."
  [value path max-age]
  {:value value
   :path path
   :max-age max-age
   :http-only true
   :secure true
   :same-site :lax})


;; ## Helpers

(defn safe-path
  "path if it is a path on this site, else \"/\". A redirect to anything else, such as
  //evil.example, would be an open redirect."
  [path]
  (if (and (string? path)
           (re-matches #"/[^/\\][^\\\s]*|/" path))
    path
    "/"))


(defn- page-response
  "A plain page, for a login that can't go on, with a link to try again."
  [req status title message]
  (web/html-response status
                     (layout/page req title
                                  [:h1 title]
                                  [:p message]
                                  [:p [:a {:href "/auth/login"} "Sign in"]])))


;; ## Login

(defn login
  "GET /auth/login?next=/path: send the browser to the provider to sign in, remembering the
  state, nonce, PKCE verifier and where to return in a signed cookie."
  [{:chequer/keys [oidc] :as req}]
  (let [doc (try
              (oidc/discover oidc)
              (catch Exception e
                (log/error (ex-message e))
                nil))]
    (if-not doc
      (page-response req 502 "Sign-in unavailable" "The sign-in provider can't be reached right now.")
      (let [state (crypto/random-token)
            nonce (crypto/random-token)
            verifier (crypto/random-token)
            pending {:state state
                     :nonce nonce
                     :verifier verifier
                     :next (safe-path (web/query-param req "next"))
                     :expires-at (+ (time/now-ms) login-ttl-ms)}]
        {:status 302
         :headers {"Location" (oidc/authorization-url oidc doc pending)
                   "Cache-Control" "no-store"}
         :cookies {login-cookie (cookie (sign (:key oidc) pending) "/auth" (quot login-ttl-ms 1000))}}))))


;; ## Callback

(defn callback
  "GET /auth/callback: finish a login. Check the state against the login cookie, exchange
  the code, check the ID token's claims, fetch the userinfo, provision the user, start a
  session and return to where the login began."
  [{:chequer/keys [db oidc] :as req}]
  (let [now (time/now-ms)
        pending (unsign (:key oidc) (get-in req [:cookies login-cookie :value]) now)
        error (web/query-param req "error")
        code (web/query-param req "code")
        failed (fn [status message]
                 (assoc (page-response req status "Sign-in failed" message)
                        :cookies {login-cookie (cookie "" "/auth" 0)}))]
    (cond
      (nil? pending)
      (failed 400 "This sign-in expired or was started in another browser. Please try again.")

      (not (crypto/constant-time= (:state pending) (web/query-param req "state")))
      (failed 400 "This sign-in doesn't match the one this browser started. Please try again.")

      error
      (failed 403 (str "The sign-in provider refused: " error))

      (str/blank? code)
      (failed 400 "The sign-in provider didn't return a code.")

      :else
      (let [result (try
                     {:claims (oidc/sign-in-claims oidc pending code now)}
                     (catch Exception e
                       (if-let [problem (::oidc/rejected (ex-data e))]
                         (do (log/warn (str "Rejected OIDC sign-in: " problem))
                             {:error (failed 403 "The sign-in couldn't be verified.")})
                         (do (log/error (str "OIDC sign-in failed: " (ex-message e)))
                             {:error (failed 502 "The sign-in provider couldn't complete the sign-in.")}))))]
        (or (:error result)
            (let [user (users/ensure-user! db (oidc/claims->user (:claims result)))
                  session (sessions/create-session! db (:id user) (:session-ttl-ms oidc))]
              {:status 303
               :headers {"Location" (safe-path (:next pending))
                         "Cache-Control" "no-store"}
               :cookies {login-cookie (cookie "" "/auth" 0)
                         sessions/cookie-name (cookie (:session/id session) "/" (quot (:session-ttl-ms oidc) 1000))}}))))))


;; ## Logout

(defn logout
  "POST /auth/logout: end the session and clear its cookie. Touching the session's topic
  re-renders its open streams, which then fail auth and end."
  [{:chequer/keys [db] :as req}]
  (let [sid (get-in req [:cookies sessions/cookie-name :value])]
    (when sid
      (sessions/delete! db sid))
    (with-meta {:status 303
                :headers {"Location" "/auth/signed-out"}
                :cookies {sessions/cookie-name (cookie "" "/" 0)}}
      {:topics (when sid #{[:session sid]})})))


(defn signed-out
  "GET /auth/signed-out: the page shown after signing out."
  [req]
  (web/html-response 200
                     (layout/page req "Signed out"
                                  [:h1 "Signed out"]
                                  [:p "You have signed out of Chequer."]
                                  [:p [:a {:href "/auth/login"} "Sign in again"]])))


(defn- when-oidc
  "Wrap handler so it answers only when OIDC is configured, and is a 404 otherwise."
  [handler]
  (fn [req]
    (if (:chequer/oidc req)
      (handler req)
      (web/text-response 404 "Not found"))))


(def routes
  "OIDC routes as [method pattern handler]."
  [[:get ["auth" "login"] (when-oidc login)]
   [:get ["auth" "callback"] (when-oidc callback)]
   [:post ["auth" "logout"] (when-oidc logout)]
   [:get ["auth" "signed-out"] (when-oidc signed-out)]])
