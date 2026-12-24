(ns chequer.emoji
  "Searching the standard emoji set by name and keyword, for the icon picker. The set is read
  from resources/chequer/emoji.txt, which `bin/build update-emoji` generates from Unicode's
  data, and our own additional keywords from resources/chequer/emoji-aliases.txt."
  (:require
    [clojure.java.io :as io]
    [clojure.string :as str]))


(defn- words
  "The lower-case words of s, split on spaces and punctuation."
  [s]
  (into [] (remove str/blank?) (str/split (str/lower-case s) #"[\s:,.!()&’'“”-]+")))


(defn- phrases
  "The lower-case phrases of s, a list separated by |."
  [s]
  (into []
        (comp (map str/trim) (remove str/blank?))
        (str/split (str/lower-case (or s "")) #"\|")))


(defn parse
  "The emoji in text (the format of emoji.txt) in order, as maps of :emoji, :name, :words
  (from the name), :keywords (the words of its keywords) and :tags (from the group and
  subgroup)."
  [text]
  (loop [lines (str/split-lines text)
         group nil
         subgroup nil
         acc []]
    (if-let [[line & more] (seq lines)]
      (if-let [[_ g] (re-matches #"# group: (.*)" line)]
        (recur more g subgroup acc)
        (if-let [[_ sg] (re-matches #"# subgroup: (.*)" line)]
          (recur more group sg acc)
          (if-let [[_ e n ks] (re-matches #"([^\t#]+)\t([^\t]+)(?:\t(.+))?" line)]
            (recur more group subgroup (conj acc {:emoji e
                                                  :name n
                                                  :words (words n)
                                                  :keywords (into [] (mapcat words) (phrases ks))
                                                  :tags (into (words (or group "")) (words (or subgroup "")))}))
            (recur more group subgroup acc))))
      acc)))


(defn parse-aliases
  "The aliases in text (the format of emoji-aliases.txt) as a map of emoji to phrases."
  [text]
  (into {}
        (keep (fn parse-line
                [line]
                (when-let [[_ e ks] (re-matches #"([^\t#]+)\t(.+)" line)]
                  [e (phrases ks)])))
        (str/split-lines text)))


(defn add-aliases
  "Entries with the phrases aliases has for each as its :aliases, and their words among its
  :keywords."
  [entries aliases]
  (mapv (fn add-entry-aliases
          [entry]
          (if-let [as (get aliases (:emoji entry))]
            (-> entry
                (assoc :aliases as)
                (update :keywords into (mapcat words) as))
            entry))
        entries))


(def ^:private all-emoji
  (delay (add-aliases (parse (slurp (io/resource "chequer/emoji.txt")))
                      (parse-aliases (slurp (io/resource "chequer/emoji-aliases.txt"))))))


(defn- includes-all?
  "True when every term is one of ws."
  [terms ws]
  (every? (fn [t] (some #(= t %) ws)) terms))


(defn- prefixes-all?
  "True when every term is a prefix of one of ws."
  [terms ws]
  (every? (fn [t] (some #(str/starts-with? % t) ws)) terms))


(defn- rank
  "How well entry matches query q (lower-cased and trimmed) split into terms, lower being
  better, or nil when it doesn't match. The whole name or one of our aliases is best. Then
  whole words come before the starts of words, so that car finds cars before a carrot, and
  within each, the name before the keywords, before the group and subgroup."
  [q terms {n :name :keys [aliases keywords tags] ws :words}]
  (let [n (str/lower-case n)]
    (cond
      (= n q) 0
      (some #(= q %) aliases) 1
      (includes-all? terms ws) 2
      (includes-all? terms (into ws keywords)) 3
      (str/starts-with? n q) 4
      (prefixes-all? terms ws) 5
      (prefixes-all? terms (into ws keywords)) 6
      (prefixes-all? terms (-> ws (into keywords) (into tags))) 7)))


(defn search
  "Up to limit emoji, as {:emoji :name}, matching query, best first and otherwise in the
  standard order. A blank query matches the first ones."
  ([query] (search query 20))
  ([query limit] (search @all-emoji query limit))
  ([entries query limit]
   (let [q (str/trim (str/lower-case (or query "")))
         terms (words q)
         matches (if (empty? terms)
                   entries
                   (->> entries
                        (keep-indexed (fn [i e] (when-let [r (rank q terms e)] [r i e])))
                        (sort-by (juxt first second))
                        (map peek)))]
     (mapv #(select-keys % [:emoji :name]) (take limit matches)))))
