(ns wingman.frontend.pipelines
  (:require [clojure.core.async :as async]
            [clojure.string :as str]
            [hiccup2.core :as h]
            [wingman.frontend.agent :as agent]
            [wingman.frontend.audio-filter :as audio-filter]
            [wingman.frontend.cleaner :as cleaner]
            [wingman.frontend.loop :as agent-loop]
            [wingman.frontend.renderer :as renderer]
            [wingman.frontend.session :as session]
            [wingman.frontend.sse :as sse]
            [wingman.frontend.whisper :as whisper])
  (:import (java.time Instant)))

(def ^:private history-window 20)


(def ^:private last-audio-turn (atom {}))

(declare ensure-chat-pipeline! ensure-audio-pipeline!)

(defn- meaningful-speech?
  "Returns true when the transcription contains real speech.
   Strips non-speech markers such as [BLANK_AUDIO] or (wind blowing)."
  [text]
  (let [clean (-> text
                  (str/replace #"\[[^\]]*\]" "")
                  (str/replace #"\([^)]*\)" "")
                  str/trim)]
    (and (>= (count clean) 2)
         (boolean (re-find #"[\p{L}\p{N}]" clean)))))

(defn- paused? [sys kind] (get @(:paused sys) kind false))

(defn- session-lock
  [sys session-id]
  (let [store (:session-store sys)]
    (or (get @store session-id)
        (let [o (Object.)]
          (swap! store (fn [m] (if (contains? m session-id) m (assoc m session-id o))))
          (get @store session-id)))))

(defn- ensure-pipeline!
  [pipelines-atom session-id buffer-size entry-from-ch start-consumer!]
  (or (some-> (get @pipelines-atom session-id) :ch)
      (let [ch (async/chan (async/dropping-buffer buffer-size))
            [_ m] (swap-vals! pipelines-atom
                              (fn [m] (if (contains? m session-id) m (assoc m session-id (entry-from-ch ch)))))
            entry (get m session-id)]
        (if (identical? ch (:ch entry))
          (do (start-consumer! entry) ch)
          (do (async/close! ch) (:ch entry))))))

(defn- append-transcript!
  [sys session-id text speaker]
  #_{:clj-kondo/ignore [:locking-suspicious-lock]}
  (locking (session-lock sys session-id)
    (let [cfg (:config sys)
          events (session/load-session (:sessions-dir cfg) session-id)
          ;; max rather than count so ids stay unique after an utterance is deleted
          n (inc (reduce max 0 (keep #(when (= :transcript (:type %)) (:id %)) events)))
          ev {:type :transcript :speaker speaker :text text :ts (str (Instant/now)) :id n}]
      (session/append-event (:sessions-dir cfg) session-id ev)
      ev)))

(defn- word-count [text]
  (count (str/split (str/trim text) #"\s+")))

(def ^:private draft-ids (atom 0))

(defn- draft-text
  "The draft as shown. Fragments the cleaner has already rewritten are replaced by
   its text, and newer fragments follow raw until the next pass."
  [{:keys [frags clean]}]
  (audio-filter/join-fragments
   (if clean (cons (:text clean) (drop (:n clean) frags)) frags)))

(defn- fully-clean? [{:keys [frags clean]}]
  (boolean (and clean (= (:n clean) (count frags)))))

(defn- broadcast-drafts!
  [sys session-id drafts]
  (sse/broadcast (:sse-registry sys) session-id "draft"
                 (str (renderer/draft-fragment
                       (mapv (fn [[speaker d]] {:speaker speaker :text (draft-text d)}) drafts)
                       (:audio-min-words (:config sys) 1)))))

(defn- commit-draft!
  "Moves one speaker's draft into the transcript as a single entry. When the
   cleaner is on and the draft is not fully cleaned, waits a few seconds for a
   final pass so the assistant gets cleaned text."
  [sys session-id drafts speaker cl]
  (let [d (get @drafts speaker)
        text (or (when (and cl (not (fully-clean? d)))
                   (deref (future (cleaner/clean! (:cleaner cl) (draft-text d))) 5000 nil))
                 (draft-text d))
        ev (append-transcript! sys session-id text speaker)]
    (swap! drafts dissoc speaker)
    (sse/broadcast (:sse-registry sys) session-id "transcript"
                   (str (renderer/transcript-fragment
                         {:session-id session-id :id (:id ev) :speaker speaker :text text
                          :timestamp (:ts ev)})))
    (broadcast-drafts! sys session-id @drafts)
    ev))

(defn- offer-turn!
  [sys session-id ev]
  (async/offer! (ensure-chat-pipeline! sys session-id)
                {:source :audio :speaker (:speaker ev) :text (:text ev) :id (:id ev)
                 :pre-appended? true}))

(defn- commit-all!
  [sys session-id drafts cl]
  (let [evs (mapv #(commit-draft! sys session-id drafts % cl) (keys @drafts))]
    (when (seq evs)
      (offer-turn! sys session-id (last evs)))))

(defn- handle-audio!
  "Transcribes one buffer and adds it to that speaker's draft, which is shown live
   and re-cleaned as fragments arrive. The draft only becomes a transcript entry,
   and reaches the agent, once it has :audio-min-words words or on a flush.
   drafts is an atom of speaker to {:id :frags :clean}. cl is the cleaner state or
   nil, and each new fragment asks it for a fresh pass over that speaker's draft."
  [sys session-id speaker bytes drafts cl]
  (try
    (let [cfg (:config sys)
          min-db (:min-audio-dbfs cfg -35.0)
          min-bytes 3200]
      (if (and (>= (count bytes) min-bytes)
               (audio-filter/loud-enough? bytes min-db))
        (when (whisper/whisper-available? (:whisper-model cfg))
          (let [t (audio-filter/strip-annotations
                   (str/replace (:text (whisper/transcribe-pcm bytes)) "\n" " "))]
            (binding [*out* *err*]
              (println "transcribed" speaker (count t) "chars"))
            (cond
              (not (meaningful-speech? t))
              (binding [*out* *err*]
                (println "audio-drop" speaker "no-speech" t))

              (audio-filter/hallucinated-text? t)
              (binding [*out* *err*]
                (println "audio-drop" speaker "hallucination" t))

              :else
              (let [id (swap! draft-ids inc)
                    d (get (swap! drafts update speaker
                                  #(update (or % {:id id :frags []}) :frags conj t))
                           speaker)]
                (broadcast-drafts! sys session-id @drafts)
                (when cl (async/offer! (:requests cl) speaker))
                (when (>= (word-count (draft-text d)) (:audio-min-words cfg 1))
                  (offer-turn! sys session-id (commit-draft! sys session-id drafts speaker cl)))))))
        (binding [*out* *err*]
          (println "audio-drop" speaker "quiet-or-short" (audio-filter/dbfs bytes) (count bytes) "bytes"))))
    (catch Exception e
      (binding [*out* *err*]
        (println "audio chunk failed:" (.getMessage e))))))

(defn- concat-bytes ^bytes [chunks]
  (let [bb (java.nio.ByteBuffer/allocate (reduce + 0 (map alength chunks)))]
    (doseq [^bytes c chunks] (.put bb c))
    (.array bb)))

;; 16 kHz mono PCM16, kept under whisper's 30 second window
(def ^:private max-merged-bytes (* 25 32000))

(defn flush-audio!
  "Transcribes any audio still being merged and runs the agent on the transcript."
  [sys session-id]
  (async/offer! (ensure-audio-pipeline! sys session-id) {:flush? true}))

(defn- clean-draft!
  "One cleaner pass over a speaker's current draft. A result is dropped when the
   draft was committed meanwhile or a later pass already covers more fragments."
  [sys session-id drafts cl speaker]
  (when-let [d (get @drafts speaker)]
    (when-not (fully-clean? d)
      (let [cnt (count (:frags d))]
        (when-let [out (cleaner/clean! (:cleaner cl) (draft-text d))]
          (swap! drafts
                 (fn [m]
                   (let [cur (get m speaker)]
                     (if (and (= (:id d) (:id cur))
                              (> cnt (get-in cur [:clean :n] 0)))
                       (assoc-in m [speaker :clean] {:n cnt :text out})
                       m))))
          (broadcast-drafts! sys session-id @drafts))))))

(defn- start-cleaner!
  "Starts the background cleaning loop. Requests are speaker keys. Only the
   newest few are kept so a slow model never builds a backlog."
  [sys session-id drafts]
  (let [cfg (:config sys)
        cl {:cleaner (cleaner/make {:provider (:provider cfg) :model (:model cfg)
                                    :pi-bin (:pi-bin cfg)})
            :requests (async/chan (async/sliding-buffer 4))}]
    (async/thread
      (loop []
        (when-let [speaker (async/<!! (:requests cl))]
          (try
            (clean-draft! sys session-id drafts cl speaker)
            (catch Exception e
              (binding [*out* *err*]
                (println "clean pass failed:" (.getMessage e)))))
          (recur))))
    cl))

(defn- start-audio-consumer!
  "Chunks from the capture client are about a second long. Consecutive chunks
   from one speaker are joined into a single buffer and transcribed together
   once that speaker has been quiet for :audio-merge-ms, so whisper sees whole
   sentences. Each transcribed piece goes into a per-speaker draft that is
   re-cleaned and shown live. A {:flush? true} message transcribes what is pending,
   commits every draft and runs the agent."
  [sys session-id ch]
  (async/thread
    (let [merge-ms (:audio-merge-ms (:config sys) 0)
          drafts (atom (array-map))
          cl (when (get-in sys [:config :clean-transcript])
               (start-cleaner! sys session-id drafts))
          flush! (fn [{:keys [speaker chunks]}]
                   (when speaker
                     (handle-audio! sys session-id speaker (concat-bytes chunks) drafts cl)))]
     (try
      (loop [pending nil]
        (let [[v port] (if pending
                         (async/alts!! [ch (async/timeout merge-ms)])
                         [(async/<!! ch) ch])]
          (cond
            (and (nil? v) (identical? port ch)) (flush! pending)
            (nil? v) (do (flush! pending) (recur nil))
            (:flush? v) (do (flush! pending)
                            (commit-all! sys session-id drafts cl)
                            (recur nil))
            :else
            (let [{:keys [speaker bytes]} v]
              (swap! (:stats sys) assoc-in [:last-audio speaker] (System/currentTimeMillis))
              (binding [*out* *err*]
                (println "audio-chunk rx" speaker (count bytes) (audio-filter/dbfs bytes)))
              (if (paused? sys :voice)
                (recur pending)
                (let [same? (= speaker (:speaker pending))
                      _ (when-not same? (flush! pending))
                      chunks (conj (if same? (:chunks pending) []) bytes)]
                  (if (or (zero? merge-ms)
                          (>= (reduce + 0 (map alength chunks)) max-merged-bytes))
                    (do (flush! {:speaker speaker :chunks chunks}) (recur nil))
                    (recur {:speaker speaker :chunks chunks}))))))))
      (finally
        (when cl
          (async/close! (:requests cl))
          (cleaner/close! (:cleaner cl))))))))

(defn ensure-audio-pipeline!
  [sys session-id]
  (ensure-pipeline! (:audio-pipelines sys) session-id 32
                    (fn [ch] {:ch ch})
                    #(start-audio-consumer! sys session-id (:ch %))))

(defn- append-response!
  [sys session-id text for-id]
  #_{:clj-kondo/ignore [:locking-suspicious-lock]}
  (locking (session-lock sys session-id)
    (let [dir (get-in sys [:config :sessions-dir])]
      ;; the utterance may have been deleted while the reply was generating
      (when (some #(and (= :transcript (:type %)) (= for-id (:id %)))
                  (session/load-session dir session-id))
        (session/append-event dir session-id
                              {:type :response :text text :for for-id :ts (str (Instant/now))})
        true))))

(defn- session-history
  [sys session-id]
  (->> (session/load-session (get-in sys [:config :sessions-dir]) session-id)
       (filter #(#{:transcript :response} (:type %)))
       (take-last history-window)
       (mapv (fn [ev]
               {:speaker (case (:type ev)
                           :transcript (if (= :interviewer (:speaker ev)) "Interviewer" "Candidate")
                           :response "Assistant")
                :text (:text ev)}))))

(defn- chat-prompt
  [sys session-id ctx]
  (let [{:keys [company role topic]} ctx
        topic-str (str (or company "")
                       (when (and (seq company) (seq topic)) " — ")
                       (or topic ""))]
    (agent/format-context {:role (or role "")
                           :topic topic-str
                           :history (session-history sys session-id)})))

(defn- run-chat-turn
  [sys session session-id msg ctx]
  (swap! (:stats sys) assoc :turn-state :thinking)
  (try
    (let [{:keys [text source speaker pre-appended?] msg-id :id} (if (map? msg) msg {:text msg :source :chat})
          speaker (or speaker (if (= :clipboard source) :interviewer :candidate))
          ev (when-not pre-appended? (append-transcript! sys session-id text speaker))
          line-ch (async/chan (async/dropping-buffer 256))
          watcher (async/go-loop []
                    (when-let [line (async/<! line-ch)]
                      (sse/broadcast (:sse-registry sys) session-id "assistant"
                                     (str (h/html [:span {:class "block text-sm text-slate-700 assistant-stream"} line])))
                      (recur)))
          result (try
                  (when-not pre-appended?
                    (sse/broadcast (:sse-registry sys) session-id "transcript"
                                   (str (renderer/transcript-fragment
                                         {:session-id session-id :id (:id ev) :speaker speaker :text text
                                          :timestamp (:ts ev)}))))
                  (agent-loop/run-turn! session (chat-prompt sys session-id ctx) line-ch)
                  (finally
                    (async/close! line-ch)
                    (async/<!! watcher)))]
      (when-not (or (:skip? result) (:closed? result))
        (let [response-text (str (:text result))]
          (let [for-id (or msg-id (:id ev))]
            (when (append-response! sys session-id response-text for-id)
              (sse/broadcast (:sse-registry sys) session-id "assistant"
                             (str (renderer/response-fragment
                                   response-text true for-id
                                   (renderer/covered-ids
                                    (session/load-session (get-in sys [:config :sessions-dir]) session-id)
                                    for-id))
                                  (renderer/stream-done-fragment)))))))
      result)
    (finally
      (swap! (:stats sys) assoc :turn-state :idle :last-turn (System/currentTimeMillis)))))

(defn- start-chat-consumer!
  [sys session-id ch clear-ch]
  (async/thread
    (let [cfg (:config sys)
          sessions-dir (get-in sys [:config :sessions-dir])
          ctx (session/session-context sessions-dir session-id)
          ctx-md (session/context-markdown sessions-dir session-id ctx)
          start-session-or-nil (fn [md]
                                 (try
                                   (agent-loop/start-session!
                                    {:tools-dir (:tools-dir cfg)
                                     :provider (:provider cfg)
                                     :model (:model cfg)
                                     :name session-id
                                     :pi-bin (:pi-bin cfg)
                                     :context md})
                                   (catch Exception e
                                     (binding [*out* *err*]
                                       (println "rpc session start failed:" (.getMessage e)))
                                     nil)))
          session (atom (start-session-or-nil ctx-md))]
      (try
        (loop [ctx ctx ctx-md ctx-md]
          (let [[msg port] (async/alts!! [clear-ch ch] :priority true)]
            (cond
              (nil? msg) nil
              (identical? port clear-ch)
              (do
                (binding [*out* *err*]
                  (println "consumer clearing session" session-id))
                (agent-loop/close-session! @session)
                (reset! session nil)
                (if (= :clear msg)
                  (do
                    ;; drop chat messages queued before the clear
                    (loop [] (when (async/poll! ch) (recur)))
                    (locking (session-lock sys session-id)
                      (session/clear-transcript! sessions-dir session-id))
                    (sse/broadcast (:sse-registry sys) session-id "clear" (str (renderer/clear-fragment)))
                    (recur ctx ctx-md))
                  ;; :context - refresh context without clearing transcript
                  (let [fresh-ctx (session/session-context sessions-dir session-id)
                        fresh-md (session/context-markdown sessions-dir session-id fresh-ctx)]
                    (recur fresh-ctx fresh-md))))
              :else
              (do
                (when-not (or (paused? sys :text)
                              (get-in sys [:config :disable-ai]))
                  (try
                    (when-not @session (reset! session (start-session-or-nil ctx-md)))
                    (when @session
                      (let [r (run-chat-turn sys @session session-id msg ctx)]
                        ;; Past the limit, start fresh. Each prompt already carries the
                        ;; recent transcript, so only older pi history is dropped.
                        (when (or (:timeout? r) (:closed? r)
                                  (> (or (:context-tokens r) 0) (:context-token-limit cfg 150000)))
                          (binding [*out* *err*]
                            (println "restarting pi session" session-id "context-tokens" (:context-tokens r)))
                          (agent-loop/close-session! @session)
                          (reset! session nil))))
                    (catch Exception e
                      (agent-loop/close-session! @session)
                      (reset! session nil)
                      (binding [*out* *err*]
                        (println "agent turn failed:" (.getMessage e))))))
                (recur ctx ctx-md)))))
        (finally
          (agent-loop/close-session! @session))))))

(defn update-context!
  "Updates the persisted session context and refreshes the assistant's memory
   from the next turn. The transcript is preserved."
  [sys session-id ctx-data]
  (locking (session-lock sys session-id)
    (session/update-session-context! (get-in sys [:config :sessions-dir]) session-id ctx-data))
  (if-let [entry (get @(:chat-pipelines sys) session-id)]
    (async/offer! (:clear entry) :context)
    (binding [*out* *err*]
      (println "context update for session" session-id "without pipeline"))))

(defn delete-utterance!
  [sys session-id utterance-id]
  (locking (session-lock sys session-id)
    (session/delete-utterance! (get-in sys [:config :sessions-dir]) session-id utterance-id)))

(defn clear-session!
  "Resets a session in place: clears its transcript events, closes the active pi
   conversation so the next turn starts fresh, and broadcasts a clear event. A
   clear requested while a reply is in flight is queued on the pipeline's clear
   channel and applied once that reply finishes, discarding the chat messages
   that were queued before it."
  [sys session-id]
  (swap! last-audio-turn dissoc session-id)
  (swap! (:stats sys) assoc :turn-state :idle :last-turn nil)
  (if-let [entry (get @(:chat-pipelines sys) session-id)]
    (async/offer! (:clear entry) :clear)
    (locking (session-lock sys session-id)
      (binding [*out* *err*]
        (println "clearing session" session-id "without pipeline"))
      (session/clear-transcript! (get-in sys [:config :sessions-dir]) session-id)
      (sse/broadcast (:sse-registry sys) session-id "clear" (str (renderer/clear-fragment))))))

(defn ensure-chat-pipeline!
  [sys session-id]
  (ensure-pipeline! (:chat-pipelines sys) session-id 8
                    (fn [ch] {:ch ch :clear (async/chan (async/sliding-buffer 1))})
                    #(start-chat-consumer! sys session-id (:ch %) (:clear %))))
