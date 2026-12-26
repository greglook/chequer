(ns chequer.common.version
  "The version of Chequer that is running, from a resource which bin/build bakes into
  release binaries."
  (:require
    [clojure.edn :as edn]
    [clojure.java.io :as io]))


(def ^:private dev-info
  "The version info when running from source, where there is no version resource."
  {:version "dev"})


(defn- read-info
  "Read version info from the resource at path, or dev-info if there isn't one."
  [path]
  (if-let [resource (io/resource path)]
    (edn/read-string (slurp resource))
    dev-info))


(def ^:private current-info
  "The running version's info, read on first use."
  (delay (read-info "chequer/version.edn")))


(defn info
  "The running version as {:version .. :commit .. :date ..}: its release tag or a
  description relative to the last one, the commit it was built from, and the date it was
  built on. Only :version is always present."
  []
  @current-info)


(defn format-info
  "Format version info for people to read."
  [{:keys [version commit date]}]
  (str "chequer " version
       (when (and commit date)
         (str " (built from " commit " on " date ")"))))
