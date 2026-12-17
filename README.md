<div align="center">

<img src="assets/icons/transparency.png" width="120" alt="FlixVerse"/>

# ⭐ FlixVerse

**A modular CloudStream extension repository for Movies, TV Series & Anime — Hindi and Bangla, with multi-audio dubbing and subtitle support.**

![Platform](https://img.shields.io/badge/Platform-Android_5.0%2B-3DDC84?style=for-the-badge&logo=android&logoColor=white)
![Built with](https://img.shields.io/badge/Built_with-Cloudstream3-6A0DAD?style=for-the-badge&logo=android&logoColor=white)
![Language](https://img.shields.io/badge/Code-Kotlin-7F52FF?style=for-the-badge&logo=kotlin&logoColor=white)
![Languages](https://img.shields.io/badge/Audio-Hindi_•_Bangla-FF6D00?style=for-the-badge)
![Build](https://img.shields.io/badge/Build-GitHub_Actions-2088FF?style=for-the-badge&logo=githubactions&logoColor=white)
![License](https://img.shields.io/badge/License-MIT-101010?style=for-the-badge&logo=law&logoColor=white)

</div>

---

> **Note:** This project is created strictly for **educational purposes** and academic research. It does not host any content itself — see the [Disclaimer](#-disclaimer--educational-use) section for details.

---

## 📑 Table of Contents

- [Introduction](#-introduction)
- [Features](#-features)
- [Tech Stack](#-tech-stack)
- [Installation](#-installation)
- [Build From Source](#-build-from-source)
- [CI / CD Pipeline](#-ci--cd-pipeline)
- [FAQ](#-faq)
- [Contributing](#-contributing)
- [Disclaimer & Educational Use](#-disclaimer--educational-use)
- [License](#-license)
- [Credits](#-credits)

---

## 🎬 Introduction

**FlixVerse** is a self-contained extension repository for the [Cloudstream](https://github.com/recloudstream/cloudstream) Android application. Rather than shipping one monolithic plugin, it is organised as a **collection of independent provider modules** — every top-level folder compiles into its own `.cs3` plugin with its own version number, icon, and metadata. This modular design means a single provider can be updated, fixed, or rolled back without touching any of the others.

The repository covers **Movies, TV Series, Anime, Anime Movies and Cartoons**, with content in **Hindi and Bangla** alongside multi-audio tracks and subtitles. Providers are free to implement whichever sources they specialise in — from mainstream cinema and long-running series to short-form vertical dramas — and the repository manifest (`repo.json`) ties everything together so the CloudStream app can discover and install every plugin from a single URL.

Behind the scenes, FlixVerse relies fully on **GitHub Actions for continuous delivery**. Every push to the `main` branch automatically compiles all provider modules, generates the `plugins.json` manifest, and publishes the artifacts to the `builds` branch. Users therefore always install the latest, automatically-built version of every plugin — no manual packaging steps are ever required from a maintainer.

Whether you are a CloudStream user who just wants to add the repository, or a developer who wants to study how a multi-module CloudStream extension repo is wired together (Gradle configuration, plugin manifests, CI deployment), this README covers everything you need.

Every top-level provider folder ships its own `build.gradle.kts` with the plugin metadata (description, language, `tvTypes`, icon URL, status, version) and keeps its Kotlin sources under `src/main/kotlin/`, while the root `build.gradle.kts` applies the Android library + CloudStream Gradle plugins and the shared dependency list to every subproject — so individual modules stay small and consistent.

---

## ✨ Features

- 🧩 **Modular architecture** — every provider lives in its own Gradle module and builds into a separate `.cs3` plugin.
- 🔢 **Independent versioning** — each module carries its own `version` counter, so plugins update individually.
- 🌍 **Hindi & Bangla content** — extensions target both `hi` and `bn` metadata languages.
- 🎬 **Movies & TV Series** — plus `Anime`, `AnimeMovie` and `Cartoon` coverage across the catalogue.
- 🔊 **Multi-audio support** — providers expose multiple audio tracks and dubs where the source offers them.
- 🖼️ **TMDB-backed artwork** — backdrop, logo and episode metadata integration for a polished browsing experience.
- 📚 **Subtitle support** — where the underlying source provides subtitle tracks.
- ♾️ **Short-form dramas** — vertical/short drama series have a home alongside traditional titles.
- 🤖 **Fully automated CI/CD** — GitHub Actions builds, manifests and deploys on every push; nothing is released by hand.
- 🔗 **One-URL installation** — the entire catalogue is installable inside CloudStream from a single repository URL.
- 📜 **Open source (MIT)** — free to study, modify and redistribute under the terms of the MIT license.

---

## 🔧 Tech Stack

| Layer | Technology |
| --- | --- |
| App platform | [Cloudstream3](https://github.com/recloudstream/cloudstream) (pre-release API) |
| Language | Kotlin (JVM target 11) |
| UI / App minimum | Android 5.0+ (API 21), compileSdk 36 |
| Build system | Gradle wrapper 8.11.1 + Android Gradle Plugin 9.1.1 |
| CloudStream tooling | [recloudstream Gradle plugin](https://github.com/recloudstream/gradle) (`make`, `makePluginsJson` tasks) |
| Toolchain provisioning | foojay resolver convention plugin (auto-downloads JDK 17 when missing) |
| Networking | NiceHttp 0.4.18, Jsoup 1.22.2 |
| Serialization | Jackson (databind + Kotlin module), kotlinx-serialization-json, Gson |
| Concurrency | kotlinx-coroutines-android 1.10.2 |
| Scripting / matching | Mozilla Rhino 1.8.1, fuzzywuzzy 1.4.0 |
| Crypto / compression | BouncyCastle `bcpkix-jdk18on` 1.84, vendored Brotli decoder (compiled by a dedicated `javac` task and appended to the plugin dex) |

The root build script pins the toolchain (JDK 17 toolchain, Java 11 source/target compatibility) for all modules in one place, which keeps bytecode inline-compatible across every provider. Modules that need extra capabilities simply extend their own `build.gradle.kts` — for example custom Android namespaces, `BuildConfig` fields, or additional compiled native decoders — without affecting the others.

---

## 📲 Installation

### Requirements

- ✅ The **Cloudstream3** app installed on your Android device
- ✅ **Android 5.0+** (API 21 or higher)
- ✅ An internet connection

### Add the repository to CloudStream

1. Open **Cloudstream3** on your device.
2. Go to **Settings → Extensions → Add repository**.
3. Paste either of the following into the repository URL field:

   **Short form (auto-completed by the app):**

   ```text
   senkuboy0-cyber/FlixVerse
   ```

   **Full repository manifest URL:**

   ```text
   https://raw.githubusercontent.com/senkuboy0-cyber/FlixVerse/builds/repo.json
   ```

4. Confirm and wait for the repository to load — every available plugin appears in the **Extensions** list.
5. Install the plugins you want and start streaming.

> The `builds` branch is regenerated automatically on every push to `main` by the CI pipeline, so the manifest above always serves the latest successful build of all plugins.

---

## 🛠️ Build From Source

### Prerequisites

- **JDK 17** (Temurin recommended — the `settings.gradle.kts` toolchain resolver can also download it for you)
- **Git**
- An internet connection on first run (Gradle and dependencies are fetched from Google / Maven Central / JitPack)

### Clone

```bash
git clone https://github.com/senkuboy0-cyber/FlixVerse.git
cd FlixVerse
```

### Build

The Gradle wrapper JAR is downloaded on demand (see the CI workflow) — Gradle resolves it automatically the first time you invoke `./gradlew`:

```bash
./gradlew <module-name>:make      # example: ./gradlew CastleTv:make
```

The compiled plugin is written to that module's `build/` directory as a `.cs3` file.

### Generate the manifest

After building the modules you need, generate the installable manifest once — no matter how many modules the repository grows to:

```bash
./gradlew makePluginsJson         # collects every built plugin into build/plugins.json
```

`makePluginsJson` collects every built `.cs3` artifact and produces `build/plugins.json` — the same manifest the CI deploys to the `builds` branch. Point the CloudStream app at that file (or drop it on any static host) to test your own builds on a device.

---

## 🤖 CI / CD Pipeline

The single workflow (`.github/workflows/build.yml`) runs on every push to `main` (and on manual `workflow_dispatch`) and does the following:

| Step | What happens |
| --- | --- |
| Checkout | `actions/checkout@v4` fetches the repository |
| Toolchain | JDK 17 via `actions/setup-java@v4` (Temurin) |
| Wrapper | `gradle-wrapper.jar` 8.11.1 is downloaded from the official Gradle repo |
| Build | `make` runs for each provider module, producing one `.cs3` plugin per module |
| Manifest | `makePluginsJson` generates `plugins.json` from the build outputs |
| Package | All `.cs3` files + `plugins.json` + a generated `repo.json` are collected into `build/` |
| Deploy | [`JamesIves/github-pages-deploy-action@v4`](https://github.com/JamesIves/github-pages-deploy-action) publishes the folder to the **`builds`** branch |

Because the repository URL inside every generated manifest is derived from `GITHUB_REPOSITORY` (with a fallback defined in the root build script), forks of this repository build and serve their own plugins automatically — the manifests always point at the fork that built them, never at the upstream URL.

---

## ❓ FAQ

**Why does a plugin show as "Down" or stop working?**
Providers read data from publicly available websites, and those sites occasionally change their layout or go offline. Each plugin's metadata carries a `status` field (`0` down, `1` ok, `2` slow, `3` beta) — a broken plugin usually just needs an upstream fix and a version bump, which lands automatically through the next CI build.

**I added the repository but no extensions appear.**
Double-check that the repository URL matches the one in the [Installation](#-installation) section, and that the app has internet access. Also confirm the `builds` branch exists on GitHub — it is created automatically by the first successful CI run, so a freshly forked repository needs one push (or a manual `workflow_dispatch` run) before anything can install.

**Do I have to do anything when new commits are pushed?**
No. GitHub Actions rebuilds every plugin and refreshes the `builds` branch on every push. In CloudStream, open **Settings → Extensions** and tap **Update** — the app picks up the higher version numbers from the refreshed manifest and installs the new `.cs3` files.

**Can I run this repository from my own fork?**
Yes — nothing needs to be reconfigured. The generated manifests derive their URLs from the `GITHUB_REPOSITORY` environment variable (with a fallback in the root build script), so a fork builds and serves its own plugins. Just point the CloudStream app at your fork's repository URL instead.

**My local build fails.**
First check the JDK: the build expects **Java 17**, so run `./gradlew --version` and make sure Gradle resolves a 17 toolchain (the foojay resolver can fetch one automatically). Second, the `gradle-wrapper.jar` is intentionally not committed — CI downloads it at build time, and locally Gradle fetches it on demand when you invoke `./gradlew`. Finally, run one module at a time (`./gradlew <module-name>:make`) to isolate errors.

---

## 🤝 Contributing

Contributions are welcome!

1. **Fork** the repository.
2. Create a feature branch: `git checkout -b feature/my-change`
3. Make your changes and test a local build: `./gradlew <module-name>:make`
4. Commit with a clear message and **push** to your fork.
5. Open a **Pull Request** describing what you changed and why.

For bug reports, please include the CloudStream app version, the affected plugin version, and the steps to reproduce.

---

## ⚠️ Disclaimer & Educational Use

**We do not host, upload, or manage any videos, media files, or content.** This project is developed strictly for **educational purposes and academic research**. It acts merely as a set of web scrapers demonstrating how to fetch data from publicly available sources on the internet.

All content is hosted by non-affiliated external third parties. We take no responsibility for the copyright, legality, or accuracy of the hosted material. Use this project at your own risk.

---

## 📄 License

This project is licensed under the **MIT License** — see the [LICENSE](LICENSE) file for details.

---

## 💙 Credits

- [Cloudstream3](https://github.com/recloudstream/cloudstream) by [recloudstream](https://github.com/recloudstream) — the Android streaming platform this repository extends.

---

<br>

<div align="center">
  <h3>✨ Elevating Your Streaming Experience ✨</h3>
  <br>
  <a href="https://github.com/recloudstream/cloudstream">
    <img src="https://img.shields.io/badge/Powered_by-Cloudstream-6A0DAD?style=for-the-badge&logo=android&logoColor=white" alt="Cloudstream"/>
  </a>
  <a href="https://kotlinlang.org">
    <img src="https://img.shields.io/badge/Code-Kotlin-7F52FF?style=for-the-badge&logo=kotlin&logoColor=white" alt="Kotlin"/>
  </a>
  <a href="LICENSE">
    <img src="https://img.shields.io/badge/License-MIT-101010?style=for-the-badge&logo=law&logoColor=white" alt="License"/>
  </a>
  <br><br>
  <i>Developed for the community, by the community.</i>
</div>
