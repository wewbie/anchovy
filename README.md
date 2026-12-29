# Anchovy

Anchovy is an Android app that carries out tasks in other apps on your phone. You type what you want in plain language, and an AI model you choose reads the screen, then taps, types and swipes to get it done.

## How it works

- **Reading the screen.** Anchovy uses the Android accessibility service to read which controls are on screen and what they say. It does not need root.
- **Deciding.** The model you configure picks the next action. Anchovy works with any OpenAI-compatible API, and you bring your own endpoint, model name and API key.
- **Acting.** Anchovy performs the action through the accessibility service, then reads the screen again to check the result.
- **Asking you.** Anchovy does not enter passwords, payment details or verification codes. It asks you instead.

## Requirements

- Android 11 (API 30) or newer.
- An API key for an OpenAI-compatible model provider.
- Recommended models: **DeepSeek V4.1 Flash, Hy4.1 Flash, Hy4 Flash**.

## Setup

1. Install the app.
2. Open Anchovy and add your provider's base URL, model name and API key in the settings.
3. Enable **Anchovy agent** under Settings > Accessibility.

On first use, the app downloads a speech recognition model of about 200 MB, so it is best to be on Wi-Fi. You can also build the app with the model included (see below).

## Privacy

- Screenshots and the text of on-screen controls are sent to the model provider you configured. Only run tasks on screens you are comfortable sharing with that provider.
- Your API key is stored on the phone only.
- The accessibility service only acts while a task you started is running.
- App data is excluded from Android backups.

## Building from source

You need Android Studio (or the Android SDK with JDK 17) and an internet connection.

```sh
./gradlew assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/`. The app builds without the speech model and downloads it on first launch.

To bundle the speech model in the APK instead, download the four files of the
[`sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20`](https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20)
model and place them in `app/src/main/assets/speech-model/` under these names:

| File in the repo | Name in the assets folder |
| --- | --- |
| `encoder-epoch-99-avg-1.int8.onnx` | `encoder.onnx` |
| `decoder-epoch-99-avg-1.int8.onnx` | `decoder.onnx` |
| `joiner-epoch-99-avg-1.int8.onnx` | `joiner.onnx` |
| `tokens.txt` | `tokens.txt` |

The model folder is not committed, because the encoder alone is about 182 MB.

To run the unit tests:

```sh
./gradlew test
```

## Third-party components

- [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) v2.0.4 (Apache-2.0), bundled as `app/libs/sherpa-onnx-2.0.4.aar`.
- The `sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20` speech model, which is not included in this repository.

## AI
Made with GLM-5.4 and DeepSeek V4.1 Flash 1214.

## Licence

Anchovy is free software, licensed under the GNU General Public License v3.0 or later. See [LICENSE](LICENSE).
