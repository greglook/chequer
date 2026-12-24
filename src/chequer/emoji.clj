(ns chequer.emoji
  "Searching the standard emoji set by name and keyword, for the icon picker, and suggesting
  emoji for a title. The set is read from resources/chequer/emoji.txt, which `bin/build update-emoji` generates from Unicode's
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
  (from the name), :phrases (its keywords), :keywords (their words) and :tags (from the group
  and subgroup)."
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
                                                  :phrases (phrases ks)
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


;; ## Suggestions

(def ^:private filler-words
  "Words of a title that say nothing about which emoji suits it."
  #{"a" "an" "the" "and" "or" "of" "for" "to" "in" "on" "at" "with" "from" "by" "up" "off" "out"
    "my" "our" "your" "his" "her" "their" "me" "us" "it" "is" "be" "this" "that" "not" "no"
    "new" "get" "buy" "make" "do" "go" "take" "set" "put" "pick" "find" "check" "open" "change" "one" "all"})


(def ^:private generic-nouns
  "Nouns many emoji names end in, which are too vague to stand for any one of them."
  #{"arrow" "arrows" "away" "button" "circle" "control" "decreasing" "diamond" "exchange" "face"
    "hand" "hands" "increasing" "left" "letters" "lowercase" "man" "mark" "men" "mode" "numbers"
    "people" "person" "piece" "right" "room" "sign" "square" "states" "struck" "symbol" "symbols"
    "together" "triangle" "type" "up" "uppercase" "woman" "women"})


(defn- stem
  "Word w without its plural ending. Only good for comparing with other stems."
  [w]
  (cond
    (str/ends-with? w "ies") (str (subs w 0 (- (count w) 3)) "i")
    (str/ends-with? w "ie") (subs w 0 (dec (count w)))
    (re-find #"[^aeiou]y$" w) (str (subs w 0 (dec (count w))) "i")
    (re-find #"(ch|sh|ss|x)es$" w) (subs w 0 (- (count w) 2))
    (re-find #"..[^siu]s$" w) (subs w 0 (dec (count w)))
    :else w))


(defn- phrase-key
  "What phrases are compared by: the stems of the words ws."
  [ws]
  (str/join " " (map stem ws)))


(defn- name-head
  "The noun a name is about, unless that's too vague: milk for glass of milk, or snowman for
  snowman without snow. nil when that's the whole name."
  [{ws :words}]
  (let [head (last (take-while (complement #{"with" "without" "in" "on"}) ws))]
    (when (and head (next ws) (not (generic-nouns head)))
      head)))


(defn- variant?
  "True for the man, woman and facing right variants of an emoji."
  [{e :emoji n :name}]
  (and (str/includes? e "\u200d")
       (some? (re-find #"^(man|woman|men|women) |: (man|woman|men|women)|facing right" n))))


(defn- suggestion-keys
  "The [phrase-key strength] pairs that suggest entry, 0 being the strongest: one of our
  aliases, the whole name, the noun it's about, then its other keywords. A flag is suggested
  only weakly, since many countries' names mean something else too."
  [{n :name ws :words :keys [aliases] ks :phrases :as entry}]
  (cond
    (str/starts-with? n "flag: ") [[(phrase-key (rest ws)) 3]]
    (str/starts-with? n "keycap: ") []
    :else (concat (map #(vector (phrase-key (words %)) 0) aliases)
                  [[(phrase-key ws) 1]]
                  (when-let [head (name-head entry)]
                    [[(phrase-key [head]) 2]])
                  (map #(vector (phrase-key (words %)) 3) ks))))


(defn suggestion-index
  "A map of phrase key to the [strength position emoji name] of each of entries it suggests."
  [entries]
  (reduce (fn add-key
            [index [k suggestion]]
            (update index k (fnil conj []) suggestion))
          {}
          (for [[i entry] (map-indexed vector entries)
                :when (not (variant? entry))
                [k strength] (suggestion-keys entry)
                :when (not (str/blank? k))]
            [k [strength i (:emoji entry) (:name entry)]])))


(def ^:private all-suggestions
  (delay (suggestion-index @all-emoji)))


(def ^:private max-phrase
  "The most words of a title looked up as one phrase."
  4)


(defn- title-phrases
  "The phrases of up to max-phrase words in title, as [phrase-key length end], where end is the
  position of its last word. A filler word alone isn't one, nor is a number."
  [title]
  (let [ws (words title)]
    (for [end (range (count ws))
          length (range 1 (inc (min max-phrase (inc end))))
          :let [phrase (subvec ws (- (inc end) length) (inc end))]
          :when (not-every? #(or (filler-words %) (re-matches #"\d+|." %)) phrase)]
      [(phrase-key phrase) length end])))


(defn suggest
  "Up to limit emoji, as {:emoji :name :confident?}, that suit title, best first. A confident
  one matches one of our aliases or its name, not just a keyword. Among those, the longest
  phrase wins and then the last, which tends to be what the title is about: the dentist in
  call the dentist."
  ([title limit] (suggest @all-suggestions title limit))
  ([index title limit]
   (let [matches (for [[k length end] (title-phrases (or title ""))
                       [strength i e n] (get index k)]
                   [[(max 0 (dec strength)) (- length) (- end) strength i]
                    {:emoji e :name n :confident? (< strength 3)}])
         best-of-each (reduce (fn keep-best
                                [acc [rank-key {e :emoji} :as match]]
                                (let [[other] (get acc e)]
                                  (if (and other (neg? (compare other rank-key)))
                                    acc
                                    (assoc acc e match))))
                              {}
                              matches)]
     (into [] (comp (map second) (take limit)) (sort-by first (vals best-of-each))))))


(defn auto-icon
  "The emoji to give something with title when nobody chose one, or nil when none surely suits it."
  [title]
  (let [[best] (suggest title 1)]
    (when (:confident? best)
      (:emoji best))))
