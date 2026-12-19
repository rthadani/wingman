(ns wingman.frontend.handlers-test
  (:require [cheshire.core :as json]
            [clojure.core.async :as async]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [wingman.frontend.capture-control :as capture-control]
            [wingman.frontend.handlers :as handlers]
            [wingman.frontend.loop :as agent-loop]
            [wingman.frontend.pipelines :as pipelines]
            [wingman.frontend.session :as session]
            [wingman.frontend.sse :as sse]
            [wingman.frontend.system :as system]
            [wingman.frontend.whisper :as whisper]
            [org.httpkit.client :as http]))

(defn- free-port []
  (with-open [sock (java.net.ServerSocket. 0)]
    (.getLocalPort sock)))

(defn- temp-dir []
  (str (java.nio.file.Files/createTempDirectory
        "interview-handlers"
        (make-array java.nio.file.attribute.FileAttribute 0))))

(defn- delete-recursively! [dir]
  (run! #(io/delete-file % true) (reverse (file-seq (io/file dir)))))

(defn- body-str [res]
  (let [b (:body res)]
    (if (string? b) b (str b))))

(defn- section-between
  "Text of body after `start` and before the next `end`; nil when a marker is missing."
  [body start end]
  (when-let [from (str/index-of body start)]
    (let [begin (+ from (count start))]
      (when-let [to (str/index-of body end begin)]
        (subs body begin to)))))

(defn- occurrences [text s]
  (count (re-seq (re-pattern (java.util.regex.Pattern/quote s)) text)))

(deftest session-create-triggers-capture-test
  (let [calls (atom [])
        created (atom nil)]
    (with-redefs [session/create-session (fn [dir meta attachments story-banks]
                                           (reset! created [dir meta attachments story-banks])
                                           {:id "sess-123"})
                  capture-control/start! (fn [url id & _] (swap! calls conj [url id]))]
      (let [active (atom nil)
            req {:wingman.frontend/sys {:config {:sessions-dir "x" :capture-url "http://c:7778"}
                                        :active-session active}
                 :params {"company" "Acme" "role" "Dev" "topic" "Clojure"
                          "notes" "notes"}}
            res (handlers/session-create-handler* req)]
        (is (= 303 (:status res)))
        (is (= "/session/sess-123" (get-in res [:headers "Location"])))
        (is (= ["x" {:company "Acme" :role "Dev" :topic "Clojure" :notes "notes"} [] []]
               @created))
        (is (= [["http://c:7778" "sess-123"]] @calls))
        (is (= "sess-123" @active))))))

(deftest session-create-rejects-missing-company-test
  (let [res (handlers/session-create-handler*
             {:wingman.frontend/sys {:config {:sessions-dir "x"}}
              :params {"role" "Dev"}})]
    (is (= 400 (:status res)))
    (is (= "company is required" (:body res)))))

(deftest session-create-rejects-invalid-upload-test
  (let [res (handlers/session-create-handler*
             {:wingman.frontend/sys {:config {:sessions-dir "x"}}
              :params {"company" "Acme"
                       "attachments" {:filename "evil.exe" :bytes (.getBytes "x")}}})]
    (is (= 400 (:status res)))
    (is (clojure.string/includes? (:body res) ".md"))))

(deftest session-create-accepts-empty-attachment-map-test
  (let [created (atom nil)]
    (with-redefs [session/create-session (fn [dir meta attachments story-banks]
                                           (reset! created [dir meta attachments story-banks])
                                           {:id "sess-123"})]
      (let [res (handlers/session-create-handler*
                 {:wingman.frontend/sys {:config {:sessions-dir "x"}
                                         :active-session (atom nil)}
                  :params {"company" "Acme"
                           "attachments" {:filename "" :bytes (byte-array 0)}}})]
        (is (= 303 (:status res)))
        (is (= [] (nth @created 2)))))))

(deftest session-create-accepts-empty-attachment-vector-test
  (let [created (atom nil)]
    (with-redefs [session/create-session (fn [dir meta attachments story-banks]
                                           (reset! created [dir meta attachments story-banks])
                                           {:id "sess-123"})]
      (let [res (handlers/session-create-handler*
                 {:wingman.frontend/sys {:config {:sessions-dir "x"}
                                         :active-session (atom nil)}
                  :params {"company" "Acme"
                           "attachments" [{:filename "" :bytes (byte-array 0)}]}})]
        (is (= 303 (:status res)))
        (is (= [] (nth @created 2)))))))

(deftest session-create-mixed-empty-and-real-attachment-test
  (let [created (atom nil)]
    (with-redefs [session/create-session (fn [dir meta attachments story-banks]
                                           (reset! created [dir meta attachments story-banks])
                                           {:id "sess-123"})]
      (let [md-bytes (.getBytes "# hello")
            res (handlers/session-create-handler*
                 {:wingman.frontend/sys {:config {:sessions-dir "x"}
                                         :active-session (atom nil)}
                  :params {"company" "Acme"
                           "attachments" [{:filename "notes.md" :bytes md-bytes}
                                          {:filename "" :bytes (byte-array 0)}]}})]
        (is (= 303 (:status res)))
        (is (= 1 (count (nth @created 2))))
        (is (= "notes.md" (:filename (first (nth @created 2)))))
        (is (= md-bytes (:bytes (first (nth @created 2)))))))))

(deftest new-session-handler-test
  (let [res (handlers/new-session-handler {})]
    (is (not (str/includes? (:body res) "<script>")))
    (is (= 200 (:status res)))
    (is (clojure.string/includes? (:body res) "Start a new interview session"))
    (is (clojure.string/includes? (:body res) "enctype=\"multipart/form-data\""))))

(deftest session-delete-handler-test
  (let [dir (temp-dir)]
    (try
      (let [id (:id (session/create-session dir))
            active (atom id)
            stop-calls (atom [])]
        (with-redefs [capture-control/stop! (fn [url] (swap! stop-calls conj url))]
          (let [sys {:wingman.frontend/sys {:config {:sessions-dir dir :capture-url "http://c:7778"}
                                            :active-session active
                                            :chat-pipelines (atom {})
                                            :audio-pipelines (atom {})}}
                unknown (handlers/session-delete-handler (assoc sys :path-params {:id "no-such"}))
                ok (handlers/session-delete-handler (assoc sys :path-params {:id id}))]
            (is (= 404 (:status unknown)))
            (is (= "unknown session" (:body unknown)))
            (is (= 200 (:status ok)))
            (is (not (.exists (io/file dir (str id ".edn")))))
            (is (= ["http://c:7778"] @stop-calls))
            (is (nil? @active)))))
      (finally
        (delete-recursively! dir)))))

(deftest session-delete-handler-tears-down-pipelines-test
  (let [dir (temp-dir)]
    (try
      (let [id (:id (session/create-session dir))
            chat-ch (async/chan)
            audio-ch (async/chan)
            chat-pipelines (atom {id {:ch chat-ch}})
            audio-pipelines (atom {id {:ch audio-ch}})
            stop-calls (atom [])
            sys {:wingman.frontend/sys {:config {:sessions-dir dir :capture-url "http://c:7778"}
                                        :active-session (atom nil)
                                        :chat-pipelines chat-pipelines
                                        :audio-pipelines audio-pipelines}}]
        (with-redefs [capture-control/stop! (fn [url] (swap! stop-calls conj url))]
          (let [res (handlers/session-delete-handler (assoc sys :path-params {:id id}))]
            (is (= 200 (:status res)))
            (is (= ["http://c:7778"] @stop-calls))
            (is (not (contains? @chat-pipelines id)))
            (is (not (contains? @audio-pipelines id))))))
      (finally
        (delete-recursively! dir)))))

(deftest session-clear-handler-test
  (let [dir (temp-dir)]
    (try
      (let [id (:id (session/create-session dir))
            cleared (atom [])
            sys {:wingman.frontend/sys {:config {:sessions-dir dir}
                                        :chat-pipelines (atom {})
                                        :audio-pipelines (atom {})}}]
        (with-redefs [pipelines/clear-session!
                      (fn [_sys sid] (swap! cleared conj sid))]
          (let [unknown (handlers/session-clear-handler (assoc sys :path-params {:id "no-such"}))
                ok (handlers/session-clear-handler (assoc sys :path-params {:id id}))]
            (is (= 404 (:status unknown)))
            (is (= "unknown session" (:body unknown)))
            (is (= 200 (:status ok)))
            (is (= [id] @cleared)))))
      (finally
        (delete-recursively! dir)))))

(deftest session-context-handler-test
  (let [dir (temp-dir)]
    (try
      (let [id (:id (session/create-session dir {:company "Acme" :role "Dev" :topic "Clojure" :notes "notes"}))
            updated (atom [])
            sys {:wingman.frontend/sys {:config {:sessions-dir dir}
                                        :chat-pipelines (atom {})
                                        :audio-pipelines (atom {})}}]
        (with-redefs [pipelines/update-context!
                      (fn [_sys sid ctx-data] (swap! updated conj [sid ctx-data]))]
          (let [unknown (handlers/session-context-handler (assoc sys :path-params {:id "no-such"}))
                ok (handlers/session-context-handler (assoc sys :path-params {:id id}
                                                            :params {"role" "Senior Dev"
                                                                     "topic" "Java"
                                                                     "notes" "new notes"}))
                notes-too-long (handlers/session-context-handler (assoc sys :path-params {:id id}
                                                                        :params {"notes" (apply str (repeat 4001 "x"))}))
                ignores-company (handlers/session-context-handler (assoc sys :path-params {:id id}
                                                                         :params {"company" "EvilCorp"
                                                                                  "role" "Lead"}))]
            (is (= 404 (:status unknown)))
            (is (= "unknown session" (:body unknown)))
            (is (= 400 (:status notes-too-long)))
            (is (= "notes must be 4000 characters or fewer" (:body notes-too-long)))
            (is (= 303 (:status ok)))
            (is (= (str "/session/" id) (get-in ok [:headers "Location"])))
            (is (= [id {:role "Senior Dev" :topic "Java" :notes "new notes"}] (first @updated)))
            (is (= 303 (:status ignores-company)))
            (is (= [id {:role "Lead" :topic nil :notes nil}] (second @updated))))))
      (finally
        (delete-recursively! dir)))))

(deftest sessions-handler-highlights-active-test
  (let [dir (temp-dir)]
    (try
      (let [a (:id (session/create-session dir))
            b (:id (session/create-session dir))
            active (atom a)
            res (handlers/sessions-handler
                 {:wingman.frontend/sys {:config {:sessions-dir dir}
                                         :active-session active}})
            body (body-str res)]
        (is (= 200 (:status res)))
        (is (str/includes? body "bg-slate-700"))
        (is (str/includes? body "text-white"))
        (is (str/includes? body (str "hx-delete=\"/api/session/" a "\"")))
        (is (str/includes? body (str "hx-delete=\"/api/session/" b "\""))))
      (finally
        (delete-recursively! dir)))))

(deftest capture-stop-test
  (let [calls (atom [])]
    (with-redefs [capture-control/stop! (fn [url] (swap! calls conj url))]
      (let [res (handlers/capture-stop-handler
                 {:wingman.frontend/sys {:config {:capture-url "http://c:7778"}}})]
        (is (= 202 (:status res)))
        (is (= ["http://c:7778"] @calls))))))

(deftest capture-mute-unmute-test
  (let [calls (atom [])]
    (with-redefs [capture-control/mute! (fn [url] (swap! calls conj [:mute url]))
                  capture-control/unmute! (fn [url] (swap! calls conj [:unmute url]))]
      (let [sys {:wingman.frontend/sys {:config {:capture-url "http://c:7778"}}}
            m (handlers/capture-mute-handler sys)
            u (handlers/capture-unmute-handler sys)]
        (is (= 202 (:status m)))
        (is (= 202 (:status u)))
        (is (= [[:mute "http://c:7778"] [:unmute "http://c:7778"]] @calls))))))

(deftest pause-resume-handler-test
  (let [dir (temp-dir)
        sys (system/build-system {:sessions-dir dir})]
    (try
      (let [voice-pause (handlers/pause-handler {:wingman.frontend/sys sys :path-params {:kind "voice"}})]
        (is (= 202 (:status voice-pause)))
        (is (str/includes? (:body voice-pause) "Resume voice"))
        (is (= {:voice true :text false} @(:paused sys))))
      (let [text-pause (handlers/pause-handler {:wingman.frontend/sys sys :path-params {:kind "text"}})]
        (is (= 202 (:status text-pause)))
        (is (str/includes? (:body text-pause) "Resume text"))
        (is (= {:voice true :text true} @(:paused sys))))
      (let [bogus-pause (handlers/pause-handler {:wingman.frontend/sys sys :path-params {:kind "bogus"}})]
        (is (= 400 (:status bogus-pause)))
        (is (= "unknown kind" (:body bogus-pause)))
        (is (= {:voice true :text true} @(:paused sys))))
      (let [voice-resume (handlers/resume-handler {:wingman.frontend/sys sys :path-params {:kind "voice"}})]
        (is (= 202 (:status voice-resume)))
        (is (str/includes? (:body voice-resume) "Pause voice"))
        (is (= {:voice false :text true} @(:paused sys))))
      (let [text-resume (handlers/resume-handler {:wingman.frontend/sys sys :path-params {:kind "text"}})]
        (is (= 202 (:status text-resume)))
        (is (str/includes? (:body text-resume) "Pause text"))
        (is (= {:voice false :text false} @(:paused sys))))
      (let [bogus-resume (handlers/resume-handler {:wingman.frontend/sys sys :path-params {:kind "bogus"}})]
        (is (= 400 (:status bogus-resume)))
        (is (= "unknown kind" (:body bogus-resume)))
        (is (= {:voice false :text false} @(:paused sys))))
      (finally
        (system/stop-system sys)
        (delete-recursively! dir)))))

(defn- with-server [cfg test-fn]
  (let [dir (temp-dir)
        sys (system/start-system
             (system/build-system (merge {:port (free-port) :sessions-dir dir} cfg)))]
    (try
      (test-fn (str "http://localhost:" (get-in sys [:config :port])) dir sys)
      (finally
        (system/stop-system sys)
        (delete-recursively! dir)))))

(deftest pause-resume-routes-test
  (with-server {}
    (fn [base _dir sys]
      (is (= 202 (:status @(http/post (str base "/api/pause/voice")))))
      (is (true? (get @(:paused sys) :voice)))
      (is (= 202 (:status @(http/post (str base "/api/resume/voice")))))
      (is (false? (get @(:paused sys) :voice)))
      (is (= 400 (:status @(http/post (str base "/api/pause/bogus")))))
      (is (= 202 (:status @(http/post (str base "/api/pause/text")))))
      (is (true? (get @(:paused sys) :text)))
      (let [res @(http/get (str base "/api/pause/status"))]
        (is (= 200 (:status res)))
        (is (= {:voice false :text true} (json/parse-string (:body res) true)))))))

(deftest home-handler-test
  (with-server {}
    (fn [base _dir _sys]
      (let [res @(http/get (str base "/"))]
        (is (= 200 (:status res)))
        (is (not (str/includes? (body-str res) "/capture.js")))
        (is (not (str/includes? (body-str res) "sse-connect=\"/events\"")))
        (is (str/includes? (body-str res) "hx-post=\"/api/session/NONE/chat\""))
        (is (str/includes? (body-str res) "pause-voice-toggle"))
        (is (str/includes? (body-str res) "pause-text-toggle"))
        (is (str/includes? (body-str res) "/api/pause/"))))))

(deftest session-handler-rewrites-sse-and-chat-test
  (with-server {}
    (fn [base dir _sys]
      (let [id (:id (session/create-session dir))
            res @(http/get (str base "/session/" id))]
        (is (= 200 (:status res)))
        (is (str/includes? (body-str res) (str "sse-connect=\"/api/session/" id "/sse\"")))
        (is (str/includes? (body-str res) (str "hx-post=\"/api/session/" id "/chat\"")))
        (is (str/includes? (body-str res) "id=\"chat-form\""))
        (is (not (str/includes? (body-str res) "SESSION_ID")))
        (is (not (str/includes? (body-str res) "startCapture")))
        (is (not (str/includes? (body-str res) "clipboard-status-dot")))
        (is (str/includes? (body-str res) "pause-voice-toggle"))
        (is (str/includes? (body-str res) "pause-text-toggle"))))))

(deftest session-handler-injects-history-test
  (with-server {}
    (fn [base dir _sys]
      (let [id (:id (session/create-session dir))
            _ (session/append-event dir id {:type :transcript :speaker :candidate :text "history seed" :ts "00:01"})
            _ (session/append-event dir id {:type :response :text "assistant reply"})
            res @(http/get (str base "/session/" id))
            body (body-str res)
            transcript-html (section-between body "sse-swap=\"transcript\" hx-swap=\"beforeend scroll:bottom\">" "</main>")
            assistant-html (section-between body "sse-swap=\"assistant\" hx-swap=\"beforeend scroll:bottom\">" "<form ")]
        (is (= 200 (:status res)))
        (is (= 1 (occurrences body "history seed")))
        (is (str/includes? transcript-html "history seed"))
        (is (str/includes? transcript-html "utterance-card"))
        (is (not (str/includes? transcript-html "assistant reply")))
        (is (= 1 (occurrences body "assistant reply")))
        (is (str/includes? assistant-html "assistant reply"))
        (is (not (str/includes? assistant-html "history seed")))
        (is (not (str/includes? assistant-html "utterance-card")))))))

(deftest chat-contract-test
  (with-server {}
    (fn [base dir _sys]
      (let [id (:id (session/create-session dir))
            called (promise)]
        (with-redefs [agent-loop/start-session! (fn [_opts] {:context-dir "x" :conn {}})
                      agent-loop/close-session! (fn [_] nil)
                      agent-loop/run-turn!
                      (fn [_session _prompt _line-ch]
                        (deliver called true)
                        {:text "ok" :skip? true})]
          (let [bad-json @(http/post (str base "/api/session/" id "/chat")
                                     {:body "not json{"})
                bad-type @(http/post (str base "/api/session/" id "/chat")
                                     {:body (json/generate-string {:message 5})})
                ok @(http/post (str base "/api/session/" id "/chat")
                               {:body (json/generate-string {:message "hello"})})]
            (is (= 400 (:status bad-json)))
            (is (= 400 (:status bad-type)))
            (is (= 202 (:status ok)))
            (is (deref called 2000 false))))))))

(deftest audio-contract-test
  (with-server {}
    (fn [base dir _sys]
      (let [id (:id (session/create-session dir))]
        (is (= 202 (:status @(http/post (str base "/api/session/" id "/audio")
                                        {:body (.getBytes "chunk")}))))
        (is (= 202 (:status @(http/post (str base "/api/session/" id "/audio")))))))))

(deftest unknown-or-unsafe-session-id-test
  (with-server {}
    (fn [base _dir _sys]
      (is (= 404 (:status @(http/post (str base "/api/session/no-such-session/chat")
                                      {:body (json/generate-string {:message "hi"})}))))
      (is (= 404 (:status @(http/post (str base "/api/session/no-such-session/audio")
                                      {:body (.getBytes "chunk")}))))
      (is (= 404 (:status @(http/post (str base "/api/session/bad.id/chat")
                                      {:body (json/generate-string {:message "hi"})}))))
      (is (= 404 (:status @(http/post (str base "/api/session/a/b/chat")
                                      {:body (json/generate-string {:message "hi"})}))))
      (is (= 404 (:status @(http/post (str base "/api/session/x%2Ey/audio")
                                      {:body (.getBytes "chunk")}))))
      (is (= 404 (:status @(http/get (str base "/session/no-such-session")))))
      (is (= 404 (:status @(http/get (str base "/session/bad.id")))))
      (is (= 404 (:status @(http/get (str base "/api/session/no-such-session/sse")))))
      (is (= 404 (:status @(http/get (str base "/api/session/bad.id/sse"))))))))

(deftest sse-stream-delivers-frame-test
  (with-server {}
    (fn [_base dir sys]
      (let [id (:id (session/create-session dir))
            sock (java.net.Socket. "localhost" (get-in sys [:config :port]))]
        (try
          (.setSoTimeout sock 10000)
          (let [out (.getOutputStream sock)
                _ (doto out
                    (.write (.getBytes (str "GET /api/session/" id "/sse HTTP/1.1\r\nHost: localhost\r\n\r\n")))
                    (.flush))
                rdr (java.io.BufferedReader. (java.io.InputStreamReader. (.getInputStream sock)))]
            (is (.startsWith (.readLine rdr) "HTTP/1.1 200"))
            (let [headers (->> (repeatedly #(.readLine rdr))
                                (take-while #(not= "" %))
                                (doall))]
              (is (some #(str/includes? % "text/event-stream") headers)))
            (sse/broadcast (:sse-registry sys) id "transcript" "<b>hello</b>")
            (let [event-line (loop []
                               (let [l (.readLine rdr)]
                                 (if (= "event: transcript" l)
                                   l
                                   (recur))))
                  l2 (.readLine rdr)
                  l3 (.readLine rdr)]
              (is (= "event: transcript" event-line))
              (is (= "data: <b>hello</b>" l2))
              (is (= "" l3))))
          (finally
            (.close sock)))))))

(deftest chat-form-encoded-test
  (with-server {}
    (fn [base dir _sys]
      (let [id (:id (session/create-session dir))
            called (promise)]
        (with-redefs [agent-loop/start-session! (fn [_opts] {:context-dir "x" :conn {}})
                      agent-loop/close-session! (fn [_] nil)
                      agent-loop/run-turn!
                      (fn [_session prompt _line-ch]
                        (deliver called prompt)
                        {:text "ok" :skip? true})]
          (let [ok @(http/post (str base "/api/session/" id "/chat")
                               {:body "message=hello+world"
                                :headers {"Content-Type" "application/x-www-form-urlencoded"}})
                missing @(http/post (str base "/api/session/" id "/chat")
                                    {:body "other=x"
                                     :headers {"Content-Type" "application/x-www-form-urlencoded"}})]
            (is (= 202 (:status ok)))
            (is (= 400 (:status missing)))
            (is (str/includes? (deref called 2000 "") "hello world"))))))))

(deftest ws-frame-routing-test
  (let [dir (temp-dir)
        sys (system/build-system {:port (free-port) :sessions-dir dir})]
    (try
      (let [id (:id (session/create-session dir))]
        (testing "binary frame routes raw pcm into audio pipeline"
          (let [chunk (promise)
                frame (byte-array (into [0] (take 6400 (cycle [0xFF 0x7F 0x00 0x80]))))]
            (with-redefs [whisper/whisper-available? (constantly true)
                          whisper/transcribe-pcm
                          (fn [bytes]
                            (deliver chunk bytes)
                            {:text "" :segments []})]
              (handlers/handle-ws-frame sys id frame)
              (let [delivered (deref chunk 2000 nil)]
                (is (some? delivered))
                (is (= 6400 (count delivered)))))))
        (testing "clipboard text frame routes payload into chat pipeline"
          (let [msg (promise)]
            (with-redefs [agent-loop/start-session! (fn [_opts] {:context-dir "x" :conn {}})
                          agent-loop/close-session! (fn [_] nil)
                          agent-loop/run-turn!
                          (fn [_session prompt _line-ch]
                            (deliver msg prompt)
                            {:text "ok" :skip? true})]
              (handlers/handle-ws-frame
               sys id
               (json/generate-string {:type "clipboard.update" :payload "the question"}))
              (is (str/includes? (deref msg 2000 "") "the question")))))
        (testing "malformed or wrong-type frames are ignored"
          (let [msg (promise)]
            (with-redefs [agent-loop/start-session! (fn [_opts] {:context-dir "x" :conn {}})
                          agent-loop/close-session! (fn [_] nil)
                          agent-loop/run-turn!
                          (fn [_session _prompt _line-ch]
                            (deliver msg true)
                            {:text "ok" :skip? true})]
              (handlers/handle-ws-frame sys id "not json{")
              (handlers/handle-ws-frame
               sys id
               (json/generate-string {:type "other" :payload "x"}))
              (is (false? (deref msg 500 false)))))))
      (finally
        (system/stop-system sys)
        (delete-recursively! dir)))))

(defn- masked-text-frame [^String payload]
  (let [bytes (.getBytes payload)
        n (count bytes)
        mask (byte-array [(byte 0x12) (byte 0x34) (byte 0x56) (byte 0x78)])
        out (java.io.ByteArrayOutputStream.)]
    (.write out 0x81)
    (.write out (bit-or 0x80 n))
    (.write out mask)
    (dotimes [i n]
      (.write out (bit-xor (aget bytes i) (aget mask (mod i 4)))))
    (.toByteArray out)))

(deftest ws-endpoint-test
  (with-server {}
    (fn [_base dir sys]
      (let [port (get-in sys [:config :port])]
        (testing "unknown session rejected before handshake"
          (let [sock (java.net.Socket. "localhost" port)]
            (try
              (.setSoTimeout sock 5000)
              (doto (.getOutputStream sock)
                (.write (.getBytes "GET /ws/session/no-such-session HTTP/1.1\r\nHost: localhost\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n"))
                (.flush))
              (is (.startsWith (.readLine (java.io.BufferedReader. (java.io.InputStreamReader. (.getInputStream sock))))
                               "HTTP/1.1 404"))
              (finally
                (.close sock)))))
        (testing "valid session upgrades and delivers a masked text frame"
          (let [id (:id (session/create-session dir))
                sock (java.net.Socket. "localhost" port)]
            (try
              (.setSoTimeout sock 10000)
              (doto (.getOutputStream sock)
                (.write (.getBytes (str "GET /ws/session/" id " HTTP/1.1\r\nHost: localhost\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n")))
                (.flush))
              (let [rdr (java.io.BufferedReader. (java.io.InputStreamReader. (.getInputStream sock)))]
                (is (.startsWith (.readLine rdr) "HTTP/1.1 101"))
                (let [headers (->> (repeatedly #(.readLine rdr))
                                   (take-while #(not= "" %))
                                   (doall))]
                  (is (some #(.equalsIgnoreCase ^String % "Upgrade: websocket") headers))))
              (let [called (promise)]
                (with-redefs [agent-loop/start-session! (fn [_opts] {:context-dir "x" :conn {}})
                              agent-loop/close-session! (fn [_] nil)
                              agent-loop/run-turn!
                              (fn [_session prompt _line-ch]
                                (deliver called prompt)
                                {:text "ok" :skip? true})]
                  (.write (.getOutputStream sock)
                          (masked-text-frame "{\"type\":\"clipboard.update\",\"payload\":\"hello ws\"}"))
                  (.flush (.getOutputStream sock))
                  (is (str/includes? (deref called 3000 "") "hello ws"))))
              (finally
                (.close sock)))))))))
