(ns wingman.frontend.config)

(defn env [var-name]
  (System/getenv var-name))

(defn- parse-long-safe [s]
  (try
    (Long/parseLong s)
    (catch NumberFormatException _
      nil)))

(defn- parse-double-safe [s]
  (try
    (Double/parseDouble s)
    (catch NumberFormatException _ nil)
    (catch NullPointerException _ nil)))

(defn load-config [opts]
  (merge {:port (or (parse-long-safe (env "PORT")) 7777)
          :pi-bin (or (env "PI_BIN") "pi")
          :provider (env "PI_PROVIDER")
          :model (env "PI_MODEL")
          :whisper-model (or (env "WHISPER_MODEL") "models/ggml-base.en.bin")
          :min-audio-dbfs (or (parse-double-safe (env "MIN_AUDIO_DBFS")) -38.0)
          :audio-min-words (or (parse-long-safe (env "AUDIO_MIN_WORDS")) 15)
          :audio-merge-ms (or (parse-long-safe (env "AUDIO_MERGE_MS")) 1200)
          :clean-transcript (and (not= "false" (env "CLEAN_TRANSCRIPT"))
                                 (not= "true" (env "DISABLE_AI")))
          :disable-ai (= "true" (env "DISABLE_AI"))
          :context-token-limit (or (parse-long-safe (env "CONTEXT_TOKEN_LIMIT")) 150000)
          :sessions-dir "data/sessions"
          :tools-dir "tools"
          :archive-dir "data/archive"
          :capture-url (or (env "CAPTURE_URL") "http://localhost:7778")}
         opts))
