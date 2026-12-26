(ns chequer.web.tasks
  "What list and plan pages share for showing and changing their tasks, and the sections
  the tasks are in: adding, expanding, collapsing, dragging and moving them."
  (:require
    [chequer.web.common :refer [action edit-icon-button escape-expr field icon-button menu-button
                                more-menu mutate no-content parse-id pencil-icon query-param raw
                                text-response toggle-signal]]
    [clojure.string :as str]
    [jolt.datastar.core :as ds]))


;; ## Adding tasks

(defn new-task-form
  "A form adding a task, with its title, to url. Enter adds the task collapsed; the Add
  button adds it with its edit form open, through create-task-response."
  [url & body]
  [:form.new-task {:data-on:submit (str (action "post" url) "; el.reset()")}
   (field [:span.visually-hidden "New task"] "title" nil {:required true :placeholder "Add a task"})
   body
   ;; Not a submit button, so that Enter's implicit submission doesn't report it as the submitter.
   [:button.primary {:type "button" :data-on:click (str (action "post" (str url "?edit=1")) "; el.form.reset()")} "Add"]])


(defn create-task-response
  "The ok-response of a task creation, given the new task's id: opens its edit form, with its
  title focused, when the request asked with ?edit=1."
  [req]
  (fn [id]
    (if (= "1" (query-param req "edit"))
      (let [signal (toggle-signal "Task" id)]
        (ds/patch-signals {signal true "_focusEdit" signal}))
      no-content)))


;; ## Collapsible sections

(def ^:private chevron-icon
  (raw (str "<svg viewBox=\"0 0 24 24\" aria-hidden=\"true\">"
            "<path d=\"M6 9l6 6 6-6\"/></svg>")))


(defn- collapse-signal
  [element-id]
  (str "_collapsed_" (str/replace element-id #"-" "_")))


(defn collapsible
  "The attributes of the root element of a section, element-id, of owner, the list or plan
  like \"list-5\": declares its collapse signal, initially what this browser stored for it
  (see collapse.js), and adds the collapsed class while it's set. Collapsing is per-browser
  state that the server never sees."
  [owner element-id]
  (let [signal (collapse-signal element-id)]
    {:data-collapse-owner owner
     ;; Not an id, which would make the whole section one part to patch.
     :data-collapse-id element-id
     :data-signals__ifmissing (str "{" signal ": chequerCollapse.isCollapsed('" owner "', '" element-id "')}")
     :data-class:collapsed (str "$" signal)}))


(defn collapse-toggle
  "A button in the header of the section element-id of owner, holding the section's icon and
  title and, while it's collapsed, its task count, which may be a string like \"3/8\", that
  collapses or expands it and remembers that in this browser."
  [owner element-id icon title task-count]
  (let [signal (str "$" (collapse-signal element-id))]
    [:button.section-toggle {:type "button"
                             :data-attr:aria-expanded (str "String(!" signal ")")
                             :data-attr:title (str signal " ? 'Expand section' : 'Collapse section'")
                             :data-on:click (str signal " = !" signal "; "
                                                 "chequerCollapse.set('" owner "', '" element-id "', " signal ")")}
     [:span.chevron chevron-icon]
     (when icon [:span.icon icon])
     [:span.title title]
     [:span.count {:data-show signal :style "display: none"} (str "(" task-count ")")]]))


(defn unsectioned-id
  "The element id of the virtual section holding the unsectioned tasks of owner."
  [owner]
  (str owner "-tasks"))


(defn unsectioned-header
  "#<owner>-tasks-header: the label of the unsectioned tasks of owner, which collapses them
  like a section's title. They aren't a real section, so there's nothing to edit, move or
  delete."
  [owner task-count]
  (let [id (unsectioned-id owner)]
    [:header {:id (str id "-header")}
     [:h2 (collapse-toggle owner id nil "Tasks" task-count)]]))


(def ^:private collapse-all-icon
  (raw (str "<svg viewBox=\"0 0 24 24\" aria-hidden=\"true\">"
            "<path d=\"M7 4l5 5 5-5M7 20l5-5 5 5\"/></svg>")))


(def ^:private expand-all-icon
  (raw (str "<svg viewBox=\"0 0 24 24\" aria-hidden=\"true\">"
            "<path d=\"M7 9l5-5 5 5M7 15l5 5 5-5\"/></svg>")))


(defn- set-all-collapsed
  "The expression collapsing or expanding all the sections of owner and remembering that in
  this browser. Only one list or plan is on a page, so every collapse signal is one of its
  sections."
  [owner collapsed?]
  (str "@setAll(" collapsed? ", {include: /^_collapsed_/}); "
       "chequerCollapse.setAll('" owner "', " collapsed? ")"))


;; ## Header actions

(defn header-actions
  "The icon buttons in the header of owner, a list or plan like \"list-5\", that collapse and
  expand its sections and toggle signal to edit it, and its more-menu of items. On narrow
  screens the buttons fold into the menu, whose .folded items repeat them."
  [owner signal & items]
  (letfn [(folded
            [icon label click]
            (menu-button icon label (str click "; el.closest('details').open = false") {:class "folded"}))]
    (list [:span.header-actions
           (icon-button collapse-all-icon "Collapse sections" (set-all-collapsed owner true))
           (icon-button expand-all-icon "Expand sections" (set-all-collapsed owner false))
           (edit-icon-button signal)]
          (apply more-menu
                 (folded collapse-all-icon "Collapse sections" (set-all-collapsed owner true))
                 (folded expand-all-icon "Expand sections" (set-all-collapsed owner false))
                 (folded pencil-icon "Edit" (str "$" signal " = !$" signal))
                 items))))


(def prune-collapsed
  "A script, for the index pages, forgetting the collapsed sections of lists and plans this
  browser hasn't opened in 30 days."
  [:script "chequerCollapse.prune()"])


;; ## Expandable tasks

(def ^:private notes-icon
  (raw (str "<svg viewBox=\"0 0 24 24\" aria-hidden=\"true\">"
            "<path d=\"M6 3h9l4 4v14H6zM14 3v5h5M9 12h7M9 16h7\"/></svg>")))


(defn- expanded-expr
  "The expression that's true while the task element-id is the expanded one and isn't being
  edited with the edit form shown by edit-signal."
  [element-id edit-signal]
  (str "$_expandedTask === '" element-id "' && !$" edit-signal))


(defn expandable
  "The attributes of a task's root element, element-id: declares its edit-signal and the
  shared _expandedTask signal, holding the id of the one expanded task, adds the expanded
  class while it's that task, and collapses it on Escape."
  [element-id edit-signal]
  {:data-signals__ifmissing (str "{_expandedTask: '', " edit-signal ": false}")
   :data-class:expanded (expanded-expr element-id edit-signal)
   :data-on:keydown__window (escape-expr (expanded-expr element-id edit-signal)
                                         "$_expandedTask = ''")})


(defn expand-row-attrs
  "Attributes of a task's row that expand the task element-id on a click outside its
  controls and checkbox, or collapse it if it's already expanded."
  [element-id]
  {:data-on:click (str "evt.target.closest('.controls, .grip, input, a') || "
                       "($_expandedTask = $_expandedTask === '" element-id "' ? '' : '" element-id "')")})


(defn expand-title
  "A task's title as a button that toggles the expanded card (the click reaches the row),
  followed by a notes icon when the task has a description."
  [element-id title description?]
  (list [:button.title {:type "button"
                        :data-attr:aria-expanded (str "String($_expandedTask === '" element-id "')")}
         title]
        (when description?
          [:span.has-description {:title "Has a description"} notes-icon])))


(defn expanded-card
  "The full task info shown under the row while element-id is expanded: a grid of the
  labeled facts (pairs of label and content, nil content skipped) and the rendered
  description, if any."
  [element-id edit-signal facts description-html]
  [:div.task-card {:data-show (expanded-expr element-id edit-signal) :style "display: none"}
   (for [[label content] facts
         :when content]
     [:div.fact [:span.label label] [:span.value content]])
   (when description-html
     [:div.fact.description [:span.label "Description"] [:div.markdown (raw description-html)]])])


(defn move-buttons
  [path]
  (list [:button {:type "button" :title "Move up" :data-on:click (str "@post('" path "/move?dir=up')")} "↑"]
        [:button {:type "button" :title "Move down" :data-on:click (str "@post('" path "/move?dir=down')")} "↓"]))


;; ## Dragging tasks

(def ^:private grip-icon
  (raw (str "<svg viewBox=\"0 0 24 24\" aria-hidden=\"true\">"
            "<circle cx=\"9\" cy=\"6\" r=\"1.5\"/><circle cx=\"15\" cy=\"6\" r=\"1.5\"/>"
            "<circle cx=\"9\" cy=\"12\" r=\"1.5\"/><circle cx=\"15\" cy=\"12\" r=\"1.5\"/>"
            "<circle cx=\"9\" cy=\"18\" r=\"1.5\"/><circle cx=\"15\" cy=\"18\" r=\"1.5\"/></svg>")))


(defn task-list-attrs
  "The attributes of a list of tasks that public/js/drag.js lets tasks be dragged within and
  between: section-id is the section the list holds, nil for the unsectioned tasks."
  [section-id]
  {:data-task-list "" :data-section (str section-id)})


(defn draggable
  "The attributes of the root element of task id, at path, that send where drag.js dropped it
  to path's move route."
  [id path]
  {:data-task-id (str id)
   :data-on:task-drop (str "@post('" path "/move?section=' + evt.detail.section + '&before=' + evt.detail.before)")})


(def drag-grip
  "The handle a task is dragged by, or moved with the arrow keys once focused."
  [:button.grip {:type "button" :title "Drag to move" :aria-label "Move task (drag, or press the arrow keys)"}
   grip-icon])


;; ## Moving

(defn move
  "POST .../move?dir=up|down, moving with (move-fn tx user {:id :direction})."
  [req move-fn]
  (if-let [direction ({"up" :up "down" :down} (query-param req "dir"))]
    (mutate req nil (fn [tx user _] (move-fn tx user {:id (get-in req [:params :id]) :direction direction})))
    (text-response 400 "Bad request")))


(defn place
  "POST .../move?section=<id>&before=<id>, placing the task with (place-fn tx user {:id
  :section-id :before}); a blank section means unsectioned and a blank before means last."
  [req place-fn]
  (mutate req nil (fn [tx user _]
                    (place-fn tx user {:id (get-in req [:params :id])
                                       :section-id (parse-id (query-param req "section"))
                                       :before (parse-id (query-param req "before"))}))))
