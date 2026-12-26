(ns chequer.auth.oidc
  "OpenID Connect client: discovery, and the authorization code flow with PKCE. The pages
  that take a browser through a login are in chequer.web.login.

  The ID token comes straight from the token endpoint over TLS, so its claims are checked
  but its signature isn't. Providers such as Authelia keep the ID token minimal and serve
  profile claims from the userinfo endpoint, so those are fetched with the access token
  and merged in."
  (:require
    [chequer.common.crypto :as crypto]
    [clojure.data.json :as json]
    [clojure.string :as str]
    [clojure.tools.logging :as log]
    [jolt.http-client :as http])
  (:import
    (java.net
      URLEncoder)
    (java.util
      Base64)))


;; ## Provider

(def ^:private http-timeout-ms
  "Connect and read timeout for requests to the provider."
  10000)


(defn- http-get
  "GET url from the provider with headers, returning {:status :body}."
  ([url] (http-get url {}))
  ([url {:keys [headers]}]
   (http/get url {:accept :json
                  :headers headers
                  :throw-exceptions false
                  :conn-timeout http-timeout-ms
                  :socket-timeout http-timeout-ms})))


(defn- http-post
  "POST form-params to url at the provider, returning {:status :body}."
  [url {:keys [headers form-params]}]
  (http/post url {:accept :json
                  :headers headers
                  :form-params form-params
                  :throw-exceptions false
                  :conn-timeout http-timeout-ms
                  :socket-timeout http-timeout-ms}))


(def ^:private min-session-key-bytes
  "The shortest session-key accepted: a 256-bit key, as HMAC-SHA256 wants."
  32)


(defn session-key-problem
  "A description of what makes the hex session-key of the OIDC config unusable, or nil if
  it is usable."
  [oidc-cfg]
  (let [hex (some-> (:session-key oidc-cfg) str/trim)
        k (crypto/unhex hex)]
    (cond
      (str/blank? hex)
      "Missing [auth.oidc] session-key"

      (not (and k (<= min-session-key-bytes (count k))))
      (str "Invalid [auth.oidc] session-key: expected at least " min-session-key-bytes
           " bytes as hex"))))


(defn session-key
  "The key that signs login cookies, decoded from the hex session-key of the OIDC config.
  When it is missing or unusable, log how to generate one and throw."
  [oidc-cfg]
  (if-let [problem (session-key-problem oidc-cfg)]
    (do (log/error (str problem ". It signs login cookies and is required in oidc mode."
                        " Generate one with:\n\n    openssl rand -hex 32\n\n"
                        "and add it to the configuration file:\n\n"
                        "    [auth.oidc]\n    session-key = <the output>\n"))
        (throw (ex-info problem {:key :session-key})))
    (crypto/unhex (str/trim (:session-key oidc-cfg)))))


(defn- strip-trailing-slash
  [s]
  (str/replace s #"/+$" ""))


(defn provider
  "The OIDC provider for the config cfg. Throws if the config's session-key is missing or
  unusable. opts may replace :http-get (fn [url] [url {:headers}]) and :http-post
  (fn [url {:headers :form-params}]), which return {:status :body}."
  ([cfg] (provider cfg {}))
  ([cfg opts]
   (let [oidc-cfg (get-in cfg [:auth :oidc])]
     (merge {:issuer (:issuer oidc-cfg)
             :client-id (:client-id oidc-cfg)
             :client-secret (:client-secret oidc-cfg)
             :scopes (:scopes oidc-cfg)
             :session-ttl-ms (:session-ttl-ms oidc-cfg)
             :redirect-uri (str (strip-trailing-slash (get-in cfg [:server :base-url])) "/auth/callback")
             :key (session-key oidc-cfg)
             :http-get http-get
             :http-post http-post
             :discovery (atom nil)}
            (select-keys opts [:http-get :http-post])))))


(defn- read-json
  "Parse a JSON object from s, or nil if it isn't one."
  [s]
  (try
    (let [v (json/read-str s)]
      (when (map? v) v))
    (catch Exception _ nil)))


(defn discover
  "The provider's discovery document, fetched from the issuer's
  /.well-known/openid-configuration on first use and then cached. Throws if it can't be
  fetched or doesn't name the configured issuer."
  [{:keys [issuer discovery] get-fn :http-get}]
  (or @discovery
      (let [url (str (strip-trailing-slash issuer) "/.well-known/openid-configuration")
            {:keys [status body]} (get-fn url)
            doc (when (= 200 status) (read-json body))]
        (when-not (and doc (get doc "authorization_endpoint") (get doc "token_endpoint"))
          (throw (ex-info (str "OIDC discovery failed at " url " (status " status ")") {:url url :status status})))
        (when-not (= (strip-trailing-slash issuer) (some-> (get doc "issuer") strip-trailing-slash))
          (throw (ex-info (str "OIDC discovery at " url " names another issuer: " (get doc "issuer"))
                          {:url url :issuer (get doc "issuer")})))
        (reset! discovery doc))))


(defn discover-issuer
  "Fetch the discovery document of the OIDC issuer URL, without building a provider.
  Throws as discover does."
  [issuer]
  (discover {:issuer issuer :discovery (atom nil) :http-get http-get}))


;; ## Authorization

(defn- form-encode
  [s]
  (URLEncoder/encode (str s) "UTF-8"))


(defn- query-string
  [params]
  (str/join "&" (map (fn [[k v]] (str (form-encode k) "=" (form-encode v))) params)))


(defn- with-query
  "url with params appended to its query."
  [url params]
  (str url (if (str/includes? url "?") "&" "?") (query-string params)))


(defn authorization-url
  "The URL at the provider, with discovery document doc, that a browser visits to sign in.
  The login is identified by its state, nonce and PKCE verifier."
  [oidc doc {:keys [state nonce verifier]}]
  (with-query (get doc "authorization_endpoint")
    [["response_type" "code"]
     ["client_id" (:client-id oidc)]
     ["redirect_uri" (:redirect-uri oidc)]
     ["scope" (:scopes oidc)]
     ["state" state]
     ["nonce" nonce]
     ["code_challenge" (crypto/base64url (crypto/sha256 verifier))]
     ["code_challenge_method" "S256"]]))


;; ## Sign In

(defn- basic-auth
  "The Authorization header for client credentials, form-encoded first as RFC 6749 asks."
  [client-id client-secret]
  (str "Basic " (.encodeToString (Base64/getEncoder)
                                 (.getBytes (str (form-encode client-id) ":" (form-encode client-secret))
                                            "UTF-8"))))


(defn- exchange-code
  "Exchange the authorization code for tokens at the token endpoint, returning
  {:id-token :access-token}. Throws if the endpoint refuses or answers without an ID token."
  [{:keys [client-id client-secret redirect-uri] post-fn :http-post} doc code verifier]
  (let [auth-methods (get doc "token_endpoint_auth_methods_supported" ["client_secret_basic"])
        basic? (some #{"client_secret_basic"} auth-methods)
        form (cond-> {"grant_type" "authorization_code"
                      "code" code
                      "redirect_uri" redirect-uri
                      "code_verifier" verifier}
               (not basic?) (assoc "client_id" client-id "client_secret" client-secret))
        {:keys [status body]} (post-fn (get doc "token_endpoint")
                                       {:headers (when basic? {"Authorization" (basic-auth client-id client-secret)})
                                        :form-params form})
        tokens (when (= 200 status) (read-json body))
        id-token (get tokens "id_token")]
    (when-not (string? id-token)
      (throw (ex-info (str "Token endpoint refused the code (status " status ")") {:status status :body body})))
    {:id-token id-token
     :access-token (get tokens "access_token")}))


(defn- fetch-userinfo
  "The claims the provider's userinfo endpoint gives for access-token, or nil if the
  provider has no such endpoint or issued no access token. Throws if the endpoint refuses."
  [{get-fn :http-get} doc access-token]
  (when-let [url (and (string? access-token) (get doc "userinfo_endpoint"))]
    (let [{:keys [status body]} (get-fn url {:headers {"Authorization" (str "Bearer " access-token)}})
          info (when (= 200 status) (read-json body))]
      (when-not info
        (throw (ex-info (str "Userinfo endpoint refused the access token (status " status ")") {:status status})))
      info)))


(defn decode-claims
  "The claims of a JWT, decoded without checking its signature, or nil if it isn't a JWT."
  [jwt]
  (when-let [[_ payload] (and (string? jwt) (re-matches #"[A-Za-z0-9_-]+\.([A-Za-z0-9_-]+)\.[A-Za-z0-9_-]*" jwt))]
    (some-> (crypto/unbase64url payload) (String. "UTF-8") read-json)))


(def ^:private clock-skew-s
  "How far past its expiry an ID token is still accepted, for clocks that disagree."
  60)


(defn claims-error
  "Why the ID token claims can't be accepted, or nil if they can: they must come from issuer,
  be meant for client-id, not have expired at now-ms, and carry nonce."
  [claims {:keys [issuer client-id nonce now-ms]}]
  (let [aud (get claims "aud")
        auds (if (string? aud) [aud] aud)
        azp (get claims "azp")
        exp (get claims "exp")]
    (cond
      (not= (strip-trailing-slash issuer) (some-> (get claims "iss") str strip-trailing-slash)) "wrong issuer"
      (not (and (sequential? auds) (some #{client-id} auds))) "wrong audience"
      (and (some? azp) (not= client-id azp)) "wrong authorized party"
      (not (number? exp)) "no expiry"
      (<= (+ exp clock-skew-s) (quot now-ms 1000)) "expired"
      (not (crypto/constant-time= nonce (get claims "nonce"))) "nonce mismatch"
      (str/blank? (str (get claims "sub"))) "no subject")))


(defn- reject!
  "Throw to refuse a sign-in whose tokens can't be accepted, for the reason problem."
  [problem]
  (throw (ex-info problem {::rejected problem})))


(defn sign-in-claims
  "The claims of the user signing in with code: those of the ID token, checked against the
  pending login, with those from the userinfo endpoint merged in. Throws if the
  provider fails or the tokens can't be accepted; in the latter case the ex-data has the
  reason as ::rejected."
  [oidc pending code now-ms]
  (let [doc (discover oidc)
        {:keys [id-token access-token]} (exchange-code oidc doc code (:verifier pending))
        claims (or (decode-claims id-token) (reject! "malformed ID token"))]
    (when-let [problem (claims-error claims {:issuer (:issuer oidc)
                                             :client-id (:client-id oidc)
                                             :nonce (:nonce pending)
                                             :now-ms now-ms})]
      (reject! problem))
    (if-let [info (fetch-userinfo oidc doc access-token)]
      (if (= (str (get claims "sub")) (str (get info "sub")))
        (merge claims (dissoc info "iss" "aud" "sub"))
        (reject! "userinfo names another subject"))
      claims)))


(defn claims->user
  "The user attributes for ID token claims."
  [claims]
  (let [username (or (not-empty (str/trim (str (get claims "preferred_username" ""))))
                     (str (get claims "sub")))]
    {:subject (str (get claims "iss") "|" (get claims "sub"))
     :name username
     :title (or (not-empty (str/trim (str (get claims "name" "")))) username)}))
