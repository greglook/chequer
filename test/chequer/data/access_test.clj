(ns chequer.data.access-test
  "Private plans and lists, through the whole app with two users."
  (:require
    [chequer.common.db :as db]
    [chequer.config :as config]
    [chequer.core :as core]
    [chequer.data.event :as event]
    [chequer.data.lists :as lists]
    [chequer.data.plans :as plans]
    [chequer.server.live :as live]
    [chequer.test-helpers :as helpers]
    [clojure.core.async :as async]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]
    [jdbc.core :as jdbc])
  (:import
    (java.io
      ByteArrayInputStream)))


(def ^:private base-url "http://chequer.test")


(defmacro ^:private tx
  [d & body]
  `(:result (db/with-tx [~'tx ~d] ~@body)))


(defn- request
  "Call h as the user named user-name; form is a urlencoded body, if any."
  ([h user-name method uri] (request h user-name method uri nil))
  ([h user-name method uri form]
   (let [[path query] (str/split uri #"\?" 2)]
     (h (cond-> {:request-method method :uri path :query-string query :remote-addr "127.0.0.1"
                 :headers {"origin" base-url "x-forwarded-user" user-name}}
          form (-> (assoc-in [:headers "content-type"] "application/x-www-form-urlencoded")
                   (assoc :body (ByteArrayInputStream. (.getBytes ^String form "UTF-8")))))))))


(defn- with-app
  "Call (f handler db alice bob) with the app in proxy mode and the rows of two users."
  [f]
  (helpers/with-test-db
    (fn [d]
      (let [sys {:db d
                 :cfg (config/normalize {"database" {"path" "unused"}
                                         "server" {"base-url" base-url}
                                         "auth" {"mode" "proxy"}
                                         "auth.proxy" {"header" "X-Forwarded-User"}})
                 :live (live/live)}]
        (try
          (f (core/handler sys) d (helpers/create-user! d "alice") (helpers/create-user! d "bob"))
          (finally
            (live/stop! (:live sys))))))))


(defn- seed
  "A private plan and list of user u, each with a section and a task in it. Every title
  contains \"secret\"."
  [d u]
  (tx d (let [pid (plans/create-plan! tx u {:title "secret plan" :private true})
              psid (plans/create-section! tx u {:plan-id pid :title "secret plan section"})
              ptid (plans/create-plan-task! tx u {:plan-id pid :section-id psid :title "secret plan task"})
              lid (lists/create-list! tx u {:title "secret list" :private true})
              lsid (lists/create-section! tx u {:list-id lid :title "secret list section"})
              tid (lists/create-task! tx u {:list-id lid :section-id lsid :title "secret task"})]
          {:pid pid :psid psid :ptid ptid :lid lid :lsid lsid :tid tid})))


(defn- content
  "Every row a mutation could change."
  [d]
  (into {}
        (map (fn [table] [table (db/q d [(str "SELECT * FROM " table " ORDER BY id")])]))
        ["plan" "plan_section" "plan_task" "list" "list_section" "task" "event"]))


(def ^:private index-pages
  "The pages that show plans and lists of every kind."
  ["/" "/lists?archived=1" "/plans" "/lists/new" "/search?q=secret" "/search/results?q=secret"])


(defn- take-frame
  [ch]
  (first (async/alts!! [ch (async/timeout 2000)])))


(deftest private-entities-are-hidden-from-other-users
  (with-app
    (fn [h d alice _]
      (let [{:keys [pid lid tid]} (seed d alice)
            shared (tx d (lists/create-list! tx alice {:title "Shared"}))
            shared-path (str "/lists/" shared "-shared")]
        (testing "the owner sees them, marked as private"
          (doseq [uri ["/" "/plans" "/lists/new" "/search?q=secret" "/search/results?q=secret" shared-path]
                  :let [body (:body (request h "alice" :get uri))]]
            (is (str/includes? body "secret") uri)
            (is (str/includes? body "badge private") uri))
          (doseq [uri [(str "/plans/" pid "-secret-plan") (str "/lists/" lid "-secret-list")]
                  :let [{:keys [status body]} (request h "alice" :get uri)]]
            (is (= 200 status) uri)
            (is (str/includes? body "badge private") uri)
            (is (str/includes? body "/publish") uri)))
        (testing "nobody else sees them in an index, a picker or search"
          (doseq [uri (conj index-pages shared-path (str "/lists/new?plan=" pid))
                  :let [{:keys [status body]} (request h "bob" :get uri)]]
            (is (= 200 status) uri)
            (is (not (re-find #"secret (plan|list|task)" body)) uri)))
        (is (str/includes? (:body (request h "bob" :get shared-path)) "There are no plans to add yet"))
        (testing "or by id, not even as a redirect to the title's slug"
          (doseq [uri [(str "/plans/" pid) (str "/plans/" pid "/history")
                       (str "/lists/" lid) (str "/lists/" lid "/history") (str "/tasks/" tid "/history")]]
            (is (= {:status 404 :body "Not found"}
                   (select-keys (request h "bob" :get uri) [:status :body]))
                uri)
            (is (contains? #{200 302} (:status (request h "alice" :get uri))) uri)))
        (testing "or over a page's stream"
          (doseq [uri [(str "/plans/" pid) (str "/lists/" lid)]]
            (let [ch (:body (request h "bob" :get (str uri "?datastar-sse=true")))
                  frame (take-frame ch)]
              (is (str/includes? frame "window.location.href") uri)
              (is (not (str/includes? frame "secret")) uri)
              (async/close! ch))))))))


(deftest other-users-cannot-change-private-entities
  (with-app
    (fn [h d alice bob]
      (let [{:keys [pid psid ptid lid lsid tid]} (seed d alice)
            own (tx d (lists/create-list! tx bob {:title "Own"}))
            before (content d)]
        (doseq [[method uri form] [[:put (str "/plans/" pid) "title=x"]
                                   [:delete (str "/plans/" pid)]
                                   [:post (str "/plans/" pid "/publish")]
                                   [:post (str "/plans/" pid "/sections") "title=x"]
                                   [:post (str "/plans/" pid "/tasks") "title=x"]
                                   [:put (str "/plan-sections/" psid) "title=x"]
                                   [:delete (str "/plan-sections/" psid)]
                                   [:post (str "/plan-sections/" psid "/move?dir=up")]
                                   [:put (str "/plan-tasks/" ptid) "title=x"]
                                   [:delete (str "/plan-tasks/" ptid)]
                                   [:post (str "/plan-tasks/" ptid "/move?section=&before=")]
                                   [:put (str "/lists/" lid) "title=x"]
                                   [:delete (str "/lists/" lid)]
                                   [:post (str "/lists/" lid "/publish")]
                                   [:post (str "/lists/" lid "/archive")]
                                   [:post (str "/lists/" lid "/unarchive")]
                                   [:delete (str "/lists/" lid "/completed")]
                                   [:post (str "/lists/" lid "/sections") "title=x"]
                                   [:post (str "/lists/" lid "/tasks") "title=x"]
                                   [:post (str "/lists/" own "/tasks") (str "title=x&section=" lsid)]
                                   [:post (str "/lists/" own "/add-plans") (str "plan_ids%5B%5D=" pid)]
                                   [:post "/lists" (str "title=x&plan_ids%5B%5D=" pid)]
                                   [:put (str "/list-sections/" lsid) "title=x"]
                                   [:delete (str "/list-sections/" lsid)]
                                   [:delete (str "/list-sections/" lsid "/completed")]
                                   [:post (str "/list-sections/" lsid "/move?dir=up")]
                                   [:put (str "/tasks/" tid) "title=x"]
                                   [:delete (str "/tasks/" tid)]
                                   [:post (str "/tasks/" tid "/move?section=&before=")]
                                   [:post (str "/tasks/" tid "/state?to=completed")]]
                :let [{:keys [status body]} (request h "bob" method uri form)]]
          ;; Deleting something that's missing succeeds, so it does here too.
          (is (contains? (if (= :delete method) #{204 404} #{400 404}) status) (str method " " uri))
          (is (not (str/includes? (str body) "secret")) (str method " " uri))
          (is (= before (content d)) (str method " " uri)))))))


(deftest private-entities-are-created-from-the-forms
  (with-app
    (fn [h d alice _]
      (doseq [[kind table] [["plans" "plan"] ["lists" "list"]]]
        (is (str/includes? (:body (request h "alice" :get (str "/" kind "/new"))) "name=\"private\""))
        (request h "alice" :post (str "/" kind) "title=Mine&private=1")
        (request h "alice" :post (str "/" kind) "title=Ours")
        (is (= [["Mine" 1 (:id alice)] ["Ours" 0 (:id alice)]]
               (map (juxt :title :private :created_by)
                    (db/q d [(str "SELECT * FROM " table " ORDER BY id")])))))
      (testing "a list started from a private plan starts out private"
        (let [checked? (fn [title]
                         (let [id (:id (db/q1 d ["SELECT id FROM plan WHERE title = ?" title]))
                               body (:body (request h "alice" :get (str "/lists/new?plan=" id)))]
                           (str/includes? (re-find #"<input[^>]*name=\"private\"[^>]*>" body) "checked")))]
          (is (checked? "Mine"))
          (is (not (checked? "Ours"))))))))


(deftest publishing-shares-an-entity-for-good
  (with-app
    (fn [h d alice _]
      (let [{:keys [pid lid tid]} (seed d alice)
            index (:body (request h "bob" :get "/?datastar-sse=true"))]
        (is (not (str/includes? (take-frame index) "secret")))
        (is (= 204 (:status (request h "alice" :post (str "/lists/" lid "/publish")))))
        (is (str/includes? (take-frame index) "secret list") "open index pages show it at once")
        (async/close! index)
        (is (= 204 (:status (request h "alice" :post (str "/plans/" pid "/publish")))))
        (doseq [uri ["/" "/plans" "/search?q=secret" (str "/plans/" pid "-secret-plan") (str "/lists/" lid "-secret-list")]
                :let [{:keys [status body]} (request h "bob" :get uri)]]
          (is (= 200 status) uri)
          (is (str/includes? body "secret") uri)
          (is (not (str/includes? body "private")) uri))
        (is (= 204 (:status (request h "bob" :post (str "/tasks/" tid "/state?to=completed")))))
        (is (= "alice made list secret list public"
               (->> (event/list-history d lid {}) (filter #(= :publish (:event/action %))) first event/describe-event)))
        (testing "publishing again does nothing"
          (let [before (content d)]
            (is (= 204 (:status (request h "bob" :post (str "/lists/" lid "/publish")))))
            (is (= 204 (:status (request h "bob" :post (str "/plans/" pid "/publish")))))
            (is (= before (content d)))))
        (testing "nothing makes it private again"
          (request h "alice" :put (str "/lists/" lid) "title=Renamed&private=1")
          (request h "alice" :put (str "/plans/" pid) "title=Renamed&private=1")
          (is (= ["Renamed" 0] ((juxt :title :private) (db/q1 d ["SELECT * FROM list WHERE id = ?" lid]))))
          (is (= ["Renamed" 0] ((juxt :title :private) (db/q1 d ["SELECT * FROM plan WHERE id = ?" pid]))))
          (is (thrown-with-msg? Exception #"public list cannot be made private"
                (tx d (jdbc/execute! tx ["UPDATE list SET private = 1 WHERE id = ?" lid]))))
          (is (thrown-with-msg? Exception #"public plan cannot be made private"
                (tx d (jdbc/execute! tx ["UPDATE plan SET private = 1 WHERE id = ?" pid])))))))))


(deftest the-history-of-deleted-private-entities-stays-private
  (with-app
    (fn [h d alice _]
      (let [{:keys [pid lid tid]} (seed d alice)
            shared (tx d (lists/create-list! tx alice {:title "Shared"}))
            histories [(str "/plans/" pid "/history") (str "/lists/" lid "/history") (str "/tasks/" tid "/history")]]
        (tx d (plans/delete-plan! tx alice {:id pid}))
        (tx d (lists/delete-list! tx alice {:id lid}))
        (tx d (lists/delete-list! tx alice {:id shared}))
        (doseq [uri histories]
          (is (= 404 (:status (request h "bob" :get uri))) uri)
          (is (= 200 (:status (request h "alice" :get uri))) uri))
        (is (= 200 (:status (request h "bob" :get (str "/lists/" shared "/history"))))
            "a deleted public list's history is still shown")))))
