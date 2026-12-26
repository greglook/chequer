(ns chequer.data.access
  "Who can see what. A plan or list is either public, visible to everyone, or private, visible
  only to the user who created it. Its sections, tasks and history are as visible as it is.
  Whatever a user can't see behaves as if it didn't exist."
  (:require
    [chequer.common.db :as db]
    [clojure.edn :as edn]
    [jdbc.core :as jdbc]))


(def ^:private owners
  "The table of the plan or list that decides who sees each table's rows, and the column
  holding its id."
  {"plan" ["plan" :id]
   "plan_section" ["plan" :plan_id]
   "plan_task" ["plan" :plan_id]
   "list" ["list" :id]
   "list_section" ["list" :list_id]
   "task" ["list" :list_id]})


(defn visible-sql
  "An SQL condition that the plan or list row called table-alias is visible to the user whose id is
  its one parameter."
  [table-alias]
  (str "(" table-alias ".private = 0 OR " table-alias ".created_by = ?)"))


(defn row-visible?
  "True when user-id can see row of table, reading the plan or list it belongs to in tx."
  [tx user-id table row]
  (let [[owner-table owner-col] (owners table)]
    (some? (jdbc/fetch-one tx [(str "SELECT 1 FROM " owner-table " o WHERE o.id = ? AND " (visible-sql "o"))
                               (get row owner-col) user-id]))))


(defn visible?
  "True when user-id can see the plan or list, by its kind (\"plan\" or \"list\") and id. One
  that has been deleted is as visible as it was then, for its history's sake."
  [db user-id kind id]
  (if-let [{:keys [private created_by]} (db/q1 db [(str "SELECT private, created_by FROM " kind " WHERE id = ?") id])]
    (or (zero? private) (= user-id created_by))
    ;; Only its creator can have deleted a private one.
    (if-let [{:keys [user_id data]} (db/q1 db ["SELECT user_id, data FROM event
                                                WHERE entity_type = ? AND entity_id = ? AND action = 'delete'
                                                ORDER BY id DESC LIMIT 1" kind id])]
      (or (not (:private (some-> data edn/read-string))) (= user-id user_id))
      false)))
