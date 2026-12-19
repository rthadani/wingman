(ns wingman.frontend.handlers
  (:require [cheshire.core :as json]
            [clojure.core.async :as async]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [ring.middleware.multipart-params :as mp]
            [ring.middleware.multipart-params.byte-array :as ba]
            [wingman.capture.audio :as audio]
            [wingman.frontend.capture-control :as capture-control]
            [wingman.frontend.pipelines :as pipelines]
            [wingman.frontend.renderer :as renderer]
            [wingman.frontend.session :as session]
            [wingman.frontend.sse :as sse]
            [wingman.frontend.uploads :as uploads]
            [wingman.frontend.whisper :as whisper]
            [org.httpkit.server :as http-kit]))

(defn- app-html []
  (slurp (io/resource "public/app.html")))

(defn- new-html []
  (slurp (io/resource "public/new.html")))

(defn- known-session?
  [sys id]
  (and (string? id)
       (re-matches #"[a-zA-Z0-9-]+" id)
       (.exists (io/file (get-in sys [:config :sessions-dir]) (str id ".edn")))))

(defn- fill
  "Replaces each <!--KEY--> placeholder of a page template."
  [template values]
  (reduce-kv (fn [html k v] (str/replace html (str "<!--" (name k) "-->") (str v)))
             template
             values))

(defn- html-response [body]
  {:status 200
   :headers {"Content-Type" "text/html"
             "Cache-Control" "no-store, no-cache, must-revalidate"}
   :body body})

(defn- fragment-response [status body]
  {:status status
   :headers {"Content-Type" "text/html"}
   :body (str body)})

(defn- devices []
  {:inputs (into [{:name "default" :description "Default microphone"}]
                 (audio/list-devices))
   :outputs (or (capture-control/list-sinks) [])
   :mac (audio/mac?)})

(def ^:private sidebar-cookie "wingman-sidebar=1")

(defn- app-page [sys req values]
  (fill (app-html)
        (merge {:SIDEBAR_CHECKED (when (some-> (get-in req [:headers "cookie"])
                                               (str/includes? sidebar-cookie))
                                   " checked")
                :TRANSCRIPT ""
                :ASSISTANT ""
                :CONTEXT_HEADER ""
                :CONTEXT_EDITOR ""
                :SSE ""}
               values)))

(defn home-handler [{:keys [wingman.frontend/sys] :as req}]
  (html-response
   (app-page sys req {:CHAT_FORM (renderer/chat-form "NONE")
                      :CONTROLS (renderer/controls-fragment nil @(:paused sys))})))

(defn stylesheet-handler [_req]
  {:status 200
   :headers {"Content-Type" "text/css"
             "Cache-Control" "no-cache"}
   :body (slurp (io/resource "public/app.css"))})

(defn sidebar-handler [req]
  {:status 204
   :headers {"Set-Cookie" (str sidebar-cookie "; Path=/; SameSite=Lax; Max-Age="
                               (if (get-in req [:params "collapsed"]) 31536000 0))}})

(defn- normalize-attachments
  "Normalises multipart file parts to a seq of {:filename :bytes} maps.
   Empty file inputs (blank filename and zero bytes) are dropped.
   The filename is sanitised to basename-only display metadata."
  [parts]
  (let [parts (if (map? parts) [parts] parts)
        parts (filter map? parts)
        parts (remove #(and (str/blank? (:filename %))
                            (zero? (count (:bytes %))))
                      parts)]
    (mapv #(-> (select-keys % [:bytes])
               (assoc :filename (uploads/safe-original-name %)))
          parts)))

(defn- validate-create-session
  [params attachments story-banks]
  (let [company (some-> (get params "company") str str/trim)]
    (cond
      (str/blank? company)
      {:error "company is required"}

      (not (uploads/within-limits? attachments))
      {:error "attachment limits exceeded (max 10 files, 256 KB each, 1 MB total)"}

      (not (every? uploads/allowed-upload? attachments))
      {:error "only .md files are allowed for attachments"}

      (not (every? uploads/valid-utf8? attachments))
      {:error "attachment files must be valid UTF-8 without NUL bytes"}

      (not (uploads/within-limits? story-banks))
      {:error "story bank limits exceeded (max 10 files, 256 KB each, 1 MB total)"}

      (not (every? uploads/allowed-upload? story-banks))
      {:error "only .md files are allowed for story banks"}

      (not (every? uploads/valid-utf8? story-banks))
      {:error "story bank files must be valid UTF-8 without NUL bytes"}

      :else
      {:ok {:company company
            :role (get params "role")
            :topic (get params "topic")
            :notes (get params "notes")
            :attachments attachments
            :story-banks story-banks}})))

(defn session-create-handler* [{:keys [wingman.frontend/sys] :as req}]
  (let [params (:params req)
        attachments (normalize-attachments (get params "attachments"))
        story-banks (normalize-attachments (get params "story-banks"))
        validation (validate-create-session params attachments story-banks)
        mic-device (some-> (get params "mic-device") str str/trim not-empty)
        interviewer-sink (some-> (get params "interviewer-sink") str str/trim not-empty)]
    (if-let [err (:error validation)]
      {:status 400 :body err}
      (let [{:keys [company role topic notes attachments story-banks]} (:ok validation)
            sessions-dir (get-in sys [:config :sessions-dir])
            ev (session/create-session sessions-dir
                                       (cond-> {:company company
                                                :role role
                                                :topic topic
                                                :notes notes}
                                         mic-device (assoc :mic-device mic-device)
                                         interviewer-sink (assoc :interviewer-sink interviewer-sink))
                                       attachments
                                       story-banks)
            id (:id ev)]
        (when interviewer-sink
          (capture-control/update-loopback! interviewer-sink))
        (capture-control/start! (get-in sys [:config :capture-url]) id
                                (when mic-device {:mic-device mic-device}))
        (reset! (:active-session sys) id)
        {:status 303
         :headers {"Location" (str "/session/" id)}
         :body ""}))))

(def session-create-handler
  (mp/wrap-multipart-params
   session-create-handler*
   {:store (ba/byte-array-store)}))

(defn new-session-handler [_req]
  (let [{:keys [inputs outputs mac]} (devices)
        page (fill (new-html)
                   {:MIC_OPTIONS (renderer/device-options inputs "default")
                    :SINK_OPTIONS (renderer/device-options outputs nil)})]
    (html-response
     (cond-> page
       mac (str/replace #"(?s)<!--SINK_START-->.*<!--SINK_END-->" "")))))

(defn session-delete-handler [{:keys [wingman.frontend/sys] :as req}]
  (let [id (get-in req [:path-params :id])]
    (if-not (known-session? sys id)
      {:status 404 :body "unknown session"}
      (do
        (session/delete-session! (get-in sys [:config :sessions-dir]) id)
        (capture-control/stop! (get-in sys [:config :capture-url]))
        (reset! (:active-session sys) nil)
        (when-let [entry (get @(:chat-pipelines sys) id)]
          (async/close! (:ch entry))
          (swap! (:chat-pipelines sys) dissoc id))
        (when-let [entry (get @(:audio-pipelines sys) id)]
          (async/close! (:ch entry))
          (swap! (:audio-pipelines sys) dissoc id))
        {:status 200
         :body ""}))))

(defn session-clear-handler [{:keys [wingman.frontend/sys] :as req}]
  (let [id (get-in req [:path-params :id])]
    (if-not (known-session? sys id)
      {:status 404 :body "unknown session"}
      (try
        (binding [*out* *err*]
          (println "clear requested for session" id))
        (pipelines/clear-session! sys id)
        {:status 200 :body ""}
        (catch Exception e
          (binding [*out* *err*]
            (println "clear failed for session" id ":" (.getMessage e)))
          {:status 500 :body (.getMessage e)})))))

(defn utterance-delete-handler [{:keys [wingman.frontend/sys] :as req}]
  (let [id (get-in req [:path-params :id])
        uid (parse-long (get-in req [:path-params :uid] ""))]
    (cond
      (not (known-session? sys id)) {:status 404 :body "unknown session"}
      (nil? uid) {:status 400 :body "invalid utterance id"}
      :else (do (pipelines/delete-utterance! sys id uid)
                (fragment-response 200 (renderer/turn-delete-fragment uid))))))

(defn- trim-or-nil [s]
  (let [t (some-> s str str/trim)]
    (when-not (str/blank? t) t)))

(defn- validate-context-update [params]
  (let [role (some-> (get params "role") str str/trim)
        topic (some-> (get params "topic") str str/trim)
        notes (some-> (get params "notes") str str/trim)]
    (cond
      (> (count role) 500)
      {:error "role must be 500 characters or fewer"}

      (> (count topic) 500)
      {:error "topic must be 500 characters or fewer"}

      (> (count notes) 4000)
      {:error "notes must be 4000 characters or fewer"}

      :else
      {:ok {:role (trim-or-nil role)
            :topic (trim-or-nil topic)
            :notes (trim-or-nil notes)}})))

(defn session-context-handler [{:keys [wingman.frontend/sys] :as req}]
  (let [id (get-in req [:path-params :id])]
    (if-not (known-session? sys id)
      {:status 404 :body "unknown session"}
      (let [params (:params req)
            validation (validate-context-update params)
            mic-device (some-> (get params "mic-device") str str/trim not-empty)
            interviewer-sink (some-> (get params "interviewer-sink") str str/trim not-empty)]
        (if-let [err (:error validation)]
          {:status 400 :body err}
          (do
            (pipelines/update-context! sys id
                                       (cond-> (:ok validation)
                                         mic-device (assoc :mic-device mic-device)
                                         interviewer-sink (assoc :interviewer-sink interviewer-sink)))
            (when interviewer-sink
              (capture-control/update-loopback! interviewer-sink))
            (when (or mic-device interviewer-sink)
              (capture-control/stop-sync! (get-in sys [:config :capture-url]))
              (let [ctx (session/session-context (get-in sys [:config :sessions-dir]) id)]
                (capture-control/start! (get-in sys [:config :capture-url]) id
                                        (when (:mic-device ctx) {:mic-device (:mic-device ctx)}))))
            {:status 303
             :headers {"Location" (str "/session/" id)}
             :body ""}))))))

(defn capture-stop-handler [{:keys [wingman.frontend/sys]}]
  (capture-control/stop! (get-in sys [:config :capture-url]))
  {:status 202 :body "stopped"})

(defn capture-mute-handler [{:keys [wingman.frontend/sys]}]
  (capture-control/mute! (get-in sys [:config :capture-url]))
  (fragment-response 202 (renderer/mute-button true)))

(defn capture-unmute-handler [{:keys [wingman.frontend/sys]}]
  (capture-control/unmute! (get-in sys [:config :capture-url]))
  (fragment-response 202 (renderer/mute-button false)))

(defn- set-paused! [sys kind paused]
  (if (#{"voice" "text"} kind)
    (do (swap! (:paused sys) assoc (keyword kind) paused)
        (fragment-response 202 (renderer/pause-button kind paused)))
    {:status 400 :body "unknown kind"}))

(defn pause-handler [{:keys [wingman.frontend/sys] :as req}]
  (set-paused! sys (get-in req [:path-params :kind]) true))

(defn resume-handler [{:keys [wingman.frontend/sys] :as req}]
  (set-paused! sys (get-in req [:path-params :kind]) false))

(defn pause-status-handler [{:keys [wingman.frontend/sys]}]
  {:status 200
   :headers {"Content-Type" "application/json"}
   :body (json/generate-string @(:paused sys))})

(defn sessions-handler [{:keys [wingman.frontend/sys]}]
  (let [dir (get-in sys [:config :sessions-dir])
        ids (session/list-sessions dir)
        sessions (mapv (fn [id]
                         (let [ctx (session/session-context dir id)]
                           {:id id
                            :title (or (some-> (:company ctx) str str/trim not-empty) id)}))
                       ids)]
    {:status 200
     :headers {"Content-Type" "text/html"}
     :body (str (renderer/session-list-fragment sessions @(:active-session sys)))}))

(defn session-handler [{:keys [wingman.frontend/sys] :as req}]
  (let [id (get-in req [:path-params :id])]
    (if-not (known-session? sys id)
      {:status 404 :body "unknown session"}
      (let [dir (get-in sys [:config :sessions-dir])
            events (session/load-session dir id)
            history (fn [type]
                      (apply str (keep #(renderer/history-fragment % id events)
                                       (filter #(= type (:type %)) events))))
            ctx (session/session-context dir id)]
        (reset! (:active-session sys) id)
        (when-let [sink (:interviewer-sink ctx)]
          (capture-control/update-loopback! sink))
        (capture-control/start! (get-in sys [:config :capture-url]) id
                                (when-let [mic (:mic-device ctx)] {:mic-device mic}))
        (html-response
         (app-page sys req
                   {:SSE (str "hx-ext=\"sse\" sse-connect=\"/api/session/" id "/sse\"")
                    :CONTEXT_HEADER (renderer/session-header-fragment ctx)
                    :CONTEXT_EDITOR (renderer/context-editor-fragment id ctx (devices))
                    :TRANSCRIPT (history :transcript)
                    :ASSISTANT (history :response)
                    :CHAT_FORM (renderer/chat-form id)
                    :CONTROLS (renderer/controls-fragment id @(:paused sys))}))))))

(defn sse-handler [{:keys [wingman.frontend/sys] :as req}]
  (let [id (get-in req [:path-params :id])]
    (if-not (known-session? sys id)
      {:status 404 :body "unknown session"}
      (let [{:keys [body]} (http-kit/as-channel
                            req
                            {:on-receive (fn [_ch _msg])
                             :on-close   (fn [ch _status]
                                           (sse/unregister-client (:sse-registry sys) id ch))
                             :init       (fn [ch]
                                           (sse/register-client (:sse-registry sys) id ch)
                                           (sse/stream-headers! ch))})]
        {:status 200
         :headers {"Content-Type" "text/event-stream"
                   "Cache-Control" "no-cache"}
         :body body}))))

(defn audio-handler [{:keys [wingman.frontend/sys] :as req}]
  (let [id (get-in req [:path-params :id])]
    (if-not (known-session? sys id)
      {:status 404 :body "unknown session"}
      (let [ch (pipelines/ensure-audio-pipeline! sys id)
            ^java.io.InputStream body (:body req)]
        (when body
          (async/offer! ch {:speaker :candidate :bytes (.readAllBytes body)}))
        {:status 202 :body "accepted"}))))

(defn flush-handler [{:keys [wingman.frontend/sys] :as req}]
  (let [id (get-in req [:path-params :id])]
    (if-not (known-session? sys id)
      {:status 404 :body "unknown session"}
      (do (pipelines/flush-audio! sys id)
          {:status 202 :body "flushed"}))))

(defn chat-handler [{:keys [wingman.frontend/sys] :as req}]
  (let [id (get-in req [:path-params :id])]
    (if-not (known-session? sys id)
      {:status 404 :body "unknown session"}
      (let [msg (or (get-in req [:params "message"])
                    (try
                      (some-> (:body req) slurp (json/parse-string true) :message)
                      (catch Exception _ nil)))]
        (if (not (string? msg))
          {:status 400 :body "expected message"}
          (let [ch (pipelines/ensure-chat-pipeline! sys id)]
            (async/offer! ch {:source :chat :text msg})
            (fragment-response 202 (renderer/chat-form id))))))))

(defn handle-ws-frame [sys session-id message]
  (if (bytes? message)
    (let [^bytes b message
          n (alength b)
          speaker (if (and (pos? n) (= 1 (aget b 0))) :interviewer :candidate)
          pcm (if (pos? n) (java.util.Arrays/copyOfRange b 1 n) b)]
      (async/offer! (pipelines/ensure-audio-pipeline! sys session-id)
                    {:speaker speaker :bytes pcm}))
    (let [m (try (json/parse-string message true)
                 (catch Exception _ nil))]
      (when (and (map? m)
                 (= "clipboard.update" (:type m))
                 (string? (:payload m)))
        (swap! (:stats sys) assoc :last-clipboard (System/currentTimeMillis))
        (async/offer! (pipelines/ensure-chat-pipeline! sys session-id)
                      {:source :clipboard :text (:payload m)})))))

(defn status-handler [{:keys [wingman.frontend/sys]}]
  (let [stats @(:stats sys)]
    {:status 200
     :headers {"Content-Type" "application/json"}
     :body (json/generate-string
            {:session @(:active-session sys)
             :capture (dissoc (:capture stats) :muted?)
             :whisper (whisper/whisper-available? (get-in sys [:config :whisper-model]))
             :last_clipboard (:last-clipboard stats)
             :last_audio (:last-audio stats)
             :last_turn (:last-turn stats)
             :turn_state (:turn-state stats)
             :now (System/currentTimeMillis)})}))

(defn status-fragment-handler [{:keys [wingman.frontend/sys]}]
  (let [stats @(:stats sys)]
    (fragment-response 200 (renderer/status-fragment
                            (assoc stats
                                   :session @(:active-session sys)
                                   :now (System/currentTimeMillis))))))

(defn ws-handler [{:keys [wingman.frontend/sys] :as req}]
  (let [id (get-in req [:path-params :id])]
    (cond
      (not (known-session? sys id)) {:status 404 :body "unknown session"}
      (not (:websocket? req)) {:status 400 :body "websocket required"}
      :else (http-kit/as-channel req
                                 {:on-receive (fn [_ch msg]
                                                (handle-ws-frame sys id msg))}))))
