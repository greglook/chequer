(ns chequer.web.plans-test
  (:require
    [chequer.common.db :as db]
    [chequer.config :as config]
    [chequer.core :as core]
    [chequer.data.plans :as plans]
    [chequer.server.live :as live]
    [chequer.test-helpers :as helpers]
    [clojure.core.async :as async]
    [clojure.data.json :as json]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]])
  (:import
    (java.io
      ByteArrayInputStream)))


(def ^:private base-url "http://chequer.test")


(defn- with-app
  "Call (f handler sys) with the full app handler over a migrated temp database, with the
  sections of ini added to its config."
  ([f] (with-app {} f))
  ([ini f]
   (helpers/with-test-db
     (fn [d]
       (let [sys {:db d
                  :cfg (config/normalize (merge {"database" {"path" "unused"}
                                                 "server" {"base-url" base-url}}
                                                ini))
                  :live (live/live)}]
         (try
           (f (core/handler sys) sys)
           (finally
             (live/stop! (:live sys)))))))))


(defn- request
  "Call h with a request, sending signals as JSON. Like a browser, a GET follows a 302, such as
  a plan page's redirect to its slug."
  ([h method uri] (request h method uri nil))
  ([h method uri signals]
   (let [[path query] (str/split uri #"\?" 2)
         r (h (cond-> {:request-method method :uri path :query-string query :headers {"origin" base-url}}
                ;; Unescaped like a browser's JSON.stringify; Jolt's data.json mis-escapes emoji.
                signals (assoc :body (ByteArrayInputStream. (.getBytes ^String (json/write-str signals :escape-unicode false) "UTF-8"))
                               :headers {"origin" base-url "content-type" "application/json"})))]
     (if (and (= :get method) (= 302 (:status r)))
       (request h method (get-in r [:headers "Location"]) signals)
       r))))


(defn- user-id
  [{:keys [db]}]
  (:id (db/q1 db ["SELECT id FROM user"])))


(defn- create-plan!
  [h title]
  (let [r (request h :post "/plans" {:title title})]
    (parse-long (second (re-find #"^/plans/(\d+)-" (get-in r [:headers "Location"]))))))


(defn- take-frame
  [ch]
  (first (async/alts!! [ch (async/timeout 2000)])))


(deftest index-and-new-pages-render
  (with-app
    (fn [h _]
      (create-plan! h "Packing")
      (let [r (request h :get "/plans")]
        (is (= 200 (:status r)))
        (is (str/includes? (:body r) "Packing"))
        (is (str/includes? (:body r) "href=\"/plans/new\""))
        (is (str/includes? (:body r) "chequerCollapse.prune()") "forgets long-unopened collapsed sections"))
      (let [r (request h :get "/plans/new")]
        (is (= 200 (:status r)))
        (is (str/includes? (:body r) "action=\"/plans\""))))))


(deftest post-plans-creates-and-redirects
  (with-app
    (fn [h sys]
      (let [r (request h :post "/plans" {:title "  Packing  " :icon "🧳"})
            row (db/q1 (:db sys) ["SELECT * FROM plan"])]
        (is (= 303 (:status r)))
        (is (= (str "/plans/" (:id row) "-packing") (get-in r [:headers "Location"])))
        (is (= ["Packing" "🧳"] [(:title row) (:icon row)]))))))


(deftest post-plans-accepts-a-plain-form-post
  (with-app
    (fn [h sys]
      (let [r (h {:request-method :post :uri "/plans"
                  :headers {"origin" base-url "content-type" "application/x-www-form-urlencoded"}
                  :body (ByteArrayInputStream. (.getBytes "title=Pack+%26+go&description=" "UTF-8"))})]
        (is (= 303 (:status r)))
        (is (= "Pack & go" (:title (db/q1 (:db sys) ["SELECT title FROM plan"]))))))))


(deftest invalid-title-returns-an-error-fragment
  (with-app
    (fn [h sys]
      (let [r (request h :post "/plans" {:title " "})]
        (is (= 200 (:status r)))
        (is (= "text/event-stream" (get-in r [:headers "Content-Type"])))
        (is (str/includes? (:body r) "event: datastar-patch-elements"))
        (is (str/includes? (:body r) "id=\"new-plan-errors\""))
        (is (str/includes? (:body r) "can&#39;t be blank")))
      (is (nil? (db/q1 (:db sys) ["SELECT * FROM plan"])))
      (let [pid (create-plan! h "P")
            r (request h :post (str "/plans/" pid "/tasks") {:title "x" :icon "soon"})]
        (is (str/includes? (:body r) (str "id=\"new-plan-task-" pid "-errors\"")))
        (is (str/includes? (:body r) "must be a single emoji"))))))


(deftest plan-page-redirects-to-its-slug
  (with-app
    (fn [h _]
      (let [pid (create-plan! h "Packing")
            get-uri #(h {:request-method :get :uri % :query-string %2 :headers {"origin" base-url}})]
        (is (= 200 (:status (get-uri (str "/plans/" pid "-packing") nil))))
        (doseq [uri [(str "/plans/" pid) (str "/plans/" pid "-old-name")]]
          (let [r (get-uri uri nil)]
            (is (= 302 (:status r)))
            (is (= (str "/plans/" pid "-packing") (get-in r [:headers "Location"])))))
        (is (= 200 (:status (get-uri (str "/plans/" pid "-old-name") "datastar-sse=true")))
            "a stream opened before a rename keeps working")
        (request h :put (str "/plans/" pid) {:title "Packing list"})
        (is (= (str "/plans/" pid "-packing-list")
               (get-in (get-uri (str "/plans/" pid "-packing") nil) [:headers "Location"])))
        (is (str/includes? (:body (request h :get (str "/plans/" pid)))
                           (str "history.replaceState(history.state, \"\", \"/plans/" pid "-packing-list\""))
            "the header puts the current slug in the address bar")))))


(deftest plan-page-shows-plan-and-subscribes-to-its-stream
  (with-app
    (fn [h sys]
      (let [pid (create-plan! h "Packing")
            u {:id (user-id sys)}
            {g :result} (db/with-tx [tx (:db sys)] (plans/create-section! tx u {:plan-id pid :title "Clothes"}))]
        (db/with-tx [tx (:db sys)]
          (plans/create-plan-task! tx u {:plan-id pid :section-id g :title "Socks"})
          (plans/create-plan-task! tx u {:plan-id pid :title "Passport"}))
        (let [{:keys [status body]} (request h :get (str "/plans/" pid))]
          (is (= 200 status))
          (is (str/includes? body "datastar-sse=true"))
          (is (str/includes? body "id=\"live\""))
          (is (str/includes? body (str "id=\"plan-" pid "\"")))
          (is (str/includes? body (str "id=\"plan-section-" g "-header\"")))
          (is (str/includes? body "Socks"))
          (is (str/includes? body (str "chequerCollapse.isCollapsed(&#39;plan-" pid "&#39;, &#39;plan-section-" g "&#39;)"))
              "a section starts collapsed or not by what the browser stored")
          (is (str/includes? body (str "chequerCollapse.setAll(&#39;plan-" pid "&#39;, true)"))
              "the header collapses all sections")
          (is (= 3 (count (re-seq #"class=\"folded\"" body)))
              "collapse, expand and edit are in the menu too, for narrow screens")
          (is (= 1 (count (re-seq (re-pattern (str "/plans/" pid "/history")) body))) "history is only in the menu")
          (is (= 1 (count (re-seq #"Delete this plan" body))) "delete is only in the menu")
          (is (= 2 (count (re-seq #"class=\"section-toggle\"" body))) "the section's title and the Tasks label collapse them")
          (let [header (re-find (re-pattern (str "(?s)<header id=\"plan-section-" g "-header\".*?</header>")) body)
                positions (map #(str/index-of header %) ["dir=up" "dir=down" "title=\"Edit\"" "More actions" "Delete this section"])]
            (is (every? some? positions))
            (is (apply < positions) "a section's move buttons come before edit, and delete is last in its menu"))
          (let [header (re-find (re-pattern (str "(?s)<header id=\"plan-" pid "-tasks-header\".*?</header>")) body)]
            (is (str/includes? header "<span class=\"title\">Tasks</span>") "unsectioned tasks have a label")
            (is (str/includes? header "(1)") "which counts them")
            (is (not (str/includes? header "/move")) "but can't be moved"))
          (is (str/includes? body (str "chequerCollapse.isCollapsed(&#39;plan-" pid "&#39;, &#39;plan-" pid "-tasks&#39;)")))
          (is (= [(str "plan-" pid "-tasks") (str "plan-section-" g)]
                 (map second (re-seq #"data-collapse-id=\"([^\"]+)\"" body)))
              "collapsing all sections remembers them by these ids")
          (is (< (str/index-of body "Passport") (str/index-of body "Clothes")) "unsectioned tasks come first"))
        (is (= 404 (:status (request h :get "/plans/999"))))))))


(deftest description-html-is-escaped
  (with-app
    (fn [h sys]
      (let [pid (create-plan! h "P")
            _ (request h :post (str "/plans/" pid "/tasks") {:title "<b>bold</b>" :description "<script>alert(1)</script> *ok*"})
            body (:body (request h :get (str "/plans/" pid)))]
        (is (not (str/includes? body "<script>alert")))
        (is (str/includes? body "&lt;script&gt;alert(1)&lt;/script&gt;"))
        (is (str/includes? body "<em>ok</em>"))
        (is (str/includes? body "&lt;b&gt;bold&lt;/b&gt;"))
        (is (= 1 (count (db/q (:db sys) ["SELECT * FROM plan_task"]))))))))


(deftest tasks-expand-into-a-card
  (with-app
    (fn [h sys]
      (let [pid (create-plan! h "P")
            _ (request h :post (str "/plans/" pid "/tasks") {:title "Noted" :description "*read me*"})
            _ (request h :post (str "/plans/" pid "/tasks") {:title "Bare"})
            [noted bare] (map :id (db/q (:db sys) ["SELECT id FROM plan_task ORDER BY id"]))
            body (:body (request h :get (str "/plans/" pid)))
            task-html (fn [id] (re-find (re-pattern (str "(?s)id=\"plan-task-" id "\".*?</li>")) body))]
        (is (str/includes? body "_expandedTask === &#39;plan-task-")
            "tasks share one signal, so only one is expanded at a time")
        (is (str/includes? (task-html noted) "has-description") "a task with a description is marked")
        (is (str/includes? (task-html noted) "<em>read me</em>") "the card shows the description")
        (is (not (str/includes? (task-html bare) "has-description")))))))


(deftest the-add-button-opens-the-new-tasks-edit-form
  (with-app
    (fn [h sys]
      (let [pid (create-plan! h "Packing")]
        (is (= 204 (:status (request h :post (str "/plans/" pid "/tasks") {:title "Socks"})))
            "Enter adds the task collapsed")
        (let [r (request h :post (str "/plans/" pid "/tasks?edit=1") {:title "Passport"})
              id (:id (db/q1 (:db sys) ["SELECT id FROM plan_task WHERE title = 'Passport'"]))]
          (is (= 200 (:status r)))
          (is (= "application/json" (get-in r [:headers "Content-Type"])))
          (is (= (str "{\"_editTask" id "\":true,\"_focusEdit\":\"_editTask" id "\"}") (:body r))))))))


(deftest stream-subscribers-receive-the-re-rendered-plan
  (with-app
    (fn [h _]
      (let [pid (create-plan! h "Packing")
            stream (request h :get (str "/plans/" pid "?datastar-sse=true&datastar-selector=%23live"))
            ch (:body stream)]
        (is (= "text/event-stream; charset=utf-8" (get-in stream [:headers "Content-Type"])))
        (let [first-frame (take-frame ch)]
          (is (str/includes? first-frame "data: selector #live"))
          (is (str/includes? first-frame (str "id=\"plan-" pid "\"")))
          (is (not (str/includes? first-frame "<html")) "the stream renders the fragment, not the page"))
        (let [r (request h :put (str "/plans/" pid) {:title "Packing list"})
              frame (take-frame ch)]
          (is (= 204 (:status r)))
          (is (str/includes? frame "event: datastar-patch-elements"))
          (is (str/includes? frame "Packing list")))
        (testing "a delete redirects subscribers to the index"
          (is (= 204 (:status (request h :delete (str "/plans/" pid)))))
          (let [frame (take-frame ch)]
            (is (str/includes? frame "window.location"))
            (is (str/includes? frame "/plans"))))
        (async/close! ch)))))


(deftest editing-a-task-sends-only-that-task
  (with-app
    (fn [h sys]
      (let [pid (create-plan! h "Packing")
            _ (request h :post (str "/plans/" pid "/tasks") {:title "Passport"})
            _ (request h :post (str "/plans/" pid "/tasks") {:title "Charger"})
            [a b] (map :id (db/q (:db sys) ["SELECT id FROM plan_task ORDER BY id"]))
            ch (:body (request h :get (str "/plans/" pid "?datastar-sse=true&datastar-selector=%23live")))
            part-ids #(set (map second (re-seq #"id=\"(plan-task-\d+|plan-\d+-header|plan-section-\d+-header)\"" %)))]
        (try
          (is (= #{(str "plan-task-" a) (str "plan-task-" b) (str "plan-" pid "-header")} (part-ids (take-frame ch))))
          (is (= 204 (:status (request h :put (str "/plan-tasks/" b) {:title "USB charger"}))))
          (let [frame (take-frame ch)]
            (is (str/includes? frame "data: mode outer"))
            (is (= #{(str "plan-task-" b)} (part-ids frame)))
            (is (str/includes? frame "USB charger")))
          (testing "renaming the plan sends only the header"
            (is (= 204 (:status (request h :put (str "/plans/" pid) {:title "Packing list"}))))
            (is (= #{(str "plan-" pid "-header")} (part-ids (take-frame ch)))))
          (finally
            (async/close! ch)))))))


(deftest a-new-task-after-deleting-the-last-renders-afresh
  (with-app
    (fn [h sys]
      (let [pid (create-plan! h "Packing")
            _ (request h :post (str "/plans/" pid "/tasks") {:title "Passport"})
            _ (request h :post (str "/plans/" pid "/tasks") {:title "Charger"})
            b (:id (db/q1 (:db sys) ["SELECT max(id) AS id FROM plan_task"]))
            ch (:body (request h :get (str "/plans/" pid "?datastar-sse=true&datastar-selector=%23live")))]
        (try
          (take-frame ch)
          ;; a second render of the task admits it to the component cache
          (request h :put (str "/plan-tasks/" b) {:title "USB charger"})
          (take-frame ch)
          (request h :delete (str "/plan-tasks/" b))
          (take-frame ch)
          (request h :post (str "/plans/" pid "/tasks") {:title "Tickets"})
          (is (< b (:id (db/q1 (:db sys) ["SELECT id FROM plan_task WHERE title = 'Tickets'"])))
              "the deleted task's id isn't reused")
          (let [frame (take-frame ch)]
            (is (str/includes? frame "Tickets"))
            (is (not (str/includes? frame "USB charger")) "not the deleted task's cached HTML"))
          (finally
            (async/close! ch)))))))


(deftest sections-and-tasks-can-be-edited-moved-and-deleted
  (with-app
    (fn [h sys]
      (let [d (:db sys)
            pid (create-plan! h "P")
            ok? #(= 204 (:status %))]
        (is (ok? (request h :post (str "/plans/" pid "/sections") {:title "G1"})))
        (is (ok? (request h :post (str "/plans/" pid "/sections") {:title "G2"})))
        (let [[g1 g2] (map :id (db/q d ["SELECT id FROM plan_section ORDER BY rank, id"]))]
          (is (ok? (request h :post (str "/plans/" pid "/tasks") {:title "a" :section (str g1)})))
          (is (ok? (request h :post (str "/plans/" pid "/tasks") {:title "b" :section (str g1)})))
          (let [[a b] (map :id (db/q d ["SELECT id FROM plan_task ORDER BY rank, id"]))]
            (is (ok? (request h :post (str "/plan-sections/" g2 "/move?dir=up"))))
            (is (= [g2 g1] (map :id (db/q d ["SELECT id FROM plan_section ORDER BY rank, id"]))))
            (is (ok? (request h :post (str "/plan-tasks/" b "/move?section=" g1 "&before=" a))))
            (is (= [b a] (map :id (db/q d ["SELECT id FROM plan_task ORDER BY rank, id"]))))
            (is (ok? (request h :post (str "/plan-tasks/" b "/move?section=" g2 "&before="))))
            (is (= {:section_id g2} (db/q1 d ["SELECT section_id FROM plan_task WHERE id = ?" b])))
            (is (ok? (request h :post (str "/plan-tasks/" b "/move?section="))))
            (is (= {:section_id nil} (db/q1 d ["SELECT section_id FROM plan_task WHERE id = ?" b])))
            (is (= 400 (:status (request h :post (str "/plan-tasks/" b "/move?section=" g1 "&before=" b)))))
            (is (= 400 (:status (request h :post (str "/plan-tasks/" b "/move?section=x")))))
            (is (= 404 (:status (request h :post (str "/plan-tasks/" b "/move?section=999")))))
            (is (ok? (request h :put (str "/plan-sections/" g1) {:title "Clothes" :icon ""})))
            (is (ok? (request h :put (str "/plan-tasks/" a) {:title "a2" :description "d" :icon ""})))
            (is (= {:title "a2" :description "d"}
                   (db/q1 d ["SELECT title, description FROM plan_task WHERE id = ?" a])))
            (is (ok? (request h :delete (str "/plan-tasks/" b))))
            (is (ok? (request h :delete (str "/plan-sections/" g1))))
            (is (empty? (db/q d ["SELECT * FROM plan_task"])))
            (is (= 404 (:status (request h :put (str "/plan-tasks/" a) {:title "x"}))))))))))


(deftest a-task-cannot-be-added-to-another-plans-section
  (with-app
    (fn [h sys]
      (let [p1 (create-plan! h "P1")
            p2 (create-plan! h "P2")
            _ (request h :post (str "/plans/" p1 "/sections") {:title "G"})
            g (:id (db/q1 (:db sys) ["SELECT id FROM plan_section"]))]
        (is (= 400 (:status (request h :post (str "/plans/" p2 "/tasks") {:title "x" :section (str g)}))))
        (is (empty? (db/q (:db sys) ["SELECT * FROM plan_task"])))))))


(deftest malformed-signal-bodies-are-rejected
  (with-app
    (fn [h _]
      (let [pid (create-plan! h "P")]
        (is (= 400 (:status (h {:request-method :put :uri (str "/plans/" pid)
                                :headers {"origin" base-url "content-type" "application/json"}
                                :body (ByteArrayInputStream. (.getBytes "{not json" "UTF-8"))}))))
        (is (= 400 (:status (request h :put (str "/plans/" pid) {:title 42}))))
        (is (= 400 (:status (h {:request-method :put :uri (str "/plans/" pid)
                                :headers {"origin" base-url "content-type" "application/json" "datastar-request" "true"}
                                :body (ByteArrayInputStream. (.getBytes "{not json" "UTF-8"))})))
            "glimmer-datastar parses Datastar bodies first; malformed JSON must still be a 400")))))


(deftest surrogate-pair-escapes-are-decoded
  (with-app
    (fn [h sys]
      (let [pid (create-plan! h "P")]
        (is (= 204 (:status (h {:request-method :put :uri (str "/plans/" pid)
                                :headers {"origin" base-url "content-type" "application/json"}
                                :body (ByteArrayInputStream. (.getBytes "{\"icon\":\"\\ud83e\\uddf3\"}" "UTF-8"))}))))
        (is (= "🧳" (:icon (db/q1 (:db sys) ["SELECT icon FROM plan WHERE id = ?" pid])))
            "an escaped surrogate pair is one emoji, not two lone surrogates")))))


(deftest icon-fields-share-one-emoji-picker
  (with-app
    (fn [h _]
      (let [pid (create-plan! h "P")
            _ (request h :post (str "/plans/" pid "/tasks") {:title "T"})
            new-page (:body (request h :get "/plans/new"))
            plan-page (:body (request h :get (str "/plans/" pid)))
            [_ live] (re-find #"(?s)(<div id=\"live\".*)<div id=\"icon-picker\"" plan-page)]
        (is (str/includes? new-page "id=\"icon-picker\""))
        (is (= 1 (count (re-seq #"id=\"icon-picker\"" plan-page))) "one picker for the page")
        (is (= 2 (count (re-seq #"class=\"icon-field\"" live))) "the plan's and the task's fields")
        (is (= 2 (count (re-seq #"<button[^>]*aria-label=\"Find an emoji\"" live))) "each with a button")
        (is (not (str/includes? live "emoji-results")) "live renders don't send the picker")))))


(deftest emoji-search-patches-the-picker-results
  (with-app
    (fn [h _]
      (let [r (request h :get "/emoji?q=grapes")]
        (is (= 200 (:status r)))
        (is (str/includes? (:body r) "datastar-patch-elements"))
        (is (str/includes? (:body r) "id=\"icon-results\""))
        (is (str/includes? (:body r) "data-emoji=\"🍇\""))
        (is (not (str/includes? (:body r) "emoji-pager")) "one page needs no pager"))
      (is (str/includes? (:body (request h :get "/emoji?q=zzzqqq"))
                         "No matching emoji."))
      (let [body (:body (request h :get "/emoji"))]
        (is (= 100 (count (re-seq #"data-emoji=" body))) "up to five pages")
        (is (= 5 (count (re-seq #"class=\"emoji-page\"" body))))
        (is (str/includes? body "emoji-pager"))))))


(deftest the-picker-suggests-emoji-for-the-title
  (with-app
    (fn [h _]
      (let [body (:body (request h :get "/emoji?q=&title=Walk%20the%20dog"))]
        (is (re-find #"(?s)emoji-suggestions.*data-emoji=\"🐕\".*emoji-pages" body) "before the other results"))
      (is (not (str/includes? (:body (request h :get "/emoji?q=grapes&title=Walk%20the%20dog")) "emoji-suggestions"))
          "a search shows only its matches")
      (is (not (str/includes? (:body (request h :get "/emoji?q=&title=Miscellaneous")) "emoji-suggestions"))))))


(defn- icons-of
  "The icons of a plan, its section and its two tasks, and of a list, its section and its two
  tasks, created with titles that suggest icons. The second task of each has an icon already."
  [auto-set]
  (let [icons (atom nil)]
    (with-app
      {"icons" {"auto" auto-set}}
      (fn [h {:keys [db]}]
        (request h :post "/plans" {:title "Camping" :icon ""})
        (request h :post "/plans/1/sections" {:title "Groceries"})
        (request h :post "/plans/1/tasks" {:title "Buy milk"})
        (request h :post "/plans/1/tasks" {:title "Buy milk" :icon "🐄"})
        (request h :post "/lists" {:title "Laundry" :icon ""})
        (request h :post "/lists/1/sections" {:title "Bathroom"})
        (request h :post "/lists/1/tasks" {:title "Walk the dog"})
        (request h :post "/lists/1/tasks" {:title "Walk the dog" :icon "🐩"})
        (request h :put "/plan-tasks/2" {:title "Buy bread" :icon ""})
        (reset! icons (into {}
                            (map (fn [table]
                                   [table (mapv :icon (db/q db [(str "SELECT icon FROM " table " ORDER BY id")]))]))
                            ["plan" "plan_section" "plan_task" "list" "list_section" "task"]))))
    @icons))


(deftest new-entities-get-an-icon-that-suits-their-title
  (is (= {"plan" ["⛺"] "plan_section" ["🛒"] "plan_task" ["🥛" nil]
          "list" ["🧺"] "list_section" ["🛁"] "task" ["🐕" "🐩"]}
         (icons-of "true"))
      "unless they have one, and clearing it later leaves it cleared")
  (is (= {"plan" [nil] "plan_section" [nil] "plan_task" [nil nil]
          "list" [nil] "list_section" [nil] "task" [nil "🐩"]}
         (icons-of "false"))
      "unless configured not to"))
