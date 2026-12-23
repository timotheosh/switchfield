(ns switchfield.ui.help)

;; Shared, passive documentation for the desktop and browser UI.
(def sections
  [["Getting started"
    "Use the ☰ Menu to move between pipelines and reusable resources. The current section is highlighted."
    "In the JavaFX app, choose Open project… at the top of the menu to switch projects. In headless mode, open the UI address provided by the server in your browser."
    "The header shows your checked-out branch. Work on a branch rather than a detached HEAD."]
   ["Pipelines"
    "Choose New pipeline to create a pipeline, or open an existing pipeline to inspect its steps and run results."
    "Pipeline edits are autosaved as a draft. Use Save to validate and apply the draft to the project. Cancel asks before discarding the draft."
    "Agent, prompt and skill changes are saved immediately as reusable definitions, even when made inside the pipeline editor."]
   ["Reusable resources"
    "Agents, Prompts, Skills and Harnesses manage definitions that can be shared across pipelines. Changes can affect every pipeline that uses them."
    "Raw EDN provides access to the underlying configuration. Review validation messages when editing it."]
   ["Runs and feedback"
    "Run results and logs are available from the pipeline view. While a run is in progress, editing is disabled."
    "Errors appear in the page. If the checked-out branch changes, the UI reloads the project data."]
   ["Appearance and keyboard"
    "Choose System, Light or Dark in the Theme selector. System follows your desktop or browser appearance preference."
    "Use Tab and Shift+Tab to move between controls, and Enter or Space to activate buttons. Open the menu with Enter or Space; Escape closes it."]])

(defn screen []
  [:article.help {:aria-labelledby "help-title"}
   [:h2#help-title "Help"]
   [:p.muted "A quick guide to switchfield — available in desktop and headless browser mode."]
   (for [[title & paragraphs] sections]
     ^{:key title}
     [:section
      [:h3 title]
      (for [paragraph paragraphs]
        ^{:key paragraph} [:p paragraph])])])
