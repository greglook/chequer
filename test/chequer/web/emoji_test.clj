(ns chequer.web.emoji-test
  (:require
    [chequer.data.plans :as plans]
    [chequer.web.emoji :as emoji]
    [clojure.java.io :as io]
    [clojure.test :refer [deftest is testing]]))


(def ^:private sample
  "# Version: 18.0
# group: Smileys & Emotion
# subgroup: face-smiling
😀\tgrinning face
😆\tgrinning squinting face\tlaugh | LOL | big grin
# group: Food & Drink
# subgroup: food-fruit
🍇\tgrapes
🍊\ttangerine
# subgroup: food-prepared
🍞\tbread
# group: Flags
# subgroup: country-flag
🇨🇮\tflag: Côte d’Ivoire
")


(defn- names
  [entries q]
  (mapv :name (emoji/search entries q 20)))


(deftest parse-reads-emoji-with-their-group-and-subgroup
  (let [[grinning :as entries] (emoji/parse sample)]
    (is (= 6 (count entries)))
    (is (= {:emoji "😀" :name "grinning face" :words ["grinning" "face"] :phrases [] :keywords []
            :tags ["smileys" "emotion" "face" "smiling"]}
           grinning))
    (is (= ["laugh" "lol" "big" "grin"] (:keywords (second entries))))
    (is (= ["flag" "côte" "d" "ivoire"] (:words (peek entries))))))


(deftest search-matches-word-prefixes
  (let [entries (emoji/parse sample)]
    (testing "a blank query lists the first ones in order"
      (is (= ["grinning face" "grinning squinting face"] (take 2 (names entries "  ")))))
    (testing "every term must start a word"
      (is (= ["grinning squinting face"] (names entries "squint gri")))
      (is (= [] (names entries "rinning"))))
    (testing "case and surrounding space don't matter"
      (is (= ["grapes"] (names entries " GRAPE "))))
    (testing "the group and subgroup match after the name"
      (is (= ["grapes" "tangerine" "bread"] (names entries "food")))
      (is (= ["grapes" "tangerine"] (names entries "fruit"))))
    (testing "a whole-name match ranks first, then one at the start of the name"
      (is (= ["grinning face" "grinning squinting face"] (names entries "grinning face")))
      (is (= ["grinning squinting face"] (names entries "grinning squinting face")))
      (is (= ["grinning squinting face" "grinning face"] (names entries "grinning s")))
      (is (= ["grinning face" "grinning squinting face"] (names entries "face grinning"))))
    (testing "the result is limited"
      (is (= 2 (count (emoji/search entries "f" 2)))))))


(deftest search-matches-keywords
  (let [entries (emoji/parse "# group: Travel & Places
🚃\trailway car\ttrain
🚗\tautomobile\tcar | driving
🥕\tcarrot\tvegetable
🎠\tcarousel horse\tcarnival
🏪\tcar\tshop
")]
    (testing "whole words come before prefixes, and the name before the keywords"
      (is (= ["car" "railway car" "automobile" "carrot" "carousel horse"] (names entries "car"))))
    (testing "terms can match the name and the keywords"
      (is (= ["railway car"] (names entries "train car"))))
    (testing "a keyword matches by its start"
      (is (= ["automobile"] (names entries "driv"))))
    (testing "an alias comes right after an exact name"
      (let [aliased (emoji/add-aliases entries (emoji/parse-aliases "# ours\n\n🚗\tCar | road trip\n"))]
        (is (= ["car" "automobile" "railway car"] (take 3 (names aliased "car"))))
        (is (= ["automobile"] (names aliased "road trip")))
        (is (= ["automobile"] (names aliased "trip")) "and its words are keywords")))))


(deftest the-bundled-set-is-searchable
  (is (= {:emoji "🍇" :name "grapes"} (first (emoji/search "grapes"))))
  (is (= 20 (count (emoji/search ""))))
  (is (<= (count (emoji/search "face")) 20))
  (is (= [] (emoji/search "zzzqqq"))))


(deftest every-bundled-emoji-is-a-valid-icon
  (let [entries (emoji/parse (slurp (io/resource "chequer/emoji.txt")))]
    (is (< 1500 (count entries)))
    (is (= [] (remove #(= {:value (:emoji %)} (#'plans/validate plans/Icon (:emoji %))) entries)))))


(deftest everyday-words-find-a-fitting-emoji
  (doseq [[q e] {"groceries" "🛒" "car" "🚗" "plane" "✈️" "trash" "🗑️" "todo" "✅" "idea" "💡"
                 "laundry" "🧺" "suitcase" "🧳" "vacation" "🏝️" "bills" "🧾"}]
    (is (= e (:emoji (first (emoji/search q)))) q)))


(deftest every-alias-is-for-a-bundled-emoji
  (let [bundled (into #{} (map :emoji) (emoji/parse (slurp (io/resource "chequer/emoji.txt"))))
        aliases (emoji/parse-aliases (slurp (io/resource "chequer/emoji-aliases.txt")))]
    (is (< 50 (count aliases)))
    (is (= [] (remove bundled (keys aliases))))))


(deftest suggest-ranks-matches-in-a-title
  (let [index (emoji/suggestion-index
                (emoji/add-aliases
                  (emoji/parse "# group: Things
🐕\tdog\tpet
👨‍🏭\tman factory worker\tdog
🌭\thot dog\tfrankfurter | sausage
🥛\tglass of milk\tdrink
🔴\tred circle\tgeometric
🦷\ttooth\tdentist
🇯🇴\tflag: Jordan\tflag
")
                  {"🦷" ["dentist"] "🐕" ["vet visit"]}))
        suggested (fn [title] (mapv :emoji (emoji/suggest index title 5)))
        confident (fn [title] (mapv :emoji (filter :confident? (emoji/suggest index title 5))))]
    (testing "names, aliases and the noun a name is about are confident matches"
      (is (= ["🐕" "🌭"] (confident "Walk the dogs!")) "in the plural too, and without the variants")
      (is (= ["🥛"] (confident "buy milk")))
      (is (= ["🐕"] (confident "Vet visit"))))
    (testing "the longest phrase wins, then the last"
      (is (= "🌭" (first (suggested "Hot dog"))))
      (is (= "🦷" (first (suggested "dog dentist"))))
      (is (= "🐕" (first (suggested "dentist for the dog")))))
    (testing "keywords, vague nouns and flags aren't"
      (is (= ["🌭"] (suggested "Sausage")))
      (is (= [] (confident "Sausage")))
      (is (= [] (suggested "Run in a circle")))
      (is (= ["🇯🇴"] (suggested "Call Jordan")))
      (is (= [] (confident "Call Jordan"))))
    (testing "only whole words match, and nothing matches nothing"
      (is (= [] (suggested "dogma")))
      (is (= [] (suggested "The 1 and only")))
      (is (= [] (suggested "")))
      (is (= [] (suggested nil))))
    (testing "the result is limited"
      (is (= 1 (count (emoji/suggest index "dog" 1)))))))


(deftest auto-icon-suits-everyday-titles
  (doseq [[title e] {"Buy groceries" "🛒" "Walk the dog" "🐕" "Call the dentist" "🦷" "Cookies" "🍪"
                     "Pay car insurance" "🛡️" "Book flights to Japan" "✈️" "Water bottle" "🚰"
                     "Miscellaneous" nil "Skin care" nil "Plan" nil "Before leaving" nil "" nil}]
    (is (= e (emoji/auto-icon title)) title)))
