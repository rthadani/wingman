(ns wingman.frontend.renderer
  (:require [clojure.string :as str]
            [hiccup2.core :as h])
  (:import (org.commonmark.ext.autolink AutolinkExtension)
           (org.commonmark.ext.gfm.strikethrough StrikethroughExtension)
           (org.commonmark.ext.gfm.tables TablesExtension)
           (org.commonmark.parser Parser)
           (org.commonmark.renderer.html HtmlRenderer)))

(defn- speaker-class
  [speaker]
  (if (= :interviewer speaker)
    "text-xs font-semibold text-indigo-700"
    "text-xs font-semibold text-emerald-700"))

(defn- session-item
  ([s] (session-item s nil))
  ([s active-id]
   (let [active? (= (:id s) active-id)
         base "px-4 py-2 cursor-pointer flex items-center justify-between group"
         classes (if active?
                   (str base " bg-slate-700 text-white")
                   (str base " hover:bg-slate-800"))]
     [:li {:class classes}
      [:a {:href (str "/session/" (:id s))
           :class "block flex-1 truncate"}
       (:title s)]
      [:button {:class "text-xs text-slate-500 hover:text-red-400 px-1 opacity-0 group-hover:opacity-100"
                :hx-delete (str "/api/session/" (:id s))
                :hx-target "closest li"
                :hx-swap "delete"
                :hx-confirm "Delete this session?"}
       "✕"]])))

(defn app-shell
  [sessions]
  (h/html
   [:html {:lang "en"}
    [:head
     [:meta {:charset "utf-8"}]
     [:title "Wingman Interview"]
     [:script {:src "https://unpkg.com/htmx.org@2.0.4"}]]
    [:body {:class "h-screen flex flex-col bg-slate-100 text-slate-800"}
     [:div {:class "flex flex-1 min-h-0"}
      [:aside {:id "sessions-sidebar"
               :class "w-[260px] flex-none bg-slate-900 text-slate-200 flex flex-col"
               :data-panel "sessions"}
       [:div {:class "px-4 py-3 text-sm font-semibold tracking-wide text-slate-100 border-b border-slate-700"} "Sessions"]
       [:nav {:class "flex-1 overflow-y-auto text-sm"}
        [:ul {:id "session-list"}
         (map session-item sessions)]]]
      [:main {:id "transcript-panel"
              :class "flex-1 min-w-0 flex flex-col bg-white"
              :data-panel "transcript"}
       [:div {:class "px-4 py-3 border-b border-slate-200 text-sm font-semibold"} "Transcript"]
       [:div {:class "flex-1 overflow-y-auto p-4 space-y-3"}]]
      [:aside {:id "assistant-panel"
               :class "w-[360px] flex-none bg-slate-50 border-l border-slate-200 flex flex-col"
               :data-panel "assistant"}
       [:div {:class "px-4 py-3 text-sm font-semibold border-b border-slate-200"} "Assistant"]
       [:div {:class "flex-1 overflow-y-auto p-4"}]]]]]))

(defn- delete-utterance-button
  [session-id id]
  [:button {:type "button"
            :class "text-xs text-slate-400 hover:text-red-500 ml-2 opacity-0 group-hover:opacity-100"
            :title "Delete entry and its answer"
            :hx-delete (str "/api/session/" session-id "/utterance/" id)
            :hx-confirm "Delete this entry and its answer?"
            :hx-target "closest .utterance-card"
            :hx-swap "delete"}
   "✕"])

(defn transcript-fragment
  [{:keys [session-id id speaker text timestamp]}]
  (h/html
   [:div {:class "utterance-card group max-w-2xl rounded-lg border border-slate-200 shadow-sm p-3"
          :data-utterance (some-> id str)}
    [:div {:class "flex items-baseline justify-between mb-1"}
     [:a {:class (str (speaker-class speaker) " hover:underline")
          :href (str "#answer-" id)
          :title "Jump to the answer"}
      (name speaker)]
     [:span {:class "text-xs text-slate-400"} timestamp (delete-utterance-button session-id id)]]
    [:p {:class "text-sm text-slate-700"} text]]))

(defn draft-fragment
  "The live text that has not been sent to the assistant yet, one block per
   speaker. Empty when there is none. min-words is the count at which it is sent."
  [drafts min-words]
  (h/html
   (for [{:keys [speaker text]} drafts
         :let [n (count (str/split (str/trim text) #"\s+"))]]
     [:div {:class "draft-block border-l-4 border-amber-400 bg-amber-50 px-4 py-2"}
      [:div {:class "flex items-center gap-2 text-xs mb-1"}
       [:span {:class "w-2 h-2 rounded-full bg-amber-500 animate-pulse"}]
       [:span {:class (speaker-class speaker)} (name speaker)]
       [:span {:class "text-amber-700 font-semibold uppercase tracking-wide"} "Live, not sent yet"]
       [:span {:class "flex-1"}]
       [:span {:class "text-amber-700 font-mono"} (str n " / " min-words " words")]]
      [:p {:class "text-sm text-slate-800"} text
       [:span {:class "animate-pulse text-amber-500"} " |"]]])))

(def ^:private markdown-extensions
  [(AutolinkExtension/create) (StrikethroughExtension/create) (TablesExtension/create)])

(def ^:private markdown-parser
  (.. (Parser/builder) (extensions markdown-extensions) (build)))

;; the reply is model output, so raw HTML and script URLs must not reach the page
(def ^:private markdown-renderer
  (.. (HtmlRenderer/builder)
      (extensions markdown-extensions)
      (escapeHtml true)
      (sanitizeUrls true)
      (build)))

(defn- markdown [text]
  (-> (.render ^HtmlRenderer markdown-renderer (.parse ^Parser markdown-parser (str text)))
      (str/replace #"(?s)<pre><code class=\"language-mermaid\">(.*?)</code></pre>"
                   "<div class=\"mermaid\">$1</div>")))

(defn covered-ids
  "The transcript ids answered by the reply to for-id: everything after the
   previously answered entry, up to and including for-id."
  [events for-id]
  (when for-id
    (let [prev (reduce max 0 (keep #(when (and (= :response (:type %))
                                               (some-> (:for %) (< for-id)))
                                      (:for %))
                                   events))]
      (keep #(when (and (= :transcript (:type %)) (:id %) (< prev (:id %)) (<= (:id %) for-id))
               (:id %))
            events))))

(defn- assistant-turn [text for-id covered]
  [:div {:class "assistant-turn" :id (some->> for-id (str "turn-"))}
   (for [id covered]
     [:span {:class "answer-anchor" :id (str "answer-" id)}])
   [:div {:class "assistant-rendered prose text-sm text-slate-700"} (h/raw (markdown text))]])

(defn response-fragment
  ([text done?] (response-fragment text done? nil nil))
  ([text done? for-id covered]
   (h/html
    (if done?
      (assistant-turn text for-id covered)
      [:p {:class "text-sm text-slate-700 leading-relaxed"} text]))))

(defn history-fragment
  ([event] (history-fragment event nil nil))
  ([event session-id events]
   (case (:type event)
     :transcript
     (transcript-fragment (assoc event :session-id session-id :timestamp (:ts event)))
     :response
     (h/html (assistant-turn (:text event) (:for event) (covered-ids events (:for event))))
     nil)))

(defn stream-done-fragment
  "Removes the streamed lines once the rendered reply replaces them."
  []
  (h/html [:div {:hx-swap-oob "delete:.assistant-stream"}]))

(defn turn-delete-fragment [id]
  (h/html [:div {:id (str "turn-" id) :hx-swap-oob "delete"}]))

(defn clear-fragment []
  (h/html
   (for [id ["transcript-list" "draft-block" "assistant-output"]]
     [:div {:id id :hx-swap-oob "innerHTML"}])))

(defn chat-form [session-id]
  (h/html
   [:form {:id "chat-form" :class "p-3 border-t border-slate-200 flex gap-2"
           :hx-post (str "/api/session/" session-id "/chat")
           :hx-target "this"
           :hx-swap "outerHTML"}
    [:input {:type "text" :id "chat-input" :name "message" :autocomplete "off"
             :class "flex-1 text-sm rounded border-slate-300" :placeholder "Type a message…"}]
    [:button {:type "submit" :class "text-xs bg-indigo-600 text-white px-3 rounded"} "Send"]]))

(defn- footer-button [attrs colour label]
  [:button (merge {:type "button"
                   :class (str "text-xs px-2 py-0.5 rounded " colour)}
                  attrs)
   label])

(def ^:private grey "bg-slate-700 hover:bg-slate-600")

(defn mute-button [muted?]
  (h/html
   (footer-button {:id "mute-toggle"
                   :hx-post (if muted? "/api/capture/unmute" "/api/capture/mute")
                   :hx-swap "outerHTML"}
                  (if muted? "bg-red-600" grey)
                  (if muted? "Unmute" "Mute"))))

(defn pause-button [kind paused?]
  (h/html
   (footer-button {:id (str "pause-" kind "-toggle")
                   :hx-post (str (if paused? "/api/resume/" "/api/pause/") kind)
                   :hx-swap "outerHTML"}
                  (if paused? "bg-amber-600" grey)
                  (str (if paused? "Resume " "Pause ") kind))))

(defn controls-fragment
  "Footer buttons. Without a session the session actions do nothing."
  [session-id paused]
  (let [post (fn [action attrs]
               (when session-id
                 (merge {:hx-post (str "/api/session/" session-id "/" action) :hx-swap "none"}
                        attrs)))]
    (h/html
     (mute-button false)
     (footer-button (merge {:id "flush-now"} (post "flush" nil))
                    "bg-emerald-700 hover:bg-emerald-600" "Flush now")
     (pause-button "voice" (:voice paused))
     (pause-button "text" (:text paused))
     (footer-button (merge {:id "clear-transcript"}
                           (post "clear" {:hx-confirm "Clear the transcript for this session?"}))
                    grey "Clear transcript")
     (footer-button {:id "edit-context" :popovertarget "context-editor"} grey "Edit context"))))

(defn- age-class [seconds]
  (cond (nil? seconds) "bg-slate-500"
        (<= seconds 10) "bg-emerald-500"
        (<= seconds 30) "bg-amber-500"
        :else "bg-rose-500"))

(defn- status-item [id dot label]
  [:span {:id id :class "text-xs text-slate-400 flex items-center gap-1"}
   [:span {:class (str "w-2 h-2 rounded-full " dot)}]
   [:span label]])

(defn status-fragment
  [{:keys [session last-clipboard last-audio last-turn turn-state now]}]
  (let [age (fn [ts] (when ts (Math/round (/ (- now ts) 1000.0))))
        seen (fn [id label ts]
               (let [s (age ts)]
                 (status-item id (age-class s) (str label " " (if s (str s "s ago") "—")))))
        turn (age last-turn)]
    (h/html
     (status-item "st-session" (if session "bg-emerald-500" "bg-slate-500")
                  (str "session " (if session (subs session 0 (min 8 (count session))) "none")))
     (seen "st-clip" "clip" last-clipboard)
     (seen "st-mic" "mic" (:candidate last-audio))
     (seen "st-call" "call" (:interviewer last-audio))
     (status-item "st-assistant"
                  (if (= :thinking turn-state) "bg-amber-500" (age-class turn))
                  (str "assistant " (name (or turn-state :idle)) (when turn (str " " turn "s ago")))))))

(defn device-options
  "Option elements for a device list. A selected device that is no longer listed
   is kept, so saving the form does not silently switch devices."
  [devices selected]
  (let [listed? (some #(= selected (:name %)) devices)
        devices (cond->> devices
                  (and (seq selected) (not listed?)) (cons {:name selected}))]
    (h/html
     (for [{:keys [name description]} devices]
       [:option {:value name :selected (= name selected)} (or description name)]))))

(defn session-list-fragment
  ([sessions] (session-list-fragment sessions nil))
  ([sessions active-id]
   (h/html
    [:ul {:id "session-list" :class "text-sm"}
     (map #(session-item % active-id) sessions)])))

(defn- context-value [v]
  (or v ""))

(defn session-header-fragment
  "One-line header showing company, role and topic, omitting blank values."
  [{:keys [company role topic]}]
  (let [parts (remove str/blank? [(context-value company) (context-value role) (context-value topic)])
        text (str/join " · " parts)]
    (h/html
     [:div {:id "session-header" :class "px-4 py-2 bg-slate-50 border-b border-slate-200 text-sm text-slate-700"}
      text])))

(defn context-editor-fragment
  "Form for editing role, topic, notes and audio devices after the session has started."
  [id {:keys [role topic notes mic-device interviewer-sink]} {:keys [inputs outputs mac]}]
  (h/html
   [:div {:id "context-editor" :popover "auto" :class "px-4 py-3 bg-white border border-slate-200"}
    [:form {:action (str "/api/session/" id "/context") :method "post" :class "space-y-3"}
     [:div
      [:label {:class "block text-sm font-medium"} "Role"]
      [:input {:type "text" :name "role" :value (context-value role)
               :class "w-full text-sm rounded border-slate-300 mt-1 px-2 py-1 border"}]]
     [:div
      [:label {:class "block text-sm font-medium"} "Topic"]
      [:input {:type "text" :name "topic" :value (context-value topic)
               :class "w-full text-sm rounded border-slate-300 mt-1 px-2 py-1 border"}]]
     [:div
      [:label {:class "block text-sm font-medium"} "Notes"]
      [:textarea {:name "notes" :rows 4
                  :class "w-full text-sm rounded border-slate-300 mt-1 px-2 py-1 border"}
       (context-value notes)]]
     [:div {:class "grid grid-cols-2 gap-3"}
      [:div
       [:label {:class "block text-sm font-medium"} "Microphone"]
       [:select {:name "mic-device" :id "select-mic-device"
                 :class "w-full text-sm rounded border-slate-300 mt-1 px-2 py-1 border"}
        (device-options inputs (or mic-device "default"))]]
      (when-not mac
        [:div {:class "interviewer-sink-wrap"}
         [:label {:class "block text-sm font-medium"} "Call audio output"]
         [:select {:name "interviewer-sink" :id "select-interviewer-sink"
                   :class "w-full text-sm rounded border-slate-300 mt-1 px-2 py-1 border"}
          [:option {:value ""} "Current"]
          (device-options outputs interviewer-sink)]])]
     [:p {:class "text-xs text-amber-600"}
      "Saving restarts the assistant's conversation memory from the next reply."]
     [:div {:class "flex gap-2"}
      [:button {:type "submit"
                :class "text-xs bg-indigo-600 text-white px-3 py-1.5 rounded hover:bg-indigo-500"}
       "Save"]
      [:button {:type "button" :popovertarget "context-editor" :popovertargetaction "hide"
                :class "text-xs bg-slate-200 text-slate-800 px-3 py-1.5 rounded hover:bg-slate-300"}
       "Cancel"]]]]))
