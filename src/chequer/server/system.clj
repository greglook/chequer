(ns chequer.server.system
  "A minimal component system. A system definition is a map of component keys to component
  definitions, each of which holds:

  - `:const` a constant value for the component, or
  - `:start` a function returning the component's value. It is called with no arguments, or,
    if the component declares `:deps`, with a map of those keys to their started values.
  - `:deps` (optional) a collection of keys of the components this one depends on.
  - `:post-start` (optional) a function called with the started value; its result is ignored.
  - `:stop` (optional) a function called with the value to stop the component.

  Components start in dependency order and stop in reverse."
  (:require
    [clojure.tools.logging :as log]))


(defn- validate!
  "Check that each component of definition defs has exactly one of :start or :const and only
  depends on components that exist, throwing an ex-info otherwise."
  [defs]
  (doseq [[k {:keys [deps] :as component}] defs]
    (when (= (contains? component :start) (contains? component :const))
      (throw (ex-info (str "Component " k " must have exactly one of :start or :const")
                      {:component k})))
    (when (and (contains? component :const) (seq deps))
      (throw (ex-info (str "Constant component " k " cannot have :deps")
                      {:component k, :deps deps})))
    (when-let [missing (seq (remove #(contains? defs %) deps))]
      (throw (ex-info (str "Component " k " depends on unknown components " (vec missing))
                      {:component k, :missing (vec missing)})))))


(defn start-order
  "The keys of the components in definition defs, ordered so that each comes after its
  dependencies. Ties are broken by sorting the keys, so the order is stable. Throws an
  ex-info on a dependency cycle."
  [defs]
  (letfn [(visit
            [[_ seen :as acc] path k]
            (cond
              (seen k)
              acc

              (some #{k} path)
              (throw (ex-info (str "Dependency cycle among components " (conj path k))
                              {:cycle (conj path k)}))

              :else
              (let [path' (conj path k)
                    [order seen] (reduce #(visit %1 path' %2)
                                         acc
                                         (sort (:deps (get defs k))))]
                [(conj order k) (conj seen k)])))]
    (first (reduce #(visit %1 [] %2) [[] #{}] (sort (keys defs))))))


(defn- stop-components!
  "Stop the components keyed by ks in sys, in reverse order, with the :stop functions from
  defs. Every component is stopped even if some fail; returns the failures as a vector of
  [k exception]."
  [defs sys ks]
  (reduce
    (fn [failures k]
      (if-let [stop (:stop (get defs k))]
        (try
          (stop (get sys k))
          failures
          (catch Exception e
            (conj failures [k e])))
        failures))
    []
    (reverse ks)))


(defn- start-component
  "Start the component with definition component in the partially started system sys,
  returning its value."
  [{:keys [deps start post-start] :as component} sys]
  (if (contains? component :const)
    (:const component)
    (let [value (if (seq deps)
                  (start (select-keys sys deps))
                  (start))]
      (when post-start
        (post-start value))
      value)))


(defn start!
  "Start the components of the system definition defs in dependency order. Returns the
  running system as a map of component keys to values, which carries defs in its metadata
  for stop!. If a component fails to start, the ones already started are stopped in
  reverse order and the failure is rethrown."
  [defs]
  (validate! defs)
  (let [order (start-order defs)]
    (loop [sys {}
           started []
           [k & more] order]
      (if (nil? k)
        (with-meta sys {::definition defs, ::order order})
        (let [result (try
                       (start-component (get defs k) sys)
                       (catch Exception e
                         (log/error "Failed to start component" k "-" (ex-message e))
                         (doseq [[sk se] (stop-components! defs sys started)]
                           (log/error "Failed to stop component" sk "-" (ex-message se)))
                         (throw e)))]
          (recur (assoc sys k result)
                 (conj started k)
                 more))))))


(defn stop!
  "Stop the components of a system returned by start!, in reverse dependency order. Every
  component is stopped even if some fail; the first failure is then rethrown."
  [sys]
  (let [{::keys [definition order]} (meta sys)]
    (when-let [[[k e] :as failures] (seq (stop-components! definition sys order))]
      (doseq [[fk fe] (rest failures)]
        (log/error "Failed to stop component" fk "-" (ex-message fe)))
      (throw (ex-info (str "Failed to stop component " k) {:component k} e)))
    nil))
