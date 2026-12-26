(ns chequer.common.version-test
  (:require
    [chequer.common.version :as version]
    [clojure.test :refer [deftest is]]))


(deftest running-from-source-is-the-dev-version
  (is (= {:version "dev"} (version/info))))


(deftest formats-info
  (is (= "chequer dev" (version/format-info {:version "dev"})))
  (is (= "chequer 1.2.3 (built from abc123 on 2026-12-25)"
         (version/format-info {:version "1.2.3" :commit "abc123" :date "2026-12-25"}))))
