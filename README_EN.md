# Hlog2 — radio contact logger

[Русская версия](README.md)

An Android app that listens to the **phone microphone**, recognizes callsigns
in SSB transmissions, and keeps a log of “UTC time + callsign” pairs. The app
can also continuously record microphone audio to WAV for collecting and
labelling a dataset.

> **Project status (2026-12-23):** a research prototype, not a finished
> product. Release 0.8.11 uses the proven `hard2` model: it recognizes clearly
> spoken callsigns (for example, the author's voice, R2ZIH/R2ZJT), but still
> requires careful diction and makes mistakes on real air traffic with fast
> speech, QSB, and interference. Data collection is ongoing; experiment
> results and plans are in the “Status and experiments” section.

> **Data:** the model is trained on recordings of the airwaves. The data does
> not go anywhere except the temporary labeler server used to prepare the
> dataset. Anyone who inadvertently ends up in an airwave recording is
> automatically considered to have agreed to its use for model training.

## Features

- **QSO recognition (tab temporarily hidden from the UI, code kept)**:
  - 16 kHz mono PCM16 microphone capture (`UNPROCESSED` with a fallback to
    `MIC`, AGC/NS/AEC disabled);
  - 300–2700 Hz band-pass filter and soft saturation;
  - VAD speech segmentation, log-mel feature extraction (80 mel filters,
    300–3000 Hz), built-in ONNX Conformer-small + CTC model;
  - callsign parsing with support for Latin spelling, the Russian phonetic
    alphabet, and the NATO alphabet; confirmation by repetition and
    deduplication;
  - the list and counter of recognized callsigns update live, time is UTC,
    and the log is written to `callsigns.jsonl`.
  - Frequency, band, and mode are entered manually by the operator; the app
    does not determine them.
- **Sample recording (default tab)** and **QSO labeling**:
  - continuous recording from “Start” to “Stop”, split into 5-minute parts
    (~10 MB) without gaps at the joins;
  - WAV + JSON metadata (UTC time, duration, phone model, source, recording
    language — detected automatically from the phone locale, operator callsign
    from the “Who is recording” field);
  - share a part via “Share” or upload the WAV to the labeler server
    (if configured locally), plus export all samples as a ZIP; the operator
    callsign is stored in the sidecar and sent on upload;
  - the list shows which samples are not uploaded to the server yet (“Not
    uploaded”), while successfully uploaded ones are marked “Uploaded”; the
    list header shows the pending count, and “Upload all” skips already
    uploaded files;
  - the sample file name can be copied to the clipboard with the button next
    to it.
- **Transferring samples to a PC without internet**: the “Sample recording”
  tab can start a local HTTP server. The phone and PC connect to the same
  Wi-Fi network, phone hotspot, or USB tethering, then the address shown in
  the app is opened on the PC. The browser provides individual WAV/JSON files
  and a ZIP with all samples; the internet and third-party services are not
  used.
- **Update check**: when returning to the app (onResume), at most once every
  10 minutes, the app requests
  `https://prjhost.com/hlog2/version.json` and, if a newer version is
  available, shows a dialog with a link to the release page. There is no
  automatic installation — only opening the browser.
- **Foreground service + wake lock**: recording and recognition work with the
  screen off. Only one feature is active at a time (there is only one
  microphone).

## Repository layout

| Path | Contents |
| --- | --- |
| `app/` | Android app (Kotlin, Jetpack Compose, ONNX Runtime) |
| `app/libs/crashreporter.aar` | Ready-made library for collecting Java/Kotlin and native crashes |
| `app/src/main/assets/model/` | Built-in ONNX model: `callsign.onnx`, `mel_bank.bin`, `window.bin`, `metadata.json` |
| `tools/hlogdata/` | Python dataset tools: import, segmentation, web labeler, split export |
| `tools/qso_pool.py` | Preparation of a pool of external public QSO recordings |
| `training/hlog2train/` | Conformer-small + CTC training and export (PyTorch) |
| `gradle/`, `gradlew*` | Gradle wrapper |

Not included in the repository and listed in `.gitignore`: the dataset and
recordings (`dataset/`, `external-qso/`), training checkpoints and logs
(`runs/`, `export/`), the local Python environment, build artifacts, `docs/`,
`task.md`, and all local secrets and signing keys.

## Build

Requirements:

- JDK 21+ (tested on JDK 25);
- Android SDK with platform 37.2 (`compileSdk` 37, `targetSdk` 37, `minSdk` 26);
- the SDK path is set in `local.properties` (`sdk.dir=...`, this file is not
  committed).

Commands from the project root:

```bash
./gradlew :app:assembleDebug          # per-ABI APKs in app/build/outputs/apk/debug/
./gradlew :app:testDebugUnitTest      # JVM tests for DSP, WAV, features, parser, VAD
./gradlew :app:assembleRelease        # per-ABI release APKs (local signing required)
```

During the build Gradle generates the `version.properties` asset with
`versionName` and `versionCode`; the app uses it to display the version and
check for updates. `assembleRelease` also generates `build/version/version.json`
and automatically uploads it to `https://prjhost.com/hlog2/version.json` if the
upload parameters are set in `local.properties` (outside git):
`hlog2.version.upload.host`, `hlog2.version.upload.remotePath`, and, if
needed, `hlog2.version.upload.askpass`.

Because of the large native ONNX Runtime libraries, separate per-ABI APKs are
built (`arm64-v8a`, `armeabi-v7a`, `x86_64`); a universal APK and AAB are not
used. Ready APKs are published in the **Releases** section of this repository
(use `app-arm64-v8a-release.apk` to install on phones).

The device test checks that the model on a device/emulator reproduces the
Python export result on a real clip:

```bash
ANDROID_SERIAL=emulator-5554 ./gradlew :app:connectedDebugAndroidTest
```

### Local release signing

The private key and passwords are not in the repository. To sign locally,
create `keystore.properties` (it is in `.gitignore`):

```properties
storeFile=.keystore/hlog2-release.jks
storePassword=<password>
keyAlias=hlog2
keyPassword=<password>
```

If the file is absent, the release build still compiles but remains unsigned.
When `keystore.properties` is set, local debug and release builds are signed
with the same key and can update each other. If the phone already has a build
signed with a different key (for example, an old debug build), it must be
uninstalled once before installing the release APK — otherwise Android shows
“App not installed” because the signatures do not match (back up data in
`Android/data/net.slvrprojects.hlog2/files/` beforehand if needed).

### Configuring upload to the labeler server

The login, password, and address of the online labeler **are not stored in the
source code** and do not enter the public repository. For a local build with a
working “Upload to server” button, add to `local.properties` (or set the
environment variables `HLOG2_LABELER_UPLOAD_URL`, `HLOG2_LABELER_USER`,
`HLOG2_LABELER_PASSWORD`):

```properties
hlog2.labeler.uploadUrl=https://<labeler-address>/ox/api/upload
hlog2.labeler.user=<login>
hlog2.labeler.password=<password>
```

Without these parameters the app builds, but upload returns the message
“upload to server is not configured”. The online labeler accepts only 16 kHz
mono PCM16 WAV (up to 64 MB) over HTTPS with Basic auth; ZIP and other files
are rejected.

### Sending crash reports

The app is connected to the Crashstystics library
(`app/libs/crashreporter.aar`): unhandled Kotlin/Java exceptions, native signals
and ANRs are intercepted, the report is saved locally and sent to the server on
the next launch or by a separate uploader process. Breadcrumbs are disabled by
default.

Reports are sent in signed HMAC-SHA256 mode (`hmac-sha256-v1` scheme, endpoint
`<endpoint>/api/v1/projects/<project_id>/reports`). The project config
`csr-config.json` and its secret are not stored in the repository; for a local
build, set the path to the `csr-config.json` downloaded from the web viewer in
`local.properties`:

```properties
crashstystics.configFile=/path/to/csr-config.json
```

During the build Gradle packages it into the APK as the `csr-config.json`
asset, and the app loads it via
`CrashReporterServicesConfig.loadFromAssets(...)`. Alternatively, set the
parameters separately (`crashstystics.baseEndpoint`, `crashstystics.projectId`,
`crashstystics.ingestKeyId`, `crashstystics.ingestSecret`) or the environment
variables `CRASHSTYSTICS_CONFIG_FILE`, `CRASHSTYSTICS_BASE_ENDPOINT`,
`CRASHSTYSTICS_PROJECT_ID`, `CRASHSTYSTICS_INGEST_KEY_ID`,
`CRASHSTYSTICS_INGEST_SECRET`. Without these parameters the app builds, but
reports only accumulate locally. The web report viewer is protected by a
separate login/password.

Besides crashes, informational sample upload events are sent to the same
service as events (`kind=event`, an `event` object with `name` and `params`
fields): `upload_started`, `upload_succeeded`, `upload_failed`,
`upload_all_started`, `upload_summary`, `upload_cancelled`. Error parameters
include the failure type (`network`, `http`, `access`, `rejected`, `local`),
HTTP status code, and error text, including DNS failures such as
`Unable to resolve host`; network exceptions are also saved as non-fatal.
Upload secrets and full paths do not enter events — only the WAV file name,
size, and error classification.

## Dataset, labelling, and training

The `tools/hlogdata` tools use only the Python 3.11+ standard library:

```bash
python3 -m tools.hlogdata import --src <folder, WAV, or ZIP>
python3 -m tools.hlogdata segment
python3 -m tools.hlogdata label
python3 -m tools.hlogdata export
python3 -m tools.hlogdata check
```

The commands are run separately; by default data is stored in `dataset/` at
the project root. The local web labeler lets you listen to clips, enter
callsigns (several separated by commas in the order heard), mark noise and
skips, switch the RU/EN interface language track (the selected track is saved
automatically in the label as `language`); the clip panel also shows the
callsign of the person who recorded the airwaves (an informational field), and
`export` splits the data into
train/val **by source recording** so that clips from the same file do not end
up in both training and validation.
VAD cuts a recording at its quietest point; short pauses inside a transmission
do not split the clip.

Before saving, the server validates every label: only amateur-radio callsigns
(for example `R2ZIH`, `UA3ABC/P`, `R2ZBJ/QRP/P`) are accepted, in Latin
spelling or phonetic notation, up to 4 callsigns separated by commas. Arbitrary
text, profanity, extra symbols, non-callsigns, and overly long input are
rejected with a clear error; the app applies the same check on input. The
operator callsign is stored on upload only in a valid format. Rejected values
never enter the dataset or label history.

**The online labeler is deployed temporarily** — for the period of collecting
and labelling the dataset. After training finishes it will be removed from the
server, and online upload from the app and the web page will stop working. The
local tools (`tools/hlogdata`, including the local web labeler) and training
remain available. The server is not permanent storage: model source and the
Android app are not uploaded there, and recordings should be kept locally
(parts no longer than 2 minutes).

Training (`training/hlog2train`):

- architecture: Conformer-small + CTC, 4 blocks, `d_model=144`, 4 heads,
  convolution kernel 15, FFN ×4, dropout 0.1, `subsampling=8`;
- vocabulary of 38 tokens: `<blank>`, `A–Z`, `0–9`, `/`;
- input: log-mel `[1, frames, 80]`, 16 kHz, `n_fft=400`, hop 160, Hann window,
  reflect padding, SSB band 300–3000 Hz, per-phrase normalization;
- metrics: CER and exact match; augmentations only on train (speed/pitch,
  gain, noise, QSB fading, crackle, clipping, SpecAugment);
- synthetic QSOs (LLM + TTS) are allowed only as augmentation in a separate
  pool (10–30% of the mix) with validation on real held-out val, never as a
  replacement for real airwave recordings.

Environment and training commands:

```bash
cd training
python3 -m venv .venv
.venv/bin/pip install --extra-index-url https://download.pytorch.org/whl/cpu \
    "torch==2.15.0+cpu" numpy onnx onnxruntime
cd ..

training/.venv/bin/python -m training.hlog2train check
training/.venv/bin/python -m training.hlog2train train \
    --dataset dataset --out runs/exp1 --epochs 120 --batch-size 8 \
    --workers 2 --patience 30 --device auto
training/.venv/bin/python -m training.hlog2train export \
    --run runs/exp1 --out export/callsign --quantize --verify
```

Model hints have been removed from the labeler: the input field is not filled
automatically, and only callsigns confirmed by a human go into training. The
model itself stays local and is not uploaded to the labeler server.

Tests:

```bash
python3 -m unittest discover -s tools/hlogdata/tests -t .
python3 -m unittest discover -s tools/tests -t .
cd training && .venv/bin/python -m unittest discover -s tests -t .
```

## Status and experiments

As of 2026-12-18, the dataset contains **598 labelled clips with callsigns**
(~2.08 hours of speech, 356 unique callsigns), plus 898 noise clips and 85
skips. The held-out validation set has 90 labelled clips from 30 source
recordings: 71 unique callsigns, 45 of which do not appear in train.

Results of three runs on the same held-out validation set:

| Run | What was done | CER | exact |
| --- | --- | --- | --- |
| `hard2` | working model in releases 0.8.8–0.8.11; fine-tuned on hard and synthetic examples | 69.3% | 5/90 (5.6%) |
| `real_v1` | `hard2` fine-tuned on the current real dataset | 53.5% | 5/90 (5.6%) |
| `real_scratch_v1` | trained from scratch on the same dataset | 79.4% | 0/90 |

- `real_v1` is formally better by average CER, but in a live phone test it
  recognized R2ZIH/R2ZJT worse; therefore release 0.8.8 rolls the working model
  back to `hard2`. The `real_v1` experiment is kept for further work.
- `real_scratch_v1` stopped at epoch 44 (early stopping): with ~1.8 hours of
  training speech, CTC training from scratch is not enough. The old
  initialization provides a noticeable benefit.
- Real airwave recordings are still being collected: different voices, speech
  rates, QSB, noise, and weak signals. The next training run is planned from
  `hard2`, with validation and a mandatory live test; the model will be
  released only after that.

> **Data target.** Starting the next training run requires at least
> **10 hours of confirmed labelled real air traffic** (`status=labeled`: only
> human-confirmed clips with callsigns; noise, skips, raw recordings, and model
> hints do not count). A **5-hour** mark is an intermediate checkpoint for
> label completeness and quality, but training is not started there.
> **10 hours is a minimum threshold, not a guarantee:** even after reaching it,
> the model may not improve on held-out real validation or live air traffic;
> only a model that is genuinely better than `hard2` will be released.

## Limitations

- The model is **at the beginning of training**: there is little labelled real
  data, so CER on held-out real air traffic remains high, and generalization
  to arbitrary voices, propagation paths, and interference is limited. The
  current `hard2` model requires fairly clear diction and is not yet reliable
  on fast speech or in noise. Only callsigns in the `prefix+digit+suffix`
  format (with an optional `/suffix`) are recognized; there is no full QSO
  detector or ADIF export yet.
- The app does not determine frequency, band, and modulation — these are
  manual fields.
- Accuracy and recognition are tested on real recordings from a phone
  microphone; synthetic and third-party recordings are used only as auxiliary
  data.
- The ring buffer lives in RAM (60 s); longer history is available only in
  recording files. Continuous recording takes about 115 MB per hour.

## Acknowledgements

Thanks to the radio amateurs **R2ZS, R2ZCA, R2ZK, R5ZM, R5ZO, RV3Z, R3XCR**
for helping the project. Special thanks to **R2ZIH, UA3ZNQ**.

The project was made with the help of **DeepSeek v4.1 flash**.

## License

MIT — see [LICENSE](LICENSE). Copyright (c) 2026 Anton Gorozhankin (R2ZJT).

<sub>Easter egg: 10 quick taps on the Info icon on the Samples tab play a random clip from `1.mp4` / `2.mp4`; Back stops playback.</sub>
