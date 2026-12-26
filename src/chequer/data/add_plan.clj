(ns chequer.data.add-plan
  "Adding plans to a list: plan sections merge into list sections by title, and plan tasks are
  copied into them unless their destination already holds a task with the same title."
  (:require
    [chequer.common.db :as db]
    [chequer.data.event :as event]
    [chequer.data.lists :as lists]
    [chequer.data.plans :as plans]
    [clojure.string :as str]
    [jdbc.core :as jdbc]))


(defn normalize-title
  "The title s as compared when merging: trimmed and lower-cased."
  [s]
  (str/lower-case (str/trim (str s))))


(defn- list-sections
  "Map of normalized title to the id of the list's first section with that title."
  [tx list-id]
  (reduce (fn [m {:keys [id title]}]
            (update m (normalize-title title) #(or % id)))
          {}
          (jdbc/fetch tx ["SELECT id, title FROM list_section WHERE list_id = ? ORDER BY rank, id" list-id])))


(defn- list-task-titles
  "Map of destination section id (nil for unsectioned) to the set of normalized task titles in it."
  [tx list-id]
  (reduce (fn [m {:keys [section_id title]}]
            (update m section_id (fnil conj #{}) (normalize-title title)))
          {}
          (jdbc/fetch tx ["SELECT section_id, title FROM task WHERE list_id = ?" list-id])))


(defn- plan-tasks
  "The plan's tasks in display order: unsectioned first, then each section's in section order."
  [tx plan-id sections]
  (let [by-section (group-by :section_id (jdbc/fetch tx ["SELECT * FROM plan_task WHERE plan_id = ? ORDER BY rank, id"
                                                         plan-id]))]
    (concat (get by-section nil) (mapcat #(get by-section (:id %)) sections))))


(defn add-plan!
  "Copy plan plan-id into list list-id following the design's merge rules, recording a
  :create event for each new section and task and one :add-plan event on the list. Returns
  {:plan-id :plan-title :sections-created :tasks-created :tasks-skipped}."
  [tx user list-id plan-id]
  (plans/fetch-existing tx user "list" list-id)
  (let [plan (plans/fetch-existing tx user "plan" plan-id)
        sections (jdbc/fetch tx ["SELECT * FROM plan_section WHERE plan_id = ? ORDER BY rank, id" plan-id])
        [dest _ sections-created]
        (reduce (fn [[dest matched n] g]
                  (if-let [id (matched (normalize-title (:title g)))]
                    [(assoc dest (:id g) id) matched n]
                    (let [id (lists/create-section! tx user {:list-id list-id :source-id (:id g)
                                                             :title (:title g) :icon (:icon g)})]
                      [(assoc dest (:id g) id) (assoc matched (normalize-title (:title g)) id) (inc n)])))
                [{} (list-sections tx list-id) 0]
                sections)
        [_ created skipped]
        (reduce (fn [[titles created skipped] t]
                  (let [section-id (when-let [g (:section_id t)] (dest g))
                        title (normalize-title (:title t))]
                    (if (contains? (get titles section-id) title)
                      [titles created (inc skipped)]
                      (do (lists/create-task! tx user {:list-id list-id :section-id section-id :source-id (:id t)
                                                       :title (:title t) :description (:description t)
                                                       :icon (:icon t)})
                          [(update titles section-id (fnil conj #{}) title) (inc created) skipped]))))
                [(list-task-titles tx list-id) 0 0]
                (plan-tasks tx plan-id sections))
        result {:plan-id plan-id
                :plan-title (:title plan)
                :sections-created sections-created
                :tasks-created created
                :tasks-skipped skipped}]
    (event/record! tx {:user user :entity-type "list" :entity-id list-id :list list-id
                       :action :add-plan :data result})
    (db/touch! [:list list-id])
    (db/touch! [:lists])
    result))


(defn add-plans!
  "Add each plan of plan-ids to list list-id, in order, within the caller's transaction.
  Returns the vector of add-plan! results."
  [tx user list-id plan-ids]
  (mapv #(add-plan! tx user list-id %) plan-ids))
