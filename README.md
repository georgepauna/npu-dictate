# Dictate

Local speech-to-text for Android, in the making: Whisper on the phone's NPU, tuned to one speaker's voice, for dictating
into any text field.

This version is step one: it shows sentences to read (English, Romanian) and records one take of each as 16 kHz mono WAV.
The recordings stay on the device, in `Android/data/io.github.georgepauna.dictate/files/recordings/`
(`en/NNN.wav`, `ro/NNN.wav`, `metadata.tsv`).

Download and updates: https://georgepauna.github.io/npu-dictate/ — the app checks that page at every start and installs a
newer version (Android asks once; after the first self-update it installs silently).

## Build

`bash build.sh` in WSL with JDK 17 and the Android SDK (build-tools 35.0.0, platform 35); see the top of the script.
No Gradle. The release key lives outside this repository. To release: raise both lines of `version.txt`, build, commit `docs/`, push.
