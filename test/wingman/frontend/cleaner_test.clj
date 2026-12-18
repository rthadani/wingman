(ns wingman.frontend.cleaner-test
  (:require [clojure.test :refer [deftest is]]
            [wingman.frontend.cleaner :as cleaner]))

(deftest sanitize-accepts-a-shorter-cleaned-line-test
  (is (= "tell me about a project"
         (cleaner/sanitize "um tell me about uh a project" "tell me about a project\n"))))

(deftest sanitize-rejects-blank-or-runaway-output-test
  (is (nil? (cleaner/sanitize "tell me" "")))
  (is (nil? (cleaner/sanitize "tell me about it"
                              "Sure, here is a long answer with far more words than the input ever had in it"))))
