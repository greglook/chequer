(ns chequer.auth.oidc-test
  (:require
    [chequer.auth.oidc :as oidc]
    [clojure.test :refer [deftest is]]))


(def ^:private issuer "https://idp.test")
(def ^:private client-id "chequer")


(deftest claims-error-checks-each-claim
  (let [now (* 1000 1000000)
        claims {"iss" issuer "aud" client-id "sub" "s" "exp" 1000100 "nonce" "n"}
        opts {:issuer issuer :client-id client-id :nonce "n" :now-ms now}]
    (is (nil? (oidc/claims-error claims opts)))
    (is (= "expired" (oidc/claims-error (assoc claims "exp" 999900) opts)))
    (is (nil? (oidc/claims-error (assoc claims "exp" 999990) opts)) "within the allowed clock skew")
    (is (= "wrong authorized party" (oidc/claims-error (assoc claims "azp" "x") opts)))
    (is (= "no subject" (oidc/claims-error (dissoc claims "sub") opts)))))


(deftest session-key-comes-from-the-config
  (is (= (repeat 32 (unchecked-byte 0xa5))
         (seq (oidc/session-key {:session-key (str " " (apply str (repeat 32 "A5")) " ")})))
      "hex in either case, trimmed")
  (is (= 48 (count (oidc/session-key {:session-key (apply str (repeat 48 "00"))}))) "longer keys are fine")
  (is (nil? (oidc/session-key-problem {:session-key (apply str (repeat 32 "a5"))})))
  (doseq [bad [nil "" "  " (apply str (repeat 31 "a5")) (apply str (repeat 32 "zz")) "abc"]]
    (is (string? (oidc/session-key-problem {:session-key bad})) (pr-str bad))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"session-key"
          (oidc/session-key {:session-key bad}))
        (pr-str bad))))
