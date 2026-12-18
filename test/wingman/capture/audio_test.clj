(ns wingman.capture.audio-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [wingman.capture.audio :as audio])
  (:import (be.tarsos.dsp AudioEvent SilenceDetector)
           (be.tarsos.dsp.io TarsosDSPAudioFormat)
           (java.nio ByteBuffer ByteOrder)
           (javax.sound.sampled Line$Info Mixer)))

(deftest silence-detector-default-threshold-test
  (with-redefs [audio/env (constantly nil)]
    (is (= -25.0 (audio/silence-threshold-db))))
  (with-redefs [audio/env (constantly "  ")]
    (is (= -25.0 (audio/silence-threshold-db)))))

(deftest silence-detector-env-threshold-test
  (with-redefs [audio/env (constantly "-40.5")]
    (is (= -40.5 (audio/silence-threshold-db)))))

(deftest floats->pcm-s16le-test
  (let [bytes (audio/floats->pcm-s16le (float-array [0.0 0.5 -1.0 2.0]))]
    (is (= 8 (count bytes)))
    (let [bb (ByteBuffer/wrap bytes)]
      (.order bb ByteOrder/LITTLE_ENDIAN)
      (is (= 0 (.getShort bb)))
      (is (= 16383 (.getShort bb)))
      (is (= -32767 (.getShort bb)))
      (is (= 32767 (.getShort bb)))))
  (is (= 0 (count (audio/floats->pcm-s16le [])))))

(deftest step-accumulates-during-speech-test
  (let [b (float-array [0.5 0.25])
        r (audio/step audio/idle-state false b 48000)]
    (is (nil? (:flush r)))
    (is (= 1 (count (:acc (:state r)))))
    (is (not (identical? b (first (:acc (:state r))))))))

(deftest step-keeps-quiet-audio-around-speech-test
  (let [quiet (float-array 1600 0.01)
        loud (float-array 1600 0.5)
        run (fn [state silence? buf] (:state (audio/step state silence? buf 480000)))
        before (nth (iterate #(run % true quiet) audio/idle-state) 10)
        speaking (run before false loud)
        paused (nth (iterate #(run % true quiet) speaking) 5)]
    (is (= audio/pre-roll-samples (reduce + (map alength (:pre before)))))
    (is (= (+ audio/pre-roll-samples 1600) (reduce + (map alength (:acc speaking)))))
    (is (= (+ audio/pre-roll-samples 1600 8000) (reduce + (map alength (:acc paused)))))
    (let [r (audio/step paused true quiet 480000)]
      (is (= (+ audio/pre-roll-samples 1600 audio/hangover-samples) (count (:flush r))))
      (is (= audio/idle-state (:state r))))))

(deftest step-force-flushes-at-cap-test
  ; cap is in samples. The buffer that reaches the cap is part of the flush and
  ; speech stays open, so a soft passage right after the cut is not lost.
  (let [b (float-array [0.5 0.25])
        state (assoc audio/idle-state :acc [b b] :speaking? true)
        r (audio/step state false b 6)]
    (is (= [0.5 0.25 0.5 0.25 0.5 0.25] (:flush r)))
    (is (= [] (:acc (:state r))))
    (is (:speaking? (:state r)))))

(defn- audio-event [n amp]
  (let [ev (AudioEvent. (TarsosDSPAudioFormat. 16000.0 16 1 true false))]
    (.setFloatBuffer ev (float-array (repeat n amp)))
    ev))

(deftest utterance-processor-state-machine-test
  (let [detector (SilenceDetector. -25.0 true)
        sent (atom [])
        p (audio/utterance-processor detector (fn [pcm] (swap! sent conj pcm)))]
    (is (true? (.process p (audio-event 128 0.9))))
    (is (true? (.process p (audio-event 128 0.9))))
    (.process p (audio-event 128 0.0))
    (is (empty? @sent))
    (.process p (audio-event audio/hangover-samples 0.0))
    (is (= 1 (count @sent)))
    (is (= (* 2 (+ (* 3 128) audio/hangover-samples)) (alength (first @sent))))
    (.process p (audio-event 128 0.9))
    (.processingFinished p)
    (is (= 2 (count @sent)))
    (is (= 256 (alength (second @sent))))))

(deftest start-audio-capture-multi-device-test
  (with-redefs [audio/dispatcher-for (fn [_send-fn {:keys [mixer]}]
                                       (if mixer
                                         {:dispatcher mixer :line (str "line-" (name mixer))}
                                         {:dispatcher :default}))]
    (is (= [{:dispatcher :default}] (audio/start-audio-capture! identity [{:mixer nil :speaker :candidate}])))
    (is (= [{:dispatcher :m1 :line "line-m1"} {:dispatcher :m2 :line "line-m2"}]
           (audio/start-audio-capture! identity [{:mixer :m1 :speaker :candidate} {:mixer :m2 :speaker :interviewer}])))))

(deftest list-devices-returns-vector-test
  (is (vector? (audio/list-devices))))

(deftest find-mixer-blank-and-unknown-test
  (is (nil? (audio/find-mixer nil)))
  (is (nil? (audio/find-mixer "")))
  (is (nil? (audio/find-mixer "   ")))
  (is (nil? (audio/find-mixer "definitely-not-a-real-audio-device-xyz"))))

(deftest find-mixer-substring-test
  (let [devices (audio/list-devices)]
    (when (seq devices)
      (let [{:keys [name]} (first devices)
            substr (subs name 0 (min 3 (count name)))]
        (is (some? (audio/find-mixer substr)))
        (is (some? (audio/find-mixer (str/lower-case substr))))
        (is (some? (audio/find-mixer (str/upper-case substr))))))))

(defn- fake-mixer [supports-target?]
  (proxy [Mixer] []
    (getMixerInfo [] nil)
    (open ([] ()) ([_ _] ()))
    (close [] ())
    (isOpen [] false)
    (getLine [_] nil)
    (getMaxLines [_] 0)
    (getSourceLineInfo [] (make-array Line$Info 0))
    (getTargetLineInfo [] (make-array Line$Info 0))
    (getSourceLines [] (make-array javax.sound.sampled.Line 0))
    (getTargetLines [] (make-array javax.sound.sampled.Line 0))
    (isLineSupported [_] supports-target?)))

(deftest find-mixer-filters-by-target-line-support-test
  (when-let [mi (first (javax.sound.sampled.AudioSystem/getMixerInfo))]
    (let [supporting-mixer (fake-mixer true)
          non-supporting-mixer (fake-mixer false)
          name (.getName mi)
          desc (.getDescription mi)
          substr (subs name 0 (max 1 (count name)))]
      (with-redefs [audio/mixer-infos (constantly [mi])
                    audio/mixer-for (fn [_] non-supporting-mixer)]
        (is (nil? (audio/find-mixer name)))
        (is (nil? (audio/find-mixer desc)))
        (is (nil? (audio/find-mixer substr))))
      (with-redefs [audio/mixer-infos (constantly [mi])
                    audio/mixer-for (fn [_] supporting-mixer)]
        (is (= supporting-mixer (audio/find-mixer name)))
        (is (= supporting-mixer (audio/find-mixer desc)))
        (is (= supporting-mixer (audio/find-mixer substr)))))))

(deftest downmix-averages-channels-test
  (let [stereo (float-array [0.5 -0.5 1.0 0.0 -1.0 -1.0])
        mono ((var audio/downmix) stereo 2)]
    (is (= 3 (alength mono)))
    (is (< (Math/abs (- 0.0 (aget mono 0))) 0.0001))
    (is (< (Math/abs (- 0.5 (aget mono 1))) 0.0001))
    (is (< (Math/abs (- -1.0 (aget mono 2))) 0.0001))))

(deftest resample-to-target-16k-pass-through-test
  (let [buf (float-array (repeat 1024 0.5))
        out (audio/resample-to-target (be.tarsos.dsp.resample.Resampler. false 0.1 4.0) buf 16000.0)]
    (is (identical? buf out))))

(deftest resample-to-target-downsamples-48k-test
  (let [buf (float-array (repeat 4800 0.5))
        out (audio/resample-to-target (be.tarsos.dsp.resample.Resampler. false 0.1 4.0) buf 48000.0)]
    (is (<= 1500 (alength out) 1700))))

(deftest resampling-a-stream-keeps-its-length-test
  (let [resampler (be.tarsos.dsp.resample.Resampler. false 0.1 4.0)
        n (reduce + (repeatedly 100 #(count (audio/resample-to-target resampler (float-array 1024 0.5) 48000.0))))]
    ;; 100 buffers of 1024 at 48 kHz is 34133 samples at 16 kHz, less one filter tail
    (is (< 34000 n 34140))))
