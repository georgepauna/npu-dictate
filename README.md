# Dictate

Local speech-to-text for Android: tap, speak, and the text goes into any text field. Whisper (small) runs on the device
through [whisper.cpp](https://github.com/ggml-org/whisper.cpp), on the Hexagon NPU where the device allows it and on the
CPU otherwise. Nothing that is said leaves the device.

Download and updates: https://georgepauna.github.io/npu-dictate/ — the app checks that page at every start and installs a
newer version (Android asks once; after the first self-update it installs silently).

## What is in it

- Two recognisers to choose from: English only (the default) or English + Romanian. Each needs a one-time download of
  its two models (346 MB together, 8-bit versions: "small" for the final text and "base" for the live preview, from the whisper.cpp project's files on Hugging Face, checked against a fixed SHA-256).
- A button to dictate inside the app, showing the text, the time it took and whether the NPU or the CPU did the work.
- The Dictate keyboard, for other apps: turn it on in Android's keyboard settings, switch to it in a text field, tap the
  wide key, speak, tap again.
- Voice samples: 40 sentences per language to read aloud, one recording each (16 kHz mono WAV), kept in
  `Android/data/io.github.georgepauna.dictate/files/recordings/`. They are for measuring the recogniser on one speaker
  and, later, tuning it to that speaker. Tuning is not in the app yet.

## NPU

The NPU part is built for Snapdragon 8 Gen 2 (Hexagon v73) only. Measured on an AYN Thor: 11 seconds of speech
recognised in about 1.2 seconds. The app uses the 8-bit models because the tensor unit of some of these chips (an Odin 2
Portal here) computes the 16-bit float models wrongly; at every load the app also checks the NPU with a known sentence
and uses the CPU if the answer is wrong. On the AYN Thor and Odin 2 Portal the NPU is switched off under Android and has to be switched
on after each start of the device (see [thor-npu-kit](https://github.com/daniel-h-0/thor-npu-kit)); without that, and on
other chips, the app uses the CPU.

## Build

`bash build.sh` in WSL with JDK 17 and the Android SDK (build-tools 35.0.0, platform 35); see the top of the script.
No Gradle. The release key lives outside this repository. To release: raise both lines of `version.txt`, build, commit
`docs/`, push.

The native libraries in `app/lib/arm64-v8a` are committed. They are whisper.cpp (commit 45acbba, with its ggml Hexagon
backend, plus `native/0001-kv-caches-on-cpu.patch`) and the small bridge in `native/dictate_jni.c`;
`native/build-native.sh` rebuilds them.
