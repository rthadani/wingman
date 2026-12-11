(ns build
  (:require [clojure.tools.build.api :as b]))

(def class-dir "target/classes")
(def uber-file "target/capture-client.jar")

(defn capture-uberjar [_opts]
  (b/delete {:path "target"})
  (b/copy-dir {:src-dirs ["src" "resources"] :target-dir class-dir})
  (b/compile-clj {:basis (b/create-basis {:project "deps.edn"})
                  :src-dirs ["src"]
                  :class-dir class-dir})
  (b/uber {:class-dir class-dir
           :uber-file uber-file
           :basis (b/create-basis {:project "deps.edn"})
           :main 'wingman.capture.core}))

(defn package
  "Builds target/wingman-<version>.zip: uberjar, launcher, scripts and the
  resources read from disk at runtime. Pass :version to override the git sha.
  Set WHISPER_CPP_DIR (or pass :whisper-cpp-dir) to a whisper.cpp build to
  bundle its libs, otherwise the package uses the CPU build inside the jar."
  [{:keys [version whisper-cpp-dir]}]
  (capture-uberjar nil)
  (let [version (or version (b/git-process {:git-args ["rev-parse" "--short" "HEAD"]}))
        name (str "wingman-" version)
        stage (str "target/dist/" name)]
    (b/copy-file {:src uber-file :target (str stage "/lib/wingman.jar")})
    (b/copy-dir {:src-dirs ["resources/skills"] :target-dir (str stage "/resources/skills")})
    (b/copy-dir {:src-dirs ["resources/extensions"] :target-dir (str stage "/resources/extensions")})
    (b/copy-dir {:src-dirs ["resources"] :target-dir (str stage "/resources")
                 :include "*.{service,plist}"})
    (when-let [dir (or whisper-cpp-dir (System/getenv "WHISPER_CPP_DIR"))]
      (let [build (str dir "/build")]
        ;; Copy the versioned file under the plain name so no symlinks are needed.
        (b/copy-file {:src (str build "/src/libwhisper.so.1.6.2") :target (str stage "/native/libwhisper.so")})
        (b/copy-file {:src (str build "/ggml/src/libggml.so") :target (str stage "/native/libggml.so")})))
    (b/copy-dir {:src-dirs ["packaging/bin"] :target-dir (str stage "/bin")})
    (b/copy-file {:src "packaging/install.sh" :target (str stage "/install.sh")})
    (b/copy-file {:src "scripts/setup-user.sh" :target (str stage "/scripts/setup-user.sh")})
    (b/copy-file {:src "AGENT.md" :target (str stage "/AGENT.md")})
    (b/copy-file {:src "README.md" :target (str stage "/README.md")})
    ;; zip(1) keeps the executable bits that b/zip would drop.
    (b/process {:command-args ["sh" "-c" (str "chmod +x " stage "/install.sh " stage "/bin/wingman " stage "/scripts/setup-user.sh && cd target/dist && zip -qr ../" name ".zip " name)]})
    (println "built" (str "target/" name ".zip"))))
