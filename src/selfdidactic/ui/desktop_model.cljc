(ns selfdidactic.ui.desktop-model
  "Decisions for the desktop close and appearance bridge.")

(defn theme-choice [value]
  (if (#{"light" "dark"} value) value "system"))

(defn effective-theme [choice system-theme]
  (if (= "system" (theme-choice choice))
    (if (= "dark" system-theme) "dark" "light")
    choice))

(defn portal-theme [text]
  (case (second (re-find #"uint32\s+([012])" (or text "")))
    "1" "dark"
    "2" "light"
    nil))

(defn gnome-theme [text]
  (case text "'prefer-dark'" "dark" "'prefer-light'" "light" nil))

(defn close-problem [{:keys [saving? dirty? save-error]}]
  (cond
    saving? "The pipeline is being saved. Wait for it to finish before closing."
    save-error "The draft could not be saved. Fix the error before closing."
    dirty? "The draft has unsaved changes. Give it a valid name or discard it before closing."))

(defn recent-projects [paths]
  (vec (distinct (filter #(and (string? %) (not= "" %)) paths))))

(defn opened-project [paths root]
  (recent-projects (cons root paths)))

(defn startup-project
  "Choose from filesystem observations, without doing filesystem work."
  [current last-project]
  (cond
    (and (:root current) (:managed? current)) {:root (:root current)}
    (:root last-project) {:root (:root last-project)}
    (:error last-project) {:explanation (str "The last project is unavailable: " (:path last-project)
                                           "\n" (:error last-project))}
    :else {}))
